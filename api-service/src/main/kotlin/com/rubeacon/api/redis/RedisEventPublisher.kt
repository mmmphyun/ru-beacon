package com.rubeacon.api.redis

import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.common.transport.ChatRelayBroadcastMessage
import com.rubeacon.common.transport.ChatRelayPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.params.XAddParams
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * 수신된 비즈니스 이벤트를 공유 Redis Streams(`stream:events:all`)로 발행하는 프로듀서.
 * DEC-087에 따라 MAXLEN ~ 50,000 상한 및 일일 이벤트 하드 쿼터를 적용함.
 */
class RedisEventPublisher(private val jedis: JedisPooled) {
    private val log = LoggerFactory.getLogger(RedisEventPublisher::class.java)

    companion object {
        private val LUA_DAILY_QUOTA = """
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
                redis.call('EXPIRE', KEYS[1], ARGV[2])
            end
            if current > tonumber(ARGV[1]) then
                return 0
            end
            return 1
        """.trimIndent()
    }

    /**
     * 공유 이벤트 스트림(`stream:events:all`)에 직렬화된 이벤트를 발행함.
     * EventEnvelope.tenant_id 및 스트림 필드 tenant_id로 논리 격리함.
     */
    suspend fun publishEvent(tenantId: String, payloadJson: String): String = withContext(Dispatchers.IO) {
        val params = XAddParams.xAddParams()
            .maxLen(RedisNamespaces.STREAM_EVENTS_ALL_MAX_LEN)
            .approximateTrimming()

        val fields = mapOf(
            "tenant_id" to tenantId,
            "payload" to payloadJson
        )
        val entryId = jedis.xadd(RedisNamespaces.STREAM_EVENTS_ALL, params, fields)
        entryId.toString()
    }

    /**
     * 테넌트 일일 인입 이벤트 하드 쿼터를 원자적으로 차감함 (기본 5,000건/일, UTC 기준, TTL 26시간).
     * Redis 일시 장애 시 Fail-Open으로 통과함.
     */
    suspend fun tryConsumeDailyEventQuota(
        tenantId: String,
        dailyLimit: Long = 5_000L
    ): Boolean = withContext(Dispatchers.IO) {
        val key = RedisNamespaces.dailyEventQuotaKey(tenantId, LocalDate.now(ZoneOffset.UTC).toString())
        try {
            val allowed = jedis.eval(
                LUA_DAILY_QUOTA,
                listOf(key),
                listOf(dailyLimit.toString(), RedisNamespaces.DAILY_EVENT_QUOTA_TTL_SECONDS.toString())
            ) as Long
            allowed == 1L
        } catch (e: Exception) {
            log.warn("일일 이벤트 쿼터 Redis 조회 실패 (Fail-Open 통과): tenantId={}, error={}", tenantId, e.message)
            true
        }
    }

    /**
     * 마인크래프트 ↔ Discord 양방향 채팅 릴레이 메시지를 Pub/Sub으로 발행함.
     */
    suspend fun publishChatRelay(
        tenantId: String,
        instanceId: String?,
        payload: ChatRelayPayload
    ): Unit = withContext(Dispatchers.IO) {
        val msg = ChatRelayBroadcastMessage(
            tenantId = tenantId,
            instanceId = instanceId,
            payload = payload
        )
        jedis.publish(RedisNamespaces.PUBSUB_CHAT_RELAY, RuBeaconJson.default.encodeToString(msg))
    }

    /**
     * 워크플로우 배포·수정·토글·삭제 시 모든 workflow-worker 로컬 캐시 무효화를 브로드캐스트함.
     * 반드시 DB 트랜잭션 커밋 이후 외부에서 호출해야 함.
     */
    fun publishWorkflowInvalidate(tenantId: String, workflowId: String) {
        try {
            val payload = buildJsonObject {
                put("tenant_id", tenantId)
                put("workflow_id", workflowId)
            }.toString()
            jedis.publish(RedisNamespaces.PUBSUB_WORKFLOW_INVALIDATE, payload)
        } catch (e: Exception) {
            log.warn("워크플로우 캐시 무효화 Pub/Sub 발행 실패: tenantId={}, workflowId={}, error={}", tenantId, workflowId, e.message)
        }
    }

    /**
     * 마인크래프트 인스턴스에서 회신된 명령어 실행 결과를 결과 스트림(`stream:commands:result`)에 발행함.
     *
     * @param requestId 실행 요청 ID
     * @param success 명령어 실행 성공 여부
     * @param output 실행 콘솔 출력 또는 오류 메시지
     * @param traceId 추적 ID
     * @param instanceId 응답을 보낸 마인크래프트 인스턴스 ID
     * @return Redis Stream Entry ID
     */
    suspend fun publishCommandResult(
        requestId: String,
        success: Boolean,
        output: String,
        traceId: String,
        instanceId: String
    ): String = withContext(Dispatchers.IO) {
        val params = XAddParams.xAddParams()
            .maxLen(RedisNamespaces.STREAM_MAX_LEN)
            .approximateTrimming()

        val fields = mapOf(
            "request_id" to requestId,
            "success" to success.toString(),
            "output" to output,
            "trace_id" to traceId,
            "instance_id" to instanceId,
            "timestamp" to System.currentTimeMillis().toString()
        )
        val entryId = jedis.xadd(RedisNamespaces.STREAM_COMMANDS_RESULT, params, fields)
        entryId.toString()
    }

    /**
     * 마인크래프트 인스턴스의 실시간 생존 상태(Presence)를 Redis에 TTL 갱신으로 기록함.
     * 고빈도 PING 수신 시 매번 PostgreSQL을 갱신하는 부하를 차단함 (결함 8 해결).
     */
    suspend fun recordHeartbeat(
        instanceId: String,
        ttlSeconds: Long = RedisNamespaces.HEARTBEAT_TTL_SECONDS
    ): Unit = withContext(Dispatchers.IO) {
        val key = RedisNamespaces.instanceHeartbeatKey(instanceId)
        jedis.setex(key, ttlSeconds, System.currentTimeMillis().toString())
    }

    /**
     * 세션 종료 시 인스턴스 생존 상태 키를 즉시 삭제함.
     */
    suspend fun clearHeartbeat(instanceId: String): Unit = withContext(Dispatchers.IO) {
        val key = RedisNamespaces.instanceHeartbeatKey(instanceId)
        jedis.del(key)
    }

    /**
     * Discord 액션(버튼 패널 게시 등)을 stream:discord:actions 스트림에 발행함.
     */
    suspend fun publishDiscordAction(fields: Map<String, String>): String = withContext(Dispatchers.IO) {
        val params = XAddParams.xAddParams()
            .maxLen(RedisNamespaces.STREAM_MAX_LEN)
            .approximateTrimming()
        jedis.xadd(RedisNamespaces.STREAM_DISCORD_ACTIONS, params, fields).toString()
    }
}

