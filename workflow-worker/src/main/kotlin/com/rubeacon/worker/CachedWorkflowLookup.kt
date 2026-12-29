package com.rubeacon.worker

import com.github.benmanes.caffeine.cache.Caffeine
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.worker.db.WorkflowVersions
import com.rubeacon.worker.engine.ActiveWorkflow
import com.rubeacon.worker.engine.TarjanCycleDetector
import com.rubeacon.worker.engine.WorkflowDefinition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.JedisPubSub
import java.time.Duration

/**
 * 테넌트 단위 Caffeine 캐시 기반 다중 워크플로우 조회 및 Pub/Sub 즉시 무효화기.
 *
 * 동일 (tenant_id, event_type)에 활성화된 모든 워크플로우를 반환하며,
 * trigger.filters(custom_id 등) 일치 여부로 필터링함.
 */
class CachedWorkflowLookup(
    private val database: Database,
    private val json: Json = Json { ignoreUnknownKeys = true },
    maxSize: Long = 10_000,
    expireDuration: Duration = Duration.ofMinutes(5),
    private val onCacheMiss: (() -> Unit)? = null
) {
    private val log = LoggerFactory.getLogger(CachedWorkflowLookup::class.java)

    // 테넌트 ID -> (eventType -> 활성 워크플로우 목록). 빈 맵도 캐싱해 Cache Penetration 방지.
    private val cache = Caffeine.newBuilder()
        .maximumSize(maxSize)
        .expireAfterWrite(expireDuration)
        .build<String, Map<String, List<ActiveWorkflow>>>()

    @Volatile
    private var invalidationPubSub: JedisPubSub? = null

    /**
     * 테넌트 ID, 이벤트 타입 및 페이로드 필터에 매칭되는 모든 활성 워크플로우 반환.
     */
    suspend fun lookupAll(
        eventType: String,
        tenantId: String,
        payload: JsonObject = buildJsonObject {}
    ): List<ActiveWorkflow> {
        val cached = cache.getIfPresent(tenantId)
        val byEventType = cached ?: withContext(Dispatchers.IO) {
            cache.get(tenantId) {
                onCacheMiss?.invoke()
                loadTenantWorkflows(tenantId)
            }
        } ?: emptyMap()

        val candidates = byEventType[eventType] ?: return emptyList()
        return candidates.filter { matchesFilters(it.definition.trigger.filters, payload) }
    }

    operator fun invoke(
        eventType: String,
        tenantId: String,
        payload: JsonObject = buildJsonObject {}
    ): List<ActiveWorkflow> {
        val byEventType = cache.get(tenantId) {
            onCacheMiss?.invoke()
            loadTenantWorkflows(tenantId)
        } ?: emptyMap()
        val candidates = byEventType[eventType] ?: return emptyList()
        return candidates.filter { matchesFilters(it.definition.trigger.filters, payload) }
    }

    private fun loadTenantWorkflows(tenantId: String): Map<String, List<ActiveWorkflow>> {
        val grouped = mutableMapOf<String, MutableList<ActiveWorkflow>>()
        transaction(database) {
            WorkflowVersions.selectAll().where {
                (WorkflowVersions.tenantId eq tenantId) and (WorkflowVersions.status eq "ACTIVE")
            }.forEach { row ->
                val workflowId = row[WorkflowVersions.workflowId]
                val defJson = row[WorkflowVersions.definition]
                try {
                    val def = json.decodeFromString<WorkflowDefinition>(defJson)
                    // 캐시 적재 시점에 1회만 Tarjan 사이클 검증 수행 (L-02)
                    TarjanCycleDetector.validate(def)
                    grouped.getOrPut(def.trigger.eventType) { mutableListOf() }
                        .add(ActiveWorkflow(workflowId = workflowId, definition = def, cycleValidated = true))
                } catch (e: Exception) {
                    log.error("워크플로우 적재/검증 실패 (tenant: {}, workflowId: {}): {}", tenantId, workflowId, e.message)
                }
            }
        }
        return grouped
    }

    internal fun matchesFilters(filters: Map<String, String>, payload: JsonObject): Boolean {
        if (filters.isEmpty()) return true
        return filters.all { (key, expected) ->
            val actual = payload[key]?.jsonPrimitive?.contentOrNull
                ?: if (key == "custom_id") payload["modal_id"]?.jsonPrimitive?.contentOrNull else null
            actual != null && actual.equals(expected, ignoreCase = true)
        }
    }

    /**
     * 워크플로우 배포/수정/토글/삭제 Pub/Sub 구독 루프 기동 (지수 백오프 1s-30s 재연결).
     */
    fun startInvalidationSubscriber(scope: CoroutineScope, jedis: JedisPooled): Job {
        return scope.launch(Dispatchers.IO) {
            var backoffMs = 1_000L
            while (isActive) {
                val pubSub = object : JedisPubSub() {
                    override fun onSubscribe(channel: String?, subscribedChannels: Int) {
                        backoffMs = 1_000L
                        log.info("워크플로우 캐시 무효화 Pub/Sub 구독 완료: channel={}", channel)
                    }

                    override fun onMessage(channel: String?, message: String?) {
                        if (channel != RedisNamespaces.PUBSUB_WORKFLOW_INVALIDATE) return
                        handleInvalidationMessage(message)
                    }
                }
                invalidationPubSub = pubSub
                try {
                    jedis.subscribe(pubSub, RedisNamespaces.PUBSUB_WORKFLOW_INVALIDATE)
                } catch (e: CancellationException) {
                    runCatching { pubSub.unsubscribe() }
                    throw e
                } catch (e: Exception) {
                    if (!isActive) break
                    log.warn("워크플로우 무효화 Pub/Sub 단절, {}ms 후 재연결 시도: {}", backoffMs, e.message)
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2L).coerceAtMost(30_000L)
                }
            }
        }
    }

    fun stopInvalidationSubscriber() {
        runCatching { invalidationPubSub?.unsubscribe() }
        invalidationPubSub = null
    }

    internal fun handleInvalidationMessage(message: String?) {
        if (message.isNullOrBlank()) {
            invalidateAll()
            return
        }
        try {
            val obj = json.parseToJsonElement(message).jsonObject
            val tenantId = obj["tenant_id"]?.jsonPrimitive?.contentOrNull
            if (!tenantId.isNullOrBlank()) {
                invalidateTenant(tenantId)
                log.debug("워크플로우 캐시 테넌트 무효화 완료: tenantId={}", tenantId)
            } else {
                invalidateAll()
            }
        } catch (e: Exception) {
            log.warn("워크플로우 무효화 메시지 파싱 실패 -> 전체 무효화 수행: {}", e.message)
            invalidateAll()
        }
    }

    fun invalidateTenant(tenantId: String) {
        cache.invalidate(tenantId)
    }

    /**
     * 하위 호환용 무효화 메서드. 테넌트 단위 캐시 전체를 무효화함.
     */
    @Suppress("UNUSED_PARAMETER")
    fun invalidate(tenantId: String, eventType: String) {
        invalidateTenant(tenantId)
    }

    fun invalidateAll() {
        cache.invalidateAll()
    }

    fun estimatedSize(): Long = cache.estimatedSize()
}
