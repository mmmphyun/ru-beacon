package com.rubeacon.api.service

import com.rubeacon.api.db.AccountLinks
import com.rubeacon.api.db.Tenants
import org.jetbrains.exposed.exceptions.ExposedSQLException
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.VarCharColumnType
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.OffsetDateTime
import java.util.UUID

/**
 * 계정 연동 요청 및 인증 결과 DTO.
 */
sealed interface LinkResult {
    data class Success(val linkId: String, val code: String, val expiresAt: OffsetDateTime) : LinkResult
    data class LimitExceeded(val maxAllowed: Int) : LinkResult
    data class AlreadyLinked(val existingDiscordUserId: String) : LinkResult
    data object TenantNotFound : LinkResult
}

sealed interface VerifyResult {
    data object Success : VerifyResult
    data object Expired : VerifyResult
    data object InvalidCode : VerifyResult
    data object NotFound : VerifyResult
    data object TooManyAttempts : VerifyResult
    data object Forbidden : VerifyResult
    data object LimitExceeded : VerifyResult
}

/**
 * Discord 계정과 Minecraft UUID 간의 1회용 6자리 인증코드 발급 및 만료 검증 서비스.
 */
class AccountLinkService {
    private val random = SecureRandom()

    /**
     * 6자리 대문자/숫자 조합의 일회성 인증 코드를 생성함.
     */
    private fun generateCode(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (1..6).map { chars[random.nextInt(chars.length)] }.joinToString("")
    }

    private fun org.jetbrains.exposed.sql.Transaction.lockUserAccountScope(tenantId: String, discordUserId: String) {
        exec(
            "SELECT pg_advisory_xact_lock(hashtext(?))",
            listOf(VarCharColumnType(256) to "al:u:$tenantId:$discordUserId")
        )
    }

