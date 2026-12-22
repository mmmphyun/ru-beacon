package com.rubeacon.api.routes

import com.rubeacon.api.auth.AuthConfig
import com.rubeacon.api.auth.DiscordOAuthService
import com.rubeacon.api.auth.resolveUserSession
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.db.WorkflowVersions
import com.rubeacon.api.db.Workflows
import com.rubeacon.api.redis.RedisEventPublisher
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import org.slf4j.LoggerFactory
import java.time.OffsetDateTime
import java.util.UUID

@Serializable
data class CreateWorkflowRequest(
    val tenantId: String,
    val name: String,
    val description: String? = null,
    val definition: String
)

@Serializable
data class CreateVersionRequest(
    val definition: String
)

@Serializable
data class DeployWorkflowRequest(
    val version: Int? = null
)

@Serializable
data class RollbackWorkflowRequest(
    val targetVersion: Int
)

@Serializable
data class UpdateWorkflowRequest(
    val name: String? = null,
    val description: String? = null,
    val definition: String? = null,
    val activate: Boolean = false
)

@Serializable
data class ToggleWorkflowRequest(
    val active: Boolean,
    val version: Int? = null
)

@Serializable
data class WorkflowSummaryDto(
    val id: String,
    val tenantId: String,
    val name: String,
    val description: String?,
    val activeVersion: Int?,
    val createdAt: String,
    val updatedAt: String
)

@Serializable
data class WorkflowVersionDto(
    val id: String,
    val version: Int,
    val status: String,
    val definition: String,
    val publishedAt: String?,
    val createdAt: String
)

@Serializable
data class WorkflowDetailDto(
    val id: String,
    val tenantId: String,
    val name: String,
    val description: String?,
    val activeVersion: Int?,
    val versions: List<WorkflowVersionDto>
)

@Serializable
data class CycleErrorResponse(
    val error: String,
    val message: String,
    val cycleNodes: List<String>
)

@Serializable
data class WorkflowActionResponse(
    val workflowId: String,
    val version: Int? = null,
    val activeVersion: Int? = null,
    val status: String
)

private val logger = LoggerFactory.getLogger("WorkflowRoute")

/**
 * 워크플로우 정의 JSON의 기본 문법을 검증하고 JsonObject를 파싱함.
 */
fun parseWorkflowJson(definitionJson: String): JsonObject? {
    if (definitionJson.isBlank()) return null
    return try {
        val obj = Json.parseToJsonElement(definitionJson).jsonObject
        val nodeCount = obj["nodes"]?.jsonArray?.size ?: 0
        if (nodeCount > 200) return null
        obj
    } catch (_: Exception) {
        null
    }
}

/**
 * 활성 워크플로우 버전을 원자적으로 전환하는 트랜잭션 헬퍼.
 */
private fun switchActiveWorkflowVersion(workflowId: String, targetVer: Int, now: OffsetDateTime) {
    transaction {
        WorkflowVersions.update({
            (WorkflowVersions.workflowId eq workflowId) and (WorkflowVersions.status eq "ACTIVE")
        }) {
            it[status] = "INACTIVE"
        }

        WorkflowVersions.update({
            (WorkflowVersions.workflowId eq workflowId) and (WorkflowVersions.version eq targetVer)
        }) {
            it[status] = "ACTIVE"
            it[publishedAt] = now
        }

        Workflows.update({ Workflows.id eq workflowId }) {
            it[activeVersion] = targetVer
            it[updatedAt] = now
        }
    }
}

/**
 * 워크플로우 AST 내 노드 순환 참조(Cycle)를 탐지하는 DFS 유틸리티.
 * docs/WORKFLOW_ENGINE_SPEC.md §4 명세 준수.
 */
