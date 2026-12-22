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
import kotlinx.serialization.json.buildJsonArray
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DiscordNodesAnd2faMonitorTest : BaseWorkerIntegrationTest() {

    private val tenantId = "tenant_nodes_2fa"

    @BeforeEach
    fun setUp() {
        cleanupData()
        jedis.flushAll()
        ensureTenant(tenantId)
    }

    private fun baseEvent(type: String = "minecraft.player.joined") = EventEnvelope(
        eventId = "evt_nodes_1",
        eventType = type,
        source = "minecraft",
        sourceInstanceId = "survival-01",
        tenantId = tenantId,
        occurredAt = "2026-12-22T00:00:00Z",
        receivedAt = "2026-12-22T00:00:01Z",
        correlationId = "corr_nodes_1",
        idempotencyKey = "idemp_nodes_1",
        actor = EventEntity("minecraft_player", "AdminSteve"),
        payload = buildJsonObject {
            put("playerName", JsonPrimitive("AdminSteve"))
            put("world", JsonPrimitive("world"))
        }
    )

    @Test
    fun `DISCORD_SEND_EMBED 는 색상 필드 버튼 및 ACK 메타데이터를 스트림에 발행하고 비정상 색상은 거부해야 한다`() = runBlocking {
        val exec = DiscordSendEmbedExecutor(jedis)
        val ctx = WorkflowContext(tenantId, "corr_embed_1", baseEvent("minecraft.player.level_up"), currentNodeId = "node_embed_1")
        val ok = exec.execute(
            ctx,
            mapOf(
                "channel_id" to JsonPrimitive("123456789012345678"),
                "title" to JsonPrimitive("레벨업 {User_Nickname}"),
                "description" to JsonPrimitive("축하합니다"),
                "color" to JsonPrimitive("#5865F2"),
                "channel_name" to JsonPrimitive("#알림"),
                "fields" to buildJsonArray {
                    add(buildJsonObject {
                        put("name", "월드")
                        put("value", "{World}")
                        put("inline", true)
                    })
                },
                "buttons" to buildJsonArray {
                    add(buildJsonObject {
                        put("customId", "btn_ok")
                        put("label", "확인")
                        put("style", "PRIMARY")
                    })
                }
            )
        )
        assertTrue(ok is NodeResult.Success)
        val fields = jedis.xrange(RedisNamespaces.STREAM_DISCORD_ACTIONS, "-", "+").single().fields
        assertEquals("SEND_EMBED", fields["action"])
        assertEquals("node_embed_1", fields["node_id"])
        assertEquals("evt_nodes_1", fields["event_id"])
        assertEquals("#알림", fields["channel_name"])
        assertEquals("5793266", fields["embed_color"])
        assertTrue(fields["embed_fields_json"]!!.contains("world"))
        assertTrue(fields["buttons_json"]!!.contains("btn_ok"))

        val bad = exec.execute(
            ctx,
            mapOf(
                "channel_id" to JsonPrimitive("123456789012345678"),
                "title" to JsonPrimitive("bad"),
                "color" to JsonPrimitive("not-a-color")
            )
        )
        assertTrue(bad is NodeResult.Failure)
        assertEquals("INVALID_INPUT", bad.errorCode)
    }

    @Test
    fun `DISCORD_ADD_ROLE 과 DISCORD_OPEN_MODAL 이 정상 발행 및 Redis 캐싱되고 비정상 Snowflake는 거부되어야 한다`() = runBlocking {
        val roleExec = DiscordAddRoleExecutor(jedis)
        val sampleUser = "222333444555666777"
        val sampleRole = "333444555666777888"
        val ctx = WorkflowContext(
            tenantId,
            "corr_role_1",
            baseEvent("discord.button.clicked").copy(actor = EventEntity("discord_user", sampleUser)),
            currentNodeId = "node_role_1"
        )
        assertTrue(roleExec.execute(ctx, mapOf("role_id" to JsonPrimitive(sampleRole))) is NodeResult.Success)
        assertTrue(roleExec.execute(ctx, mapOf("role_id" to JsonPrimitive("invalid-role"))) is NodeResult.Failure)
        val roleAction = jedis.xrange(RedisNamespaces.STREAM_DISCORD_ACTIONS, "-", "+").single().fields
        assertEquals("ADD_ROLE", roleAction["action"])
        assertEquals(sampleRole, roleAction["role_id"])

        val modalExec = DiscordOpenModalExecutor(jedis)
        val modalRes = modalExec.execute(
            ctx,
            mapOf(
                "trigger_custom_id" to JsonPrimitive("btn_apply"),
                "modal_id" to JsonPrimitive("modal_apply"),
                "title" to JsonPrimitive("가입 신청서"),
                "fields" to buildJsonArray {
                    add(buildJsonObject {
                        put("customId", "nick")
                        put("label", "닉네임")
                        put("style", "SHORT")
                    })
                }
            )
        )
        assertTrue(modalRes is NodeResult.Success)
        val cached = jedis.get("rubeacon:panel:modal:$tenantId:btn_apply")
        assertNotNull(cached)
        assertTrue(cached.contains("modal_apply"))
    }
}
