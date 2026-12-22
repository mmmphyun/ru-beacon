package com.rubeacon.api

import com.rubeacon.api.db.AuditLogs
import com.rubeacon.api.db.ChatRelayConfigs
import com.rubeacon.api.db.DiscordPanels
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.redis.RedisEventPublisher
import com.rubeacon.api.routes.ChatRelayConfigDto
import com.rubeacon.api.routes.PanelButtonDto
import com.rubeacon.api.routes.PublishPanelRequest
import com.rubeacon.api.routes.UpdateChatRelayRequest
import com.rubeacon.api.service.DiscordBotRestService
import com.rubeacon.api.service.DiscordChannelDto
import com.rubeacon.api.service.DiscordRoleDto
import com.rubeacon.common.redis.RedisNamespaces
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import redis.clients.jedis.JedisPooled
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PanelAndChatRoutesTest : BaseIntegrationTest() {

    private val tenantId = "tenant_panel_01"
    private val guildId = "guild_panel_01"

    @BeforeEach
    fun setup() {
        jedis.del("ratelimit:ip:localhost")
        transaction(database) {
            AuditLogs.deleteAll()
            DiscordPanels.deleteAll()
            ChatRelayConfigs.deleteAll()
            Tenants.deleteAll()
            Tenants.insert {
                it[id] = tenantId
                it[name] = "패널 테스트 서버"
                it[discordGuildId] = guildId
            }
        }
        jedis.del("rubeacon:discord:guild:$guildId:channels")
        jedis.del("rubeacon:discord:guild:$guildId:roles")
        jedis.del(RedisNamespaces.chatRelayConfigKey(tenantId))
        jedis.del(RedisNamespaces.STREAM_DISCORD_ACTIONS)
    }

    @Test
    fun `Discord 채널·역할 조회는 필터링 후 Redis 캐시로 2차 호출 시 HTTP 요청을 재발송하지 않아야 한다`() = testApplication {
        val channelCalls = AtomicInteger(0)
        val roleCalls = AtomicInteger(0)
        val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = mockServer.address.port

        mockServer.createContext("/api/v10/guilds/$guildId/channels") { ex ->
            channelCalls.incrementAndGet()
            val body = """[
                {"id":"ch_text","name":"일반","type":0},
                {"id":"ch_voice","name":"음성","type":2},
                {"id":"ch_news","name":"공지","type":5}
            ]""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        mockServer.createContext("/api/v10/guilds/$guildId/roles") { ex ->
            roleCalls.incrementAndGet()
            val body = """[
                {"id":"$guildId","name":"@everyone","color":0,"position":0},
                {"id":"r_mod","name":"운영진","color":3447003,"position":5},
                {"id":"r_admin","name":"관리자","color":15158332,"position":10}
            ]""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        mockServer.start()

        try {
            val botRest = DiscordBotRestService(
                jedis = jedis,
                botToken = "test-bot-token",
                discordApiBaseUrl = "http://127.0.0.1:$port/api/v10"
            )
            application {
                module(database = database, jedis = jedis, botRestService = botRest)
            }

            val ch1 = client.get("/api/v1/tenants/$tenantId/discord/channels")
            assertEquals(HttpStatusCode.OK, ch1.status)
            val channels = Json.decodeFromString<List<DiscordChannelDto>>(ch1.bodyAsText())
            assertEquals(2, channels.size) // 음성 채널(type=2) 제외

            val ch2 = client.get("/api/v1/tenants/$tenantId/discord/channels")
            assertEquals(HttpStatusCode.OK, ch2.status)
            assertEquals(1, channelCalls.get(), "2차 호출은 Redis 캐시에서 반환되어야 합니다")

            val r1 = client.get("/api/v1/tenants/$tenantId/discord/roles")
            assertEquals(HttpStatusCode.OK, r1.status)
            val roles = Json.decodeFromString<List<DiscordRoleDto>>(r1.bodyAsText())
            assertEquals(2, roles.size) // @everyone 제외
            assertEquals("r_admin", roles[0].id) // position 내림차순

            client.get("/api/v1/tenants/$tenantId/discord/roles")
            assertEquals(1, roleCalls.get(), "2차 역할 호출은 Redis 캐시에서 반환되어야 합니다")
        } finally {
            mockServer.stop(0)
        }
    }

    @Test
    fun `패널 게시는 DB 저장 및 stream_discord_actions 발행을 수행하고 잘못된 버튼 개수는 400으로 거부해야 한다`() = testApplication {
        application {
            module(database = database, jedis = jedis)
        }

        val invalidChannelRes = client.post("/api/v1/panels/publish") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(PublishPanelRequest(tenantId, "ch_invalid", "잘못된 채널", buttons = listOf(PanelButtonDto("b1", "버튼")))))
        }
        assertEquals(HttpStatusCode.BadRequest, invalidChannelRes.status)

        val badColorRes = client.post("/api/v1/panels/publish") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(PublishPanelRequest(tenantId, "123456789012345678", "색상 오류", embedColor = -1, buttons = listOf(PanelButtonDto("b1", "버튼")))))
        }
        assertEquals(HttpStatusCode.BadRequest, badColorRes.status)

        val badRes = client.post("/api/v1/panels/publish") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(PublishPanelRequest(tenantId, "123456789012345678", "빈 패널", buttons = emptyList())))
        }
        assertEquals(HttpStatusCode.BadRequest, badRes.status)

        val tooMany = (1..6).map { PanelButtonDto("btn_$it", "버튼 $it") }
        val overRes = client.post("/api/v1/panels/publish") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(PublishPanelRequest(tenantId, "123456789012345678", "과다 패널", buttons = tooMany)))
        }
        assertEquals(HttpStatusCode.BadRequest, overRes.status)

        val okRes = client.post("/api/v1/panels/publish") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(PublishPanelRequest(
                tenantId = tenantId,
                channelId = "123456789012345678",
                title = "일일 출석",
                description = "버튼을 눌러 출석하세요 @everyone",
                buttons = listOf(PanelButtonDto("attend_claim", "출석 체크"))
            )))
        }
        assertEquals(HttpStatusCode.Created, okRes.status)
        val panelId = Json.parseToJsonElement(okRes.bodyAsText()).jsonObject["panelId"]!!.jsonPrimitive.content

        val count = transaction(database) { DiscordPanels.selectAll().where { DiscordPanels.id eq panelId }.count() }
        assertEquals(1, count)

        val entries = jedis.xrange(RedisNamespaces.STREAM_DISCORD_ACTIONS, "-", "+")
        assertEquals(1, entries.size)
        val fields = entries[0].fields
        assertEquals("PUBLISH_PANEL", fields["action"])
        assertEquals(panelId, fields["panel_id"])
        assertEquals("일일 출석", fields["embed_title"])
        assertTrue(fields["embed_description"]!!.contains("@\u200Beveryone"))
        assertFalse(fields.containsKey("title"))
        assertFalse(fields.containsKey("content"))

        val actions = transaction(database) {
            AuditLogs.selectAll().where { AuditLogs.tenantId eq tenantId }.map { it[AuditLogs.action] }
        }
        assertTrue("PANEL_PUBLISH" in actions)
    }

    @Test
    fun `채팅 릴레이 설정 조회·저장 및 활성화 시 채널 ID 누락 400 검증이 동작해야 한다`() = testApplication {
        application {
            module(database = database, jedis = jedis)
        }

        val badRes = client.put("/api/v1/tenants/$tenantId/chat-relay") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(UpdateChatRelayRequest(enabled = true, discordChannelId = "")))
        }
        assertEquals(HttpStatusCode.BadRequest, badRes.status)

        val saveRes = client.put("/api/v1/tenants/$tenantId/chat-relay") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(UpdateChatRelayRequest(enabled = true, discordChannelId = "123456789012345678")))
        }
        assertEquals(HttpStatusCode.OK, saveRes.status)
        assertTrue(jedis.ttl(RedisNamespaces.chatRelayConfigKey(tenantId)) > 0)

        val getRes = client.get("/api/v1/tenants/$tenantId/chat-relay")
        assertEquals(HttpStatusCode.OK, getRes.status)
        val cfg = Json.decodeFromString<ChatRelayConfigDto>(getRes.bodyAsText())
        assertEquals(true, cfg.enabled)
        assertEquals("123456789012345678", cfg.discordChannelId)

        val actions = transaction(database) {
            AuditLogs.selectAll().where { AuditLogs.tenantId eq tenantId }.map { it[AuditLogs.action] }
        }
        assertTrue("CHAT_RELAY_UPDATE" in actions)
    }

    @Test
    fun `타 길드 채널 지정은 403으로 차단되고 Redis 발행 실패 시 503과 함께 패널 DB 행이 보상 롤백되어야 한다`() = testApplication {
        val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = mockServer.address.port
        mockServer.createContext("/api/v10/guilds/$guildId/channels") { ex ->
            val body = """[{"id":"123456789012345678","name":"허용-채널","type":0}]""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        mockServer.start()
        val brokenJedis = JedisPooled("127.0.0.1", 59999)
        try {
            val botRest = DiscordBotRestService(
                jedis = jedis,
                botToken = "test-bot-token",
                discordApiBaseUrl = "http://127.0.0.1:$port/api/v10"
            )
            application {
                module(
                    database = database,
                    jedis = jedis,
                    botRestService = botRest,
                    redisPublisher = RedisEventPublisher(brokenJedis),
                    startRedisCommandConsumer = false,
                    startStaleReaper = false
                )
            }

            // 1. 타 길드 채널 패널 게시 차단 (403 Forbidden)
            val crossPanelRes = client.post("/api/v1/panels/publish") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(PublishPanelRequest(
                    tenantId = tenantId,
                    channelId = "987654321098765432",
                    title = "교차 길드 시도",
                    buttons = listOf(PanelButtonDto("btn_1", "버튼"))
                )))
            }
            assertEquals(HttpStatusCode.Forbidden, crossPanelRes.status)

            // 2. 타 길드 채널 채팅 릴레이 저장 차단 (403 Forbidden)
            val crossRelayRes = client.put("/api/v1/tenants/$tenantId/chat-relay") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(UpdateChatRelayRequest(enabled = true, discordChannelId = "987654321098765432")))
            }
            assertEquals(HttpStatusCode.Forbidden, crossRelayRes.status)

            // 3. Redis 발행 실패 시 503 반환 및 DiscordPanels 고아 행 보상 삭제
            val failRes = client.post("/api/v1/panels/publish") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(PublishPanelRequest(
                    tenantId = tenantId,
                    channelId = "123456789012345678",
                    title = "롤백 테스트",
                    buttons = listOf(PanelButtonDto("btn_rb", "버튼"))
                )))
            }
            assertEquals(HttpStatusCode.ServiceUnavailable, failRes.status)
            val remaining = transaction(database) { DiscordPanels.selectAll().where { DiscordPanels.tenantId eq tenantId }.count() }
            assertEquals(0L, remaining)
            val auditActions = transaction(database) {
                AuditLogs.selectAll().where { AuditLogs.tenantId eq tenantId }.map { it[AuditLogs.action] }
            }
            assertTrue("PANEL_PUBLISH_ROLLBACK" in auditActions)
        } finally {
            runCatching { brokenJedis.close() }
            mockServer.stop(0)
        }
    }

    @Test
    fun `비개발 모드에서 봇 토큰 미설정 시 채널 검증은 BOT_UNAVAILABLE 503 Fail-Closed로 차단되어야 한다`() = testApplication {
        val ownerUser = "user_panel_bot_unavail"
        jedis.setex(
            "rubeacon:discord:user:$ownerUser:guilds",
            300,
            Json.encodeToString(listOf(com.rubeacon.api.auth.DiscordGuildInfo(id = guildId, name = "패널 서버", isOwner = true)))
        )
        val unconfiguredBot = DiscordBotRestService(jedis = jedis, botToken = "")
        application {
            module(
                database = database,
                jedis = jedis,
                botRestService = unconfiguredBot,
                startRedisCommandConsumer = false,
                startStaleReaper = false
            )
        }
        val client = createClient { install(io.ktor.client.plugins.cookies.HttpCookies) }
        System.setProperty("DEV_MOCK_AUTH", "true")
        client.post("/api/v1/auth/dev-mock-login") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(com.rubeacon.api.auth.DevMockLoginRequest(discordUserId = ownerUser, username = "Owner")))
        }
        System.setProperty("DEV_MOCK_AUTH", "false")
        try {
            val panelRes = client.post("/api/v1/panels/publish") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(PublishPanelRequest(
                    tenantId = tenantId,
                    channelId = "123456789012345678",
                    title = "봇 미설정 테스트",
                    buttons = listOf(PanelButtonDto("btn_1", "버튼"))
                )))
            }
            assertEquals(HttpStatusCode.ServiceUnavailable, panelRes.status)

            val relayRes = client.put("/api/v1/tenants/$tenantId/chat-relay") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(UpdateChatRelayRequest(enabled = true, discordChannelId = "123456789012345678")))
            }
            assertEquals(HttpStatusCode.ServiceUnavailable, relayRes.status)
        } finally {
            System.setProperty("DEV_MOCK_AUTH", "true")
        }
    }
}
