package com.rubeacon.bot.consumer

import com.rubeacon.bot.BotPanelButton
import com.rubeacon.bot.GuildTenantResolver
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.common.transport.DiscordDeliveredBroadcastMessage
import com.rubeacon.common.transport.DiscordDeliveredPayload
import com.rubeacon.common.transport.EmbedFieldDto
import dev.kord.common.Color
import dev.kord.common.entity.ButtonStyle
import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.rest.builder.message.actionRow
import dev.kord.rest.builder.message.allowedMentions
import dev.kord.rest.builder.message.embed
import dev.kord.rest.request.KtorRequestException
import dev.kord.rest.request.RestRequestException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.StreamEntryID
import redis.clients.jedis.params.SetParams
import redis.clients.jedis.params.XAddParams
import redis.clients.jedis.params.XAutoClaimParams
import redis.clients.jedis.params.XPendingParams
import redis.clients.jedis.params.XReadGroupParams
import redis.clients.jedis.resps.StreamEntry
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class DiscordSendSpec(
    val channelId: String,
    val content: String? = null,
    val embedTitle: String? = null,
    val embedDescription: String? = null,
    val embedColor: Int? = null,
    val embedFields: List<EmbedFieldDto> = emptyList(),
    val buttons: List<BotPanelButton> = emptyList()
)

class DiscordApiException(
    val statusCode: Int,
    val retryAfterMs: Long? = null,
    override val message: String
) : RuntimeException(message)

interface DiscordRestPort {
    suspend fun sendMessage(spec: DiscordSendSpec): String
    suspend fun addRole(guildId: String, userId: String, roleId: String)
    suspend fun getChannelGuildId(channelId: String): String? = null
}

class KordDiscordRestPort(private val kord: Kord) : DiscordRestPort {
    override suspend fun sendMessage(spec: DiscordSendSpec): String {
        val msg = kord.rest.channel.createMessage(Snowflake(spec.channelId)) {
            allowedMentions { }
            if (!spec.content.isNullOrBlank()) content = spec.content
            if (!spec.embedTitle.isNullOrBlank() || !spec.embedDescription.isNullOrBlank()) {
                embed {
                    title = spec.embedTitle?.take(256)
                    description = spec.embedDescription?.take(4096)
                    color = Color(spec.embedColor ?: 5793266)
                    spec.embedFields.take(25).forEach { f ->
                        field {
                            name = f.name.take(256)
                            value = f.value.take(1024)
                            inline = f.inline
                        }
                    }
                }
            }
            if (spec.buttons.isNotEmpty()) {
                actionRow {
                    spec.buttons.take(5).forEach { btn ->
                        val style = when (btn.style.uppercase()) {
                            "SECONDARY" -> ButtonStyle.Secondary
                            "SUCCESS" -> ButtonStyle.Success
                            "DANGER" -> ButtonStyle.Danger
                            else -> ButtonStyle.Primary
                        }
                        interactionButton(style, btn.customId) { label = btn.label.take(80) }
                    }
                }
            }
        }
        return msg.id.toString()
    }

    override suspend fun addRole(guildId: String, userId: String, roleId: String) {
        kord.rest.guild.addRoleToGuildMember(Snowflake(guildId), Snowflake(userId), Snowflake(roleId))
    }

    override suspend fun getChannelGuildId(channelId: String): String? {
        return kord.rest.channel.getChannel(Snowflake(channelId)).guildId.value?.toString()
    }
}

