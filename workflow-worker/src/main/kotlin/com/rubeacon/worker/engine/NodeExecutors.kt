package com.rubeacon.worker.engine

import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.worker.db.AccountLinks
import com.rubeacon.worker.db.AttendanceQuotas
import com.rubeacon.worker.db.RewardReservations
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greater
import org.jetbrains.exposed.sql.SqlExpressionBuilder.minus
import org.jetbrains.exposed.sql.SqlExpressionBuilder.plus
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.insertIgnore
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.update
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.params.XAddParams
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private val SNOWFLAKE_REGEX = Regex("^\\d{17,20}$")
private val VALID_BTN_STYLES = setOf("PRIMARY", "SECONDARY", "SUCCESS", "DANGER")
private val VALID_MODAL_STYLES = setOf("SHORT", "PARAGRAPH")

internal fun parseEmbedColor(raw: String?): Int? {
    if (raw.isNullOrBlank()) return 5793266
    val trimmed = raw.trim()
    val parsed = if (trimmed.startsWith("#")) {
        trimmed.substring(1).toIntOrNull(16)
    } else if (trimmed.startsWith("0x", ignoreCase = true)) {
        trimmed.substring(2).toIntOrNull(16)
    } else {
        trimmed.toIntOrNull()
    }
    return parsed?.takeIf { it in 0..0xFFFFFF }
}

private fun baseDiscordAckFields(
    action: String,
    context: WorkflowContext,
    channelId: String?,
    channelName: String?
): MutableMap<String, String> {
    val event = context.initialEvent
    val playerName = VariableResolver.extractDefaultVariables(context)["User_Nickname"] ?: "UnknownPlayer"
    val rawNodeId = context.currentNodeId ?: "default"
    val scopedNodeId = if (!context.workflowId.isNullOrBlank()) "${context.workflowId}:$rawNodeId" else rawNodeId
    val map = mutableMapOf(
        "action" to action,
        "tenant_id" to context.tenantId,
        "correlation_id" to context.correlationId,
        "node_id" to scopedNodeId,
        "event_id" to event.eventId,
        "event_type" to event.eventType,
        "player_name" to playerName,
        "occurred_at" to event.occurredAt,
        "instance_id" to event.sourceInstanceId
    )
    if (!context.workflowId.isNullOrBlank()) map["workflow_id"] = context.workflowId
    if (!channelId.isNullOrBlank()) map["channel_id"] = channelId
    if (!channelName.isNullOrBlank()) map["channel_name"] = channelName.take(100)
    return map
}

interface NodeExecutor {
    val supportedNodeType: String

    suspend fun execute(
        context: WorkflowContext,
        inputs: Map<String, JsonElement>
    ): NodeResult
}

/**
 * 조건식 평가 후 on_true / on_false 분기를 반환하는 조건 분기 실행기.
 */
class ConditionBranchExecutor : NodeExecutor {
    override val supportedNodeType: String = "CONDITION_BRANCH"

    override suspend fun execute(context: WorkflowContext, inputs: Map<String, JsonElement>): NodeResult {
        val leftRaw = inputs["left"]?.jsonPrimitive?.contentOrNull
            ?: inputs["field"]?.jsonPrimitive?.contentOrNull?.let { "{$it}" }
            ?: ""
        val operator = inputs["operator"]?.jsonPrimitive?.contentOrNull ?: "EQUALS"
        val rightRaw = inputs["right"]?.jsonPrimitive?.contentOrNull
            ?: inputs["expected_value"]?.jsonPrimitive?.contentOrNull
            ?: ""

        val leftResolved = VariableResolver.resolve(leftRaw, context)
        val rightResolved = VariableResolver.resolve(rightRaw, context)

        val conditionMet = when (operator.uppercase()) {
            "EQUALS" -> leftResolved.equals(rightResolved, ignoreCase = true)
            "NOT_EQUALS" -> !leftResolved.equals(rightResolved, ignoreCase = true)
            "GREATER_THAN_OR_EQUAL", "GREATER_OR_EQUAL", "GTE" -> {
                val l = leftResolved.toDoubleOrNull()
                val r = rightResolved.toDoubleOrNull()
                if (l != null && r != null) l >= r else leftResolved >= rightResolved
            }
            "GREATER_THAN", "GT" -> {
                val l = leftResolved.toDoubleOrNull()
                val r = rightResolved.toDoubleOrNull()
                if (l != null && r != null) l > r else leftResolved > rightResolved
            }
            "LESS_THAN_OR_EQUAL", "LTE" -> {
                val l = leftResolved.toDoubleOrNull()
                val r = rightResolved.toDoubleOrNull()
                if (l != null && r != null) l <= r else leftResolved <= rightResolved
            }
            "LESS_THAN", "LT" -> {
                val l = leftResolved.toDoubleOrNull()
                val r = rightResolved.toDoubleOrNull()
                if (l != null && r != null) l < r else leftResolved < rightResolved
            }
            "CONTAINS" -> leftResolved.contains(rightResolved, ignoreCase = true)
            else -> false
        }

        return NodeResult.Success(
            outputVariables = mapOf("condition_result" to conditionMet),
            branch = if (conditionMet) "on_true" else "on_false"
        )
    }
}

