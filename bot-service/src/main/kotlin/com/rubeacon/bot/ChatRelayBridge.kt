package com.rubeacon.bot

import com.rubeacon.bot.consumer.ChannelThrottleBuffer
import com.rubeacon.bot.consumer.executeDiscordWithRetry
import com.rubeacon.bot.consumer.sanitizeMentions
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.common.transport.ChatRelayBroadcastMessage
import com.rubeacon.common.transport.ChatRelayPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.JedisPubSub

/**
 * MC ↔ Discord 양방향 채팅 릴레이 브릿지.
 * - Discord -> MC: 봇/웹후크/자기자신 메시지 루프 차단, 허용 채널 검증 후 PUBSUB_CHAT_RELAY 발행
 * - MC -> Discord: payload.channelId 무시, chat_relay_configs(tenantId) 대상 채널로만 포맷팅·멘션 이스케이프 발송
 */
class ChatRelayBridge(
    private val jedis: JedisPooled?,
    private val resolver: GuildTenantResolver,
    private val sendToDiscord: suspend (channelId: String, content: String) -> Unit,
    private val onRelayed: () -> Unit = {},
    private val onRateLimited: () -> Unit = {},
    private val throttleBuffer: ChannelThrottleBuffer = ChannelThrottleBuffer(
        windowMs = 2_000L,
        maxImmediatePerWindow = 2,
        formatBatch = { lines -> lines.joinToString("\n").take(1_900) }
    ),
    maxConcurrency: Int = 4
) {
    private val log = LoggerFactory.getLogger(ChatRelayBridge::class.java)
    private val flushScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val sendSemaphore = Semaphore(maxConcurrency.coerceAtLeast(1))

    @Volatile
    private var sub: JedisPubSub? = null

    companion object {
        private val FORMAT_TOKEN_REGEX = Regex("\\{(author|message)\\}")

        fun renderFormat(template: String, author: String, message: String): String =
            FORMAT_TOKEN_REGEX.replace(template) { m ->
                if (m.groupValues[1] == "author") author else message
            }

        fun sanitizeForDiscord(text: String, maxLen: Int): String =
            sanitizeMentions(text.replace("\r", "").replace("\n", " ").trim()).take(maxLen)

        fun sanitizeForMinecraft(text: String, maxLen: Int): String =
            text.replace("\r", "").replace("\n", " ").trim().take(maxLen)
    }

    suspend fun handleDiscordMessage(
        guildId: String?,
        channelId: String,
        authorId: String?,
        authorName: String,
        isBot: Boolean,
        isWebhook: Boolean,
        selfBotId: String?,
        content: String
    ): Boolean {
        if (isBot || isWebhook) return false
        if (!selfBotId.isNullOrBlank() && authorId == selfBotId) return false
        val cleanMsg = sanitizeForMinecraft(content, 1000)
        if (cleanMsg.isBlank()) return false

        val tenantId = resolver.resolveTenantId(guildId) ?: return false
        val cfg = resolver.resolveChatRelayConfig(tenantId) ?: return false
        if (!cfg.enabled || cfg.discordChannelId != channelId) return false

        val cleanAuthor = sanitizeForMinecraft(authorName, 64).ifBlank { "DiscordUser" }
        val formatted = renderFormat(cfg.mcFormat, cleanAuthor, cleanMsg).take(1000)

        val broadcast = ChatRelayBroadcastMessage(
            tenantId = tenantId,
            instanceId = null,
            payload = ChatRelayPayload(
                direction = "DISCORD_TO_MC",
                author = cleanAuthor,
                message = formatted,
                channelId = channelId
            )
        )
        if (jedis == null) return false
        return withContext(Dispatchers.IO) {
            runCatching {
                jedis.publish(RedisNamespaces.PUBSUB_CHAT_RELAY, RuBeaconJson.default.encodeToString(broadcast))
                onRelayed()
                true
            }.onFailure {
                log.warn("DISCORD_TO_MC 릴레이 발행 실패: tenant={}, err={}", tenantId, it.message)
            }.getOrDefault(false)
        }
    }

    internal suspend fun handlePubSubMessage(rawJson: String): Boolean {
        val msg = runCatching { RuBeaconJson.default.decodeFromString<ChatRelayBroadcastMessage>(rawJson) }
            .getOrNull() ?: return false
        if (msg.payload.direction != "MC_TO_DISCORD") return false

        val cfg = resolver.resolveChatRelayConfig(msg.tenantId) ?: return false
        val targetChannelId = cfg.discordChannelId?.takeIf { cfg.enabled && it.isNotBlank() } ?: return false

        // 클라이언트가 임의 지정한 payload.channelId는 무시하고 테넌트 DB 설정 채널만 사용
        val safeAuthor = sanitizeForDiscord(msg.payload.author, 64).ifBlank { "Player" }
        val safeMessage = sanitizeForDiscord(msg.payload.message, 1000)
        if (safeMessage.isBlank()) return false

        val rendered = renderFormat(cfg.discordFormat, safeAuthor, safeMessage)
            .let { sanitizeMentions(it) }
            .take(1900)

        if (throttleBuffer.tryAcquireImmediate(targetChannelId)) {
            dispatchWithThrottle(targetChannelId, rendered)
        } else {
            throttleBuffer.enqueueSummary(targetChannelId, rendered, flushScope) { target, merged, _ ->
                dispatchWithThrottle(target, merged)
            }
        }
        return true
    }

    private suspend fun dispatchWithThrottle(channelId: String, content: String) {
        sendSemaphore.withPermit {
            executeDiscordWithRetry(maxRetryAttempts = 3, baseBackoffMs = 500L, onRateLimited = onRateLimited) {
                sendToDiscord(channelId, content)
            }
            onRelayed()
        }
    }

    fun startSubscriber(scope: CoroutineScope): Job {
        val pool = jedis ?: return scope.launch { }
        return scope.launch(Dispatchers.IO) {
            var backoffMs = 1_000L
            while (isActive) {
                val ps = object : JedisPubSub() {
                    override fun onSubscribe(channel: String?, subscribedChannels: Int) {
                        backoffMs = 1_000L
                        log.info("ChatRelayBridge Pub/Sub 구독 완료: channel={}", channel)
                    }

                    override fun onMessage(channel: String?, message: String?) {
                        if (channel != RedisNamespaces.PUBSUB_CHAT_RELAY || message.isNullOrBlank()) return
                        scope.launch(Dispatchers.IO) {
                            runCatching { handlePubSubMessage(message) }
                                .onFailure { log.warn("MC_TO_DISCORD 릴레이 처리 실패: {}", it.message) }
                        }
                    }
                }
                sub = ps
                try {
                    pool.subscribe(ps, RedisNamespaces.PUBSUB_CHAT_RELAY)
                } catch (e: CancellationException) {
                    runCatching { ps.unsubscribe() }
                    throw e
                } catch (e: Exception) {
                    if (!isActive) break
                    log.warn("ChatRelayBridge Pub/Sub 단절, {}ms 후 재연결: {}", backoffMs, e.message)
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2L).coerceAtMost(30_000L)
                }
            }
        }
    }

    fun stopSubscriber() {
        runCatching { sub?.unsubscribe() }
        sub = null
    }

    fun close() {
        stopSubscriber()
        throttleBuffer.close()
        flushScope.cancel()
    }
}
