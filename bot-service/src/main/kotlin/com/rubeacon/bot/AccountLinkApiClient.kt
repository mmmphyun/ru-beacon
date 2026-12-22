package com.rubeacon.bot

import com.rubeacon.common.serialization.RuBeaconJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

enum class VerifyLinkStatus {
    SUCCESS,
    INVALID_CODE_FORMAT,
    INVALID_CODE,
    NOT_FOUND,
    EXPIRED,
    CONFLICT,
    RATE_LIMITED,
    UNAVAILABLE
}

data class AccountLinkVerifyResponse(
    val status: VerifyLinkStatus,
    val message: String? = null
)

@Serializable
private data class VerifyBody(
    val tenant_id: String,
    val discord_user_id: String,
    val code: String
)

/**
 * api-service `POST /api/v1/accounts/link/verify` 내부 서비스 호출 클라이언트.
 * X-Internal-Service-Secret 헤더를 사용해 단일 Pod bot-service의 IP 버킷 병목을 우회하고 대상별 버킷만 차감함.
 */
class AccountLinkApiClient(
    private val apiBaseUrl: String,
    private val internalServiceSecret: String,
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .build()
) {
    private val log = LoggerFactory.getLogger(AccountLinkApiClient::class.java)
    private val codeRegex = Regex("^[A-Za-z0-9]{4,16}$")

    suspend fun verify(tenantId: String, discordUserId: String, code: String): AccountLinkVerifyResponse {
        if (internalServiceSecret.isBlank()) {
            log.warn("INTERNAL_SERVICE_SECRET 미설정으로 /verify 호출을 중단합니다.")
            return AccountLinkVerifyResponse(VerifyLinkStatus.UNAVAILABLE, "내부 인증 설정이 누락되었습니다.")
        }
        val trimmed = code.trim()
        if (!codeRegex.matches(trimmed)) {
            return AccountLinkVerifyResponse(VerifyLinkStatus.INVALID_CODE_FORMAT, "인증 코드는 4-16자 영문/숫자여야 합니다.")
        }
        val endpoint = "${apiBaseUrl.trimEnd('/')}/api/v1/accounts/link/verify"
        val bodyJson = RuBeaconJson.default.encodeToString(
            VerifyBody(tenant_id = tenantId, discord_user_id = discordUserId, code = trimmed)
        )
        val request = HttpRequest.newBuilder()
            .uri(URI.create(endpoint))
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .header("X-Internal-Service-Secret", internalServiceSecret)
            .POST(HttpRequest.BodyPublishers.ofString(bodyJson))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val res = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
                val status = when (res.statusCode()) {
                    200 -> VerifyLinkStatus.SUCCESS
                    400 -> VerifyLinkStatus.INVALID_CODE
                    404 -> VerifyLinkStatus.NOT_FOUND
                    409 -> VerifyLinkStatus.CONFLICT
                    410 -> VerifyLinkStatus.EXPIRED
                    429 -> VerifyLinkStatus.RATE_LIMITED
                    else -> VerifyLinkStatus.UNAVAILABLE
                }
                AccountLinkVerifyResponse(status, res.body().take(200))
            } catch (e: Exception) {
                log.warn("계정 연동 API 호출 실패: tenant={}, err={}", tenantId, e.message)
                AccountLinkVerifyResponse(VerifyLinkStatus.UNAVAILABLE, e.message)
            }
        }
    }
}
