package com.rubeacon.api.routes

import com.rubeacon.api.auth.AuthConfig
import com.rubeacon.api.auth.DiscordOAuthService
import com.rubeacon.api.auth.resolveUserSession
import com.rubeacon.api.auth.withTenantAuth
import com.rubeacon.api.db.ChatRelayConfigs
import com.rubeacon.api.db.DiscordPanels
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.redis.RedisEventPublisher
import com.rubeacon.api.service.DiscordBotRestService
import com.rubeacon.common.serialization.RuBeaconJson
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import java.time.OffsetDateTime
import java.util.UUID

@Serializable
data class ChatRelayConfigDto(
    val tenantId: String,
    val enabled: Boolean,
    val discordChannelId: String? = null,
    val mcFormat: String = "[Discord] {author}: {message}",
    val discordFormat: String = "**[{author}]** {message}"
)

@Serializable
data class UpdateChatRelayRequest(
    val enabled: Boolean,
    val discordChannelId: String? = null,
    val mcFormat: String = "[Discord] {author}: {message}",
    val discordFormat: String = "**[{author}]** {message}"
)

@Serializable
data class PanelButtonDto(
    val customId: String,
    val label: String,
    val style: String = "PRIMARY"
)

@Serializable
data class PanelModalFieldDto(
    val customId: String,
    val label: String,
    val style: String = "SHORT",
    val required: Boolean = true
)

@Serializable
data class PanelModalSchemaDto(
    val customId: String,
    val title: String,
    val fields: List<PanelModalFieldDto>
)

@Serializable
data class PublishPanelRequest(
    val tenantId: String,
    val channelId: String,
    val title: String,
    val description: String = "",
    val embedColor: Int = 5793266,
    val buttons: List<PanelButtonDto>,
    val modalSchema: PanelModalSchemaDto? = null
)

@Serializable
data class DiscordPanelDto(
    val id: String,
    val tenantId: String,
    val channelId: String,
    val messageId: String?,
    val title: String,
    val description: String,
    val embedColor: Int,
    val buttons: List<PanelButtonDto>,
    val modalSchema: PanelModalSchemaDto?,
    val createdAt: String
)

private val panelLogger = LoggerFactory.getLogger("PanelAndChatRoute")

