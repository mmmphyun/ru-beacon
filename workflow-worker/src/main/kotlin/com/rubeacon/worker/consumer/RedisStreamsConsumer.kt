package com.rubeacon.worker.consumer

import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.worker.engine.ActiveWorkflow
import com.rubeacon.worker.engine.DagWorkflowDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.StreamEntryID
import redis.clients.jedis.exceptions.JedisDataException
import redis.clients.jedis.params.SetParams
import redis.clients.jedis.params.XAddParams
import redis.clients.jedis.params.XAutoClaimParams
import redis.clients.jedis.params.XPendingParams
import redis.clients.jedis.params.XReadGroupParams
import redis.clients.jedis.resps.StreamEntry
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Redis Streams 공유 이벤트(`stream:events:all`) 소비 및 복구(XAUTOCLAIM) 컨슈머.
 * 모든 Jedis 블로킹 I/O는 Dispatchers.IO로 격리됨.
 */
class RedisStreamsConsumer(
    private val jedis: JedisPooled,
    private val dispatcher: DagWorkflowDispatcher,
    private val workflowLookup: suspend (event: EventEnvelope) -> List<ActiveWorkflow>,
    private val groupName: String = RedisNamespaces.GROUP_WORKER,
    private val consumerName: String = "worker_${UUID.randomUUID().toString().take(8)}",
    private val dlqStream: String = DEFAULT_DLQ_STREAM,
    private val maxDeliveries: Long = 3,
    private val onEventProcessed: (suspend (EventEnvelope) -> Unit)? = null,
    private val maxConcurrency: Int = 8
) {
    companion object {
        const val DEFAULT_DLQ_STREAM = RedisNamespaces.STREAM_EVENTS_DLQ
        private const val IDEMP_TTL_SECONDS = 86_400L

        fun idempotencyKey(event: EventEnvelope): String {
            val normalized = event.idempotencyKey.removePrefix("${event.tenantId}:")
            return "idemp:event:${event.tenantId}:$normalized"
        }
    }

    private val log = LoggerFactory.getLogger(RedisStreamsConsumer::class.java)
    private val initializedGroups = ConcurrentHashMap.newKeySet<String>()

    /**
     * 컨슈머 그룹이 존재하지 않을 경우 자동 생성함 (MKSTREAM).
     */
    suspend fun ensureConsumerGroup(stream: String) = withContext(Dispatchers.IO) {
        if (initializedGroups.contains(stream)) return@withContext
        try {
            jedis.xgroupCreate(stream, groupName, StreamEntryID("0-0"), true)
            initializedGroups.add(stream)
        } catch (e: JedisDataException) {
            if (e.message?.contains("BUSYGROUP") == true) {
                initializedGroups.add(stream)
            } else {
                throw e
            }
        }
    }

    /**
     * 단일 스트림 배치 이벤트를 폴링하여 매칭된 모든 워크플로우를 실행.
     */
    suspend fun processBatch(stream: String, count: Int = 10, blockMs: Long = 1000): Int =
        processBatch(listOf(stream), count, blockMs)

    /**
     * 다중 스트림 배치 이벤트를 폴링하여 매칭된 모든 워크플로우를 실행.
     *
     * @return 성공적으로 XACK 처리된 메시지 개수
     */
    suspend fun processBatch(streams: List<String>, count: Int = 10, blockMs: Long = 1000): Int {
        if (streams.isEmpty()) return 0
        for (stream in streams) {
            ensureConsumerGroup(stream)
        }

        val streamsMap = streams.associateWith { StreamEntryID.UNRECEIVED_ENTRY }
        val readParams = XReadGroupParams.xReadGroupParams().count(count).block(blockMs.toInt())
        val response = withContext(Dispatchers.IO) {
            jedis.xreadGroup(groupName, consumerName, readParams, streamsMap)
        } ?: return 0

        val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
        val results = coroutineScope {
            response.flatMap { streamEntry ->
                val streamKey = streamEntry.key
                streamEntry.value.map { entry ->
                    async {
                        semaphore.withPermit {
                            if (processEntry(streamKey, entry)) 1 else 0
                        }
                    }
                }
            }.awaitAll()
        }
        return results.sum()
    }

    /**
     * 단일 스트림의 고아 Pending 메시지를 XAUTOCLAIM으로 안전하게 복구.
     */
    suspend fun autoClaimStaleMessages(stream: String, minIdleMs: Long = 60_000, count: Int = 10): Int {
        ensureConsumerGroup(stream)

        val params = XAutoClaimParams.xAutoClaimParams().count(count)
        val claimResult = withContext(Dispatchers.IO) {
            runCatching {
                jedis.xautoclaim(stream, groupName, consumerName, minIdleMs, StreamEntryID("0-0"), params)
            }.getOrNull()
        } ?: return 0

        val entries = claimResult.value ?: return 0
        val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
        val results = coroutineScope {
            entries.map { entry ->
                async {
                    semaphore.withPermit {
                        if (processEntry(stream, entry)) 1 else 0
                    }
                }
            }.awaitAll()
        }
        return results.sum()
    }

    /**
     * 다중 스트림의 고아 Pending 메시지들을 XAUTOCLAIM으로 안전하게 복구.
     */
    suspend fun autoClaimStaleMessages(streams: List<String>, minIdleMs: Long = 60_000, count: Int = 10): Int {
        var recoveredCount = 0
        for (stream in streams) {
            recoveredCount += autoClaimStaleMessages(stream, minIdleMs, count)
        }
        return recoveredCount
    }

    /**
     * 단일 스트림 엔트리 처리:
     * - Poison Pill(페이로드 null/공백 또는 역직렬화 에러): DLQ 격리 후 XACK.
     * - 다중 워크플로우 중 개별 실패는 격리해 타 워크플로우 실행을 차단하지 않음.
     * - 조회 예외 또는 전수 실패 시 Pending 유지(maxDeliveries 초과 시 DLQ 격리 후 XACK).
     */
    private suspend fun processEntry(stream: String, entry: StreamEntry): Boolean {
        val payloadJson = entry.fields["payload"] ?: entry.fields["data"]
        if (payloadJson.isNullOrBlank()) {
            log.error("Stream entry {} in {} payload is null or blank -> routing to DLQ", entry.id, stream)
            routeToDlqAndAck(stream, entry, payloadJson, "Payload is null or blank")
            return false
        }

        val event = try {
            RuBeaconJson.default.decodeFromString<EventEnvelope>(payloadJson)
        } catch (e: Exception) {
            log.error("Failed to parse EventEnvelope for entry {} in {} (Poison Pill) -> routing to DLQ: {}", entry.id, stream, e.message)
            routeToDlqAndAck(stream, entry, payloadJson, "Deserialization failure: ${e.message}")
            return false
        }

        val idempKey = idempotencyKey(event)
        return try {
            val acquired = withContext(Dispatchers.IO) {
                jedis.set(idempKey, "1", SetParams.setParams().nx().ex(IDEMP_TTL_SECONDS))
            }
            if (acquired == null) {
                log.warn("[{}] Duplicate event detected: entryId={}, idempotencyKey={}, acking", event.correlationId, entry.id, idempKey)
                withContext(Dispatchers.IO) { jedis.xack(stream, groupName, entry.id) }
                return true
            }

            log.info("[{}] Processing stream event: type={}, tenant={}, entryId={}", event.correlationId, event.eventType, event.tenantId, entry.id)
            val workflows = workflowLookup(event)
            if (workflows.isEmpty()) {
                log.warn("[{}] No workflow found for event type={} tenant={}", event.correlationId, event.eventType, event.tenantId)
            } else {
                var lastError: Exception? = null
                var succeeded = 0
                for (wf in workflows) {
                    try {
                        dispatcher.run(
                            wf.definition,
                            event,
                            workflowId = wf.workflowId,
                            skipCycleValidation = wf.cycleValidated
                        )
                        succeeded++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                        log.error(
                            "[{}] Workflow '{}' execution failed (isolated): {}",
                            event.correlationId,
                            wf.workflowId,
                            e.message,
                            e
                        )
                    }
                }
                if (succeeded == 0 && lastError != null) {
                    throw lastError
                }
            }
            // 워크플로우 실행 성공 후 부가 훅(2FA Monitor) 예외로 인해 멱등키가 해제되어 워크플로우가 재실행되지 않도록 격리
            if (onEventProcessed != null) {
                try {
                    onEventProcessed.invoke(event)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.error("[{}] onEventProcessed hook failed (isolated): {}", event.correlationId, e.message, e)
                }
            }

            withContext(Dispatchers.IO) { jedis.xack(stream, groupName, entry.id) }
            true
        } catch (e: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { jedis.del(idempKey) } }
            throw e
        } catch (e: Exception) {
            log.error("[{}] Workflow execution failed for entry {} in {}: {}", event.correlationId, entry.id, stream, e.message, e)
            val deliveries = getDeliveryCount(stream, entry.id)
            if (deliveries >= maxDeliveries) {
                log.error("[{}] Entry {} exceeded max deliveries ({}) -> routing to DLQ", event.correlationId, entry.id, maxDeliveries)
                val routed = routeToDlqAndAck(stream, entry, payloadJson, "Exceeded max deliveries ($deliveries): ${e.message}")
                if (!routed) {
                    // DLQ 적재 실패 시 다음 XAUTOCLAIM 재시도가 중복으로 오인해 유실되지 않도록 멱등키 해제
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { jedis.del(idempKey) } }
                }
            } else {
                withContext(NonCancellable + Dispatchers.IO) { runCatching { jedis.del(idempKey) } }
            }
            false
        }
    }

    private suspend fun getDeliveryCount(stream: String, entryId: StreamEntryID): Long = withContext(Dispatchers.IO) {
        runCatching {
            val pendingEntries = jedis.xpending(
                stream,
                groupName,
                XPendingParams.xPendingParams(entryId, entryId, 1)
            )
            pendingEntries.firstOrNull { it.id == entryId }?.deliveredTimes ?: 1L
        }.getOrDefault(1L)
    }

    private suspend fun routeToDlqAndAck(
        stream: String,
        entry: StreamEntry,
        payloadJson: String?,
        reason: String
    ): Boolean = withContext(Dispatchers.IO) {
        val dlqFields = mutableMapOf(
            "original_stream" to stream,
            "original_entry_id" to entry.id.toString(),
            "reason" to reason,
            "failed_at" to java.time.Instant.now().toString()
        )
        if (payloadJson != null) {
            dlqFields["payload"] = payloadJson
        }
        val written = try {
            jedis.xadd(
                dlqStream,
                XAddParams.xAddParams().maxLen(RedisNamespaces.STREAM_MAX_LEN).approximateTrimming(),
                dlqFields
            )
            true
        } catch (e: Exception) {
            log.error("Failed to write entry {} to DLQ {} (keeping Pending to prevent data loss): {}", entry.id, dlqStream, e.message, e)
            false
        }
        if (written) {
            try {
                jedis.xack(stream, groupName, entry.id)
            } catch (e: Exception) {
                log.error("Failed to ACK entry {} after routing to DLQ: {}", entry.id, e.message, e)
            }
        }
        written
    }

    /**
     * 다중 스트림 동적 폴링 루프 실행.
     */
    fun start(scope: CoroutineScope, streamsSupplier: () -> List<String>): Job {
        return scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    val streams = streamsSupplier()
                    if (streams.isNotEmpty()) {
                        processBatch(streams, count = 10, blockMs = 2000)
                        autoClaimStaleMessages(streams, minIdleMs = 60_000, count = 10)
                    } else {
                        delay(1000)
                    }
                } catch (e: CancellationException) {
                    break
                } catch (e: Exception) {
                    log.error("RedisStreamsConsumer loop error: {}", e.message, e)
                    delay(1000)
                }
            }
        }
    }

    fun start(scope: CoroutineScope, streams: List<String>): Job =
        start(scope) { streams }

    fun start(scope: CoroutineScope, stream: String = RedisNamespaces.STREAM_EVENTS_ALL): Job =
        start(scope, listOf(stream))
}
