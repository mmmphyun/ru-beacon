package com.rubeacon.api.routes

import com.rubeacon.api.auth.AuthConfig
import com.rubeacon.api.auth.DiscordOAuthService
import com.rubeacon.api.auth.VerifiedTenantAttributeKey
import com.rubeacon.api.auth.requireTenantAccess
import com.rubeacon.api.auth.resolveUserSession
import com.rubeacon.api.auth.withTenantAuth
import com.rubeacon.api.db.ChatRelayConfigs
import com.rubeacon.api.db.DiscordPanels
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.redis.RedisEventPublisher
import com.rubeacon.api.service.ChannelCheckResult
import com.rubeacon.api.service.DiscordBotRestService
import com.rubeacon.common.redis.RedisNamespaces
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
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
private val CHANNEL_SNOWFLAKE_REGEX = Regex("^\\d{17,20}$")
private val VALID_BUTTON_STYLES = setOf("PRIMARY", "SECONDARY", "SUCCESS", "DANGER")
private val VALID_MODAL_STYLES = setOf("SHORT", "PARAGRAPH")

private fun escapeDiscordMentions(text: String): String =
    text.replace("@everyone", "@\u200Beveryone")
        .replace("@here", "@\u200Bhere")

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
                val tenantRow = call.attributes.getOrNull(VerifiedTenantAttributeKey)
                    ?: newSuspendedTransaction(Dispatchers.IO) { Tenants.selectAll().where { Tenants.id eq tenantId }.singleOrNull() }
                    ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "존재하지 않는 테넌트입니다."))
                call.respond(HttpStatusCode.OK, botRestService.getGuildChannels(tenantRow[Tenants.discordGuildId]))
            }

            get("/{id}/discord/roles") {
                val tenantId = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
                val tenantRow = call.attributes.getOrNull(VerifiedTenantAttributeKey)
                    ?: newSuspendedTransaction(Dispatchers.IO) { Tenants.selectAll().where { Tenants.id eq tenantId }.singleOrNull() }
                    ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "존재하지 않는 테넌트입니다."))
                call.respond(HttpStatusCode.OK, botRestService.getGuildRoles(tenantRow[Tenants.discordGuildId]))
            }

            get("/{id}/chat-relay") {
                val tenantId = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
                val cfg = newSuspendedTransaction(Dispatchers.IO) {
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
                val req = call.receiveJsonBounded<UpdateChatRelayRequest>(8_192) ?: return@put
                if (req.enabled && req.discordChannelId.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "채팅 릴레이 활성화 시 discordChannelId는 필수입니다."))
                    return@put
                }

                val tenantRow = call.attributes.getOrNull(VerifiedTenantAttributeKey)
                    ?: newSuspendedTransaction(Dispatchers.IO) { Tenants.selectAll().where { Tenants.id eq tenantId }.singleOrNull() }
                    ?: return@put call.respond(HttpStatusCode.NotFound, mapOf("error" to "존재하지 않는 테넌트입니다."))

                val channelId = req.discordChannelId?.takeIf { it.isNotBlank() }
                if (channelId != null) {
                    if (!CHANNEL_SNOWFLAKE_REGEX.matches(channelId)) {
                        call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 Discord 채널 ID입니다."))
                        return@put
                    }
                    when (botRestService.isChannelInGuild(tenantRow[Tenants.discordGuildId], channelId, allowWhenBotUnconfigured = AuthConfig.isDevMockAuth)) {
                        ChannelCheckResult.NOT_IN_GUILD -> {
                            call.respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 서버에 속하지 않은 Discord 채널입니다."))
                            return@put
                        }
                        ChannelCheckResult.BOT_UNAVAILABLE -> {
                            call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "Discord 채널 검증을 수행할 수 없습니다."))
                            return@put
                        }
                        ChannelCheckResult.VALID -> Unit
                    }
                }

                val actorId = call.resolveUserSession()?.discordUserId ?: "dev_mock"
                val now = OffsetDateTime.now()
                val mcFmt = req.mcFormat.take(128)
                val discordFmt = req.discordFormat.take(128)

                newSuspendedTransaction(Dispatchers.IO) {
                    val exists = ChatRelayConfigs.selectAll().where { ChatRelayConfigs.tenantId eq tenantId }.count() > 0
                    if (exists) {
                        ChatRelayConfigs.update({ ChatRelayConfigs.tenantId eq tenantId }) {
                            it[enabled] = req.enabled
                            it[discordChannelId] = channelId
                            it[mcFormat] = mcFmt
                            it[discordFormat] = discordFmt
                            it[updatedAt] = now
                        }
                    } else {
                        ChatRelayConfigs.insert {
                            it[ChatRelayConfigs.tenantId] = tenantId
                            it[enabled] = req.enabled
                            it[discordChannelId] = channelId
                            it[mcFormat] = mcFmt
                            it[discordFormat] = discordFmt
                            it[updatedAt] = now
                        }
                    }
                    recordAuditLogInTx(
                        tenantId = tenantId,
                        actorId = actorId,
                        action = "CHAT_RELAY_UPDATE",
                        targetType = "CHAT_RELAY",
                        targetId = tenantId,
                        detailsJson = """{"enabled":${req.enabled}}"""
                    )
                }

                val dto = ChatRelayConfigDto(
                    tenantId = tenantId,
                    enabled = req.enabled,
                    discordChannelId = channelId,
                    mcFormat = mcFmt,
                    discordFormat = discordFmt
                )
                runCatching {
                    withContext(Dispatchers.IO) {
                        jedis.setex(RedisNamespaces.chatRelayConfigKey(tenantId), 300L, RuBeaconJson.default.encodeToString(dto))
                    }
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

            call.requireTenantAccess(tenantId, oauthService, requireOwner = false) ?: return@get

            val list = newSuspendedTransaction(Dispatchers.IO) {
                DiscordPanels.selectAll()
                    .where { DiscordPanels.tenantId eq tenantId }
                    .orderBy(DiscordPanels.createdAt, SortOrder.DESC)
                    .limit(100)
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
            val session = call.resolveUserSession()
            if (session == null && !AuthConfig.isDevMockAuth) {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "인증 세션이 필요합니다."))
                return@post
            }
            val req = call.receiveJsonBounded<PublishPanelRequest>(32_768) ?: return@post
            val tenantRow = call.requireTenantAccess(req.tenantId, oauthService, requireOwner = false) ?: return@post

            if (!CHANNEL_SNOWFLAKE_REGEX.matches(req.channelId)) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 Discord 채널 ID입니다."))
                return@post
            }
            if (req.title.isBlank() || req.title.length > 256) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "title은 1자 이상 256자 이하여야 합니다."))
                return@post
            }
            if (req.description.length > 4096) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "description은 4096자 이하여야 합니다."))
                return@post
            }
            if (req.embedColor !in 0..0xFFFFFF) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "embedColor는 0x000000-0xFFFFFF 범위여야 합니다."))
                return@post
            }
            if (req.buttons.size !in 1..5) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "버튼은 1개 이상 5개 이하로 지정해야 합니다."))
                return@post
            }
            val normalizedButtons = req.buttons.map { btn ->
                val style = btn.style.uppercase()
                if (btn.customId.isBlank() || btn.customId.length > 100 ||
                    btn.label.isBlank() || btn.label.length > 80 ||
                    style !in VALID_BUTTON_STYLES
                ) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 버튼 정의입니다."))
                    return@post
                }
                btn.copy(style = style)
            }
            val normalizedModal = req.modalSchema?.let { modal ->
                if (modal.customId.isBlank() || modal.customId.length > 100 ||
                    modal.title.isBlank() || modal.title.length > 45 ||
                    modal.fields.size !in 1..5
                ) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "모달 스키마 또는 필드 개수가 유효하지 않습니다."))
                    return@post
                }
                val normalizedFields = modal.fields.map { field ->
                    val style = field.style.uppercase()
                    if (field.customId.isBlank() || field.customId.length > 100 ||
                        field.label.isBlank() || field.label.length > 45 ||
                        style !in VALID_MODAL_STYLES
                    ) {
                        call.respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 모달 필드 정의입니다."))
                        return@post
                    }
                    field.copy(style = style)
                }
                modal.copy(fields = normalizedFields)
            }

            // DB 트랜잭션 외부에서 길드 채널 소유권 검증 (Fail-Closed)
            when (botRestService.isChannelInGuild(tenantRow[Tenants.discordGuildId], req.channelId, allowWhenBotUnconfigured = AuthConfig.isDevMockAuth)) {
                ChannelCheckResult.NOT_IN_GUILD -> {
                    call.respond(HttpStatusCode.Forbidden, mapOf("error" to "해당 서버에 속하지 않은 Discord 채널입니다."))
                    return@post
                }
                ChannelCheckResult.BOT_UNAVAILABLE -> {
                    call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "Discord 채널 검증을 수행할 수 없습니다."))
                    return@post
                }
                ChannelCheckResult.VALID -> Unit
            }

            val actorId = call.resolveUserSession()?.discordUserId ?: "dev_mock"
            val panelId = "pnl_" + UUID.randomUUID().toString().replace("-", "").take(16)
            val safeTitle = escapeDiscordMentions(req.title.trim()).take(256)
            val safeDescription = escapeDiscordMentions(req.description).take(4096)
            val buttonsJson = RuBeaconJson.default.encodeToString(normalizedButtons)
            val modalJson = normalizedModal?.let { RuBeaconJson.default.encodeToString(it) }
            val now = OffsetDateTime.now()

            val panelCreated = newSuspendedTransaction(Dispatchers.IO) {
                val count = DiscordPanels.selectAll().where { DiscordPanels.tenantId eq req.tenantId }.count()
                if (count >= 50L) {
                    return@newSuspendedTransaction false
                }
                DiscordPanels.insert {
                    it[id] = panelId
                    it[tenantId] = req.tenantId
                    it[channelId] = req.channelId
                    it[title] = safeTitle
                    it[description] = safeDescription
                    it[embedColor] = req.embedColor
                    it[buttons] = buttonsJson
                    it[modalSchema] = modalJson
                    it[createdAt] = now
                    it[updatedAt] = now
                }
                recordAuditLogInTx(
                    tenantId = req.tenantId,
                    actorId = actorId,
                    action = "PANEL_PUBLISH",
                    targetType = "DISCORD_PANEL",
                    targetId = panelId
                )
                true
            }
            if (!panelCreated) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to "테넌트당 패널 최대 생성 한도(50개)를 초과했습니다."))
                return@post
            }

            // DB 트랜잭션 외부에서 Discord 액션 스트림 발행 (실패 시 단방향 보상 롤백)
            val actionFields = mutableMapOf(
                "action" to "PUBLISH_PANEL",
                "correlation_id" to "panel_$panelId",
                "node_id" to panelId,
                "panel_id" to panelId,
                "tenant_id" to req.tenantId,
                "channel_id" to req.channelId,
                "embed_title" to safeTitle,
                "embed_description" to safeDescription,
                "embed_color" to req.embedColor.toString(),
                "buttons_json" to buttonsJson
            )
            if (modalJson != null) {
                actionFields["modal_schema_json"] = modalJson
            }
            val streamEntryId = try {
                redisPublisher.publishDiscordAction(actionFields)
            } catch (e: Exception) {
                panelLogger.error("패널 스트림 발행 실패로 DB 보상 롤백 실행: panelId={}, error={}", panelId, e.message)
                runCatching {
                    newSuspendedTransaction(Dispatchers.IO) {
                        DiscordPanels.deleteWhere { DiscordPanels.id eq panelId }
                        recordAuditLogInTx(
                            tenantId = req.tenantId,
                            actorId = actorId,
                            action = "PANEL_PUBLISH_ROLLBACK",
                            targetType = "DISCORD_PANEL",
                            targetId = panelId,
                            status = "FAILURE"
                        )
                    }
                }.onFailure { rbErr ->
                    panelLogger.error("패널 DB 보상 롤백 실패: panelId={}, error={}", panelId, rbErr.message)
                }
                call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "패널 게시 큐 발행에 실패했습니다."))
                return@post
            }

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