fun Route.panelAndChatRoutes(
    oauthService: DiscordOAuthService,
    botRestService: DiscordBotRestService,
    redisPublisher: RedisEventPublisher,
    jedis: JedisPooled
) {
    route("/api/v1/tenants") {
        withTenantAuth(oauthService, requireOwner = false) {
            get("/{id}/discord/channels") {
                val tenantId = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
                val guildId = transaction {
                    Tenants.selectAll().where { Tenants.id eq tenantId }.singleOrNull()?.get(Tenants.discordGuildId)
                } ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "존재하지 않는 테넌트입니다."))
                call.respond(HttpStatusCode.OK, botRestService.getGuildChannels(guildId))
            }

            get("/{id}/discord/roles") {
                val tenantId = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
                val guildId = transaction {
                    Tenants.selectAll().where { Tenants.id eq tenantId }.singleOrNull()?.get(Tenants.discordGuildId)
                } ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "존재하지 않는 테넌트입니다."))
                call.respond(HttpStatusCode.OK, botRestService.getGuildRoles(guildId))
            }

            get("/{id}/chat-relay") {
                val tenantId = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
                val cfg = transaction {
                    ChatRelayConfigs.selectAll().where { ChatRelayConfigs.tenantId eq tenantId }.singleOrNull()?.let {
                        ChatRelayConfigDto(
                            tenantId = tenantId,
                            enabled = it[ChatRelayConfigs.enabled],
                            discordChannelId = it[ChatRelayConfigs.discordChannelId],
                            mcFormat = it[ChatRelayConfigs.mcFormat],
                            discordFormat = it[ChatRelayConfigs.discordFormat]
                        )
                    }
                } ?: ChatRelayConfigDto(tenantId = tenantId, enabled = false)
                call.respond(HttpStatusCode.OK, cfg)
            }

            put("/{id}/chat-relay") {
                val tenantId = call.parameters["id"] ?: return@put call.respond(HttpStatusCode.BadRequest)
                val req = call.receive<UpdateChatRelayRequest>()
                if (req.enabled && req.discordChannelId.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "채팅 릴레이 활성화 시 discordChannelId는 필수입니다."))
                    return@put
                }

                val now = OffsetDateTime.now()
                val tenantExists = transaction {
                    Tenants.selectAll().where { Tenants.id eq tenantId }.count() > 0
                }
                if (!tenantExists) {
                    call.respond(HttpStatusCode.NotFound, mapOf("error" to "존재하지 않는 테넌트입니다."))
                    return@put
                }

                transaction {
                    val exists = ChatRelayConfigs.selectAll().where { ChatRelayConfigs.tenantId eq tenantId }.count() > 0
                    if (exists) {
                        ChatRelayConfigs.update({ ChatRelayConfigs.tenantId eq tenantId }) {
                            it[enabled] = req.enabled
                            it[discordChannelId] = req.discordChannelId
                            it[mcFormat] = req.mcFormat.take(128)
                            it[discordFormat] = req.discordFormat.take(128)
                            it[updatedAt] = now
                        }
                    } else {
                        ChatRelayConfigs.insert {
                            it[ChatRelayConfigs.tenantId] = tenantId
                            it[enabled] = req.enabled
                            it[discordChannelId] = req.discordChannelId
                            it[mcFormat] = req.mcFormat.take(128)
                            it[discordFormat] = req.discordFormat.take(128)
                            it[updatedAt] = now
                        }
                    }
                }

                val dto = ChatRelayConfigDto(
                    tenantId = tenantId,
                    enabled = req.enabled,
                    discordChannelId = req.discordChannelId,
                    mcFormat = req.mcFormat.take(128),
                    discordFormat = req.discordFormat.take(128)
                )
                runCatching {
                    jedis.setex("rubeacon:chat-relay:config:$tenantId", 300L, RuBeaconJson.default.encodeToString(dto))
                }.onFailure { e ->
                    panelLogger.warn("채팅 릴레이 Redis 캐시 갱신 실패: tenantId={}, error={}", tenantId, e.message)
                }
                call.respond(HttpStatusCode.OK, dto)
            }
        }
    }

    route("/api/v1/panels") {
        get {
            val tenantId = call.request.queryParameters["tenantId"]
                ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "tenantId is required"))

            val session = call.resolveUserSession()
            if (session == null && !AuthConfig.isDevMockAuth) {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "인증 세션이 필요합니다."))
                return@get
            }
            if (!AuthConfig.isDevMockAuth && session != null) {
                val tenantRow = transaction { Tenants.selectAll().where { Tenants.id eq tenantId }.singleOrNull() }
                    ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "존재하지 않는 테넌트입니다."))
                val guild = oauthService.getCachedUserGuilds(session.discordUserId).find { it.id == tenantRow[Tenants.discordGuildId] }
                val allowed = guild != null && (guild.isOwner || oauthService.hasTenantAdminRole(session.discordUserId, guild, tenantRow[Tenants.adminRoleId]))
                if (!allowed) {
                    call.respond(HttpStatusCode.Forbidden, mapOf("error" to "패널 목록을 조회할 권한이 없습니다."))
                    return@get
                }
            }

            val list = transaction {
                DiscordPanels.selectAll()
                    .where { DiscordPanels.tenantId eq tenantId }
                    .orderBy(DiscordPanels.createdAt, SortOrder.DESC)
                    .map { row ->
                        DiscordPanelDto(
                            id = row[DiscordPanels.id],
                            tenantId = row[DiscordPanels.tenantId],
                            channelId = row[DiscordPanels.channelId],
                            messageId = row[DiscordPanels.messageId],
                            title = row[DiscordPanels.title],
                            description = row[DiscordPanels.description],
                            embedColor = row[DiscordPanels.embedColor],
                            buttons = RuBeaconJson.default.decodeFromString(row[DiscordPanels.buttons]),
                            modalSchema = row[DiscordPanels.modalSchema]?.let { RuBeaconJson.default.decodeFromString(it) },
                            createdAt = row[DiscordPanels.createdAt].toString()
                        )
                    }
            }
            call.respond(HttpStatusCode.OK, list)
        }

        post("/publish") {
            val req = call.receive<PublishPanelRequest>()
            val session = call.resolveUserSession()
            if (session == null && !AuthConfig.isDevMockAuth) {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "인증 세션이 필요합니다."))
                return@post
            }
            if (req.channelId.isBlank() || req.title.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "channelId와 title은 필수입니다."))
                return@post
            }
            if (req.buttons.size !in 1..5) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "버튼은 1개 이상 5개 이하로 지정해야 합니다."))
                return@post
            }
            if (req.modalSchema != null && req.modalSchema.fields.size !in 1..5) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "모달 필드는 1개 이상 5개 이하로 지정해야 합니다."))
                return@post
            }

            val tenantRow = transaction { Tenants.selectAll().where { Tenants.id eq req.tenantId }.singleOrNull() }
                ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("error" to "존재하지 않는 테넌트입니다."))

            if (!AuthConfig.isDevMockAuth && session != null) {
                val guild = oauthService.getCachedUserGuilds(session.discordUserId).find { it.id == tenantRow[Tenants.discordGuildId] }
                val allowed = guild != null && (guild.isOwner || oauthService.hasTenantAdminRole(session.discordUserId, guild, tenantRow[Tenants.adminRoleId]))
                if (!allowed) {
                    call.respond(HttpStatusCode.Forbidden, mapOf("error" to "패널을 게시할 권한이 없습니다."))
                    return@post
                }
            }

            val panelId = "pnl_" + UUID.randomUUID().toString().replace("-", "").take(16)
            val buttonsJson = RuBeaconJson.default.encodeToString(req.buttons)
            val modalJson = req.modalSchema?.let { RuBeaconJson.default.encodeToString(it) }
            val now = OffsetDateTime.now()

            transaction {
                DiscordPanels.insert {
                    it[id] = panelId
                    it[tenantId] = req.tenantId
                    it[channelId] = req.channelId
                    it[title] = req.title.take(256)
                    it[description] = req.description
                    it[embedColor] = req.embedColor
                    it[buttons] = buttonsJson
                    it[modalSchema] = modalJson
                    it[createdAt] = now
                    it[updatedAt] = now
                }
            }

            // DB 트랜잭션 외부에서 Discord 액션 스트림 발행
            val actionFields = mutableMapOf(
                "action" to "PUBLISH_PANEL",
                "correlation_id" to "panel_$panelId",
                "node_id" to panelId,
                "panel_id" to panelId,
                "tenant_id" to req.tenantId,
                "channel_id" to req.channelId,
                "title" to req.title,
                "content" to req.description,
                "embed_title" to req.title,
                "embed_description" to req.description,
                "embed_color" to req.embedColor.toString(),
                "buttons_json" to buttonsJson
            )
            if (modalJson != null) {
                actionFields["modal_schema_json"] = modalJson
            }
            val streamEntryId = redisPublisher.publishDiscordAction(actionFields)

            call.respond(
                HttpStatusCode.Created,
                mapOf(
                    "panelId" to panelId,
                    "status" to "QUEUED",
                    "streamEntryId" to streamEntryId
                )
            )
        }
    }
}
