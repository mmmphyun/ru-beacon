package com.rubeacon.api

import com.rubeacon.api.auth.DevMockLoginRequest
import com.rubeacon.api.db.AccountLinks
import com.rubeacon.api.db.MinecraftInstances
import com.rubeacon.api.db.MinecraftNetworks
import com.rubeacon.api.db.Tenants
import com.rubeacon.api.db.Workflows
import com.rubeacon.api.routes.ApiResponse
import com.rubeacon.api.routes.LinkRequestDto
import com.rubeacon.api.routes.VerifyRequestDto
import com.rubeacon.api.service.InstanceAuthService
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.common.transport.TransportConstants
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AccountLinkRoutesTest : BaseIntegrationTest() {

    @BeforeEach
    fun clearData() {
        jedis.del("ratelimit:ip:localhost")
        jedis.del("ratelimit:account-verify:ip:localhost")
        jedis.del("ratelimit:account-link-req:user:dev_admin_01")
        transaction(database) {
            AccountLinks.deleteAll()
            MinecraftInstances.deleteAll()
            MinecraftNetworks.deleteAll()
            Workflows.deleteAll()
            Tenants.deleteAll()
        }
    }

    @Test
    fun `REST API를 통한 연동 요청 및 코드 인증이 성공해야 한다`() = testApplication {
        val tenantId = "tenant_rest_01"
        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "REST 테스트 테넌트"
                it[discordGuildId] = "555666777888999000"
                it[maxAccountLinksPerUser] = 2
            }
        }

        application {
            module(database = database, jedis = jedis)
        }

        val client = createClient {}

        val playerUuid = UUID.randomUUID().toString()

        // 1. POST /api/v1/accounts/link/request
        val reqBody = LinkRequestDto(
            tenantId = tenantId,
            discordUserId = "discord_12345",
            minecraftUuid = playerUuid,
            minecraftUsername = "Alex"
        )
        val reqResponse = client.post("/api/v1/accounts/link/request") {
            contentType(ContentType.Application.Json)
            setBody(RuBeaconJson.default.encodeToString(reqBody))
        }
        assertEquals(HttpStatusCode.OK, reqResponse.status)
        val linkRes = RuBeaconJson.default.decodeFromString<ApiResponse>(reqResponse.bodyAsText())
        assertTrue(linkRes.success)
        val code = linkRes.code
        assertNotNull(code)
        assertEquals(6, code.length)

        // 2. POST /api/v1/accounts/link/verify
        val verifyBody = VerifyRequestDto(
            tenantId = tenantId,
            minecraftUuid = playerUuid,
            code = code
        )
        val verifyResponse = client.post("/api/v1/accounts/link/verify") {
            contentType(ContentType.Application.Json)
            setBody(RuBeaconJson.default.encodeToString(verifyBody))
        }
        assertEquals(HttpStatusCode.OK, verifyResponse.status)
        val verifyRes = RuBeaconJson.default.decodeFromString<ApiResponse>(verifyResponse.bodyAsText())
        assertTrue(verifyRes.success)
    }

    @Test
    fun `이미 연동된 마인크래프트 계정을 타인이 요청할 경우 Conflict(409)를 반환해야 한다`() = testApplication {
        val tenantId = "tenant_rest_hijack"
        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "REST 탈취 방어 테넌트"
                it[discordGuildId] = "666777888999000111"
            }
        }

        application {
            module(database = database, jedis = jedis)
        }

        val client = createClient {}
        val playerUuid = UUID.randomUUID().toString()

        // 1. 유저 1 연동 및 인증 완료
        val req1 = LinkRequestDto(
            tenantId = tenantId,
            discordUserId = "discord_legit",
            minecraftUuid = playerUuid,
            minecraftUsername = "Steve"
        )
        val res1 = client.post("/api/v1/accounts/link/request") {
            contentType(ContentType.Application.Json)
            setBody(RuBeaconJson.default.encodeToString(req1))
        }
        val linkRes1 = RuBeaconJson.default.decodeFromString<ApiResponse>(res1.bodyAsText())
        client.post("/api/v1/accounts/link/verify") {
            contentType(ContentType.Application.Json)
            setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, playerUuid, linkRes1.code!!)))
        }

        // 2. 유저 2가 동일 playerUuid로 연동 요청 시 409 Conflict 발생 확인
        val req2 = LinkRequestDto(
            tenantId = tenantId,
            discordUserId = "discord_attacker",
            minecraftUuid = playerUuid,
            minecraftUsername = "Steve"
        )
        val res2 = client.post("/api/v1/accounts/link/request") {
            contentType(ContentType.Application.Json)
            setBody(RuBeaconJson.default.encodeToString(req2))
        }
        assertEquals(HttpStatusCode.Conflict, res2.status)
        val linkRes2 = RuBeaconJson.default.decodeFromString<ApiResponse>(res2.bodyAsText())
        kotlin.test.assertFalse(linkRes2.success)

        // 3. 본인(discord_legit)의 ACTIVE 계정 재요청 강등 시도 -> 409 Conflict 차단
        val selfDowngradeRes = client.post("/api/v1/accounts/link/request") {
            contentType(ContentType.Application.Json)
            setBody(RuBeaconJson.default.encodeToString(req1))
        }
        assertEquals(HttpStatusCode.Conflict, selfDowngradeRes.status)
    }

    @Test
    fun `verify 엔드포인트는 인증 가드(미인증 401, 타인 세션 403, 내부 시크릿·인스턴스 토큰 200)와 속도 제한(429)을 강제해야 한다`() = testApplication {
        val tenantId = "tenant_verify_guard"
        val networkId = "net_verify_guard"
        val instanceId = "inst_verify_guard"
        val rawInstanceToken = "inst-token-verify-guard"
        val internalSecret = "test-internal-service-secret"
        val authService = InstanceAuthService()

        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "Verify 가드 테넌트"
                it[discordGuildId] = "777666555444333222"
            }
            MinecraftNetworks.insert {
                it[id] = networkId
                it[this.tenantId] = tenantId
                it[name] = "기본 네트워크"
            }
            MinecraftInstances.insert {
                it[id] = instanceId
                it[this.networkId] = networkId
                it[this.tenantId] = tenantId
                it[instanceType] = "BACKEND"
                it[name] = "인스턴스 1"
                it[tokenHash] = authService.hashToken(rawInstanceToken)
                it[status] = "ONLINE"
            }
        }

        System.setProperty("INTERNAL_SERVICE_SECRET", internalSecret)
        application {
            module(database = database, jedis = jedis, authService = authService, ipRateLimitCapacity = 100L)
        }

        val client = createClient { install(HttpCookies) }
        val playerUuid1 = UUID.randomUUID().toString()
        val playerUuid2 = UUID.randomUUID().toString()

        // 1. 연동 코드 발급 (DEV_MOCK_AUTH=true)
        val req1 = LinkRequestDto(tenantId, "discord_owner_1", playerUuid1, "Steve")
        val code1 = RuBeaconJson.default.decodeFromString<ApiResponse>(
            client.post("/api/v1/accounts/link/request") {
                contentType(ContentType.Application.Json)
                setBody(RuBeaconJson.default.encodeToString(req1))
            }.bodyAsText()
        ).code!!

        val req2 = LinkRequestDto(tenantId, "discord_owner_2", playerUuid2, "Alex")
        val code2 = RuBeaconJson.default.decodeFromString<ApiResponse>(
            client.post("/api/v1/accounts/link/request") {
                contentType(ContentType.Application.Json)
                setBody(RuBeaconJson.default.encodeToString(req2))
            }.bodyAsText()
        ).code!!

        // 타인 세션 미리 발급
        client.post("/api/v1/auth/dev-mock-login") {
            contentType(ContentType.Application.Json)
            setBody(RuBeaconJson.default.encodeToString(DevMockLoginRequest(discordUserId = "discord_stranger", username = "Stranger")))
        }

        System.setProperty("DEV_MOCK_AUTH", "false")
        try {
            // 2. 세션/토큰/시크릿 없는 요청 -> 401
            val unauthClient = createClient {}
            val unauthRes = unauthClient.post("/api/v1/accounts/link/verify") {
                contentType(ContentType.Application.Json)
                setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, playerUuid1, code1)))
            }
            assertEquals(HttpStatusCode.Unauthorized, unauthRes.status)

            // 3. 타인 세션으로 검증 시도 -> 403
            val forbiddenRes = client.post("/api/v1/accounts/link/verify") {
                contentType(ContentType.Application.Json)
                setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, playerUuid1, code1)))
            }
            assertEquals(HttpStatusCode.Forbidden, forbiddenRes.status)

            // 4. 내부 서비스 시크릿으로 검증 -> 200
            val internalRes = unauthClient.post("/api/v1/accounts/link/verify") {
                contentType(ContentType.Application.Json)
                header("X-Internal-Service-Secret", internalSecret)
                setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, playerUuid1, code1)))
            }
            assertEquals(HttpStatusCode.OK, internalRes.status)

            // 5. 유효 인스턴스 토큰으로 검증 -> 200
            val instanceRes = unauthClient.post("/api/v1/accounts/link/verify") {
                contentType(ContentType.Application.Json)
                header(TransportConstants.HEADER_INSTANCE_ID, instanceId)
                header(TransportConstants.HEADER_INSTANCE_TOKEN, rawInstanceToken)
                setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, playerUuid2, code2)))
            }
            assertEquals(HttpStatusCode.OK, instanceRes.status)

            // 6. 동일 UUID에 대해 6회 연속 호출 -> 429 Too Many Requests
            val rateUuid = UUID.randomUUID().toString()
            jedis.del("ratelimit:account-verify:$tenantId:$rateUuid")
            jedis.del("ratelimit:account-verify:ip:localhost")
            var lastStatus = HttpStatusCode.OK
            repeat(6) {
                lastStatus = unauthClient.post("/api/v1/accounts/link/verify") {
                    contentType(ContentType.Application.Json)
                    header("X-Internal-Service-Secret", internalSecret)
                    setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, rateUuid, code = "BADCOD")))
                }.status
            }
            assertEquals(HttpStatusCode.TooManyRequests, lastStatus)

            // 7. 미인증 6회 스팸은 대상 UUID 버킷을 소모하지 않아야 함 (잠금 DoS 차단)
            System.setProperty("DEV_MOCK_AUTH", "true")
            val dosUuid = UUID.randomUUID().toString()
            val dosCode = RuBeaconJson.default.decodeFromString<ApiResponse>(
                client.post("/api/v1/accounts/link/request") {
                    contentType(ContentType.Application.Json)
                    setBody(RuBeaconJson.default.encodeToString(LinkRequestDto(tenantId, "discord_dos_victim", dosUuid, "Victim")))
                }.bodyAsText()
            ).code!!
            System.setProperty("DEV_MOCK_AUTH", "false")
            jedis.del("ratelimit:account-verify:ip:localhost")
            jedis.del("ratelimit:account-verify:$tenantId:$dosUuid")
            repeat(6) {
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    unauthClient.post("/api/v1/accounts/link/verify") {
                        contentType(ContentType.Application.Json)
                        setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, dosUuid, code = "BADCOD")))
                    }.status
                )
            }
            val legitimateRes = unauthClient.post("/api/v1/accounts/link/verify") {
                contentType(ContentType.Application.Json)
                header("X-Internal-Service-Secret", internalSecret)
                setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, dosUuid, code = dosCode)))
            }
            assertEquals(HttpStatusCode.OK, legitimateRes.status)

            // 8. Discord /verify code:<code> 경로 (minecraft_uuid = null, discord_user_id + code)
            System.setProperty("DEV_MOCK_AUTH", "true")
            val dcUuid = UUID.randomUUID().toString()
            val dcCode = RuBeaconJson.default.decodeFromString<ApiResponse>(
                client.post("/api/v1/accounts/link/request") {
                    contentType(ContentType.Application.Json)
                    setBody(RuBeaconJson.default.encodeToString(LinkRequestDto(tenantId, "discord_slash_user", dcUuid, "SlashPlayer")))
                }.bodyAsText()
            ).code!!
            // 타인 미만료 PENDING 덮어쓰기 차단 -> 409 Conflict
            assertEquals(
                HttpStatusCode.Conflict,
                client.post("/api/v1/accounts/link/request") {
                    contentType(ContentType.Application.Json)
                    setBody(RuBeaconJson.default.encodeToString(LinkRequestDto(tenantId, "discord_thief", dcUuid, "SlashPlayer")))
                }.status
            )
            // 미존재 테넌트 요청 -> 404 Not Found
            assertEquals(
                HttpStatusCode.NotFound,
                client.post("/api/v1/accounts/link/request") {
                    contentType(ContentType.Application.Json)
                    setBody(RuBeaconJson.default.encodeToString(LinkRequestDto("tenant_no_such", "discord_u", UUID.randomUUID().toString(), "Ghost")))
                }.status
            )
            System.setProperty("DEV_MOCK_AUTH", "false")
            val dcVerifyRes = unauthClient.post("/api/v1/accounts/link/verify") {
                contentType(ContentType.Application.Json)
                header("X-Internal-Service-Secret", internalSecret)
                setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, minecraftUuid = null, discordUserId = "discord_slash_user", code = dcCode)))
            }
            assertEquals(HttpStatusCode.OK, dcVerifyRes.status)
        } finally {
            System.clearProperty("INTERNAL_SERVICE_SECRET")
            System.setProperty("DEV_MOCK_AUTH", "true")
        }
    }

    @Test
    fun `내부 서비스 시크릿 프록시는 20rpm IP 버킷을 우회하고 다중 PENDING 순차 인증 쿼터 우회는 409로 차단되어야 한다`() = testApplication {
        val tenantId = "tenant_proxy_quota"
        val internalSecret = "test-proxy-internal-secret"
        transaction(database) {
            Tenants.insert {
                it[id] = tenantId
                it[name] = "프록시 쿼터 테넌트"
                it[discordGuildId] = "111111111111111111"
                it[maxAccountLinksPerUser] = 2
            }
        }
        System.setProperty("INTERNAL_SERVICE_SECRET", internalSecret)
        application {
            module(database = database, jedis = jedis, ipRateLimitCapacity = 100L, startRedisCommandConsumer = false, startStaleReaper = false)
        }
        val client = createClient {}

        try {
            // 1. 동일 IP에서 서로 다른 22개 UUID로 내부 시크릿 verify 호출 -> 429 없이 전부 404
            System.setProperty("DEV_MOCK_AUTH", "false")
            repeat(22) {
                val res = client.post("/api/v1/accounts/link/verify") {
                    contentType(ContentType.Application.Json)
                    header("X-Internal-Service-Secret", internalSecret)
                    setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, UUID.randomUUID().toString(), code = "ABCDEF")))
                }
                assertEquals(HttpStatusCode.NotFound, res.status)
            }

            // 2. 다중 PENDING 3건 발급 후 순차 인증 -> 3번째는 409 Conflict 차단
            System.setProperty("DEV_MOCK_AUTH", "true")
            val invalidNameRes = client.post("/api/v1/accounts/link/request") {
                contentType(ContentType.Application.Json)
                setBody(RuBeaconJson.default.encodeToString(LinkRequestDto(tenantId, "discord_bad_name", UUID.randomUUID().toString(), "a".repeat(33))))
            }
            assertEquals(HttpStatusCode.BadRequest, invalidNameRes.status)

            val uuidsAndCodes = (1..3).map { i ->
                val u = UUID.randomUUID().toString()
                val res = client.post("/api/v1/accounts/link/request") {
                    contentType(ContentType.Application.Json)
                    setBody(RuBeaconJson.default.encodeToString(LinkRequestDto(tenantId, "discord_multi_pending", u, "Player$i")))
                }
                assertEquals(HttpStatusCode.OK, res.status)
                u to RuBeaconJson.default.decodeFromString<ApiResponse>(res.bodyAsText()).code!!
            }
            System.setProperty("DEV_MOCK_AUTH", "false")
            val v1 = client.post("/api/v1/accounts/link/verify") {
                contentType(ContentType.Application.Json)
                header("X-Internal-Service-Secret", internalSecret)
                setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, uuidsAndCodes[0].first, uuidsAndCodes[0].second)))
            }
            val v2 = client.post("/api/v1/accounts/link/verify") {
                contentType(ContentType.Application.Json)
                header("X-Internal-Service-Secret", internalSecret)
                setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, uuidsAndCodes[1].first, uuidsAndCodes[1].second)))
            }
            val v3 = client.post("/api/v1/accounts/link/verify") {
                contentType(ContentType.Application.Json)
                header("X-Internal-Service-Secret", internalSecret)
                setBody(RuBeaconJson.default.encodeToString(VerifyRequestDto(tenantId, uuidsAndCodes[2].first, uuidsAndCodes[2].second)))
            }
            assertEquals(HttpStatusCode.OK, v1.status)
            assertEquals(HttpStatusCode.OK, v2.status)
            assertEquals(HttpStatusCode.Conflict, v3.status)
        } finally {
            System.clearProperty("INTERNAL_SERVICE_SECRET")
            System.setProperty("DEV_MOCK_AUTH", "true")
        }
    }
}
