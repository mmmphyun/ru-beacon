package com.rubeacon.worker.consumer

import com.rubeacon.common.event.EventEntity
import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.worker.BaseWorkerIntegrationTest
import com.rubeacon.worker.db.AuditLogger
import com.rubeacon.worker.engine.ActiveWorkflow
import com.rubeacon.worker.engine.ConditionBranchExecutor
import com.rubeacon.worker.engine.DagWorkflowDispatcher
import com.rubeacon.worker.engine.MinecraftDispatchCommandExecutor
import com.rubeacon.worker.engine.WorkflowDefinition
import com.rubeacon.worker.engine.WorkflowNode
import com.rubeacon.worker.engine.WorkflowTrigger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import redis.clients.jedis.params.XAddParams
import redis.clients.jedis.params.XPendingParams
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RedisStreamsConsumerTest : BaseWorkerIntegrationTest() {

    private lateinit var auditLogger: AuditLogger
    private lateinit var dispatcher: DagWorkflowDispatcher
    private lateinit var consumer: RedisStreamsConsumer
    private val executedWorkflows = java.util.Collections.synchronizedList(mutableListOf<String>())

    @BeforeEach
    fun setUp() {
        cleanupData()
        jedis.flushAll()
        auditLogger = AuditLogger()
        val executors = listOf(
            MinecraftDispatchCommandExecutor(jedis),
            ConditionBranchExecutor()
        ).associateBy { it.supportedNodeType }

        dispatcher = DagWorkflowDispatcher(executors, auditLogger)
        executedWorkflows.clear()

        val testWorkflow = WorkflowDefinition(
            version = 1,
            trigger = WorkflowTrigger("trig", "minecraft.player.level_up", nextNodeIds = listOf("node_cmd")),
            nodes = listOf(
                WorkflowNode(
                    id = "node_cmd",
                    nodeType = "MINECRAFT_DISPATCH_COMMAND",
                    inputs = mapOf("command" to JsonPrimitive("say hello"))
                )
            )
        )

        consumer = RedisStreamsConsumer(
            jedis = jedis,
            dispatcher = dispatcher,
            workflowLookup = { event ->
                if (event.eventType == "minecraft.player.level_up") {
                    executedWorkflows.add("${event.tenantId}:${event.eventType}")
                    listOf(ActiveWorkflow("wf_1", testWorkflow))
                } else emptyList()
            },
            groupName = "test-worker-group",
            consumerName = "test-worker-01"
        )
    }

    @Test
    fun `공유 스트림 stream_events_all 로부터 다중 테넌트 이벤트를 소비하고 XACK가 정상 처리되어야 한다`() = runBlocking {
        val tenantA = "tenant_shared_a"
        val tenantB = "tenant_shared_b"
        ensureTenant(tenantA)
        ensureTenant(tenantB)
        val streamKey = RedisNamespaces.STREAM_EVENTS_ALL

        val eventA = EventEnvelope(
            eventId = "evt_shared_a",
            eventType = "minecraft.player.level_up",
            source = "minecraft",
            sourceInstanceId = "inst_a",
            tenantId = tenantA,
            occurredAt = "2026-09-09T12:00:00Z",
            receivedAt = "2026-09-09T12:00:01Z",
            correlationId = "corr_shared_a",
            idempotencyKey = "idemp_shared_a",
            actor = EventEntity("minecraft_player", "Steve")
        )
        val eventB = eventA.copy(
            eventId = "evt_shared_b",
            tenantId = tenantB,
            correlationId = "corr_shared_b",
            idempotencyKey = "idemp_shared_b"
        )

        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("tenant_id" to tenantA, "payload" to RuBeaconJson.default.encodeToString(eventA)))
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("tenant_id" to tenantB, "payload" to RuBeaconJson.default.encodeToString(eventB)))

        val processed = consumer.processBatch(streamKey, count = 10, blockMs = 1000)
        assertEquals(2, processed)
        assertEquals(setOf("$tenantA:minecraft.player.level_up", "$tenantB:minecraft.player.level_up"), executedWorkflows.toSet())

        val pending = jedis.xpending(streamKey, "test-worker-group", XPendingParams.xPendingParams().count(10))
        assertTrue(pending.isEmpty())
    }

    @Test
    fun `단일 이벤트에 다중 워크플로우가 매칭되면 전부 실행되어야 한다`() = runBlocking {
        val tenantId = "tenant_multi_wf"
        ensureTenant(tenantId)
        val executedIds = mutableListOf<String>()

        val wf1 = WorkflowDefinition(
            version = 1,
            trigger = WorkflowTrigger("trig_1", "minecraft.player.level_up", nextNodeIds = listOf("n1")),
            nodes = listOf(WorkflowNode("n1", "MINECRAFT_DISPATCH_COMMAND", mapOf("command" to JsonPrimitive("say one"))))
        )
        val wf2 = WorkflowDefinition(
            version = 1,
            trigger = WorkflowTrigger("trig_2", "minecraft.player.level_up", nextNodeIds = listOf("n2")),
            nodes = listOf(WorkflowNode("n2", "MINECRAFT_DISPATCH_COMMAND", mapOf("command" to JsonPrimitive("say two"))))
        )

        val multiConsumer = RedisStreamsConsumer(
            jedis = jedis,
            dispatcher = dispatcher,
            workflowLookup = {
                executedIds.addAll(listOf("wf_1", "wf_2"))
                listOf(ActiveWorkflow("wf_1", wf1), ActiveWorkflow("wf_2", wf2))
            },
            groupName = "multi-wf-group",
            consumerName = "multi-wf-01"
        )

        val event = EventEnvelope(
            eventId = "evt_multi_wf",
            eventType = "minecraft.player.level_up",
            source = "minecraft",
            sourceInstanceId = "inst_01",
            tenantId = tenantId,
            occurredAt = "2026-09-09T12:00:00Z",
            receivedAt = "2026-09-09T12:00:01Z",
            correlationId = "corr_multi_wf",
            idempotencyKey = "idemp_multi_wf",
            actor = EventEntity("minecraft_player", "Steve")
        )
        jedis.xadd(RedisNamespaces.STREAM_EVENTS_ALL, XAddParams.xAddParams(), mapOf("payload" to RuBeaconJson.default.encodeToString(event)))

        val processed = multiConsumer.processBatch(RedisNamespaces.STREAM_EVENTS_ALL, count = 10, blockMs = 1000)
        assertEquals(1, processed)
        assertEquals(listOf("wf_1", "wf_2"), executedIds)
        val dispatched = jedis.xrange(RedisNamespaces.STREAM_COMMANDS_REQUEST, "-", "+")
        assertEquals(2, dispatched.size)
    }

    @Test
    fun `동일한 idempotencyKey를 가진 이벤트가 같은 테넌트로 재전송되면 중복 실행되지 않고 다른 테넌트는 통과해야 한다`() = runBlocking {
        val tenantA = "tenant_idemp_a"
        val tenantB = "tenant_idemp_b"
        ensureTenant(tenantA)
        ensureTenant(tenantB)
        val streamKey = RedisNamespaces.STREAM_EVENTS_ALL

        val eventA = EventEnvelope(
            eventId = "evt_stream_idemp_01",
            eventType = "minecraft.player.level_up",
            source = "minecraft",
            sourceInstanceId = "inst_01",
            tenantId = tenantA,
            occurredAt = "2026-09-09T12:00:00Z",
            receivedAt = "2026-09-09T12:00:01Z",
            correlationId = "corr_stream_idemp_01",
            idempotencyKey = "same_key",
            actor = EventEntity("minecraft_player", "Steve")
        )

        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("payload" to RuBeaconJson.default.encodeToString(eventA)))
        assertEquals(1, consumer.processBatch(streamKey, count = 10, blockMs = 1000))
        assertEquals(1, executedWorkflows.size)

        // 동일 테넌트 중복 -> 스킵
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("payload" to RuBeaconJson.default.encodeToString(eventA.copy(eventId = "evt_dup"))))
        assertEquals(1, consumer.processBatch(streamKey, count = 10, blockMs = 1000))
        assertEquals(1, executedWorkflows.size, "동일 테넌트 중복 재전송 시 워크플로우가 재실행되지 않아야 함")

        // 다른 테넌트 동일 키 -> 정상 실행 (테넌트 스코프 멱등키)
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("payload" to RuBeaconJson.default.encodeToString(eventA.copy(eventId = "evt_b", tenantId = tenantB))))
        assertEquals(1, consumer.processBatch(streamKey, count = 10, blockMs = 1000))
        assertEquals(2, executedWorkflows.size, "다른 테넌트의 동일 idempotencyKey는 서로 간섭하지 않아야 함")

        val pending = jedis.xpending(streamKey, "test-worker-group", XPendingParams.xPendingParams().count(10))
        assertTrue(pending.isEmpty())
    }

    @Test
    fun `런타임 장애 시 XACK되지 않고 Pending 상태가 유지되어야 한다`() = runBlocking {
        val tenantId = "tenant_failure_01"
        ensureTenant(tenantId)
        val streamKey = RedisNamespaces.eventsStream(tenantId)

        val failingConsumer = RedisStreamsConsumer(
            jedis = jedis,
            dispatcher = dispatcher,
            workflowLookup = { throw RuntimeException("일시적 데이터베이스 연결 장애") },
            groupName = "test-worker-group-fail",
            consumerName = "test-worker-fail-01"
        )

        val event = EventEnvelope(
            eventId = "evt_fail_01",
            eventType = "minecraft.player.level_up",
            source = "minecraft",
            sourceInstanceId = "inst_01",
            tenantId = tenantId,
            occurredAt = "2026-09-09T12:00:00Z",
            receivedAt = "2026-09-09T12:00:01Z",
            correlationId = "corr_fail_01",
            idempotencyKey = "idemp_fail_01",
            actor = EventEntity("minecraft_player", "Steve")
        )

        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("payload" to RuBeaconJson.default.encodeToString(event)))
        assertEquals(0, failingConsumer.processBatch(streamKey, count = 10, blockMs = 1000))

        val pending = jedis.xpending(streamKey, "test-worker-group-fail", XPendingParams.xPendingParams().count(10))
        assertEquals(1, pending.size)
    }

    @Test
    fun `Poison Pill 수신 시 DLQ로 격리되고 원본 스트림에서 XACK되어야 한다`() = runBlocking {
        val tenantId = "tenant_poison_01"
        ensureTenant(tenantId)
        val streamKey = RedisNamespaces.eventsStream(tenantId)
        val dlqKey = "stream:events:dlq:test"

        val dlqConsumer = RedisStreamsConsumer(
            jedis = jedis,
            dispatcher = dispatcher,
            workflowLookup = { emptyList() },
            groupName = "test-worker-group-dlq",
            consumerName = "test-worker-dlq-01",
            dlqStream = dlqKey
        )

        val malformedJson = "{ invalid_json: true, broken... "
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("payload" to malformedJson))

        assertEquals(0, dlqConsumer.processBatch(streamKey, count = 10, blockMs = 1000))
        assertTrue(jedis.xpending(streamKey, "test-worker-group-dlq", XPendingParams.xPendingParams().count(10)).isEmpty())

        val dlqEntries = jedis.xrange(dlqKey, "-", "+", 10)
        assertEquals(1, dlqEntries.size)
        assertEquals(malformedJson, dlqEntries.first().fields["payload"])
        assertTrue(dlqEntries.first().fields["reason"]?.contains("Deserialization failure") == true)
    }

    @Test
    fun `워크플로우 실행 실패 시 멱등 락이 해제되어 재시도 가능해야 한다`() = runBlocking {
        val tenantId = "tenant_retry_01"
        ensureTenant(tenantId)
        val streamKey = RedisNamespaces.STREAM_EVENTS_ALL
        var shouldFail = true

        val failingConsumer = RedisStreamsConsumer(
            jedis = jedis,
            dispatcher = dispatcher,
            workflowLookup = {
                if (shouldFail) throw RuntimeException("Transient failure")
                listOf(ActiveWorkflow("wf_retry", WorkflowDefinition(version = 1, trigger = WorkflowTrigger("trig", "minecraft.player.level_up"), nodes = emptyList())))
            },
            groupName = "retry-group",
            consumerName = "retry-worker"
        )

        val event = EventEnvelope(
            eventId = "evt_retry_01",
            eventType = "minecraft.player.level_up",
            source = "minecraft",
            sourceInstanceId = "inst_01",
            tenantId = tenantId,
            occurredAt = "2026-09-09T12:00:00Z",
            receivedAt = "2026-09-09T12:00:01Z",
            correlationId = "corr_retry_01",
            idempotencyKey = "idemp_retry_01",
            actor = EventEntity("minecraft_player", "Steve")
        )

        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("payload" to RuBeaconJson.default.encodeToString(event)))
        assertEquals(0, failingConsumer.processBatch(streamKey, count = 1, blockMs = 1000))

        val idempKey = RedisStreamsConsumer.idempotencyKey(event)
        assertEquals(null, jedis.get(idempKey), "실패 후 멱등 락은 해제되어야 함")

        shouldFail = false
        val recovered = failingConsumer.autoClaimStaleMessages(streamKey, minIdleMs = 0, count = 10)
        assertEquals(1, recovered)
        assertEquals("1", jedis.get(idempKey))
    }

    @Test
    fun `maxDeliveries 초과 시 DLQ 격리 및 XACK 처리되고 onEventProcessed 예외는 성공 워크플로우를 재실행시키지 않아야 한다`() = runBlocking {
        val tenantId = "tenant_dlq_max"
        ensureTenant(tenantId)
        val streamKey = RedisNamespaces.STREAM_EVENTS_ALL
        val dlqKey = "stream:events:dlq:max_test"

        // 1) maxDeliveries 초과 -> DLQ 격리
        val alwaysFail = RedisStreamsConsumer(
            jedis = jedis,
            dispatcher = dispatcher,
            workflowLookup = { throw RuntimeException("persistent error") },
            groupName = "max-dlq-group",
            consumerName = "max-dlq-worker",
            dlqStream = dlqKey,
            maxDeliveries = 2
        )
        val ev1 = EventEnvelope(
            eventId = "evt_max_1",
            eventType = "minecraft.player.level_up",
            source = "minecraft",
            sourceInstanceId = "inst_01",
            tenantId = tenantId,
            occurredAt = "2026-12-22T00:00:00Z",
            receivedAt = "2026-12-22T00:00:00Z",
            correlationId = "corr_max_1",
            idempotencyKey = "idemp_max_1",
            actor = EventEntity("minecraft_player", "Steve")
        )
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("payload" to RuBeaconJson.default.encodeToString(ev1)))
        assertEquals(0, alwaysFail.processBatch(streamKey, count = 1, blockMs = 500))
        assertEquals(0, alwaysFail.autoClaimStaleMessages(streamKey, minIdleMs = 0, count = 1))
        assertEquals(1L, jedis.xlen(dlqKey))
        assertTrue(jedis.xpending(streamKey, "max-dlq-group", XPendingParams.xPendingParams().count(10)).isEmpty())

        // 2) onEventProcessed 예외 격리 -> 워크플로우 1회만 실행되고 XACK 완료
        jedis.del(streamKey)
        val hookRunCount = java.util.concurrent.atomic.AtomicInteger(0)
        val hooked = RedisStreamsConsumer(
            jedis = jedis,
            dispatcher = dispatcher,
            workflowLookup = {
                hookRunCount.incrementAndGet()
                listOf(ActiveWorkflow("wf_hook", WorkflowDefinition(version = 1, trigger = WorkflowTrigger("t", "minecraft.player.level_up"), nodes = emptyList())))
            },
            groupName = "hook-iso-group",
            consumerName = "hook-iso-worker",
            onEventProcessed = { throw RuntimeException("2FA hook failed") }
        )
        val ev2 = ev1.copy(eventId = "evt_hook_1", idempotencyKey = "idemp_hook_1", correlationId = "corr_hook_1")
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("payload" to RuBeaconJson.default.encodeToString(ev2)))
        assertEquals(1, hooked.processBatch(streamKey, count = 10, blockMs = 500))
        assertEquals(1, hookRunCount.get())
        assertTrue(jedis.xpending(streamKey, "hook-iso-group", XPendingParams.xPendingParams().count(10)).isEmpty())

        // 3) DLQ xadd 실패(WRONGTYPE) 시 XACK 생략 및 idempKey 해제로 무음 유실 차단
        jedis.del(streamKey)
        val brokenDlq = "dlq:wrongtype:string"
        jedis.set(brokenDlq, "not-a-stream")
        val dlqFailConsumer = RedisStreamsConsumer(
            jedis = jedis,
            dispatcher = dispatcher,
            workflowLookup = { throw RuntimeException("fail") },
            groupName = "dlq-fail-group",
            consumerName = "dlq-fail-worker",
            dlqStream = brokenDlq,
            maxDeliveries = 1
        )
        val ev3 = ev1.copy(eventId = "evt_dlq_fail", idempotencyKey = "idemp_dlq_fail", correlationId = "corr_dlq_fail")
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("payload" to RuBeaconJson.default.encodeToString(ev3)))
        assertEquals(0, dlqFailConsumer.processBatch(streamKey, count = 1, blockMs = 500))
        assertEquals(null, jedis.get(RedisStreamsConsumer.idempotencyKey(ev3)), "DLQ xadd 실패 시 idempKey가 해제되어야 함")
        assertEquals(1, jedis.xpending(streamKey, "dlq-fail-group", XPendingParams.xPendingParams().count(10)).size)
    }

    @Test
    fun `processBatch는 Semaphore 기반 제한 병렬화로 단일 느린 엔트리의 HoL 블로킹을 방지해야 한다`() = runBlocking {
        val tenantId = "tenant_hol_parallel"
        ensureTenant(tenantId)
        val streamKey = RedisNamespaces.STREAM_EVENTS_ALL
        val completedOrder = java.util.Collections.synchronizedList(mutableListOf<String>())
        val parallelConsumer = RedisStreamsConsumer(
            jedis = jedis,
            dispatcher = dispatcher,
            workflowLookup = { event ->
                if (event.eventId == "evt_slow") {
                    kotlinx.coroutines.delay(400)
                }
                completedOrder.add(event.eventId)
                emptyList()
            },
            groupName = "hol-parallel-group",
            consumerName = "hol-worker",
            maxConcurrency = 4
        )
        val base = EventEnvelope(
            eventId = "evt_slow",
            eventType = "minecraft.player.level_up",
            source = "minecraft",
            sourceInstanceId = "inst_hol",
            tenantId = tenantId,
            occurredAt = "2026-09-09T12:00:00Z",
            receivedAt = "2026-09-09T12:00:01Z",
            correlationId = "corr_hol_1",
            idempotencyKey = "idemp_hol_1",
            actor = EventEntity("minecraft_player", "Steve")
        )
        val fast = base.copy(eventId = "evt_fast", correlationId = "corr_hol_2", idempotencyKey = "idemp_hol_2")
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("tenant_id" to tenantId, "payload" to RuBeaconJson.default.encodeToString(base)))
        jedis.xadd(streamKey, XAddParams.xAddParams(), mapOf("tenant_id" to tenantId, "payload" to RuBeaconJson.default.encodeToString(fast)))

        val processed = parallelConsumer.processBatch(streamKey, count = 10, blockMs = 500)
        assertEquals(2, processed)
        assertEquals("evt_fast", completedOrder.first(), "병렬 처리로 빠른 엔트리가 느린 엔트리보다 먼저 완료되어야 합니다")
    }
}
