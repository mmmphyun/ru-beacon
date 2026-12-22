package com.rubeacon.bot

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountLinkApiClientTest {

    @Test
    fun `내부 시크릿 헤더 전송, HTTP 상태 매핑 및 잘못된 코드 사전 차단 검증`() = runBlocking {
        val seenSecret = AtomicReference<String?>()
        val seenBody = AtomicReference<String?>()
        val nextStatus = AtomicReference(200)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/accounts/link/verify") { ex ->
            seenSecret.set(ex.requestHeaders.getFirst("X-Internal-Service-Secret"))
            seenBody.set(ex.requestBody.bufferedReader().readText())
            val bytes = """{"success":true}""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(nextStatus.get(), bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = AccountLinkApiClient("http://127.0.0.1:${server.address.port}", "test-internal-secret")

            // 잘못된 형식 -> HTTP 호출 없이 즉시 거절
            val bad = client.verify("t1", "111222333444555666", "bad!@#")
            assertEquals(VerifyLinkStatus.INVALID_CODE_FORMAT, bad.status)
            assertNull(seenSecret.get())

            // 200 성공
            assertEquals(VerifyLinkStatus.SUCCESS, client.verify("t1", "111222333444555666", "ABC123").status)
            assertEquals("test-internal-secret", seenSecret.get())
            assertTrue(seenBody.get()!!.contains("ABC123"))

            // 상태 코드 매핑
            nextStatus.set(400); assertEquals(VerifyLinkStatus.INVALID_CODE, client.verify("t1", "111222333444555666", "ABC123").status)
            nextStatus.set(404); assertEquals(VerifyLinkStatus.NOT_FOUND, client.verify("t1", "111222333444555666", "ABC123").status)
            nextStatus.set(409); assertEquals(VerifyLinkStatus.CONFLICT, client.verify("t1", "111222333444555666", "ABC123").status)
            nextStatus.set(410); assertEquals(VerifyLinkStatus.EXPIRED, client.verify("t1", "111222333444555666", "ABC123").status)
            nextStatus.set(429); assertEquals(VerifyLinkStatus.RATE_LIMITED, client.verify("t1", "111222333444555666", "ABC123").status)
            nextStatus.set(401); assertEquals(VerifyLinkStatus.UNAVAILABLE, client.verify("t1", "111222333444555666", "ABC123").status)
            nextStatus.set(500); assertEquals(VerifyLinkStatus.UNAVAILABLE, client.verify("t1", "111222333444555666", "ABC123").status)

            // 빈 시크릿 fail-fast
            val blankClient = AccountLinkApiClient("http://127.0.0.1:${server.address.port}", "")
            seenSecret.set(null)
            assertEquals(VerifyLinkStatus.UNAVAILABLE, blankClient.verify("t1", "111222333444555666", "ABC123").status)
            assertNull(seenSecret.get())
        } finally {
            server.stop(0)
        }
    }
}