internal suspend fun <T> executeDiscordWithRetry(
    maxRetryAttempts: Int = 3,
    baseBackoffMs: Long = 500L,
    onRateLimited: () -> Unit = {},
    block: suspend () -> T
): T {
    var attempt = 0
    while (true) {
        try {
            return block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RestRequestException) {
            val apiErr = DiscordApiException(e.status.code, extractRetryAfterMs(e), e.message ?: "RestRequestException")
            if (apiErr.statusCode == 429) onRateLimited()
            if ((apiErr.statusCode == 429 || apiErr.statusCode in 500..599) && attempt < maxRetryAttempts) {
                val waitMs = (apiErr.retryAfterMs ?: (baseBackoffMs shl attempt)).coerceAtMost(10_000L)
                attempt++
                delay(waitMs)
            } else {
                throw apiErr
            }
        } catch (e: DiscordApiException) {
            if (e.statusCode == 429) onRateLimited()
            if ((e.statusCode == 429 || e.statusCode in 500..599) && attempt < maxRetryAttempts) {
                val waitMs = (e.retryAfterMs ?: (baseBackoffMs shl attempt)).coerceAtMost(10_000L)
                attempt++
                delay(waitMs)
            } else {
                throw e
            }
        }
    }
}

internal fun sanitizeMentions(text: String): String =
    text.replace("@everyone", "@\u200Beveryone")
        .replace("@here", "@\u200Bhere")
        .replace("<@&", "<@\u200B&")
        .replace("<@", "<@\u200B")

internal fun parseRetryAfterHeader(raw: String?): Long? {
    val sec = raw?.trim()?.toDoubleOrNull() ?: return null
    if (!sec.isFinite() || sec <= 0.0) return null
    return (sec * 1000.0).toLong().coerceIn(50L, 10_000L)
}

internal fun parseRetryAfterMs(message: String?): Long? {
    if (message.isNullOrBlank()) return null
    val match = Regex(""""retry_after"\s*:\s*([0-9]+(?:\.[0-9]+)?)""").find(message) ?: return null
    return parseRetryAfterHeader(match.groupValues[1])
}

internal fun extractRetryAfterMs(e: RestRequestException): Long? {
    val headerVal = (e as? KtorRequestException)?.httpResponse?.headers?.let { h ->
        h["Retry-After"] ?: h["X-RateLimit-Reset-After"]
    }
    return parseRetryAfterHeader(headerVal) ?: parseRetryAfterMs(e.message)
}

/**
 * `stream:discord:actions` 소비 컨슈머:
 * - 멱등키 `$correlationId:$nodeId`
 * - 액션 5종(SEND_MESSAGE, SEND_EMBED, PUBLISH_PANEL, ADD_ROLE, ADMIN_2FA_MONITOR)
 * - 채널당 5초 4건 스로틀링/요약 병합 (패널/역할/2FA 제외)
 * - 429/5xx Retry-After 최대 3회 백오프 재시도, 4xx DLQ 격리
 */
