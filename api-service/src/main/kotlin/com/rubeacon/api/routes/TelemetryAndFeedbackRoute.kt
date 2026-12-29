package com.rubeacon.api.routes

import com.rubeacon.api.auth.AuthConfig
import com.rubeacon.api.auth.ClientIpResolver
import com.rubeacon.api.auth.DiscordOAuthService
import com.rubeacon.api.auth.resolveUserSession
import com.rubeacon.api.auth.withPlatformSuperAdminAuth
import com.rubeacon.api.db.BetaFeedback
import com.rubeacon.api.db.FunnelEvents
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.service.DiscordBotRestService
import com.rubeacon.api.service.FeedbackDeliveryStatus
import com.rubeacon.api.service.FeedbackImageAttachment
import com.rubeacon.api.service.TokenBucketRateLimiter
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.sql.count
import org.jetbrains.exposed.sql.countDistinct
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.update
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import java.security.MessageDigest
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.math.roundToInt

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
private const val MAX_FEEDBACK_IMAGE_BYTES = 2 * 1024 * 1024
private const val MAX_FEEDBACK_MULTIPART_BYTES = 2_200_000
private const val MAX_FEEDBACK_PARTS = 8
private const val MAX_TRIAGE_METADATA_BYTES = 1500
private const val DAILY_FEEDBACK_LIMIT = 15L
private const val FEEDBACK_DEDUPE_TTL_SEC = 600L
private val ALLOWED_DIAG_TABS = setOf("workflow", "onboarding", "settings", "audit", "landing", "admin")
private val ALLOWED_NODE_TYPES = setOf(
    "TRIGGER",
    "CONDITION_BRANCH",
    "DISCORD_SEND_MESSAGE",
    "DISCORD_SEND_EMBED",
    "DISCORD_OPEN_MODAL",
    "DISCORD_ADD_ROLE",
    "MINECRAFT_DISPATCH_COMMAND",
    "ATTENDANCE_RESERVATION"
)
private val VIEWPORT_REGEX = Regex("^\\d{2,5}x\\d{2,5}$")
private val MULTIPART_BOUNDARY_REGEX = Regex("^[0-9A-Za-z'()+_,./:=?-]{1,70}$")
private val MULTIPART_NAME_REGEX = Regex("""(?:^|;\s*)name="([^"]+)"""")
private val feedbackLogger = LoggerFactory.getLogger("TelemetryAndFeedbackRoute")
private val feedbackJson = Json { ignoreUnknownKeys = true }

// KEYS[1]: dedupe key, KEYS[2]: daily counter key
// ARGV[1]: dedupe TTL(sec), ARGV[2]: daily limit, ARGV[3]: daily TTL(sec)
private val FEEDBACK_GUARD_LUA = """
    if redis.call('EXISTS', KEYS[1]) == 1 then
        return 'DUPLICATE'
    end
    local current = tonumber(redis.call('GET', KEYS[2]) or '0')
    if current >= tonumber(ARGV[2]) then
        return 'DAILY_LIMIT'
    end
    redis.call('SET', KEYS[1], '1', 'EX', ARGV[1])
    local nextVal = redis.call('INCR', KEYS[2])
    if nextVal == 1 or redis.call('TTL', KEYS[2]) < 0 then
        redis.call('EXPIRE', KEYS[2], ARGV[3])
    end
    return 'OK'
""".trimIndent()

private suspend fun io.ktor.server.application.ApplicationCall.readBytesBounded(maxBytes: Int): ByteArray? {
    val declared = request.contentLength()
    if (declared != null && declared > maxBytes) return null
    val channel = receiveChannel()
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val read = channel.readAvailable(buf, 0, buf.size)
        if (read < 0) break
        if (out.size() + read > maxBytes) return null
        out.write(buf, 0, read)
    }
    return out.toByteArray()
}

private suspend fun io.ktor.server.application.ApplicationCall.readUtf8Bounded(maxBytes: Int): String? =
    readBytesBounded(maxBytes)?.toString(Charsets.UTF_8)

private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, start: Int = 0): Int {
    if (needle.isEmpty() || start + needle.size > haystack.size) return -1
    outer@ for (i in start..(haystack.size - needle.size)) {
        for (j in needle.indices) {
            if (haystack[i + j] != needle[j]) continue@outer
        }
        return i
    }
    return -1
}

private data class ParsedFeedbackMultipart(
    val payloadJson: String,
    val screenshotBytes: ByteArray?
)