/**
 * 마인크래프트 서버로 디스패치할 명령어를 Redis Streams에 발행하는 실행기.
 */
class MinecraftDispatchCommandExecutor(
    private val jedis: JedisPooled? = null
) : NodeExecutor {
    override val supportedNodeType: String = "MINECRAFT_DISPATCH_COMMAND"

    override suspend fun execute(context: WorkflowContext, inputs: Map<String, JsonElement>): NodeResult {
        val commandTemplate = inputs["command"]?.jsonPrimitive?.contentOrNull
            ?: return NodeResult.Failure("Missing required input 'command'", "INVALID_INPUT")
        val instanceId = inputs["instance_id"]?.jsonPrimitive?.contentOrNull ?: "all"
        val resolvedCommand = try {
            VariableResolver.resolveCommand(commandTemplate, context)
        } catch (e: IllegalArgumentException) {
            return NodeResult.Failure(e.message ?: "Invalid command variable", "INVALID_INPUT")
        }

        val message = mapOf(
            "request_id" to "cmd_${UUID.randomUUID().toString().take(12)}",
            "tenant_id" to context.tenantId,
            "instance_id" to instanceId,
            "command" to resolvedCommand,
            "correlation_id" to context.correlationId
        )
        if (jedis != null) {
            withContext(Dispatchers.IO) {
                jedis.xadd(
                    RedisNamespaces.STREAM_COMMANDS_REQUEST,
                    XAddParams.xAddParams().maxLen(RedisNamespaces.STREAM_MAX_LEN).approximateTrimming(),
                    message
                )
            }
        }
        return NodeResult.Success(outputVariables = mapOf("dispatched_command" to resolvedCommand))
    }
}

/**
 * 디스코드 평문 메시지 전송 요청을 Redis Streams에 발행하는 실행기.
 */
