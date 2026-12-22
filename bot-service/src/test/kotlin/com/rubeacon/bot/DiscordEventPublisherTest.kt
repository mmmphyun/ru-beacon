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
}
