package com.rubeacon.bot

import com.rubeacon.common.serialization.RuBeaconJson
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import javax.sql.DataSource

@Serializable
data class BotChatRelayConfig(
    val tenantId: String,
    val enabled: Boolean,
    val discordChannelId: String? = null,
    val mcFormat: String = "[Discord] {author}: {message}",
    val discordFormat: String = "**[{author}]** {message}"
)

@Serializable
data class BotPanelButton(
    val customId: String,
    val label: String,
    val style: String = "PRIMARY"
)

@Serializable
data class BotModalField(
    val customId: String,
    val label: String,
    val style: String = "SHORT",
    val required: Boolean = true
)

@Serializable
data class BotModalSchema(
    val customId: String,
    val title: String,
    val fields: List<BotModalField>
)

fun createBotReadDataSource(
    url: String,
    user: String,
    pass: String,
    maxPoolSize: Int = System.getenv("DB_POOL_MAX_SIZE")?.toIntOrNull() ?: 2
): DataSource {
    val config = HikariConfig().apply {
        jdbcUrl = url
        username = user
        password = pass
        driverClassName = "org.postgresql.Driver"
        maximumPoolSize = maxPoolSize.coerceAtLeast(1)
        minimumIdle = 1
        isReadOnly = true
        connectionTimeout = 3_000L
    }
    return HikariDataSource(config)
}

/**
 * bot-service 전용 경량 PostgreSQL 읽기 전용 저장소 (Flyway 미실행, 순수 JDBC PreparedStatement).
 */
class BotReadRepository(private val dataSource: DataSource) {
    private val log = LoggerFactory.getLogger(BotReadRepository::class.java)

    suspend fun findTenantIdByGuildId(guildId: String): String? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT id FROM tenants WHERE discord_guild_id = ?").use { ps ->
                ps.setString(1, guildId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }
    }

    suspend fun findGuildIdByTenantId(tenantId: String): String? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT discord_guild_id FROM tenants WHERE id = ?").use { ps ->
                ps.setString(1, tenantId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }
    }

    suspend fun findChatRelayConfig(tenantId: String): BotChatRelayConfig? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            val sql = "SELECT enabled, discord_channel_id, mc_format, discord_format FROM chat_relay_configs WHERE tenant_id = ?"
            conn.prepareStatement(sql).use { ps ->
                ps.setString(1, tenantId)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) return@withContext null
                    BotChatRelayConfig(
                        tenantId = tenantId,
                        enabled = rs.getBoolean("enabled"),
                        discordChannelId = rs.getString("discord_channel_id"),
                        mcFormat = rs.getString("mc_format") ?: "[Discord] {author}: {message}",
                        discordFormat = rs.getString("discord_format") ?: "**[{author}]** {message}"
                    )
                }
            }
        }
    }

    suspend fun findModalSchemaByButton(
        tenantId: String,
        customId: String,
        messageId: String? = null
    ): BotModalSchema? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            val sql = """
                SELECT message_id, buttons::text, modal_schema::text
                FROM discord_panels
                WHERE tenant_id = ? AND modal_schema IS NOT NULL
                ORDER BY created_at DESC
                LIMIT 50
            """.trimIndent()
            conn.prepareStatement(sql).use { ps ->
                ps.setString(1, tenantId)
                ps.executeQuery().use { rs ->
                    var fallback: BotModalSchema? = null
                    while (rs.next()) {
                        val rowMsgId = rs.getString(1)
                        val buttonsJson = rs.getString(2) ?: continue
                        val modalJson = rs.getString(3) ?: continue
                        val buttons = runCatching {
                            RuBeaconJson.default.decodeFromString<List<BotPanelButton>>(buttonsJson)
                        }.onFailure {
                            log.warn("discord_panels buttons 파싱 실패: tenant={}, error={}", tenantId, it.message)
                        }.getOrNull() ?: continue
                        if (buttons.none { it.customId == customId }) continue
                        val schema = runCatching {
                            RuBeaconJson.default.decodeFromString<BotModalSchema>(modalJson)
                        }.getOrNull() ?: continue
                        if (!messageId.isNullOrBlank() && rowMsgId == messageId) {
                            return@withContext schema
                        }
                        if (fallback == null) {
                            fallback = schema
                        }
                    }
                    fallback
                }
            }
        }
    }
}
