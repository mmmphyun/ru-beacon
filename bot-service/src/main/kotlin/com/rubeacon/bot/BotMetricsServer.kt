package com.rubeacon.bot

import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics
import io.micrometer.core.instrument.binder.system.ProcessorMetrics
import io.micrometer.prometheus.PrometheusConfig
import io.micrometer.prometheus.PrometheusMeterRegistry
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress

/**
 * bot-service 전용 경량 HTTP 헬스체크(/healthz) 및 Prometheus 메트릭(/metrics) 서버.
 */
class BotMetricsServer(private val port: Int = 8082) {
    private val log = LoggerFactory.getLogger(BotMetricsServer::class.java)
    val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT).apply {
        ClassLoaderMetrics().bindTo(this)
        JvmMemoryMetrics().bindTo(this)
        JvmGcMetrics().bindTo(this)
        ProcessorMetrics().bindTo(this)
        JvmThreadMetrics().bindTo(this)
    }

    val discord429Counter: Counter = Counter.builder("rubeacon_bot_discord_429_total")
        .description("Discord HTTP 429 rate-limit responses").register(registry)
    val dlqCounter: Counter = Counter.builder("rubeacon_bot_dlq_total")
        .description("Actions routed to DLQ").register(registry)
    val throttledCounter: Counter = Counter.builder("rubeacon_bot_throttled_total")
        .description("Messages buffered by channel throttle").register(registry)
    val chatRelayCounter: Counter = Counter.builder("rubeacon_bot_chat_relay_total")
        .description("Relayed chat messages").register(registry)

    private var server: HttpServer? = null

    val boundPort: Int
        get() = server?.address?.port ?: port

    fun start() {
        val http = HttpServer.create(InetSocketAddress("0.0.0.0", port), 0)
        http.createContext("/healthz") { ex ->
            val bytes = "OK".toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        http.createContext("/metrics") { ex ->
            val bytes = registry.scrape().toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        http.start()
        server = http
        log.info("BotMetricsServer 기동 완료: port={}", boundPort)
    }

    fun stop() {
        server?.stop(0)
        server = null
    }
}
