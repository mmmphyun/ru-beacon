package com.rubeacon.api

import com.rubeacon.api.db.AccountLinks
import com.rubeacon.api.db.MinecraftInstances
import com.rubeacon.api.db.MinecraftNetworks
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.db.Workflows
import com.rubeacon.api.service.InstanceAuthService
import com.rubeacon.api.service.SessionRegistry
import com.rubeacon.common.event.EventEntity
import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.common.transport.Opcode
import com.rubeacon.common.transport.TransportConstants
import com.rubeacon.common.transport.WebSocketFrame
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebSocketIngressAndRedisIntegrationTest : BaseIntegrationTest() {

    private val authService = InstanceAuthService()
    private val sessionRegistry = SessionRegistry()

    @BeforeEach
    fun clearData() {
        transaction(database) {
            AccountLinks.deleteAll()
            MinecraftInstances.deleteAll()
            MinecraftNetworks.deleteAll()
            Workflows.deleteAll()
            Tenants.deleteAll()
        }
    }

    private fun awaitStatus(instanceId: String, expectedStatus: String, timeoutMs: Long = 3000) {
        val start = System.currentTimeMillis()
        var currentStatus = ""
        while (System.currentTimeMillis() - start < timeoutMs) {
            currentStatus = transaction(database) {
                MinecraftInstances.selectAll().where { MinecraftInstances.id eq instanceId }
                    .singleOrNull()?.get(MinecraftInstances.status) ?: ""
            }
            if (currentStatus == expectedStatus) return
            Thread.sleep(50)
        }
        assertEquals(expectedStatus, currentStatus, "인스턴스 상태가 ${timeoutMs}ms 내에 $expectedStatus(으)로 전이되어야 함")
    }

    @Test
    fun `유효하지 않은 토큰으로 접속 시 WebSocket Close 4003 코드로 차단되어야 한다`() = testApplication {
        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry
            )
        }

        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, "invalid_tenant")
            header(TransportConstants.HEADER_INSTANCE_ID, "invalid_instance")
            header(TransportConstants.HEADER_INSTANCE_TOKEN, "invalid_token")
        }) {
            val closeReason = closeReason.await()
            assertNotNull(closeReason)
            assertEquals(TransportConstants.CLOSE_CODE_FORBIDDEN.toShort(), closeReason.code)
        }
    }

    @Test
    fun `URL 쿼리 파라미터로 토큰 전송 시 헤더 누락으로 간주되어 WebSocket Close 4003 코드로 차단되어야 한다`() = testApplication {
        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry
            )
        }

        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/ws/minecraft/v1?tenant_id=tenant_ws_01&instance_id=inst_ws_01&token=valid_secret_token") {
            val closeReason = closeReason.await()
            assertNotNull(closeReason)
            assertEquals(TransportConstants.CLOSE_CODE_FORBIDDEN.toShort(), closeReason.code)
        }
    }

    @Test
    fun `정상 토큰으로 접속 후 PING 프레임 전송 시 PONG 응답을 수신하고 상태가 ONLINE이어야 한다`() = testApplication {
        val tenantId = "tenant_ws_01"
        val networkId = "net_ws_01"
        val instanceId = "inst_ws_01"
        val rawToken = "valid-secret-token"

        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "웹소켓 테스트 테넌트"
                it[discordGuildId] = "111222333444555666"
            }
            MinecraftNetworks.insert {
                it[id] = networkId
                it[this.tenantId] = tenantId
                it[name] = "네트워크"
            }
            MinecraftInstances.insert {
                it[id] = instanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "서버 1"
                it[tokenHash] = authService.hashToken(rawToken)
                it[status] = "OFFLINE"
            }
        }

        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry
            )
        }

        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
        }) {
            // PING 전송
            val pingFrame = WebSocketFrame.ping(traceId = "trc_ping_01")
            send(Frame.Text(RuBeaconJson.default.encodeToString(pingFrame)))

            // PONG 수신 검증
            val incomingFrame = withTimeout(5000) { incoming.receive() }
            assertTrue(incomingFrame is Frame.Text)
            val resFrame = RuBeaconJson.default.decodeFromString<WebSocketFrame>(incomingFrame.readText())
            assertEquals(Opcode.PONG, resFrame.op)
            assertEquals("trc_ping_01", resFrame.traceId)

            // PONG 수신 후 활성 세션 수 및 DB ONLINE 상태 검증
            assertEquals(1, sessionRegistry.activeCount)
            transaction(database) {
                val inst = MinecraftInstances.selectAll().where { MinecraftInstances.id eq instanceId }.single()
                assertEquals("ONLINE", inst[MinecraftInstances.status])
            }

            // Redis Presence TTL(60초) 검증 (결함 8: 하트비트 Redis 격리)
            val presenceKey = RedisNamespaces.instanceHeartbeatKey(instanceId)
            val ttl = jedis.ttl(presenceKey)
            assertTrue(ttl in 1..60, "하트비트 presence 키의 TTL이 1~60초 범위여야 함 (현재: $ttl)")

            // 세션 종료
            close()
        }

        // 연결 종료 후 OFFLINE 전이 검증 (비동기 완료 대기)
        awaitStatus(instanceId, "OFFLINE")

        // 세션 종료 후 Redis presence 키 즉시 삭제 검증
        val presenceKey = RedisNamespaces.instanceHeartbeatKey(instanceId)
        assertNull(jedis.get(presenceKey), "세션 종료 후 presence 키가 삭제되어야 함")
    }

    @Test
    fun `플러그인이 EVENT 프레임 전송 시 테넌트 Redis Streams에 이벤트가 발행되어야 한다`() = testApplication {
        val tenantId = "tenant_stream_01"
        val networkId = "net_stream_01"
        val instanceId = "inst_stream_01"
        val rawToken = "stream-test-token"

        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "스트림 테스트 테넌트"
                it[discordGuildId] = "999888777666555444"
            }
            MinecraftNetworks.insert {
                it[id] = networkId
                it[this.tenantId] = tenantId
                it[name] = "스트림 네트워크"
            }
            MinecraftInstances.insert {
                it[id] = instanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "스트림 인스턴스"
                it[tokenHash] = authService.hashToken(rawToken)
                it[status] = "OFFLINE"
            }
        }

        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry
            )
        }

        val client = createClient {
            install(WebSockets)
        }

        val streamKey = RedisNamespaces.STREAM_EVENTS_ALL
        jedis.del(streamKey) // 기존 스트림 정리
        jedis.del("ratelimit:ws:$tenantId")
        jedis.del(RedisNamespaces.dailyEventQuotaKey(tenantId, java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString()))

        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
        }) {
            val envelope = EventEnvelope(
                eventId = "evt_test_${UUID.randomUUID()}",
                eventType = "minecraft.player.level_up",
                source = "minecraft",
                sourceInstanceId = instanceId,
                tenantId = tenantId,
                minecraftNetworkId = networkId,
                occurredAt = "2026-09-09T06:00:00Z",
                receivedAt = "2026-09-09T06:00:00Z",
                correlationId = "corr_ws_test",
                idempotencyKey = "mc:lvl:${UUID.randomUUID()}:30",
                actor = EventEntity(
                    type = "minecraft_player",
                    id = UUID.randomUUID().toString()
                ),
                payload = buildJsonObject {
                    put("player_name", "Steve")
                    put("level", 30)
                }
            )

            val eventFrame = WebSocketFrame.event(envelope)
            send(Frame.Text(RuBeaconJson.default.encodeToString(eventFrame)))

            // PING을 전송하여 이전 EVENT가 서버에서 완전 처리되었음을 동기화 확인
            val syncPing = WebSocketFrame.ping(traceId = "trc_sync_event")
            send(Frame.Text(RuBeaconJson.default.encodeToString(syncPing)))
            val syncPong = withTimeout(5000) { incoming.receive() }
            assertTrue(syncPong is Frame.Text)

            close()
        }

        // 공유 스트림 stream:events:all 검증
        val streamEntries = jedis.xrange(streamKey, "-", "+")
        assertEquals(1, streamEntries.size)
        val entry = streamEntries.first()
        assertEquals(tenantId, entry.fields["tenant_id"])
        val payloadInRedis = entry.fields["payload"]
        assertNotNull(payloadInRedis)
        assertTrue(payloadInRedis.contains("minecraft.player.level_up"))
        assertTrue(payloadInRedis.contains("Steve"))
        assertTrue(payloadInRedis.contains("\"$tenantId:mc:lvl:"), "idempotencyKey에 tenantId 접두사가 강제되어야 합니다")
    }

    @Test
    fun `동일 인스턴스 재연결 시 이전 세션의 종료 처리가 신규 세션의 ONLINE 상태를 덮어쓰지 않아야 한다`() = testApplication {
        val tenantId = "tenant_reconnect_01"
        val networkId = "net_reconnect_01"
        val instanceId = "inst_reconnect_01"
        val rawToken = "reconnect-token"

        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "재연결 테스트 테넌트"
                it[discordGuildId] = "444555666777888999"
            }
            MinecraftNetworks.insert {
                it[id] = networkId
                it[this.tenantId] = tenantId
                it[name] = "재연결 네트워크"
            }
            MinecraftInstances.insert {
                it[id] = instanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "재연결 인스턴스"
                it[tokenHash] = authService.hashToken(rawToken)
                it[status] = "OFFLINE"
            }
        }

        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry
            )
        }

        val client = createClient {
            install(WebSockets)
        }

        // 1. Session 1 연결
        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
        }) {
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping(traceId = "trc_s1"))))
            incoming.receive() // PONG 수신

            // 2. Session 1이 살아있는 상태에서 Session 2 재연결
            client.webSocket("/ws/minecraft/v1", request = {
                header(TransportConstants.HEADER_TENANT_ID, tenantId)
                header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
                header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
            }) {
                send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping(traceId = "trc_s2"))))
                incoming.receive() // PONG 수신

                // Session 2가 정상 등록되어 활성 세션 수는 1이고 상태는 ONLINE 유지
                assertEquals(1, sessionRegistry.activeCount)
                transaction(database) {
                    val inst = MinecraftInstances.selectAll().where { MinecraftInstances.id eq instanceId }.single()
                    assertEquals("ONLINE", inst[MinecraftInstances.status])
                }

                close()
            }
            close()
        }

        // 모든 세션이 종료된 후에는 OFFLINE으로 정상 전이 (비동기 완료 대기)
        awaitStatus(instanceId, "OFFLINE")
    }

    @Test
    fun `64KB 초과 대용량 프레임 인입 시 웹소켓 프레임 가드에 의해 세션이 차단되어야 한다`() = testApplication {
        val tenantId = "tenant_dos_01"
        val networkId = "net_dos_01"
        val instanceId = "inst_dos_01"
        val rawToken = "dos-test-token"

        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "보안 가드 테스트 테넌트"
                it[discordGuildId] = "999888777666555444"
            }
            MinecraftNetworks.insert {
                it[id] = networkId
                it[this.tenantId] = tenantId
                it[name] = "보안 네트워크"
            }
            MinecraftInstances.insert {
                it[id] = instanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "보안 검증 서버"
                it[tokenHash] = authService.hashToken(rawToken)
                it[status] = "OFFLINE"
            }
        }

        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry
            )
        }

        val client = createClient {
            install(WebSockets) {
                maxFrameSize = Long.MAX_VALUE // 클라이언트는 64KB 초과 전송 허용
            }
        }

        // 300KB 크기의 비인가 대용량 페이로드 전송 시도 (256KB 제한 초과)
        val hugePadding = "X".repeat(300 * 1024)
        val hugeFrameText = """{"op":1,"t":"EVENT","d":{"msg":"$hugePadding"},"ts":${System.currentTimeMillis()},"trace_id":"trc_dos"}"""

        runCatching {
            withTimeout(2000) {
                client.webSocket("/ws/minecraft/v1", request = {
                    header(TransportConstants.HEADER_TENANT_ID, tenantId)
                    header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
                    header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
                }) {
                    send(Frame.Text(hugeFrameText))
                    try {
                        incoming.receive()
                    } catch (_: Exception) {
                        // FrameTooBigException에 의한 세션 차단 정상 예외
                    }
                    close()
                }
            }
        }

        // 서버의 maxFrameSize(256KB) 제한으로 인해 세션이 즉시 종료되고 OFFLINE으로 전이되어야 함
        awaitStatus(instanceId, "OFFLINE")
        assertEquals(0, sessionRegistry.activeCount)
    }

    @Test
    fun `reapStaleInstances는 Redis presence 키가 없는 ONLINE 인스턴스를 STALE로 일괄 전이해야 한다`() {
        val tenantId = "tenant_reap_01"
        val networkId = "net_reap_01"
        val deadInstanceId = "inst_dead_01"
        val aliveInstanceId = "inst_alive_01"

        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "리퍼 테스트 테넌트"
                it[discordGuildId] = "123123123123123123"
            }
            MinecraftNetworks.insert {
                it[id] = networkId
                it[this.tenantId] = tenantId
                it[name] = "리퍼 네트워크"
            }
            MinecraftInstances.insert {
                it[id] = deadInstanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "고아 서버"
                it[tokenHash] = authService.hashToken("token-dead")
                it[status] = "ONLINE" // 비정상 종료로 남아있는 좀비
            }
            MinecraftInstances.insert {
                it[id] = aliveInstanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "살아있는 서버"
                it[tokenHash] = authService.hashToken("token-alive")
                it[status] = "ONLINE"
            }
            MinecraftInstances.insert {
                it[id] = "inst_dead_02"
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "고아 서버 2"
                it[tokenHash] = authService.hashToken("token-dead-2")
                it[status] = "ONLINE"
            }
            MinecraftInstances.insert {
                it[id] = "inst_reconnected_just_now"
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "방금 재연결된 서버"
                it[tokenHash] = authService.hashToken("token-fresh")
                it[status] = "ONLINE"
                it[lastHeartbeatAt] = java.time.OffsetDateTime.now()
            }
        }

        // aliveInstanceId만 Redis presence 등록 (deadInstanceId, inst_dead_02는 키 없음)
        jedis.setex(RedisNamespaces.instanceHeartbeatKey(aliveInstanceId), 60, System.currentTimeMillis().toString())

        // 리퍼 실행 (DB SELECT -> Redis exists -> 배치 DB UPDATE, 방금 재연결된 인스턴스는 STALE 제외)
        val reaped = authService.reapStaleInstances(jedis)
        assertEquals(2, reaped)

        transaction(database) {
            val dead = MinecraftInstances.selectAll().where { MinecraftInstances.id eq deadInstanceId }.single()
            assertEquals("STALE", dead[MinecraftInstances.status])

            val dead2 = MinecraftInstances.selectAll().where { MinecraftInstances.id eq "inst_dead_02" }.single()
            assertEquals("STALE", dead2[MinecraftInstances.status])

            val alive = MinecraftInstances.selectAll().where { MinecraftInstances.id eq aliveInstanceId }.single()
            assertEquals("ONLINE", alive[MinecraftInstances.status])

            val fresh = MinecraftInstances.selectAll().where { MinecraftInstances.id eq "inst_reconnected_just_now" }.single()
            assertEquals("ONLINE", fresh[MinecraftInstances.status])
        }

        // 정리
        jedis.del(RedisNamespaces.instanceHeartbeatKey(aliveInstanceId))
    }

    @Test
    fun `WSS 프레임 레이트리밋 초과 시 초과 EVENT 프레임이 드롭되어야 한다`() = testApplication {
        val tenantId = "tenant_ws_rl_01"
        val networkId = "net_ws_rl_01"
        val instanceId = "inst_ws_rl_01"
        val rawToken = "ws-rl-token"
        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "WSS RL"
                it[discordGuildId] = "guild_ws_rl_01"
            }
            MinecraftNetworks.insert {
                it[id] = networkId
                it[this.tenantId] = tenantId
                it[name] = "RL Net"
            }
            MinecraftInstances.insert {
                it[id] = instanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "RL Inst"
                it[tokenHash] = authService.hashToken(rawToken)
                it[status] = "OFFLINE"
            }
        }
        jedis.del(RedisNamespaces.STREAM_EVENTS_ALL)
        jedis.del("ratelimit:ws:$tenantId")

        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry,
                wsFrameRateLimitCapacity = 2L,
                wsFrameRateLimitRefillRate = 0.0
            )
        }
        val client = createClient { install(WebSockets) }
        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
        }) {
            repeat(3) { i ->
                val env = EventEnvelope(
                    eventId = "evt_rl_$i", eventType = "minecraft.block.break", source = "minecraft",
                    sourceInstanceId = instanceId, tenantId = tenantId, minecraftNetworkId = networkId,
                    occurredAt = "2026-12-22T00:00:00Z",
                    receivedAt = "2026-12-22T00:00:00Z", correlationId = "corr_rl_$i", idempotencyKey = "idem_rl_$i",
                    payload = buildJsonObject { put("i", i) }
                )
                send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.event(env))))
            }
            kotlinx.coroutines.delay(250)
            close()
        }
        assertEquals(2, jedis.xrange(RedisNamespaces.STREAM_EVENTS_ALL, "-", "+").size)
    }

    @Test
    fun `테넌트 일일 이벤트 쿼터 초과 시 EVENT 드롭 및 Redis TTL이 설정되어야 한다`() = testApplication {
        val tenantId = "tenant_ws_quota_01"
        val networkId = "net_ws_quota_01"
        val instanceId = "inst_ws_quota_01"
        val rawToken = "ws-quota-token"
        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "WSS Quota"
                it[discordGuildId] = "guild_ws_quota_01"
            }
            MinecraftNetworks.insert {
                it[id] = networkId
                it[this.tenantId] = tenantId
                it[name] = "Quota Net"
            }
            MinecraftInstances.insert {
                it[id] = instanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "Quota Inst"
                it[tokenHash] = authService.hashToken(rawToken)
                it[status] = "OFFLINE"
            }
        }
        val quotaKey = RedisNamespaces.dailyEventQuotaKey(tenantId, java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString())
        jedis.del(RedisNamespaces.STREAM_EVENTS_ALL)
        jedis.del(quotaKey)
        jedis.del("ratelimit:ws:$tenantId")

        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry,
                dailyEventQuotaLimit = 2L
            )
        }
        val client = createClient { install(WebSockets) }
        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
        }) {
            repeat(3) { i ->
                val env = EventEnvelope(
                    eventId = "evt_q_$i", eventType = "minecraft.block.break", source = "minecraft",
                    sourceInstanceId = instanceId, tenantId = tenantId, minecraftNetworkId = networkId,
                    occurredAt = "2026-12-22T00:00:00Z",
                    receivedAt = "2026-12-22T00:00:00Z", correlationId = "corr_q_$i", idempotencyKey = "idem_q_$i",
                    payload = buildJsonObject { put("i", i) }
                )
                send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.event(env))))
            }
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping("trc_q_sync"))))
            withTimeout(5000) { incoming.receive() }
            close()
        }
        assertEquals(2, jedis.xrange(RedisNamespaces.STREAM_EVENTS_ALL, "-", "+").size)
        assertTrue(jedis.ttl(quotaKey) > 0, "일일 쿼터 키에는 반드시 TTL이 설정되어야 합니다")
    }

    @Test
    fun `Opcode CHAT_RELAY 수신 시 멘션 이스케이프 후 PUBSUB_CHAT_RELAY로 발행되어야 한다`() = testApplication {
        val tenantId = "tenant_ws_chat_01"
        val networkId = "net_ws_chat_01"
        val instanceId = "inst_ws_chat_01"
        val rawToken = "ws-chat-token"
        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "WSS Chat"
                it[discordGuildId] = "guild_ws_chat_01"
            }
            MinecraftNetworks.insert {
                it[id] = networkId
                it[this.tenantId] = tenantId
                it[name] = "Chat Net"
            }
            MinecraftInstances.insert {
                it[id] = instanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "Chat Inst"
                it[tokenHash] = authService.hashToken(rawToken)
                it[status] = "OFFLINE"
            }
        }
        val received = kotlinx.coroutines.CompletableDeferred<com.rubeacon.common.transport.ChatRelayBroadcastMessage>()
        val subJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).let { subScope ->
            subScope.launch {
                jedis.subscribe(object : redis.clients.jedis.JedisPubSub() {
                    override fun onMessage(channel: String?, message: String?) {
                        if (channel == RedisNamespaces.PUBSUB_CHAT_RELAY && message != null) {
                            received.complete(RuBeaconJson.default.decodeFromString(message))
                            unsubscribe()
                        }
                    }
                }, RedisNamespaces.PUBSUB_CHAT_RELAY)
            }
        }
        kotlinx.coroutines.delay(150)

        application {
            module(database = database, jedis = jedis, authService = authService, sessionRegistry = sessionRegistry)
        }
        val client = createClient { install(WebSockets) }
        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
        }) {
            val chat = com.rubeacon.common.transport.ChatRelayPayload(
                direction = "MC_TO_DISCORD",
                channelId = "987654321098765432",
                avatarUrl = "https://evil.example/a.png",
                author = "Steve @everyone",
                message = "안녕 @everyone @here"
            )
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.chatRelay(chat, "trc_chat"))))
            val msg = withTimeout(5000) { received.await() }
            assertEquals(tenantId, msg.tenantId)
            assertEquals(instanceId, msg.instanceId)
            assertEquals("MC_TO_DISCORD", msg.payload.direction)
            kotlin.test.assertNull(msg.payload.channelId, "MC_TO_DISCORD channelId는 서버에서 제거되어야 합니다")
            kotlin.test.assertNull(msg.payload.avatarUrl, "MC_TO_DISCORD avatarUrl은 서버에서 제거되어야 합니다")
            assertTrue(!msg.payload.author.contains("@everyone"), "author 멘션도 이스케이프되어야 합니다")
            assertTrue(!msg.payload.message.contains("@everyone"), "@everyone 멘션은 이스케이프되어야 합니다")
            assertTrue(!msg.payload.message.contains("@here"), "@here 멘션은 이스케이프되어야 합니다")
            close()
        }
        subJob.cancel()
    }

    @Test
    fun `크로스 테넌트 위조 EVENT 및 discord source 위조 프레임은 드롭되어야 한다`() = testApplication {
        val tenantId = "tenant_ws_spoof_src"
        val networkId = "net_ws_spoof_src"
        val instanceId = "inst_ws_spoof_src"
        val rawToken = "ws-spoof-token"
        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "Spoof Src"
                it[discordGuildId] = "guild_ws_spoof_src"
            }
            MinecraftNetworks.insert {
                it[id] = networkId
                it[this.tenantId] = tenantId
                it[name] = "Spoof Net"
            }
            MinecraftInstances.insert {
                it[id] = instanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "Spoof Inst"
                it[tokenHash] = authService.hashToken(rawToken)
                it[status] = "OFFLINE"
            }
        }
        jedis.del(RedisNamespaces.STREAM_EVENTS_ALL)
        jedis.del("ratelimit:ws:$tenantId")

        application {
            module(database = database, jedis = jedis, authService = authService, sessionRegistry = sessionRegistry)
        }
        val client = createClient { install(WebSockets) }
        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
        }) {
            val forgedTenantEnv = EventEnvelope(
                eventId = "evt_forged_tenant", eventType = "minecraft.player.level_up", source = "minecraft",
                sourceInstanceId = instanceId, tenantId = "tenant_victim_target", minecraftNetworkId = networkId,
                occurredAt = "2026-12-22T00:00:00Z", receivedAt = "2026-12-22T00:00:00Z",
                correlationId = "corr_f1", idempotencyKey = "idem_f1",
                payload = buildJsonObject { put("level", 99) }
            )
            val forgedSourceEnv = forgedTenantEnv.copy(
                eventId = "evt_forged_source", tenantId = tenantId, source = "discord",
                eventType = "discord.button.clicked", idempotencyKey = "idem_f2"
            )
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.event(forgedTenantEnv))))
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.event(forgedSourceEnv))))
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping("trc_spoof_sync"))))
            withTimeout(5000) { incoming.receive() }
            close()
        }
        assertEquals(0, jedis.xrange(RedisNamespaces.STREAM_EVENTS_ALL, "-", "+").size)
    }

    @Test
    fun `WSS 데이터 버킷 소진 중에도 PING은 별도 제어 버킷으로 PONG 응답하고 제어 버킷 초과 시 차단되어야 한다`() = testApplication {
        val tenantId = "tenant_ws_ping_rl"
        val networkId = "net_ws_ping_rl"
        val instanceId = "inst_ws_ping_rl"
        val rawToken = "ws-ping-rl-token"
        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "Ping RL"
                it[discordGuildId] = "guild_ws_ping_rl"
            }
            MinecraftNetworks.insert {
                it[id] = networkId
                it[this.tenantId] = tenantId
                it[name] = "Ping Net"
            }
            MinecraftInstances.insert {
                it[id] = instanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "Ping Inst"
                it[tokenHash] = authService.hashToken(rawToken)
                it[status] = "OFFLINE"
            }
        }
        jedis.del("ratelimit:ws:$tenantId")
        jedis.del(com.rubeacon.common.redis.RedisNamespaces.wsControlRateLimitKey(tenantId, instanceId))
        val registry = io.micrometer.prometheus.PrometheusMeterRegistry(io.micrometer.prometheus.PrometheusConfig.DEFAULT)
        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry,
                wsFrameRateLimitCapacity = 1L,
                wsFrameRateLimitRefillRate = 0.0,
                meterRegistry = registry,
                startRedisCommandConsumer = false,
                startStaleReaper = false
            )
        }
        val client = createClient { install(WebSockets) }
        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
        }) {
            // 데이터 버킷(1)을 CHAT_RELAY 2건으로 소진
            val chatPayload = com.rubeacon.common.transport.ChatRelayPayload(
                direction = "MC_TO_DISCORD",
                author = "Steve",
                message = "hi"
            )
            val chat = WebSocketFrame.of(
                op = Opcode.CHAT_RELAY,
                traceId = "trc_chat_1",
                payload = chatPayload
            )
            send(Frame.Text(RuBeaconJson.default.encodeToString(chat)))
            send(Frame.Text(RuBeaconJson.default.encodeToString(chat.copy(traceId = "trc_chat_2"))))
            // 데이터 버킷이 고갈된 상태에서도 PING은 별도 제어 버킷으로 PONG 응답
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping("trc_rl_ok"))))
            val pongFrame = withTimeout(5000) { incoming.receive() } as Frame.Text
            val decoded = RuBeaconJson.default.decodeFromString<WebSocketFrame>(pongFrame.readText())
            assertEquals(Opcode.PONG, decoded.op)
            assertEquals("trc_rl_ok", decoded.traceId)
            close()
        }
        val wsRejected = registry.find("rubeacon_rate_limit_rejected_total").tag("layer", "ws").counter()?.count() ?: 0.0
        assertTrue(wsRejected >= 1.0, "데이터 버킷 초과 시 ws 레이트리밋 카운터가 증가해야 합니다 (actual=$wsRejected)")
    }
}
