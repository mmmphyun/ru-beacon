package com.rubeacon.api.routes

import com.rubeacon.api.auth.AuthConfig
import com.rubeacon.api.auth.DiscordOAuthService
import com.rubeacon.api.auth.requireTenantAccess
import com.rubeacon.api.auth.resolveUserSession
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.db.WorkflowVersions
import com.rubeacon.api.db.Workflows
import com.rubeacon.api.redis.RedisEventPublisher
import com.rubeacon.api.service.ChannelCheckResult
import com.rubeacon.api.service.DiscordBotRestService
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
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.max
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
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
private val WORKFLOW_SNOWFLAKE_REGEX = Regex("^\\d{17,20}$")
private val DISCORD_CHANNEL_NODE_TYPES = setOf("DISCORD_SEND_MESSAGE", "DISCORD_SEND_EMBED")

internal fun extractDiscordChannelIds(obj: JsonObject): List<String> {
    val nodes = obj["nodes"]?.jsonArray ?: return emptyList()
    return nodes.mapNotNull { el ->
        val nodeObj = el as? JsonObject ?: return@mapNotNull null
        val nodeType = (nodeObj["node_type"] as? JsonPrimitive)?.content ?: return@mapNotNull null
        if (nodeType !in DISCORD_CHANNEL_NODE_TYPES) return@mapNotNull null
        val inputs = nodeObj["inputs"] as? JsonObject ?: return@mapNotNull null
        val channelId = (inputs["channel_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        channelId?.takeIf { it.isNotEmpty() }
    }.distinct()
}

private suspend fun ApplicationCall.validateWorkflowChannels(
    tenantId: String,
    definitionJson: String,
    botRestService: DiscordBotRestService?
): Boolean {
    val obj = parseWorkflowJson(definitionJson) ?: return true
    val channelIds = extractDiscordChannelIds(obj)
    if (channelIds.isEmpty()) return true
    for (chId in channelIds) {
        if (!WORKFLOW_SNOWFLAKE_REGEX.matches(chId)) {
            respond(HttpStatusCode.BadRequest, mapOf("error" to "INVALID_CHANNEL_ID", "message" to "유효하지 않은 Discord channel_id입니다."))
            return false
        }
    }
    if (botRestService == null) return true
    val guildId = newSuspendedTransaction(Dispatchers.IO) {
        Tenants.selectAll().where { Tenants.id eq tenantId }.singleOrNull()?.get(Tenants.discordGuildId)
    } ?: run {
        respond(HttpStatusCode.NotFound, mapOf("error" to "존재하지 않는 테넌트입니다."))
        return false
    }
    for (chId in channelIds) {
        when (botRestService.isChannelInGuild(guildId, chId, allowWhenBotUnconfigured = AuthConfig.isDevMockAuth)) {
            ChannelCheckResult.NOT_IN_GUILD -> {
                respond(HttpStatusCode.Forbidden, mapOf("error" to "CHANNEL_NOT_IN_GUILD", "message" to "지정한 채널이 현재 Discord 서버에 속하지 않습니다."))
                return false
            }
            ChannelCheckResult.BOT_UNAVAILABLE -> {
                respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "BOT_UNAVAILABLE", "message" to "Discord 채널 소유권을 확인할 수 없습니다."))
                return false
            }
            ChannelCheckResult.VALID -> Unit
        }
    }
    return true
}

/**
 * 워크플로우 정의 JSON의 문법과 SSOT 필수 스키마를 검증하고 JsonObject를 파싱함.
 */
