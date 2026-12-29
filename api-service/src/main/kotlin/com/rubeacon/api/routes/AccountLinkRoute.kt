package com.rubeacon.api.routes

import com.rubeacon.api.auth.AuthConfig
import com.rubeacon.api.auth.ClientIpResolver
import com.rubeacon.api.auth.DiscordOAuthService
import com.rubeacon.api.auth.resolveUserSession
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.service.AccountLinkService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import com.rubeacon.api.service.InstanceAuthService
import com.rubeacon.api.service.LinkResult
import com.rubeacon.api.service.TokenBucketRateLimiter
import com.rubeacon.api.service.VerifyResult
import com.rubeacon.common.transport.TransportConstants
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.UUID

@Serializable
data class LinkRequestDto(
    @SerialName("tenant_id") val tenantId: String,
    @SerialName("discord_user_id") val discordUserId: String,
    @SerialName("minecraft_uuid") val minecraftUuid: String,
    @SerialName("minecraft_username") val minecraftUsername: String
)

@Serializable
data class VerifyRequestDto(
    @SerialName("tenant_id") val tenantId: String,
    @SerialName("minecraft_uuid") val minecraftUuid: String? = null,
    val code: String,
    @SerialName("discord_user_id") val discordUserId: String? = null
)

@Serializable
data class ApiResponse(
    val success: Boolean,
    val message: String? = null,
    val code: String? = null,
    @SerialName("expires_at") val expiresAt: String? = null
)

private val MC_USERNAME_REGEX = Regex("^[A-Za-z0-9_]{3,16}$")

/**
 * 디스코드 유저와 마인크래프트 플레이어 간 계정 연동 요청 및 6자리 인증코드 검증 REST API.
 */