private sealed class MultipartParseResult {
    data class Ok(val value: ParsedFeedbackMultipart) : MultipartParseResult()
    data class Error(val status: HttpStatusCode, val message: String) : MultipartParseResult()
}

/**
 * Ktor 2.3.10 receiveMultipart()의 무제한 FormItem 버퍼링을 회피하기 위한 바이트 상한 기반 RFC 7578 경량 파서.
 */
private fun parseFeedbackMultipart(rawBytes: ByteArray, rawBoundary: String?): MultipartParseResult {
    val boundary = rawBoundary?.trim()?.trim('"') ?: ""
    if (!MULTIPART_BOUNDARY_REGEX.matches(boundary)) {
        return MultipartParseResult.Error(HttpStatusCode.BadRequest, "유효하지 않은 multipart boundary입니다.")
    }
    val delim = "--$boundary".toByteArray(Charsets.ISO_8859_1)
    val crlfDelim = "\r\n--$boundary".toByteArray(Charsets.ISO_8859_1)
    val headerSep = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

    // 시작 경계는 인덱스 0 또는 CRLF 직후만 인정하여 preamble 오인 차단
    var pos = if (indexOfBytes(rawBytes, delim, 0) == 0) {
        0
    } else {
        val afterCrlf = indexOfBytes(rawBytes, crlfDelim, 0)
        if (afterCrlf >= 0) afterCrlf + 2 else -1
    }
    if (pos < 0) {
        return MultipartParseResult.Error(HttpStatusCode.BadRequest, "멀티파트 경계를 찾을 수 없습니다.")
    }

    var partCount = 0
    var payloadJson: String? = null
    var screenshotBytes: ByteArray? = null

    while (pos >= 0) {
        val afterDelim = pos + delim.size
        if (afterDelim + 1 < rawBytes.size &&
            rawBytes[afterDelim] == '-'.code.toByte() &&
            rawBytes[afterDelim + 1] == '-'.code.toByte()
        ) {
            break
        }
        val partStart = if (afterDelim + 1 < rawBytes.size &&
            rawBytes[afterDelim] == '\r'.code.toByte() &&
            rawBytes[afterDelim + 1] == '\n'.code.toByte()
        ) {
            afterDelim + 2
        } else {
            return MultipartParseResult.Error(HttpStatusCode.BadRequest, "잘못된 멀티파트 구분 형식입니다.")
        }
        val nextCrlfDelim = indexOfBytes(rawBytes, crlfDelim, partStart)
        if (nextCrlfDelim < 0) {
            return MultipartParseResult.Error(HttpStatusCode.BadRequest, "멀티파트 종료 경계가 누락되었습니다.")
        }
        partCount++
        if (partCount > MAX_FEEDBACK_PARTS) {
            return MultipartParseResult.Error(HttpStatusCode.BadRequest, "허용된 멀티파트 항목 수를 초과했습니다.")
        }
        val partEnd = nextCrlfDelim
        val headerEnd = indexOfBytes(rawBytes, headerSep, partStart)
        if (headerEnd < 0 || headerEnd > partEnd) {
            return MultipartParseResult.Error(HttpStatusCode.BadRequest, "멀티파트 헤더가 올바르지 않습니다.")
        }
        val headersText = rawBytes.copyOfRange(partStart, headerEnd).toString(Charsets.ISO_8859_1)
        val nameMatch = headersText.split("\r\n")
            .firstOrNull { it.startsWith("Content-Disposition:", ignoreCase = true) }
            ?.let { MULTIPART_NAME_REGEX.find(it) }
            ?: return MultipartParseResult.Error(HttpStatusCode.BadRequest, "멀티파트 필드 이름이 누락되었습니다.")
        val partName = nameMatch.groupValues[1]
        val bodyStart = headerEnd + headerSep.size
        val bodySize = partEnd - bodyStart

        when (partName) {
            "payload" -> {
                if (payloadJson != null) {
                    return MultipartParseResult.Error(HttpStatusCode.BadRequest, "payload 항목은 1개만 허용됩니다.")
                }
                if (bodySize <= 0 || bodySize > MAX_FEEDBACK_BODY_BYTES) {
                    val status = if (bodySize > MAX_FEEDBACK_BODY_BYTES) HttpStatusCode.PayloadTooLarge else HttpStatusCode.BadRequest
                    return MultipartParseResult.Error(status, "payload 항목 크기가 허용 범위(8KB)를 벗어났습니다.")
                }
                payloadJson = rawBytes.copyOfRange(bodyStart, partEnd).toString(Charsets.UTF_8)
            }
            "screenshot" -> {
                if (screenshotBytes != null) {
                    return MultipartParseResult.Error(HttpStatusCode.BadRequest, "스크린샷은 최대 1장만 첨부할 수 있습니다.")
                }
                if (bodySize <= 0) {
                    return MultipartParseResult.Error(HttpStatusCode.BadRequest, "첨부 이미지가 비어 있습니다.")
                }
                if (bodySize > MAX_FEEDBACK_IMAGE_BYTES) {
                    return MultipartParseResult.Error(HttpStatusCode.PayloadTooLarge, "첨부 이미지는 2MB 이하여야 합니다.")
                }
                screenshotBytes = rawBytes.copyOfRange(bodyStart, partEnd)
            }
            else -> return MultipartParseResult.Error(HttpStatusCode.BadRequest, "허용되지 않은 멀티파트 항목입니다.")
        }
        pos = nextCrlfDelim + 2
    }

    val finalPayload = payloadJson
        ?: return MultipartParseResult.Error(HttpStatusCode.BadRequest, "payload 항목이 필요합니다.")
    return MultipartParseResult.Ok(ParsedFeedbackMultipart(finalPayload, screenshotBytes))
}

