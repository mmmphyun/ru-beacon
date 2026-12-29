package com.rubeacon.api.routes

import com.rubeacon.api.auth.AuthConfig
import com.rubeacon.api.auth.VerifiedTenantAttributeKey
import com.rubeacon.api.auth.requireTenantAccess
import com.rubeacon.api.auth.resolveUserSession
import com.rubeacon.api.auth.withTenantAuth
import com.rubeacon.api.db.Admin2faPolicies
import com.rubeacon.api.db.MinecraftInstances
import com.rubeacon.api.db.MinecraftNetworks
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.service.ChannelCheckResult
import com.rubeacon.api.service.DiscordBotRestService
import com.rubeacon.api.service.InstanceAuthService
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.update
import org.slf4j.LoggerFactory
import java.time.OffsetDateTime
import java.util.UUID

@Serializable
data class OnboardingRequest(
    val tenantId: String,
    val name: String,
    val discordGuildId: String,
    val adminRoleId: String? = null,
    val authChannelId: String? = null,
    val policyMode: String = "MONITOR"
)

@Serializable
data class IssueInstanceTokenRequest(
    val tenantId: String,
    val instanceId: String,
    val name: String,
    val networkId: String? = null,
    val instanceType: String = "BACKEND"
)

@Serializable
data class InstanceResponseDto(
    val id: String,
    val name: String,
    val instanceType: String,
    val status: String,
    val lastHeartbeatAt: String?
)

@Serializable
data class TenantDetailDto(
    val id: String,
    val name: String,
    val discordGuildId: String,
    val adminRoleId: String?,
    val policyMode: String,
    val authChannelId: String?,
    val instances: List<InstanceResponseDto>
)

private val logger = LoggerFactory.getLogger("TenantRoute")
private val TENANT_ID_REGEX = Regex("^[a-zA-Z0-9_-]{3,48}$")
private val INSTANCE_ID_REGEX = Regex("^[a-zA-Z0-9_-]{3,64}$")
private val SNOWFLAKE_REGEX = Regex("^\\d{17,20}$")
private val VALID_POLICY_MODES = setOf("DISABLED", "MONITOR") // ENFORCE는 v0.3 이연 (DEC-081)
private val VALID_INSTANCE_TYPES = setOf("PROXY", "BACKEND")

