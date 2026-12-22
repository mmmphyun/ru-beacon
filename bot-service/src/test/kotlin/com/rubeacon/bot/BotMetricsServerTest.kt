package com.rubeacon.bot

import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BotMetricsServerTest {

    @Test
    fun `healthz 와 metrics 엔드포인트가 정상 200과 커스텀 카운터를 노출해야 한다`() {
        val metrics = BotMetricsServer(port = 0)
        metrics.start()
        try {
            metrics.discord429Counter.increment()
            val client = HttpClient.newHttpClient()

            val health = client.send(
                HttpRequest.newBuilder().uri(URI.create("http://127.0.0.1:${metrics.boundPort}/healthz")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            )
            assertEquals(200, health.statusCode())
            assertEquals("OK", health.body())

            val scrape = client.send(
                HttpRequest.newBuilder().uri(URI.create("http://127.0.0.1:${metrics.boundPort}/metrics")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            )
            assertEquals(200, scrape.statusCode())
            assertTrue(scrape.body().contains("rubeacon_bot_discord_429_total 1.0"))
        } finally {
            metrics.stop()
        }
    }
}
