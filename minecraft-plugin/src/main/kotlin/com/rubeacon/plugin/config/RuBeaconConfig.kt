package com.rubeacon.plugin.config

import java.net.URI

/**
 * Ru-Beacon 플러그인의 중앙 WSS 서버 통신, 인증 및 로컬 명령 보안 설정.
 *
 * docs/specs/EVENT_CONTRACTS.md §9.2 규격을 준수함.
 */
data class RuBeaconConfig(
    val serverUrl: String = "ws://localhost:8080/ws/minecraft/v1",
    val apiBaseUrl: String = "",
    val tenantId: String = "tenant_default",
    val networkId: String = "net_default",
    val instanceId: String = "inst_default",
    val instanceToken: String = "token_default",
    val pingIntervalMs: Long = 30_000L,
    val reconnectInitialDelayMs: Long = 1_000L,
    val reconnectMaxDelayMs: Long = 60_000L,
    val commandAllowlist: List<String> = emptyList(),
    val commandExtraBlocklist: List<String> = emptyList(),
    val blockTargetSelectors: Boolean = true,
    val enabledEvents: Set<String> = DEFAULT_ENABLED_EVENTS,
    val trackedBlockTypes: Set<String> = emptySet(),
    val trackedEntityTypes: Set<String> = emptySet(),
    val enabled: Boolean = true
) {
    /**
     * `/rubeacon verify` REST 호출용 기본 URL을 해석·검증함.
     * `apiBaseUrl`이 비어 있으면 `serverUrl`의 스킴을 변환해 파생함.
     * 평문 `http://`는 루프백 호스트만 허용하고 userInfo/query/fragment를 거부함.
     */
    fun resolveVerifyBaseUrl(): String? {
        val raw = if (apiBaseUrl.isNotBlank()) {
            apiBaseUrl.trim()
        } else {
            val wsUri = runCatching { URI(serverUrl.trim()) }.getOrNull() ?: return null
            val httpScheme = when (wsUri.scheme?.lowercase()) {
                "wss" -> "https"
                "ws" -> "http"
                "https" -> "https"
                "http" -> "http"
                else -> return null
            }
            val host = wsUri.rawAuthority?.takeIf { it.isNotBlank() } ?: return null
            if (wsUri.rawUserInfo != null) return null
            "$httpScheme://$host"
        }

        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        if (scheme != "https" && !(scheme == "http" && host in LOOPBACK_HOSTS)) return null

        val portPart = if (uri.port != -1) ":${uri.port}" else ""
        val hostPart = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
        val cleanPath = uri.rawPath?.trimEnd('/').orEmpty()
        return "$scheme://$hostPart$portPart$cleanPath"
    }

    companion object {
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "[::1]")
        val DEFAULT_ENABLED_EVENTS: Set<String> = setOf(
            "minecraft.player.joined",
            "minecraft.player.left",
            "minecraft.player.level_up",
            "minecraft.player.advancement_done",
            "minecraft.player.death"
        )
    }
}
