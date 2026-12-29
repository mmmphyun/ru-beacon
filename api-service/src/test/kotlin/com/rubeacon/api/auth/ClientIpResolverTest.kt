package com.rubeacon.api.auth

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClientIpResolverTest {

    @Test
    fun `신뢰되지 않은 공인 IP에서 전송한 CF-Connecting-IP와 X-Forwarded-For는 무시되어야 한다`() {
        val spoofed = ClientIpResolver.resolveFromHeaders(
            remoteHost = "2001:db8::77",
            cfConnectingIp = "173.245.48.1",
            xForwardedFor = "10.0.0.5, 2001:db8::77",
            extraCidrsRaw = null
        )
        assertEquals("2001:db8::77", spoofed)
        assertFalse(ClientIpResolver.isTrustedProxy("2001:db8::77", null))
    }

    @Test
    fun `신뢰 프록시 경유 시 CF-Connecting-IP 우선, 다음 X-Forwarded-For 가장 오른쪽 비신뢰 IP를 추출한다`() {
        assertTrue(ClientIpResolver.isTrustedProxy("10.42.0.5", null))
        assertEquals(
            "2001:db8::9",
            ClientIpResolver.resolveFromHeaders(
                remoteHost = "10.42.0.5",
                cfConnectingIp = "2001:db8::9",
                xForwardedFor = "2001:db8::1, 10.42.0.5",
                extraCidrsRaw = null
            )
        )
        assertEquals(
            "2001:db8::1",
            ClientIpResolver.resolveFromHeaders(
                remoteHost = "127.0.0.1",
                cfConnectingIp = null,
                xForwardedFor = "2001:db8::1, 10.42.0.5",
                extraCidrsRaw = null
            )
        )
        assertEquals(
            "2001:db8::5",
            ClientIpResolver.resolveFromHeaders(
                remoteHost = "10.42.0.5",
                cfConnectingIp = null,
                xForwardedFor = "2001:db8::99, 2001:db8::5, 10.42.0.5",
                extraCidrsRaw = null
            )
        )
    }

    @Test
    fun `비정상 헤더 값은 무시하고 origin remoteHost로 폴백한다`() {
        assertEquals(
            "10.0.0.1",
            ClientIpResolver.resolveFromHeaders(
                remoteHost = "10.0.0.1",
                cfConnectingIp = "not-an-ip",
                xForwardedFor = null,
                extraCidrsRaw = null
            )
        )
    }
}
