package com.rubeacon.bot

import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.params.XAddParams

/**
 * 정규화된 Discord 이벤트를 공유 Redis Streams(stream:events:all, MAXLEN ~ 50,000)로 발행하는 컴포넌트.
 */
class DiscordEventPublisher(
    private val jedis: JedisPooled?
) {
    private val log = LoggerFactory.getLogger(DiscordEventPublisher::class.java)

    suspend fun publish(envelope: EventEnvelope): String? {
        if (jedis == null) {
            log.warn("Jedis 인스턴스가 주입되지 않아 이벤트 발행을 건너뜁니다. (eventId={})", envelope.eventId)
            return null
        }

        return withContext(Dispatchers.IO) {
            try {
                val streamKey = RedisNamespaces.STREAM_EVENTS_ALL
                val jsonString = RuBeaconJson.default.encodeToString(envelope)
                val fields = mapOf(
                    "tenant_id" to envelope.tenantId,
                    "payload" to jsonString,
                    "event_id" to envelope.eventId,
                    "event_type" to envelope.eventType,
                    "occurred_at" to envelope.occurredAt
                )
                val entryId = jedis.xadd(
                    streamKey,
                    XAddParams.xAddParams()
                        .maxLen(RedisNamespaces.STREAM_EVENTS_ALL_MAX_LEN)
                        .approximateTrimming(),
                    fields
                )
                log.info("이벤트 발행 성공: stream={}, tenant={}, eventId={}, entryId={}", streamKey, envelope.tenantId, envelope.eventId, entryId)
                entryId.toString()
            } catch (e: Exception) {
                log.error("이벤트 Redis Streams 발행 실패 (eventId={}): {}", envelope.eventId, e.message, e)
                null
            }
        }
    }
}
