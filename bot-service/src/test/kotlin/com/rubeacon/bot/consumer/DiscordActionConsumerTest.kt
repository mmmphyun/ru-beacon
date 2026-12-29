package com.rubeacon.bot.consumer

import com.rubeacon.bot.BaseBotIntegrationTest
import com.rubeacon.bot.GuildTenantResolver
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.common.transport.DiscordDeliveredBroadcastMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import redis.clients.jedis.JedisPubSub
import redis.clients.jedis.StreamEntryID
import redis.clients.jedis.params.XAddParams
import redis.clients.jedis.params.XPendingParams
import redis.clients.jedis.params.XReadGroupParams
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiscordActionConsumerTest : BaseBotIntegrationTest() {

    private class FakeRestPort(
        private val sendBehavior: suspend (DiscordSendSpec) -> String = { "msg_${System.nanoTime()}" }
    ) : DiscordRestPort {
        val sent = CopyOnWriteArrayList<DiscordSendSpec>()
        val roles = CopyOnWriteArrayList<Triple<String, String, String>>()

        override suspend fun sendMessage(spec: DiscordSendSpec): String {
            val id = sendBehavior(spec)
            sent.add(spec)
            return id
        }

        override suspend fun addRole(guildId: String, userId: String, roleId: String) {
            roles.add(Triple(guildId, userId, roleId))
        }
    }

    private fun readGroupEntries(count: Int) = run {
        val streamKey = RedisNamespaces.STREAM_DISCORD_ACTIONS
        val group = RedisNamespaces.GROUP_BOT
        runCatching { jedis.xgroupCreate(streamKey, group, StreamEntryID("0-0"), true) }
        jedis.xreadGroup(
            group, "test-consumer",
            XReadGroupParams.xReadGroupParams().count(count).block(1000),
            mapOf(streamKey to StreamEntryID.UNRECEIVED_ENTRY)
        )[0].value
    }

    @BeforeEach
    fun setUp() {
        jedis.flushAll()
        execWriteSql("DELETE FROM discord_panels; DELETE FROM chat_relay_configs; DELETE FROM tenants;")
    }

    @Test
    fun `동일 correlation_id 라도 서로 다른 node_id 는 모두 발송되고 동일 node_id 만 중복 차단되어야 한다`() = runBlocking {
        val port = FakeRestPort()
        val consumer = DiscordActionConsumer(jedis = jedis, restPort = port)
        val streamKey = RedisNamespaces.STREAM_DISCORD_ACTIONS

        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("action" to "SEND_MESSAGE", "channel_id" to "112233445566778899", "content" to "첫번째", "correlation_id" to "corr_multi", "node_id" to "node_1"))
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("action" to "SEND_MESSAGE", "channel_id" to "112233445566778899", "content" to "두번째", "correlation_id" to "corr_multi", "node_id" to "node_2"))
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("action" to "SEND_MESSAGE", "channel_id" to "112233445566778899", "content" to "중복", "correlation_id" to "corr_multi", "node_id" to "node_1"))

        consumer.processEntries(readGroupEntries(3))
        assertEquals(2, port.sent.size, "node_1과 node_2는 각각 발송되고 node_1 중복만 차단되어야 함")
        assertEquals("1", jedis.get("idemp:discord:action:corr_multi:node_1"))
        assertEquals("1", jedis.get("idemp:discord:action:corr_multi:node_2"))
        assertEquals(0, jedis.xpending(streamKey, RedisNamespaces.GROUP_BOT, XPendingParams.xPendingParams().count(10)).size)
    }

    @Test
    fun `SEND_EMBED 는 Embed 메타데이터를 ACK PubSub에 실어 보내고 PUBLISH_PANEL 은 모달 캐시를 워밍해야 한다`() = runBlocking {
        val port = FakeRestPort { "msg_embed_42" }
        val consumer = DiscordActionConsumer(jedis = jedis, restPort = port)
        var ackJson: String? = null
        val sub = Thread {
            jedis.subscribe(object : JedisPubSub() {
                override fun onMessage(channel: String?, message: String?) {
                    ackJson = message
                    unsubscribe()
                }
            }, RedisNamespaces.PUBSUB_DISCORD_DELIVERED)
        }.apply { isDaemon = true; start() }
        delay(200)

        consumer.processSingleAction(
            mapOf(
                "action" to "SEND_EMBED",
                "tenant_id" to "tenant_demo",
                "channel_id" to "112233445566778899",
                "channel_name" to "#알림",
                "embed_title" to "레벨업",
                "embed_description" to "30레벨 달성",
                "embed_color" to "5793266",
                "embed_fields_json" to """[{"name":"월드","value":"world","inline":true}]""",
                "correlation_id" to "corr_embed_1",
                "node_id" to "n_embed",
                "event_id" to "evt_1",
                "player_name" to "Steve"
            )
        )
        sub.join(1000)
        assertNotNull(ackJson)
        val decoded = RuBeaconJson.default.decodeFromString<DiscordDeliveredBroadcastMessage>(ackJson!!)
        assertEquals("msg_embed_42", decoded.payload.messageId)
        assertEquals("레벨업", decoded.payload.embedTitle)
        assertEquals(5793266, decoded.payload.embedColor)
        assertEquals(1, decoded.payload.embedFields.size)

        // PUBLISH_PANEL 모달 캐시 워밍 검증
        consumer.processSingleAction(
            mapOf(
                "action" to "PUBLISH_PANEL",
                "tenant_id" to "tenant_demo",
                "channel_id" to "112233445566778899",
                "embed_title" to "출석 패널",
                "embed_description" to "버튼 클릭",
                "embed_color" to "5793266",
                "buttons_json" to """[{"customId":"btn_apply","label":"신청","style":"PRIMARY"}]""",
                "modal_schema_json" to """{"customId":"modal_apply","title":"신청서","fields":[{"customId":"nick","label":"닉네임","style":"SHORT","required":true}]}"""
            )
        )
        assertNotNull(jedis.get(GuildTenantResolver.panelModalKey("tenant_demo", "btn_apply")))
    }

    @Test
    fun `채널당 5초 4건 초과 메시지는 요약 1건으로 병합 발송되고 PUBLISH_PANEL 은 병합되지 않아야 한다`() = runBlocking {
        val port = FakeRestPort()
        val throttledCount = AtomicInteger(0)
        val throttle = ChannelThrottleBuffer(windowMs = 250L, maxImmediatePerWindow = 4)
        val consumer = DiscordActionConsumer(
            jedis = jedis,
            restPort = port,
            throttleBuffer = throttle,
            onThrottled = { throttledCount.incrementAndGet() }
        )
        val ch = "112233445566778899"
        repeat(7) { i ->
            consumer.processSingleAction(
                mapOf("action" to "SEND_MESSAGE", "channel_id" to ch, "content" to "msg-$i", "correlation_id" to "c_$i")
            )
        }
        // PUBLISH_PANEL은 병합 제외로 즉시 발송
        consumer.processSingleAction(
            mapOf("action" to "PUBLISH_PANEL", "channel_id" to ch, "embed_title" to "패널", "buttons_json" to """[{"customId":"b1","label":"L","style":"PRIMARY"}]""")
        )
        assertEquals(3, throttledCount.get())
        assertEquals(5, port.sent.size, "즉시 4건 + 패널 1건")

        delay(400)
        assertEquals(6, port.sent.size, "윈도우 종료 후 요약 병합 1건 추가 발송")
        assertTrue(port.sent.last().content!!.contains("3건이 병합"))
        throttle.close()
    }

    @Test
    fun `429 Retry-After 재시도 성공, 3회 연속 실패 시 멱등키 해제 및 Pending 유지, 404 영구 오류 DLQ 격리 검증`() = runBlocking {
        val streamKey = RedisNamespaces.STREAM_DISCORD_ACTIONS
        // 1) 429 2회 후 3회차 성공
        val attempts = AtomicInteger(0)
        val retryPort = FakeRestPort {
            if (attempts.incrementAndGet() <= 2) throw DiscordApiException(429, 20L, "rate limited")
            "msg_ok"
        }
        val rateLimitedHits = AtomicInteger(0)
        val retryConsumer = DiscordActionConsumer(
            jedis = jedis, restPort = retryPort, maxRetryAttempts = 3, baseBackoffMs = 10L,
            onRateLimited = { rateLimitedHits.incrementAndGet() }
        )
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("action" to "SEND_MESSAGE", "channel_id" to "112233445566778899", "content" to "retry", "correlation_id" to "c_retry", "node_id" to "n1"))
        retryConsumer.processEntries(readGroupEntries(1))
        assertEquals(3, attempts.get())
        assertEquals(2, rateLimitedHits.get())
        assertEquals(0, jedis.xpending(streamKey, RedisNamespaces.GROUP_BOT, XPendingParams.xPendingParams().count(10)).size)

        // 2) 429 연속 실패 -> 멱등키 해제 + Pending 유지
        val always429 = FakeRestPort { throw DiscordApiException(429, 10L, "still limited") }
        val failConsumer = DiscordActionConsumer(jedis = jedis, restPort = always429, maxRetryAttempts = 2, baseBackoffMs = 10L)
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("action" to "SEND_MESSAGE", "channel_id" to "112233445566778899", "content" to "fail429", "correlation_id" to "c_fail429", "node_id" to "n1"))
        failConsumer.processEntries(readGroupEntries(1))
        assertNull(jedis.get("idemp:discord:action:c_fail429:n1"), "429 최종 실패 시 멱등키가 해제되어야 함")
        assertEquals(1, jedis.xpending(streamKey, RedisNamespaces.GROUP_BOT, XPendingParams.xPendingParams().count(10)).size)

        // 3) 404 영구 오류 -> DLQ 기록 + XACK
        val always404 = FakeRestPort { throw DiscordApiException(404, null, "channel not found") }
        val dlqHits = AtomicInteger(0)
        val dlqConsumer = DiscordActionConsumer(jedis = jedis, restPort = always404, onDlq = { dlqHits.incrementAndGet() })
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("action" to "SEND_MESSAGE", "channel_id" to "112233445566778899", "content" to "gone", "correlation_id" to "c_404", "node_id" to "n1"))
        dlqConsumer.processEntries(readGroupEntries(1))
        assertEquals(1, dlqHits.get())
        assertEquals(1L, jedis.xlen(RedisNamespaces.STREAM_EVENTS_DLQ))
        // Pending에는 직전 429 1건만 남아야 함
        assertEquals(1, jedis.xpending(streamKey, RedisNamespaces.GROUP_BOT, XPendingParams.xPendingParams().count(10)).size)
    }

    @Test
    fun `ADD_ROLE 및 ADMIN_2FA_MONITOR 액션이 정상 실행되어야 한다`() = runBlocking {
        val sampleGuild = "555666777888999000"
        val sampleUser = "666777888999000111"
        val sampleRole = "777888999000111222"
        execWriteSql("INSERT INTO tenants(id, name, discord_guild_id) VALUES ('tenant_role', 'R', '$sampleGuild');")

        val port = FakeRestPort()
        val resolver = GuildTenantResolver(jedis, readRepository)
        val consumer = DiscordActionConsumer(jedis = jedis, restPort = port, resolver = resolver)

        consumer.processSingleAction(
            mapOf("action" to "ADD_ROLE", "tenant_id" to "tenant_role", "user_id" to sampleUser, "role_id" to sampleRole)
        )
        assertEquals(listOf(Triple(sampleGuild, sampleUser, sampleRole)), port.roles)

        jedis.setex(RedisNamespaces.discordGuildChannelsKey(sampleGuild), 300, """[{"id":"888999000111222333","name":"admin","type":0}]""")
        consumer.processSingleAction(
            mapOf(
                "action" to "ADMIN_2FA_MONITOR",
                "tenant_id" to "tenant_role",
                "channel_id" to "888999000111222333",
                "player_name" to "Admin@everyone",
                "player_uuid" to "00000000-0000-0000-0000-000000000001",
                "world" to "world",
                "instance_id" to "survival-01",
                "is_linked" to "false"
            )
        )
        assertEquals(1, port.sent.size)
        assertEquals(0xF59E0B, port.sent.single().embedColor)
        assertTrue(port.sent.single().embedFields.first().value.contains("@\u200Beveryone"))
    }

    @Test
    fun `ADD_ROLE 교차 테넌트 guild_id 스푸핑은 DLQ 격리되고 maxDeliveries 초과 5xx 및 필드 멘션 이스케이프와 스로틀 상한이 동작해야 한다`() = runBlocking {
        val sampleGuild = "555666777888999000"
        val spoofGuild = "999888777666555444"
        val sampleUser = "666777888999000111"
        val sampleRole = "777888999000111222"
        execWriteSql("INSERT INTO tenants(id, name, discord_guild_id) VALUES ('tenant_idor', 'I', '$sampleGuild');")

        val port = FakeRestPort()
        val resolver = GuildTenantResolver(jedis, readRepository)
        val consumer = DiscordActionConsumer(jedis = jedis, restPort = port, resolver = resolver)
        val streamKey = RedisNamespaces.STREAM_DISCORD_ACTIONS

        // 1) ADD_ROLE guild_id 스푸핑 -> DLQ 격리 & 역할 미부여
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("action" to "ADD_ROLE", "tenant_id" to "tenant_idor", "guild_id" to spoofGuild, "user_id" to sampleUser, "role_id" to sampleRole, "correlation_id" to "c_idor", "node_id" to "n1"))
        consumer.processEntries(readGroupEntries(1))
        assertTrue(port.roles.isEmpty())
        assertEquals(1L, jedis.xlen(RedisNamespaces.STREAM_EVENTS_DLQ))

        // 2) 동일 correlation_id + 상이한 워크플로우 node_id(wf_1:n1, wf_2:n1) 비충돌
        jedis.setex(RedisNamespaces.discordGuildChannelsKey(sampleGuild), 300, """[{"id":"112233445566778899","name":"general","type":0}]""")
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("action" to "SEND_MESSAGE", "tenant_id" to "tenant_idor", "channel_id" to "112233445566778899", "content" to "w1", "correlation_id" to "c_wf", "node_id" to "wf_1:n1"))
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("action" to "SEND_MESSAGE", "tenant_id" to "tenant_idor", "channel_id" to "112233445566778899", "content" to "w2", "correlation_id" to "c_wf", "node_id" to "wf_2:n1"))
        consumer.processEntries(readGroupEntries(2))
        assertEquals(2, port.sent.size)

        // 3) SEND_EMBED 필드 멘션 이스케이프
        consumer.processSingleAction(
            mapOf(
                "action" to "SEND_EMBED",
                "tenant_id" to "tenant_idor",
                "channel_id" to "112233445566778899",
                "embed_title" to "제목",
                "embed_fields_json" to """[{"name":"@here","value":"@everyone 테스트","inline":false}]"""
            )
        )
        val lastEmbed = port.sent.last()
        assertTrue(lastEmbed.embedFields.single().name.contains("@\u200Bhere"))
        assertTrue(lastEmbed.embedFields.single().value.contains("@\u200Beveryone"))

        // 4) 5xx maxDeliveries 초과 -> DLQ 격리 및 XACK
        val always500 = FakeRestPort { throw DiscordApiException(503, null, "unavailable") }
        val dlqConsumer = DiscordActionConsumer(jedis = jedis, restPort = always500, maxRetryAttempts = 1, baseBackoffMs = 5L, maxDeliveries = 1)
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("action" to "SEND_MESSAGE", "channel_id" to "112233445566778899", "content" to "err500", "correlation_id" to "c_500", "node_id" to "n1"))
        dlqConsumer.processEntries(readGroupEntries(1))
        assertEquals(2L, jedis.xlen(RedisNamespaces.STREAM_EVENTS_DLQ))
        assertEquals(0, jedis.xpending(streamKey, RedisNamespaces.GROUP_BOT, XPendingParams.xPendingParams().count(10)).size)

        // 5) Retry-After 헤더 초 단위 파싱 및 10초 캡, NaN/Infinity 차단
        assertEquals(1500L, parseRetryAfterHeader("1.5"))
        assertEquals(10_000L, parseRetryAfterHeader("60"))
        assertNull(parseRetryAfterHeader("invalid"))
        assertNull(parseRetryAfterHeader("NaN"))
        assertNull(parseRetryAfterHeader("Infinity"))

        // 5b) DLQ xadd 실패(WRONGTYPE) 시 idempKey 해제 + onDlq 미증가 + Pending 유지
        jedis.del(RedisNamespaces.STREAM_EVENTS_DLQ)
        jedis.set(RedisNamespaces.STREAM_EVENTS_DLQ, "not-a-stream")
        val dlqCount = AtomicInteger(0)
        val dlqFailConsumer = DiscordActionConsumer(jedis = jedis, restPort = always500, maxRetryAttempts = 0, baseBackoffMs = 5L, maxDeliveries = 1, onDlq = { dlqCount.incrementAndGet() })
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("action" to "SEND_MESSAGE", "channel_id" to "112233445566778899", "content" to "dlqfail", "correlation_id" to "c_dlqfail", "node_id" to "n1"))
        dlqFailConsumer.processEntries(readGroupEntries(1))
        assertEquals(0, dlqCount.get(), "DLQ 적재 실패 시 onDlq 카운터가 증가하지 않아야 함")
        assertNull(jedis.get("idemp:discord:action:c_dlqfail:n1"), "DLQ 적재 실패 시 idempKey가 해제되어야 함")
        assertEquals(1, jedis.xpending(streamKey, RedisNamespaces.GROUP_BOT, XPendingParams.xPendingParams().count(10)).size)
        jedis.del(RedisNamespaces.STREAM_EVENTS_DLQ)

        // 6) ChannelThrottleBuffer maxChannels 상한 및 만료 정리
        var fakeNow = 0L
        val buf = ChannelThrottleBuffer(windowMs = 100L, maxImmediatePerWindow = 1, maxChannels = 1, nowMs = { fakeNow })
        assertTrue(buf.tryAcquireImmediate("ch1"))
        assertTrue(!buf.tryAcquireImmediate("ch2"), "상한 도달 시 신규 채널 차단")
        fakeNow = 200L
        assertTrue(buf.tryAcquireImmediate("ch2"), "만료 채널 정리 후 신규 채널 허용")
        buf.close()

        // 7) 크로스 길드 channel_id 하이재킹 DLQ 거부 및 원본 payload 보존 (C-02, L-02)
        jedis.del(RedisNamespaces.STREAM_EVENTS_DLQ)
        jedis.setex("rubeacon:tenant-guild:tenant_owner_a", 300, "100000000000000001")
        jedis.setex(RedisNamespaces.discordChannelGuildKey("999999999999999999"), 300, "200000000000000002")
        val chResolver = com.rubeacon.bot.GuildTenantResolver(jedis, readRepository)
        val hijackConsumer = DiscordActionConsumer(jedis = jedis, restPort = FakeRestPort(), resolver = chResolver)
        val sentSpy = java.util.concurrent.atomic.AtomicInteger(0)
        val hijackPort = object : DiscordRestPort {
            override suspend fun sendMessage(spec: DiscordSendSpec): String {
                sentSpy.incrementAndGet()
                return "msg_should_not_send"
            }
            override suspend fun addRole(guildId: String, userId: String, roleId: String) = Unit
            override suspend fun getChannelGuildId(channelId: String): String = "200000000000000002"
        }
        val spyConsumer = DiscordActionConsumer(jedis = jedis, restPort = hijackPort, resolver = chResolver)
        jedis.xadd(
            streamKey,
            XAddParams.xAddParams(),
            mapOf(
                "action" to "SEND_MESSAGE",
                "tenant_id" to "tenant_owner_a",
                "channel_id" to "999999999999999999",
                "content" to "hijack",
                "correlation_id" to "c_hijack_ch",
                "node_id" to "n1"
            )
        )
        spyConsumer.processEntries(readGroupEntries(1))
        assertEquals(0, sentSpy.get(), "타 길드 채널 하이재킹은 발송되지 않아야 합니다")
        val dlqEntries = jedis.xrange(RedisNamespaces.STREAM_EVENTS_DLQ, "-", "+")
        assertEquals(1, dlqEntries.size)
        assertTrue(dlqEntries[0].fields["payload"]?.contains("999999999999999999") == true, "DLQ에 원본 payload가 보존되어야 합니다")
        assertTrue(hijackConsumer !== spyConsumer)
    }
}
