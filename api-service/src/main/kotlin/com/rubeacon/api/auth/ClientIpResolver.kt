package com.rubeacon.api.auth

import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import java.net.InetAddress

/**
 * 신뢰 프록시(루프백, RFC 1918 클러스터 내부, TRUSTED_PROXY_CIDRS)에서 전달된 경우에만
 * CF-Connecting-IP / X-Forwarded-For 헤더를 신뢰하는 클라이언트 IP 추출기 (C-05).
 */
object ClientIpResolver {
    private data class CidrBlock(val addressBytes: ByteArray, val prefixLength: Int) {
        fun matches(candidate: ByteArray): Boolean {
            if (candidate.size != addressBytes.size) return false
            val fullBytes = prefixLength / 8
            for (i in 0 until fullBytes) {
                if (candidate[i] != addressBytes[i]) return false
            }
            val remainingBits = prefixLength % 8
            if (remainingBits > 0) {
                val mask = (0xFF shl (8 - remainingBits)) and 0xFF
                if ((candidate[fullBytes].toInt() and mask) != (addressBytes[fullBytes].toInt() and mask)) {
                    return false
                }
            }
            return true
        }
    }

    private val defaultTrustedCidrs: List<CidrBlock> = listOfNotNull(
        parseCidr("127.0.0.0/8"),
        parseCidr("::1/128"),
        parseCidr("10.0.0.0/8"),
        parseCidr("172.16.0.0/12"),
        parseCidr("192.168.0.0/16")
    )

    private fun parseCidr(raw: String): CidrBlock? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split("/")
        val addrStr = parts[0].trim()
        val addr = parseLiteralIp(addrStr) ?: return null
        val maxBits = addr.size * 8
        val prefix = if (parts.size == 2) {
            parts[1].toIntOrNull()?.takeIf { it in 0..maxBits } ?: return null
        } else {
            maxBits
        }
        return CidrBlock(addr, prefix)
    }

    private fun parseLiteralIp(raw: String): ByteArray? {
        val clean = raw.trim().removePrefix("[").removeSuffix("]")
        if (clean.isEmpty()) return null
        val isIpv4 = clean.all { it.isDigit() || it == '.' } && clean.count { it == '.' } == 3
        val isIpv6 = clean.contains(':') && clean.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        if (!isIpv4 && !isIpv6) return null
        return runCatching { InetAddress.getByName(clean).address }.getOrNull()
    }

    fun isTrustedProxy(remoteHost: String, extraCidrsRaw: String? = System.getenv("TRUSTED_PROXY_CIDRS")): Boolean {
        val clean = remoteHost.trim().removePrefix("[").removeSuffix("]")
        if (clean.equals("localhost", ignoreCase = true)) return true
        val bytes = parseLiteralIp(clean) ?: return false
        if (defaultTrustedCidrs.any { it.matches(bytes) }) return true
        if (!extraCidrsRaw.isNullOrBlank()) {
            val extra = extraCidrsRaw.split(",").mapNotNull { parseCidr(it) }
            if (extra.any { it.matches(bytes) }) return true
        }
        return false
    }

    fun resolveFromHeaders(
        remoteHost: String,
        cfConnectingIp: String?,
        xForwardedFor: String?,
        extraCidrsRaw: String? = System.getenv("TRUSTED_PROXY_CIDRS")
    ): String {
        val origin = remoteHost.trim().ifBlank { "unknown" }
        if (!isTrustedProxy(origin, extraCidrsRaw)) {
            return origin.take(64)
        }
        val cfCandidate = cfConnectingIp?.trim()?.takeIf { it.isNotEmpty() && parseLiteralIp(it) != null }
        if (cfCandidate != null) {
            return cfCandidate.take(64)
        }
        val xffIps = xForwardedFor
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && parseLiteralIp(it) != null }
            .orEmpty()
        if (xffIps.isNotEmpty()) {
            // 오른쪽부터 순회하여 가장 오른쪽 비신뢰 IP를 선택해 좌측 스푸핑 주입을 차단함
            val rightmostUntrusted = xffIps.lastOrNull { !isTrustedProxy(it, extraCidrsRaw) }
            return (rightmostUntrusted ?: xffIps.first()).take(64)
        }
        return origin.take(64)
    }

    fun resolve(call: ApplicationCall): String = resolveFromHeaders(
        remoteHost = call.request.origin.remoteHost,
        cfConnectingIp = call.request.headers["CF-Connecting-IP"],
        xForwardedFor = call.request.headers["X-Forwarded-For"]
    )
}
