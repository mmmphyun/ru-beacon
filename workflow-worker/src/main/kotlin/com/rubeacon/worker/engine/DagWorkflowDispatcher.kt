package com.rubeacon.worker.engine

import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.worker.db.AccountLinks
import com.rubeacon.worker.db.AuditLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.params.SetParams
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * 인메모리 DAG 기반 코루틴 병렬 워크플로우 디스패처.
 * docs/specs/WORKFLOW_ENGINE_SPEC.md §3 규격을 준수함.
 */
class DagWorkflowDispatcher(
    private val executors: Map<String, NodeExecutor>,
    private val auditLogger: AuditLogger,
    private val jedis: JedisPooled? = null,
    private val database: Database? = null
) {
    private val log = LoggerFactory.getLogger(DagWorkflowDispatcher::class.java)

    suspend fun run(
        definition: WorkflowDefinition,
        event: EventEnvelope,
        workflowId: String = definition.trigger.id,
        skipCycleValidation: Boolean = false
    ): ExecutionSummary {
        log.info(
            "[{}] Starting workflow: workflowId={}, triggerType={}, tenant={}",
            event.correlationId, workflowId, definition.trigger.eventType, event.tenantId
        )

        // 1. 캐시 적재 시점 미검증 호출자에 한해 Tarjan 무한 루프(Cycle) 검증 수행
        if (!skipCycleValidation) {
            TarjanCycleDetector.validate(definition)
        }

        // 2. 워크플로우·플레이어 단위 쿨타임 가드 (0..86400초 클램핑, Redis 장애 시 Fail-Open)
        val cooldownSec = definition.cooldownSeconds.coerceIn(0, 86_400)
        if (cooldownSec > 0 && jedis != null) {
            val actorId = event.actor?.id?.takeIf { it.isNotBlank() } ?: "global"
            val cooldownKey = RedisNamespaces.workflowCooldownKey(event.tenantId, workflowId, actorId)
            val acquired = try {
                withContext(Dispatchers.IO) {
                    jedis.set(cooldownKey, "1", SetParams.setParams().nx().ex(cooldownSec.toLong()))
                }
            } catch (e: Exception) {
                log.warn("[{}] 쿨타임 Redis 조회 실패(Fail-Open 통과): key={}, error={}", event.correlationId, cooldownKey, e.message)
                "OK"
            }
            if (acquired == null) {
                log.info("[{}] 쿨타임 억제로 워크플로우 스킵: key={}, cooldown={}s", event.correlationId, cooldownKey, cooldownSec)
                return ExecutionSummary(
                    status = "SKIPPED_COOLDOWN",
                    completedNodes = emptyList(),
                    failedNodes = emptyList()
                )
            }
        }

        // 3. Discord 이벤트 수신 시 account_links(ACTIVE) 기반 마인크래프트 계정 자동 역조회
        //    (워크플로우 정의 variables에 사전 주입된 Minecraft_UUID를 신뢰하지 않음)
        val resolvedVars = definition.variables.toMutableMap<String, Any?>()
        val isDiscordEvent = event.source == "discord" || event.actor?.type == "discord_user"
        if (isDiscordEvent && database != null) {
            resolvedVars.remove("Minecraft_UUID")
            val discordUserId = event.payload["user_id"]?.jsonPrimitive?.contentOrNull
                ?: event.actor?.id?.takeIf { it.isNotBlank() }
            if (!discordUserId.isNullOrBlank()) {
                val linked = runCatching {
                    newSuspendedTransaction(Dispatchers.IO, database) {
                        AccountLinks.selectAll().where {
                            (AccountLinks.tenantId eq event.tenantId) and
                                (AccountLinks.discordUserId eq discordUserId) and
                                (AccountLinks.status eq "ACTIVE")
                        }
                            .orderBy(AccountLinks.verifiedAt, SortOrder.DESC)
                            .limit(1)
                            .singleOrNull()
                            ?.let { it[AccountLinks.minecraftUuid].toString() to it[AccountLinks.minecraftUsername] }
                    }
                }.onFailure { e ->
                    log.warn("[{}] account_links 역조회 실패: tenant={}, discordUser={}, error={}", event.correlationId, event.tenantId, discordUserId, e.message)
                }.getOrNull()
                if (linked != null) {
                    resolvedVars["Minecraft_UUID"] = linked.first
                    resolvedVars.putIfAbsent("User_Nickname", linked.second)
                }
            }
        }

        val contextMutex = Mutex()
        var currentContext = WorkflowContext(
            tenantId = event.tenantId,
            correlationId = event.correlationId,
            initialEvent = event,
            variables = resolvedVars,
            workflowId = workflowId
        )

        val completedNodes = Collections.synchronizedList(mutableListOf<String>())
        val failedNodes = Collections.synchronizedList(mutableListOf<String>())
        val prunedNodes = Collections.synchronizedSet(mutableSetOf<String>())

        // 2. DAG 각 노드의 In-degree (진입 차수) 계산하여 다이아몬드 합류 노드 1회 실행 보장
        val inDegreeMap = definition.nodes.associate { it.id to AtomicInteger(0) }
        definition.trigger.nextNodeIds.forEach { inDegreeMap[it]?.incrementAndGet() }
        for (node in definition.nodes) {
            node.nextNodeIds.forEach { inDegreeMap[it]?.incrementAndGet() }
            node.branches?.values?.flatten()?.forEach { inDegreeMap[it]?.incrementAndGet() }
        }

        fun prune(nodeId: String) {
            if (inDegreeMap[nodeId]?.decrementAndGet() == 0) {
                prunedNodes.add(nodeId)
                val node = definition.nodes.find { it.id == nodeId } ?: return
                node.nextNodeIds.forEach { prune(it) }
                node.branches?.values?.flatten()?.forEach { prune(it) }
            }
        }

        lateinit var dispatchNode: suspend (String) -> Unit

        suspend fun executeNode(node: WorkflowNode) {
            log.info("[{}] Executing node: id={}, type={}", currentContext.correlationId, node.id, node.nodeType)
            val executor = executors[node.nodeType]
                ?: throw IllegalArgumentException("Unsupported node executor: '${node.nodeType}'")

            val snapshotContext = contextMutex.withLock { currentContext.copy(currentNodeId = node.id) }
            val result = try {
                executor.execute(snapshotContext, node.inputs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NodeResult.Failure(e.message ?: "Unknown error", "EXECUTION_EXCEPTION")
            }

            when (result) {
                is NodeResult.Success -> {
                    log.info("[{}] Node completed: id={}", currentContext.correlationId, node.id)
                    completedNodes.add(node.id)
                    if (result.outputVariables.isNotEmpty()) {
                        contextMutex.withLock {
                            currentContext = currentContext.copy(
                                variables = currentContext.variables + result.outputVariables
                            )
                        }
                    }

                    // 다음 분기 노드 결정 및 In-degree Barrier 기반 디스패치
                    val nextIds = if (node.nodeType == "CONDITION_BRANCH") {
                        node.branches?.forEach { (branch, targets) ->
                            if (branch != result.branch) targets.forEach { prune(it) }
                        }
                        node.branches?.get(result.branch) ?: emptyList()
                    } else {
                        node.nextNodeIds
                    }

                    if (nextIds.size > 1) {
                        coroutineScope {
                            nextIds.map { nextId -> async { dispatchNode(nextId) } }.awaitAll()
                        }
                    } else if (nextIds.size == 1) {
                        dispatchNode(nextIds.first())
                    }
                }
                is NodeResult.Failure -> {
                    log.warn("[{}] Node failed: id={}, reason={}, code={}", currentContext.correlationId, node.id, result.reason, result.errorCode)
                    failedNodes.add(node.id)

                    // continueOnError 설정 시 실패를 기록하되 후속 파이프라인으로 In-degree 감쇄 및 진행 허용
                    if (node.continueOnError && node.nextNodeIds.isNotEmpty()) {
                        if (node.nextNodeIds.size > 1) {
                            coroutineScope {
                                node.nextNodeIds.map { nextId -> async { dispatchNode(nextId) } }.awaitAll()
                            }
                        } else {
                            dispatchNode(node.nextNodeIds.first())
                        }
                    }
                }
            }
        }

        dispatchNode = { nodeId ->
            val rem = inDegreeMap[nodeId]?.decrementAndGet()
            if (rem == 0 && !prunedNodes.contains(nodeId)) {
                executeNode(definition.findNode(nodeId))
            }
        }

        // 트리거의 시작 노드 디스패치 (병렬 분기 지원)
        coroutineScope {
            definition.trigger.nextNodeIds.map { startId ->
                async { dispatchNode(startId) }
            }.awaitAll()
        }

        val status = when {
            failedNodes.isEmpty() -> "SUCCESS"
            completedNodes.isNotEmpty() -> "PARTIAL_FAILURE"
            else -> "FAILURE"
        }

        log.info("[{}] Workflow finished: status={}, completed={}, failed={}", event.correlationId, status, completedNodes.size, failedNodes.size)

        // 종단 단 1회 비동기 감사 로그 기록
        val detailsJson = buildJsonObject {
            put("status", status)
            put("completed_nodes", buildJsonArray { completedNodes.forEach { add(JsonPrimitive(it)) } })
            put("failed_nodes", buildJsonArray { failedNodes.forEach { add(JsonPrimitive(it)) } })
        }.toString()

        auditLogger.record(
            tenantId = event.tenantId,
            correlationId = event.correlationId,
            actorType = event.actor?.type ?: "SYSTEM",
            actorId = event.actor?.id ?: "system",
            action = "WORKFLOW_EXECUTE",
            status = status,
            detailsJson = detailsJson
        )

        return ExecutionSummary(
            status = status,
            completedNodes = completedNodes.toList(),
            failedNodes = failedNodes.toList()
        )
    }
}
