package com.rubeacon.bot

import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.common.transport.ChatRelayBroadcastMessage
import com.rubeacon.common.transport.ChatRelayPayload
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import redis.clients.jedis.JedisPubSub
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatRelayBridgeTest : BaseBotIntegrationTest() {

    private val sampleGuild = "111222333444555666"
    private val sampleChannel = "222333444555666777"
    private val wrongChannel = "333444555666777888"

    @BeforeEach
    fun setUp() {
        jedis.flushAll()
        execWriteSql("DELETE FROM discord_panels; DELETE FROM chat_relay_configs; DELETE FROM tenants;")
        execWriteSql(
            """
            INSERT INTO tenants(id, name, discord_guild_id) VALUES ('tenant_chat', 'Chat', '$sampleGuild');
            INSERT INTO chat_relay_configs(tenant_id, enabled, discord_channel_id) VALUES ('tenant_chat', true, '$sampleChannel');
            """.trimIndent()
        )
    }

    @Test
    fun `봇 웹후크 자기자신 메시지 및 비허용 채널은 루프 차단되고 정상 메시지만 PUBSUB 발행되어야 한다`() = runBlocking {
        val resolver = GuildTenantResolver(jedis, readRepository)
        val bridge = ChatRelayBridge(jedis, resolver, { _, _ -> })

        // 루프 차단 검증
        assertFalse(bridge.handleDiscordMessage(sampleGuild, sampleChannel, "u1", "Bot", isBot = true, isWebhook = false, selfBotId = "self", content = "hi"))
        assertFalse(bridge.handleDiscordMessage(sampleGuild, sampleChannel, "u1", "Hook", isBot = false, isWebhook = true, selfBotId = "self", content = "hi"))
        assertFalse(bridge.handleDiscordMessage(sampleGuild, sampleChannel, "self", "Self", isBot = false, isWebhook = false, selfBotId = "self", content = "hi"))
        assertFalse(bridge.handleDiscordMessage(sampleGuild, wrongChannel, "u1", "User", isBot = false, isWebhook = false, selfBotId = "self", content = "hi"))

        // 정상 발송 검증
        var received: String? = null
        val sub = Thread {
            jedis.subscribe(object : JedisPubSub() {
                override fun onMessage(channel: String?, message: String?) {
                    received = message
                    unsubscribe()
                }
            }, RedisNamespaces.PUBSUB_CHAT_RELAY)
        }.apply { isDaemon = true; start() }
        delay(200)

        assertTrue(bridge.handleDiscordMessage(sampleGuild, sampleChannel, "u1", "Alice\nBad", isBot = false, isWebhook = false, selfBotId = "self", content = "hello\nworld"))
        sub.join(1000)
        val decoded = RuBeaconJson.default.decodeFromString<ChatRelayBroadcastMessage>(received!!)
        assertEquals("DISCORD_TO_MC", decoded.payload.direction)
        assertEquals("tenant_chat", decoded.tenantId)
        assertTrue(!decoded.payload.message.contains("\n"))
    }

    @Test
    fun `MC_TO_DISCORD 수신 시 payload channelId가 null이거나 스푸핑되어도 DB 설정 채널로만 멘션 이스케이프 발송되어야 한다`() = runBlocking {
        val sent = CopyOnWriteArrayList<Pair<String, String>>()
        val resolver = GuildTenantResolver(jedis, readRepository)
        val bridge = ChatRelayBridge(jedis, resolver, { ch, msg -> sent.add(ch to msg) })

        val spoofed = ChatRelayBroadcastMessage(
            tenantId = "tenant_chat",
            payload = ChatRelayPayload(direction = "MC_TO_DISCORD", author = "Steve", message = "ping @everyone @here", channelId = wrongChannel)
        )
        assertTrue(bridge.handlePubSubMessage(RuBeaconJson.default.encodeToString(spoofed)))
        assertEquals(1, sent.size)
        assertEquals(sampleChannel, sent.single().first, "클라이언트 스푸핑 channelId 대신 DB 설정 채널 사용")
        assertTrue(sent.single().second.contains("@\u200Beveryone"))
        assertTrue(sent.single().second.contains("@\u200Bhere"))

        // DISCORD_TO_MC 에코는 무시
        val echo = spoofed.copy(payload = spoofed.payload.copy(direction = "DISCORD_TO_MC"))
        assertFalse(bridge.handlePubSubMessage(RuBeaconJson.default.encodeToString(echo)))
        assertEquals(1, sent.size)
    }

    @Test
    fun `단일 패스 포맷 치환 및 1000자 1900자 상한 절삭이 동작해야 한다`() = runBlocking {
        assertEquals("[{message}] hello", ChatRelayBridge.renderFormat("[{author}] {message}", "{message}", "hello"))
        val longMc = "a".repeat(1500)
        assertEquals(1000, ChatRelayBridge.sanitizeForMinecraft(longMc, 1000).length)
        val sent = CopyOnWriteArrayList<Pair<String, String>>()
        val resolver = GuildTenantResolver(jedis, readRepository)
        val bridge = ChatRelayBridge(jedis, resolver, { ch, msg -> sent.add(ch to msg) })
        val longMsg = ChatRelayBroadcastMessage(
            tenantId = "tenant_chat",
            payload = ChatRelayPayload(direction = "MC_TO_DISCORD", author = "{message}", message = "b".repeat(1500))
        )
        assertTrue(bridge.handlePubSubMessage(RuBeaconJson.default.encodeToString(longMsg)))
        assertTrue(sent.single().second.startsWith("**[{message}]** "))
        assertTrue(sent.single().second.length <= 1900)
    }

    @Test
    fun `채팅 릴레이는 429 Retry-After 백오프 재시도와 연속 메시지 병합 스로틀링을 수행해야 한다`() = runBlocking {
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        val delivered = CopyOnWriteArrayList<String>()
        val resolver = GuildTenantResolver(jedis, readRepository)
        val bridge = ChatRelayBridge(
            jedis = jedis,
            resolver = resolver,
            sendToDiscord = { _, content ->
                if (attempts.incrementAndGet() == 1) {
                    throw com.rubeacon.bot.consumer.DiscordApiException(429, 20L, "rate limited")
                }
                delivered.add(content)
            },
            throttleBuffer = com.rubeacon.bot.consumer.ChannelThrottleBuffer(
                windowMs = 150L,
                maxImmediatePerWindow = 1,
                formatBatch = { it.joinToString("\n") }
            )
        )
        try {
            val base = ChatRelayBroadcastMessage(
                tenantId = "tenant_chat",
                payload = ChatRelayPayload(direction = "MC_TO_DISCORD", author = "Steve", message = "m1")
            )
            assertTrue(bridge.handlePubSubMessage(RuBeaconJson.default.encodeToString(base)))
            assertTrue(bridge.handlePubSubMessage(RuBeaconJson.default.encodeToString(base.copy(payload = base.payload.copy(message = "m2")))))
            assertTrue(bridge.handlePubSubMessage(RuBeaconJson.default.encodeToString(base.copy(payload = base.payload.copy(message = "m3")))))
            kotlinx.coroutines.delay(350L)
            assertEquals(2, delivered.size, "1건 즉시 발송(429 재시도 성공) + 2건 병합 1건 발송")
            assertTrue(delivered[1].contains("m2") && delivered[1].contains("m3"))
        } finally {
            bridge.close()
        }
    }
}