/**
 * 클라이언트 MIME/파일명을 신뢰하지 않고 매직바이트만으로 PNG/JPEG/WEBP를 판별함.
 */
private fun detectAllowedImage(bytes: ByteArray): FeedbackImageAttachment? {
    if (bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() &&
        bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() &&
        bytes[3] == 0x47.toByte() &&
        bytes[4] == 0x0D.toByte() &&
        bytes[5] == 0x0A.toByte() &&
        bytes[6] == 0x1A.toByte() &&
        bytes[7] == 0x0A.toByte()
    ) {
        return FeedbackImageAttachment(bytes, "image/png", "png")
    }
    if (bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xD8.toByte() &&
        bytes[2] == 0xFF.toByte()
    ) {
        return FeedbackImageAttachment(bytes, "image/jpeg", "jpg")
    }
    if (bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte()
    ) {
        return FeedbackImageAttachment(bytes, "image/webp", "webp")
    }
    return null
}

private fun sanitizeDiagnostics(raw: FeedbackDiagnosticsDto?): Pair<JsonObject?, String?> {
    if (raw == null) return null to null
    val tab = raw.activeTab?.trim()?.lowercase()?.takeIf { it in ALLOWED_DIAG_TABS }
    val nodeCount = raw.nodeCount?.takeIf { it in 0..200 }
    val edgeCount = raw.edgeCount?.takeIf { it in 0..500 }
    val errorCount = raw.errorCount?.takeIf { it in 0..200 }
    val warningCount = raw.warningCount?.takeIf { it in 0..200 }
    val zoom = raw.zoom?.takeIf { it.isFinite() && it in 0.1..5.0 }
        ?.let { (it * 100.0).roundToInt() / 100.0 }
    val viewport = raw.viewport?.trim()?.takeIf { VIEWPORT_REGEX.matches(it) }
    val safeCounts = raw.nodeTypeCounts
        ?.entries
        ?.filter { (k, v) -> k in ALLOWED_NODE_TYPES && v in 0..200 }
        ?.take(10)
        ?.associate { (k, v) -> k to v }
        ?.takeIf { it.isNotEmpty() }

    if (tab == null && nodeCount == null && edgeCount == null && errorCount == null &&
        warningCount == null && zoom == null && viewport == null && safeCounts == null
    ) {
        return null to null
    }

    val obj = buildJsonObject {
        if (tab != null) put("activeTab", tab)
        if (nodeCount != null) put("nodeCount", nodeCount)
        if (edgeCount != null) put("edgeCount", edgeCount)
        if (errorCount != null) put("errorCount", errorCount)
        if (warningCount != null) put("warningCount", warningCount)
        if (zoom != null) put("zoom", zoom)
        if (viewport != null) put("viewport", viewport)
        if (safeCounts != null) {
            put("nodeTypeCounts", JsonObject(safeCounts.mapValues { JsonPrimitive(it.value) }))
        }
    }

    val summaryParts = buildList {
        if (tab != null) add("탭: $tab")
        if (nodeCount != null) add("블록 ${nodeCount}개")
        if (edgeCount != null) add("연결 ${edgeCount}개")
        if (errorCount != null || warningCount != null) {
            add("오류 ${errorCount ?: 0}/경고 ${warningCount ?: 0}")
        }
        if (zoom != null) add("줌 ${zoom}x")
        if (viewport != null) add("화면 $viewport")
    }
    return obj to summaryParts.joinToString(" · ").takeIf { it.isNotEmpty() }
}

