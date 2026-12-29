package com.rubeacon.api.auth

import com.rubeacon.api.db.Tenants
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.util.AttributeKey
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.slf4j.LoggerFactory
import java.security.MessageDigest

private val logger = LoggerFactory.getLogger("TenantAuthorization")

val VerifiedTenantAttributeKey = AttributeKey<ResultRow>("VerifiedTenantRow")

/**
 * 개발/로컬 모드 및 슈퍼 어드민 환경 설정.
 */
object AuthConfig {
    val isDevMockAuth: Boolean
        get() = ((System.getenv("DEV_MOCK_AUTH")?.toBooleanStrictOrNull() == true) ||
                (System.getProperty("DEV_MOCK_AUTH")?.toBooleanStrictOrNull() == true)) &&
                (!System.getenv("ENVIRONMENT").equals("production", ignoreCase = true))

    val superAdminUserIds: Set<String>
        get() = (System.getenv("PLATFORM_SUPER_ADMIN_IDS") ?: System.getProperty("PLATFORM_SUPER_ADMIN_IDS") ?: "")
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    val platformAdminSecret: String
        get() = System.getenv("PLATFORM_ADMIN_SECRET") ?: System.getProperty("PLATFORM_ADMIN_SECRET") ?: ""

    val internalServiceSecret: String
        get() = System.getenv("INTERNAL_SERVICE_SECRET") ?: System.getProperty("INTERNAL_SERVICE_SECRET") ?: ""
}

/**
 * 호출 컨텍스트에서 UserSession을 안전하게 획득함 (DEV_MOCK_AUTH 바이패스 지원).
 */
fun ApplicationCall.resolveUserSession(): UserSession? {
    val session = sessions.get<UserSession>()
    if (session != null) return session

    if (AuthConfig.isDevMockAuth) {
        val mockUserId = request.headers["X-Dev-Mock-User-Id"] ?: "dev_admin_01"
        val mockUsername = request.headers["X-Dev-Mock-Username"] ?: "DevAdmin"
        return UserSession(
            discordUserId = mockUserId,
            username = mockUsername
        )
    }

    return null
}

/**
 * 요청에서 tenantId를 추출함 (파라미터, 쿼리스트링, 헤더 순).
 */
fun ApplicationCall.extractTenantId(): String? {
    return parameters["tenantId"]
        ?: parameters["id"]
        ?: request.queryParameters["tenantId"]
        ?: request.headers["X-Tenant-Id"]
}

class TenantAuthConfiguration {
    var requireOwner: Boolean = false
    var oauthService: DiscordOAuthService? = null
}

/**
 * 단일 테넌트 RBAC 검증 헬퍼 (401 -> 404 -> 403 순서 보장, 트랜잭션 순도 준수).
 * 검증 통과 시 조회한 Tenants ResultRow를 반환함.
 */
suspend fun ApplicationCall.requireTenantAccess(
    tenantId: String,
    oauthService: DiscordOAuthService,
    requireOwner: Boolean = false
): ResultRow? {
    val session = resolveUserSession()
    if (session == null) {
        respond(HttpStatusCode.Unauthorized, mapOf("error" to "인증 세션이 필요합니다."))
        return null
    }

    val tenantRow = newSuspendedTransaction(Dispatchers.IO) {
        Tenants.selectAll().where { Tenants.id eq tenantId }.singleOrNull()
    }
    if (tenantRow == null) {
        respond(HttpStatusCode.NotFound, mapOf("error" to "존재하지 않는 테넌트입니다."))
        return null
    }

    if (AuthConfig.isDevMockAuth) {
        val mockRole = request.headers["X-Dev-Mock-Role"] ?: "OWNER"
        if (requireOwner && mockRole != "OWNER") {
            respond(HttpStatusCode.Forbidden, mapOf("error" to "서버장(소유자) 권한이 필요합니다."))
            return null
        }
        return tenantRow
    }

    val guildId = tenantRow[Tenants.discordGuildId]
    val adminRoleId = tenantRow[Tenants.adminRoleId]
    val cachedGuilds = oauthService.getCachedUserGuilds(session.discordUserId)
    val guild = cachedGuilds.find { it.id == guildId }
    if (guild == null) {
        respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 서버에 소속되어 있지 않습니다."))
        return null
    }

    val isOwner = guild.isOwner
    val hasAdminRole = oauthService.hasTenantAdminRole(session.discordUserId, guild, adminRoleId)
    if (requireOwner && !isOwner) {
        respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 작업은 서버장(소유자) 권한이 필요합니다."))
        return null
    }
    if (!isOwner && !hasAdminRole) {
        respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 테넌트의 관리자 권한이 없습니다."))
        return null
    }
    return tenantRow
}