    /**
     * 신규 연동 요청을 등록하고 5분 만료 일회성 코드를 발급함.
     * 유저 단위 pg_advisory_xact_lock으로 테넌트 전역 직렬화 병목을 제거함 (M-02).
     */
    fun requestLink(
        tenantId: String,
        discordUserId: String,
        minecraftUuid: UUID,
        minecraftUsername: String
    ): LinkResult = transaction {
        val tenant = Tenants
            .select(Tenants.maxAccountLinksPerUser)
            .where { Tenants.id eq tenantId }
            .singleOrNull() ?: return@transaction LinkResult.TenantNotFound

        lockUserAccountScope(tenantId, discordUserId)
        val maxAllowed = tenant[Tenants.maxAccountLinksPerUser]

        // 해당 디스코드 유저의 활성 연동 수 확인 (자기 자신 제외)
        val currentActiveCount = AccountLinks
            .selectAll()
            .where {
                (AccountLinks.tenantId eq tenantId) and
                        (AccountLinks.discordUserId eq discordUserId) and
                        (AccountLinks.status eq "ACTIVE") and
                        (AccountLinks.minecraftUuid neq minecraftUuid)
            }
            .count()

        if (currentActiveCount >= maxAllowed) {
            return@transaction LinkResult.LimitExceeded(maxAllowed)
        }

        val code = generateCode()
        val now = OffsetDateTime.now()
        val expiresAt = now.plusMinutes(5)
        val linkId = "link_${UUID.randomUUID().toString().replace("-", "").take(16)}"

        // 기존에 동일 tenant_id + minecraft_uuid 쌍이 있으면 갱신, 없으면 삽입
        val existing = AccountLinks
            .selectAll()
            .where { (AccountLinks.tenantId eq tenantId) and (AccountLinks.minecraftUuid eq minecraftUuid) }
            .singleOrNull()

        if (existing != null) {
            val currentStatus = existing[AccountLinks.status]
            val linkedDiscordUser = existing[AccountLinks.discordUserId]
            val existingExpiresAt = existing[AccountLinks.codeExpiresAt]
            // 기존 ACTIVE 연동(본인 포함) 강등 차단 및 타인 미만료 PENDING 덮어쓰기 차단
            if (currentStatus == "ACTIVE") {
                return@transaction LinkResult.AlreadyLinked(linkedDiscordUser)
            }
            if (linkedDiscordUser != discordUserId && existingExpiresAt != null && now.isBefore(existingExpiresAt)) {
                return@transaction LinkResult.AlreadyLinked(linkedDiscordUser)
            }

            val id = existing[AccountLinks.id]
            AccountLinks.update({ AccountLinks.id eq id }) {
                it[AccountLinks.discordUserId] = discordUserId
                it[AccountLinks.minecraftUsername] = minecraftUsername
                it[AccountLinks.status] = "PENDING"
                it[AccountLinks.verificationCode] = code
                it[AccountLinks.codeExpiresAt] = expiresAt
                it[AccountLinks.failedAttempts] = 0
                it[AccountLinks.updatedAt] = now
            }
            LinkResult.Success(id, code, expiresAt)
        } else {
            try {
                AccountLinks.insert {
                    it[AccountLinks.id] = linkId
                    it[AccountLinks.tenantId] = tenantId
                    it[AccountLinks.discordUserId] = discordUserId
                    it[AccountLinks.minecraftUuid] = minecraftUuid
                    it[AccountLinks.minecraftUsername] = minecraftUsername
                    it[AccountLinks.status] = "PENDING"
                    it[AccountLinks.verificationCode] = code
                    it[AccountLinks.codeExpiresAt] = expiresAt
                    it[AccountLinks.failedAttempts] = 0
                    it[AccountLinks.createdAt] = now
                    it[AccountLinks.updatedAt] = now
                }
                LinkResult.Success(linkId, code, expiresAt)
            } catch (e: ExposedSQLException) {
                if (e.sqlState == "23505") {
                    val owner = AccountLinks
                        .select(AccountLinks.discordUserId)
                        .where { (AccountLinks.tenantId eq tenantId) and (AccountLinks.minecraftUuid eq minecraftUuid) }
                        .singleOrNull()?.get(AccountLinks.discordUserId) ?: ""
                    LinkResult.AlreadyLinked(owner)
                } else {
                    throw e
                }
            }
        }
    }

    /**
     * 마인크래프트 인게임(UUID 기반) 인증 코드를 검증하고 ACTIVE 상태로 전환함 (유저 Advisory Lock + 상수 시간 비교).
     */
    fun verifyCode(
        tenantId: String,
        minecraftUuid: UUID,
        code: String,
        expectedDiscordUserId: String? = null
    ): VerifyResult = transaction {
        val tenant = Tenants
            .select(Tenants.maxAccountLinksPerUser)
            .where { Tenants.id eq tenantId }
            .singleOrNull() ?: return@transaction VerifyResult.NotFound

        val initialOwner = AccountLinks
            .select(AccountLinks.discordUserId)
            .where {
                (AccountLinks.tenantId eq tenantId) and
                        (AccountLinks.minecraftUuid eq minecraftUuid) and
                        (AccountLinks.status eq "PENDING")
            }
            .singleOrNull()?.get(AccountLinks.discordUserId) ?: return@transaction VerifyResult.NotFound

        lockUserAccountScope(tenantId, initialOwner)

        val link = AccountLinks
            .selectAll()
            .where {
                (AccountLinks.tenantId eq tenantId) and
                        (AccountLinks.minecraftUuid eq minecraftUuid) and
                        (AccountLinks.status eq "PENDING")
            }
            .forUpdate()
            .singleOrNull() ?: return@transaction VerifyResult.NotFound

        verifyLinkRow(link, code, expectedDiscordUserId, tenant[Tenants.maxAccountLinksPerUser])
    }