private suspend fun verifyAccessibleTenantId(
    candidateTenantId: String?,
    session: com.rubeacon.api.auth.UserSession?,
    oauthService: DiscordOAuthService?
): String? {
    if (session == null || candidateTenantId == null) return null
    val guildId = newSuspendedTransaction(Dispatchers.IO) {
        Tenants.selectAll().where { Tenants.id eq candidateTenantId }.singleOrNull()?.get(Tenants.discordGuildId)
    } ?: return null
    if (AuthConfig.isDevMockAuth || AuthConfig.superAdminUserIds.contains(session.discordUserId)) {
        return candidateTenantId
    }
    if (oauthService == null) return null
    val guilds = oauthService.getCachedUserGuilds(session.discordUserId)
    return if (guilds.any { it.id == guildId }) candidateTenantId else null
}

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
data class FeedbackDiagnosticsDto(
    val activeTab: String? = null,
    val nodeCount: Int? = null,
    val edgeCount: Int? = null,
    val nodeTypeCounts: Map<String, Int>? = null,
    val errorCount: Int? = null,
    val warningCount: Int? = null,
    val zoom: Double? = null,
    val viewport: String? = null
)

@Serializable
data class FeedbackRequest(
    val category: String,
    val message: String,
    val tenantId: String? = null,
    val pageUrl: String? = null,
    val diagnostics: FeedbackDiagnosticsDto? = null
)