const val ADMIN_SESSION_TTL_MS: Long = 30L * 60L * 1000L

fun isAdminSessionVerified(session: UserSession, nowMs: Long = System.currentTimeMillis()): Boolean {
    if (AuthConfig.platformAdminSecret.isBlank()) return false
    val verifiedAt = session.adminVerifiedAt ?: return false
    return verifiedAt <= nowMs && (nowMs - verifiedAt) < ADMIN_SESSION_TTL_MS
}

/**
 * 플랫폼 운영자 이중 검증 헬퍼 (1차 ID 화이트리스트 + 2차 HttpOnly 쿠키 세션 또는 X-Platform-Admin-Secret).
 */
suspend fun ApplicationCall.requirePlatformSuperAdmin(): UserSession? {
    val session = resolveUserSession()
    if (session == null) {
        respond(HttpStatusCode.Unauthorized, mapOf("error" to "인증 세션이 필요합니다."))
        return null
    }
    val isSuperAdminId = AuthConfig.superAdminUserIds.contains(session.discordUserId) ||
        (AuthConfig.isDevMockAuth && request.headers["X-Dev-Mock-Super-Admin"] == "true")
    if (!isSuperAdminId) {
        logger.warn("[Security] 비인가 플랫폼 운영자 접근 시도: userId={}", session.discordUserId)
        respond(HttpStatusCode.Forbidden, mapOf("error" to "플랫폼 운영자 권한이 없습니다."))
        return null
    }
    if (isAdminSessionVerified(session)) {
        return session
    }
    val secretHeader = request.headers["X-Platform-Admin-Secret"]
    val secretMatches = !secretHeader.isNullOrBlank() &&
        AuthConfig.platformAdminSecret.isNotBlank() &&
        MessageDigest.isEqual(
            secretHeader.toByteArray(Charsets.UTF_8),
            AuthConfig.platformAdminSecret.toByteArray(Charsets.UTF_8)
        )
    if (!secretMatches) {
        logger.warn("[Security] 플랫폼 운영자 2차 인증 검증 실패: userId={}", session.discordUserId)
        respond(HttpStatusCode.Forbidden, mapOf("error" to "플랫폼 2차 인증 보안 키가 일치하지 않습니다."))
        return null
    }
    return session
}

/**
 * 멀티테넌트 RBAC 인가 플러그인.
 * 검증된 Tenants 행을 VerifiedTenantAttributeKey에 캐싱하여 하위 라우트 중복 DB 조회를 방지함.
 */
val TenantAuthPlugin = createRouteScopedPlugin(
    name = "TenantAuthPlugin",
    createConfiguration = ::TenantAuthConfiguration
) {
    val requireOwner = pluginConfig.requireOwner
    val oauthService = pluginConfig.oauthService

    onCall { call ->
        val session = call.resolveUserSession()
        if (session == null) {
            call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "인증 세션이 필요합니다."))
            return@onCall
        }
        val tenantId = call.extractTenantId()
        if (tenantId.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "tenantId가 지정되지 않았습니다."))
            return@onCall
        }
        val service = oauthService ?: run {
            call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "OAuth 서비스가 구성되지 않았습니다."))
            return@onCall
        }
        val tenantRow = call.requireTenantAccess(tenantId, service, requireOwner) ?: return@onCall
        call.attributes.put(VerifiedTenantAttributeKey, tenantRow)
    }
}

/**
 * 플랫폼 운영자 이중 검증 플러그인.
 */
val PlatformSuperAdminPlugin = createRouteScopedPlugin(name = "PlatformSuperAdminPlugin") {
    onCall { call ->
        call.requirePlatformSuperAdmin() ?: return@onCall
    }
}

/**
 * Route 확장 함수: 테넌트 RBAC 가드 적용.
 */
fun Route.withTenantAuth(
    oauthService: DiscordOAuthService,
    requireOwner: Boolean = false,
    build: Route.() -> Unit
): Route {
    val authenticatedRoute = createChild(object : RouteSelector() {
        override fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
            RouteSelectorEvaluation.Constant
    })
    authenticatedRoute.install(TenantAuthPlugin) {
        this.requireOwner = requireOwner
        this.oauthService = oauthService
    }
    authenticatedRoute.build()
    return authenticatedRoute
}

/**
 * Route 확장 함수: 플랫폼 운영자 이중 검증 가드 적용.
 */
fun Route.withPlatformSuperAdminAuth(build: Route.() -> Unit): Route {
    val authenticatedRoute = createChild(object : RouteSelector() {
        override fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
            RouteSelectorEvaluation.Constant
    })
    authenticatedRoute.install(PlatformSuperAdminPlugin)
    authenticatedRoute.build()
    return authenticatedRoute
}