fun detectCycle(definitionJson: String): List<String>? {
    val json = parseWorkflowJson(definitionJson) ?: return null

    val adjacency = mutableMapOf<String, MutableList<String>>()
    val nodes = json["nodes"]?.jsonArray ?: JsonArray(emptyList())

    for (nodeEl in nodes) {
        val nodeObj = nodeEl.jsonObject
        val id = nodeObj["id"]?.jsonPrimitive?.content ?: continue
        val targets = adjacency.getOrPut(id) { mutableListOf() }

        // next_node_ids 수집
        nodeObj["next_node_ids"]?.jsonArray?.forEach {
            targets.add(it.jsonPrimitive.content)
        }

        // branches (on_true, on_false) 수집
        nodeObj["branches"]?.jsonObject?.values?.forEach { branchList ->
            branchList.jsonArray.forEach {
                targets.add(it.jsonPrimitive.content)
            }
        }
    }

    // DFS 기반 사이클 탐지
    val visited = mutableMapOf<String, Int>() // 0: unvisited, 1: visiting, 2: visited
    val path = mutableListOf<String>()

    fun dfs(current: String): List<String>? {
        visited[current] = 1
        path.add(current)

        for (next in adjacency[current] ?: emptyList()) {
            when (visited[next]) {
                1 -> {
                    val cycleStart = path.indexOf(next)
                    return path.subList(cycleStart, path.size) + next
                }
                null, 0 -> {
                    val res = dfs(next)
                    if (res != null) return res
                }
            }
        }

        path.removeAt(path.size - 1)
        visited[current] = 2
        return null
    }

    for (nodeId in adjacency.keys) {
        if (visited[nodeId] == null || visited[nodeId] == 0) {
            val cycle = dfs(nodeId)
            if (cycle != null) return cycle
        }
    }

    return null
}

private suspend fun ApplicationCall.hasWorkflowTenantAccess(tenantId: String, oauthService: DiscordOAuthService): Boolean {
    val session = resolveUserSession() ?: return false
    if (AuthConfig.isDevMockAuth) return true
    val tenantRow = transaction { Tenants.selectAll().where { Tenants.id eq tenantId }.singleOrNull() } ?: return false
    val guildId: String = tenantRow[Tenants.discordGuildId]
    val adminRoleId: String? = tenantRow[Tenants.adminRoleId]
    val cachedGuilds: List<com.rubeacon.api.auth.DiscordGuildInfo> = oauthService.getCachedUserGuilds(session.discordUserId)
    val guild = cachedGuilds.find { g -> g.id == guildId } ?: return false
    val isOwner = guild.isOwner
    val hasAdminRole = oauthService.hasTenantAdminRole(session.discordUserId, guild, adminRoleId)
    return isOwner || hasAdminRole
}

private fun countOtherActiveWorkflows(tenantId: String, excludeWorkflowId: String): Long = transaction {
    Workflows.selectAll()
        .where {
            (Workflows.tenantId eq tenantId) and
                (Workflows.id neq excludeWorkflowId) and
                Workflows.activeVersion.isNotNull()
        }
        .count()
}

