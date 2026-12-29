package com.rubeacon.worker.db

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.sql.ReferenceOption
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.batchInsert
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.javatime.date
import org.jetbrains.exposed.sql.javatime.timestampWithTimeZone
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.slf4j.LoggerFactory
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * 테넌트 기본 정보 테이블 매핑 (외래 키 무결성 보장용).
 */
object Tenants : Table("tenants") {
    val id = varchar("id", 64)
    val name = varchar("name", 100)
    val discordGuildId = varchar("discord_guild_id", 32).uniqueIndex()
    val timezone = varchar("timezone", 50).default("Asia/Seoul")
    val maxAccountLinksPerUser = integer("max_account_links_per_user").default(2)
    val createdAt = timestampWithTimeZone("created_at").clientDefault { OffsetDateTime.now() }
    val updatedAt = timestampWithTimeZone("updated_at").clientDefault { OffsetDateTime.now() }

    override val primaryKey = PrimaryKey(id)
}

/**
 * 디스코드-마인크래프트 계정 연동 테이블 매핑 (V1__init_schema.sql).
 */
object AccountLinks : Table("account_links") {
    val id = varchar("id", 64)
    val tenantId = reference("tenant_id", Tenants.id, onDelete = ReferenceOption.CASCADE)
    val discordUserId = varchar("discord_user_id", 32)
    val minecraftUuid = uuid("minecraft_uuid")
    val minecraftUsername = varchar("minecraft_username", 32)
    val status = varchar("status", 20) // 'PENDING', 'ACTIVE'
    val verifiedAt = timestampWithTimeZone("verified_at").nullable()
    val createdAt = timestampWithTimeZone("created_at").clientDefault { OffsetDateTime.now() }

    override val primaryKey = PrimaryKey(id)
}

/**
 * 테넌트별 관리자 2FA 정책 테이블 매핑 (V1__init_schema.sql).
 */
object Admin2faPolicies : Table("admin_2fa_policies") {
    val tenantId = reference("tenant_id", Tenants.id, onDelete = ReferenceOption.CASCADE)
    val policyMode = varchar("policy_mode", 20).default("MONITOR") // 'DISABLED', 'MONITOR', 'ENFORCE'
    val authChannelId = varchar("auth_channel_id", 32).nullable()
    val timeoutSeconds = integer("timeout_seconds").default(60)
    val updatedAt = timestampWithTimeZone("updated_at").clientDefault { OffsetDateTime.now() }

    override val primaryKey = PrimaryKey(tenantId)
}

/**
 * 일일 출석 한정 보상 쿼터 테이블 매핑.
 */
object AttendanceQuotas : Table("attendance_quotas") {
    val id = varchar("id", 64)
    val tenantId = varchar("tenant_id", 64)
    val rewardDate = date("reward_date")
    val totalLimit = integer("total_limit")
    val reservedCount = integer("reserved_count")
    val committedCount = integer("committed_count")
    val createdAt = timestampWithTimeZone("created_at").clientDefault { OffsetDateTime.now() }
    val updatedAt = timestampWithTimeZone("updated_at").clientDefault { OffsetDateTime.now() }

    override val primaryKey = PrimaryKey(id)
}

/**
 * 일일 출석 선착순 보상 원자적 예약 상태 테이블 매핑.
 */
object RewardReservations : Table("reward_reservations") {
    val id = varchar("id", 64)
    val tenantId = varchar("tenant_id", 64)
    val quotaId = varchar("quota_id", 64)
    val rewardDate = date("reward_date")
    val playerUuid = uuid("player_uuid")
    val status = varchar("status", 20) // 'RESERVED', 'COMMITTED', 'RELEASED'
    val idempotencyKey = varchar("idempotency_key", 128)
    val expiresAt = timestampWithTimeZone("expires_at")
    val createdAt = timestampWithTimeZone("created_at").clientDefault { OffsetDateTime.now() }
    val updatedAt = timestampWithTimeZone("updated_at").clientDefault { OffsetDateTime.now() }

    override val primaryKey = PrimaryKey(id)
}

/**
 * 실행 결과 및 보안 감사 로그 테이블 매핑.
 */
object AuditLogs : Table("audit_logs") {
    val id = varchar("id", 64)
    val tenantId = varchar("tenant_id", 64)
    val correlationId = varchar("correlation_id", 64)
    val actorType = varchar("actor_type", 32)
    val actorId = varchar("actor_id", 64)
    val action = varchar("action", 64)
    val targetType = varchar("target_type", 32).nullable()
    val targetId = varchar("target_id", 64).nullable()
    val status = varchar("status", 20) // 'SUCCESS', 'FAILURE', 'PARTIAL_FAILURE'
    val details = jsonb<String>("details", { it }, { it })
    val createdAt = timestampWithTimeZone("created_at").clientDefault { OffsetDateTime.now() }

    override val primaryKey = PrimaryKey(id, createdAt)
}

private data class AuditLogEntry(
    val id: String,
    val tenantId: String,
    val correlationId: String,
    val actorType: String,
    val actorId: String,
    val action: String,
    val status: String,
    val detailsJson: String,
    val targetType: String?,
    val targetId: String?,
    val createdAt: OffsetDateTime
)

/**
 * 워크플로우 실행 종료 감사 로그 기록 계층.
 * start(scope) 호출 시 비동기 배치 INSERT 모드로 전환하며, 미호출 시 즉시 단건 INSERT를 유지함.
 */
