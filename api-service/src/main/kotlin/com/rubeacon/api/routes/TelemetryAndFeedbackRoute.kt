package com.rubeacon.api.routes

import com.rubeacon.api.auth.resolveUserSession
import com.rubeacon.api.auth.withPlatformSuperAdminAuth
import com.rubeacon.api.db.BetaFeedback
import com.rubeacon.api.db.FunnelEvents
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.service.DiscordBotRestService
import com.rubeacon.api.service.FeedbackDeliveryResult
import com.rubeacon.api.service.FeedbackDeliveryStatus
import com.rubeacon.api.service.TokenBucketRateLimiter
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.count
import org.jetbrains.exposed.sql.countDistinct
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.params.SetParams
import java.security.MessageDigest
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

val FUNNEL_STAGES = listOf(
    "LANDING_VIEW",
    "DEMO_INTERACT",
    "LOGIN_SUCCESS",
    "ONBOARDING_COMPLETE",
    "FIRST_HEARTBEAT",
    "FIRST_WORKFLOW_ACTIVE"
)

private val FEEDBACK_CATEGORIES = setOf("BUG", "FEATURE", "UX", "GENERAL")
private val FEEDBACK_PAGE_URL_REGEX = Regex("^/[a-zA-Z0-9/_-]{0,128}$")
private val FEEDBACK_TENANT_ID_REGEX = Regex("^[a-zA-Z0-9_-]{3,48}$")
private val CONTROL_AND_ZW_REGEX = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F\\u200B-\\u200F\\uFEFF]")
private val MULTI_NEWLINE_REGEX = Regex("\\n{3,}")
private const val MAX_FEEDBACK_BODY_BYTES = 8192
private const val DAILY_FEEDBACK_LIMIT = 15L
private const val FEEDBACK_DEDUPE_TTL_SEC = 600L
private val feedbackLogger = LoggerFactory.getLogger("TelemetryAndFeedbackRoute")
private val feedbackJson = Json { ignoreUnknownKeys = true }

