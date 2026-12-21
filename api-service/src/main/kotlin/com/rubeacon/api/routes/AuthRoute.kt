package com.rubeacon.api.routes

import com.rubeacon.api.auth.AuthConfig
import com.rubeacon.api.auth.frontendUrl
import com.rubeacon.api.auth.DevMockLoginRequest
import com.rubeacon.api.auth.DiscordOAuthService
import com.rubeacon.api.auth.TenantSummaryDto
import com.rubeacon.api.auth.UserProfileDto
import com.rubeacon.api.auth.UserSession
import com.rubeacon.api.auth.resolveUserSession
import com.rubeacon.api.db.Tenants
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sessions.clear
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.server.sessions.set
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.slf4j.LoggerFactory
import java.util.UUID

private val logger = LoggerFactory.getLogger("AuthRoute")

fun Route.authRoutes(oauthService: DiscordOAuthService) {
    route("/api/v1/auth") {
        // Discord OAuth2 로그인 URL 리다이렉트
        get("/discord/login") {
            val state = UUID.randomUUID().toString()
            val isProduction = System.getenv("ENVIRONMENT").equals("production", ignoreCase = true)
            call.response.cookies.append(
                name = "RU_BEACON_OAUTH_STATE",
                value = state,
                path = "/",
                httpOnly = true,
                secure = isProduction,
                maxAge = 300L,
                extensions = mapOf("SameSite" to "Lax")
            )
            val authUrl = oauthService.buildAuthorizationUrl(state)
            call.respondRedirect(authUrl)
        }

        // Discord OAuth2 콜백
        get("/discord/callback") {
            val code = call.request.queryParameters["code"]
            val state = call.request.queryParameters["state"]
            val expectedState = call.request.cookies["RU_BEACON_OAUTH_STATE"]

            if (code.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "인증 코드가 누락되었습니다."))
                return@get
            }

            if (state.isNullOrBlank() || expectedState.isNullOrBlank() || state != expectedState) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 OAuth2 state 값입니다."))
                return@get
            }

            call.response.cookies.appendExpired("RU_BEACON_OAUTH_STATE", path = "/")

            val tokens = oauthService.exchangeCodeForTokens(code)
            if (tokens == null) {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "Discord 토큰 교환에 실패하였습니다."))
                return@get
            }

            val profile = oauthService.fetchUserProfile(tokens.accessToken)
            if (profile == null) {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "Discord 프로필을 가져올 수 없습니다."))
                return@get
            }

            // OAuth 토큰 암호화 보관 및 길드 캐시 예열 (15분 캐시 만료 시 자동 재조회용)
            oauthService.storeOAuthTokens(profile.discordUserId, tokens)
            oauthService.getCachedUserGuilds(profile.discordUserId, tokens.accessToken)

            // 세션 쿠키 발급
            call.sessions.set(profile)
            logger.info("관리자 세션 발급 완료: userId={}, username={}", profile.discordUserId, profile.username)

            call.respondRedirect("${AuthConfig.frontendUrl}/app")
        }

        // 로그아웃
        post("/logout") {
            call.sessions.get<UserSession>()?.let { session ->
                oauthService.clearOAuthTokens(session.discordUserId)
            }
            call.sessions.clear<UserSession>()
            call.respond(HttpStatusCode.OK, mapOf("status" to "LOGGED_OUT"))
        }

        // 내 프로필 및 접근 가능한 테넌트 목록 조회
        get("/me") {
            val session = call.resolveUserSession()
            if (session == null) {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "인증되지 않은 사용자입니다."))
                return@get
            }

            val isSuperAdmin = AuthConfig.superAdminUserIds.contains(session.discordUserId) ||
                    (AuthConfig.isDevMockAuth && call.request.headers["X-Dev-Mock-Super-Admin"] == "true")

            val cachedGuilds = oauthService.getCachedUserGuilds(session.discordUserId)

            val tenants = transaction {
                Tenants.selectAll().mapNotNull { row ->
                    val tenantId = row[Tenants.id]
                    val tenantName = row[Tenants.name]
                    val guildId = row[Tenants.discordGuildId]
                    val adminRoleId = row[Tenants.adminRoleId]

                    val guild = cachedGuilds.find { it.id == guildId }
                    val isOwner = guild?.isOwner == true
                    val hasAdminRole = guild != null && oauthService.hasTenantAdminRole(session.discordUserId, guild, adminRoleId)

                    if (isOwner || hasAdminRole || isSuperAdmin || AuthConfig.isDevMockAuth) {
                        TenantSummaryDto(
                            id = tenantId,
                            name = tenantName,
                            discordGuildId = guildId,
                            isOwner = isOwner,
                            hasAdminRole = hasAdminRole
                        )
                    } else {
                        null
                    }
                }
            }

            val ownedGuilds = cachedGuilds.filter { it.isOwner }

            call.respond(HttpStatusCode.OK, UserProfileDto(
                discordUserId = session.discordUserId,
                username = session.username,
                avatar = session.avatar,
                isPlatformSuperAdmin = isSuperAdmin,
                tenants = tenants,
                ownedGuilds = ownedGuilds
            ))
        }

        // Redis 길드 캐시 강제 무효화 및 새로고침
        post("/refresh-guilds") {
            val session = call.resolveUserSession()
            if (session == null) {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "인증이 필요합니다."))
                return@post
            }

            oauthService.invalidateGuildsCache(session.discordUserId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "REFRESHED"))
        }

        // 로컬/개발 테스트용 목 세션 발급 가드 (DEV_MOCK_AUTH=true 전용)
        post("/dev-mock-login") {
            if (!AuthConfig.isDevMockAuth) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "DEV_MOCK_AUTH가 비활성화되어 있습니다."))
                return@post
            }

            val req = try {
                call.receive<DevMockLoginRequest>()
            } catch (_: Exception) {
                DevMockLoginRequest()
            }

            val mockSession = UserSession(
                discordUserId = req.discordUserId,
                username = req.username
            )
            call.sessions.set(mockSession)
            logger.info("[DevMock] 목 세션 발급 완료: userId={}", req.discordUserId)
            call.respond(HttpStatusCode.OK, mapOf(
                "status" to "MOCK_SESSION_ESTABLISHED",
                "userId" to req.discordUserId,
                "username" to req.username
            ))
        }
    }
}