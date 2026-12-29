package com.rubeacon.api.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.OffsetDateTime

@Serializable
data class DiscordChannelDto(
    val id: String,
    val name: String,
    val type: Int
)

@Serializable
data class DiscordRoleDto(
    val id: String,
    val name: String,
    val color: Int,
    val position: Int,
    val managed: Boolean = false
)

enum class FeedbackDeliveryStatus {
    DELIVERED,
    LOGGED_ONLY,
    FAILED
}

data class FeedbackDeliveryResult(
    val status: FeedbackDeliveryStatus,
    val discordMessageId: String? = null
)

/**
 * 검증된 피드백 이미지 첨부 모델 (파일명·MIME은 서버 매직바이트 판별 결과로만 생성).
 */
data class FeedbackImageAttachment(
    val bytes: ByteArray,
    val contentType: String,
    val extension: String
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FeedbackImageAttachment) return false
        return contentType == other.contentType &&
            extension == other.extension &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + contentType.hashCode()
        result = 31 * result + extension.hashCode()
        return result
    }
}

enum class ChannelCheckResult {
    VALID,
    NOT_IN_GUILD,
    BOT_UNAVAILABLE
}

/**
 * Discord Bot REST API 기반 길드 채널·역할 조회 및 Redis 단기 캐싱 서비스.
 */