fun Route.tenantRoutes(
    authService: InstanceAuthService,
    oauthService: com.rubeacon.api.auth.DiscordOAuthService,
    maxInstancesPerTenant: Int = 2,
    botRestService: DiscordBotRestService? = null
) {
    route("/api/v1/tenants") {
        // 온보딩 (테넌트 초기 생성 및 2FA 정책, 기본 네트워크 설정)
        post("/onboarding") {
            val session = call.resolveUserSession()
            if (session == null && !AuthConfig.isDevMockAuth) {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "온보딩을 진행하려면 먼저 로그인이 필요합니다."))
                return@post
            }
            val actorId = session?.discordUserId ?: "dev_mock"

            val req = call.receiveJsonBounded<OnboardingRequest>(16_384) ?: return@post
            val now = OffsetDateTime.now()

            if (!TENANT_ID_REGEX.matches(req.tenantId)) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "tenantId는 영문·숫자·_- 조합 3-48자여야 합니다."))
                return@post
            }
            if (!SNOWFLAKE_REGEX.matches(req.discordGuildId)) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "discordGuildId는 유효한 Snowflake ID여야 합니다."))
                return@post
            }
            if (req.name.isBlank() || req.name.length > 100) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "테넌트 이름은 1자 이상 100자 이하여야 합니다."))
                return@post
            }
            if (req.policyMode !in VALID_POLICY_MODES) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 policyMode입니다(v0.2.0 허용: DISABLED, MONITOR): ${req.policyMode}"))
                return@post
            }
            if (!req.adminRoleId.isNullOrBlank() && !SNOWFLAKE_REGEX.matches(req.adminRoleId)) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "adminRoleId는 유효한 Snowflake ID여야 합니다."))
                return@post
            }
            if (!req.authChannelId.isNullOrBlank() && !SNOWFLAKE_REGEX.matches(req.authChannelId)) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "authChannelId는 유효한 Snowflake ID여야 합니다."))
                return@post
            }
            val normalizedAdminRoleId = req.adminRoleId?.takeIf { it.isNotBlank() }
            val normalizedAuthChannelId = req.authChannelId?.takeIf { it.isNotBlank() }

            val cachedGuilds = if (!AuthConfig.isDevMockAuth && session != null) {
                oauthService.getCachedUserGuilds(session.discordUserId)
            } else {
                emptyList()
            }
            if (!AuthConfig.isDevMockAuth) {
                val targetGuild = cachedGuilds.find { it.id == req.discordGuildId }
                if (targetGuild == null || !targetGuild.isOwner) {
                    call.respond(HttpStatusCode.Forbidden, mapOf("error" to "Discord 서버의 소유자(Owner)만 온보딩을 진행할 수 있습니다."))
                    return@post
                }
            }
            if (normalizedAuthChannelId != null && botRestService != null) {
                when (botRestService.isChannelInGuild(req.discordGuildId, normalizedAuthChannelId, allowWhenBotUnconfigured = AuthConfig.isDevMockAuth)) {
                    ChannelCheckResult.NOT_IN_GUILD -> {
                        call.respond(HttpStatusCode.Forbidden, mapOf("error" to "지정한 인증 채널이 해당 Discord 서버에 속하지 않습니다."))
                        return@post
                    }
                    ChannelCheckResult.BOT_UNAVAILABLE -> {
                        call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "Discord 채널 소유권을 확인할 수 없습니다."))
                        return@post
                    }
                    ChannelCheckResult.VALID -> Unit
                }
            }

            // 단일 트랜잭션 + 행 잠금으로 TOCTOU·길드 중복·소유권 덮어쓰기 차단
            val result = newSuspendedTransaction(Dispatchers.IO) {
                val existingTenant = Tenants.selectAll().where { Tenants.id eq req.tenantId }.forUpdate().singleOrNull()
                val guildOwnerTenant = Tenants.selectAll().where { Tenants.discordGuildId eq req.discordGuildId }.singleOrNull()
                if (guildOwnerTenant != null && guildOwnerTenant[Tenants.id] != req.tenantId) {
                    return@newSuspendedTransaction "GUILD_CONFLICT"
                }
                if (!AuthConfig.isDevMockAuth && existingTenant != null) {
                    val existingGuildId = existingTenant[Tenants.discordGuildId]
                    val existingGuild = cachedGuilds.find { it.id == existingGuildId }
                    if (existingGuild == null || !existingGuild.isOwner) {
                        return@newSuspendedTransaction "FORBIDDEN"
                    }
                }

                if (existingTenant == null) {
                    Tenants.insert {
                        it[id] = req.tenantId
                        it[name] = req.name
                        it[discordGuildId] = req.discordGuildId
                        it[adminRoleId] = normalizedAdminRoleId
                        it[createdAt] = now
                        it[updatedAt] = now
                    }
                } else {
                    Tenants.update({ Tenants.id eq req.tenantId }) {
                        it[name] = req.name
                        it[discordGuildId] = req.discordGuildId
                        it[adminRoleId] = normalizedAdminRoleId
                        it[updatedAt] = now
                    }
                }

                val netId = "net_" + req.tenantId
                if (MinecraftNetworks.selectAll().where { MinecraftNetworks.id eq netId }.count() == 0L) {
                    MinecraftNetworks.insert {
                        it[id] = netId
                        it[tenantId] = req.tenantId
                        it[name] = "${req.name} Default Network"
                        it[createdAt] = now
                        it[updatedAt] = now
                    }
                }

                if (Admin2faPolicies.selectAll().where { Admin2faPolicies.tenantId eq req.tenantId }.count() == 0L) {
                    Admin2faPolicies.insert {
                        it[tenantId] = req.tenantId
                        it[policyMode] = req.policyMode
                        it[authChannelId] = normalizedAuthChannelId
                        it[timeoutSeconds] = 60
                        it[updatedAt] = now
                    }
                } else {
                    Admin2faPolicies.update({ Admin2faPolicies.tenantId eq req.tenantId }) {
                        it[policyMode] = req.policyMode
                        it[authChannelId] = normalizedAuthChannelId
                        it[updatedAt] = now
                    }
                }

                recordAuditLogInTx(req.tenantId, actorId, "TENANT_ONBOARDING", "TENANT", req.tenantId)
                "OK"
            }

            when (result) {
                "GUILD_CONFLICT" -> {
                    call.respond(HttpStatusCode.Conflict, mapOf("error" to "이미 다른 테넌트에 연결된 Discord 길드입니다."))
                    return@post
                }
                "FORBIDDEN" -> {
                    call.respond(HttpStatusCode.Forbidden, mapOf("error" to "기존 테넌트 소유자만 설정을 변경할 수 있습니다."))
                    return@post
                }
            }

            logger.info("[Tenant] Configured onboarding for tenantId={}, guildId={}", req.tenantId, req.discordGuildId)
            call.respond(HttpStatusCode.OK, mapOf(
                "tenantId" to req.tenantId,
                "status" to "CONFIGURED"
            ))
        }

        // 테넌트 상세 조회 (TenantAuthPlugin이 캐싱한 행 재사용)
        withTenantAuth(oauthService, requireOwner = false) {
            get("/{id}") {
                val tenantId = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
                val t = call.attributes.getOrNull(VerifiedTenantAttributeKey)
                    ?: newSuspendedTransaction(Dispatchers.IO) { Tenants.selectAll().where { Tenants.id eq tenantId }.singleOrNull() }
                    ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "Tenant not found"))

                val detail = newSuspendedTransaction(Dispatchers.IO) {
                    val policy = Admin2faPolicies.selectAll().where { Admin2faPolicies.tenantId eq tenantId }.singleOrNull()
                    val instances = MinecraftInstances.selectAll().where { MinecraftInstances.tenantId eq tenantId }
                        .map {
                            InstanceResponseDto(
                                id = it[MinecraftInstances.id],
                                name = it[MinecraftInstances.name],
                                instanceType = it[MinecraftInstances.instanceType],
                                status = it[MinecraftInstances.status],
                                lastHeartbeatAt = it[MinecraftInstances.lastHeartbeatAt]?.toString()
                            )
                        }

                    TenantDetailDto(
                        id = t[Tenants.id],
                        name = t[Tenants.name],
                        discordGuildId = t[Tenants.discordGuildId],
                        adminRoleId = t[Tenants.adminRoleId],
                        policyMode = policy?.get(Admin2faPolicies.policyMode) ?: "MONITOR",
                        authChannelId = policy?.get(Admin2faPolicies.authChannelId),
                        instances = instances
                    )
                }
                call.respond(HttpStatusCode.OK, detail)
            }
        }
    }

    // 마인크래프트 인스턴스 토큰 발급/등록 (서버장 전용)
    route("/api/v1/instances") {
        post("/token") {
            val session = call.resolveUserSession()
            if (session == null && !AuthConfig.isDevMockAuth) {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "인증 세션이 필요합니다."))
                return@post
            }
            val req = call.receiveJsonBounded<IssueInstanceTokenRequest>(8_192) ?: return@post
            if (!INSTANCE_ID_REGEX.matches(req.instanceId)) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "instanceId는 영문·숫자·_- 조합 3-64자여야 합니다."))
                return@post
            }
            if (req.name.isBlank() || req.name.length > 100) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "인스턴스 이름은 1자 이상 100자 이하여야 합니다."))
                return@post
            }
            if (req.instanceType !in VALID_INSTANCE_TYPES) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 instanceType입니다: ${req.instanceType}"))
                return@post
            }

            call.requireTenantAccess(req.tenantId, oauthService, requireOwner = true) ?: return@post
            val actorId = session?.discordUserId ?: "dev_mock"

            val plainToken = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
            val tokenHash = authService.hashToken(plainToken)
            val networkId = req.networkId ?: ("net_" + req.tenantId)
            val now = OffsetDateTime.now()

            val outcome = newSuspendedTransaction(Dispatchers.IO) {
                Tenants.selectAll().where { Tenants.id eq req.tenantId }.forUpdate().singleOrNull()
                    ?: return@newSuspendedTransaction "TENANT_NOT_FOUND"

                val netRow = MinecraftNetworks.selectAll().where { MinecraftNetworks.id eq networkId }.singleOrNull()
                    ?: return@newSuspendedTransaction "NETWORK_NOT_FOUND"
                if (netRow[MinecraftNetworks.tenantId] != req.tenantId) {
                    return@newSuspendedTransaction "NETWORK_FORBIDDEN"
                }

                val existing = MinecraftInstances.selectAll().where { MinecraftInstances.id eq req.instanceId }.singleOrNull()
                if (existing != null && existing[MinecraftInstances.tenantId] != req.tenantId) {
                    "CONFLICT"
                } else if (existing == null &&
                    MinecraftInstances.selectAll().where { MinecraftInstances.tenantId eq req.tenantId }.count() >= maxInstancesPerTenant
                ) {
                    "QUOTA_EXCEEDED"
                } else {
                    if (existing != null) {
                        MinecraftInstances.update({ MinecraftInstances.id eq req.instanceId }) {
                            it[tenantId] = req.tenantId
                            it[this.networkId] = networkId
                            it[name] = req.name
                            it[instanceType] = req.instanceType
                            it[this.tokenHash] = tokenHash
                            it[status] = "OFFLINE"
                            it[updatedAt] = now
                        }
                    } else {
                        MinecraftInstances.insert {
                            it[id] = req.instanceId
                            it[tenantId] = req.tenantId
                            it[this.networkId] = networkId
                            it[name] = req.name
                            it[instanceType] = req.instanceType
                            it[this.tokenHash] = tokenHash
                            it[status] = "OFFLINE"
                            it[createdAt] = now
                            it[updatedAt] = now
                        }
                    }
                    recordAuditLogInTx(req.tenantId, actorId, "INSTANCE_TOKEN_ISSUE", "INSTANCE", req.instanceId)
                    "OK"
                }
            }

            when (outcome) {
                "TENANT_NOT_FOUND" -> return@post call.respond(HttpStatusCode.NotFound, mapOf("error" to "존재하지 않는 테넌트입니다."))
                "NETWORK_NOT_FOUND" -> return@post call.respond(HttpStatusCode.NotFound, mapOf("error" to "존재하지 않는 네트워크입니다."))
                "NETWORK_FORBIDDEN" -> return@post call.respond(HttpStatusCode.Forbidden, mapOf("error" to "타 테넌트의 네트워크를 참조할 수 없습니다."))
                "CONFLICT" -> return@post call.respond(HttpStatusCode.Conflict, mapOf("error" to "해당 인스턴스 ID는 이미 다른 테넌트에서 사용 중입니다."))
                "QUOTA_EXCEEDED" -> return@post call.respond(
                    HttpStatusCode.Conflict,
                    mapOf("error" to "INSTANCE_QUOTA_EXCEEDED", "message" to "무료 티어 연결 가능 인스턴스 한도(${maxInstancesPerTenant}대)를 초과했습니다.")
                )
            }

            logger.info("[Tenant] Issued instance token for tenantId={}, instanceId={}", req.tenantId, req.instanceId)
            call.respond(HttpStatusCode.Created, mapOf(
                "instanceId" to req.instanceId,
                "tenantId" to req.tenantId,
                "token" to plainToken,
                "status" to "OFFLINE"
            ))
        }
    }
}
