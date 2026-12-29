package com.rubeacon.api

import com.rubeacon.api.auth.DevMockLoginRequest
import com.rubeacon.api.routes.FeedbackRequest
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.micrometer.prometheus.PrometheusConfig
import io.micrometer.prometheus.PrometheusMeterRegistry
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MetricsAndHealthRoutesTest : BaseIntegrationTest() {

    @Test
    fun `healthz 엔드포인트는 200 OK를 반환해야 한다`() = testApplication {
        application {
            module(database, jedis)
        }

        val response = client.get("/healthz")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("OK", response.bodyAsText())
    }

    @Test
    fun `HEAD healthz 요청도 AutoHeadResponse에 의해 200 OK를 반환해야 한다`() = testApplication {
        application {
            module(database, jedis)
        }

        val response = client.head("/healthz")
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `metrics 엔드포인트는 Prometheus 포맷 메트릭을 반환해야 한다`() = testApplication {
        application {
            module(database, jedis)
        }

        val response = client.get("/metrics")
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("jvm_memory_used_bytes") || body.contains("jvm_threads_live_threads") || body.contains("process_cpu_usage"))
    }

    @Test
    fun `exposeMetricsOnMainPort가 false이면 공개 포트 metrics는 404를 반환해야 한다`() = testApplication {
        application {
            module(
                database = database,
                jedis = jedis,
                exposeMetricsOnMainPort = false,
                startRedisCommandConsumer = false,
                startStaleReaper = false
            )
        }
        val response = client.get("/metrics")
        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    @Test
    fun `Content-Length 128KB 초과 일반 요청은 전역 인터셉터에서 413으로 차단되어야 한다`() = testApplication {
        application {
            module(
                database = database,
                jedis = jedis,
                startRedisCommandConsumer = false,
                startStaleReaper = false
            )
        }
        val response = client.post("/api/v1/telemetry/funnel") {
            header("Content-Type", "application/json")
            setBody("a".repeat(200_000))
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    @Test
    fun `HikariCP 풀 메트릭 및 커스텀 카운터·게이지가 metrics 엔드포인트에 노출되어야 한다`() = testApplication {
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val meteredDs = createDataSource(postgres.jdbcUrl, postgres.username, postgres.password, registry)
        val meteredDb = org.jetbrains.exposed.sql.Database.connect(meteredDs)
        try {
            application {
                module(
                    database = meteredDb,
                    jedis = jedis,
                    meterRegistry = registry,
                    ipRateLimitCapacity = 1L,
                    ipRateLimitRefillRate = 0.0,
                    startRedisCommandConsumer = false,
                    startStaleReaper = false
                )
            }
            val ip = "192.168.55.10"
            jedis.del("ratelimit:ip:$ip")
            client.get("/api/v1/auth/me") { header("X-Forwarded-For", ip) }
            val limited = client.get("/api/v1/auth/me") { header("X-Forwarded-For", ip) }
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)

            val metrics = client.get("/metrics").bodyAsText()
            assertTrue(metrics.contains("hikaricp_connections"), "HikariCP 메트릭이 노출되어야 합니다")
            assertTrue(metrics.contains("rubeacon_ws_active_sessions"), "WSS 활성 세션 게이지가 노출되어야 합니다")
            assertTrue(metrics.contains("rubeacon_dlq_entries"), "DLQ 게이지가 노출되어야 합니다")
            assertTrue(metrics.contains("rubeacon_rate_limit_rejected_total"), "레이트리밋 차단 카운터가 노출되어야 합니다")
        } finally {
            (meteredDs as? com.zaxxer.hikari.HikariDataSource)?.close()
        }
    }

    @Test
    fun `피드백 엔드포인트 429 차단 시 rubeacon_rate_limit_rejected_total 카운터가 증가해야 한다`() = testApplication {
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val userId = "metrics_fb_user_01"
        jedis.del("ratelimit:feedback:$userId")
        jedis.del("ratelimit:user:$userId")
        jedis.del("ratelimit:ip:localhost")
        application {
            module(
                database = database,
                jedis = jedis,
                meterRegistry = registry,
                startRedisCommandConsumer = false,
                startStaleReaper = false
            )
        }
        val client = createClient { install(HttpCookies) }
        System.setProperty("DEV_MOCK_AUTH", "true")
        client.post("/api/v1/auth/dev-mock-login") {
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(DevMockLoginRequest(discordUserId = userId, username = "MetricUser")))
        }
        System.setProperty("DEV_MOCK_AUTH", "false")
        try {
            repeat(3) {
                val res = client.post("/api/v1/feedback") {
                    contentType(ContentType.Application.Json)
                    setBody(Json.encodeToString(FeedbackRequest("GENERAL", "메트릭 카운터 검증 메시지 $it")))
                }
                assertEquals(HttpStatusCode.Accepted, res.status)
            }
            val limited = client.post("/api/v1/feedback") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(FeedbackRequest("GENERAL", "4번째 초과 검증 메시지입니다")))
            }
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)
            val count = registry.find("rubeacon_rate_limit_rejected_total").tag("layer", "http").counter()?.count() ?: 0.0
            assertTrue(count >= 1.0, "피드백 429 차단 시 http 레이트리밋 카운터가 증가해야 합니다 (actual=$count)")
        } finally {
            System.setProperty("DEV_MOCK_AUTH", "true")
        }
    }
}
