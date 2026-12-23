package com.rubeacon.plugin.client

import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.common.transport.TransportConstants
import com.rubeacon.plugin.config.RuBeaconConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

sealed class VerifyHttpResult(val userMessage: String) {
    data object Success : VerifyHttpResult("§a[RuBeacon] 계정 연동이 완료되었습니다.")
    data object InvalidConfig : VerifyHttpResult("§c[RuBeacon] 연동 API 주소 설정이 안전하지 않거나 올바르지 않습니다. 관리자에게 문의하십시오.")
    data object InvalidCode : VerifyHttpResult("§c[RuBeacon] 인증 코드가 일치하지 않습니다.")
    data object Unauthorized : VerifyHttpResult("§c[RuBeacon] 서버 인스턴스 인증에 실패했습니다. 관리자에게 문의하십시오.")
    data object Forbidden : VerifyHttpResult("§c[RuBeacon] 본인의 연동 요청만 인증할 수 있습니다.")
    data object NotFound : VerifyHttpResult("§c[RuBeacon] 대기 중인 계정 연동 요청을 찾을 수 없습니다.")
    data object Conflict : VerifyHttpResult("§c[RuBeacon] 최대 연동 가능 계정 수를 초과했습니다.")
    data object Expired : VerifyHttpResult("§c[RuBeacon] 인증 코드가 만료되었습니다. 대시보드에서 다시 발급하십시오.")
    data object RateLimited : VerifyHttpResult("§c[RuBeacon] 인증 요청이 너무 많습니다. 잠시 후 다시 시도하십시오.")
    data object RedirectBlocked : VerifyHttpResult("§c[RuBeacon] 인증 서버의 비정상 리다이렉트가 보안 정책으로 차단되었습니다.")
    data object Unavailable : VerifyHttpResult("§c[RuBeacon] 인증 서버에 연결할 수 없습니다. 잠시 후 다시 시도하십시오.")
}

@Serializable
private data class VerifyAccountRequest(
    @SerialName("tenant_id") val tenantId: String,
    @SerialName("minecraft_uuid") val minecraftUuid: String,
    val code: String
)

/**
 * api-service `POST /api/v1/accounts/link/verify` 비동기 HTTPS 클라이언트.
 *
 * 리다이렉트를 따라가지 않아(`Redirect.NEVER`) 타 호스트로의 `X-Instance-Token` 유출을 차단함.
 */
class AccountVerifyHttpClient(
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()
) {
    suspend fun verify(config: RuBeaconConfig, playerUuid: UUID, code: String): VerifyHttpResult {
        val baseUrl = config.resolveVerifyBaseUrl() ?: return VerifyHttpResult.InvalidConfig
        val endpoint = "$baseUrl/api/v1/accounts/link/verify"
        val body = RuBeaconJson.default.encodeToString(
            VerifyAccountRequest(
                tenantId = config.tenantId,
                minecraftUuid = playerUuid.toString(),
                code = code
            )
        )

        val request = runCatching {
            HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header(TransportConstants.HEADER_INSTANCE_ID, config.instanceId)
                .header(TransportConstants.HEADER_INSTANCE_TOKEN, config.instanceToken)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        }.getOrElse { return VerifyHttpResult.InvalidConfig }

        return withContext(Dispatchers.IO) {
            try {
                val response = httpClient.send(request, HttpResponse.BodyHandlers.discarding())
                when (response.statusCode()) {
                    200 -> VerifyHttpResult.Success
                    300, 301, 302, 303, 307, 308 -> VerifyHttpResult.RedirectBlocked
                    400 -> VerifyHttpResult.InvalidCode
                    401 -> VerifyHttpResult.Unauthorized
                    403 -> VerifyHttpResult.Forbidden
                    404 -> VerifyHttpResult.NotFound
                    409 -> VerifyHttpResult.Conflict
                    410 -> VerifyHttpResult.Expired
                    429 -> VerifyHttpResult.RateLimited
                    else -> VerifyHttpResult.Unavailable
                }
            } catch (_: Exception) {
                VerifyHttpResult.Unavailable
            }
        }
    }
}
