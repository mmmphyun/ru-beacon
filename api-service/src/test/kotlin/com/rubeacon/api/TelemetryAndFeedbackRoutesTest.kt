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
import io.ktor.http.content.ByteArrayContent
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import java.io.ByteArrayOutputStream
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

    private fun buildMultipartBody(boundary: String, parts: List<Triple<String, String?, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, fileMeta, bytes) in parts) {
            val header = buildString {
                append("--").append(boundary).append("\r\n")
                if (fileMeta != null) {
                    val (filename, mime) = fileMeta.split("|")
                    append("Content-Disposition: form-data; name=\"").append(name)
                        .append("\"; filename=\"").append(filename).append("\"\r\n")
                    append("Content-Type: ").append(mime).append("\r\n\r\n")
                } else {
                    append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n")
                    append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
                }
            }
            out.write(header.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.write("\r\n".toByteArray(Charsets.UTF_8))
        }
        out.write("--$boundary--\r\n".toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }

    @Test
    fun `멀티파트 PNG 첨부와 진단 스냅샷을 검증·전송하고 SVG·초과·중복·악성 진단을 차단해야 한다`() = testApplication {
        val capturedContentType = AtomicReference("")
        val capturedBytes = AtomicReference(ByteArray(0))
        val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = mockServer.address.port
        mockServer.createContext("/channels/1587472557681016874/messages") { ex ->
            capturedContentType.set(ex.requestHeaders.getFirst("Content-Type") ?: "")
            capturedBytes.set(ex.requestBody.readBytes())
            val resp = """{"id":"2000000000000000001"}""".toByteArray(Charsets.UTF_8)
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
                setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = "fb_sec_01", username = "HybridTester")))
            }
            System.setProperty("DEV_MOCK_AUTH", "false")
            val utcDay = LocalDate.now(ZoneOffset.UTC)
            val boundary = "TestFormBoundary123"
            val mpType = ContentType.parse("multipart/form-data; boundary=$boundary")

            // 1. SVG 위장 업로드 -> 400 및 쿼터 미소진
            val svgPayload = """{"category":"BUG","message":"SVG 위장 업로드 차단 검증입니다."}""".toByteArray(Charsets.UTF_8)
            val svgBytes = "<svg><script>alert(1)</script></svg>".toByteArray(Charsets.UTF_8)
            val svgRes = client.post("/api/v1/feedback") {
                setBody(
                    ByteArrayContent(
                        buildMultipartBody(boundary, listOf(Triple("payload", null, svgPayload), Triple("screenshot", "evil.png|image/png", svgBytes))),
                        mpType
                    )
                )
            }
            assertEquals(HttpStatusCode.BadRequest, svgRes.status)
            assertNull(jedis.get("ratelimit:feedback:daily:fb_sec_01:$utcDay"))

            // 2. 가짜 PNG(헤더 불일치) -> 400
            val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0x00, 0x00, 0x00)
            val fakeRes = client.post("/api/v1/feedback") {
                setBody(
                    ByteArrayContent(
                        buildMultipartBody(boundary, listOf(Triple("payload", null, svgPayload), Triple("screenshot", "fake.png|image/png", fakePng))),
                        mpType
                    )
                )
            }
            assertEquals(HttpStatusCode.BadRequest, fakeRes.status)

            // 3. 중복 screenshot 파트 2개 -> 400
            val validPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D)
            val dupPartRes = client.post("/api/v1/feedback") {
                setBody(
                    ByteArrayContent(
                        buildMultipartBody(
                            boundary,
                            listOf(
                                Triple("payload", null, svgPayload),
                                Triple("screenshot", "a.png|image/png", validPng),
                                Triple("screenshot", "b.png|image/png", validPng)
                            )
                        ),
                        mpType
                    )
                )
            }
            assertEquals(HttpStatusCode.BadRequest, dupPartRes.status)

            // 4. 2MiB 초과 이미지 -> 413 및 일일 한도 미소진
            val oversizedPng = validPng + ByteArray(2 * 1024 * 1024)
            val bigRes = client.post("/api/v1/feedback") {
                setBody(
                    ByteArrayContent(
                        buildMultipartBody(boundary, listOf(Triple("payload", null, svgPayload), Triple("screenshot", "big.png|image/png", oversizedPng))),
                        mpType
                    )
                )
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, bigRes.status)
            assertNull(jedis.get("ratelimit:feedback:daily:fb_sec_01:$utcDay"))

            // 4.5. 비정규 boundary(공백 포함) -> 400 및 filename="payload" 오매칭 차단
            val badBoundaryRes = client.post("/api/v1/feedback") {
                setBody(
                    ByteArrayContent(
                        buildMultipartBody("bad boundary", listOf(Triple("payload", null, svgPayload))),
                        ContentType.parse("multipart/form-data; boundary=\"bad boundary\"")
                    )
                )
            }
            assertEquals(HttpStatusCode.BadRequest, badBoundaryRes.status)

            val spoofDispBytes = buildString {
                append("--").append(boundary).append("\r\n")
                append("Content-Disposition: form-data; filename=\"payload\"; name=\"evil\"\r\n\r\n")
                append("{}\r\n")
                append("--").append(boundary).append("--\r\n")
            }.toByteArray(Charsets.UTF_8)
            val spoofDispRes = client.post("/api/v1/feedback") {
                setBody(ByteArrayContent(spoofDispBytes, mpType))
            }
            assertEquals(HttpStatusCode.BadRequest, spoofDispRes.status)

            // 5. 유효 PNG(내부에 --boundary 바이트 포함) + DISCORD_OPEN_MODAL 포함 오염 diagnostics -> 202 DELIVERED
            val pngWithBoundaryNoise = validPng + "--$boundary".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x01, 0x02)
            val okPayload = """
                {
                  "category": "UX",
                  "message": "캔버스 연결선이 어긋나는 현상 제보합니다.",
                  "diagnostics": {
                    "activeTab": "workflow",
                    "nodeCount": 5,
                    "edgeCount": 4,
                    "nodeTypeCounts": { "TRIGGER": 1, "DISCORD_SEND_EMBED": 2, "DISCORD_OPEN_MODAL": 1, "EVIL_TYPE": 99 },
                    "errorCount": -5,
                    "warningCount": 1,
                    "zoom": 0.903,
                    "viewport": "<script>1440x900</script>"
                  }
                }
            """.trimIndent().toByteArray(Charsets.UTF_8)
            val okRes = client.post("/api/v1/feedback") {
                setBody(
                    ByteArrayContent(
                        buildMultipartBody(boundary, listOf(Triple("payload", null, okPayload), Triple("screenshot", "../../crlf\r\n.png|image/svg+xml", pngWithBoundaryNoise))),
                        mpType
                    )
                )
            }
            assertEquals(HttpStatusCode.Accepted, okRes.status)
            assertTrue(okRes.bodyAsText().contains("DELIVERED"))
            assertTrue(capturedContentType.get().startsWith("multipart/form-data; boundary=RuBeaconBoundary"))
            val capturedText = capturedBytes.get().toString(Charsets.ISO_8859_1)
            assertTrue(capturedText.contains("attachment://screenshot.png"))
            assertTrue(capturedText.contains("filename=\"screenshot.png\""))
            assertTrue(capturedText.contains("Content-Type: image/png"))
            assertFalse(capturedText.contains("../../crlf"))
            assertFalse(capturedText.contains("EVIL_TYPE"))
            assertFalse(capturedText.contains("<script>"))
            assertTrue(capturedBytes.get().indexOfSlice(pngWithBoundaryNoise) >= 0)

            val saved = transaction(database) { BetaFeedback.selectAll().single() }
            val meta = saved[BetaFeedback.triageMetadata] ?: ""
            val metaObj = Json.parseToJsonElement(meta).jsonObject
            assertEquals(true, metaObj["hasScreenshot"]?.jsonPrimitive?.boolean)
            assertEquals("image/png", metaObj["screenshotMime"]?.jsonPrimitive?.content)
            val diagObj = metaObj["diagnostics"]!!.jsonObject
            val typeCounts = diagObj["nodeTypeCounts"]!!.jsonObject
            assertEquals(1, typeCounts["TRIGGER"]?.jsonPrimitive?.int)
            assertEquals(1, typeCounts["DISCORD_OPEN_MODAL"]?.jsonPrimitive?.int)
            assertFalse(meta.contains("EVIL_TYPE"))
            assertFalse(meta.contains("errorCount"))
            assertFalse(meta.contains("viewport"))
            assertFalse(meta.contains("iVBOR"))
        } finally {
            System.setProperty("DEV_MOCK_AUTH", "true")
            mockServer.stop(0)
        }
    }

    private fun ByteArray.indexOfSlice(needle: ByteArray): Int {
        outer@ for (i in 0..(size - needle.size)) {
            for (j in needle.indices) {
                if (this[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