fun Route.workflowRoutes(
    oauthService: DiscordOAuthService,
    redisPublisher: RedisEventPublisher? = null,
    maxActiveWorkflowsPerTenant: Int = 10
) {
    route("/api/v1/workflows") {
        // 목록 조회
        get {
            val tenantId = call.request.queryParameters["tenantId"]
            if (tenantId.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "tenantId is required"))
                return@get
            }

            if (!call.hasWorkflowTenantAccess(tenantId, oauthService)) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 테넌트의 워크플로우를 열람할 권한이 없습니다."))
                return@get
            }

            val list = transaction {
                Workflows.selectAll()
                    .where { Workflows.tenantId eq tenantId }
                    .orderBy(Workflows.updatedAt, SortOrder.DESC)
                    .map {
                        WorkflowSummaryDto(
                            id = it[Workflows.id],
                            tenantId = it[Workflows.tenantId],
                            name = it[Workflows.name],
                            description = it[Workflows.description],
                            activeVersion = it[Workflows.activeVersion],
                            createdAt = it[Workflows.createdAt].toString(),
                            updatedAt = it[Workflows.updatedAt].toString()
                        )
                    }
            }
            call.respond(HttpStatusCode.OK, list)
        }

        // 워크플로우 단건 상세 조회
        get("/{id}") {
            val workflowId = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)

            val wf = transaction { Workflows.selectAll().where { Workflows.id eq workflowId }.singleOrNull() }
            if (wf == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("error" to "Workflow not found"))
                return@get
            }

            if (!call.hasWorkflowTenantAccess(wf[Workflows.tenantId], oauthService)) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 워크플로우에 대한 접근 권한이 없습니다."))
                return@get
            }

            val detail = transaction {
                val versions = WorkflowVersions.selectAll()
                    .where { WorkflowVersions.workflowId eq workflowId }
                    .orderBy(WorkflowVersions.version, SortOrder.DESC)
                    .map {
                        WorkflowVersionDto(
                            id = it[WorkflowVersions.id],
                            version = it[WorkflowVersions.version],
                            status = it[WorkflowVersions.status],
                            definition = it[WorkflowVersions.definition],
                            publishedAt = it[WorkflowVersions.publishedAt]?.toString(),
                            createdAt = it[WorkflowVersions.createdAt].toString()
                        )
                    }

                WorkflowDetailDto(
                    id = wf[Workflows.id],
                    tenantId = wf[Workflows.tenantId],
                    name = wf[Workflows.name],
                    description = wf[Workflows.description],
                    activeVersion = wf[Workflows.activeVersion],
                    versions = versions
                )
            }
            call.respond(HttpStatusCode.OK, detail)
        }

        // 워크플로우 생성 (버전 1 DRAFT)
        post {
            val req = call.receive<CreateWorkflowRequest>()

            // 1. 테넌트 존재 여부 검증
            val tenantExists = transaction {
                Tenants.selectAll().where { Tenants.id eq req.tenantId }.count() > 0
            }
            if (!tenantExists) {
                call.respond(HttpStatusCode.NotFound, mapOf("error" to "Tenant '${req.tenantId}' not found"))
                return@post
            }

            if (!call.hasWorkflowTenantAccess(req.tenantId, oauthService)) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 테넌트에 워크플로우를 생성할 권한이 없습니다."))
                return@post
            }

            // 2. 정의 JSON 유효성 사전 검증
            if (parseWorkflowJson(req.definition) == null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    mapOf("error" to "MALFORMED_JSON", "message" to "Workflow definition is empty or invalid JSON")
                )
                return@post
            }

            val workflowId = "wf_" + UUID.randomUUID().toString().replace("-", "").take(16)
            val versionId = "wfv_" + UUID.randomUUID().toString().replace("-", "").take(16)
            val now = OffsetDateTime.now()

            transaction {
                Workflows.insert {
                    it[id] = workflowId
                    it[tenantId] = req.tenantId
                    it[name] = req.name
                    it[description] = req.description
                    it[activeVersion] = null
                    it[createdAt] = now
                    it[updatedAt] = now
                }

                WorkflowVersions.insert {
                    it[id] = versionId
                    it[this.workflowId] = workflowId
                    it[tenantId] = req.tenantId
                    it[version] = 1
                    it[status] = "DRAFT"
                    it[definition] = req.definition
                    it[publishedAt] = null
                    it[createdAt] = now
                }
            }

            logger.info("[Workflow] Created workflowId={}, tenantId={}, version=1", workflowId, req.tenantId)
            call.respond(HttpStatusCode.Created, WorkflowActionResponse(
                workflowId = workflowId,
                version = 1,
                status = "DRAFT"
            ))
        }

        // 새 버전 DRAFT 등록
        post("/{id}/versions") {
            val workflowId = call.parameters["id"] ?: return@post call.respond(HttpStatusCode.BadRequest)

            val wf = transaction { Workflows.selectAll().where { Workflows.id eq workflowId }.singleOrNull() }
            if (wf == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("error" to "Workflow not found"))
                return@post
            }

            if (!call.hasWorkflowTenantAccess(wf[Workflows.tenantId], oauthService)) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 워크플로우에 대한 수정 권한이 없습니다."))
                return@post
            }

            val req = call.receive<CreateVersionRequest>()

            // 정의 JSON 유효성 사전 검증
            if (parseWorkflowJson(req.definition) == null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    mapOf("error" to "MALFORMED_JSON", "message" to "Workflow definition is empty or invalid JSON")
                )
                return@post
            }

            val now = OffsetDateTime.now()

            val newVersion = transaction {
                val wf = Workflows.selectAll().where { Workflows.id eq workflowId }.singleOrNull()
                    ?: return@transaction null

                val maxVersion = WorkflowVersions.selectAll()
                    .where { WorkflowVersions.workflowId eq workflowId }
                    .maxOfOrNull { it[WorkflowVersions.version] } ?: 0

                val nextVer = maxVersion + 1
                val versionId = "wfv_" + UUID.randomUUID().toString().replace("-", "").take(16)

                WorkflowVersions.insert {
                    it[id] = versionId
                    it[this.workflowId] = workflowId
                    it[tenantId] = wf[Workflows.tenantId]
                    it[version] = nextVer
                    it[status] = "DRAFT"
                    it[definition] = req.definition
                    it[publishedAt] = null
                    it[createdAt] = now
                }

                Workflows.update({ Workflows.id eq workflowId }) {
                    it[updatedAt] = now
                }

                nextVer
            }

            if (newVersion == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("error" to "Workflow not found"))
            } else {
                logger.info("[Workflow] Created new version={} for workflowId={}", newVersion, workflowId)
                call.respond(HttpStatusCode.Created, WorkflowActionResponse(
                    workflowId = workflowId,
                    version = newVersion,
                    status = "DRAFT"
                ))
            }
        }

        // 워크플로우 배포 (PUBLISH / DEPLOY)
        post("/{id}/deploy") {
            val workflowId = call.parameters["id"] ?: return@post call.respond(HttpStatusCode.BadRequest)

            val wf = transaction { Workflows.selectAll().where { Workflows.id eq workflowId }.singleOrNull() }
            if (wf == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("error" to "Workflow not found"))
                return@post
            }

            if (!call.hasWorkflowTenantAccess(wf[Workflows.tenantId], oauthService)) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 워크플로우에 대한 배포 권한이 없습니다."))
                return@post
            }

            val req = try { call.receive<DeployWorkflowRequest>() } catch (_: Exception) { DeployWorkflowRequest() }
            val now = OffsetDateTime.now()

            // 1. 배포 대상 버전 확인
            val targetVerRow = transaction {
                val query = WorkflowVersions.selectAll().where { WorkflowVersions.workflowId eq workflowId }
                if (req.version != null) {
                    query.andWhere { WorkflowVersions.version eq req.version }.singleOrNull()
                } else {
                    query.orderBy(WorkflowVersions.version, SortOrder.DESC).firstOrNull()
                }
            } ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("error" to "Target version not found"))

            val definitionJson = targetVerRow[WorkflowVersions.definition]

            // 2. JSON 문법 및 DAG 사이클 검증
            if (parseWorkflowJson(definitionJson) == null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    mapOf("error" to "MALFORMED_JSON", "message" to "Workflow definition is empty or invalid JSON")
                )
                return@post
            }

            val cycle = detectCycle(definitionJson)
            if (cycle != null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    CycleErrorResponse(
                        error = "WORKFLOW_CYCLE_DETECTED",
                        message = "Workflow contains cyclic loop in DAG",
                        cycleNodes = cycle
                    )
                )
                return@post
            }

            val targetVer = targetVerRow[WorkflowVersions.version]
            val tenantId = wf[Workflows.tenantId]

            if (countOtherActiveWorkflows(tenantId, workflowId) >= maxActiveWorkflowsPerTenant) {
                call.respond(
                    HttpStatusCode.Conflict,
                    mapOf(
                        "error" to "WORKFLOW_QUOTA_EXCEEDED",
                        "message" to "무료 티어 활성 워크플로우 한도(${maxActiveWorkflowsPerTenant}개)를 초과했습니다."
                    )
                )
                return@post
            }

            // 3. 상태 전이 및 activeVersion 원자적 갱신
            switchActiveWorkflowVersion(workflowId, targetVer, now)
            redisPublisher?.publishWorkflowInvalidate(tenantId, workflowId)

            logger.info("[Workflow] Deployed workflowId={}, version={}", workflowId, targetVer)
            call.respond(HttpStatusCode.OK, WorkflowActionResponse(
                workflowId = workflowId,
                activeVersion = targetVer,
                status = "ACTIVE"
            ))
        }

        // 워크플로우 메타/정의 수정
        put("/{id}") {
            val workflowId = call.parameters["id"] ?: return@put call.respond(HttpStatusCode.BadRequest)
            val wf = transaction { Workflows.selectAll().where { Workflows.id eq workflowId }.singleOrNull() }
            if (wf == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("error" to "Workflow not found"))
                return@put
            }
            val tenantId = wf[Workflows.tenantId]
            if (!call.hasWorkflowTenantAccess(tenantId, oauthService)) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 워크플로우를 수정할 권한이 없습니다."))
                return@put
            }

            val req = call.receive<UpdateWorkflowRequest>()
            if (req.definition != null) {
                if (parseWorkflowJson(req.definition) == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        mapOf("error" to "MALFORMED_JSON", "message" to "Workflow definition is empty or invalid JSON")
                    )
                    return@put
                }
                if (req.activate) {
                    val cycle = detectCycle(req.definition)
                    if (cycle != null) {
                        call.respond(
                            HttpStatusCode.BadRequest,
                            CycleErrorResponse(
                                error = "WORKFLOW_CYCLE_DETECTED",
                                message = "Workflow contains cyclic loop in DAG",
                                cycleNodes = cycle
                            )
                        )
                        return@put
                    }
                    if (countOtherActiveWorkflows(tenantId, workflowId) >= maxActiveWorkflowsPerTenant) {
                        call.respond(
                            HttpStatusCode.Conflict,
                            mapOf(
                                "error" to "WORKFLOW_QUOTA_EXCEEDED",
                                "message" to "무료 티어 활성 워크플로우 한도(${maxActiveWorkflowsPerTenant}개)를 초과했습니다."
                            )
                        )
                        return@put
                    }
                }
            }

            val now = OffsetDateTime.now()
            val updatedVersion = transaction {
                Workflows.update({ Workflows.id eq workflowId }) {
                    if (req.name != null) it[name] = req.name
                    if (req.description != null) it[description] = req.description
                    it[updatedAt] = now
                }
                if (req.definition != null) {
                    val maxVer = WorkflowVersions.selectAll()
                        .where { WorkflowVersions.workflowId eq workflowId }
                        .maxOfOrNull { it[WorkflowVersions.version] } ?: 0
                    val nextVer = maxVer + 1
                    WorkflowVersions.insert {
                        it[id] = "wfv_" + UUID.randomUUID().toString().replace("-", "").take(16)
                        it[this.workflowId] = workflowId
                        it[this.tenantId] = tenantId
                        it[version] = nextVer
                        it[status] = "DRAFT"
                        it[definition] = req.definition
                        it[publishedAt] = null
                        it[createdAt] = now
                    }
                    nextVer
                } else {
                    null
                }
            }

            var activeVer = wf[Workflows.activeVersion]
            if (updatedVersion != null && req.activate) {
                switchActiveWorkflowVersion(workflowId, updatedVersion, now)
                activeVer = updatedVersion
            }
            if (req.activate || activeVer != null) {
                redisPublisher?.publishWorkflowInvalidate(tenantId, workflowId)
            }

            call.respond(
                HttpStatusCode.OK,
                WorkflowActionResponse(
                    workflowId = workflowId,
                    version = updatedVersion,
                    activeVersion = activeVer,
                    status = if (activeVer != null) "ACTIVE" else "DRAFT"
                )
            )
        }

        // 워크플로우 활성/비활성 토글
        patch("/{id}/toggle") {
            val workflowId = call.parameters["id"] ?: return@patch call.respond(HttpStatusCode.BadRequest)
            val wf = transaction { Workflows.selectAll().where { Workflows.id eq workflowId }.singleOrNull() }
            if (wf == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("error" to "Workflow not found"))
                return@patch
            }
            val tenantId = wf[Workflows.tenantId]
            if (!call.hasWorkflowTenantAccess(tenantId, oauthService)) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 워크플로우의 상태를 변경할 권한이 없습니다."))
                return@patch
            }

            val req = call.receive<ToggleWorkflowRequest>()
            val now = OffsetDateTime.now()

            if (!req.active) {
                transaction {
                    WorkflowVersions.update({
                        (WorkflowVersions.workflowId eq workflowId) and (WorkflowVersions.status eq "ACTIVE")
                    }) {
                        it[status] = "INACTIVE"
                    }
                    Workflows.update({ Workflows.id eq workflowId }) {
                        it[activeVersion] = null
                        it[updatedAt] = now
                    }
                }
                redisPublisher?.publishWorkflowInvalidate(tenantId, workflowId)
                call.respond(
                    HttpStatusCode.OK,
                    WorkflowActionResponse(workflowId = workflowId, activeVersion = null, status = "INACTIVE")
                )
                return@patch
            }

            val targetVerRow = transaction {
                val query = WorkflowVersions.selectAll().where { WorkflowVersions.workflowId eq workflowId }
                if (req.version != null) {
                    query.andWhere { WorkflowVersions.version eq req.version }.singleOrNull()
                } else {
                    query.orderBy(WorkflowVersions.version, SortOrder.DESC).firstOrNull()
                }
            } ?: return@patch call.respond(HttpStatusCode.NotFound, mapOf("error" to "Target version not found"))

            val definitionJson = targetVerRow[WorkflowVersions.definition]
            if (parseWorkflowJson(definitionJson) == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "MALFORMED_JSON", "message" to "Invalid workflow JSON"))
                return@patch
            }
            val cycle = detectCycle(definitionJson)
            if (cycle != null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    CycleErrorResponse("WORKFLOW_CYCLE_DETECTED", "Workflow contains cyclic loop in DAG", cycle)
                )
                return@patch
            }
            if (countOtherActiveWorkflows(tenantId, workflowId) >= maxActiveWorkflowsPerTenant) {
                call.respond(
                    HttpStatusCode.Conflict,
                    mapOf(
                        "error" to "WORKFLOW_QUOTA_EXCEEDED",
                        "message" to "무료 티어 활성 워크플로우 한도(${maxActiveWorkflowsPerTenant}개)를 초과했습니다."
                    )
                )
                return@patch
            }

            val targetVer = targetVerRow[WorkflowVersions.version]
            switchActiveWorkflowVersion(workflowId, targetVer, now)
            redisPublisher?.publishWorkflowInvalidate(tenantId, workflowId)
            call.respond(
                HttpStatusCode.OK,
                WorkflowActionResponse(workflowId = workflowId, activeVersion = targetVer, status = "ACTIVE")
            )
        }

        // 워크플로우 삭제
        delete("/{id}") {
            val workflowId = call.parameters["id"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
            val wf = transaction { Workflows.selectAll().where { Workflows.id eq workflowId }.singleOrNull() }
            if (wf == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("error" to "Workflow not found"))
                return@delete
            }
            val tenantId = wf[Workflows.tenantId]
            if (!call.hasWorkflowTenantAccess(tenantId, oauthService)) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 워크플로우를 삭제할 권한이 없습니다."))
                return@delete
            }

            transaction {
                Workflows.deleteWhere { Workflows.id eq workflowId }
            }
            redisPublisher?.publishWorkflowInvalidate(tenantId, workflowId)
            call.respond(HttpStatusCode.OK, WorkflowActionResponse(workflowId = workflowId, status = "DELETED"))
        }

        // 워크플로우 롤백 (ROLLBACK)
        post("/{id}/rollback") {
            val workflowId = call.parameters["id"] ?: return@post call.respond(HttpStatusCode.BadRequest)

            val wf = transaction { Workflows.selectAll().where { Workflows.id eq workflowId }.singleOrNull() }
            if (wf == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("error" to "Workflow not found"))
                return@post
            }

            if (!call.hasWorkflowTenantAccess(wf[Workflows.tenantId], oauthService)) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 워크플로우에 대한 롤백 권한이 없습니다."))
                return@post
            }

            val req = call.receive<RollbackWorkflowRequest>()
            val now = OffsetDateTime.now()

            val targetVerRow = transaction {
                WorkflowVersions.selectAll()
                    .where { (WorkflowVersions.workflowId eq workflowId) and (WorkflowVersions.version eq req.targetVersion) }
                    .singleOrNull()
            } ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("error" to "Rollback target version not found"))

            val definitionJson = targetVerRow[WorkflowVersions.definition]

            // JSON 문법 및 DAG 사이클 검증 (롤백 엣지케이스 방어)
            if (parseWorkflowJson(definitionJson) == null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    mapOf("error" to "MALFORMED_JSON", "message" to "Target version contains invalid JSON definition")
                )
                return@post
            }

            val cycle = detectCycle(definitionJson)
            if (cycle != null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    CycleErrorResponse(
                        error = "WORKFLOW_CYCLE_DETECTED",
                        message = "Rollback target contains cyclic loop in DAG",
                        cycleNodes = cycle
                    )
                )
                return@post
            }

            val tenantId = wf[Workflows.tenantId]
            if (countOtherActiveWorkflows(tenantId, workflowId) >= maxActiveWorkflowsPerTenant) {
                call.respond(
                    HttpStatusCode.Conflict,
                    mapOf(
                        "error" to "WORKFLOW_QUOTA_EXCEEDED",
                        "message" to "무료 티어 활성 워크플로우 한도(${maxActiveWorkflowsPerTenant}개)를 초과했습니다."
                    )
                )
                return@post
            }

            switchActiveWorkflowVersion(workflowId, req.targetVersion, now)
            redisPublisher?.publishWorkflowInvalidate(tenantId, workflowId)

            logger.info("[Workflow] Rolled back workflowId={}, targetVersion={}", workflowId, req.targetVersion)
            call.respond(HttpStatusCode.OK, WorkflowActionResponse(
                workflowId = workflowId,
                activeVersion = req.targetVersion,
                status = "ACTIVE"
            ))
        }
    }
}
