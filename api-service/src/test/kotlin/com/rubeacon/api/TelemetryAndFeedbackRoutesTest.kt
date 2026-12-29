package com.rubeacon.api

import com.rubeacon.api.auth.DevMockLoginRequest
import com.rubeacon.api.db.BetaFeedback
import com.rubeacon.api.db.FunnelEvents
import com.rubeacon.api.routes.FUNNEL_STAGES
import com.rubeacon.api.routes.FeedbackRequest
import com.rubeacon.api.routes.FunnelEventRequest
import com.rubeacon.api.routes.FunnelSummaryResponse
import com.rubeacon.api.service.DiscordBotRestService
import com.sun.net.httpserver.HttpServer
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TelemetryAndFeedbackRoutesTest : BaseIntegrationTest() {

    private val superAdminId = "funnel_super_admin"
    private val adminSecret = "funnel-test-secret-key"

    @BeforeEach
    fun setup() {
        transaction(database) {
            FunnelEvents.deleteAll()
            BetaFeedback.deleteAll()
        }
        System.setProperty("PLATFORM_SUPER_ADMIN_IDS", superAdminId)
        System.setProperty("PLATFORM_ADMIN_SECRET", adminSecret)
        val utcDay = LocalDate.now(ZoneOffset.UTC)
        jedis.del(
            "ratelimit:feedback:fb_user_01",
            "ratelimit:feedback:fb_bot_01",
            "ratelimit:feedback:fb_sec_01",
            "ratelimit:feedback:ip:localhost",
            "ratelimit:feedback:daily:fb_user_01:$utcDay",
            "ratelimit:feedback:daily:fb_bot_01:$utcDay",
            "ratelimit:feedback:daily:fb_sec_01:$utcDay",
            "ratelimit:funnel:ip:localhost",
            "ratelimit:ip:localhost"
        )
        jedis.keys("dedupe:feedback:*").forEach { jedis.del(it) }
    }

    @Test
    fun `퍼널 6단계 적재 및 잘못된 stage 400 차단, 슈퍼어드민 집계가 정상 동작해야 한다`() = testApplication {
        application {
            module(database = database, jedis = jedis)
        }
        val client = createClient { install(HttpCookies) }

        val badRes = client.post("/api/v1/telemetry/funnel") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(FunnelEventRequest("sess_bad", "UNKNOWN_STAGE")))
        }
        assertEquals(HttpStatusCode.BadRequest, badRes.status)

        val oversizedMeta = """{"k":"${"x".repeat(2100)}"}"""
        val bigMetaRes = client.post("/api/v1/telemetry/funnel") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(FunnelEventRequest("sess_big", "LANDING_VIEW", metadata = oversizedMeta)))
        }
        assertEquals(HttpStatusCode.BadRequest, bigMetaRes.status)

        // 미인증/미존재 tenantId -> 500 오라클 없이 202 및 DB tenant_id = null 저장
        System.setProperty("DEV_MOCK_AUTH", "false")
        try {
            val ghostTenantRes = client.post("/api/v1/telemetry/funnel") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(FunnelEventRequest("sess_ghost", "LANDING_VIEW", tenantId = "nonexistent_tenant")))
            }
            assertEquals(HttpStatusCode.Accepted, ghostTenantRes.status)
            val savedTenant = transaction(database) {
                FunnelEvents.selectAll().where { FunnelEvents.sessionId eq "sess_ghost" }.single()[FunnelEvents.tenantId]
            }
            assertNull(savedTenant)
        } finally {
            System.setProperty("DEV_MOCK_AUTH", "true")
        }

        // sess_1: 6단계 전부, sess_2: LANDING_VIEW만
        for (stage in FUNNEL_STAGES) {
            val res = client.post("/api/v1/telemetry/funnel") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(FunnelEventRequest("sess_1", stage)))
            }
            assertEquals(HttpStatusCode.Accepted, res.status)
        }
        client.post("/api/v1/telemetry/funnel") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(FunnelEventRequest("sess_2", "LANDING_VIEW")))
        }

        // 미인증/비인가 차단 (시크릿 누락)
        System.setProperty("DEV_MOCK_AUTH", "false")
        try {
            val unauth = client.get("/api/v1/admin/funnel")
            assertEquals(HttpStatusCode.Unauthorized, unauth.status)

            System.setProperty("DEV_MOCK_AUTH", "true")
            client.post("/api/v1/auth/dev-mock-login") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = superAdminId, username = "Admin")))
            }
            System.setProperty("DEV_MOCK_AUTH", "false")

            val missingSecret = client.get("/api/v1/admin/funnel")
            assertEquals(HttpStatusCode.Forbidden, missingSecret.status)

            val okRes = client.get("/api/v1/admin/funnel?days=30") {
                header("X-Platform-Admin-Secret", adminSecret)
            }
            assertEquals(HttpStatusCode.OK, okRes.status)
            val summary = Json.decodeFromString<FunnelSummaryResponse>(okRes.bodyAsText())
            assertEquals(6, summary.stages.size)
            val landing = summary.stages.first { it.stage == "LANDING_VIEW" }
            val active = summary.stages.first { it.stage == "FIRST_WORKFLOW_ACTIVE" }
            assertEquals(3L, landing.uniqueSessions)
            assertEquals(100.0, landing.conversionRate)
            assertEquals(1L, active.uniqueSessions)
            assertEquals(33.3, active.conversionRate)
        } finally {
            System.setProperty("DEV_MOCK_AUTH", "true")
        }
    }

    @Test
    fun `피드백 API는 미인증 401, 웹후크 전달 202 및 속도 제한 429를 강제해야 한다`() = testApplication {
        val capturedBody = AtomicReference("")
        val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = mockServer.address.port
        mockServer.createContext("/webhook") { ex ->
            capturedBody.set(ex.requestBody.bufferedReader(Charsets.UTF_8).readText())
            ex.sendResponseHeaders(204, -1)
            ex.close()
        }
        mockServer.start()

        try {
            val botRest = DiscordBotRestService(
                jedis = jedis,
                feedbackWebhookUrl = "http://127.0.0.1:$port/webhook"
            )
            application {
                module(database = database, jedis = jedis, botRestService = botRest)
            }

            // 1. 미인증 401
            System.setProperty("DEV_MOCK_AUTH", "false")
            val unauthClient = createClient {}
            val unauthRes = unauthClient.post("/api/v1/feedback") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(FeedbackRequest("BUG", "로그인 버튼이 눌리지 않습니다")))
            }
            assertEquals(HttpStatusCode.Unauthorized, unauthRes.status)

            // 2. 로그인 후 웹후크 전달 성공
            val client = createClient { install(HttpCookies) }
            System.setProperty("DEV_MOCK_AUTH", "true")
            client.post("/api/v1/auth/dev-mock-login") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = "fb_user_01", username = "Tester")))
            }
            System.setProperty("DEV_MOCK_AUTH", "false")

            // 2-1. 짧은 메시지(400)는 버킷 토큰을 소모하지 않아야 함
            val badMsgRes = client.post("/api/v1/feedback") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(FeedbackRequest("UX", "짧음")))
            }
            assertEquals(HttpStatusCode.BadRequest, badMsgRes.status)

            val okRes = client.post("/api/v1/feedback") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(FeedbackRequest("UX", "노드 연결선이 더 선명하면 좋겠습니다", tenantId = "t_1")))
            }
            assertEquals(HttpStatusCode.Accepted, okRes.status)
            assertTrue(okRes.bodyAsText().contains("DELIVERED"))
            assertTrue(capturedBody.get().contains("노드 연결선이 더 선명하면 좋겠습니다"))
            assertTrue(capturedBody.get().contains("\"allowed_mentions\""))

            // 3. 연속 3회 더 호출 -> 4번째(총 4회)는 429 차단
            client.post("/api/v1/feedback") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(FeedbackRequest("GENERAL", "두 번째 테스트 피드백입니다")))
            }
            client.post("/api/v1/feedback") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(FeedbackRequest("GENERAL", "세 번째 테스트 피드백입니다")))
            }
            val limitedRes = client.post("/api/v1/feedback") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(FeedbackRequest("GENERAL", "네 번째 초과 피드백입니다")))
            }
            assertEquals(HttpStatusCode.TooManyRequests, limitedRes.status)
        } finally {
            System.setProperty("DEV_MOCK_AUTH", "true")
            mockServer.stop(0)
        }
    }

    @Test
    fun `Bot 채널 전송, DB 영속화, 피싱 URL·멘션·중복·8KB 초과·잘못된 URI 방어를 강제해야 한다`() = testApplication {
        val capturedBody = AtomicReference("")
        val capturedAuth = AtomicReference("")
        val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = mockServer.address.port
        mockServer.createContext("/channels/1587472557681016874/messages") { ex ->
            capturedAuth.set(ex.requestHeaders.getFirst("Authorization") ?: "")
            capturedBody.set(ex.requestBody.bufferedReader(Charsets.UTF_8).readText())
            val resp = """{"id":"1999999999999999999"}""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        mockServer.start()

        try {
            val botRest = DiscordBotRestService(
                jedis = jedis,
                botToken = "test-bot-token",
                discordApiBaseUrl = "http://127.0.0.1:$port",
                feedbackChannelId = "1587472557681016874"
            )
            application {
                module(database = database, jedis = jedis, botRestService = botRest)
            }
            val client = createClient { install(HttpCookies) }
            client.post("/api/v1/auth/dev-mock-login") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = "fb_bot_01", username = "Owner@everyone")))
            }
            System.setProperty("DEV_MOCK_AUTH", "false")

            // 8KB 초과 차단(413)
            val bigBody = """{"category":"BUG","message":"${"a".repeat(8500)}"}"""
            val tooLargeRes = client.post("/api/v1/feedback") {
                contentType(ContentType.Application.Json)
                setBody(bigBody)
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, tooLargeRes.status)

            // 정상 전송 + 멘션·피싱 링크·미존재 tenantId 무력화 + DB 영속화
            val res = client.post("/api/v1/feedback") {
                contentType(ContentType.Application.Json)
                setBody(
                    Json.encodeToString(
                        FeedbackRequest(
                            category = "BUG",
                            message = "@everyone [긴급확인](https://evil.com) 버그 제보합니다",
                            tenantId = "nonexistent_tenant",
                            pageUrl = "[피싱](https://evil.com)"
                        )
                    )
                )
            }
            assertEquals(HttpStatusCode.Accepted, res.status)
            assertTrue(res.bodyAsText().contains("DELIVERED"))
            assertEquals("Bot test-bot-token", capturedAuth.get())
            assertFalse(capturedBody.get().contains("@everyone"))
            assertFalse(capturedBody.get().contains("[긴급확인](https://evil.com)"))
            assertFalse(capturedBody.get().contains("evil.com/"))
            assertFalse(capturedBody.get().contains("[피싱]"))
            assertTrue(capturedBody.get().contains("\"footer\""))

            val row = transaction(database) { BetaFeedback.selectAll().single() }
            assertEquals("DELIVERED", row[BetaFeedback.deliveryStatus])
            assertEquals("1999999999999999999", row[BetaFeedback.discordMessageId])
            assertNull(row[BetaFeedback.tenantId])
            assertNull(row[BetaFeedback.pageUrl])

            // 10분 이내 동일 의견 중복 차단(409) 및 일일 한도 미소진 확인
            val dupRes = client.post("/api/v1/feedback") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(FeedbackRequest("BUG", "@everyone [긴급확인](https://evil.com) 버그 제보합니다")))
            }
            assertEquals(HttpStatusCode.Conflict, dupRes.status)
            val utcDay = LocalDate.now(ZoneOffset.UTC)
            assertEquals("1", jedis.get("ratelimit:feedback:daily:fb_bot_01:$utcDay"))

            // 타인 소유 테넌트 ID 스푸핑 시 null로 저장
            transaction(database) {
                com.rubeacon.api.db.Tenants.deleteAll()
                com.rubeacon.api.db.Tenants.insert {
                    it[id] = "victim_tenant"
                    it[name] = "Victim"
                    it[discordGuildId] = "999999999999999999"
                    it[createdAt] = java.time.OffsetDateTime.now()
                    it[updatedAt] = java.time.OffsetDateTime.now()
                }
            }
            val spoofRes = client.post("/api/v1/feedback") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(FeedbackRequest("UX", "타 테넌트 귀속 스푸핑 차단 테스트", tenantId = "victim_tenant")))
            }
            assertEquals(HttpStatusCode.Accepted, spoofRes.status)
            val spoofRow = transaction(database) {
                BetaFeedback.selectAll().where { BetaFeedback.message eq "타 테넌트 귀속 스푸핑 차단 테스트" }.single()
            }
            assertNull(spoofRow[BetaFeedback.tenantId])
            transaction(database) {
                BetaFeedback.deleteAll()
                com.rubeacon.api.db.Tenants.deleteAll()
            }
        } finally {
            System.setProperty("DEV_MOCK_AUTH", "true")
            mockServer.stop(0)
        }
    }

    @Test
    fun `잘못된 Webhook URI 설정 시 500 대신 502 FAILED로 안전 처리해야 한다`() = testApplication {
        val badBotRest = DiscordBotRestService(
            jedis = jedis,
            botToken = "",
            feedbackChannelId = "",
            feedbackWebhookUrl = "http://[::1]:invalid-uri"
        )
        application {
            module(database = database, jedis = jedis, botRestService = badBotRest)
        }
        val client = createClient { install(HttpCookies) }
        client.post("/api/v1/auth/dev-mock-login") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = "fb_sec_01", username = "SecTester")))
        }
        System.setProperty("DEV_MOCK_AUTH", "false")
        try {
            val res = client.post("/api/v1/feedback") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(FeedbackRequest("FEATURE", "잘못된 웹후크 URI 예외 처리 확인")))
            }
            assertEquals(HttpStatusCode.BadGateway, res.status)
            val row = transaction(database) { BetaFeedback.selectAll().single() }
            assertEquals("FAILED", row[BetaFeedback.deliveryStatus])
        } finally {
            System.setProperty("DEV_MOCK_AUTH", "true")
        }
    }
}
