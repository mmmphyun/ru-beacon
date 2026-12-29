package com.rubeacon.bot

import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.params.SetParams
import redis.clients.jedis.params.XAddParams
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * 정규화된 Discord 이벤트를 공유 Redis Streams(stream:events:all, MAXLEN ~ 50,000)로 발행하는 컴포넌트.
 * 유저별 인터랙션 쿨다운 및 공통 일일 이벤트 쿼터(H-10)를 적용함.
 */
class DiscordEventPublisher(
    private val jedis: JedisPooled?,
    private val dailyEventQuotaLimit: Long = 5_000L,
    private val onDailyQuotaBlocked: () -> Unit = {}
) {
    private val log = LoggerFactory.getLogger(DiscordEventPublisher::class.java)

    suspend fun tryAcquireInteractionCooldown(
        tenantId: String,
        userId: String,
        cooldownSec: Long = 3L
    ): Boolean {
        val pool = jedis ?: return true
        val key = RedisNamespaces.botInteractionCooldownKey(tenantId, userId)
        return withContext(Dispatchers.IO) {
            runCatching {
                pool.set(key, "1", SetParams.setParams().nx().ex(cooldownSec.coerceAtLeast(1L))) == "OK"
            }.onFailure {
                log.warn("봇 인터랙션 쿨다운 조회 실패 (Fail-Open): {}", it.message)
            }.getOrDefault(true)
        }
    }

    suspend fun publish(envelope: EventEnvelope): String? {
        if (jedis == null) {
            log.warn("Jedis 인스턴스가 주입되지 않아 이벤트 발행을 건너뜁니다. (eventId={})", envelope.eventId)
            return null
        }

        return withContext(Dispatchers.IO) {
            try {
                val quotaKey = RedisNamespaces.dailyEventQuotaKey(
                    envelope.tenantId,
                    LocalDate.now(ZoneOffset.UTC).toString()
                )
                val quotaOk = runCatching {
                    jedis.eval(
                        RedisNamespaces.LUA_DAILY_QUOTA,
                        listOf(quotaKey),
                        listOf(dailyEventQuotaLimit.toString(), RedisNamespaces.DAILY_EVENT_QUOTA_TTL_SECONDS.toString())
                    ) == 1L
                }.getOrDefault(true)
                if (!quotaOk) {
                    onDailyQuotaBlocked()
                    log.warn("봇 이벤트 일일 쿼터 초과 드롭: tenant={}, limit={}", envelope.tenantId, dailyEventQuotaLimit)
                    return@withContext null
                }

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