class DiscordBotRestService(
    private val jedis: JedisPooled,
    private val botToken: String = System.getenv("DISCORD_BOT_TOKEN") ?: System.getProperty("DISCORD_BOT_TOKEN") ?: "",
    private val discordApiBaseUrl: String = "https://discord.com/api/v10",
    private val feedbackWebhookUrl: String = System.getenv("FEEDBACK_WEBHOOK_URL")
        ?: System.getProperty("FEEDBACK_WEBHOOK_URL")
        ?: "",
    private val feedbackChannelId: String = System.getenv("FEEDBACK_CHANNEL_ID")
        ?: System.getProperty("FEEDBACK_CHANNEL_ID")
        ?: "",
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build(),
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    private val log = LoggerFactory.getLogger(javaClass)

    companion object {
        private const val CACHE_TTL_SECONDS = 300L
        private val TEXT_CHANNEL_TYPES = setOf(0, 5) // GUILD_TEXT, GUILD_ANNOUNCEMENT
        private val SNOWFLAKE_REGEX = Regex("^\\d{17,20}$")
        private val MASKED_LINK_REGEX = Regex("\\[([^\\]]+)]\\(([^)]+)\\)")
        private val URL_SCHEME_REGEX = Regex("(?i)(https?://|discord\\.gg/)")

        /**
         * Discord Embed 내 멘션·마스크 링크·외부 URL 주입을 무력화함.
         */
        fun sanitizeDiscordEmbedText(text: String): String = text
            .replace("@everyone", "@\u200Beveryone")
            .replace("@here", "@\u200Bhere")
            .replace("<@", "<\u200B@")
            .replace(MASKED_LINK_REGEX) { "${it.groupValues[1]} (${it.groupValues[2]})" }
            .replace(URL_SCHEME_REGEX) { "${it.groupValues[1].take(4)}\u200B${it.groupValues[1].drop(4)}" }
    }

    private suspend fun fetchGuildChannelsOrNull(guildId: String): List<DiscordChannelDto>? = withContext(Dispatchers.IO) {
        val cacheKey = "rubeacon:discord:guild:$guildId:channels"
        try {
            val cached = jedis.get(cacheKey)
            if (!cached.isNullOrBlank()) {
                return@withContext json.decodeFromString<List<DiscordChannelDto>>(cached)
            }
        } catch (e: Exception) {
            log.warn("Redis 채널 캐시 조회 실패: guildId={}, error={}", guildId, e.message)
        }

        if (botToken.isBlank()) {
            log.warn("DISCORD_BOT_TOKEN 미설정으로 채널 목록 조회를 건너뜁니다: guildId={}", guildId)
            return@withContext null
        }

        val request = HttpRequest.newBuilder()
            .uri(URI.create("$discordApiBaseUrl/guilds/$guildId/channels"))
            .header("Authorization", "Bot $botToken")
            .GET()
            .timeout(Duration.ofSeconds(8))
            .build()

        try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) {
                log.warn("Discord 채널 조회 실패: guildId={}, status={}", guildId, response.statusCode())
                return@withContext null
            }
            val channels = json.parseToJsonElement(response.body()).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                val type = obj["type"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                if (type !in TEXT_CHANNEL_TYPES) return@mapNotNull null
                DiscordChannelDto(
                    id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null,
                    name = obj["name"]?.jsonPrimitive?.content ?: "",
                    type = type
                )
            }
            runCatching {
                jedis.setex(cacheKey, CACHE_TTL_SECONDS, json.encodeToString(channels))
            }
            channels
        } catch (e: Exception) {
            log.warn("Discord 채널 조회 예외: guildId={}, error={}", guildId, e.message)
            null
        }
    }

    suspend fun getGuildChannels(guildId: String): List<DiscordChannelDto> =
        fetchGuildChannelsOrNull(guildId) ?: emptyList()

    /**
     * 지정 채널이 해당 길드의 텍스트/공지 채널에 속하는지 검증함 (외부 HTTP/Redis 호출 포함).
     */
    suspend fun isChannelInGuild(
        guildId: String,
        channelId: String,
        allowWhenBotUnconfigured: Boolean = false
    ): ChannelCheckResult {
        if (botToken.isBlank()) {
            return if (allowWhenBotUnconfigured) ChannelCheckResult.VALID else ChannelCheckResult.BOT_UNAVAILABLE
        }
        val channels = fetchGuildChannelsOrNull(guildId) ?: return ChannelCheckResult.BOT_UNAVAILABLE
        return if (channels.any { it.id == channelId }) ChannelCheckResult.VALID else ChannelCheckResult.NOT_IN_GUILD
    }

    suspend fun getGuildRoles(guildId: String): List<DiscordRoleDto> = withContext(Dispatchers.IO) {
        val cacheKey = "rubeacon:discord:guild:$guildId:roles"
        try {
            val cached = jedis.get(cacheKey)
            if (!cached.isNullOrBlank()) {
                return@withContext json.decodeFromString<List<DiscordRoleDto>>(cached)
            }
        } catch (e: Exception) {
            log.warn("Redis 역할 캐시 조회 실패: guildId={}, error={}", guildId, e.message)
        }

        if (botToken.isBlank()) {
            log.warn("DISCORD_BOT_TOKEN 미설정으로 역할 목록 조회를 건너뜁니다: guildId={}", guildId)
            return@withContext emptyList()
        }

        val request = HttpRequest.newBuilder()
            .uri(URI.create("$discordApiBaseUrl/guilds/$guildId/roles"))
            .header("Authorization", "Bot $botToken")
            .GET()
            .timeout(Duration.ofSeconds(8))
            .build()

        try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) {
                log.warn("Discord 역할 조회 실패: guildId={}, status={}", guildId, response.statusCode())
                return@withContext emptyList()
            }
            val roles = json.parseToJsonElement(response.body()).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                if (id == guildId) return@mapNotNull null // @everyone 제외
                DiscordRoleDto(
                    id = id,
                    name = obj["name"]?.jsonPrimitive?.content ?: "",
                    color = obj["color"]?.jsonPrimitive?.intOrNull ?: 0,
                    position = obj["position"]?.jsonPrimitive?.intOrNull ?: 0,
                    managed = obj["managed"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                )
            }.sortedByDescending { it.position }
            runCatching {
                jedis.setex(cacheKey, CACHE_TTL_SECONDS, json.encodeToString(roles))
            }
            roles
        } catch (e: Exception) {
            log.warn("Discord 역할 조회 예외: guildId={}, error={}", guildId, e.message)
            emptyList()
        }
    }

    /**
     * 베타 피드백 Embed를 #베타-피드백 채널(Bot REST 우선, Webhook 폴백)로 전송함.
     */
    suspend fun sendFeedback(
        feedbackId: String,
        category: String,
        message: String,
        discordUserId: String,
        username: String,
        tenantId: String?,
        pageUrl: String?,
        diagnosticsSummary: String? = null,
        attachment: FeedbackImageAttachment? = null
    ): FeedbackDeliveryResult = withContext(Dispatchers.IO) {
        val useBotChannel = SNOWFLAKE_REGEX.matches(feedbackChannelId.trim()) && botToken.isNotBlank()
        val targetUrl = when {
            useBotChannel -> "$discordApiBaseUrl/channels/${feedbackChannelId.trim()}/messages"
            feedbackWebhookUrl.isNotBlank() -> feedbackWebhookUrl.trim()
            else -> {
                log.info("[Feedback] 전송 채널 미설정(LOGGED_ONLY): id={}, category={}, userId={}", feedbackId, category, discordUserId)
                return@withContext FeedbackDeliveryResult(FeedbackDeliveryStatus.LOGGED_ONLY)
            }
        }

        val color = when (category) {
            "BUG" -> 0xED4245
            "FEATURE" -> 0x5865F2
            "UX" -> 0xFEE75C
            else -> 0x57F287
        }
        val safeUsername = sanitizeDiscordEmbedText(username.trim().take(64).ifBlank { "알 수 없음" })
        val safeTenantId = tenantId?.trim()?.take(64)?.ifBlank { null } ?: "미지정"
        val safeMessage = sanitizeDiscordEmbedText(message.take(2000))
        val safeDiagnostics = diagnosticsSummary?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { sanitizeDiscordEmbedText(it.take(512)) }
        val filename = attachment?.let { "screenshot.${it.extension}" }
        val payload = buildJsonObject {
            put("allowed_mentions", buildJsonObject {
                put("parse", buildJsonArray {})
            })
            if (filename != null) {
                put("attachments", buildJsonArray {
                    add(buildJsonObject {
                        put("id", 0)
                        put("filename", filename)
                        put("description", "Beta feedback screenshot")
                    })
                })
            }
            put("embeds", buildJsonArray {
                add(buildJsonObject {
                    put("title", "[$category] 공개 베타 피드백")
                    put("description", safeMessage)
                    put("color", color)
                    put("timestamp", OffsetDateTime.now().toString())
                    put("footer", buildJsonObject { put("text", "ID: $feedbackId") })
                    if (filename != null) {
                        put("image", buildJsonObject {
                            put("url", "attachment://$filename")
                        })
                    }
                    put("fields", buildJsonArray {
                        add(buildJsonObject { put("name", "작성자"); put("value", "$safeUsername ($discordUserId)"); put("inline", true) })
                        add(buildJsonObject { put("name", "테넌트"); put("value", safeTenantId); put("inline", true) })
                        if (!pageUrl.isNullOrBlank()) {
                            add(buildJsonObject { put("name", "페이지"); put("value", pageUrl.take(129)); put("inline", false) })
                        }
                        if (safeDiagnostics != null) {
                            add(buildJsonObject { put("name", "진단 요약"); put("value", safeDiagnostics); put("inline", false) })
                        }
                    })
                })
            })
        }

        try {
            val builder = HttpRequest.newBuilder()
                .uri(URI.create(targetUrl))
                .timeout(Duration.ofSeconds(10))
            if (attachment != null && filename != null) {
                val boundary = "RuBeaconBoundary${java.util.UUID.randomUUID().toString().replace("-", "")}"
                val payloadBytes = payload.toString().toByteArray(Charsets.UTF_8)
                val out = java.io.ByteArrayOutputStream()
                val header1 = "--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"payload_json\"\r\n" +
                    "Content-Type: application/json; charset=UTF-8\r\n\r\n"
                val header2 = "\r\n--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"files[0]\"; filename=\"$filename\"\r\n" +
                    "Content-Type: ${attachment.contentType}\r\n\r\n"
                val footer = "\r\n--$boundary--\r\n"
                out.write(header1.toByteArray(Charsets.UTF_8))
                out.write(payloadBytes)
                out.write(header2.toByteArray(Charsets.UTF_8))
                out.write(attachment.bytes)
                out.write(footer.toByteArray(Charsets.UTF_8))
                builder
                    .header("Content-Type", "multipart/form-data; boundary=$boundary")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
            } else {
                builder
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
            }
            if (useBotChannel) {
                builder.header("Authorization", "Bot $botToken")
            }
            val response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() in 200..299) {
                val msgId = runCatching {
                    val body = response.body()
                    if (body.isNullOrBlank()) null
                    else json.parseToJsonElement(body).jsonObject["id"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                FeedbackDeliveryResult(FeedbackDeliveryStatus.DELIVERED, msgId)
            } else {
                log.warn("피드백 Discord 전송 실패: id={}, via={}, status={}, body={}", feedbackId, if (useBotChannel) "BOT" else "WEBHOOK", response.statusCode(), response.body()?.take(200))
                FeedbackDeliveryResult(FeedbackDeliveryStatus.FAILED)
            }
        } catch (e: Exception) {
            log.warn("피드백 Discord 전송 예외: id={}, via={}, error={}", feedbackId, if (useBotChannel) "BOT" else "WEBHOOK", e.message)
            FeedbackDeliveryResult(FeedbackDeliveryStatus.FAILED)
        }
    }

    suspend fun sendFeedbackWebhook(
        category: String,
        message: String,
        discordUserId: String,
        username: String,
        tenantId: String?,
        pageUrl: String?
    ): FeedbackDeliveryStatus = sendFeedback(
        feedbackId = "legacy",
        category = category,
        message = message,
        discordUserId = discordUserId,
        username = username,
        tenantId = tenantId,
        pageUrl = pageUrl
    ).status
}
