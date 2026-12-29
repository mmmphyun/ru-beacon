package com.rubeacon.worker.engine

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.time.OffsetDateTime

/**
 * 템플릿 문자열 내 플레이스홀더 치환 및 미정의 변수 유효성 검증기.
 * docs/specs/WORKFLOW_ENGINE_SPEC.md §5 규격을 준수함.
 */
object VariableResolver {

    private val PLACEHOLDER_REGEX = Regex("""\{([a-zA-Z0-9_]+)\}""")
    private val MODAL_RESERVED_KEYS = setOf("user_id", "custom_id", "modal_id", "interaction_id", "inputs")

    /**
     * 기본 제공 예약 변수 목록.
     */
    val DEFAULT_VARIABLE_NAMES = setOf(
        "User_Nickname",
        "Minecraft_UUID",
        "Discord_User",
        "Discord_User_ID",
        "Server_Name",
        "Current_Time",
        "Level",
        "Advancement",
        "Block_Type",
        "Entity_Type",
        "Entity_Name",
        "World",
        "Death_Cause",
        "Custom_ID",
        "Command"
    )

    /**
     * EventEnvelope로부터 기본 예약 변수 및 Modal_* 변수를 추출함.
     */
    fun extractDefaultVariables(context: WorkflowContext): Map<String, String> {
        val event = context.initialEvent
        val actor = event.actor
        val subject = event.subject
        val payload = event.payload
        val defaults = mutableMapOf<String, String>()

        val nickname = context.variables["User_Nickname"]?.toString()
            ?: payload["playerName"]?.jsonPrimitive?.contentOrNull
            ?: (if (actor?.type == "minecraft_player") actor.id else null)
            ?: (if (subject?.type == "minecraft_player") subject.id else null)
            ?: "UnknownPlayer"
        defaults["User_Nickname"] = nickname

        val mcUuid = context.variables["Minecraft_UUID"]?.toString()
            ?: payload["playerUuid"]?.jsonPrimitive?.contentOrNull
            ?: (if (actor?.type == "minecraft_player") actor.id else null)
            ?: (if (subject?.type == "minecraft_player") subject.id else null)
            ?: "00000000-0000-0000-0000-000000000000"
        defaults["Minecraft_UUID"] = mcUuid

        val discordId = context.variables["Discord_User_ID"]?.toString()
            ?: payload["user_id"]?.jsonPrimitive?.contentOrNull
            ?: (if (actor?.type == "discord_user") actor.id else null)
            ?: (if (subject?.type == "discord_user") subject.id else null)
            ?: "0"
        defaults["Discord_User_ID"] = discordId

        defaults["Discord_User"] = context.variables["Discord_User"]?.toString() ?: "<@$discordId>"
        defaults["Server_Name"] = context.variables["Server_Name"]?.toString()
            ?: event.minecraftNetworkId
            ?: "DefaultServer"
        defaults["Current_Time"] = context.variables["Current_Time"]?.toString()
            ?: event.occurredAt.ifEmpty { OffsetDateTime.now().toString() }

        defaults["Level"] = context.variables["Level"]?.toString()
            ?: payload["newLevel"]?.jsonPrimitive?.contentOrNull
            ?: payload["level"]?.jsonPrimitive?.contentOrNull
            ?: "0"

        defaults["Advancement"] = context.variables["Advancement"]?.toString()
            ?: payload["advancementId"]?.jsonPrimitive?.contentOrNull
            ?: ""

        defaults["Block_Type"] = context.variables["Block_Type"]?.toString()
            ?: payload["blockType"]?.jsonPrimitive?.contentOrNull
            ?: ""

        defaults["Entity_Type"] = context.variables["Entity_Type"]?.toString()
            ?: payload["entityType"]?.jsonPrimitive?.contentOrNull
            ?: ""

        defaults["Entity_Name"] = context.variables["Entity_Name"]?.toString()
            ?: payload["entityName"]?.jsonPrimitive?.contentOrNull
            ?: payload["entityType"]?.jsonPrimitive?.contentOrNull
            ?: ""

        defaults["World"] = context.variables["World"]?.toString()
            ?: payload["world"]?.jsonPrimitive?.contentOrNull
            ?: ""

        defaults["Death_Cause"] = context.variables["Death_Cause"]?.toString()
            ?: payload["deathCause"]?.jsonPrimitive?.contentOrNull
            ?: ""

        defaults["Custom_ID"] = context.variables["Custom_ID"]?.toString()
            ?: payload["custom_id"]?.jsonPrimitive?.contentOrNull
            ?: payload["modal_id"]?.jsonPrimitive?.contentOrNull
            ?: ""

        defaults["Command"] = context.variables["Command"]?.toString()
            ?: payload["command"]?.jsonPrimitive?.contentOrNull
            ?: ""

        // Modal 제출 입력(inputs 맵 우선, 구버전 최상위 키 폴백)을 {Modal_*}로 바인딩
        if (event.eventType == "discord.modal.submitted" || payload.containsKey("inputs")) {
            val inputsObj = payload["inputs"] as? JsonObject
            if (inputsObj != null) {
                inputsObj.forEach { (k, v) ->
                    defaults["Modal_$k"] = runCatching { v.jsonPrimitive.contentOrNull }.getOrNull() ?: ""
                }
            }
            payload.forEach { (k, v) ->
                if (k !in MODAL_RESERVED_KEYS && !defaults.containsKey("Modal_$k")) {
                    val strVal = runCatching { v.jsonPrimitive.contentOrNull }.getOrNull()
                    if (strVal != null) {
                        defaults["Modal_$k"] = strVal
                    }
                }
            }
        }

        return defaults
    }