fun Route.accountLinkRoutes(
    accountLinkService: AccountLinkService,
    authService: InstanceAuthService = InstanceAuthService(),
    rateLimiter: TokenBucketRateLimiter? = null,
    onRateLimited: () -> Unit = {},
    oauthService: DiscordOAuthService? = null
) {
    route("/api/v1/accounts/link") {
        post("/request") {
            val session = call.resolveUserSession()
            if (session == null && !AuthConfig.isDevMockAuth) {
                call.respond(HttpStatusCode.Unauthorized, ApiResponse(success = false, message = "인증 세션이 필요합니다"))
                return@post
            }

            if (rateLimiter != null && session != null) {
                val userLimit = rateLimiter.check(
                    key = "ratelimit:account-link-req:user:${session.discordUserId}",
                    capacity = 5L,
                    refillRatePerSec = 5.0 / 60.0
                )
                if (!userLimit.allowed) {
                    onRateLimited()
                    call.response.header("Retry-After", userLimit.retryAfterSeconds.toString())
                    call.respond(HttpStatusCode.TooManyRequests, ApiResponse(success = false, message = "연동 코드 요청이 너무 많습니다"))
                    return@post
                }
            }

            val req = call.receiveJsonBounded<LinkRequestDto>(8_192) ?: return@post

            if (session != null && session.discordUserId != req.discordUserId && !AuthConfig.isDevMockAuth) {
                call.respond(HttpStatusCode.Forbidden, ApiResponse(success = false, message = "본인의 디스코드 계정에 대해서만 연동 코드를 요청할 수 있습니다"))
                return@post
            }

            if (!MC_USERNAME_REGEX.matches(req.minecraftUsername)) {
                call.respond(HttpStatusCode.BadRequest, ApiResponse(success = false, message = "유효하지 않은 마인크래프트 닉네임입니다 (영문·숫자·_ 3-16자)"))
                return@post
            }

            val uuid = try {
                UUID.fromString(req.minecraftUuid)
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadRequest, ApiResponse(success = false, message = "유효하지 않은 UUID입니다"))
                return@post
            }

            // 크로스 테넌트 플레이어 연동 잠금 DoS 차단 (H-03)
            if (!AuthConfig.isDevMockAuth && oauthService != null && session != null) {
                val guildId = newSuspendedTransaction(Dispatchers.IO) {
                    Tenants.selectAll().where { Tenants.id eq req.tenantId }.singleOrNull()?.get(Tenants.discordGuildId)
                }
                if (guildId == null) {
                    call.respond(HttpStatusCode.NotFound, ApiResponse(success = false, message = "존재하지 않는 테넌트입니다"))
                    return@post
                }
                val isMember = oauthService.getCachedUserGuilds(session.discordUserId).any { it.id == guildId }
                if (!isMember) {
                    call.respond(HttpStatusCode.Forbidden, ApiResponse(success = false, message = "해당 서버의 멤버만 계정을 연동할 수 있습니다"))
                    return@post
                }
            }

            val linkResult = withContext(Dispatchers.IO) {
                accountLinkService.requestLink(req.tenantId, req.discordUserId, uuid, req.minecraftUsername)
            }
            when (val result = linkResult) {
                is LinkResult.Success -> {
                    call.respond(
                        HttpStatusCode.OK,
                        ApiResponse(
                            success = true,
                            message = "인증 코드가 발급되었습니다 (5분간 유효)",
                            code = result.code,
                            expiresAt = result.expiresAt.toString()
                        )
                    )
                }
                is LinkResult.LimitExceeded -> {
                    call.respond(
                        HttpStatusCode.Conflict,
                        ApiResponse(
                            success = false,
                            message = "최대 연동 가능 계정 수(${result.maxAllowed}개)를 초과했습니다"
                        )
                    )
                }
                is LinkResult.TenantNotFound -> {
                    call.respond(HttpStatusCode.NotFound, ApiResponse(success = false, message = "존재하지 않는 테넌트입니다"))
                }
                is LinkResult.AlreadyLinked -> {
                    call.respond(
                        HttpStatusCode.Conflict,
                        ApiResponse(
                            success = false,
                            message = "이미 다른 디스코드 계정에 연동된 마인크래프트 계정입니다"
                        )
                    )
                }
            }
        }

        post("/verify") {
            val internalSecretHeader = call.request.headers["X-Internal-Service-Secret"]
            val isInternalService = !internalSecretHeader.isNullOrBlank() &&
                AuthConfig.internalServiceSecret.isNotBlank() &&
                MessageDigest.isEqual(
                    internalSecretHeader.toByteArray(Charsets.UTF_8),
                    AuthConfig.internalServiceSecret.toByteArray(Charsets.UTF_8)
                )

            // 1. 미인증/비내부 IP 기반 스팸 방어 (단일 Pod bot-service 프록시 공유 버킷 병목 해소)
            if (!isInternalService && rateLimiter != null) {
                val clientIp = ClientIpResolver.resolve(call)
                val ipLimit = rateLimiter.check("ratelimit:account-verify:ip:$clientIp", capacity = 20L, refillRatePerSec = 20.0 / 60.0)
                if (!ipLimit.allowed) {
                    onRateLimited()
                    call.response.header("Retry-After", ipLimit.retryAfterSeconds.toString())
                    call.respond(HttpStatusCode.TooManyRequests, ApiResponse(success = false, message = "인증 요청이 너무 많습니다"))
                    return@post
                }
            }

            val req = call.receiveJsonBounded<VerifyRequestDto>(8_192) ?: return@post

            val uuid = req.minecraftUuid?.takeIf { it.isNotBlank() }?.let { raw ->
                try {
                    UUID.fromString(raw)
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.BadRequest, ApiResponse(success = false, message = "유효하지 않은 UUID입니다"))
                    return@post
                }
            }

            // 2. 인증 가드 (대상별 버킷 차감 이전 수행 -> 미인증 잠금 DoS 차단)
            var expectedDiscordUserId: String? = null
            if (!AuthConfig.isDevMockAuth) {
                val instanceId = call.request.headers[TransportConstants.HEADER_INSTANCE_ID]
                val instanceToken = call.request.headers[TransportConstants.HEADER_INSTANCE_TOKEN]
                val isValidInstance = !isInternalService &&
                    !instanceId.isNullOrBlank() &&
                    !instanceToken.isNullOrBlank() &&
                    withContext(Dispatchers.IO) { authService.authenticate(req.tenantId, instanceId, instanceToken) }

                if (isInternalService) {
                    expectedDiscordUserId = req.discordUserId?.takeIf { it.isNotBlank() }
                } else if (!isValidInstance) {
                    val session = call.resolveUserSession()
                    if (session == null) {
                        call.respond(HttpStatusCode.Unauthorized, ApiResponse(success = false, message = "인증이 필요합니다"))
                        return@post
                    }
                    expectedDiscordUserId = session.discordUserId
                }
            } else {
                expectedDiscordUserId = req.discordUserId?.takeIf { it.isNotBlank() }
            }

            val targetKey = uuid?.toString() ?: expectedDiscordUserId
            if (targetKey == null) {
                call.respond(HttpStatusCode.BadRequest, ApiResponse(success = false, message = "minecraft_uuid 또는 discord_user_id가 필요합니다"))
                return@post
            }

            // 3. 인증 통과 후 대상별 레이트리밋(5회/분)
            if (rateLimiter != null) {
                val limitResult = rateLimiter.check(
                    key = "ratelimit:account-verify:${req.tenantId}:$targetKey",
                    capacity = 5L,
                    refillRatePerSec = 5.0 / 60.0
                )
                if (!limitResult.allowed) {
                    onRateLimited()
                    call.response.header("Retry-After", limitResult.retryAfterSeconds.toString())
                    call.respond(
                        HttpStatusCode.TooManyRequests,
                        ApiResponse(success = false, message = "인증 코드 검증 요청이 너무 많습니다. 잠시 후 다시 시도하세요")
                    )
                    return@post
                }
            }

            val verifyResult = withContext(Dispatchers.IO) {
                if (uuid != null) {
                    accountLinkService.verifyCode(req.tenantId, uuid, req.code, expectedDiscordUserId)
                } else {
                    accountLinkService.verifyByDiscordUserAndCode(req.tenantId, expectedDiscordUserId!!, req.code)
                }
            }

            when (verifyResult) {
                VerifyResult.Success -> {
                    call.respond(HttpStatusCode.OK, ApiResponse(success = true, message = "계정 연동이 완료되었습니다"))
                }
                VerifyResult.Forbidden -> {
                    call.respond(HttpStatusCode.Forbidden, ApiResponse(success = false, message = "본인의 연동 요청만 인증할 수 있습니다"))
                }
                VerifyResult.Expired -> {
                    call.respond(HttpStatusCode.Gone, ApiResponse(success = false, message = "인증 코드가 만료되었습니다"))
                }
                VerifyResult.InvalidCode -> {
                    call.respond(HttpStatusCode.BadRequest, ApiResponse(success = false, message = "인증 코드가 일치하지 않습니다"))
                }
                VerifyResult.TooManyAttempts -> {
                    call.respond(HttpStatusCode.TooManyRequests, ApiResponse(success = false, message = "인증 시도 횟수를 초과했습니다 (5회)"))
                }
                VerifyResult.NotFound -> {
                    call.respond(HttpStatusCode.NotFound, ApiResponse(success = false, message = "대기 중인 연동 요청을 찾을 수 없습니다"))
                }
                VerifyResult.LimitExceeded -> {
                    call.respond(HttpStatusCode.Conflict, ApiResponse(success = false, message = "최대 연동 가능 계정 수를 초과했습니다"))
                }
            }
        }
    }
}
