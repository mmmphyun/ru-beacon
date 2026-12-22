package com.rubeacon.api.auth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.params.ScanParams
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

val AuthConfig.frontendUrl: String
    get() = System.getenv("FRONTEND_URL") ?: System.getProperty("FRONTEND_URL") ?: "http://localhost:3000"

/**
 * 암호화된 상태로 Redis에 보관되는 Discord OAuth2 토큰 쌍.
 */
@Serializable
data class DiscordOAuthTokens(
    val accessToken: String,
    val refreshToken: String? = null
)

/**
 * Discord OAuth2 연동 및 Redis 기반 길드/권한 캐싱 서비스.
 */
class DiscordOAuthService(
    private val jedis: JedisPooled,
    private val clientId: String = System.getenv("DISCORD_CLIENT_ID") ?: "",
    private val clientSecret: String = System.getenv("DISCORD_CLIENT_SECRET") ?: "",
    private val redirectUri: String = System.getenv("DISCORD_REDIRECT_URI") ?: "http://localhost:8080/api/v1/auth/discord/callback",
    private val botToken: String = System.getenv("DISCORD_BOT_TOKEN") ?: System.getProperty("DISCORD_BOT_TOKEN") ?: "",
    private val sessionSecret: String = System.getenv("SESSION_SECRET")
        ?: System.getProperty("SESSION_SECRET")
        ?: "ru-beacon-local-dev-session",
    private val discordApiBaseUrl: String = "https://discord.com/api",
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build(),
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val secureRandom = SecureRandom()
    private val tokenAesKey: SecretKeySpec by lazy {
        val secret = "oauth-aes:" + sessionSecret.ifBlank { "ru-beacon-local-dev-session" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(secret.toByteArray(Charsets.UTF_8))
        SecretKeySpec(digest, "AES")
    }

    companion object {
        private const val REDIS_CACHE_PREFIX = "rubeacon:discord:user:"
        private const val REDIS_CACHE_TTL_SECONDS = 900L // 15분
        private const val EMPTY_ROLES_CACHE_TTL_SECONDS = 180L // 빈 역할 목록 단기 캐시(HTTP 폭주 방지)
        private const val OAUTH_TOKEN_TTL_SECONDS = 604_800L // 7일 (세션 쿠키 만료와 동일)
        private const val GCM_IV_LENGTH = 12
        private const val GCM_TAG_BITS = 128
    }

    private fun encrypt(plain: String): String {
        val iv = ByteArray(GCM_IV_LENGTH).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, tokenAesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(iv + ciphertext)
    }

    private fun decrypt(encoded: String): String? = runCatching {
        val combined = Base64.getDecoder().decode(encoded)
        if (combined.size <= GCM_IV_LENGTH) return null
        val iv = combined.copyOfRange(0, GCM_IV_LENGTH)
        val ciphertext = combined.copyOfRange(GCM_IV_LENGTH, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, tokenAesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }.getOrNull()

    private fun oauthTokenKey(userId: String): String = "$REDIS_CACHE_PREFIX$userId:oauth_token"
    private fun memberRolesKey(userId: String, guildId: String): String = "$REDIS_CACHE_PREFIX$userId:guild:$guildId:roles"

    suspend fun storeOAuthTokens(userId: String, tokens: DiscordOAuthTokens) = withContext(Dispatchers.IO) {
        try {
            val encrypted = encrypt(json.encodeToString(tokens))
            jedis.setex(oauthTokenKey(userId), OAUTH_TOKEN_TTL_SECONDS, encrypted)
        } catch (e: Exception) {
            logger.warn("OAuth 토큰 암호화 저장 실패: userId={}, error={}", userId, e.message)
        }
    }

    suspend fun loadOAuthTokens(userId: String): DiscordOAuthTokens? = withContext(Dispatchers.IO) {
        try {
            val encrypted = jedis.get(oauthTokenKey(userId)) ?: return@withContext null
            val plain = decrypt(encrypted) ?: return@withContext null
            json.decodeFromString<DiscordOAuthTokens>(plain)
        } catch (e: Exception) {
            logger.warn("OAuth 토큰 복호화 조회 실패: userId={}, error={}", userId, e.message)
            null
        }
    }

    suspend fun clearOAuthTokens(userId: String) = withContext(Dispatchers.IO) {
        try {
            jedis.del(oauthTokenKey(userId))
        } catch (e: Exception) {
            logger.warn("OAuth 토큰 삭제 실패: userId={}, error={}", userId, e.message)
        }
    }

    /**
     * Discord OAuth2 로그인 인가 URL 생성.
     */
    fun buildAuthorizationUrl(state: String): String {
        val encodedRedirect = URLEncoder.encode(redirectUri, StandardCharsets.UTF_8)
        val scope = URLEncoder.encode("identify guilds guilds.members.read", StandardCharsets.UTF_8)
        return "https://discord.com/api/oauth2/authorize?client_id=" + clientId +
                "&redirect_uri=" + encodedRedirect +
                "&response_type=code&scope=" + scope +
                "&state=" + state
    }

    /**
     * Discord 인가 코드를 Access/Refresh Token 쌍으로 교환함.
     */
    suspend fun exchangeCodeForTokens(code: String): DiscordOAuthTokens? = withContext(Dispatchers.IO) {
        val enc = { s: String -> URLEncoder.encode(s, StandardCharsets.UTF_8) }
        val formBody = "client_id=${enc(clientId)}" +
            "&client_secret=${enc(clientSecret)}" +
            "&grant_type=authorization_code" +
            "&code=${enc(code)}" +
            "&redirect_uri=${enc(redirectUri)}"

        val request = HttpRequest.newBuilder()
            .uri(URI.create("$discordApiBaseUrl/oauth2/token"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(formBody))
            .timeout(Duration.ofSeconds(10))
            .build()

        try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() in 200..299) {
                val element = json.parseToJsonElement(response.body()).jsonObject
                val access = element["access_token"]?.jsonPrimitive?.content ?: return@withContext null
                val refresh = element["refresh_token"]?.jsonPrimitive?.content
                DiscordOAuthTokens(accessToken = access, refreshToken = refresh)
            } else {
                logger.error("Discord 토큰 교환 실패: status={}, body={}", response.statusCode(), response.body())
                null
            }
        } catch (e: Exception) {
            logger.error("Discord 토큰 교환 네트워크 예외 발생", e)
            null
        }
    }

    /**
     * 만료된 OAuth Access Token을 Refresh Token으로 갱신함.
     */
    suspend fun refreshAccessToken(refreshToken: String): DiscordOAuthTokens? = withContext(Dispatchers.IO) {
        val enc = { s: String -> URLEncoder.encode(s, StandardCharsets.UTF_8) }
        val formBody = "client_id=${enc(clientId)}" +
            "&client_secret=${enc(clientSecret)}" +
            "&grant_type=refresh_token" +
            "&refresh_token=${enc(refreshToken)}"

        val request = HttpRequest.newBuilder()
            .uri(URI.create("$discordApiBaseUrl/oauth2/token"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(formBody))
            .timeout(Duration.ofSeconds(10))
            .build()

        try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() in 200..299) {
                val element = json.parseToJsonElement(response.body()).jsonObject
                val access = element["access_token"]?.jsonPrimitive?.content ?: return@withContext null
                val refresh = element["refresh_token"]?.jsonPrimitive?.content ?: refreshToken
                DiscordOAuthTokens(accessToken = access, refreshToken = refresh)
            } else {
                logger.warn("Discord 토큰 갱신 실패: status={}", response.statusCode())
                null
            }
        } catch (e: Exception) {
            logger.warn("Discord 토큰 갱신 예외 발생: {}", e.message)
            null
        }
    }

    /**
     * Discord 유저 프로필(@me) 조회.
     */
    suspend fun fetchUserProfile(accessToken: String): UserSession? = withContext(Dispatchers.IO) {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("$discordApiBaseUrl/users/@me"))
            .header("Authorization", "Bearer " + accessToken)
            .GET()
            .timeout(Duration.ofSeconds(5))
            .build()

        try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() in 200..299) {
                val obj = json.parseToJsonElement(response.body()).jsonObject
                val id = obj["id"]?.jsonPrimitive?.content ?: return@withContext null
                val username = obj["username"]?.jsonPrimitive?.content ?: "Unknown"
                val avatar = obj["avatar"]?.jsonPrimitive?.content
                UserSession(discordUserId = id, username = username, avatar = avatar)
            } else {
                null
            }
        } catch (e: Exception) {
            logger.error("Discord 프로필 조회 실패", e)
            null
        }
    }

    /**
     * 사용자의 길드 목록 및 역할 정보를 조회함 (Redis 캐싱 15분 + 만료 시 암호화 OAuth 토큰으로 자동 재조회).
     */
    suspend fun getCachedUserGuilds(userId: String, accessToken: String? = null): List<DiscordGuildInfo> {
        val cacheKey = REDIS_CACHE_PREFIX + userId + ":guilds"
        val cachedJson = withContext(Dispatchers.IO) {
            try {
                jedis.get(cacheKey)
            } catch (e: Exception) {
                logger.warn("Redis 길드 캐시 조회 실패, API 직접 조회 시도: {}", e.message)
                null
            }
        }
        if (!cachedJson.isNullOrBlank()) {
            try {
                return json.decodeFromString(cachedJson)
            } catch (e: Exception) {
                logger.warn("Redis 길드 캐시 역직렬화 실패, API 직접 조회 시도: {}", e.message)
            }
        }

        val storedTokens = if (accessToken.isNullOrBlank()) loadOAuthTokens(userId) else null
        val effectiveToken = accessToken ?: storedTokens?.accessToken
        if (effectiveToken.isNullOrBlank()) {
            return emptyList()
        }

        var (status, guilds) = fetchGuildsFromDiscordWithStatus(effectiveToken)
        if (status == 401 && storedTokens?.refreshToken != null) {
            val refreshed = refreshAccessToken(storedTokens.refreshToken)
            if (refreshed != null) {
                storeOAuthTokens(userId, refreshed)
                val retry = fetchGuildsFromDiscordWithStatus(refreshed.accessToken)
                status = retry.first
                guilds = retry.second
            }
        }

        if (status in 200..299 && guilds.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                try {
                    jedis.setex(cacheKey, REDIS_CACHE_TTL_SECONDS, json.encodeToString(guilds))
                } catch (e: Exception) {
                    logger.warn("Redis 길드 캐시 적재 실패: {}", e.message)
                }
            }
        }
        return guilds
    }

    /**
     * 테넌트 위임 관리자 역할(adminRoleId) 보유 여부를 확인함.
     * 빈 역할 목록(2xx)도 단기 캐시하여 매 요청 외부 HTTP 폭주를 차단함.
     */
    suspend fun hasTenantAdminRole(userId: String, guild: DiscordGuildInfo, adminRoleId: String?): Boolean {
        if (adminRoleId.isNullOrBlank()) return false
        if (guild.roles.contains(adminRoleId)) return true

        val roleCacheKey = memberRolesKey(userId, guild.id)
        val cachedRoles = withContext(Dispatchers.IO) {
            try {
                jedis.get(roleCacheKey)
            } catch (e: Exception) {
                logger.warn("Redis 역할 캐시 조회 실패: userId={}, guildId={}, error={}", userId, guild.id, e.message)
                null
            }
        }
        if (cachedRoles != null) {
            try {
                return json.decodeFromString<List<String>>(cachedRoles).contains(adminRoleId)
            } catch (e: Exception) {
                logger.warn("Redis 역할 캐시 역직렬화 실패: userId={}, guildId={}, error={}", userId, guild.id, e.message)
            }
        }

        val storedTokens = loadOAuthTokens(userId)
        var (status, roles) = if (!storedTokens?.accessToken.isNullOrBlank()) {
            fetchMemberRolesForGuildWithStatus(guild.id, storedTokens!!.accessToken)
        } else {
            0 to emptyList()
        }
        if (status == 401 && storedTokens?.refreshToken != null) {
            val refreshed = refreshAccessToken(storedTokens.refreshToken)
            if (refreshed != null) {
                storeOAuthTokens(userId, refreshed)
                val retry = fetchMemberRolesForGuildWithStatus(guild.id, refreshed.accessToken)
                status = retry.first
                roles = retry.second
            }
        }
        if (roles.isEmpty() && botToken.isNotBlank()) {
            val botRes = fetchMemberRolesViaBotWithStatus(guild.id, userId)
            if (botRes.first in 200..299) {
                status = botRes.first
                roles = botRes.second
            }
        }

        if (status in 200..299) {
            val ttl = if (roles.isNotEmpty()) REDIS_CACHE_TTL_SECONDS else EMPTY_ROLES_CACHE_TTL_SECONDS
            withContext(Dispatchers.IO) {
                try {
                    jedis.setex(roleCacheKey, ttl, json.encodeToString(roles))
                } catch (e: Exception) {
                    logger.warn("Redis 역할 캐시 적재 실패: {}", e.message)
                }
            }
        }
        return roles.contains(adminRoleId)
    }

    /**
     * Redis 길드 및 멤버 역할 캐시 강제 무효화. (암호화 OAuth 토큰은 유지)
     */
    suspend fun invalidateGuildsCache(userId: String) = withContext(Dispatchers.IO) {
        val cacheKey = REDIS_CACHE_PREFIX + userId + ":guilds"
        try {
            jedis.del(cacheKey)
            var cursor = ScanParams.SCAN_POINTER_START
            val params = ScanParams().match("$REDIS_CACHE_PREFIX$userId:guild:*:roles").count(100)
            do {
                val res = jedis.scan(cursor, params)
                if (res.result.isNotEmpty()) {
                    jedis.del(*res.result.toTypedArray())
                }
                cursor = res.cursor
            } while (cursor != ScanParams.SCAN_POINTER_START)
            logger.info("Redis 길드/역할 캐시 무효화 완료: userId={}", userId)
        } catch (e: Exception) {
            logger.warn("Redis 길드/역할 캐시 삭제 실패: {}", e.message)
        }
    }

    /**
     * Discord API로부터 사용자가 소속된 길드 목록 및 HTTP 상태 코드를 조회함.
     */
    private suspend fun fetchGuildsFromDiscordWithStatus(accessToken: String): Pair<Int, List<DiscordGuildInfo>> = withContext(Dispatchers.IO) {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("$discordApiBaseUrl/users/@me/guilds"))
            .header("Authorization", "Bearer " + accessToken)
            .GET()
            .timeout(Duration.ofSeconds(8))
            .build()

        try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() in 200..299) {
                val array = json.parseToJsonElement(response.body()).jsonArray
                val guilds = array.map { element ->
                    val obj = element.jsonObject
                    val id = obj["id"]?.jsonPrimitive?.content ?: ""
                    val name = obj["name"]?.jsonPrimitive?.content ?: ""
                    val isOwner = obj["owner"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                    val perms = obj["permissions"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                    DiscordGuildInfo(
                        id = id,
                        name = name,
                        isOwner = isOwner,
                        permissions = perms,
                        roles = emptyList()
                    )
                }
                response.statusCode() to guilds
            } else {
                logger.error("Discord 길드 목록 조회 실패: status={}, body={}", response.statusCode(), response.body())
                response.statusCode() to emptyList()
            }
        } catch (e: Exception) {
            logger.error("Discord 길드 목록 요청 예외 발생", e)
            0 to emptyList()
        }
    }

    /**
     * 특정 길드에서 사용자가 보유한 역할(Role IDs) 조회.
     */
    suspend fun fetchMemberRolesForGuild(guildId: String, accessToken: String): List<String> =
        fetchMemberRolesForGuildWithStatus(guildId, accessToken).second

    private suspend fun fetchMemberRolesForGuildWithStatus(guildId: String, accessToken: String): Pair<Int, List<String>> = withContext(Dispatchers.IO) {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("$discordApiBaseUrl/users/@me/guilds/$guildId/member"))
            .header("Authorization", "Bearer " + accessToken)
            .GET()
            .timeout(Duration.ofSeconds(5))
            .build()

        try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() in 200..299) {
                val obj = json.parseToJsonElement(response.body()).jsonObject
                val roles = obj["roles"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
                response.statusCode() to roles
            } else {
                response.statusCode() to emptyList()
            }
        } catch (e: Exception) {
            logger.warn("Discord 길드 멤버 역할 조회 실패: guildId={}, error={}", guildId, e.message)
            0 to emptyList()
        }
    }

    private suspend fun fetchMemberRolesViaBotWithStatus(guildId: String, userId: String): Pair<Int, List<String>> = withContext(Dispatchers.IO) {
        val base = discordApiBaseUrl.trimEnd('/')
        val url = if (base.endsWith("/v10")) "$base/guilds/$guildId/members/$userId" else "$base/v10/guilds/$guildId/members/$userId"
        val request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Authorization", "Bot $botToken")
            .GET()
            .timeout(Duration.ofSeconds(5))
            .build()

        try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() in 200..299) {
                val obj = json.parseToJsonElement(response.body()).jsonObject
                val roles = obj["roles"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
                response.statusCode() to roles
            } else {
                response.statusCode() to emptyList()
            }
        } catch (e: Exception) {
            logger.warn("Discord Bot 멤버 역할 조회 실패: guildId={}, userId={}, error={}", guildId, userId, e.message)
            0 to emptyList()
        }
    }
}