fun parseWorkflowJson(definitionJson: String): JsonObject? {
    if (definitionJson.isBlank()) return null
    return try {
        val obj = Json.parseToJsonElement(definitionJson).jsonObject
        val version = obj["version"]?.jsonPrimitive?.intOrNull ?: return null
        if (version < 1) return null
        val triggerObj = obj["trigger"]?.jsonObject ?: return null
        if (triggerObj["event_type"]?.jsonPrimitive?.content.isNullOrBlank()) return null
        val cooldown = obj["cooldown_seconds"]?.jsonPrimitive?.intOrNull ?: 0
        if (cooldown < 0) return null
        val nodes = obj["nodes"]?.jsonArray ?: return null
        if (nodes.size > 200) return null
        for (nodeEl in nodes) {
            val nodeObj = nodeEl as? JsonObject ?: return null
            val nodeId = (nodeObj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (nodeId.isNullOrBlank()) return null
            nodeObj["next_node_ids"]?.let { nextEl ->
                val arr = nextEl as? JsonArray ?: return null
                if (arr.any { (it as? JsonPrimitive)?.isString != true }) return null
            }
            nodeObj["branches"]?.let { branchesEl ->
                val bObj = branchesEl as? JsonObject ?: return null
                for (branchList in bObj.values) {
                    val arr = branchList as? JsonArray ?: return null
                    if (arr.any { (it as? JsonPrimitive)?.isString != true }) return null
                }
            }
        }
        obj
    } catch (_: Exception) {
        null
    }
}

/**
 * 활성 워크플로우 버전을 단일 트랜잭션(부모 Tenants FOR UPDATE 직렬화)에서 전환함.
 */
private fun activateInTx(
    tenantId: String,
    workflowId: String,
    targetVer: Int,
    actorId: String,
    action: String,
    maxActiveWorkflowsPerTenant: Int,
    now: OffsetDateTime
): Boolean {
    // 부모 테넌트 행 잠금으로 동시 deploy/toggle 쿼터 TOCTOU 차단
    Tenants.selectAll().where { Tenants.id eq tenantId }.forUpdate().singleOrNull()
    val otherActive = Workflows.selectAll()
        .where {
            (Workflows.tenantId eq tenantId) and
                (Workflows.id neq workflowId) and
                Workflows.activeVersion.isNotNull()
        }
        .count()
    if (otherActive >= maxActiveWorkflowsPerTenant) return false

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
    recordAuditLogInTx(
        tenantId = tenantId,
        actorId = actorId,
        action = action,
        targetType = "WORKFLOW",
        targetId = workflowId,
        detailsJson = """{"version":$targetVer}"""
    )
    return true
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

private suspend fun ApplicationCall.authorizeWorkflow(
    workflowId: String,
    oauthService: DiscordOAuthService
): Pair<String, Int?>? {
    if (resolveUserSession() == null) {
        respond(HttpStatusCode.Unauthorized, mapOf("error" to "인증 세션이 필요합니다."))
        return null
    }
    val wf = newSuspendedTransaction(Dispatchers.IO) { Workflows.selectAll().where { Workflows.id eq workflowId }.singleOrNull() }
    if (wf == null) {
        respond(HttpStatusCode.NotFound, mapOf("error" to "Workflow not found"))
        return null
    }
    val tenantId = wf[Workflows.tenantId]
    requireTenantAccess(tenantId, oauthService) ?: return null
    return tenantId to wf[Workflows.activeVersion]
}

private suspend fun ApplicationCall.activateWorkflowVersion(
    workflowId: String,
    tenantId: String,
    actorId: String,
    targetVersion: Int?,
    action: String,
    redisPublisher: RedisEventPublisher?,
    maxActiveWorkflowsPerTenant: Int
) {
    val targetVerRow = newSuspendedTransaction(Dispatchers.IO) {
        val query = WorkflowVersions.selectAll().where { WorkflowVersions.workflowId eq workflowId }
        if (targetVersion != null) {
            query.andWhere { WorkflowVersions.version eq targetVersion }.singleOrNull()
        } else {
            query.orderBy(WorkflowVersions.version, SortOrder.DESC).firstOrNull()
        }
    } ?: run {
        respond(HttpStatusCode.NotFound, mapOf("error" to "Target version not found"))
        return
    }

    val definitionJson = targetVerRow[WorkflowVersions.definition]
    if (parseWorkflowJson(definitionJson) == null) {
        respond(HttpStatusCode.BadRequest, mapOf("error" to "MALFORMED_JSON", "message" to "Workflow definition is empty or invalid JSON"))
        return
    }
    val cycle = detectCycle(definitionJson)
    if (cycle != null) {
        respond(HttpStatusCode.BadRequest, CycleErrorResponse("WORKFLOW_CYCLE_DETECTED", "Workflow contains cyclic loop in DAG", cycle))
        return
    }

    val targetVer = targetVerRow[WorkflowVersions.version]
    val activated = newSuspendedTransaction(Dispatchers.IO) {
        activateInTx(tenantId, workflowId, targetVer, actorId, action, maxActiveWorkflowsPerTenant, OffsetDateTime.now())
    }
    if (!activated) {
        respond(
            HttpStatusCode.Conflict,
            mapOf("error" to "WORKFLOW_QUOTA_EXCEEDED", "message" to "무료 티어 활성 워크플로우 한도(${maxActiveWorkflowsPerTenant}개)를 초과했습니다.")
        )
        return
    }
    redisPublisher?.publishWorkflowInvalidate(tenantId, workflowId)
    respond(HttpStatusCode.OK, WorkflowActionResponse(workflowId = workflowId, activeVersion = targetVer, status = "ACTIVE"))
}

fun Route.workflowRoutes(
    oauthService: DiscordOAuthService,
    redisPublisher: RedisEventPublisher? = null,
    maxActiveWorkflowsPerTenant: Int = 10,
    botRestService: DiscordBotRestService? = null
) {
    route("/api/v1/workflows") {
        get {
            val tenantId = call.request.queryParameters["tenantId"]
            if (tenantId.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "tenantId is required"))
                return@get
            }
            call.requireTenantAccess(tenantId, oauthService) ?: return@get

            val list = newSuspendedTransaction(Dispatchers.IO) {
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

        get("/{id}") {
            val workflowId = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            call.authorizeWorkflow(workflowId, oauthService) ?: return@get

            val detail = newSuspendedTransaction(Dispatchers.IO) {
                val wf = Workflows.selectAll().where { Workflows.id eq workflowId }.singleOrNull() ?: return@newSuspendedTransaction null
                val versions = WorkflowVersions.selectAll()
                    .where { WorkflowVersions.workflowId eq workflowId }
                    .orderBy(WorkflowVersions.version, SortOrder.DESC)
                    .limit(50)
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
            } ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "Workflow not found"))
            call.respond(HttpStatusCode.OK, detail)
        }

        post {
            val session = call.resolveUserSession()
                ?: return@post call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "인증 세션이 필요합니다."))
            val req = call.receiveJsonBounded<CreateWorkflowRequest>(131_072) ?: return@post
            if (req.name.isBlank() || req.name.length > 100) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "워크플로우 이름은 1자 이상 100자 이하여야 합니다."))
                return@post
            }
            call.requireTenantAccess(req.tenantId, oauthService) ?: return@post
            if (req.definition.toByteArray(Charsets.UTF_8).size > 65_536) {
                call.respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to "워크플로우 정의는 64KB 이하여야 합니다."))
                return@post
            }
            if (parseWorkflowJson(req.definition) == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "MALFORMED_JSON", "message" to "Workflow definition is empty or invalid JSON"))
                return@post
            }
            if (!call.validateWorkflowChannels(req.tenantId, req.definition, botRestService)) return@post

            val workflowId = "wf_" + UUID.randomUUID().toString().replace("-", "").take(16)
            val versionId = "wfv_" + UUID.randomUUID().toString().replace("-", "").take(16)
            val now = OffsetDateTime.now()
            val created = newSuspendedTransaction(Dispatchers.IO) {
                val totalCount = Workflows.selectAll().where { Workflows.tenantId eq req.tenantId }.count()
                if (totalCount >= 100L) {
                    return@newSuspendedTransaction false
                }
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
                recordAuditLogInTx(req.tenantId, session.discordUserId, "WORKFLOW_CREATE", "WORKFLOW", workflowId)
                true
            }
            if (!created) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to "테넌트당 워크플로우 최대 생성 한도(100개)를 초과했습니다."))
                return@post
            }
            call.respond(HttpStatusCode.Created, WorkflowActionResponse(workflowId = workflowId, version = 1, status = "DRAFT"))
        }

        post("/{id}/versions") {
            val workflowId = call.parameters["id"] ?: return@post call.respond(HttpStatusCode.BadRequest)
            val (tenantId, _) = call.authorizeWorkflow(workflowId, oauthService) ?: return@post
            val actorId = call.resolveUserSession()?.discordUserId ?: "system"
            val req = call.receiveJsonBounded<CreateVersionRequest>(131_072) ?: return@post
            if (req.definition.toByteArray(Charsets.UTF_8).size > 65_536) {
                call.respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to "워크플로우 정의는 64KB 이하여야 합니다."))
                return@post
            }
            if (parseWorkflowJson(req.definition) == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "MALFORMED_JSON", "message" to "Workflow definition is empty or invalid JSON"))
                return@post
            }
            if (!call.validateWorkflowChannels(tenantId, req.definition, botRestService)) return@post

            val now = OffsetDateTime.now()
            val newVersion = newSuspendedTransaction(Dispatchers.IO) {
                Tenants.selectAll().where { Tenants.id eq tenantId }.forUpdate().singleOrNull()
                val versionCount = WorkflowVersions.selectAll().where { WorkflowVersions.workflowId eq workflowId }.count()
                if (versionCount >= 50L) {
                    return@newSuspendedTransaction -1
                }
                val maxExpr = WorkflowVersions.version.max()
                val maxVersion = WorkflowVersions.select(maxExpr)
                    .where { WorkflowVersions.workflowId eq workflowId }
                    .singleOrNull()?.get(maxExpr) ?: 0
                val nextVer = maxVersion + 1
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
                Workflows.update({ Workflows.id eq workflowId }) { it[updatedAt] = now }
                recordAuditLogInTx(
                    tenantId = tenantId,
                    actorId = actorId,
                    action = "WORKFLOW_VERSION_CREATE",
                    targetType = "WORKFLOW",
                    targetId = workflowId,
                    detailsJson = """{"version":$nextVer}"""
                )
                nextVer
            }
            if (newVersion == -1) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to "워크플로우당 버전 최대 한도(50개)를 초과했습니다."))
                return@post
            }
            call.respond(HttpStatusCode.Created, WorkflowActionResponse(workflowId = workflowId, version = newVersion, status = "DRAFT"))
        }

        post("/{id}/deploy") {
            val workflowId = call.parameters["id"] ?: return@post call.respond(HttpStatusCode.BadRequest)
            val (tenantId, _) = call.authorizeWorkflow(workflowId, oauthService) ?: return@post
            val actorId = call.resolveUserSession()?.discordUserId ?: "system"
            val rawDeploy = try {
                call.readUtf8BoundedOrThrow(8_192)
            } catch (_: PayloadTooLargeException) {
                call.respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to "요청 본문 크기 상한(8192B)을 초과했습니다."))
                return@post
            }
            val req = if (rawDeploy.isBlank()) {
                DeployWorkflowRequest()
            } else {
                try {
                    sharedBoundedJson.decodeFromString<DeployWorkflowRequest>(rawDeploy)
                } catch (_: Exception) {
                    DeployWorkflowRequest()
                }
            }
            val deployDef = newSuspendedTransaction(Dispatchers.IO) {
                val targetVer = req.version ?: WorkflowVersions.selectAll()
                    .where { WorkflowVersions.workflowId eq workflowId }
                    .orderBy(WorkflowVersions.version, SortOrder.DESC)
                    .limit(1)
                    .singleOrNull()?.get(WorkflowVersions.version)
                if (targetVer != null) {
                    WorkflowVersions.selectAll()
                        .where { (WorkflowVersions.workflowId eq workflowId) and (WorkflowVersions.version eq targetVer) }
                        .singleOrNull()?.get(WorkflowVersions.definition)
                } else null
            }
            if (deployDef != null && !call.validateWorkflowChannels(tenantId, deployDef, botRestService)) return@post
            call.activateWorkflowVersion(workflowId, tenantId, actorId, req.version, "WORKFLOW_DEPLOY", redisPublisher, maxActiveWorkflowsPerTenant)
        }

        put("/{id}") {
            val workflowId = call.parameters["id"] ?: return@put call.respond(HttpStatusCode.BadRequest)
            val (tenantId, _) = call.authorizeWorkflow(workflowId, oauthService) ?: return@put
            val actorId = call.resolveUserSession()?.discordUserId ?: "system"
            val req = call.receiveJsonBounded<UpdateWorkflowRequest>(131_072) ?: return@put
            if (req.name != null && (req.name.isBlank() || req.name.length > 100)) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "워크플로우 이름은 1자 이상 100자 이하여야 합니다."))
                return@put
            }
            if (req.definition != null) {
                if (req.definition.toByteArray(Charsets.UTF_8).size > 65_536) {
                    call.respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to "워크플로우 정의는 64KB 이하여야 합니다."))
                    return@put
                }
                if (parseWorkflowJson(req.definition) == null) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "MALFORMED_JSON", "message" to "Workflow definition is empty or invalid JSON"))
                    return@put
                }
                if (!call.validateWorkflowChannels(tenantId, req.definition, botRestService)) return@put
                if (req.activate) {
                    val cycle = detectCycle(req.definition)
                    if (cycle != null) {
                        call.respond(HttpStatusCode.BadRequest, CycleErrorResponse("WORKFLOW_CYCLE_DETECTED", "Workflow contains cyclic loop in DAG", cycle))
                        return@put
                    }
                }
            }

            val now = OffsetDateTime.now()
            val txResult = newSuspendedTransaction(Dispatchers.IO) {
                Tenants.selectAll().where { Tenants.id eq tenantId }.forUpdate().singleOrNull()
                val currentWf = Workflows.selectAll().where { Workflows.id eq workflowId }.singleOrNull()
                    ?: return@newSuspendedTransaction "NOT_FOUND" to (null to null)
                Workflows.update({ Workflows.id eq workflowId }) {
                    if (req.name != null) it[name] = req.name
                    if (req.description != null) it[description] = req.description
                    it[updatedAt] = now
                }
                val nextVer = if (req.definition != null) {
                    val versionCount = WorkflowVersions.selectAll().where { WorkflowVersions.workflowId eq workflowId }.count()
                    if (versionCount >= 50L) {
                        rollback()
                        return@newSuspendedTransaction "VERSION_QUOTA_EXCEEDED" to (null to null)
                    }
                    val maxExpr = WorkflowVersions.version.max()
                    val maxVer = WorkflowVersions.select(maxExpr)
                        .where { WorkflowVersions.workflowId eq workflowId }
                        .singleOrNull()?.get(maxExpr) ?: 0
                    val v = maxVer + 1
                    WorkflowVersions.insert {
                        it[id] = "wfv_" + UUID.randomUUID().toString().replace("-", "").take(16)
                        it[this.workflowId] = workflowId
                        it[this.tenantId] = tenantId
                        it[version] = v
                        it[status] = "DRAFT"
                        it[definition] = req.definition
                        it[publishedAt] = null
                        it[createdAt] = now
                    }
                    v
                } else {
                    null
                }
                var activeVer = currentWf[Workflows.activeVersion]
                if (nextVer != null && req.activate) {
                    if (!activateInTx(tenantId, workflowId, nextVer, actorId, "WORKFLOW_UPDATE_DEPLOY", maxActiveWorkflowsPerTenant, now)) {
                        rollback()
                        return@newSuspendedTransaction "QUOTA_EXCEEDED" to (null to null)
                    }
                    activeVer = nextVer
                } else {
                    recordAuditLogInTx(tenantId, actorId, "WORKFLOW_UPDATE", "WORKFLOW", workflowId)
                }
                "OK" to (nextVer to activeVer)
            }
            when (txResult.first) {
                "NOT_FOUND" -> call.respond(HttpStatusCode.NotFound, mapOf("error" to "Workflow not found"))
                "QUOTA_EXCEEDED" -> call.respond(
                    HttpStatusCode.Conflict,
                    mapOf("error" to "WORKFLOW_QUOTA_EXCEEDED", "message" to "무료 티어 활성 워크플로우 한도(${maxActiveWorkflowsPerTenant}개)를 초과했습니다.")
                )
                "VERSION_QUOTA_EXCEEDED" -> call.respond(
                    HttpStatusCode.Conflict,
                    mapOf("error" to "VERSION_QUOTA_EXCEEDED", "message" to "워크플로우당 버전 최대 한도(50개)를 초과했습니다.")
                )
                else -> {
                    val (updatedVersion, activeVer) = txResult.second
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
            }
        }

        patch("/{id}/toggle") {
            val workflowId = call.parameters["id"] ?: return@patch call.respond(HttpStatusCode.BadRequest)
            val (tenantId, _) = call.authorizeWorkflow(workflowId, oauthService) ?: return@patch
            val actorId = call.resolveUserSession()?.discordUserId ?: "system"
            val req = call.receiveJsonBounded<ToggleWorkflowRequest>(8_192) ?: return@patch
            if (!req.active) {
                val now = OffsetDateTime.now()
                newSuspendedTransaction(Dispatchers.IO) {
                    WorkflowVersions.update({
                        (WorkflowVersions.workflowId eq workflowId) and (WorkflowVersions.status eq "ACTIVE")
                    }) { it[status] = "INACTIVE" }
                    Workflows.update({ Workflows.id eq workflowId }) {
                        it[activeVersion] = null
                        it[updatedAt] = now
                    }
                    recordAuditLogInTx(tenantId, actorId, "WORKFLOW_DISABLE", "WORKFLOW", workflowId)
                }
                redisPublisher?.publishWorkflowInvalidate(tenantId, workflowId)
                call.respond(HttpStatusCode.OK, WorkflowActionResponse(workflowId = workflowId, activeVersion = null, status = "INACTIVE"))
                return@patch
            }
            call.activateWorkflowVersion(workflowId, tenantId, actorId, req.version, "WORKFLOW_ENABLE", redisPublisher, maxActiveWorkflowsPerTenant)
        }

        delete("/{id}") {
            val workflowId = call.parameters["id"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
            val (tenantId, _) = call.authorizeWorkflow(workflowId, oauthService) ?: return@delete
            val actorId = call.resolveUserSession()?.discordUserId ?: "system"
            newSuspendedTransaction(Dispatchers.IO) {
                recordAuditLogInTx(tenantId, actorId, "WORKFLOW_DELETE", "WORKFLOW", workflowId)
                Workflows.deleteWhere { Workflows.id eq workflowId }
            }
            redisPublisher?.publishWorkflowInvalidate(tenantId, workflowId)
            call.respond(HttpStatusCode.OK, WorkflowActionResponse(workflowId = workflowId, status = "DELETED"))
        }

        post("/{id}/rollback") {
            val workflowId = call.parameters["id"] ?: return@post call.respond(HttpStatusCode.BadRequest)
            val (tenantId, _) = call.authorizeWorkflow(workflowId, oauthService) ?: return@post
            val actorId = call.resolveUserSession()?.discordUserId ?: "system"
            val req = call.receiveJsonBounded<RollbackWorkflowRequest>(8_192) ?: return@post
            call.activateWorkflowVersion(workflowId, tenantId, actorId, req.targetVersion, "WORKFLOW_ROLLBACK", redisPublisher, maxActiveWorkflowsPerTenant)
        }
    }
}