    /**
     * 템플릿 문자열의 모든 `{var}` 플레이스홀더를 치환함.
     * 치환값의 개행(\r, \n)을 제거해 명령어·로그 인젝션을 차단함.
     */
    fun resolve(template: String, context: WorkflowContext): String {
        val defaults = extractDefaultVariables(context)
        val allVars = defaults + context.variables.mapValues { it.value?.toString() ?: "" }

        return PLACEHOLDER_REGEX.replace(template) { matchResult ->
            val key = matchResult.groupValues[1]
            val value = allVars[key]
                ?: throw IllegalArgumentException("Unresolved variable '{$key}' in template: '$template'")
            value.replace("\r", "").replace("\n", " ").trim()
        }
    }

    private val COMMAND_ARG_REGEX = Regex("^[A-Za-z0-9_.:-]{1,64}$")

    /**
     * MINECRAFT_DISPATCH_COMMAND 전용 변수 치환.
     * 공백·제어문자·세미콜론·타겟 셀렉터(@a/@e 등) 인자 인젝션을 차단함.
     */
    fun resolveCommand(template: String, context: WorkflowContext): String {
        val defaults = extractDefaultVariables(context)
        val allVars = defaults + context.variables.mapValues { it.value?.toString() ?: "" }

        return PLACEHOLDER_REGEX.replace(template) { matchResult ->
            val key = matchResult.groupValues[1]
            val raw = allVars[key]
                ?: throw IllegalArgumentException("Unresolved variable '{$key}' in template: '$template'")
            if (raw.startsWith("@") || !COMMAND_ARG_REGEX.matches(raw)) {
                throw IllegalArgumentException(
                    "Disallowed command variable value for '{$key}': only [A-Za-z0-9_.:-] (1-64 chars) allowed"
                )
            }
            raw
        }
    }

    /**
     * 워크플로우 배포 시 사전 유효성 검증용 메서드 (Modal_* 접두사 허용).
     */
    fun validateTemplate(template: String, declaredVariables: Set<String>) {
        val available = DEFAULT_VARIABLE_NAMES + declaredVariables
        val missing = mutableListOf<String>()

        PLACEHOLDER_REGEX.findAll(template).forEach { match ->
            val key = match.groupValues[1]
            if (key !in available && !key.startsWith("Modal_")) {
                missing.add(key)
            }
        }

        if (missing.isNotEmpty()) {
            throw IllegalArgumentException("Template contains undeclared variables: $missing in '$template'")
        }
    }
}
