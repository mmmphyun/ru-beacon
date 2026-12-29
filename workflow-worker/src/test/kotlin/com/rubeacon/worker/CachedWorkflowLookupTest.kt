package com.rubeacon.worker

import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.worker.db.WorkflowVersions
import com.rubeacon.worker.db.Workflows
import com.rubeacon.worker.engine.WorkflowDefinition
import com.rubeacon.worker.engine.WorkflowNode
import com.rubeacon.worker.engine.WorkflowTrigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.insertIgnore
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CachedWorkflowLookupTest : BaseWorkerIntegrationTest() {

    private val tenantId = "tenant_cache_test"

    @BeforeEach
    fun setUp() {
        cleanupData()
        ensureTenant(tenantId)
    }

    private fun insertWorkflow(
        id: String,
        eventType: String,
        status: String = "ACTIVE",
        targetTenantId: String = tenantId,
        filters: Map<String, String> = emptyMap()
    ): WorkflowDefinition {
        val def = WorkflowDefinition(
            version = 1,
            trigger = WorkflowTrigger(
                id = "trig_$id",
                eventType = eventType,
                filters = filters,
                nextNodeIds = listOf("node_1")
            ),
            nodes = listOf(
                WorkflowNode("node_1", "MINECRAFT_DISPATCH_COMMAND", mapOf("command" to JsonPrimitive("say hello")))
            )
        )
        val jsonStr = RuBeaconJson.default.encodeToString(def)

        transaction(database) {
            val wfId = "wf_$id"
            Workflows.insertIgnore {
                it[Workflows.id] = wfId
                it[Workflows.tenantId] = targetTenantId
                it[name] = "Workflow $id"
                it[activeVersion] = 1
            }
            WorkflowVersions.insert {
                it[WorkflowVersions.id] = id
                it[workflowId] = wfId
                it[WorkflowVersions.tenantId] = targetTenantId
                it[version] = 1
                it[WorkflowVersions.status] = status
                it[definition] = jsonStr
            }
        }
        return def
    }

    @Test
    fun `동일한 이벤트에 대한 2차 조회 시 DB를 재조회하지 않고 Caffeine 캐시에서 반환되어야 한다`() {
        insertWorkflow("wf_ver_1", "minecraft.player.level_up")

        val missCounter = AtomicInteger(0)
        val lookup = CachedWorkflowLookup(
            database = database,
            maxSize = 100,
            expireDuration = Duration.ofMinutes(5),
            onCacheMiss = { missCounter.incrementAndGet() }
        )

        val firstResult = lookup("minecraft.player.level_up", tenantId)
        assertEquals(1, firstResult.size)
        assertEquals("minecraft.player.level_up", firstResult.first().definition.trigger.eventType)
        assertEquals(1, missCounter.get())

        val secondResult = lookup("minecraft.player.level_up", tenantId)
        assertEquals(1, secondResult.size)
        assertEquals(firstResult.first().workflowId, secondResult.first().workflowId)
        assertEquals(1, missCounter.get(), "2차 조회 시에는 캐시 히트되어 onCacheMiss가 호출되지 않아야 함")
    }

    @Test
    fun `동일한 이벤트 타입에 활성화된 다중 워크플로우가 전부 반환되고 비활성 및 타 테넌트는 제외되어야 한다`() {
        val otherTenant = "tenant_other_cache"
        ensureTenant(otherTenant)

        insertWorkflow("wf_multi_1", "minecraft.player.level_up", status = "ACTIVE", targetTenantId = tenantId)
        insertWorkflow("wf_multi_2", "minecraft.player.level_up", status = "ACTIVE", targetTenantId = tenantId)
        insertWorkflow("wf_multi_inactive", "minecraft.player.level_up", status = "INACTIVE", targetTenantId = tenantId)
        insertWorkflow("wf_multi_other_tenant", "minecraft.player.level_up", status = "ACTIVE", targetTenantId = otherTenant)

        val lookup = CachedWorkflowLookup(database = database)
        val matched = lookup("minecraft.player.level_up", tenantId)

        assertEquals(2, matched.size)
        assertEquals(setOf("wf_wf_multi_1", "wf_wf_multi_2"), matched.map { it.workflowId }.toSet())
    }

    @Test
    fun `trigger filters가 지정된 워크플로우는 payload 일치 시에만 반환되어야 한다`() = runBlocking {
        insertWorkflow(
            id = "wf_btn_a",
            eventType = "discord.button.clicked",
            filters = mapOf("custom_id" to "btn_attend")
        )
        insertWorkflow(
            id = "wf_btn_b",
            eventType = "discord.button.clicked",
            filters = mapOf("custom_id" to "btn_reward")
        )
        insertWorkflow(
            id = "wf_btn_all",
            eventType = "discord.button.clicked"
        )

        val lookup = CachedWorkflowLookup(database = database)
        val payload = buildJsonObject {
            put("custom_id", JsonPrimitive("btn_attend"))
        }
        val matched = lookup.lookupAll("discord.button.clicked", tenantId, payload)
        assertEquals(setOf("wf_wf_btn_a", "wf_wf_btn_all"), matched.map { it.workflowId }.toSet())

        val mismatchPayload = buildJsonObject {
            put("custom_id", JsonPrimitive("btn_unknown"))
        }
        val onlyWildcard = lookup.lookupAll("discord.button.clicked", tenantId, mismatchPayload)
        assertEquals(listOf("wf_wf_btn_all"), onlyWildcard.map { it.workflowId })
    }

    @Test
    fun `modal_id 페이로드는 custom_id 필터와 호환 매칭되어야 한다`() = runBlocking {
        insertWorkflow(
            id = "wf_modal_a",
            eventType = "discord.modal.submitted",
            filters = mapOf("custom_id" to "modal_apply")
        )

        val lookup = CachedWorkflowLookup(database = database)
        val payload = buildJsonObject {
            put("modal_id", JsonPrimitive("modal_apply"))
        }
        val matched = lookup.lookupAll("discord.modal.submitted", tenantId, payload)
        assertEquals(1, matched.size)
        assertEquals("wf_wf_modal_a", matched.first().workflowId)
    }

    @Test
    fun `캐시 무효화(invalidate) 및 PubSub 무효화 메시지 수신 후 DB를 다시 조회해야 한다`() = runBlocking {
        insertWorkflow("wf_ver_2", "minecraft.player.join")

        val missCounter = AtomicInteger(0)
        val lookup = CachedWorkflowLookup(
            database = database,
            maxSize = 100,
            expireDuration = Duration.ofMinutes(5),
            onCacheMiss = { missCounter.incrementAndGet() }
        )

        assertEquals(1, lookup("minecraft.player.join", tenantId).size)
        assertEquals(1, missCounter.get())

        lookup.invalidate(tenantId, "minecraft.player.join")
        assertEquals(1, lookup("minecraft.player.join", tenantId).size)
        assertEquals(2, missCounter.get(), "무효화 후 조회 시 onCacheMiss가 다시 호출되어야 함")

        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val subJob = lookup.startInvalidationSubscriber(scope, jedis)
        try {
            delay(250)
            jedis.publish(RedisNamespaces.PUBSUB_WORKFLOW_INVALIDATE, """{"tenant_id":"$tenantId","workflow_id":"wf_ver_2"}""")
            delay(250)
            assertEquals(1, lookup("minecraft.player.join", tenantId).size)
            assertEquals(3, missCounter.get(), "Pub/Sub 무효화 수신 후 DB 재조회가 발생해야 함")
        } finally {
            lookup.stopInvalidationSubscriber()
            subJob.cancel()
            scope.cancel()
        }
    }

    @Test
    fun `존재하지 않는 워크플로우는 빈 리스트를 반환하고 캐싱되어 반복적 DB 부하를 방지해야 한다`() {
        val missCounter = AtomicInteger(0)
        val lookup = CachedWorkflowLookup(
            database = database,
            maxSize = 100,
            expireDuration = Duration.ofMinutes(5),
            onCacheMiss = { missCounter.incrementAndGet() }
        )

        val first = lookup("non_existent_event", tenantId)
        assertTrue(first.isEmpty())
        assertEquals(1, missCounter.get())

        val second = lookup("non_existent_event", tenantId)
        assertTrue(second.isEmpty())
        assertEquals(1, missCounter.get(), "존재하지 않는 이벤트도 캐싱되어 DB 재조회를 방지해야 함")
    }

    @Test
    fun `캐시 적재 시점에 Tarjan 사이클 검증을 통과한 워크플로우만 cycleValidated=true로 캐싱되어야 한다`() {
        insertWorkflow("valid_cycle_check", "minecraft.player.join")
        val cycleWfId = "wf_cycle_bad"
        val cycleDef = """
            {
              "version": 1,
              "trigger": { "id": "trig", "event_type": "minecraft.player.cycle", "next_node_ids": ["a"] },
              "nodes": [
                { "id": "a", "node_type": "CONDITION_BRANCH", "inputs": {}, "next_node_ids": ["b"] },
                { "id": "b", "node_type": "CONDITION_BRANCH", "inputs": {}, "next_node_ids": ["a"] }
              ]
            }
        """.trimIndent()
        org.jetbrains.exposed.sql.transactions.transaction(database) {
            com.rubeacon.worker.db.Workflows.insert {
                it[id] = cycleWfId
                it[com.rubeacon.worker.db.Workflows.tenantId] = this@CachedWorkflowLookupTest.tenantId
                it[name] = "Cycle WF"
                it[activeVersion] = 1
            }
            com.rubeacon.worker.db.WorkflowVersions.insert {
                it[id] = "wfv_cycle_1"
                it[workflowId] = cycleWfId
                it[com.rubeacon.worker.db.WorkflowVersions.tenantId] = this@CachedWorkflowLookupTest.tenantId
                it[version] = 1
                it[status] = "ACTIVE"
                it[definition] = cycleDef
            }
        }
        val lookup = CachedWorkflowLookup(database = database, maxSize = 100, expireDuration = Duration.ofMinutes(5))
        val valid = lookup("minecraft.player.join", tenantId)
        assertEquals(1, valid.size)
        assertTrue(valid.first().cycleValidated, "정상 워크플로우는 cycleValidated=true여야 합니다")

        val bad = lookup("minecraft.player.cycle", tenantId)
        assertTrue(bad.isEmpty(), "사이클이 있는 워크플로우는 캐시 적재 시점에 거부되어야 합니다")
    }
}
