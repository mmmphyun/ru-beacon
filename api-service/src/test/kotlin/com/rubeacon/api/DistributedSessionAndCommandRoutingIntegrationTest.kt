package com.rubeacon.api

import com.rubeacon.api.db.AccountLinks
import com.rubeacon.api.db.MinecraftInstances
import com.rubeacon.api.db.MinecraftNetworks
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.db.Workflows
import com.rubeacon.api.redis.RedisCommandConsumer
import com.rubeacon.api.service.InstanceAuthService
import com.rubeacon.api.service.SessionRegistry
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.common.transport.CommandRequestPayload
import com.rubeacon.common.transport.CommandResponsePayload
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import redis.clients.jedis.params.XAddParams
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DistributedSessionAndCommandRoutingIntegrationTest : BaseIntegrationTest() {

    private val authService = InstanceAuthService()

    @BeforeEach
    fun clearData() {
        transaction(database) {
            AccountLinks.deleteAll()
            MinecraftInstances.deleteAll()
            MinecraftNetworks.deleteAll()
            Workflows.deleteAll()
            Tenants.deleteAll()
        }
        jedis.del(RedisNamespaces.STREAM_COMMANDS_REQUEST)
        jedis.del(RedisNamespaces.STREAM_COMMANDS_RESULT)
    }

    private fun registerTestInstance(tenantId: String, networkId: String, instanceId: String, rawToken: String) {
        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "테스트 테넌트"
                it[discordGuildId] = "111222333444555666"
            }
            MinecraftNetworks.insert {
                it[id] = networkId
                it[this.tenantId] = tenantId
                it[name] = "테스트 네트워크"
            }
            MinecraftInstances.insert {
                it[id] = instanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "테스트 인스턴스"
                it[tokenHash] = authService.hashToken(rawToken)
                it[status] = "OFFLINE"
            }
        }
    }

    @Test
    fun `로컬 세션 라우팅 - stream 명령 발행 시 로컬 WSS 클라이언트로 COMMAND_REQ 프레임이 전달되어야 한다`() = testApplication {
        val tenantId = "tenant_cmd_01"
        val networkId = "net_cmd_01"
        val instanceId = "inst_cmd_01"
        val rawToken = "cmd-secret-token"
        registerTestInstance(tenantId, networkId, instanceId, rawToken)

        val sessionRegistry = SessionRegistry()

        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry,
                startRedisCommandConsumer = true
            )
        }

        val client = createClient { install(WebSockets) }

        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
        }) {
            // 연결 확인 PING/PONG
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping("trc_ping"))))
            val pongFrame = withTimeout(5000) { incoming.receive() }
            assertTrue(pongFrame is Frame.Text)

            // Worker 입장에서 stream:commands:request 에 명령 발행
            val requestId = "req_${UUID.randomUUID().toString().take(8)}"
            val commandText = "give Steve diamond 1"
            jedis.xadd(
                RedisNamespaces.STREAM_COMMANDS_REQUEST,
                XAddParams.xAddParams().maxLen(1000L).approximateTrimming(),
                mapOf(
                    "request_id" to requestId,
                    "tenant_id" to tenantId,
                    "instance_id" to instanceId,
                    "command" to commandText,
                    "correlation_id" to "corr_test_01"
                )
            )

            // WSS 수신 대기 및 검증
            val cmdIncoming = withTimeout(5000) { incoming.receive() }
            assertTrue(cmdIncoming is Frame.Text)
            val receivedFrame = RuBeaconJson.default.decodeFromString<WebSocketFrame>(cmdIncoming.readText())
            assertEquals(Opcode.COMMAND_REQ, receivedFrame.op)
            assertEquals("corr_test_01", receivedFrame.traceId)

            val payload = receivedFrame.decodePayload<CommandRequestPayload>()
            assertEquals(requestId, payload.requestId)
            assertEquals(commandText, payload.command)

            close()
        }
    }

    @Test
    fun `결과 회신 파이프라인 - 플러그인이 COMMAND_RES 반환 시 stream commands result 스트림에 발행되어야 한다`() = testApplication {
        val tenantId = "tenant_res_01"
        val networkId = "net_res_01"
        val instanceId = "inst_res_01"
        val rawToken = "res-secret-token"
        registerTestInstance(tenantId, networkId, instanceId, rawToken)

        val sessionRegistry = SessionRegistry()

        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry,
                startRedisCommandConsumer = false // 수동 테스트
            )
        }

        val client = createClient { install(WebSockets) }

        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
        }) {
            // COMMAND_RES 전송
            val resPayload = CommandResponsePayload(
                requestId = "req_finish_01",
                success = true,
                output = "Given 1 [Diamond] to Steve"
            )
            val resFrame = WebSocketFrame.commandRes(resPayload, traceId = "trc_finish_01")
            send(Frame.Text(RuBeaconJson.default.encodeToString(resFrame)))

            // 동기화용 PING
            val syncPing = WebSocketFrame.ping("trc_sync")
            send(Frame.Text(RuBeaconJson.default.encodeToString(syncPing)))
            incoming.receive() // PONG

            close()
        }

        // stream:commands:result 검증
        val results = jedis.xrange(RedisNamespaces.STREAM_COMMANDS_RESULT, "-", "+")
        assertEquals(1, results.size)
        val entry = results.first().fields
        assertEquals("req_finish_01", entry["request_id"])
        assertEquals("true", entry["success"])
        assertEquals("Given 1 [Diamond] to Steve", entry["output"])
        assertEquals("trc_finish_01", entry["trace_id"])
        assertEquals(instanceId, entry["instance_id"])
    }

    @Test
    fun `분산 세션 라우팅 - 대상 세션이 로컬에 없으면 Redis PubSub 브로드캐스트를 거쳐 원격 Pod의 세션으로 라우팅되어야 한다`() = testApplication {
        val tenantId = "tenant_dist_01"
        val networkId = "net_dist_01"
        val remoteInstanceId = "inst_remote_pod_B"
        val rawTokenRemote = "token-remote-B"

        registerTestInstance(tenantId, networkId, remoteInstanceId, rawTokenRemote)

        // Pod A의 세션 레지스트리 (원격 인스턴스 세션 없음)
        val podASessionRegistry = SessionRegistry()
        // Pod B 시뮬레이션: 별도의 SessionRegistry 및 Pub/Sub 구독 활성화
        val podBSessionRegistry = SessionRegistry()
        val testScope = CoroutineScope(Dispatchers.IO)
        val podBJob = podBSessionRegistry.startBroadcastSubscriber(jedis, testScope)
        
        // Pub/Sub 구독이 실제 확정될 때까지 최대 5초간 동적 폴링 대기
        val deadline = System.currentTimeMillis() + 5000
        while (!podBSessionRegistry.isBroadcastSubscribed() && System.currentTimeMillis() < deadline) {
            delay(50)
        }
        assertTrue(podBSessionRegistry.isBroadcastSubscribed(), "Pod B의 Redis Pub/Sub 구독이 정상 확정되어야 한다")

        // Pod A의 컨슈머
        val podAConsumer = RedisCommandConsumer(jedis, podASessionRegistry, consumerId = "pod-a-consumer")

        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = podASessionRegistry,
                startRedisCommandConsumer = false
            )
        }

        val client = createClient { install(WebSockets) }

        // remoteInstanceId로 WSS 연결
        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, remoteInstanceId)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawTokenRemote)
        }) {
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping("trc_init"))))
            incoming.receive() // PONG

            // 이 세션을 Pod B에 존재하는 세션으로 시뮬레이션: Pod A 레지스트리에서 Pod B 레지스트리로 세션 이전
            val wsSession = podASessionRegistry.getSession(remoteInstanceId)
            assertNotNull(wsSession)
            podASessionRegistry.unregister(remoteInstanceId)
            podBSessionRegistry.register(remoteInstanceId, tenantId, wsSession)

            assertFalse(podASessionRegistry.hasSession(remoteInstanceId))
            assertTrue(podBSessionRegistry.hasSession(remoteInstanceId))

            // Pod A가 stream:commands:request 에서 메시지를 수신했을 때:
            val requestId = "req_dist_${UUID.randomUUID().toString().take(8)}"
            val commandText = "tellraw @a {\"text\":\"Broadcasted to Pod B!\"}"
            jedis.xadd(
                RedisNamespaces.STREAM_COMMANDS_REQUEST,
                XAddParams.xAddParams().maxLen(1000L).approximateTrimming(),
                mapOf(
                    "request_id" to requestId,
                    "tenant_id" to tenantId,
                    "instance_id" to remoteInstanceId,
                    "command" to commandText,
                    "correlation_id" to "corr_dist_01"
                )
            )

            // Pod A 컨슈머가 배치 1회 처리 (로컬에 없으므로 Pub/Sub으로 발행 후 XACK)
            val processed = podAConsumer.processBatch(count = 1)
            assertEquals(1, processed)

            // Pod B가 Pub/Sub을 통해 메시지를 수신하여 WSS 클라이언트로 전달했는지 검증 (CI 환경 고려 15초 대기)
            val cmdIncoming = withTimeout(15000) { incoming.receive() }
            assertTrue(cmdIncoming is Frame.Text)
            val receivedFrame = RuBeaconJson.default.decodeFromString<WebSocketFrame>(cmdIncoming.readText())
            assertEquals(Opcode.COMMAND_REQ, receivedFrame.op)
            assertEquals("corr_dist_01", receivedFrame.traceId)

            val payload = receivedFrame.decodePayload<CommandRequestPayload>()
            assertEquals(requestId, payload.requestId)
            assertEquals(commandText, payload.command)

            close()
        }

        try {
            podBSessionRegistry.stopBroadcastSubscriber()
            podBJob.cancel()
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun `전체 브로드캐스트 - instance_id가 all인 경우 연결된 모든 세션에 COMMAND_REQ가 전달되어야 한다`() = testApplication {
        val tenantId = "tenant_all_01"
        val networkId = "net_all_01"
        val inst1 = "inst_all_01"
        val inst2 = "inst_all_02"
        val rawToken1 = "token-all-1"
        val rawToken2 = "token-all-2"

        registerTestInstance(tenantId, networkId, inst1, rawToken1)
        transaction(database) {
            MinecraftInstances.insert {
                it[id] = inst2
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "인스턴스 2"
                it[tokenHash] = authService.hashToken(rawToken2)
                it[status] = "OFFLINE"
            }
        }

        val sessionRegistry = SessionRegistry()

        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry,
                startRedisCommandConsumer = true
            )
        }

        val client = createClient { install(WebSockets) }

        // 클라이언트 1 연결
        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, inst1)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken1)
        }) {
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping("trc_ping_1"))))
            incoming.receive() // PONG

            // 클라이언트 2 연결
            client.webSocket("/ws/minecraft/v1", request = {
                header(TransportConstants.HEADER_TENANT_ID, tenantId)
                header(TransportConstants.HEADER_INSTANCE_ID, inst2)
                header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken2)
            }) {
                send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping("trc_ping_2"))))
                incoming.receive() // PONG

                assertEquals(2, sessionRegistry.activeCount)

                // instance_id = "all" 명령 발행
                val requestId = "req_all_${UUID.randomUUID().toString().take(8)}"
                val commandText = "say Server maintenance in 5 minutes"
                jedis.xadd(
                    RedisNamespaces.STREAM_COMMANDS_REQUEST,
                    XAddParams.xAddParams().maxLen(1000L).approximateTrimming(),
                    mapOf(
                        "request_id" to requestId,
                        "tenant_id" to tenantId,
                        "instance_id" to "all",
                        "command" to commandText,
                        "correlation_id" to "corr_all_01"
                    )
                )

                // 클라이언트 2에서 COMMAND_REQ 수신 확인
                val inc2 = withTimeout(5000) { incoming.receive() }
                assertTrue(inc2 is Frame.Text)
                val frame2 = RuBeaconJson.default.decodeFromString<WebSocketFrame>(inc2.readText())
                assertEquals(Opcode.COMMAND_REQ, frame2.op)
                assertEquals(commandText, frame2.decodePayload<CommandRequestPayload>().command)

                close()
            }

            // 클라이언트 1에서도 COMMAND_REQ 수신 확인
            val inc1 = withTimeout(5000) { incoming.receive() }
            assertTrue(inc1 is Frame.Text)
            val frame1 = RuBeaconJson.default.decodeFromString<WebSocketFrame>(inc1.readText())
            assertEquals(Opcode.COMMAND_REQ, frame1.op)
            assertEquals("say Server maintenance in 5 minutes", frame1.decodePayload<CommandRequestPayload>().command)

            close()
        }
    }

    @Test
    fun `Redis PubSub으로 PUBSUB_DISCORD_DELIVERED 발행 시 해당 테넌트의 활성 WSS 세션으로 DISCORD_DELIVERED 프레임이 역전송되어야 한다`() = testApplication {
        val tenantId = "tenant_ack_01"
        val networkId = "net_ack_01"
        val instanceId = "paper_ack_01"
        val rawToken = "ack_token_12345"
        registerTestInstance(tenantId, networkId, instanceId, rawToken)

        val sessionRegistry = SessionRegistry()
        val scope = CoroutineScope(Dispatchers.IO)
        val consumerJob = sessionRegistry.startBroadcastSubscriber(jedis, scope)

        var attempts = 0
        while (!sessionRegistry.isBroadcastSubscribed() && attempts < 50) {
            delay(100)
            attempts++
        }
        assertTrue(sessionRegistry.isBroadcastSubscribed(), "PubSub 구독이 활성화되어야 함")

        application {
            module(
                database = database,
                jedis = jedis,
                authService = authService,
                sessionRegistry = sessionRegistry,
                startRedisCommandConsumer = false
            )
        }

        val client = createClient {
            install(WebSockets)
        }

        client.webSocket(
            urlString = "/ws/minecraft/v1",
            request = {
                header(TransportConstants.HEADER_TENANT_ID, tenantId)
                header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
                header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
            }
        ) {
            val ping = WebSocketFrame.ping(traceId = "trc_ping_ack")
            send(Frame.Text(RuBeaconJson.default.encodeToString(ping)))
            incoming.receive() // PONG

            assertEquals(1, sessionRegistry.activeCount)

            // Pub/Sub으로 DISCORD_DELIVERED 브로드캐스트 발행
            val ackPayload = com.rubeacon.common.transport.DiscordDeliveredPayload(
                eventId = "evt_ack_01",
                eventType = "minecraft.block.break",
                playerName = "Steve",
                messageId = "123456789012345678",
                channelName = "#인게임-실시간-로그",
                occurredAt = "2026-11-10T12:00:00Z",
                confirmedAt = "2026-11-10T12:00:00.120Z",
                rttMs = 120L,
                summary = "Steve 님이 다이아몬드 원석을 채굴했습니다!"
            )
            val broadcastMsg = com.rubeacon.common.transport.DiscordDeliveredBroadcastMessage(
                tenantId = tenantId,
                instanceId = instanceId,
                payload = ackPayload
            )
            jedis.publish(
                RedisNamespaces.PUBSUB_DISCORD_DELIVERED,
                RuBeaconJson.default.encodeToString(broadcastMsg)
            )

            val inc = withTimeout(5000) { incoming.receive() }
            assertTrue(inc is Frame.Text)
            val receivedFrame = RuBeaconJson.default.decodeFromString<WebSocketFrame>(inc.readText())
            assertEquals(Opcode.DISCORD_DELIVERED, receivedFrame.op)
            val decodedAck = receivedFrame.decodePayload<com.rubeacon.common.transport.DiscordDeliveredPayload>()
            assertEquals("123456789012345678", decodedAck.messageId)
            assertEquals(120L, decodedAck.rttMs)
            assertEquals("Steve", decodedAck.playerName)

            close()
        }

        sessionRegistry.stopBroadcastSubscriber()
        consumerJob.cancel()
        scope.cancel()
    }

    @Test
    fun `DISCORD_DELIVERED targetInstance 불일치 시 동일 테넌트 타 세션으로 오 브로드캐스트하지 않아야 한다`() = testApplication {
        val tenantId = "tenant_target_iso"
        val networkId = "net_target_iso"
        val localInst = "inst_local_iso"
        val rawToken = "iso-secret-token"
        registerTestInstance(tenantId, networkId, localInst, rawToken)

        val sessionRegistry = SessionRegistry()
        val scope = CoroutineScope(Dispatchers.IO)
        val consumerJob = sessionRegistry.startBroadcastSubscriber(jedis, scope)
        val deadline = System.currentTimeMillis() + 5000
        while (!sessionRegistry.isBroadcastSubscribed() && System.currentTimeMillis() < deadline) delay(50)

        application {
            module(database = database, jedis = jedis, authService = authService, sessionRegistry = sessionRegistry, startRedisCommandConsumer = false)
        }
        val client = createClient { install(WebSockets) }
        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantId)
            header(TransportConstants.HEADER_INSTANCE_ID, localInst)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, rawToken)
        }) {
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping("trc_init"))))
            incoming.receive()

            // 다른 인스턴스를 지정해 발행 -> 로컬 세션은 수신하지 않아야 함
            val wrongAck = com.rubeacon.common.transport.DiscordDeliveredBroadcastMessage(
                tenantId = tenantId,
                instanceId = "inst_other_pod_only",
                payload = com.rubeacon.common.transport.DiscordDeliveredPayload(
                    eventId = "evt_wrong", eventType = "t", playerName = "P", messageId = "1",
                    channelName = "#c", occurredAt = "2026-12-22T00:00:00Z", confirmedAt = "2026-12-22T00:00:00Z",
                    rttMs = 1L, summary = "wrong"
                )
            )
            jedis.publish(RedisNamespaces.PUBSUB_DISCORD_DELIVERED, RuBeaconJson.default.encodeToString(wrongAck))

            // 정상 채팅 릴레이(DISCORD_TO_MC)를 이어서 발행 -> 첫 수신 프레임이 CHAT_RELAY면 오 브로드캐스트 없음
            val chatMsg = com.rubeacon.common.transport.ChatRelayBroadcastMessage(
                tenantId = tenantId,
                instanceId = localInst,
                payload = com.rubeacon.common.transport.ChatRelayPayload(
                    direction = "DISCORD_TO_MC", author = "Mod", message = "Hello MC"
                )
            )
            jedis.publish(RedisNamespaces.PUBSUB_CHAT_RELAY, RuBeaconJson.default.encodeToString(chatMsg))

            val inc = withTimeout(5000) { incoming.receive() }
            assertTrue(inc is Frame.Text)
            val received = RuBeaconJson.default.decodeFromString<WebSocketFrame>(inc.readText())
            assertEquals(Opcode.CHAT_RELAY, received.op)
            assertEquals("Hello MC", received.decodePayload<com.rubeacon.common.transport.ChatRelayPayload>().message)
            close()
        }
        sessionRegistry.stopBroadcastSubscriber()
        consumerJob.cancel()
        scope.cancel()
    }

    @Test
    fun `RedisCommandConsumer 로컬 직송 시 tenantId가 불일치하는 명령을 차단해야 한다`() = testApplication {
        val tenantA = "tenant_iso_cmd_a"
        val instA = "inst_iso_cmd_a"
        registerTestInstance(tenantA, "net_iso_cmd_a", instA, "iso-cmd-token")

        val sessionRegistry = SessionRegistry()
        val consumer = RedisCommandConsumer(jedis, sessionRegistry, consumerId = "iso-consumer")

        application {
            module(database = database, jedis = jedis, authService = authService, sessionRegistry = sessionRegistry, startRedisCommandConsumer = false)
        }
        val client = createClient { install(WebSockets) }
        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantA)
            header(TransportConstants.HEADER_INSTANCE_ID, instA)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, "iso-cmd-token")
        }) {
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping("trc_init"))))
            incoming.receive()

            jedis.xadd(
                RedisNamespaces.STREAM_COMMANDS_REQUEST,
                XAddParams.xAddParams().maxLen(1000L).approximateTrimming(),
                mapOf(
                    "request_id" to "req_evil",
                    "tenant_id" to "tenant_other_attacker",
                    "instance_id" to instA,
                    "command" to "say HACK",
                    "correlation_id" to "corr_evil"
                )
            )
            assertEquals(1, consumer.processBatch(count = 1))

            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping("trc_verify"))))
            val next = withTimeout(5000) { incoming.receive() }
            assertTrue(next is Frame.Text)
            assertEquals(Opcode.PONG, RuBeaconJson.default.decodeFromString<WebSocketFrame>(next.readText()).op)
            close()
        }
    }

    @Test
    fun `tenantId가 누락된 all 브로드캐스트 명령은 Fail-Closed로 차단되어야 한다`() = testApplication {
        val tenantA = "tenant_fc_cmd_a"
        val instA = "inst_fc_cmd_a"
        registerTestInstance(tenantA, "net_fc_cmd_a", instA, "fc-cmd-token")

        val sessionRegistry = SessionRegistry()
        val scope = CoroutineScope(Dispatchers.IO)
        val consumerJob = sessionRegistry.startBroadcastSubscriber(jedis, scope)
        val deadline = System.currentTimeMillis() + 5000
        while (!sessionRegistry.isBroadcastSubscribed() && System.currentTimeMillis() < deadline) delay(50)

        application {
            module(database = database, jedis = jedis, authService = authService, sessionRegistry = sessionRegistry, startRedisCommandConsumer = false)
        }
        val client = createClient { install(WebSockets) }
        client.webSocket("/ws/minecraft/v1", request = {
            header(TransportConstants.HEADER_TENANT_ID, tenantA)
            header(TransportConstants.HEADER_INSTANCE_ID, instA)
            header(TransportConstants.HEADER_INSTANCE_TOKEN, "fc-cmd-token")
        }) {
            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping("trc_init"))))
            incoming.receive()

            // tenantId=null + instanceId="all" 브로드캐스트 -> 차단되어야 함
            val badBroadcast = com.rubeacon.common.transport.CommandBroadcastMessage(
                instanceId = "all",
                tenantId = null,
                requestId = "req_cross_all",
                command = "say PWNED"
            )
            jedis.publish(RedisNamespaces.PUBSUB_COMMANDS_BROADCAST, RuBeaconJson.default.encodeToString(badBroadcast))
            delay(150)

            send(Frame.Text(RuBeaconJson.default.encodeToString(WebSocketFrame.ping("trc_check"))))
            val next = withTimeout(5000) { incoming.receive() }
            assertTrue(next is Frame.Text)
            assertEquals(Opcode.PONG, RuBeaconJson.default.decodeFromString<WebSocketFrame>(next.readText()).op)
            close()
        }
        sessionRegistry.stopBroadcastSubscriber()
        consumerJob.cancel()
        scope.cancel()
    }
}