class DiscordActionConsumer(
    private val jedis: JedisPooled,
    private val kord: Kord? = null,
    private val groupName: String = RedisNamespaces.GROUP_BOT,
    private val consumerId: String = "bot-consumer-${UUID.randomUUID().toString().take(8)}",
    private val resolver: GuildTenantResolver? = null,
    private val throttleBuffer: ChannelThrottleBuffer = ChannelThrottleBuffer(),
    private val restPort: DiscordRestPort? = kord?.let { KordDiscordRestPort(it) },
    private val onRateLimited: () -> Unit = {},
    private val onDlq: () -> Unit = {},
    private val onThrottled: () -> Unit = {},
    private val maxRetryAttempts: Int = 3,
    private val baseBackoffMs: Long = 500L,
    private val maxDeliveries: Long = 3,
    private val maxConcurrency: Int = 6
) {
    private val log = LoggerFactory.getLogger(DiscordActionConsumer::class.java)
    private val streamKey = RedisNamespaces.STREAM_DISCORD_ACTIONS
    private val flushScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val snowflakeRegex = Regex("^\\d{17,20}$")

    @Volatile
    private var isRunning = false
    private var consumerJob: Job? = null

    fun start(scope: CoroutineScope = CoroutineScope(Dispatchers.IO)): Job {
        isRunning = true
        consumerJob = scope.launch(Dispatchers.IO) {
            initConsumerGroup()
            log.info("DiscordActionConsumer 루프 시작: stream={}, group={}, consumer={}", streamKey, groupName, consumerId)
            while (isActive && isRunning) {
                try {
                    reclaimPendingMessages()
                    pollNewMessages()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.error("DiscordActionConsumer 루프 예외: {}", e.message, e)
                    delay(1_000L)
                }
            }
        }
        return consumerJob!!
    }

    fun stop() {
        isRunning = false
        consumerJob?.cancel()
        throttleBuffer.close()
        flushScope.cancel()
    }

    private suspend fun initConsumerGroup() = withContext(Dispatchers.IO) {
        runCatching {
            jedis.xgroupCreate(streamKey, groupName, StreamEntryID("0-0"), true)
        }.onFailure { e ->
            if (e.message?.contains("BUSYGROUP") != true) {
                log.warn("Consumer Group 생성 경고: {}", e.message)
            }
        }
    }

    private suspend fun reclaimPendingMessages() {
        val claimed = withContext(Dispatchers.IO) {
            runCatching {
                jedis.xautoclaim(
                    streamKey, groupName, consumerId, 60_000L, StreamEntryID("0-0"),
                    XAutoClaimParams.xAutoClaimParams().count(10)
                )?.value
            }.getOrNull()
        }
        if (!claimed.isNullOrEmpty()) processEntries(claimed)
    }

    private suspend fun pollNewMessages() {
        val result = withContext(Dispatchers.IO) {
            val readParams = XReadGroupParams.xReadGroupParams().count(10).block(2000)
            jedis.xreadGroup(groupName, consumerId, readParams, mapOf(streamKey to StreamEntryID.UNRECEIVED_ENTRY))
        }
        result?.forEach { processEntries(it.value) }
    }

    internal suspend fun processEntries(entries: List<StreamEntry>) {
        val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
        coroutineScope {
            entries.map { entry ->
                async {
                    semaphore.withPermit {
                        processSingleEntry(entry)
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun processSingleEntry(entry: StreamEntry) {
        val fields = entry.fields
        val correlationId = fields["correlation_id"] ?: entry.id.toString()
        val nodeId = fields["node_id"]?.takeIf { it.isNotBlank() } ?: "default"
        val idempKey = "idemp:discord:action:$correlationId:$nodeId"

        val acquired = withContext(Dispatchers.IO) {
            jedis.set(idempKey, "1", SetParams.setParams().nx().ex(86_400L))
        }
        if (acquired == null) {
            withContext(Dispatchers.IO) { jedis.xack(streamKey, groupName, entry.id) }
            return
        }

        try {
            processSingleAction(fields)
            withContext(Dispatchers.IO) { jedis.xack(streamKey, groupName, entry.id) }
        } catch (e: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { jedis.del(idempKey) } }
            throw e
        } catch (e: DiscordApiException) {
            if (e.statusCode == 429 || e.statusCode in 500..599) {
                handleTransientFailure(entry, idempKey, correlationId, "Discord API ${e.statusCode}: ${e.message}")
            } else {
                log.error("[{}] 영구 오류({}) -> DLQ 격리 및 XACK: entryId={}, err={}", correlationId, e.statusCode, entry.id, e.message)
                if (!routeToDlqAndAck(entry, "Discord API ${e.statusCode}: ${e.message}")) {
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { jedis.del(idempKey) } }
                }
            }
        } catch (e: IllegalArgumentException) {
            if (!routeToDlqAndAck(entry, "Invalid action payload: ${e.message}")) {
                withContext(NonCancellable + Dispatchers.IO) { runCatching { jedis.del(idempKey) } }
            }
        } catch (e: Exception) {
            handleTransientFailure(entry, idempKey, correlationId, "Transient error: ${e.message}")
        }
    }

    /**
     * 대상 channel_id가 해당 tenant_id 길드 소속인지 이중 검증 (C-02 Fail-Closed).
     * resolver가 null인 단위 테스트에서는 스노우플레이크 검증만 수행함.
     */
    private suspend fun verifyChannelOwnership(tenantId: String, channelId: String) {
        if (!snowflakeRegex.matches(channelId)) {
            throw IllegalArgumentException("Invalid channel_id snowflake: $channelId")
        }
        val activeResolver = resolver ?: return
        val expectedGuildId = activeResolver.resolveGuildId(tenantId)
            ?: throw IllegalArgumentException("Cannot resolve guild_id for tenant=$tenantId")

        val guildChannelsKey = RedisNamespaces.discordGuildChannelsKey(expectedGuildId)
        val cachedList = withContext(Dispatchers.IO) {
            runCatching { jedis.get(guildChannelsKey) }.getOrNull()
        }
        if (!cachedList.isNullOrBlank()) {
            val ids = runCatching {
                RuBeaconJson.default.parseToJsonElement(cachedList).jsonArray
                    .mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }
                    .toSet()
            }.getOrNull()
            if (ids != null && channelId in ids) return
        }

        val reverseKey = RedisNamespaces.discordChannelGuildKey(channelId)
        val cachedGuild = withContext(Dispatchers.IO) {
            runCatching { jedis.get(reverseKey) }.getOrNull()
        }
        val actualGuildId = if (cachedGuild != null) {
            cachedGuild.takeUnless { it == "__NONE__" }
        } else {
            val fetched = restPort?.getChannelGuildId(channelId)
            withContext(Dispatchers.IO) {
                runCatching {
                    if (fetched != null) {
                        jedis.setex(reverseKey, 300L, fetched)
                    } else {
                        jedis.setex(reverseKey, 30L, "__NONE__")
                    }
                }
            }
            fetched
        }

        if (actualGuildId != expectedGuildId) {
            throw IllegalArgumentException("channel_id=$channelId does not belong to tenant=$tenantId guild=$expectedGuildId")
        }
    }

    internal suspend fun processSingleAction(fields: Map<String, String>) {
        val action = (fields["action"] ?: "SEND_MESSAGE").uppercase()
        val correlationId = fields["correlation_id"] ?: "unknown"
        val tenantId = fields["tenant_id"] ?: "tenant_default"

        when (action) {
            "SEND_MESSAGE" -> {
                val channelId = fields["channel_id"]?.takeIf { it.isNotBlank() } ?: return
                verifyChannelOwnership(tenantId, channelId)
                val content = sanitizeMentions(fields["content"]?.takeIf { it.isNotBlank() } ?: return).take(1900)
                if (!tryDispatchOrThrottle(channelId, content)) return
                val msgId = sendWithRetry(DiscordSendSpec(channelId = channelId, content = content))
                publishAck(fields, msgId, summary = content.take(30))
            }
            "SEND_EMBED" -> {
                val channelId = fields["channel_id"]?.takeIf { it.isNotBlank() } ?: return
                verifyChannelOwnership(tenantId, channelId)
                val title = sanitizeMentions(fields["embed_title"] ?: fields["title"] ?: "")
                val desc = sanitizeMentions(fields["embed_description"] ?: fields["description"] ?: "")
                val color = (fields["embed_color"] ?: fields["color"])?.toIntOrNull() ?: 5793266
                val embedFields = parseEmbedFields(fields["embed_fields_json"]).map {
                    it.copy(name = sanitizeMentions(it.name), value = sanitizeMentions(it.value))
                }
                val buttons = parseButtons(fields["buttons_json"])
                val summaryLine = (title.ifBlank { desc }).take(80)
                if (!tryDispatchOrThrottle(channelId, summaryLine)) return
                val msgId = sendWithRetry(
                    DiscordSendSpec(channelId, embedTitle = title, embedDescription = desc, embedColor = color, embedFields = embedFields, buttons = buttons)
                )
                publishAck(fields, msgId, summary = summaryLine.take(30), embedTitle = title, embedColor = color, embedFields = embedFields)
            }
            "PUBLISH_PANEL" -> {
                val channelId = fields["channel_id"]?.takeIf { it.isNotBlank() } ?: return
                verifyChannelOwnership(tenantId, channelId)
                val title = sanitizeMentions(fields["embed_title"] ?: "")
                val desc = sanitizeMentions(fields["embed_description"] ?: "")
                val color = fields["embed_color"]?.toIntOrNull() ?: 5793266
                val buttons = parseButtons(fields["buttons_json"])
                sendWithRetry(DiscordSendSpec(channelId, embedTitle = title, embedDescription = desc, embedColor = color, buttons = buttons))
                val modalJson = fields["modal_schema_json"]
                if (!modalJson.isNullOrBlank()) {
                    withContext(Dispatchers.IO) {
                        buttons.forEach { btn ->
                            runCatching { jedis.setex(GuildTenantResolver.panelModalKey(tenantId, btn.customId), 86_400L, modalJson) }
                        }
                    }
                }
            }
            "ADD_ROLE" -> {
                val userId = fields["user_id"]?.takeIf { snowflakeRegex.matches(it) }
                    ?: throw IllegalArgumentException("Invalid user_id")
                val roleId = fields["role_id"]?.takeIf { snowflakeRegex.matches(it) }
                    ?: throw IllegalArgumentException("Invalid role_id")
                val resolvedGuildId = resolver?.resolveGuildId(tenantId)
                    ?: throw IllegalArgumentException("Cannot resolve guild_id for tenant=$tenantId")
                val claimedGuildId = fields["guild_id"]?.takeIf { it.isNotBlank() }
                if (claimedGuildId != null && claimedGuildId != resolvedGuildId) {
                    throw IllegalArgumentException("guild_id mismatch for tenant=$tenantId")
                }
                executeWithRetry { restPort?.addRole(resolvedGuildId, userId, roleId) }
            }
            "ADMIN_2FA_MONITOR" -> {
                val channelId = fields["channel_id"]?.takeIf { it.isNotBlank() } ?: return
                verifyChannelOwnership(tenantId, channelId)
                val playerName = sanitizeMentions(fields["player_name"] ?: "Unknown")
                val playerUuid = fields["player_uuid"] ?: ""
                val world = fields["world"] ?: "unknown"
                val instanceId = fields["instance_id"] ?: "unknown"
                val isLinked = fields["is_linked"] == "true"
                val discordUserId = fields["discord_user_id"]
                val desc = if (isLinked && !discordUserId.isNullOrBlank()) {
                    "관리자 계정 접속 감지 (Monitor 모드, 차단 없음)"
                } else {
                    "미연동 관리자 계정 접속 감지 (Monitor 모드, 차단 없음)"
                }
                val embedFields = listOf(
                    EmbedFieldDto("플레이어", playerName, true),
                    EmbedFieldDto("인스턴스 / 월드", "$instanceId / $world", true),
                    EmbedFieldDto("UUID", playerUuid.ifBlank { "-" }, false),
                    EmbedFieldDto("연동 Discord", if (isLinked && !discordUserId.isNullOrBlank()) discordUserId else "미연동", false)
                )
                sendWithRetry(
                    DiscordSendSpec(channelId, embedTitle = "관리자 접속 감지 (2FA Monitor)", embedDescription = desc, embedColor = 0xF59E0B, embedFields = embedFields)
                )
            }
            else -> log.warn("[{}] 알 수 없는 Discord 액션 무시: action={}", correlationId, action)
        }
    }

    private fun tryDispatchOrThrottle(channelId: String, summaryLine: String): Boolean {
        if (throttleBuffer.tryAcquireImmediate(channelId)) return true
        onThrottled()
        throttleBuffer.enqueueSummary(channelId, summaryLine, flushScope) { target, merged, _ ->
            sendWithRetry(DiscordSendSpec(channelId = target, content = merged))
        }
        return false
    }

    private suspend fun sendWithRetry(spec: DiscordSendSpec): String {
        val port = restPort ?: return "mock_msg_${System.currentTimeMillis()}"
        return executeWithRetry { port.sendMessage(spec) }
    }

    private suspend fun <T> executeWithRetry(block: suspend () -> T): T =
        executeDiscordWithRetry(maxRetryAttempts, baseBackoffMs, onRateLimited, block)

    private suspend fun publishAck(
        fields: Map<String, String>,
        messageId: String,
        summary: String,
        embedTitle: String? = null,
        embedColor: Int? = null,
        embedFields: List<EmbedFieldDto> = emptyList()
    ) {
        val now = Instant.now()
        val occurredAt = fields["occurred_at"] ?: now.toString()
        val rttMs = runCatching { Duration.between(Instant.parse(occurredAt), now).toMillis().coerceAtLeast(0L) }.getOrDefault(0L)
        val payload = DiscordDeliveredPayload(
            eventId = fields["event_id"] ?: fields["correlation_id"] ?: messageId,
            eventType = fields["event_type"] ?: "minecraft.event",
            playerName = fields["player_name"] ?: "Player",
            messageId = messageId,
            channelName = fields["channel_name"] ?: "#인게임-실시간-로그",
            occurredAt = occurredAt,
            confirmedAt = now.toString(),
            rttMs = rttMs,
            summary = summary,
            embedTitle = embedTitle,
            embedColor = embedColor,
            embedFields = embedFields
        )
        val broadcastJson = RuBeaconJson.default.encodeToString(
            DiscordDeliveredBroadcastMessage(fields["tenant_id"] ?: "tenant_default", fields["instance_id"], payload)
        )
        withContext(Dispatchers.IO) {
            runCatching { jedis.publish(RedisNamespaces.PUBSUB_DISCORD_DELIVERED, broadcastJson) }
        }
    }

    private suspend fun handleTransientFailure(
        entry: StreamEntry,
        idempKey: String,
        correlationId: String,
        reason: String
    ) {
        val deliveries = getDeliveryCount(entry.id)
        if (deliveries >= maxDeliveries) {
            log.error("[{}] maxDeliveries({}) 초과 -> DLQ 격리 및 XACK: entryId={}, reason={}", correlationId, maxDeliveries, entry.id, reason)
            if (!routeToDlqAndAck(entry, "Exceeded max deliveries ($deliveries): $reason")) {
                withContext(NonCancellable + Dispatchers.IO) { runCatching { jedis.del(idempKey) } }
            }
        } else {
            log.warn("[{}] 일시 오류({}/{}), 멱등키 해제 및 Pending 유지: entryId={}, reason={}", correlationId, deliveries, maxDeliveries, entry.id, reason)
            withContext(NonCancellable + Dispatchers.IO) { runCatching { jedis.del(idempKey) } }
        }
    }

    private suspend fun getDeliveryCount(entryId: StreamEntryID): Long = withContext(Dispatchers.IO) {
        runCatching {
            val pending = jedis.xpending(streamKey, groupName, XPendingParams.xPendingParams(entryId, entryId, 1))
            pending.firstOrNull { it.id == entryId }?.deliveredTimes ?: 1L
        }.getOrDefault(1L)
    }

    private suspend fun routeToDlqAndAck(entry: StreamEntry, reason: String): Boolean = withContext(Dispatchers.IO) {
        val written = runCatching {
            val dlqFields = mapOf(
                "original_stream" to streamKey,
                "original_entry_id" to entry.id.toString(),
                "reason" to reason.take(512),
                "failed_at" to Instant.now().toString(),
                "payload" to RuBeaconJson.default.encodeToString(entry.fields)
            )
            jedis.xadd(
                RedisNamespaces.STREAM_EVENTS_DLQ,
                XAddParams.xAddParams().maxLen(RedisNamespaces.STREAM_MAX_LEN).approximateTrimming(),
                dlqFields
            )
        }.onFailure { e ->
            log.error("DLQ xadd 실패(원본 Pending 유지): entryId={}, err={}", entry.id, e.message)
        }.isSuccess
        if (written) {
            onDlq()
            runCatching { jedis.xack(streamKey, groupName, entry.id) }
        }
        written
    }

    private fun parseButtons(raw: String?): List<BotPanelButton> =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { RuBeaconJson.default.decodeFromString<List<BotPanelButton>>(it) }.getOrDefault(emptyList())
        } ?: emptyList()

    private fun parseEmbedFields(raw: String?): List<EmbedFieldDto> =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { RuBeaconJson.default.decodeFromString<List<EmbedFieldDto>>(it) }.getOrDefault(emptyList())
        } ?: emptyList()
}
