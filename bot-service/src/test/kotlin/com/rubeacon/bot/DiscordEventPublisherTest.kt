package com.rubeacon.bot

import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import redis.clients.jedis.StreamEntryID
import redis.clients.jedis.params.XReadParams
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class DiscordEventPublisherTest : BaseBotIntegrationTest() {

    private lateinit var publisher: DiscordEventPublisher

    @BeforeEach
    fun setUp() {
        jedis.del(RedisNamespaces.STREAM_EVENTS_ALL)
        publisher = DiscordEventPublisher(jedis)
    }

    @Test
    fun `publish should write event to shared stream_events_all with tenant_id`() = runBlocking {
        val tenantId = "tenant_${UUID.randomUUID().toString().take(6)}"
        val envelope = DiscordEventNormalizer.normalizeCommand(
            tenantId = tenantId,
            userId = "user_111",
            commandName = "verify",
            options = mapOf("code" to "123456")
        )

        val entryId = publisher.publish(envelope)
        assertNotNull(entryId)

        val streamKey = RedisNamespaces.STREAM_EVENTS_ALL
        assertEquals(1L, jedis.xlen(streamKey))

        val readResult = jedis.xread(XReadParams.xReadParams().count(1), mapOf(streamKey to StreamEntryID("0-0")))
        assertNotNull(readResult)
        val entry = readResult[0].value[0]
        assertEquals(tenantId, entry.fields["tenant_id"])
        assertEquals(envelope.eventId, entry.fields["event_id"])
        assertEquals("discord.command.executed", entry.fields["event_type"])

        val decoded = RuBeaconJson.default.decodeFromString<EventEnvelope>(entry.fields["payload"]!!)
        assertEquals(envelope.eventId, decoded.eventId)
        assertEquals(tenantId, decoded.tenantId)
    }

    @Test
    fun `유저 인터랙션 쿨다운과 테넌트 일일 쿼터 초과 드롭이 동작해야 한다`() = runBlocking {
        val tenantId = "tenant_q_${UUID.randomUUID().toString().take(6)}"
        val blocked = java.util.concurrent.atomic.AtomicInteger(0)
        val limitedPublisher = DiscordEventPublisher(
            jedis = jedis,
            dailyEventQuotaLimit = 2L,
            onDailyQuotaBlocked = { blocked.incrementAndGet() }
        )
        // 쿨다운 확인
        kotlin.test.assertTrue(limitedPublisher.tryAcquireInteractionCooldown(tenantId, "u1", cooldownSec = 10L))
        kotlin.test.assertFalse(limitedPublisher.tryAcquireInteractionCooldown(tenantId, "u1", cooldownSec = 10L))
        // 일일 쿼터(2건) 초과 시 3번째는 null 반환
        val e1 = DiscordEventNormalizer.normalizeCommand(tenantId, "u1", "attend", emptyMap(), "i1")
        assertNotNull(limitedPublisher.publish(e1))
        assertNotNull(limitedPublisher.publish(e1.copy(eventId = "ev2", correlationId = "c2", idempotencyKey = "k2")))
        kotlin.test.assertNull(limitedPublisher.publish(e1.copy(eventId = "ev3", correlationId = "c3", idempotencyKey = "k3")))
        assertEquals(1, blocked.get())
    }
}
