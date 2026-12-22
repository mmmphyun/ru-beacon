package com.rubeacon.worker.engine

import com.rubeacon.common.event.EventEntity
import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.worker.BaseWorkerIntegrationTest
import com.rubeacon.worker.db.AccountLinks
import com.rubeacon.worker.db.Admin2faPolicies
import com.rubeacon.worker.db.AuditLogger
import com.rubeacon.worker.db.AuditLogs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

class Admin2faMonitorHandlerTest : BaseWorkerIntegrationTest() {

    private val tenantId = "tenant_2fa_mon"

    @BeforeEach
    fun setUp() {
        cleanupData()
        jedis.flushAll()
        ensureTenant(tenantId)
    }

    private fun joinEvent(playerUuid: UUID, isOp: Boolean) = EventEnvelope(
        eventId = "evt_2fa_${UUID.randomUUID().toString().take(8)}",
        eventType = "minecraft.player.joined",
        source = "minecraft",
        sourceInstanceId = "survival-01",
        tenantId = tenantId,
        occurredAt = "2026-12-22T00:00:00Z",
        receivedAt = "2026-12-22T00:00:01Z",
        correlationId = "corr_2fa_${UUID.randomUUID().toString().take(8)}",
        idempotencyKey = "idemp_2fa_${UUID.randomUUID().toString().take(8)}",
        actor = EventEntity("minecraft_player", "AdminSteve"),
        payload = buildJsonObject {
            put("playerName", JsonPrimitive("AdminSteve"))
            put("playerUuid", JsonPrimitive(playerUuid.toString()))
            put("world", JsonPrimitive("world"))
            put("isOp", JsonPrimitive(isOp))
        }
    )

    @Test
    fun `MONITOR 정책과 OP 접속 시 알림 발행 및 감사 로그가 기록되고 일반 유저는 스킵되어야 한다`() = runBlocking {
        val handler = Admin2faMonitorHandler(database, jedis, AuditLogger())
        val opUuid = UUID.randomUUID()
        val sampleChannel = "444555666777888999"
        val linkedUser = "666777888999000111"

        transaction(database) {
            Admin2faPolicies.insert {
                it[Admin2faPolicies.tenantId] = this@Admin2faMonitorHandlerTest.tenantId
                it[policyMode] = "MONITOR"
                it[authChannelId] = sampleChannel
            }
            AccountLinks.insert {
                it[id] = "link_op_1"
                it[AccountLinks.tenantId] = this@Admin2faMonitorHandlerTest.tenantId
                it[discordUserId] = linkedUser
                it[minecraftUuid] = opUuid
                it[minecraftUsername] = "AdminSteve"
                it[status] = "ACTIVE"
                it[verifiedAt] = OffsetDateTime.now()
            }
        }

        // 일반 유저 -> 스킵
        handler.handleIfApplicable(joinEvent(UUID.randomUUID(), isOp = false))
        assertEquals(0L, jedis.xlen(RedisNamespaces.STREAM_DISCORD_ACTIONS))

        // OP 유저 -> 알림 발행 + 감사 로그
        handler.handleIfApplicable(joinEvent(opUuid, isOp = true))
        val entry = jedis.xrange(RedisNamespaces.STREAM_DISCORD_ACTIONS, "-", "+").single().fields
        assertEquals("ADMIN_2FA_MONITOR", entry["action"])
        assertEquals("true", entry["is_linked"])
        assertEquals(linkedUser, entry["discord_user_id"])

        val audits = transaction(database) { AuditLogs.selectAll().toList() }
        assertEquals(1, audits.size)
        assertEquals("2FA_MONITOR_ALERT", audits.single()[AuditLogs.action])
    }

    @Test
    fun `DISABLED 정책에서는 OP가 접속해도 알림이 발행되지 않아야 한다`() = runBlocking {
        val handler = Admin2faMonitorHandler(database, jedis, AuditLogger())
        transaction(database) {
            Admin2faPolicies.insert {
                it[Admin2faPolicies.tenantId] = this@Admin2faMonitorHandlerTest.tenantId
                it[policyMode] = "DISABLED"
                it[authChannelId] = "444555666777888999"
            }
        }
        handler.handleIfApplicable(joinEvent(UUID.randomUUID(), isOp = true))
        assertEquals(0L, jedis.xlen(RedisNamespaces.STREAM_DISCORD_ACTIONS))
    }
}
