package com.rubeacon.plugin.security

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalCommandGuardTest {

    @Test
    fun `기본 빈 allowlist에서 일반 명령은 정규화되어 허용된다`() {
        val guard = LocalCommandGuard()
        val decision = guard.evaluate("  /Say", listOf("hello", "  world"))
        assertTrue(decision.allowed)
        assertEquals("Say hello world", decision.normalizedCommand)
    }

    @Test
    fun `선행 슬래시·네임스페이스·다중 공백·대소문자 우회 위험 명령을 모두 차단한다`() {
        val guard = LocalCommandGuard()
        val blockedInputs = listOf(
            "op Steve",
            "///OP   Steve",
            "minecraft:op Steve",
            "bukkit:reload",
            "paper:stop",
            "a:b:execute as @a run say hi",
            "RL confirm",
            "deop Admin",
            "restart",
            "ban-ip 127.0.0.1",
            "pardon-ip 127.0.0.1",
            "whitelist   OFF",
            "minecraft:whitelist bukkit:off",
            "paper reload",
            "paper restart",
            "spigot reload",
            "bukkit reload",
            "sudo Steve op Steve",
            "plugman unload RuBeaconPlugin",
            "save-off",
            "function ns:evil",
            "schedule function ns:evil 1t"
        )
        blockedInputs.forEach { cmd ->
            val decision = guard.evaluate(cmd)
            assertFalse(decision.allowed, "차단되어야 함: $cmd")
        }
    }

    @Test
    fun `run 체이닝 우회 명령을 차단한다`() {
        val guard = LocalCommandGuard()
        val chained = listOf(
            "customcmd run op Steve",
            "customcmd RUN minecraft:stop",
            "customcmd run /bukkit:reload",
            "customcmd run whitelist off"
        )
        chained.forEach { cmd ->
            val decision = guard.evaluate(cmd)
            assertFalse(decision.allowed, "체이닝 차단되어야 함: $cmd")
        }
    }

    @Test
    fun `제어 문자·빈 명령·512자 초과 명령을 차단한다`() {
        val guard = LocalCommandGuard()
        assertFalse(guard.evaluate("").allowed)
        assertFalse(guard.evaluate("   ///   ").allowed)
        assertFalse(guard.evaluate("say hello\nstop").allowed)
        assertFalse(guard.evaluate("say hello\rop Steve").allowed)
        assertFalse(guard.evaluate("say hello\u0000").allowed)
        assertFalse(guard.evaluate("say " + "a".repeat(520)).allowed)
    }

    @Test
    fun `allowlist가 지정되어도 불변 하드 차단 명령은 절대 우회할 수 없다`() {
        val guard = LocalCommandGuard(allowlist = listOf("op", "minecraft:stop", "give", "whitelist add"))
        assertFalse(guard.evaluate("op Steve").allowed)
        assertFalse(guard.evaluate("stop").allowed)
        assertFalse(guard.evaluate("whitelist off").allowed)
        assertTrue(guard.evaluate("give Steve diamond 1").allowed)
        assertTrue(guard.evaluate("whitelist add Steve").allowed)
        assertFalse(guard.evaluate("say hello").allowed)
    }

    @Test
    fun `extra-blocklist는 단일 토큰과 2-토큰 쌍을 모두 차단한다`() {
        val guard = LocalCommandGuard(extraBlocklist = listOf("gamemode", "whitelist remove"))
        assertFalse(guard.evaluate("minecraft:gamemode creative Steve").allowed)
        assertFalse(guard.evaluate("whitelist remove Steve").allowed)
        assertTrue(guard.evaluate("whitelist add Steve").allowed)
    }

    @Test
    fun `네임스페이스만 있는 빈 명령을 차단한다`() {
        val guard = LocalCommandGuard()
        assertFalse(guard.evaluate("minecraft:").allowed)
        assertFalse(guard.evaluate(":").allowed)
    }

    @Test
    fun `비정상 항목만 있는 비어있지 않은 allowlist는 Strict 모드로 실패 폐쇄한다`() {
        val guard = LocalCommandGuard(allowlist = listOf("   ", "///"))
        assertFalse(guard.evaluate("say hello").allowed)
    }

    @Test
    fun `비-Strict 모드에서 커맨드 블록 NBT·틱·청크 강제 로드 위험 명령과 콜론 뒤 슬래시·유니코드 공백 우회를 차단한다`() {
        val guard = LocalCommandGuard()
        val blocked = listOf(
            "setblock 0 64 0 command_block{Command:\"op Steve\",auto:1b}",
            "fill 0 0 0 10 10 10 stone",
            "summon minecraft:falling_block",
            "data merge entity @e[limit=1] {}",
            "tick rate 1",
            "forceload add 0 0",
            "foo:/op Steve",
            "op\u3000Steve",
            "whitelist\u3000off"
        )
        blocked.forEach { cmd ->
            assertFalse(guard.evaluate(cmd).allowed, "차단되어야 함: $cmd")
        }
    }

    @Test
    fun `기본 설정에서 타겟 셀렉터(@a,@e,@p,@r,@s,@n)와 run 체이닝 extra-blocklist를 차단한다`() {
        val guard = LocalCommandGuard(extraBlocklist = listOf("say"))
        listOf(
            "give @a diamond 1",
            "give @e[type=player] diamond 1",
            "give @p diamond 1",
            "give @r diamond 1",
            "give @s diamond 1",
            "give @n diamond 1",
            "custom run say secret"
        ).forEach { cmd ->
            assertFalse(guard.evaluate(cmd).allowed, "차단되어야 함: $cmd")
        }

        val permissive = LocalCommandGuard(blockTargetSelectors = false)
        assertTrue(permissive.evaluate("tellraw @a hello").allowed)
    }
}
