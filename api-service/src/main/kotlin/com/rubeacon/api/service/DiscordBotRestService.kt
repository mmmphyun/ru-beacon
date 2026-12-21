package com.rubeacon.api.service

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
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
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build(),
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    private val log = LoggerFactory.getLogger(javaClass)

    companion object {
        private const val CACHE_TTL_SECONDS = 300L
        private val TEXT_CHANNEL_TYPES = setOf(0, 5) // GUILD_TEXT, GUILD_ANNOUNCEMENT
    }

    fun getGuildChannels(guildId: String): List<DiscordChannelDto> {
        val cacheKey = "rubeacon:discord:guild:$guildId:channels"
        try {
            val cached = jedis.get(cacheKey)
            if (!cached.isNullOrBlank()) {
                return json.decodeFromString(cached)
            }
        } catch (e: Exception) {
            log.warn("Redis 채널 캐시 조회 실패: guildId={}, error={}", guildId, e.message)
        }

        if (botToken.isBlank()) {
            log.warn("DISCORD_BOT_TOKEN 미설정으로 채널 목록 조회를 건너뜁니다: guildId={}", guildId)
            return emptyList()
        }

        val request = HttpRequest.newBuilder()
            .uri(URI.create("$discordApiBaseUrl/guilds/$guildId/channels"))
            .header("Authorization", "Bot $botToken")
            .GET()
            .timeout(Duration.ofSeconds(8))
            .build()

        return try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) {
                log.warn("Discord 채널 조회 실패: guildId={}, status={}", guildId, response.statusCode())
                return emptyList()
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
            emptyList()
        }
    }

    fun getGuildRoles(guildId: String): List<DiscordRoleDto> {
        val cacheKey = "rubeacon:discord:guild:$guildId:roles"
        try {
            val cached = jedis.get(cacheKey)
            if (!cached.isNullOrBlank()) {
                return json.decodeFromString(cached)
            }
        } catch (e: Exception) {
            log.warn("Redis 역할 캐시 조회 실패: guildId={}, error={}", guildId, e.message)
        }

        if (botToken.isBlank()) {
            log.warn("DISCORD_BOT_TOKEN 미설정으로 역할 목록 조회를 건너뜁니다: guildId={}", guildId)
            return emptyList()
        }

        val request = HttpRequest.newBuilder()
            .uri(URI.create("$discordApiBaseUrl/guilds/$guildId/roles"))
            .header("Authorization", "Bot $botToken")
            .GET()
            .timeout(Duration.ofSeconds(8))
            .build()

        return try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) {
                log.warn("Discord 역할 조회 실패: guildId={}, status={}", guildId, response.statusCode())
                return emptyList()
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
     * 베타 피드백 모달 내용을 Discord #베타-피드백 웹후크로 전송함.
     */
    fun sendFeedbackWebhook(
        category: String,
        message: String,
        discordUserId: String,
        username: String,
        tenantId: String?,
        pageUrl: String?
    ): FeedbackDeliveryStatus {
        if (feedbackWebhookUrl.isBlank()) {
            log.info("[Feedback] 웹후크 미설정(LOGGED_ONLY): category={}, userId={}, tenantId={}", category, discordUserId, tenantId)
            return FeedbackDeliveryStatus.LOGGED_ONLY
        }

        val color = when (category) {
            "BUG" -> 0xED4245
            "FEATURE" -> 0x5865F2
            "UX" -> 0xFEE75C
            else -> 0x57F287
        }
        val payload = buildJsonObject {
            put("embeds", buildJsonArray {
                add(buildJsonObject {
                    put("title", "[$category] 공개 베타 피드백")
                    put("description", message.take(2000))
                    put("color", color)
                    put("fields", buildJsonArray {
                        add(buildJsonObject { put("name", "작성자"); put("value", "$username ($discordUserId)"); put("inline", true) })
                        add(buildJsonObject { put("name", "테넌트"); put("value", tenantId ?: "미지정"); put("inline", true) })
                        if (!pageUrl.isNullOrBlank()) {
                            add(buildJsonObject { put("name", "페이지"); put("value", pageUrl.take(256)); put("inline", false) })
                        }
                    })
                })
            })
        }
        val request = HttpRequest.newBuilder()
            .uri(URI.create(feedbackWebhookUrl))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
            .timeout(Duration.ofSeconds(8))
            .build()

        return try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() in 200..299) {
                FeedbackDeliveryStatus.DELIVERED
            } else {
                log.warn("피드백 웹후크 전송 실패: status={}", response.statusCode())
                FeedbackDeliveryStatus.FAILED
            }
        } catch (e: Exception) {
            log.warn("피드백 웹후크 전송 예외: {}", e.message)
            FeedbackDeliveryStatus.FAILED
        }
    }
}
