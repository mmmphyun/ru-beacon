package com.rubeacon.api.routes

import com.rubeacon.api.auth.PlatformSuperAdminPlugin
import com.rubeacon.api.auth.resolveUserSession
import com.rubeacon.api.db.FunnelEvents
import com.rubeacon.api.service.DiscordBotRestService
import com.rubeacon.api.service.FeedbackDeliveryStatus
import com.rubeacon.api.service.TokenBucketRateLimiter
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.OffsetDateTime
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
    rateLimiter: TokenBucketRateLimiter
) {
    route("/api/v1/telemetry") {
        post("/funnel") {
            val req = call.receive<FunnelEventRequest>()
            if (req.sessionId.isBlank() || req.sessionId.length > 64) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 sessionId입니다."))
                return@post
            }
            if (req.stage !in FUNNEL_STAGES) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 퍼널 단계입니다: ${req.stage}"))
                return@post
            }
            val validMetadata = runCatching {
                Json.parseToJsonElement(req.metadata.ifBlank { "{}" }).toString()
            }.getOrNull() ?: run {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "metadata는 유효한 JSON이어야 합니다."))
                return@post
            }

            transaction {
                FunnelEvents.insert {
                    it[id] = "fnl_" + UUID.randomUUID().toString().replace("-", "").take(20)
                    it[sessionId] = req.sessionId.trim()
                    it[stage] = req.stage
                    it[tenantId] = req.tenantId?.takeIf { t -> t.isNotBlank() }
                    it[metadata] = validMetadata
                    it[createdAt] = OffsetDateTime.now()
                }
            }
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "RECORDED"))
        }
    }

    route("/api/v1/admin/funnel") {
        install(PlatformSuperAdminPlugin)
        get {
            val days = (call.request.queryParameters["days"]?.toIntOrNull() ?: 30).coerceIn(1, 365)
            val since = OffsetDateTime.now().minusDays(days.toLong())

            val rows = transaction {
                FunnelEvents.selectAll()
                    .where { FunnelEvents.createdAt greaterEq since }
                    .map { it[FunnelEvents.stage] to it[FunnelEvents.sessionId] }
            }

            val grouped = rows.groupBy({ it.first }, { it.second })
            val baseUnique = grouped[FUNNEL_STAGES.first()]?.toSet()?.size?.toDouble() ?: 0.0

            val metrics = FUNNEL_STAGES.map { stage ->
                val sessions = grouped[stage].orEmpty()
                val unique = sessions.toSet().size.toLong()
                val rate = if (baseUnique > 0.0) ((unique / baseUnique) * 1000.0).toLong() / 10.0 else 0.0
                FunnelStageMetricDto(
                    stage = stage,
                    totalEvents = sessions.size.toLong(),
                    uniqueSessions = unique,
                    conversionRate = rate
                )
            }
            call.respond(HttpStatusCode.OK, FunnelSummaryResponse(days = days, stages = metrics))
        }
    }

    route("/api/v1/feedback") {
        post {
            val session = call.resolveUserSession()
            if (session == null) {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "피드백 제출에는 로그인이 필요합니다."))
                return@post
            }

            val limit = rateLimiter.check(
                key = "ratelimit:feedback:${session.discordUserId}",
                capacity = 3L,
                refillRatePerSec = 1.0 / 60.0
            )
            if (!limit.allowed) {
                call.response.header("Retry-After", limit.retryAfterSeconds.toString())
                call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "피드백 전송 요청이 너무 많습니다. 잠시 후 다시 시도하세요."))
                return@post
            }

            val req = call.receive<FeedbackRequest>()
            val category = req.category.uppercase()
            if (category !in FEEDBACK_CATEGORIES) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 피드백 카테고리입니다."))
                return@post
            }
            val msg = req.message.trim()
            if (msg.length !in 5..2000) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "피드백 메시지는 5자 이상 2000자 이하여야 합니다."))
                return@post
            }

            when (botRestService.sendFeedbackWebhook(category, msg, session.discordUserId, session.username, req.tenantId, req.pageUrl)) {
                FeedbackDeliveryStatus.DELIVERED -> call.respond(HttpStatusCode.Accepted, mapOf("status" to "DELIVERED"))
                FeedbackDeliveryStatus.LOGGED_ONLY -> call.respond(HttpStatusCode.Accepted, mapOf("status" to "LOGGED_ONLY"))
                FeedbackDeliveryStatus.FAILED -> call.respond(HttpStatusCode.BadGateway, mapOf("error" to "피드백 웹후크 전달에 실패했습니다."))
            }
        }
    }
}
