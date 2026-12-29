package com.rubeacon.api.routes

import com.rubeacon.api.auth.DiscordOAuthService
import com.rubeacon.api.auth.requirePlatformSuperAdmin
import com.rubeacon.api.auth.requireTenantAccess
import com.rubeacon.api.db.AuditLogs
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID

@Serializable
data class AuditLogDto(
    val id: String,
    val tenantId: String,
    val correlationId: String,
    val actorType: String,
    val actorId: String,
    val action: String,
    val targetType: String?,
    val targetId: String?,
    val status: String,
    val details: String,
    val ipAddress: String?,
    val createdAt: String
)

@Serializable
data class AuditLogPageResponse(
    val items: List<AuditLogDto>,
    val nextCursor: String?
)

/**
 * 개인정보보호법 및 ISMS-P 기준 준수를 위한 IP 마스킹 유틸.
 * 끝자리 옥텟을 비식별화함.
 */
fun maskIpAddress(ip: String?): String? {
    if (ip.isNullOrBlank()) return null
    val withoutCidr = ip.trim().substringBefore("/").trim()
    val clean = if (withoutCidr.startsWith("[")) {
        withoutCidr.substringAfter("[").substringBefore("]")
    } else if (withoutCidr.contains(".") && withoutCidr.count { it == ':' } == 1) {
        withoutCidr.substringBefore(":")
    } else {
        withoutCidr
    }
    return if (clean.contains(".")) {
        val parts = clean.split(".")
        if (parts.size == 4) {
            "${parts[0]}.${parts[1]}.***.***"
        } else {
            "***.***.***.***"
        }
    } else if (clean.contains(":")) {
        val parts = clean.split(":")
        if (parts.size >= 2) {
            "${parts[0]}:${parts[1]}:****:****"
        } else {
            "****:****:****"
        }
    } else {
        "***.***.***.***"
    }
}

private val IPV4_OR_IPV6_REGEX = Regex("^[0-9a-fA-F:.]{3,45}$")

/**
 * 현재 Exposed 트랜잭션 내에서 민감 변경 감사 로그를 기록함.
 */
fun recordAuditLogInTx(
    tenantId: String,
    actorId: String,
    action: String,
    targetType: String? = null,
    targetId: String? = null,
    actorType: String = "DISCORD_USER",
    status: String = "SUCCESS",
    detailsJson: String = "{}",
    ipAddress: String? = null
) {
    AuditLogs.insert {
        it[id] = "audit_" + UUID.randomUUID().toString().replace("-", "").take(20)
        it[AuditLogs.tenantId] = tenantId
        it[correlationId] = "corr_" + UUID.randomUUID().toString().replace("-", "").take(16)
        it[AuditLogs.actorType] = actorType
        it[AuditLogs.actorId] = actorId
        it[AuditLogs.action] = action
        it[AuditLogs.targetType] = targetType
        it[AuditLogs.targetId] = targetId
        it[AuditLogs.status] = status
        it[details] = detailsJson
        it[AuditLogs.ipAddress] = ipAddress?.takeIf { ip -> IPV4_OR_IPV6_REGEX.matches(ip) }
        it[createdAt] = OffsetDateTime.now()
    }
}

fun Route.auditLogRoutes(oauthService: DiscordOAuthService) {
    route("/api/v1/audit-logs") {
        get {
            val tenantId = call.request.queryParameters["tenantId"]
            val limitParam = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
            val limit = limitParam.coerceIn(1, 100)
            val cursor = call.request.queryParameters["cursor"]

            // 1. 권한 인가 분기 (단일 헬퍼 재사용)
            if (tenantId.isNullOrBlank()) {
                call.requirePlatformSuperAdmin() ?: return@get
            } else {
                call.requireTenantAccess(tenantId, oauthService, requireOwner = false) ?: return@get
            }

            // 2. 커서 기반 페이징 쿼리 (idx_audit_logs_tenant_created 활용)
            val cursorTime = if (!cursor.isNullOrBlank()) {
                try {
                    OffsetDateTime.parse(cursor)
                } catch (_: DateTimeParseException) {
                    null
                }
            } else null

            val query = newSuspendedTransaction(Dispatchers.IO) {
                var q = AuditLogs.selectAll()
                if (!tenantId.isNullOrBlank()) {
                    q = q.where { AuditLogs.tenantId eq tenantId }
                }
                if (cursorTime != null) {
                    q = q.andWhere { AuditLogs.createdAt less cursorTime }
                }
                q.orderBy(AuditLogs.createdAt, SortOrder.DESC)
                    .limit(limit + 1)
                    .toList()
            }

            val hasMore = query.size > limit
            val itemsToReturn = if (hasMore) query.take(limit) else query
            val nextCursor = if (hasMore) itemsToReturn.lastOrNull()?.get(AuditLogs.createdAt)?.toString() else null

            val dtoList = itemsToReturn.map { row ->
                AuditLogDto(
                    id = row[AuditLogs.id],
                    tenantId = row[AuditLogs.tenantId],
                    correlationId = row[AuditLogs.correlationId],
                    actorType = row[AuditLogs.actorType],
                    actorId = row[AuditLogs.actorId],
                    action = row[AuditLogs.action],
                    targetType = row[AuditLogs.targetType],
                    targetId = row[AuditLogs.targetId],
                    status = row[AuditLogs.status],
                    details = row[AuditLogs.details],
                    ipAddress = maskIpAddress(row[AuditLogs.ipAddress]),
                    createdAt = row[AuditLogs.createdAt].toString()
                )
            }

            call.respond(HttpStatusCode.OK, AuditLogPageResponse(
                items = dtoList,
                nextCursor = nextCursor
            ))
        }
    }
}