class AuditLogger(
    private val batchSize: Int = 100,
    private val flushIntervalMs: Long = 1_000L,
    private val maxBufferSize: Int = 10_000
) {
    private val log = LoggerFactory.getLogger(AuditLogger::class.java)

    @Volatile
    private var buffer: Channel<AuditLogEntry>? = null

    @Volatile
    private var flusherJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (flusherJob != null) return
        val channel = Channel<AuditLogEntry>(capacity = maxBufferSize)
        buffer = channel
        flusherJob = scope.launch(Dispatchers.IO) {
            val batch = ArrayList<AuditLogEntry>(batchSize)
            while (true) {
                val first = channel.receiveCatching().getOrNull() ?: break
                batch.add(first)
                withTimeoutOrNull(flushIntervalMs) {
                    while (batch.size < batchSize) {
                        val next = channel.receiveCatching().getOrNull() ?: break
                        batch.add(next)
                    }
                }
                while (batch.size < batchSize) {
                    val immediate = channel.tryReceive().getOrNull() ?: break
                    batch.add(immediate)
                }
                flushBatch(batch)
                batch.clear()
            }
            if (batch.isNotEmpty()) {
                flushBatch(batch)
                batch.clear()
            }
        }
    }

    suspend fun closeAndFlush() {
        val ch = buffer
        val job = flusherJob
        buffer = null
        flusherJob = null
        ch?.close()
        job?.join()
    }

    suspend fun record(
        tenantId: String,
        correlationId: String,
        actorType: String,
        actorId: String,
        action: String,
        status: String,
        detailsJson: String,
        targetType: String? = null,
        targetId: String? = null
    ) {
        val entry = AuditLogEntry(
            id = "audit_${UUID.randomUUID().toString().replace("-", "").take(24)}",
            tenantId = tenantId,
            correlationId = correlationId,
            actorType = actorType,
            actorId = actorId,
            action = action,
            status = status,
            detailsJson = detailsJson,
            targetType = targetType,
            targetId = targetId,
            createdAt = OffsetDateTime.now(ZoneOffset.UTC)
        )
        val ch = buffer
        if (ch != null) {
            val result = ch.trySend(entry)
            if (!result.isSuccess) {
                log.warn("[AuditLogger] 버퍼 포화(max={})로 즉시 단건 INSERT 폴백: corr={}", maxBufferSize, correlationId)
                insertSingle(entry)
            }
            return
        }
        insertSingle(entry)
    }

    private suspend fun flushBatch(batch: List<AuditLogEntry>) {
        if (batch.isEmpty()) return
        try {
            newSuspendedTransaction(Dispatchers.IO) {
                AuditLogs.batchInsert(batch, shouldReturnGeneratedValues = false) { entry ->
                    this[AuditLogs.id] = entry.id
                    this[AuditLogs.tenantId] = entry.tenantId
                    this[AuditLogs.correlationId] = entry.correlationId
                    this[AuditLogs.actorType] = entry.actorType
                    this[AuditLogs.actorId] = entry.actorId
                    this[AuditLogs.action] = entry.action
                    this[AuditLogs.status] = entry.status
                    this[AuditLogs.details] = entry.detailsJson
                    this[AuditLogs.targetType] = entry.targetType
                    this[AuditLogs.targetId] = entry.targetId
                    this[AuditLogs.createdAt] = entry.createdAt
                }
            }
        } catch (e: Exception) {
            log.warn("[AuditLogger] batchInsert 실패({}건), 단건 폴백 재시도: {}", batch.size, e.message)
            for (entry in batch) {
                runCatching { insertSingle(entry) }
                    .onFailure { ex -> log.error("[AuditLogger] 감사 로그 단건 저장 실패(id={}): {}", entry.id, ex.message) }
            }
        }
    }

    private suspend fun insertSingle(entry: AuditLogEntry) {
        newSuspendedTransaction(Dispatchers.IO) {
            AuditLogs.insert {
                it[id] = entry.id
                it[tenantId] = entry.tenantId
                it[correlationId] = entry.correlationId
                it[actorType] = entry.actorType
                it[actorId] = entry.actorId
                it[action] = entry.action
                it[status] = entry.status
                it[details] = entry.detailsJson
                it[targetType] = entry.targetType
                it[targetId] = entry.targetId
                it[createdAt] = entry.createdAt
            }
        }
    }
}

/**
 * 워크플로우 메인 메타데이터 테이블.
 */
object Workflows : Table("workflows") {
    val id = varchar("id", 64)
    val tenantId = reference("tenant_id", Tenants.id, onDelete = ReferenceOption.CASCADE)
    val name = varchar("name", 100)
    val description = text("description").nullable()
    val activeVersion = integer("active_version").nullable()
    val createdAt = timestampWithTimeZone("created_at").clientDefault { OffsetDateTime.now() }
    val updatedAt = timestampWithTimeZone("updated_at").clientDefault { OffsetDateTime.now() }

    override val primaryKey = PrimaryKey(id)
}

/**
 * 워크플로우 버전별 DAG 정의(JSONB) 테이블.
 */
object WorkflowVersions : Table("workflow_versions") {
    val id = varchar("id", 64)
    val workflowId = reference("workflow_id", Workflows.id, onDelete = ReferenceOption.CASCADE)
    val tenantId = reference("tenant_id", Tenants.id, onDelete = ReferenceOption.CASCADE)
    val version = integer("version")
    val status = varchar("status", 20).default("DRAFT") // 'DRAFT', 'TESTING', 'ACTIVE', 'INACTIVE', 'ARCHIVED'
    val definition = jsonb<String>("definition", { it }, { it })
    val publishedAt = timestampWithTimeZone("published_at").nullable()
    val createdAt = timestampWithTimeZone("created_at").clientDefault { OffsetDateTime.now() }

    override val primaryKey = PrimaryKey(id)
}
