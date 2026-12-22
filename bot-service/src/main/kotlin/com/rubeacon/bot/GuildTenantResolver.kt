package com.rubeacon.bot

import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled

/**
 * guildId->tenantId, 채팅 릴레이 설정 및 버튼 모달 스키마 Redis 캐시 + DB 폴백 해석기.
 * 미등록 길드 및 미존재 설정은 센티넬("__NONE__")로 단기 네거티브 캐싱해 DB 부하를 차단함.
 */
class GuildTenantResolver(
    private val jedis: JedisPooled?,
    private val readRepository: BotReadRepository?
) {
    private val log = LoggerFactory.getLogger(GuildTenantResolver::class.java)

    companion object {
        private val SNOWFLAKE_REGEX = Regex("^\\d{17,20}$")
        private const val NONE_SENTINEL = "__NONE__"
        private const val HIT_TTL_SECONDS = 300L
        private const val MISS_TTL_SECONDS = 30L
        const val GUILD_TENANT_PREFIX = "rubeacon:guild-tenant:"
        const val PANEL_MODAL_PREFIX = "rubeacon:panel:modal:"

        fun guildTenantKey(guildId: String): String = "$GUILD_TENANT_PREFIX$guildId"
        fun panelModalKey(tenantId: String, customId: String): String = "$PANEL_MODAL_PREFIX$tenantId:$customId"
    }

    suspend fun resolveTenantId(guildId: String?): String? {
        if (guildId.isNullOrBlank() || !SNOWFLAKE_REGEX.matches(guildId)) return null
        val key = guildTenantKey(guildId)
        val cached = readCache(key)
        if (cached != null) return cached.takeUnless { it == NONE_SENTINEL }

        val found = runCatching { readRepository?.findTenantIdByGuildId(guildId) }
            .onFailure { log.warn("guildId->tenantId DB 조회 실패: guildId={}, error={}", guildId, it.message) }
            .getOrNull()
        if (found != null) {
            writeCache(key, found, HIT_TTL_SECONDS)
        } else if (readRepository != null) {
            writeCache(key, NONE_SENTINEL, MISS_TTL_SECONDS)
        }
        return found
    }

    suspend fun resolveGuildId(tenantId: String): String? {
        if (tenantId.isBlank()) return null
        val key = "rubeacon:tenant-guild:$tenantId"
        val cached = readCache(key)
        if (cached != null) return cached.takeUnless { it == NONE_SENTINEL }

        val found = runCatching { readRepository?.findGuildIdByTenantId(tenantId) }
            .onFailure { log.warn("tenantId->guildId DB 조회 실패: tenantId={}, error={}", tenantId, it.message) }
            .getOrNull()
        if (found != null) {
            writeCache(key, found, HIT_TTL_SECONDS)
        } else if (readRepository != null) {
            writeCache(key, NONE_SENTINEL, MISS_TTL_SECONDS)
        }
        return found
    }

    suspend fun resolveChatRelayConfig(tenantId: String): BotChatRelayConfig? {
        if (tenantId.isBlank()) return null
        val key = RedisNamespaces.chatRelayConfigKey(tenantId)
        val cached = readCache(key)
        if (cached != null) {
            if (cached == NONE_SENTINEL) return null
            val decoded = runCatching { RuBeaconJson.default.decodeFromString<BotChatRelayConfig>(cached) }.getOrNull()
            if (decoded != null) return decoded
        }

        val found = runCatching { readRepository?.findChatRelayConfig(tenantId) }
            .onFailure { log.warn("chat_relay_configs DB 조회 실패: tenantId={}, error={}", tenantId, it.message) }
            .getOrNull()
        if (found != null) {
            writeCache(key, RuBeaconJson.default.encodeToString(found), HIT_TTL_SECONDS)
        } else if (readRepository != null) {
            writeCache(key, NONE_SENTINEL, MISS_TTL_SECONDS)
        }
        return found
    }

    suspend fun resolveModalSchema(tenantId: String, customId: String, messageId: String? = null): BotModalSchema? {
        if (tenantId.isBlank() || customId.isBlank()) return null
        val key = panelModalKey(tenantId, customId)
        val cached = readCache(key)
        if (cached != null) {
            if (cached == NONE_SENTINEL) return null
            val decoded = runCatching { RuBeaconJson.default.decodeFromString<BotModalSchema>(cached) }.getOrNull()
            if (decoded != null) return decoded
        }

        val found = runCatching { readRepository?.findModalSchemaByButton(tenantId, customId, messageId) }
            .onFailure { log.warn("discord_panels 모달 DB 조회 실패: tenantId={}, customId={}, error={}", tenantId, customId, it.message) }
            .getOrNull()
        if (found != null) {
            writeCache(key, RuBeaconJson.default.encodeToString(found), HIT_TTL_SECONDS)
        } else if (readRepository != null) {
            writeCache(key, NONE_SENTINEL, MISS_TTL_SECONDS)
        }
        return found
    }

    private suspend fun readCache(key: String): String? {
        if (jedis == null) return null
        return withContext(Dispatchers.IO) {
            runCatching { jedis.get(key) }.getOrNull()
        }
    }

    private suspend fun writeCache(key: String, value: String, ttlSeconds: Long) {
        if (jedis == null) return
        withContext(Dispatchers.IO) {
            runCatching { jedis.setex(key, ttlSeconds, value) }
        }
    }
}
