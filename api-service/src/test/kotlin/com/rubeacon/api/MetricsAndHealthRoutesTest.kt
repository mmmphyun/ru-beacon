package com.rubeacon.api

import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.micrometer.prometheus.PrometheusConfig
import io.micrometer.prometheus.PrometheusMeterRegistry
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
}