class DiscordSendMessageExecutor(
    private val jedis: JedisPooled? = null
) : NodeExecutor {
    override val supportedNodeType: String = "DISCORD_SEND_MESSAGE"

    override suspend fun execute(context: WorkflowContext, inputs: Map<String, JsonElement>): NodeResult {
        val channelId = inputs["channel_id"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return NodeResult.Failure("Missing 'channel_id'", "INVALID_INPUT")
        if (!SNOWFLAKE_REGEX.matches(channelId)) {
            return NodeResult.Failure("Invalid Discord channel_id snowflake: $channelId", "INVALID_INPUT")
        }
        val messageTemplate = inputs["message"]?.jsonPrimitive?.contentOrNull
            ?: return NodeResult.Failure("Missing 'message'", "INVALID_INPUT")
        val channelName = inputs["channel_name"]?.jsonPrimitive?.contentOrNull
        val resolvedMessage = VariableResolver.resolve(messageTemplate, context)
        if (resolvedMessage.isBlank() || resolvedMessage.length > 2000) {
            return NodeResult.Failure("Message must be 1..2000 chars", "INVALID_INPUT")
        }

        val payload = baseDiscordAckFields("SEND_MESSAGE", context, channelId, channelName).apply {
            put("content", resolvedMessage)
        }
        if (jedis != null) {
            withContext(Dispatchers.IO) {
                jedis.xadd(
                    RedisNamespaces.STREAM_DISCORD_ACTIONS,
                    XAddParams.xAddParams().maxLen(RedisNamespaces.STREAM_MAX_LEN).approximateTrimming(),
                    payload
                )
            }
        }
        return NodeResult.Success(outputVariables = mapOf("sent_discord_message" to resolvedMessage))
    }
}

/**
 * Discord Rich Embed + 선택적 버튼 컴포넌트를 stream:discord:actions에 발행하는 실행기.
 */
class DiscordSendEmbedExecutor(
    private val jedis: JedisPooled? = null
) : NodeExecutor {
    override val supportedNodeType: String = "DISCORD_SEND_EMBED"

    override suspend fun execute(context: WorkflowContext, inputs: Map<String, JsonElement>): NodeResult {
        val channelId = inputs["channel_id"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return NodeResult.Failure("Missing 'channel_id'", "INVALID_INPUT")
        if (!SNOWFLAKE_REGEX.matches(channelId)) {
            return NodeResult.Failure("Invalid Discord channel_id snowflake: $channelId", "INVALID_INPUT")
        }
        val titleRaw = inputs["embed_title"]?.jsonPrimitive?.contentOrNull
            ?: inputs["title"]?.jsonPrimitive?.contentOrNull
            ?: return NodeResult.Failure("Missing 'title'", "INVALID_INPUT")
        val descRaw = inputs["embed_description"]?.jsonPrimitive?.contentOrNull
            ?: inputs["description"]?.jsonPrimitive?.contentOrNull
            ?: ""
        val colorRaw = inputs["embed_color"]?.jsonPrimitive?.contentOrNull
            ?: inputs["color"]?.jsonPrimitive?.contentOrNull
        val color = parseEmbedColor(colorRaw)
            ?: return NodeResult.Failure("Invalid embed color (0..0xFFFFFF): $colorRaw", "INVALID_INPUT")

        val title = VariableResolver.resolve(titleRaw, context)
        if (title.isBlank() || title.length > 256) {
            return NodeResult.Failure("Embed title must be 1..256 chars", "INVALID_INPUT")
        }
        val description = VariableResolver.resolve(descRaw, context)
        if (description.length > 4096) {
            return NodeResult.Failure("Embed description must be <= 4096 chars", "INVALID_INPUT")
        }

        val fieldsArray = inputs["fields"] as? JsonArray
        if (fieldsArray != null && fieldsArray.size > 25) {
            return NodeResult.Failure("Embed fields must be <= 25", "INVALID_INPUT")
        }
        var totalChars = title.length + description.length
        val resolvedFieldsJson = fieldsArray?.let { arr ->
            buildJsonArray {
                arr.forEach { el ->
                    val obj = el as? JsonObject
                        ?: return NodeResult.Failure("Embed field element must be an object", "INVALID_INPUT")
                    val name = VariableResolver.resolve(obj["name"]?.jsonPrimitive?.contentOrNull ?: "", context)
                    val value = VariableResolver.resolve(obj["value"]?.jsonPrimitive?.contentOrNull ?: "", context)
                    val inline = obj["inline"]?.jsonPrimitive?.booleanOrNull ?: false
                    if (name.isBlank() || name.length > 256 || value.isBlank() || value.length > 1024) {
                        return NodeResult.Failure("Invalid embed field name/value length", "INVALID_INPUT")
                    }
                    totalChars += name.length + value.length
                    add(buildJsonObject {
                        put("name", name)
                        put("value", value)
                        put("inline", inline)
                    })
                }
            }.toString()
        }
        if (totalChars > 6000) {
            return NodeResult.Failure("Embed total text length must be <= 6000 chars", "INVALID_INPUT")
        }

        val buttonsArray = inputs["buttons"] as? JsonArray
        if (buttonsArray != null && buttonsArray.size > 5) {
            return NodeResult.Failure("Embed buttons must be <= 5", "INVALID_INPUT")
        }
        val buttonsJson = buttonsArray?.let { arr ->
            buildJsonArray {
                arr.forEach { el ->
                    val obj = el as? JsonObject
                        ?: return NodeResult.Failure("Button element must be an object", "INVALID_INPUT")
                    val customId = obj["customId"]?.jsonPrimitive?.contentOrNull
                        ?: obj["custom_id"]?.jsonPrimitive?.contentOrNull ?: ""
                    val label = obj["label"]?.jsonPrimitive?.contentOrNull ?: ""
                    val style = (obj["style"]?.jsonPrimitive?.contentOrNull ?: "PRIMARY").uppercase()
                    if (customId.isBlank() || customId.length > 100 || label.isBlank() || label.length > 80 || style !in VALID_BTN_STYLES) {
                        return NodeResult.Failure("Invalid button definition", "INVALID_INPUT")
                    }
                    add(buildJsonObject {
                        put("customId", customId)
                        put("label", label)
                        put("style", style)
                    })
                }
            }.toString()
        }

        val channelName = inputs["channel_name"]?.jsonPrimitive?.contentOrNull
        val payload = baseDiscordAckFields("SEND_EMBED", context, channelId, channelName).apply {
            put("embed_title", title)
            put("embed_description", description)
            put("embed_color", color.toString())
            if (!resolvedFieldsJson.isNullOrBlank()) put("embed_fields_json", resolvedFieldsJson)
            if (!buttonsJson.isNullOrBlank()) put("buttons_json", buttonsJson)
        }
        if (jedis != null) {
            withContext(Dispatchers.IO) {
                jedis.xadd(
                    RedisNamespaces.STREAM_DISCORD_ACTIONS,
                    XAddParams.xAddParams().maxLen(RedisNamespaces.STREAM_MAX_LEN).approximateTrimming(),
                    payload
                )
            }
        }
        return NodeResult.Success(outputVariables = mapOf("sent_embed_title" to title))
    }
}

/**
 * Discord 멤버 역할 부여 액션을 stream:discord:actions에 발행하는 실행기.
 */
class DiscordAddRoleExecutor(
    private val jedis: JedisPooled? = null
) : NodeExecutor {
    override val supportedNodeType: String = "DISCORD_ADD_ROLE"

    override suspend fun execute(context: WorkflowContext, inputs: Map<String, JsonElement>): NodeResult {
        val roleId = inputs["role_id"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return NodeResult.Failure("Missing 'role_id'", "INVALID_INPUT")
        if (!SNOWFLAKE_REGEX.matches(roleId)) {
            return NodeResult.Failure("Invalid Discord role_id snowflake: $roleId", "INVALID_INPUT")
        }
        val userRaw = inputs["user_id"]?.jsonPrimitive?.contentOrNull ?: "{Discord_User_ID}"
        val userId = VariableResolver.resolve(userRaw, context)
        if (!SNOWFLAKE_REGEX.matches(userId)) {
            return NodeResult.Failure("Invalid Discord user_id snowflake: $userId", "INVALID_INPUT")
        }

        val rawNodeId = context.currentNodeId ?: "default"
        val scopedNodeId = if (!context.workflowId.isNullOrBlank()) "${context.workflowId}:$rawNodeId" else rawNodeId
        val payload = mutableMapOf(
            "action" to "ADD_ROLE",
            "tenant_id" to context.tenantId,
            "role_id" to roleId,
            "user_id" to userId,
            "correlation_id" to context.correlationId,
            "node_id" to scopedNodeId
        )
        if (!context.workflowId.isNullOrBlank()) payload["workflow_id"] = context.workflowId
        if (jedis != null) {
            withContext(Dispatchers.IO) {
                jedis.xadd(
                    RedisNamespaces.STREAM_DISCORD_ACTIONS,
                    XAddParams.xAddParams().maxLen(RedisNamespaces.STREAM_MAX_LEN).approximateTrimming(),
                    payload
                )
            }
        }
        return NodeResult.Success(outputVariables = mapOf("added_role_id" to roleId))
    }
}

/**
 * 버튼 클릭 응답용 모달 스키마를 Redis 캐시(TTL 24h)에 등록하는 실행기.
 */
class DiscordOpenModalExecutor(
    private val jedis: JedisPooled? = null
) : NodeExecutor {
    override val supportedNodeType: String = "DISCORD_OPEN_MODAL"

    override suspend fun execute(context: WorkflowContext, inputs: Map<String, JsonElement>): NodeResult {
        val triggerCustomId = inputs["trigger_custom_id"]?.jsonPrimitive?.contentOrNull
            ?: inputs["custom_id"]?.jsonPrimitive?.contentOrNull
            ?: return NodeResult.Failure("Missing 'custom_id'", "INVALID_INPUT")
        val modalId = inputs["modal_id"]?.jsonPrimitive?.contentOrNull ?: triggerCustomId
        val title = inputs["title"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return NodeResult.Failure("Missing 'title'", "INVALID_INPUT")
        if (title.isBlank() || title.length > 45 || triggerCustomId.length > 100 || modalId.length > 100) {
            return NodeResult.Failure("Invalid modal id or title length", "INVALID_INPUT")
        }
        val fieldsArr = inputs["fields"] as? JsonArray
            ?: return NodeResult.Failure("Missing 'fields'", "INVALID_INPUT")
        if (fieldsArr.size !in 1..5) {
            return NodeResult.Failure("Modal fields must be 1..5", "INVALID_INPUT")
        }

        val normalizedFields = buildJsonArray {
            fieldsArr.forEach { el ->
                val obj = el as? JsonObject ?: return NodeResult.Failure("Invalid modal field object", "INVALID_INPUT")
                val fId = obj["customId"]?.jsonPrimitive?.contentOrNull
                    ?: obj["custom_id"]?.jsonPrimitive?.contentOrNull ?: ""
                val fLabel = obj["label"]?.jsonPrimitive?.contentOrNull ?: ""
                val fStyle = (obj["style"]?.jsonPrimitive?.contentOrNull ?: "SHORT").uppercase()
                val fReq = obj["required"]?.jsonPrimitive?.booleanOrNull ?: true
                if (fId.isBlank() || fId.length > 100 || fLabel.isBlank() || fLabel.length > 45 || fStyle !in VALID_MODAL_STYLES) {
                    return NodeResult.Failure("Invalid modal field definition", "INVALID_INPUT")
                }
                add(buildJsonObject {
                    put("customId", fId)
                    put("label", fLabel)
                    put("style", fStyle)
                    put("required", fReq)
                })
            }
        }
        val schemaJson = buildJsonObject {
            put("customId", modalId)
            put("title", title)
            put("fields", normalizedFields)
        }.toString()

        if (jedis != null) {
            val cacheKey = "rubeacon:panel:modal:${context.tenantId}:$triggerCustomId"
            withContext(Dispatchers.IO) {
                jedis.setex(cacheKey, 86_400L, schemaJson)
            }
        }
        return NodeResult.Success(outputVariables = mapOf("modal_custom_id" to modalId))
    }
}

/**
 * 일일 출석 선착순 보상 원자적 예약/확정/복구 노드 실행기.
 * - account_links 실제 UUID 검증 필수 (UUID.randomUUID() 폴백 제거)
 * - 모든 Redis 보상 롤백은 DB 트랜잭션 외부에서 실행 (트랜잭션 순도 준수)
 */
class AttendanceReservationExecutor(
    private val jedis: JedisPooled? = null,
    private val database: Database? = null
) : NodeExecutor {
    private val log = LoggerFactory.getLogger(AttendanceReservationExecutor::class.java)

    companion object {
        private const val TTL_SECONDS = 48 * 3600L

        fun playersKey(tenantId: String, date: LocalDate): String = "quota:$tenantId:$date:players"

        private val ADMISSION_LUA = """
            if redis.call('SISMEMBER', KEYS[1], ARGV[2]) == 1 then
                return 'ALREADY_RESERVED'
            end
            local current = redis.call('SCARD', KEYS[1])
            local limit = tonumber(ARGV[1])
            if current >= limit then
                return 'QUOTA_EXCEEDED'
            end
            redis.call('SADD', KEYS[1], ARGV[2])
            if redis.call('TTL', KEYS[1]) < 0 then
                redis.call('EXPIRE', KEYS[1], ARGV[3])
            end
            return 'OK'
        """.trimIndent()
    }

    override val supportedNodeType: String = "ATTENDANCE_RESERVATION"

    override suspend fun execute(context: WorkflowContext, inputs: Map<String, JsonElement>): NodeResult {
        val action = inputs["action"]?.jsonPrimitive?.contentOrNull ?: "RESERVE"
        val totalLimit = inputs["total_limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 100
        val rewardDate = LocalDate.now(ZoneOffset.UTC)

        val playerUuid = resolveLinkedPlayerUuid(context)
            ?: return NodeResult.Failure("연동된 마인크래프트 계정이 없습니다", "ACCOUNT_NOT_LINKED")

        return when (action.uppercase()) {
            "RESERVE" -> reserve(context.tenantId, rewardDate, totalLimit, playerUuid, context.correlationId)
            "COMMIT" -> commit(context.tenantId, rewardDate, playerUuid, context.correlationId)
            "RELEASE" -> release(context.tenantId, rewardDate, playerUuid, context.correlationId)
            else -> NodeResult.Failure("Unsupported action: $action", "INVALID_ACTION")
        }
    }

    private suspend fun resolveLinkedPlayerUuid(context: WorkflowContext): UUID? {
        val event = context.initialEvent
        val isDiscordEvent = event.source == "discord" || event.actor?.type == "discord_user"

        // Discord 이벤트는 사전 주입된 variables.Minecraft_UUID를 신뢰하지 않고 항상 account_links(ACTIVE)로 해석
        if (isDiscordEvent && database != null) {
            val discordUserId = event.payload["user_id"]?.jsonPrimitive?.contentOrNull
                ?: (if (event.actor?.type == "discord_user") event.actor?.id else null)
                ?: return null
            return newSuspendedTransaction(Dispatchers.IO, database) {
                AccountLinks.selectAll().where {
                    (AccountLinks.tenantId eq context.tenantId) and
                        (AccountLinks.discordUserId eq discordUserId) and
                        (AccountLinks.status eq "ACTIVE")
                }
                    .orderBy(AccountLinks.verifiedAt, SortOrder.DESC)
                    .limit(1)
                    .singleOrNull()
                    ?.get(AccountLinks.minecraftUuid)
            }
        }

        val direct = context.variables["Minecraft_UUID"]?.toString()
            ?: event.payload["playerUuid"]?.jsonPrimitive?.contentOrNull
            ?: (if (event.actor?.type == "minecraft_player") event.actor?.id else null)
        if (!direct.isNullOrBlank()) {
            val parsed = runCatching { UUID.fromString(direct.removeSurrounding("\"")) }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private suspend fun reserve(
        tenantId: String,
        date: LocalDate,
        limit: Int,
        playerUuid: UUID,
        correlationId: String
    ): NodeResult {
        if (jedis != null) {
            val playersKey = playersKey(tenantId, date)
            val admissionResult = try {
                withContext(Dispatchers.IO) {
                    jedis.eval(
                        ADMISSION_LUA,
                        listOf(playersKey),
                        listOf(limit.toString(), playerUuid.toString(), TTL_SECONDS.toString())
                    )?.toString()
                }
            } catch (e: Exception) {
                log.warn("[{}] Redis admission error, falling back to DB: {}", correlationId, e.message)
                null
            }

            if (admissionResult != null) {
                when (admissionResult) {
                    "ALREADY_RESERVED" -> return NodeResult.Failure(
                        reason = "Player already reserved attendance reward for $date",
                        errorCode = "ALREADY_RESERVED"
                    )
                    "QUOTA_EXCEEDED" -> return NodeResult.Failure(
                        reason = "Quota limit reached ($limit max)",
                        errorCode = "QUOTA_EXCEEDED"
                    )
                    "OK" -> {
                        val result = try {
                            persistReservation(tenantId, date, limit, playerUuid, correlationId)
                        } catch (e: Exception) {
                            log.error("[{}] DB persistence failed, triggering Redis rollback: {}", correlationId, e.message)
                            rollbackRedis(playersKey, playerUuid, correlationId)
                            throw e
                        }
                        if (result is NodeResult.Failure) {
                            rollbackRedis(playersKey, playerUuid, correlationId)
                        }
                        return result
                    }
                }
            }
        }
        return reserveFallback(tenantId, date, limit, playerUuid, correlationId)
    }

    private suspend fun persistReservation(
        tenantId: String,
        date: LocalDate,
        limit: Int,
        playerUuid: UUID,
        correlationId: String
    ): NodeResult = newSuspendedTransaction(Dispatchers.IO, database) {
        val quotaId = "quota_${tenantId}_$date"
        AttendanceQuotas.insertIgnore {
            it[id] = quotaId
            it[AttendanceQuotas.tenantId] = tenantId
            it[rewardDate] = date
            it[totalLimit] = limit
            it[reservedCount] = 0
            it[committedCount] = 0
            it[createdAt] = OffsetDateTime.now(ZoneOffset.UTC)
            it[updatedAt] = OffsetDateTime.now(ZoneOffset.UTC)
        }
        val updatedRows = AttendanceQuotas.update({
            (AttendanceQuotas.tenantId eq tenantId) and
                (AttendanceQuotas.rewardDate eq date) and
                (AttendanceQuotas.reservedCount less limit)
        }) {
            it.update(reservedCount, reservedCount + 1)
            it[updatedAt] = OffsetDateTime.now(ZoneOffset.UTC)
        }
        if (updatedRows == 0) {
            return@newSuspendedTransaction NodeResult.Failure("Quota limit reached ($limit max)", "QUOTA_EXCEEDED")
        }
        val reservationId = "res_${UUID.randomUUID().toString().take(16)}"
        RewardReservations.insert {
            it[id] = reservationId
            it[RewardReservations.tenantId] = tenantId
            it[RewardReservations.quotaId] = quotaId
            it[rewardDate] = date
            it[RewardReservations.playerUuid] = playerUuid
            it[status] = "RESERVED"
            it[idempotencyKey] = correlationId
            it[expiresAt] = OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(5)
            it[createdAt] = OffsetDateTime.now(ZoneOffset.UTC)
            it[updatedAt] = OffsetDateTime.now(ZoneOffset.UTC)
        }
        NodeResult.Success(mapOf("reservation_id" to reservationId, "reservation_status" to "RESERVED"))
    }

    private suspend fun reserveFallback(
        tenantId: String,
        date: LocalDate,
        limit: Int,
        playerUuid: UUID,
        correlationId: String
    ): NodeResult = newSuspendedTransaction(Dispatchers.IO, database) {
        val quotaId = "quota_${tenantId}_$date"
        val alreadyReserved = RewardReservations.selectAll().where {
            (RewardReservations.tenantId eq tenantId) and
                (RewardReservations.rewardDate eq date) and
                (RewardReservations.playerUuid eq playerUuid)
        }.count() > 0
        if (alreadyReserved) {
            return@newSuspendedTransaction NodeResult.Failure("Player already reserved attendance reward for $date", "ALREADY_RESERVED")
        }
        AttendanceQuotas.insertIgnore {
            it[id] = quotaId
            it[AttendanceQuotas.tenantId] = tenantId
            it[rewardDate] = date
            it[totalLimit] = limit
            it[reservedCount] = 0
            it[committedCount] = 0
            it[createdAt] = OffsetDateTime.now(ZoneOffset.UTC)
            it[updatedAt] = OffsetDateTime.now(ZoneOffset.UTC)
        }
        val updatedRows = AttendanceQuotas.update({
            (AttendanceQuotas.tenantId eq tenantId) and
                (AttendanceQuotas.rewardDate eq date) and
                (AttendanceQuotas.reservedCount less limit)
        }) {
            it.update(reservedCount, reservedCount + 1)
            it[updatedAt] = OffsetDateTime.now(ZoneOffset.UTC)
        }
        if (updatedRows == 0) {
            return@newSuspendedTransaction NodeResult.Failure("Quota limit reached ($limit max)", "QUOTA_EXCEEDED")
        }
        val reservationId = "res_${UUID.randomUUID().toString().take(16)}"
        RewardReservations.insert {
            it[id] = reservationId
            it[RewardReservations.tenantId] = tenantId
            it[RewardReservations.quotaId] = quotaId
            it[rewardDate] = date
            it[RewardReservations.playerUuid] = playerUuid
            it[status] = "RESERVED"
            it[idempotencyKey] = correlationId
            it[expiresAt] = OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(5)
            it[createdAt] = OffsetDateTime.now(ZoneOffset.UTC)
            it[updatedAt] = OffsetDateTime.now(ZoneOffset.UTC)
        }
        NodeResult.Success(mapOf("reservation_id" to reservationId, "reservation_status" to "RESERVED"))
    }

    private suspend fun rollbackRedis(playersKey: String, playerUuid: UUID, correlationId: String) {
        if (jedis == null) return
        // 코루틴 취소(CancellationException) 중에도 2-Tier SREM 보상 롤백이 반드시 완료되도록 NonCancellable 보장
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { jedis.srem(playersKey, playerUuid.toString()) }
                .onSuccess { log.info("[{}] Redis compensation rollback completed: player={}, key={}", correlationId, playerUuid, playersKey) }
                .onFailure { e -> log.error("[{}] [CRITICAL] Dual-Write Redis rollback failed: player={}, error={}", correlationId, playerUuid, e.message, e) }
        }
    }

    private suspend fun commit(tenantId: String, date: LocalDate, playerUuid: UUID, correlationId: String): NodeResult =
        newSuspendedTransaction(Dispatchers.IO, database) {
            val updated = RewardReservations.update({
                (RewardReservations.tenantId eq tenantId) and
                    (RewardReservations.rewardDate eq date) and
                    (RewardReservations.playerUuid eq playerUuid) and
                    (RewardReservations.status eq "RESERVED")
            }) {
                it[status] = "COMMITTED"
                it[updatedAt] = OffsetDateTime.now(ZoneOffset.UTC)
            }
            if (updated > 0) {
                AttendanceQuotas.update({
                    (AttendanceQuotas.tenantId eq tenantId) and (AttendanceQuotas.rewardDate eq date)
                }) {
                    it.update(committedCount, committedCount + 1)
                    it[updatedAt] = OffsetDateTime.now(ZoneOffset.UTC)
                }
            }
            log.info("[{}] Attendance reward committed: tenant={}, player={}", correlationId, tenantId, playerUuid)
            NodeResult.Success(mapOf("reservation_status" to "COMMITTED"))
        }

    private suspend fun release(tenantId: String, date: LocalDate, playerUuid: UUID, correlationId: String): NodeResult {
        val released = newSuspendedTransaction(Dispatchers.IO, database) {
            val updated = RewardReservations.update({
                (RewardReservations.tenantId eq tenantId) and
                    (RewardReservations.rewardDate eq date) and
                    (RewardReservations.playerUuid eq playerUuid) and
                    (RewardReservations.status eq "RESERVED")
            }) {
                it[status] = "RELEASED"
                it[updatedAt] = OffsetDateTime.now(ZoneOffset.UTC)
            }
            if (updated > 0) {
                AttendanceQuotas.update({
                    (AttendanceQuotas.tenantId eq tenantId) and
                        (AttendanceQuotas.rewardDate eq date) and
                        (AttendanceQuotas.reservedCount greater 0)
                }) {
                    it.update(reservedCount, reservedCount - 1)
                    it[updatedAt] = OffsetDateTime.now(ZoneOffset.UTC)
                }
            }
            updated > 0
        }
        // DB 트랜잭션 커밋 이후 외부에서 Redis Set 롤백 수행 (트랜잭션 순도 준수)
        if (released) {
            rollbackRedis(playersKey(tenantId, date), playerUuid, correlationId)
        }
        log.info("[{}] Attendance reward released: tenant={}, player={}, released={}", correlationId, tenantId, playerUuid, released)
        return NodeResult.Success(mapOf("reservation_status" to "RELEASED"))
    }

    /**
     * 만료된 RESERVED 예약을 FOR UPDATE SKIP LOCKED로 회수하고,
     * DB 트랜잭션 커밋 이후 Redis 선점 Set(SREM)을 원복함 (M-03).
     */
    suspend fun reapExpiredReservations(batchLimit: Int = 200): Int {
        data class ExpiredRow(
            val id: String,
            val tenantId: String,
            val quotaId: String,
            val rewardDate: LocalDate,
            val playerUuid: UUID
        )
        val safeLimit = batchLimit.coerceIn(1, 500)
        val expiredRows = newSuspendedTransaction(Dispatchers.IO, database) {
            val picked = mutableListOf<ExpiredRow>()
            exec(
                """
                SELECT id, tenant_id, quota_id, reward_date, player_uuid
                FROM reward_reservations
                WHERE status = 'RESERVED' AND expires_at < NOW()
                FOR UPDATE SKIP LOCKED
                LIMIT $safeLimit
                """.trimIndent()
            ) { rs ->
                while (rs.next()) {
                    picked.add(
                        ExpiredRow(
                            id = rs.getString("id"),
                            tenantId = rs.getString("tenant_id"),
                            quotaId = rs.getString("quota_id"),
                            rewardDate = rs.getObject("reward_date", LocalDate::class.java),
                            playerUuid = UUID.fromString(rs.getString("player_uuid"))
                        )
                    )
                }
            }
            if (picked.isEmpty()) return@newSuspendedTransaction emptyList<ExpiredRow>()

            val now = OffsetDateTime.now(ZoneOffset.UTC)
            val ids = picked.map { it.id }
            RewardReservations.update({
                (RewardReservations.id inList ids) and (RewardReservations.status eq "RESERVED")
            }) {
                it[status] = "RELEASED"
                it[updatedAt] = now
            }

            picked.groupBy { it.quotaId }.forEach { (quotaId, rows) ->
                val dec = rows.size
                exec(
                    "UPDATE attendance_quotas SET reserved_count = GREATEST(reserved_count - ?, 0), updated_at = ? WHERE id = ?",
                    listOf(
                        org.jetbrains.exposed.sql.IntegerColumnType() to dec,
                        org.jetbrains.exposed.sql.javatime.JavaOffsetDateTimeColumnType() to now,
                        org.jetbrains.exposed.sql.VarCharColumnType(64) to quotaId
                    )
                )
            }
            picked
        }

        if (expiredRows.isNotEmpty()) {
            expiredRows.forEach { row ->
                rollbackRedis(playersKey(row.tenantId, row.rewardDate), row.playerUuid, "reap_${row.id}")
            }
            log.info("[AttendanceReaper] 만료 예약 {}건 회수 및 Redis SREM 원복 완료", expiredRows.size)
        }
        return expiredRows.size
    }
}