fun Route.telemetryAndFeedbackRoutes(
    botRestService: DiscordBotRestService,
    rateLimiter: TokenBucketRateLimiter,
    jedis: JedisPooled? = null,
    oauthService: DiscordOAuthService? = null,
    onRateLimited: () -> Unit = {}
) {
    route("/api/v1/telemetry") {
        post("/funnel") {
            val clientIp = ClientIpResolver.resolve(call)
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

            val req = call.receiveJsonBounded<FunnelEventRequest>(8_192) ?: return@post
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
            val candidateTenantId = req.tenantId?.trim()?.takeIf { FEEDBACK_TENANT_ID_REGEX.matches(it) }
            val verifiedTenantId = verifyAccessibleTenantId(candidateTenantId, session, oauthService)

            newSuspendedTransaction(Dispatchers.IO) {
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
                val aggMap = newSuspendedTransaction(Dispatchers.IO) {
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

            // 입력 크기·형식 검증을 스트림 상한 읽기로 선행하여 OOM 및 오입력 쿼터 소진 방지
            val reqContentType = call.request.contentType()
            val isMultipart = reqContentType.match(ContentType.MultiPart.FormData)
            val isJson = reqContentType == ContentType.Any || reqContentType.match(ContentType.Application.Json)
            if (!isMultipart && !isJson) {
                call.respond(HttpStatusCode.UnsupportedMediaType, mapOf("error" to "application/json 또는 multipart/form-data 형식만 지원합니다."))
                return@post
            }

            val rawBody: String
            val attachment: FeedbackImageAttachment?
            if (isMultipart) {
                val multipartBytes = call.readBytesBounded(MAX_FEEDBACK_MULTIPART_BYTES) ?: run {
                    call.respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to "전체 요청 크기가 허용 한도(2.1MB)를 초과했습니다."))
                    return@post
                }
                val parsed = when (val result = parseFeedbackMultipart(multipartBytes, reqContentType.parameter("boundary"))) {
                    is MultipartParseResult.Ok -> result.value
                    is MultipartParseResult.Error -> {
                        call.respond(result.status, mapOf("error" to result.message))
                        return@post
                    }
                }
                rawBody = parsed.payloadJson
                attachment = parsed.screenshotBytes?.let { imgBytes ->
                    detectAllowedImage(imgBytes) ?: run {
                        call.respond(HttpStatusCode.BadRequest, mapOf("error" to "PNG, JPEG, WEBP 이미지 파일만 첨부할 수 있습니다."))
                        return@post
                    }
                }
            } else {
                rawBody = call.readUtf8Bounded(MAX_FEEDBACK_BODY_BYTES) ?: run {
                    call.respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to "요청 본문이 허용 크기(8KB)를 초과했습니다."))
                    return@post
                }
                attachment = null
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
            val (sanitizedDiagObj, diagnosticsSummary) = sanitizeDiagnostics(req.diagnostics)
            val triageMetadataJson = if (sanitizedDiagObj != null || attachment != null) {
                val meta = buildJsonObject {
                    put("hasScreenshot", attachment != null)
                    if (attachment != null) {
                        put("screenshotMime", attachment.contentType)
                        put("screenshotBytes", attachment.bytes.size)
                    }
                    if (sanitizedDiagObj != null) {
                        put("diagnostics", sanitizedDiagObj)
                    }
                }.toString()
                if (meta.toByteArray(Charsets.UTF_8).size <= MAX_TRIAGE_METADATA_BYTES) meta else null
            } else {
                null
            }

            val clientIp = ClientIpResolver.resolve(call)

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
            val dailyKey = "ratelimit:feedback:daily:${session.discordUserId}:${LocalDate.now(ZoneOffset.UTC)}"
            val dedupeKey = "dedupe:feedback:${session.discordUserId}:$contentHash"
            var guardAcquired = false
            if (jedis != null) {
                val guardState = try {
                    withContext(Dispatchers.IO) {
                        jedis.eval(
                            FEEDBACK_GUARD_LUA,
                            listOf(dedupeKey, dailyKey),
                            listOf(FEEDBACK_DEDUPE_TTL_SEC.toString(), DAILY_FEEDBACK_LIMIT.toString(), "86400")
                        ) as? String ?: "ERROR"
                    }
                } catch (e: Exception) {
                    feedbackLogger.warn("피드백 Redis 가드 장애(503 Fail-Closed): userId={}, error={}", session.discordUserId, e.message)
                    call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "일시적으로 피드백을 접수할 수 없습니다. 잠시 후 다시 시도해 주세요."))
                    return@post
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
                    "OK" -> guardAcquired = true
                    else -> {
                        call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "일시적으로 피드백을 접수할 수 없습니다."))
                        return@post
                    }
                }
            }

            val safePageUrl = req.pageUrl?.trim()?.takeIf { FEEDBACK_PAGE_URL_REGEX.matches(it) }
            val candidateTenantId = req.tenantId?.trim()?.takeIf { FEEDBACK_TENANT_ID_REGEX.matches(it) }
            // 외부 길드 소속 확인을 트랜잭션 밖에서 수행하여 트랜잭션 순도 유지
            val verifiedTenantId = verifyAccessibleTenantId(candidateTenantId, session, oauthService)
            val feedbackId = "fb_" + UUID.randomUUID().toString().replace("-", "").take(20)
            val safeUsername = session.username.trim().take(64).ifBlank { "알 수 없음" }

            // Tx 1: DB 영속화(PENDING) 완료 후 커넥션 반환 (실패 시 Redis 선점 보상 롤백)
            try {
                newSuspendedTransaction(Dispatchers.IO) {
                    BetaFeedback.insert {
                        it[id] = feedbackId
                        it[discordUserId] = session.discordUserId
                        it[username] = safeUsername
                        it[tenantId] = verifiedTenantId
                        it[BetaFeedback.category] = category
                        it[message] = msg
                        it[pageUrl] = safePageUrl
                        it[BetaFeedback.contentHash] = contentHash
                        it[deliveryStatus] = "PENDING"
                        it[triageMetadata] = triageMetadataJson
                        it[createdAt] = OffsetDateTime.now()
                    }
                }
            } catch (e: Exception) {
                if (guardAcquired && jedis != null) {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            jedis.del(dedupeKey)
                            // 만료 경계에서 DECR 호출 시 TTL 없는 -1 영구 키 생성을 방지하기 위해 TTL > 0 확인 후 감소
                            jedis.eval(
                                "local t = redis.call('TTL', KEYS[1]); if t > 0 then return redis.call('DECR', KEYS[1]) else return 0 end",
                                listOf(dailyKey),
                                emptyList()
                            )
                        }
                    }
                }
                throw e
            }

            // 외부 Discord HTTP 호출은 트랜잭션 밖에서 실행
            val delivery = botRestService.sendFeedback(
                feedbackId = feedbackId,
                category = category,
                message = msg,
                discordUserId = session.discordUserId,
                username = safeUsername,
                tenantId = verifiedTenantId,
                pageUrl = safePageUrl,
                diagnosticsSummary = diagnosticsSummary,
                attachment = attachment
            )

            // Tx 2: 전송 상태 및 Discord 메시지 ID 기록
            runCatching {
                newSuspendedTransaction(Dispatchers.IO) {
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
