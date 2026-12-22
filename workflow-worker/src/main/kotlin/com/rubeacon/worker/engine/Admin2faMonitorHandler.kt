package com.rubeacon.worker.engine

import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.worker.db.AccountLinks
import com.rubeacon.worker.db.Admin2faPolicies
import com.rubeacon.worker.db.AuditLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.params.XAddParams
import java.util.UUID

/**
 * 관리자 2FA MONITOR 모드 감지기 (v0.2.0: 차단 없이 Discord 경고 알림 및 감사 로그만 기록).
 */
class Admin2faMonitorHandler(
    private val database: Database,
    private val jedis: JedisPooled?,
    private val auditLogger: AuditLogger
) {
    private val log = LoggerFactory.getLogger(Admin2faMonitorHandler::class.java)

    suspend fun handleIfApplicable(event: EventEnvelope) {
        if (event.eventType != "minecraft.player.joined") return
        val isOp = event.payload["isOp"]?.jsonPrimitive?.booleanOrNull == true
        val isAdmin = event.payload["isAdmin"]?.jsonPrimitive?.booleanOrNull == true
        if (!isOp && !isAdmin) return

        val playerUuidStr = event.payload["playerUuid"]?.jsonPrimitive?.contentOrNull
        val playerUuid = playerUuidStr?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val playerName = event.payload["playerName"]?.jsonPrimitive?.contentOrNull ?: event.actor?.id ?: "Unknown"
        val world = event.payload["world"]?.jsonPrimitive?.contentOrNull ?: "unknown"

        val policyAndLink = newSuspendedTransaction(Dispatchers.IO, database) {
            val policy = Admin2faPolicies.selectAll()
                .where { Admin2faPolicies.tenantId eq event.tenantId }
                .singleOrNull() ?: return@newSuspendedTransaction null
            val mode = policy[Admin2faPolicies.policyMode]
            val channelId = policy[Admin2faPolicies.authChannelId]
            if (mode != "MONITOR" || channelId.isNullOrBlank()) return@newSuspendedTransaction null

            val linkedDiscordId = playerUuid?.let { uuid ->
                AccountLinks.selectAll().where {
                    (AccountLinks.tenantId eq event.tenantId) and
                        (AccountLinks.minecraftUuid eq uuid) and
                        (AccountLinks.status eq "ACTIVE")
                }.orderBy(AccountLinks.verifiedAt, SortOrder.DESC)
                    .limit(1)
                    .singleOrNull()
                    ?.get(AccountLinks.discordUserId)
            }
            channelId to linkedDiscordId
        } ?: return

        val (channelId, linkedDiscordId) = policyAndLink
        val actionFields = mutableMapOf(
            "action" to "ADMIN_2FA_MONITOR",
            "tenant_id" to event.tenantId,
            "channel_id" to channelId,
            "correlation_id" to event.correlationId,
            "node_id" to "admin_2fa_monitor",
            "player_name" to playerName,
            "player_uuid" to (playerUuidStr ?: ""),
            "world" to world,
            "instance_id" to event.sourceInstanceId,
            "is_linked" to (linkedDiscordId != null).toString(),
            "occurred_at" to event.occurredAt
        )
        if (linkedDiscordId != null) {
            actionFields["discord_user_id"] = linkedDiscordId
        }

        if (jedis != null) {
            withContext(Dispatchers.IO) {
                jedis.xadd(
                    RedisNamespaces.STREAM_DISCORD_ACTIONS,
                    XAddParams.xAddParams().maxLen(RedisNamespaces.STREAM_MAX_LEN).approximateTrimming(),
                    actionFields
                )
            }
        }

        val detailsJson = buildJsonObject {
            put("player_name", playerName)
            put("player_uuid", playerUuidStr ?: "")
            put("world", world)
            put("instance_id", event.sourceInstanceId)
            put("is_linked", linkedDiscordId != null)
            put("policy_mode", "MONITOR")
        }.toString()

        auditLogger.record(
            tenantId = event.tenantId,
            correlationId = event.correlationId,
            actorType = event.actor?.type ?: "minecraft_player",
            actorId = event.actor?.id ?: playerName,
            action = "2FA_MONITOR_ALERT",
            status = "SUCCESS",
            detailsJson = detailsJson,
            targetType = "ADMIN_2FA",
            targetId = playerUuidStr ?: playerName
        )
        log.info("[{}] 2FA Monitor 알림 발행 완료: tenant={}, player={}, linked={}", event.correlationId, event.tenantId, playerName, linkedDiscordId != null)
    }
}
