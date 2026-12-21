package com.rubeacon.common.transport

import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.serialization.RuBeaconJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebSocketFrameSerializationTest {

    private val json = RuBeaconJson.default

    @Test
    fun `PING 및 PONG 프레임 직렬화와 역직렬화가 정상 동작한다`() {
        val ping = WebSocketFrame.ping(traceId = "trc_ping_01", timestamp = 1757318800000L)
        val serializedPing = json.encodeToString(ping)
        val deserializedPing = json.decodeFromString<WebSocketFrame>(serializedPing)

        assertEquals(Opcode.PING, deserializedPing.op)
        assertEquals("trc_ping_01", deserializedPing.traceId)
        assertEquals(1757318800000L, deserializedPing.timestamp)
        assertTrue(deserializedPing.payload.isEmpty())

        val pong = WebSocketFrame.pong(traceId = "trc_pong_01", timestamp = 1757318800001L)
        val serializedPong = json.encodeToString(pong)
        val deserializedPong = json.decodeFromString<WebSocketFrame>(serializedPong)

        assertEquals(Opcode.PONG, deserializedPong.op)
        assertEquals("trc_pong_01", deserializedPong.traceId)
        assertEquals(1757318800001L, deserializedPong.timestamp)
    }

    @Test
    fun `EVENT 프레임에 EventEnvelope 페이로드가 안전하게 포장되고 복원된다`() {
        val envelope = EventEnvelope(
            eventId = "evt_01",
            eventType = "minecraft.player.level_up",
            source = "minecraft",
            sourceInstanceId = "backend-01",
            tenantId = "tenant-01",
            occurredAt = "2026-09-09T00:00:00Z",
            receivedAt = "2026-09-09T00:00:01Z",
            correlationId = "corr_evt_01",
            idempotencyKey = "key_01",
            payload = buildJsonObject { put("level", 50) }
        )

        val frame = WebSocketFrame.event(envelope = envelope, traceId = "trc_evt_01", timestamp = 1757318810000L)
        val serialized = json.encodeToString(frame)
        val deserializedFrame = json.decodeFromString<WebSocketFrame>(serialized)

        assertEquals(Opcode.EVENT, deserializedFrame.op)
        assertEquals("trc_evt_01", deserializedFrame.traceId)

        val restoredEnvelope = deserializedFrame.decodePayload<EventEnvelope>()
        assertEquals(envelope, restoredEnvelope)
    }

    @Test
    fun `COMMAND_REQ 및 COMMAND_RES 페이로드 직렬화가 정상 동작한다`() {
        val reqPayload = CommandRequestPayload(
            requestId = "req_cmd_01",
            command = "give",
            args = listOf("Steve", "diamond", "64")
        )
        val reqFrame = WebSocketFrame.commandReq(
            payload = reqPayload,
            traceId = "trc_cmd_req_01",
            timestamp = 1757318820000L
        )

        val serializedReq = json.encodeToString(reqFrame)
        val deserializedReqFrame = json.decodeFromString<WebSocketFrame>(serializedReq)
        assertEquals(Opcode.COMMAND_REQ, deserializedReqFrame.op)

        val restoredReqPayload = deserializedReqFrame.decodePayload<CommandRequestPayload>()
        assertEquals(reqPayload, restoredReqPayload)

        val resPayload = CommandResponsePayload(
            requestId = "req_cmd_01",
            success = true,
            output = "Gave 64 [Diamond] to Steve"
        )
        val resFrame = WebSocketFrame.commandRes(
            payload = resPayload,
            traceId = "trc_cmd_res_01",
            timestamp = 1757318821000L
        )

        val serializedRes = json.encodeToString(resFrame)
        val deserializedResFrame = json.decodeFromString<WebSocketFrame>(serializedRes)
        assertEquals(Opcode.COMMAND_RES, deserializedResFrame.op)

        val restoredResPayload = deserializedResFrame.decodePayload<CommandResponsePayload>()
        assertEquals(resPayload, restoredResPayload)
    }

    @Test
    fun `미지의 신규 필드가 포함된 WebSocketFrame JSON도 정상 역직렬화된다`() {
        val jsonWithUnknownFields = """
        {
          "op": "PING",
          "trace_id": "trc_ping_future",
          "timestamp": 1757318850000,
          "payload": {},
          "future_transport_header": "test_routing_info",
          "priority": "HIGH"
        }
        """.trimIndent()

        val frame = json.decodeFromString<WebSocketFrame>(jsonWithUnknownFields)
        assertEquals(Opcode.PING, frame.op)
        assertEquals("trc_ping_future", frame.traceId)
        assertEquals(1757318850000L, frame.timestamp)
    }

    @Serializable
    private data class CustomPayload(val message: String, val code: Int)

    @Test
    fun `WebSocketFrame_of 팩토리 메서드로 임의의 DTO를 페이로드로 포장하고 디코딩한다`() {
        val payload = CustomPayload(message = "custom_event", code = 200)
        val frame = WebSocketFrame.of(
            op = Opcode.EVENT,
            traceId = "trc_custom_01",
            payload = payload,
            timestamp = 1757318860000L
        )

        val serialized = json.encodeToString(frame)
        val deserialized = json.decodeFromString<WebSocketFrame>(serialized)

        assertEquals(Opcode.EVENT, deserialized.op)
        val decoded = deserialized.decodePayload<CustomPayload>()
        assertEquals(payload, decoded)
    }

    @Test
    fun `validate()는 정상 프레임에 대해 통과하고 빈 traceId 또는 음수 timestamp에 예외를 발생시킨다`() {
        val validFrame = WebSocketFrame.ping(traceId = "trc_valid")
        validFrame.validate()

        val blankTraceFrame = WebSocketFrame.ping(traceId = "   ")
        assertThrows(IllegalArgumentException::class.java) {
            blankTraceFrame.validate()
        }

        val invalidTimeFrame = WebSocketFrame(
            op = Opcode.PING,
            traceId = "trc_valid",
            timestamp = -1L
        )
        assertThrows(IllegalArgumentException::class.java) {
            invalidTimeFrame.validate()
        }
    }

    @Test
    fun `CommandBroadcastMessage 직렬화 시 tenantId가 보존되고 역직렬화된다`() {
        val msg = CommandBroadcastMessage(
            instanceId = "all",
            tenantId = "tenant_alpha",
            requestId = "req_123",
            command = "say Hello",
            correlationId = "corr_123"
        )
        val serialized = json.encodeToString(msg)
        val deserialized = json.decodeFromString<CommandBroadcastMessage>(serialized)

        assertEquals("all", deserialized.instanceId)
        assertEquals("tenant_alpha", deserialized.tenantId)
        assertEquals("req_123", deserialized.requestId)
        assertEquals("say Hello", deserialized.command)
    }

    @Test
    fun `DISCORD_DELIVERED 프레임 및 DiscordDeliveredPayload 직렬화와 역직렬화가 정상 동작한다`() {
        val payload = DiscordDeliveredPayload(
            eventId = "evt_block_break_01",
            eventType = "minecraft.block.break",
            playerName = "Steve",
            messageId = "123456789012345678",
            channelName = "#인게임-실시간-로그",
            occurredAt = "2026-11-10T12:00:00Z",
            confirmedAt = "2026-11-10T12:00:00.142Z",
            rttMs = 142L,
            summary = "Steve 님이 다이아몬드 원석을 채굴했습니다!"
        )
        val frame = WebSocketFrame.discordDelivered(
            payload = payload,
            traceId = "trc_discord_ack_01",
            timestamp = 1757318850000L
        )

        val serialized = json.encodeToString(frame)
        val deserialized = json.decodeFromString<WebSocketFrame>(serialized)

        assertEquals(Opcode.DISCORD_DELIVERED, deserialized.op)
        assertEquals("trc_discord_ack_01", deserialized.traceId)
        val decodedPayload = deserialized.decodePayload<DiscordDeliveredPayload>()
        assertEquals("evt_block_break_01", decodedPayload.eventId)
        assertEquals("123456789012345678", decodedPayload.messageId)
        assertEquals(142L, decodedPayload.rttMs)
        assertEquals("Steve 님이 다이아몬드 원석을 채굴했습니다!", decodedPayload.summary)

        val broadcast = DiscordDeliveredBroadcastMessage(
            tenantId = "tenant_demo",
            instanceId = "paper_demo_01",
            payload = payload
        )
        val broadcastJson = json.encodeToString(broadcast)
        val decodedBroadcast = json.decodeFromString<DiscordDeliveredBroadcastMessage>(broadcastJson)
        assertEquals("tenant_demo", decodedBroadcast.tenantId)
        assertEquals("paper_demo_01", decodedBroadcast.instanceId)
        assertEquals("123456789012345678", decodedBroadcast.payload.messageId)
    }

    @Test
    fun `DiscordDeliveredPayload는 Embed 메타 직렬화와 구버전 JSON 하위 호환을 모두 지원한다`() {
        val payload = DiscordDeliveredPayload(
            eventId = "evt_embed_01",
            eventType = "minecraft.player.level_up",
            playerName = "Steve",
            messageId = "123456789012345678",
            channelName = "#알림",
            occurredAt = "2026-12-22T00:00:00Z",
            confirmedAt = "2026-12-22T00:00:00.080Z",
            rttMs = 80L,
            summary = "레벨 30 달성",
            embedTitle = "레벨업 알림",
            embedColor = 0x57F287,
            embedFields = listOf(EmbedFieldDto(name = "레벨", value = "30", inline = true))
        )
        val encoded = json.encodeToString(WebSocketFrame.discordDelivered(payload, traceId = "trc_embed_01"))
        val decoded = json.decodeFromString<WebSocketFrame>(encoded).decodePayload<DiscordDeliveredPayload>()
        assertEquals("레벨업 알림", decoded.embedTitle)
        assertEquals(0x57F287, decoded.embedColor)
        assertEquals(1, decoded.embedFields.size)
        assertEquals("30", decoded.embedFields[0].value)

        val legacyJson = """
        {
          "event_id": "evt_legacy",
          "event_type": "minecraft.block.break",
          "player_name": "Alex",
          "message_id": "987654321098765432",
          "channel_name": "#로그",
          "occurred_at": "2026-12-22T00:00:00Z",
          "confirmed_at": "2026-12-22T00:00:00.100Z",
          "rtt_ms": 100,
          "summary": "구버전 페이로드"
        }
        """.trimIndent()
        val legacyDecoded = json.decodeFromString<DiscordDeliveredPayload>(legacyJson)
        assertEquals(null, legacyDecoded.embedTitle)
        assertEquals(null, legacyDecoded.embedColor)
        assertTrue(legacyDecoded.embedFields.isEmpty())
    }

    @Test
    fun `CHAT_RELAY 프레임 및 ChatRelayBroadcastMessage 직렬화와 역직렬화가 정상 동작한다`() {
        val payload = ChatRelayPayload(
            direction = "MC_TO_DISCORD",
            author = "Steve",
            message = "안녕하세요",
            channelId = "123456789012345678",
            instanceId = "inst_survival_01"
        )
        val frame = WebSocketFrame.chatRelay(payload = payload, traceId = "trc_chat_01", timestamp = 1757318900000L)
        val decodedFrame = json.decodeFromString<WebSocketFrame>(json.encodeToString(frame))
        assertEquals(Opcode.CHAT_RELAY, decodedFrame.op)
        assertEquals(payload, decodedFrame.decodePayload<ChatRelayPayload>())

        val broadcast = ChatRelayBroadcastMessage(
            tenantId = "tenant_alpha",
            instanceId = "inst_survival_01",
            payload = payload
        )
        val decodedBroadcast = json.decodeFromString<ChatRelayBroadcastMessage>(json.encodeToString(broadcast))
        assertEquals(broadcast, decodedBroadcast)
    }

    @Test
    fun `common 모듈 클래스 파일은 Java 17 바이트코드 major version 61로 컴파일된다`() {
        val classPath = WebSocketFrame::class.java.name.replace('.', '/') + ".class"
        val bytes = WebSocketFrame::class.java.classLoader.getResourceAsStream(classPath)!!.use { it.readBytes() }
        val majorVersion = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
        assertEquals(61, majorVersion, "Java 17 바이트코드 major version은 61이어야 합니다")
    }
}

