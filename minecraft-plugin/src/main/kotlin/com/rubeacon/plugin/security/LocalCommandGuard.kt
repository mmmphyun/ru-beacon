package com.rubeacon.plugin.security

import java.util.Locale

data class CommandGuardDecision(
    val allowed: Boolean,
    val normalizedCommand: String,
    val reason: String? = null
)

/**
 * WSS COMMAND_REQ 로컬 실행 전 정규화·불변 하드 차단·extra-blocklist·allowlist를 강제하는 보안 가드.
 *
 * `allowlist`가 비어 있으면 하드 차단 + extra-blocklist 외 명령을 허용하고,
 * 1개 이상 지정되면 Strict Allowlist 모드로 전환됨(하드 차단은 절대 우회 불가).
 */
class LocalCommandGuard(
    allowlist: List<String> = emptyList(),
    extraBlocklist: List<String> = emptyList(),
    private val blockTargetSelectors: Boolean = true
) {
    private val strictAllowlistMode: Boolean = allowlist.isNotEmpty()
    private val normalizedAllowlist: List<String> = allowlist.mapNotNull(::normalizeRule).distinct()
    private val normalizedExtraBlocklist: List<String> = extraBlocklist.mapNotNull(::normalizeRule).distinct()

    fun evaluate(command: String, args: List<String> = emptyList()): CommandGuardDecision {
        val raw = if (args.isEmpty()) command else "$command ${args.joinToString(" ")}"
        if (raw.length > MAX_COMMAND_LENGTH) {
            return CommandGuardDecision(false, "", "Command exceeds max length ($MAX_COMMAND_LENGTH)")
        }
        if (hasControlChars(raw)) {
            return CommandGuardDecision(false, "", "Command contains control characters")
        }

        val stripped = stripLeadingSlashesAndSpaces(raw)
        if (stripped.isBlank()) {
            return CommandGuardDecision(false, "", "Command is blank")
        }

        val tokens = stripped.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) {
            return CommandGuardDecision(false, "", "Command is blank")
        }

        val normalizedCommand = tokens.joinToString(" ")
        val lowerTokens = tokens.map { it.lowercase(Locale.ROOT) }
        val baseCmd = stripNamespace(lowerTokens[0])
        if (baseCmd.isBlank()) {
            return CommandGuardDecision(false, normalizedCommand, "Command name is blank")
        }
        val secondToken = lowerTokens.getOrNull(1)?.let(::stripNamespace)
        val firstPair = secondToken?.let { "$baseCmd $it" }

        // 1. 불변 하드 차단 (기본 명령 + 2-토큰 쌍)
        if (baseCmd in HARD_BLOCKED_COMMANDS) {
            return CommandGuardDecision(false, normalizedCommand, "Hard-blocked command: $baseCmd")
        }
        if (firstPair != null && firstPair in HARD_BLOCKED_PAIRS) {
            return CommandGuardDecision(false, normalizedCommand, "Hard-blocked command: $firstPair")
        }

        // 2. 타겟 셀렉터(@a/@e/@p/@r/@s/@n) 기본 차단 (H-06)
        if (blockTargetSelectors && tokens.any { SELECTOR_REGEX.matches(it) }) {
            return CommandGuardDecision(false, normalizedCommand, "Blocked target selector in command")
        }

        // 3. 체이닝 우회 차단 (예: "execute as ... run op", "foo run minecraft:stop")
        for (i in 0 until lowerTokens.size - 1) {
            if (stripNamespace(lowerTokens[i]) == "run") {
                val chainedBase = stripNamespace(lowerTokens[i + 1])
                val chainedSecond = lowerTokens.getOrNull(i + 2)?.let(::stripNamespace)
                val chainedPair = chainedSecond?.let { "$chainedBase $it" }
                if (chainedBase in HARD_BLOCKED_COMMANDS || (chainedPair != null && chainedPair in HARD_BLOCKED_PAIRS)) {
                    return CommandGuardDecision(false, normalizedCommand, "Hard-blocked chained command: $chainedBase")
                }
                if (matchesRule(chainedBase, chainedPair, normalizedExtraBlocklist)) {
                    return CommandGuardDecision(false, normalizedCommand, "Blocked chained command by extra-blocklist: $chainedBase")
                }
                if (strictAllowlistMode && !matchesRule(chainedBase, chainedPair, normalizedAllowlist)) {
                    return CommandGuardDecision(false, normalizedCommand, "Chained command not permitted by allowlist: $chainedBase")
                }
            }
        }

        // 3. 운영자 추가 차단 목록 검사
        if (matchesRule(baseCmd, firstPair, normalizedExtraBlocklist)) {
            return CommandGuardDecision(false, normalizedCommand, "Blocked by command-extra-blocklist: $baseCmd")
        }

        // 4. Strict Allowlist 검사 (1개 이상 설정 시 실패 폐쇄)
        if (strictAllowlistMode && !matchesRule(baseCmd, firstPair, normalizedAllowlist)) {
            return CommandGuardDecision(false, normalizedCommand, "Not permitted by command-allowlist: $baseCmd")
        }

        return CommandGuardDecision(true, normalizedCommand)
    }

    private fun matchesRule(baseCmd: String, firstPair: String?, rules: List<String>): Boolean =
        rules.any { rule ->
            if (rule.contains(' ')) rule == firstPair else rule == baseCmd
        }

    companion object {
        const val MAX_COMMAND_LENGTH = 512

        private val WHITESPACE_REGEX = Regex("[\\s\\p{Z}]+")
        private val SELECTOR_REGEX = Regex("^@[aeprsnAEPRSN](?:\\[.*])?$")

        val HARD_BLOCKED_COMMANDS = setOf(
            "op",
            "deop",
            "stop",
            "restart",
            "reload",
            "rl",
            "ban-ip",
            "pardon-ip",
            "execute",
            "sudo",
            "plugman",
            "save-off",
            "function",
            "schedule",
            "setblock",
            "fill",
            "summon",
            "data",
            "tick",
            "forceload"
        )

        val HARD_BLOCKED_PAIRS = setOf(
            "whitelist off",
            "paper reload",
            "paper restart",
            "spigot reload",
            "bukkit reload"
        )

        private fun hasControlChars(text: String): Boolean =
            text.any { it.code < 0x20 || it.code == 0x7F }

        private fun stripLeadingSlashesAndSpaces(text: String): String {
            var idx = 0
            while (idx < text.length && (text[idx].isWhitespace() || text[idx] == '/')) {
                idx++
            }
            return text.substring(idx).trimEnd()
        }

        private fun stripNamespace(token: String): String {
            val cleaned = stripLeadingSlashesAndSpaces(token).lowercase(Locale.ROOT)
            return cleaned.substringAfterLast(':').trimStart('/')
        }

        private fun normalizeRule(raw: String): String? {
            if (hasControlChars(raw)) return null
            val stripped = stripLeadingSlashesAndSpaces(raw)
            if (stripped.isBlank()) return null
            val tokens = stripped.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return null
            val first = stripNamespace(tokens[0])
            val second = tokens.getOrNull(1)?.let(::stripNamespace)
            return if (second != null) "$first $second" else first
        }
    }
}
