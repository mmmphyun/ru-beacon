package com.rubeacon.api

import com.rubeacon.api.auth.DevMockLoginRequest
import com.rubeacon.api.auth.DiscordGuildInfo
import com.rubeacon.api.auth.DiscordOAuthService
import com.rubeacon.api.auth.DiscordOAuthTokens
import com.rubeacon.api.auth.UserProfileDto
import com.rubeacon.api.auth.UserSession
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlin.test.assertFalse
import com.rubeacon.api.db.Admin2faPolicies
import com.rubeacon.api.db.MinecraftInstances
import com.rubeacon.api.db.MinecraftNetworks
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.routes.IssueInstanceTokenRequest
import com.rubeacon.api.routes.OnboardingRequest
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.post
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
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TenantAuthAndRbacTest : BaseIntegrationTest() {

    private val tenantA = "tenant_alpha"
    private val tenantB = "tenant_beta"
    private val guildA = "111111111111111111"
    private val guildB = "222222222222222222"
    private val adminRoleA = "role_admin_alpha"

    @BeforeEach
    fun setup() {
        System.setProperty("DEV_MOCK_AUTH", "false")
        transaction(database) {
            MinecraftInstances.deleteAll()
            Admin2faPolicies.deleteAll()
            MinecraftNetworks.deleteAll()
            Tenants.deleteAll()

            Tenants.insert {
                it[id] = tenantA
                it[name] = "알파 서버"
                it[discordGuildId] = guildA
                it[adminRoleId] = adminRoleA
            }

            Tenants.insert {
                it[id] = tenantB
                it[name] = "베타 서버"
                it[discordGuildId] = guildB
                it[adminRoleId] = null
            }

            MinecraftNetworks.insert {
                it[id] = "net_" + tenantA
                it[tenantId] = tenantA
                it[name] = "알파 기본 네트워크"
            }
        }
    }

    @Test
    fun `미인증 상태에서 테넌트 상세 조회 시 401 Unauthorized 반환되어야 한다`() = testApplication {
        application {
            module(database = database, jedis = jedis)
        }
        val client = createClient {}

        val res = client.get("/api/v1/tenants/" + tenantA)
        assertEquals(HttpStatusCode.Unauthorized, res.status)
    }

    @Test
    fun `일반 관리자는 상세 조회는 가능하나 인스턴스 토큰 발급 시 403 Forbidden 차단되어야 한다`() = testApplication {
        val oauthService = DiscordOAuthService(jedis)
        val testUserId = "user_admin_01"
        jedis.setex("rubeacon:discord:user:" + testUserId + ":guilds", 300, Json.encodeToString(listOf(
            DiscordGuildInfo(id = guildA, name = "알파 서버", isOwner = false, roles = listOf(adminRoleA))
        )))

        application {
            module(database = database, jedis = jedis, oauthService = oauthService)
        }

        val client = createClient {
            install(HttpCookies)
        }

        // 1. 개발 목 로그인으로 세션 획득
        System.setProperty("DEV_MOCK_AUTH", "true")
        val loginRes = client.post("/api/v1/auth/dev-mock-login") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = testUserId, username = "AdminUser")))
        }
        assertEquals(HttpStatusCode.OK, loginRes.status)
        System.setProperty("DEV_MOCK_AUTH", "false")

        // 2. 테넌트 A 조회 (관리자 역할 있으므로 성공)
        val getRes = client.get("/api/v1/tenants/" + tenantA)
        assertEquals(HttpStatusCode.OK, getRes.status)

        // 3. 인스턴스 토큰 발급 시도 (소유자가 아니므로 403 Forbidden)
        val tokenRes = client.post("/api/v1/instances/token") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(IssueInstanceTokenRequest(
                tenantId = tenantA,
                instanceId = "inst_backend_01",
                name = "생존 서버 1"
            )))
        }
        assertEquals(HttpStatusCode.Forbidden, tokenRes.status)
    }

    @Test
    fun `서버장은 인스턴스 토큰을 정상 발급받을 수 있어야 한다`() = testApplication {
        val oauthService = DiscordOAuthService(jedis)
        val ownerUserId = "user_owner_01"
        jedis.setex("rubeacon:discord:user:" + ownerUserId + ":guilds", 300, Json.encodeToString(listOf(
            DiscordGuildInfo(id = guildA, name = "알파 서버", isOwner = true, roles = emptyList())
        )))

        application {
            module(database = database, jedis = jedis, oauthService = oauthService)
        }

        val client = createClient {
            install(HttpCookies)
        }

        System.setProperty("DEV_MOCK_AUTH", "true")
        val loginRes = client.post("/api/v1/auth/dev-mock-login") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = ownerUserId, username = "OwnerUser")))
        }
        assertEquals(HttpStatusCode.OK, loginRes.status)
        System.setProperty("DEV_MOCK_AUTH", "false")

        val tokenRes = client.post("/api/v1/instances/token") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(IssueInstanceTokenRequest(
                tenantId = tenantA,
                instanceId = "inst_backend_01",
                name = "생존 서버 1"
            )))
        }
        assertEquals(HttpStatusCode.Created, tokenRes.status)
        val resJson = Json.parseToJsonElement(tokenRes.bodyAsText()).jsonObject
        assertTrue(resJson["token"]!!.jsonPrimitive.content.isNotBlank())
    }

    @Test
    fun `타 테넌트 접근 시 403 Forbidden 차단되어야 한다`() = testApplication {
        val oauthService = DiscordOAuthService(jedis)
        val userA = "user_only_alpha"
        jedis.setex("rubeacon:discord:user:" + userA + ":guilds", 300, Json.encodeToString(listOf(
            DiscordGuildInfo(id = guildA, name = "알파 서버", isOwner = true)
        )))

        application {
            module(database = database, jedis = jedis, oauthService = oauthService)
        }

        val client = createClient {
            install(HttpCookies)
        }

        System.setProperty("DEV_MOCK_AUTH", "true")
        client.post("/api/v1/auth/dev-mock-login") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = userA, username = "UserA")))
        }
        System.setProperty("DEV_MOCK_AUTH", "false")

        val res = client.get("/api/v1/tenants/" + tenantB)
        assertEquals(HttpStatusCode.Forbidden, res.status)
    }

    @Test
    fun `타 테넌트가 소유한 인스턴스 ID로 토큰 발급 시도 시 409 Conflict 발생해야 한다`() = testApplication {
        val oauthService = DiscordOAuthService(jedis)
        val ownerB = "user_owner_beta"
        jedis.setex("rubeacon:discord:user:$ownerB:guilds", 300, Json.encodeToString(listOf(
            DiscordGuildInfo(id = guildB, name = "베타 서버", isOwner = true)
        )))

        transaction(database) {
            MinecraftNetworks.insert {
                it[id] = "net_" + tenantB
                it[tenantId] = tenantB
                it[name] = "베타 기본 네트워크"
            }
            MinecraftInstances.insert {
                it[id] = "inst_owned_by_alpha"
                it[tenantId] = tenantA
                it[networkId] = "net_" + tenantA
                it[name] = "알파 서버 1"
                it[instanceType] = "BACKEND"
                it[tokenHash] = "hash_alpha"
                it[status] = "OFFLINE"
            }
        }

        application {
            module(database = database, jedis = jedis, oauthService = oauthService)
        }

        val client = createClient { install(HttpCookies) }
        System.setProperty("DEV_MOCK_AUTH", "true")
        client.post("/api/v1/auth/dev-mock-login") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = ownerB, username = "OwnerB")))
        }
        System.setProperty("DEV_MOCK_AUTH", "false")

        val res = client.post("/api/v1/instances/token") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(IssueInstanceTokenRequest(
                tenantId = tenantB,
                instanceId = "inst_owned_by_alpha",
                name = "하이재킹 시도"
            )))
        }
        assertEquals(HttpStatusCode.Conflict, res.status)
    }

    @Test
    fun `내 프로필 조회 시 소유한 길드 목록이 ownedGuilds에 매핑되어 반환되어야 한다`() = testApplication {
        val oauthService = DiscordOAuthService(jedis)
        val testUser = "user_owner_multi"
        val ownedGuild1 = DiscordGuildInfo(id = "guild_own_1", name = "내 마인크래프트 서버", isOwner = true)
        val joinedGuild2 = DiscordGuildInfo(id = "guild_join_2", name = "친구 디스코드 서버", isOwner = false)

        jedis.setex("rubeacon:discord:user:$testUser:guilds", 300, Json.encodeToString(listOf(
            ownedGuild1, joinedGuild2
        )))

        application {
            module(database = database, jedis = jedis, oauthService = oauthService)
        }

        val client = createClient { install(HttpCookies) }
        System.setProperty("DEV_MOCK_AUTH", "true")
        client.post("/api/v1/auth/dev-mock-login") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = testUser, username = "MultiOwner")))
        }
        System.setProperty("DEV_MOCK_AUTH", "false")

        val res = client.get("/api/v1/auth/me")
        assertEquals(HttpStatusCode.OK, res.status)

        val profile = Json.decodeFromString<UserProfileDto>(res.bodyAsText())
        assertEquals(1, profile.ownedGuilds.size)
        assertEquals("guild_own_1", profile.ownedGuilds[0].id)
        assertEquals("내 마인크래프트 서버", profile.ownedGuilds[0].name)
    }

    @Test
    fun `HMAC 서명이 위조된 세션 쿠키는 401 Unauthorized로 차단되어야 한다`() = testApplication {
        application {
            module(database = database, jedis = jedis, sessionSecret = "unit-test-hmac-secret")
        }

        val forgedJson = Json.encodeToString(UserSession(discordUserId = "forged_owner", username = "Attacker"))
        val forgedCookieValue = java.net.URLEncoder.encode(forgedJson, Charsets.UTF_8) + "/deadbeef"

        val res = client.get("/api/v1/tenants/$tenantA") {
            header(HttpHeaders.Cookie, "RU_BEACON_SESSION=$forgedCookieValue")
        }
        assertEquals(HttpStatusCode.Unauthorized, res.status)
    }

    @Test
    fun `길드 캐시 만료 후 암호화된 OAuth 토큰으로 자동 재조회하고 역할 기반 hasAdminRole이 정상 동작해야 한다`() = testApplication {
        val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = mockServer.address.port
        mockServer.createContext("/api/users/@me/guilds") { exchange ->
            val body = """[{"id":"$guildA","name":"알파 서버","owner":false,"permissions":"0"}]""".toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        mockServer.createContext("/api/users/@me/guilds/$guildA/member") { exchange ->
            val body = """{"roles":["$adminRoleA"]}""".toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        mockServer.start()

        try {
            val testUserId = "user_oauth_refresh_01"
            val secretToken = "oauth-plain-token-should-be-encrypted"
            val oauthService = DiscordOAuthService(
                jedis = jedis,
                sessionSecret = "unit-test-aes-secret",
                discordApiBaseUrl = "http://127.0.0.1:$port/api"
            )
            oauthService.storeOAuthTokens(testUserId, DiscordOAuthTokens(accessToken = secretToken))
            val rawStored = jedis.get("rubeacon:discord:user:$testUserId:oauth_token") ?: ""
            assertFalse(rawStored.contains(secretToken), "Redis에 저장된 OAuth 토큰은 평문이면 안 됩니다")

            jedis.del("rubeacon:discord:user:$testUserId:guilds")
            jedis.del("rubeacon:discord:user:$testUserId:guild:$guildA:roles")

            application {
                module(
                    database = database,
                    jedis = jedis,
                    sessionSecret = "unit-test-aes-secret",
                    oauthService = oauthService
                )
            }

            val client = createClient { install(HttpCookies) }
            System.setProperty("DEV_MOCK_AUTH", "true")
            client.post("/api/v1/auth/dev-mock-login") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = testUserId, username = "RefreshedAdmin")))
            }
            System.setProperty("DEV_MOCK_AUTH", "false")

            val meRes = client.get("/api/v1/auth/me")
            assertEquals(HttpStatusCode.OK, meRes.status)
            val profile = Json.decodeFromString<UserProfileDto>(meRes.bodyAsText())
            assertEquals(1, profile.tenants.size)
            assertTrue(profile.tenants[0].hasAdminRole, "멤버 역할 API를 통해 hasAdminRole이 true여야 합니다")

            val tenantRes = client.get("/api/v1/tenants/$tenantA")
            assertEquals(HttpStatusCode.OK, tenantRes.status)
        } finally {
            mockServer.stop(0)
        }
    }

    @Test
    fun `온보딩 덮어쓰기 탈취 시도는 403 Forbidden이고 타 테넌트 길드 중복은 409 Conflict로 차단되어야 한다`() = testApplication {
        val oauthService = DiscordOAuthService(jedis)
        val attackerUser = "user_attacker_guild"
        val attackerGuild = "333333333333333333"
        jedis.setex("rubeacon:discord:user:$attackerUser:guilds", 300, Json.encodeToString(listOf(
            DiscordGuildInfo(id = attackerGuild, name = "공격자 서버", isOwner = true),
            DiscordGuildInfo(id = guildB, name = "베타 서버", isOwner = true)
        )))

        application {
            module(database = database, jedis = jedis, oauthService = oauthService)
        }

        val client = createClient { install(HttpCookies) }
        System.setProperty("DEV_MOCK_AUTH", "true")
        client.post("/api/v1/auth/dev-mock-login") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = attackerUser, username = "Attacker")))
        }
        System.setProperty("DEV_MOCK_AUTH", "false")

        val hijackRes = client.post("/api/v1/tenants/onboarding") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(OnboardingRequest(
                tenantId = tenantA,
                name = "탈취 시도",
                discordGuildId = attackerGuild
            )))
        }
        assertEquals(HttpStatusCode.Forbidden, hijackRes.status)

        val unownedGuildRes = client.post("/api/v1/tenants/onboarding") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(OnboardingRequest(
                tenantId = "tenant_unowned_probe",
                name = "타인 길드 열거 시도",
                discordGuildId = guildA
            )))
        }
        assertEquals(HttpStatusCode.Forbidden, unownedGuildRes.status)

        val dupGuildRes = client.post("/api/v1/tenants/onboarding") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(OnboardingRequest(
                tenantId = "tenant_new_dup",
                name = "길드 중복",
                discordGuildId = guildB
            )))
        }
        assertEquals(HttpStatusCode.Conflict, dupGuildRes.status)

        val badModeRes = client.post("/api/v1/tenants/onboarding") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(OnboardingRequest(
                tenantId = "tenant_bad_mode",
                name = "잘못된 모드",
                discordGuildId = attackerGuild,
                policyMode = "INVALID"
            )))
        }
        assertEquals(HttpStatusCode.BadRequest, badModeRes.status)

        // 미인증 요청은 잘못된 본문보다 먼저 401을 반환해야 함 (H-02)
        val unauthClient = createClient {}
        val unauthRes = unauthClient.post("/api/v1/tenants/onboarding") {
            contentType(ContentType.Application.Json)
            setBody("""{"tenantId":"x"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauthRes.status)
    }

    @Test
    fun `무료 티어 인스턴스 2대 한도 초과 시 신규 발급은 409 INSTANCE_QUOTA_EXCEEDED이고 기존 재발급은 허용되어야 한다`() = testApplication {
        val oauthService = DiscordOAuthService(jedis)
        val ownerUser = "user_quota_owner"
        jedis.setex("rubeacon:discord:user:$ownerUser:guilds", 300, Json.encodeToString(listOf(
            DiscordGuildInfo(id = guildA, name = "알파 서버", isOwner = true)
        )))
        application {
            module(database = database, jedis = jedis, oauthService = oauthService)
        }
        val client = createClient { install(HttpCookies) }
        System.setProperty("DEV_MOCK_AUTH", "true")
        client.post("/api/v1/auth/dev-mock-login") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = ownerUser, username = "QuotaOwner")))
        }
        System.setProperty("DEV_MOCK_AUTH", "false")

        // 2대 신규 발급 성공
        repeat(2) { i ->
            val res = client.post("/api/v1/instances/token") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(IssueInstanceTokenRequest(tenantA, "inst_q_$i", "서버 $i")))
            }
            assertEquals(HttpStatusCode.Created, res.status)
        }

        // 3번째 신규 발급 차단
        val thirdRes = client.post("/api/v1/instances/token") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(IssueInstanceTokenRequest(tenantA, "inst_q_2", "서버 2")))
        }
        assertEquals(HttpStatusCode.Conflict, thirdRes.status)
        assertTrue(thirdRes.bodyAsText().contains("INSTANCE_QUOTA_EXCEEDED"))

        // 기존 인스턴스 토큰 재발급 허용
        val reissueRes = client.post("/api/v1/instances/token") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(IssueInstanceTokenRequest(tenantA, "inst_q_0", "서버 0 갱신")))
        }
        assertEquals(HttpStatusCode.Created, reissueRes.status)

        // 타 테넌트 네트워크 FK 참조 차단 (403 Forbidden)
        transaction(database) {
            MinecraftNetworks.insert {
                it[id] = "net_beta_secret"
                it[tenantId] = tenantB
                it[name] = "베타 네트워크"
            }
        }
        val crossNetRes = client.post("/api/v1/instances/token") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(IssueInstanceTokenRequest(tenantA, "inst_q_0", "교차 참조", networkId = "net_beta_secret")))
        }
        assertEquals(HttpStatusCode.Forbidden, crossNetRes.status)
    }

    @Test
    fun `빈 역할 목록도 단기 캐시되어 중복 외부 HTTP 호출을 막고 invalidateGuildsCache 시 함께 삭제되어야 한다`() = testApplication {
        val roleCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = mockServer.address.port
        mockServer.createContext("/api/users/@me/guilds") { ex ->
            val body = """[{"id":"$guildA","name":"알파 서버","owner":false,"permissions":"0"}]""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        mockServer.createContext("/api/users/@me/guilds/$guildA/member") { ex ->
            roleCalls.incrementAndGet()
            val body = """{"roles":[]}""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        mockServer.start()

        try {
            val testUserId = "user_empty_roles_01"
            val oauthService = DiscordOAuthService(
                jedis = jedis,
                sessionSecret = "unit-test-aes-secret",
                discordApiBaseUrl = "http://127.0.0.1:$port/api"
            )
            oauthService.storeOAuthTokens(testUserId, DiscordOAuthTokens(accessToken = "token-empty-roles"))
            oauthService.invalidateGuildsCache(testUserId)

            application {
                module(database = database, jedis = jedis, sessionSecret = "unit-test-aes-secret", oauthService = oauthService)
            }
            val client = createClient { install(HttpCookies) }
            System.setProperty("DEV_MOCK_AUTH", "true")
            client.post("/api/v1/auth/dev-mock-login") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = testUserId, username = "NoRoleUser")))
            }
            System.setProperty("DEV_MOCK_AUTH", "false")

            assertEquals(HttpStatusCode.OK, client.get("/api/v1/auth/me").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/auth/me").status)
            assertEquals(1, roleCalls.get(), "빈 역할 목록도 캐시되어 2차 /me에서 외부 HTTP가 재호출되지 않아야 합니다")

            oauthService.invalidateGuildsCache(testUserId)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/auth/me").status)
            assertEquals(2, roleCalls.get(), "invalidateGuildsCache 호출 후 역할 캐시도 삭제되어 재조회되어야 합니다")
        } finally {
            mockServer.stop(0)
        }
    }

    @Test
    fun `hasTenantAdminRole은 멤버 역할 API 401 응답 시 리프레시 토큰으로 갱신 후 재시도해야 한다`() = testApplication {
        val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = mockServer.address.port
        mockServer.createContext("/api/users/@me/guilds") { ex ->
            val body = """[{"id":"$guildA","name":"알파 서버","owner":false,"permissions":"0"}]""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        mockServer.createContext("/api/users/@me/guilds/$guildA/member") { ex ->
            val authHeader = ex.requestHeaders.getFirst("Authorization") ?: ""
            if (authHeader == "Bearer refreshed-member-token") {
                val body = """{"roles":["$adminRoleA"]}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                val body = """{"message":"401: Unauthorized"}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(401, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        mockServer.createContext("/api/oauth2/token") { ex ->
            val body = """{"access_token":"refreshed-member-token","refresh_token":"new-refresh","expires_in":3600}""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        mockServer.start()

        try {
            val testUserId = "user_member_refresh_01"
            val oauthService = DiscordOAuthService(
                jedis = jedis,
                sessionSecret = "unit-test-aes-secret",
                discordApiBaseUrl = "http://127.0.0.1:$port/api"
            )
            oauthService.storeOAuthTokens(
                testUserId,
                DiscordOAuthTokens(accessToken = "expired-member-token", refreshToken = "valid-refresh")
            )
            oauthService.invalidateGuildsCache(testUserId)

            application {
                module(database = database, jedis = jedis, sessionSecret = "unit-test-aes-secret", oauthService = oauthService)
            }
            val client = createClient { install(HttpCookies) }
            System.setProperty("DEV_MOCK_AUTH", "true")
            client.post("/api/v1/auth/dev-mock-login") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = testUserId, username = "MemberRefreshUser")))
            }
            System.setProperty("DEV_MOCK_AUTH", "false")

            val res = client.get("/api/v1/tenants/$tenantA")
            assertEquals(HttpStatusCode.OK, res.status)
        } finally {
            mockServer.stop(0)
        }
    }
}