    /**
     * Discord `/verify code:<code>` 경로(discordUserId + code 기반) 검증.
     */
    fun verifyByDiscordUserAndCode(
        tenantId: String,
        discordUserId: String,
        code: String
    ): VerifyResult = transaction {
        val tenant = Tenants
            .select(Tenants.maxAccountLinksPerUser)
            .where { Tenants.id eq tenantId }
            .singleOrNull() ?: return@transaction VerifyResult.NotFound

        lockUserAccountScope(tenantId, discordUserId)

        val pending = AccountLinks
            .selectAll()
            .where {
                (AccountLinks.tenantId eq tenantId) and
                        (AccountLinks.discordUserId eq discordUserId) and
                        (AccountLinks.status eq "PENDING")
            }
            .orderBy(AccountLinks.createdAt, SortOrder.DESC)
            .forUpdate()
            .toList()
        val now = OffsetDateTime.now()
        val matched = pending.firstOrNull { row ->
            val expected = row[AccountLinks.verificationCode] ?: return@firstOrNull false
            MessageDigest.isEqual(
                expected.uppercase().toByteArray(Charsets.UTF_8),
                code.trim().uppercase().toByteArray(Charsets.UTF_8)
            )
        } ?: pending.firstOrNull { row ->
            val exp = row[AccountLinks.codeExpiresAt]
            exp != null && now.isBefore(exp)
        } ?: pending.firstOrNull() ?: return@transaction VerifyResult.NotFound

        verifyLinkRow(matched, code, discordUserId, tenant[Tenants.maxAccountLinksPerUser])
    }

    private fun verifyLinkRow(
        link: ResultRow,
        code: String,
        expectedDiscordUserId: String?,
        maxAllowed: Int
    ): VerifyResult {
        if (expectedDiscordUserId != null && link[AccountLinks.discordUserId] != expectedDiscordUserId) {
            return VerifyResult.Forbidden
        }

        val linkId = link[AccountLinks.id]
        val failedAttempts = link[AccountLinks.failedAttempts]
        val expectedCode = link[AccountLinks.verificationCode]
        val expiresAt = link[AccountLinks.codeExpiresAt]
        val now = OffsetDateTime.now()

        if (failedAttempts >= 5) return VerifyResult.TooManyAttempts
        if (expiresAt == null || now.isAfter(expiresAt)) return VerifyResult.Expired

        val codeMatches = expectedCode != null && MessageDigest.isEqual(
            expectedCode.uppercase().toByteArray(Charsets.UTF_8),
            code.trim().uppercase().toByteArray(Charsets.UTF_8)
        )
        if (!codeMatches) {
            val newAttempts = failedAttempts + 1
            AccountLinks.update({ AccountLinks.id eq linkId }) {
                it[AccountLinks.failedAttempts] = newAttempts
                if (newAttempts >= 5) {
                    it[AccountLinks.verificationCode] = null
                    it[AccountLinks.codeExpiresAt] = null
                }
                it[AccountLinks.updatedAt] = now
            }
            return if (newAttempts >= 5) VerifyResult.TooManyAttempts else VerifyResult.InvalidCode
        }

        val activeCount = AccountLinks
            .selectAll()
            .where {
                (AccountLinks.tenantId eq link[AccountLinks.tenantId]) and
                    (AccountLinks.discordUserId eq link[AccountLinks.discordUserId]) and
                    (AccountLinks.status eq "ACTIVE") and
                    (AccountLinks.minecraftUuid neq link[AccountLinks.minecraftUuid])
            }
            .count()
        if (activeCount >= maxAllowed) return VerifyResult.LimitExceeded

        AccountLinks.update({ AccountLinks.id eq linkId }) {
            it[AccountLinks.status] = "ACTIVE"
            it[AccountLinks.verificationCode] = null
            it[AccountLinks.codeExpiresAt] = null
            it[AccountLinks.verifiedAt] = now
            it[AccountLinks.updatedAt] = now
        }
        return VerifyResult.Success
    }
}