private fun sha256Hex(input: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private fun sanitizeFeedbackMessage(raw: String): String = raw
    .replace("\r\n", "\n")
    .replace("\r", "\n")
    .replace(CONTROL_AND_ZW_REGEX, "")
    .replace(MULTI_NEWLINE_REGEX, "\n\n")
    .trim()

@Serializable
data class FunnelEventRequest(
    val sessionId: String,
    val stage: String,
    val tenantId: String? = null,
    val metadata: String = "{}"
)

@Serializable
data class FunnelStageMetricDto(
    val stage: String,
    val totalEvents: Long,
    val uniqueSessions: Long,
    val conversionRate: Double
)

@Serializable
data class FunnelSummaryResponse(
    val days: Int,
    val stages: List<FunnelStageMetricDto>
)

@Serializable
data class FeedbackRequest(
    val category: String,
    val message: String,
    val tenantId: String? = null,
    val pageUrl: String? = null
)

fun Route.telemetryAndFeedbackRoutes(
    botRestService: DiscordBotRestService,
    rateLimiter: TokenBucketRateLimiter,
    jedis: JedisPooled? = null,
    onRateLimited: () -> Unit = {}
) {
    route("/api/v1/telemetry") {
        post("/funnel") {
            val clientIp = (call.request.headers["CF-Connecting-IP"]
                ?: call.request.headers["X-Forwarded-For"]?.split(",")?.firstOrNull()?.trim()
                ?: call.request.origin.remoteHost).trim().take(64).ifBlank { "unknown" }
            val ipLimit = rateLimiter.check(
                key = "ratelimit:funnel:ip:$clientIp",
                capacity = 30L,
                refillRatePerSec = 30.0 / 60.0
            )
            if (!ipLimit.allowed) {
                onRateLimited()
                call.response.header("Retry-After", ipLimit.retryAfterSeconds.toString())
                call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "퍼널 이벤트 요청이 너무 많습니다."))
                return@post
            }

            val req = call.receive<FunnelEventRequest>()
            if (req.sessionId.isBlank() || req.sessionId.length > 64) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 sessionId입니다."))
                return@post
            }
            if (req.stage !in FUNNEL_STAGES) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 퍼널 단계입니다: ${req.stage}"))
                return@post
            }
            val rawMetadata = req.metadata.ifBlank { "{}" }
            if (rawMetadata.toByteArray(Charsets.UTF_8).size > 2048) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "metadata는 2048바이트 이하여야 합니다."))
                return@post
            }
            val validMetadata = runCatching {
                Json.parseToJsonElement(rawMetadata).toString()
            }.getOrNull() ?: run {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "metadata는 유효한 JSON이어야 합니다."))
                return@post
            }

            val session = call.resolveUserSession()
            val candidateTenantId = req.tenantId?.takeIf { it.isNotBlank() }

            transaction {
                // 미인증/미존재 테넌트는 null로 저장하여 FK 500 기반 열거 오라클 차단
                val verifiedTenantId = if (session != null && candidateTenantId != null) {
                    val exists = Tenants.selectAll().where { Tenants.id eq candidateTenantId }.count() > 0
                    if (exists) candidateTenantId else null
                } else {
                    null
                }
                FunnelEvents.insert {
                    it[id] = "fnl_" + UUID.randomUUID().toString().replace("-", "").take(20)
                    it[sessionId] = req.sessionId.trim()
                    it[stage] = req.stage
                    it[tenantId] = verifiedTenantId
                    it[metadata] = validMetadata
                    it[createdAt] = OffsetDateTime.now()
                }
            }
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "RECORDED"))
        }
    }

    route("/api/v1/admin/funnel") {
        withPlatformSuperAdminAuth {
            get {
                val days = (call.request.queryParameters["days"]?.toIntOrNull() ?: 30).coerceIn(1, 365)
                val since = OffsetDateTime.now().minusDays(days.toLong())

                val totalCol = FunnelEvents.id.count()
                val uniqueCol = FunnelEvents.sessionId.countDistinct()
                val aggMap = transaction {
                    FunnelEvents
                        .select(FunnelEvents.stage, totalCol, uniqueCol)
                        .where { FunnelEvents.createdAt greaterEq since }
                        .groupBy(FunnelEvents.stage)
                        .associate { row ->
                            row[FunnelEvents.stage] to (row[totalCol] to row[uniqueCol])
                        }
                }

                val baseUnique = (aggMap[FUNNEL_STAGES.first()]?.second ?: 0L).toDouble()
                val metrics = FUNNEL_STAGES.map { stage ->
                    val (total, unique) = aggMap[stage] ?: (0L to 0L)
                    val rate = if (baseUnique > 0.0) ((unique / baseUnique) * 1000.0).toLong() / 10.0 else 0.0
                    FunnelStageMetricDto(
                        stage = stage,
                        totalEvents = total,
                        uniqueSessions = unique,
                        conversionRate = rate
                    )
                }
                call.respond(HttpStatusCode.OK, FunnelSummaryResponse(days = days, stages = metrics))
            }
        }
    }

    route("/api/v1/feedback") {
        post {
            val session = call.resolveUserSession()
            if (session == null) {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "피드백 제출에는 로그인이 필요합니다."))
                return@post
            }

            // 입력 크기·형식 검증을 버킷 차감 전에 수행하여 메모리 압박 및 오입력 쿼터 소진 방지
            val rawBody = call.receiveText()
            if (rawBody.toByteArray(Charsets.UTF_8).size > MAX_FEEDBACK_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to "요청 본문이 허용 크기(8KB)를 초과했습니다."))
                return@post
            }
            val req = runCatching { feedbackJson.decodeFromString<FeedbackRequest>(rawBody) }.getOrNull()
                ?: run {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 JSON 요청 형식입니다."))
                    return@post
                }
            val category = req.category.uppercase()
            if (category !in FEEDBACK_CATEGORIES) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 피드백 카테고리입니다."))
                return@post
            }
            val msg = sanitizeFeedbackMessage(req.message)
            val visibleCount = msg.count { !it.isWhitespace() }
            if (msg.length !in 5..2000 || visibleCount < 5) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "피드백 내용은 공백 제외 5자 이상 2000자 이하여야 합니다."))
                return@post
            }

            val clientIp = (call.request.headers["CF-Connecting-IP"]
                ?: call.request.headers["X-Forwarded-For"]?.split(",")?.firstOrNull()?.trim()
                ?: call.request.origin.remoteHost).trim().take(64).ifBlank { "unknown" }

            val userLimit = rateLimiter.check(
                key = "ratelimit:feedback:${session.discordUserId}",
                capacity = 3L,
                refillRatePerSec = 1.0 / 60.0
            )
            if (!userLimit.allowed) {
                onRateLimited()
                call.response.header("Retry-After", userLimit.retryAfterSeconds.toString())
                call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "피드백 전송 요청이 너무 많습니다. 잠시 후 다시 시도하세요."))
                return@post
            }
            val ipLimit = rateLimiter.check(
                key = "ratelimit:feedback:ip:$clientIp",
                capacity = 6L,
                refillRatePerSec = 1.0 / 30.0
            )
            if (!ipLimit.allowed) {
                onRateLimited()
                call.response.header("Retry-After", ipLimit.retryAfterSeconds.toString())
                call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "동일 네트워크에서 요청이 너무 많습니다. 잠시 후 다시 시도하세요."))
                return@post
            }

            val contentHash = sha256Hex("${session.discordUserId}:${msg.lowercase().replace(Regex("\\s+"), " ")}")
            var redisHealthy = true
            if (jedis != null) {
                val dailyKey = "ratelimit:feedback:daily:${session.discordUserId}:${LocalDate.now(ZoneOffset.UTC)}"
                val dedupeKey = "dedupe:feedback:${session.discordUserId}:$contentHash"
                val guardState = try {
                    val dailyCount = jedis.incr(dailyKey)
                    if (dailyCount == 1L) jedis.expire(dailyKey, 86_400L)
                    if (dailyCount > DAILY_FEEDBACK_LIMIT) {
                        "DAILY_LIMIT"
                    } else {
                        val setRes = jedis.set(dedupeKey, "1", SetParams.setParams().nx().ex(FEEDBACK_DEDUPE_TTL_SEC))
                        if (setRes == null) "DUPLICATE" else "OK"
                    }
                } catch (e: Exception) {
                    feedbackLogger.warn("피드백 Redis 가드 장애(외부 발송 보류): userId={}, error={}", session.discordUserId, e.message)
                    redisHealthy = false
                    "REDIS_DOWN"
                }
                when (guardState) {
                    "DAILY_LIMIT" -> {
                        onRateLimited()
                        call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "일일 피드백 제출 한도(${DAILY_FEEDBACK_LIMIT}건)를 초과했습니다."))
                        return@post
                    }
                    "DUPLICATE" -> {
                        call.respond(HttpStatusCode.Conflict, mapOf("error" to "10분 이내에 동일한 의견을 이미 보냈습니다."))
                        return@post
                    }
                }
            }

            val safePageUrl = req.pageUrl?.trim()?.takeIf { FEEDBACK_PAGE_URL_REGEX.matches(it) }
            val candidateTenantId = req.tenantId?.trim()?.takeIf { FEEDBACK_TENANT_ID_REGEX.matches(it) }
            val feedbackId = "fb_" + UUID.randomUUID().toString().replace("-", "").take(20)
            val safeUsername = session.username.trim().take(64).ifBlank { "알 수 없음" }

            // Tx 1: DB 영속화(PENDING) 완료 후 커넥션 반환 (트랜잭션 순도 유지)
            val verifiedTenantId = transaction {
                val validTenant = if (candidateTenantId != null) {
                    val exists = Tenants.selectAll().where { Tenants.id eq candidateTenantId }.count() > 0
                    if (exists) candidateTenantId else null
                } else {
                    null
                }
                BetaFeedback.insert {
                    it[id] = feedbackId
                    it[discordUserId] = session.discordUserId
                    it[username] = safeUsername
                    it[tenantId] = validTenant
                    it[BetaFeedback.category] = category
                    it[message] = msg
                    it[pageUrl] = safePageUrl
                    it[BetaFeedback.contentHash] = contentHash
                    it[deliveryStatus] = "PENDING"
                    it[createdAt] = OffsetDateTime.now()
                }
                validTenant
            }

            // 외부 Discord HTTP 호출은 트랜잭션 밖에서 실행 (Redis 장애 시 발송 보류)
            val delivery = if (redisHealthy) {
                botRestService.sendFeedback(
                    feedbackId = feedbackId,
                    category = category,
                    message = msg,
                    discordUserId = session.discordUserId,
                    username = safeUsername,
                    tenantId = verifiedTenantId,
                    pageUrl = safePageUrl
                )
            } else {
                FeedbackDeliveryResult(FeedbackDeliveryStatus.LOGGED_ONLY)
            }

            // Tx 2: 전송 상태 및 Discord 메시지 ID 기록
            runCatching {
                transaction {
                    BetaFeedback.update({ BetaFeedback.id eq feedbackId }) {
                        it[deliveryStatus] = delivery.status.name
                        it[discordMessageId] = delivery.discordMessageId
                    }
                }
            }.onFailure { e ->
                feedbackLogger.warn("피드백 전송 상태 DB 갱신 실패: id={}, error={}", feedbackId, e.message)
            }

            when (delivery.status) {
                FeedbackDeliveryStatus.DELIVERED ->
                    call.respond(HttpStatusCode.Accepted, mapOf("status" to "DELIVERED", "feedbackId" to feedbackId))
                FeedbackDeliveryStatus.LOGGED_ONLY ->
                    call.respond(HttpStatusCode.Accepted, mapOf("status" to "LOGGED_ONLY", "feedbackId" to feedbackId))
                FeedbackDeliveryStatus.FAILED ->
                    call.respond(HttpStatusCode.BadGateway, mapOf("error" to "피드백 전달에 실패했습니다.", "feedbackId" to feedbackId))
            }
        }
    }
}
