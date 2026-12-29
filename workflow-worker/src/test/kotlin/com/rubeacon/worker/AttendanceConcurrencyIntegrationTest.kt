package com.rubeacon.worker

import com.rubeacon.common.event.EventEntity
import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.worker.db.AttendanceQuotas
import com.rubeacon.worker.db.RewardReservations
import com.rubeacon.worker.engine.AttendanceReservationExecutor
import com.rubeacon.worker.engine.NodeResult
import com.rubeacon.worker.engine.WorkflowContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.insertIgnore
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import redis.clients.jedis.JedisPooled
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 2-Tier 분산 동시성 제어 (Redis Admission Control + PostgreSQL 영속화 & 보상 트랜잭션) 통합 테스트.
 */
class AttendanceConcurrencyIntegrationTest : BaseWorkerIntegrationTest() {

    private val tenantId = "tenant_concurrency_test"
    private val rewardDate = LocalDate.now(java.time.ZoneOffset.UTC)

    @BeforeEach
    fun setUp() {
        cleanupData()
        jedis.flushAll()
        ensureTenant(tenantId)
    }

    private fun createTestContext(playerUuid: UUID, correlationId: String): WorkflowContext {
        val event = EventEnvelope(
            eventId = "evt_${UUID.randomUUID().toString().take(12)}",
            eventType = "minecraft.player.attendance",
            source = "minecraft",
            sourceInstanceId = "survival-01",
            tenantId = tenantId,
            occurredAt = "2026-09-10T12:00:00Z",
            receivedAt = "2026-09-10T12:00:01Z",
            correlationId = correlationId,
            idempotencyKey = "idemp_${UUID.randomUUID().toString().take(12)}",
            actor = EventEntity("minecraft_player", playerUuid.toString())
        )
        return WorkflowContext(
            tenantId = tenantId,
            correlationId = correlationId,
            initialEvent = event,
            variables = mapOf("Minecraft_UUID" to playerUuid.toString())
        )
    }

    @Test
    fun `동시성 경합 검증 - N개 정원 동시 요청 시 정확히 N개만 1차 통과 및 DB 저장 성공`() = runBlocking {
        val executor = AttendanceReservationExecutor(jedis)
        val totalLimit = 5
        val concurrentRequests = 30

        val successCount = AtomicInteger(0)
        val quotaExceededCount = AtomicInteger(0)

        val deferreds = (1..concurrentRequests).map {
            async(Dispatchers.IO) {
                val playerUuid = UUID.randomUUID()
                val context = createTestContext(playerUuid, "corr_race_${UUID.randomUUID().toString().take(8)}")
                val inputs = mapOf(
                    "action" to JsonPrimitive("RESERVE"),
                    "total_limit" to JsonPrimitive(totalLimit.toString())
                )

                val result = executor.execute(context, inputs)
                if (result is NodeResult.Success) {
                    successCount.incrementAndGet()
                } else if (result is NodeResult.Failure && result.errorCode == "QUOTA_EXCEEDED") {
                    quotaExceededCount.incrementAndGet()
                }
                Unit
            }
        }

        deferreds.awaitAll()

        // 1. 정확히 N개만 성공
        assertEquals(totalLimit, successCount.get(), "성공 건수는 정원 N과 정확히 일치해야 함")
        assertEquals(concurrentRequests - totalLimit, quotaExceededCount.get(), "초과 건수는 QUOTA_EXCEEDED여야 함")

        // 2. DB 영속화 검증
        transaction(database) {
            val dbReservations = RewardReservations.selectAll().where {
                (RewardReservations.tenantId eq tenantId) and (RewardReservations.rewardDate eq rewardDate)
            }.count()
            assertEquals(totalLimit.toLong(), dbReservations, "DB에 최종 저장된 예약 수는 정확히 N이어야 함")
        }

        // 3. Redis 상태 검증
        val playersKey = AttendanceReservationExecutor.playersKey(tenantId, rewardDate)
        val redisPlayersSize = jedis.scard(playersKey)
        assertEquals(totalLimit.toLong(), redisPlayersSize, "Redis 플레이어 집합 크기는 정확히 N이어야 함")
    }

    @Test
    fun `Fast-Fail 검증 - (N+1)번째 초과 요청 및 중복 요청은 Redis 레벨에서 즉시 차단되어 DB 쿼리가 발생하지 않음`() = runBlocking {
        val executor = AttendanceReservationExecutor(jedis)
        val totalLimit = 2

        val player1 = UUID.randomUUID()
        val player2 = UUID.randomUUID()
        val player3 = UUID.randomUUID()

        val inputs = mapOf(
            "action" to JsonPrimitive("RESERVE"),
            "total_limit" to JsonPrimitive(totalLimit.toString())
        )

        val res1 = executor.execute(createTestContext(player1, "corr_p1"), inputs)
        val res2 = executor.execute(createTestContext(player2, "corr_p2"), inputs)
        assertTrue(res1 is NodeResult.Success)
        assertTrue(res2 is NodeResult.Success)

        // DB에 2건 저장 확인
        var initialDbCount = 0L
        transaction(database) {
            initialDbCount = RewardReservations.selectAll().count()
        }
        assertEquals(2L, initialDbCount)

        // N+1 번째 초과 요청 -> Redis 레벨 Fast-Fail (QUOTA_EXCEEDED)
        val res3 = executor.execute(createTestContext(player3, "corr_p3"), inputs)
        assertTrue(res3 is NodeResult.Failure)
        assertEquals("QUOTA_EXCEEDED", res3.errorCode)

        // 중복 요청 -> Redis 레벨 Fast-Fail (ALREADY_RESERVED)
        val resDup = executor.execute(createTestContext(player1, "corr_p1_dup"), inputs)
        assertTrue(resDup is NodeResult.Failure)
        assertEquals("ALREADY_RESERVED", resDup.errorCode)

        // DB 레코드 수가 전혀 증가하지 않음 검증 (DB 호출 횟수 0회 원칙)
        transaction(database) {
            val currentDbCount = RewardReservations.selectAll().count()
            assertEquals(initialDbCount, currentDbCount, "초과 및 중복 요청 시 DB 레코드가 변동 없어야 함")
        }
    }

    @Test
    fun `중복 차단 검증 - 동일 플레이어가 당일 재요청 시 1차 관문에서 즉시 차단됨`() = runBlocking {
        val executor = AttendanceReservationExecutor(jedis)
        val playerUuid = UUID.randomUUID()

        val context = createTestContext(playerUuid, "corr_dup_test")
        val inputs = mapOf(
            "action" to JsonPrimitive("RESERVE"),
            "total_limit" to JsonPrimitive("10")
        )

        // 1차 성공
        val firstResult = executor.execute(context, inputs)
        assertTrue(firstResult is NodeResult.Success)

        // 2차 중복 시도 -> 차단
        val secondResult = executor.execute(context, inputs)
        assertTrue(secondResult is NodeResult.Failure)
        assertEquals("ALREADY_RESERVED", secondResult.errorCode)

        // Redis & DB 정합성: 1건만 유지
        val playersKey = AttendanceReservationExecutor.playersKey(tenantId, rewardDate)
        val redisCount = jedis.scard(playersKey)
        assertEquals(1L, redisCount)

        transaction(database) {
            val count = RewardReservations.selectAll().where {
                RewardReservations.playerUuid eq playerUuid
            }.count()
            assertEquals(1L, count)
        }
    }

    @Test
    fun `보상 트랜잭션 검증 - DB 저장 실패 시 Redis 선점 카운트가 정상 원복됨`() = runBlocking {
        val executor = AttendanceReservationExecutor(jedis)
        val playerUuid = UUID.randomUUID()

        val inputs = mapOf(
            "action" to JsonPrimitive("RESERVE"),
            "total_limit" to JsonPrimitive("10")
        )

        // 1. 정상 1차 예약 -> DB 및 Redis에 정상 저장
        val firstRes = executor.execute(createTestContext(playerUuid, "corr_pre_existing"), inputs)
        assertTrue(firstRes is NodeResult.Success)

        // 2. Redis 상태만 강제로 초기화 (DB에는 데이터가 남아있으나 Redis에는 없는 상태 시뮬레이션)
        jedis.flushAll()

        // 3. 동일 플레이어가 다시 예약 시도:
        //    - Redis 1차 관문 통과 (Redis 키가 없으므로 카운트 증가 및 Set 추가)
        //    - PostgreSQL 2차 관문에서 uq_reward_reservation_daily 유니크 제약조건 위반으로 Exception 발생
        //    - catch 블록에서 Redis 보상 롤백 수행
        assertFailsWith<Exception> {
            executor.execute(createTestContext(playerUuid, "corr_compensation_test"), inputs)
        }

        // Redis 보상 롤백 확인: 카운터 및 Set에서 완전히 원복되어 카운트는 0이어야 함
        val playersKey = AttendanceReservationExecutor.playersKey(tenantId, rewardDate)
        val countVal = jedis.scard(playersKey)
        val isMember = jedis.sismember(playersKey, playerUuid.toString())

        assertEquals(0L, countVal, "DB 실패 시 Redis 카운트는 0으로 롤백되어야 함")
        assertEquals(false, isMember, "DB 실패 시 Redis 플레이어 Set에서 제거되어야 함")
    }

    @Test
    fun `Fallback 검증 - jedis가 null인 상태에서도 기존 DB 조건부 UPDATE로 안전하게 동작`() = runBlocking {
        val executor = AttendanceReservationExecutor(jedis = null)
        val totalLimit = 2

        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        val p3 = UUID.randomUUID()

        val inputs = mapOf(
            "action" to JsonPrimitive("RESERVE"),
            "total_limit" to JsonPrimitive(totalLimit.toString())
        )

        val r1 = executor.execute(createTestContext(p1, "corr_fb_1"), inputs)
        val r2 = executor.execute(createTestContext(p2, "corr_fb_2"), inputs)
        val r3 = executor.execute(createTestContext(p3, "corr_fb_3"), inputs)
        val rDup = executor.execute(createTestContext(p1, "corr_fb_dup"), inputs)

        assertTrue(r1 is NodeResult.Success)
        assertTrue(r2 is NodeResult.Success)
        assertTrue(r3 is NodeResult.Failure)
        assertEquals("QUOTA_EXCEEDED", r3.errorCode)
        assertTrue(rDup is NodeResult.Failure)
        assertEquals("ALREADY_RESERVED", rDup.errorCode)

        transaction(database) {
            val totalSaved = RewardReservations.selectAll().count()
            assertEquals(2L, totalSaved, "DB에 정상적으로 2명만 예약되어야 함")
        }
    }

    @Test
    fun `Redis 다운 및 타임아웃 장애 시에도 DB 조건부 UPDATE로 무중단 Fallback 동작 검증`() = runBlocking {
        // 유효하지 않은 포트로 연결을 시도하여 Connection/Timeout Exception을 유발하는 Jedis 인스턴스 생성
        val deadJedis = JedisPooled("127.0.0.1", 59999)
        val executor = AttendanceReservationExecutor(deadJedis)
        val totalLimit = 2

        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        val p3 = UUID.randomUUID()

        val inputs = mapOf(
            "action" to JsonPrimitive("RESERVE"),
            "total_limit" to JsonPrimitive(totalLimit.toString())
        )

        // Redis 연결 에러가 발생해도 예외가 전파되지 않고 DB 조건부 UPDATE로 Graceful Fallback 수행
        val r1 = executor.execute(createTestContext(p1, "corr_redis_down_1"), inputs)
        val r2 = executor.execute(createTestContext(p2, "corr_redis_down_2"), inputs)
        val r3 = executor.execute(createTestContext(p3, "corr_redis_down_3"), inputs)
        val rDup = executor.execute(createTestContext(p1, "corr_redis_down_dup"), inputs)

        assertTrue(r1 is NodeResult.Success, "Redis 장애 시 DB Fallback으로 1차 예약 성공해야 함")
        assertTrue(r2 is NodeResult.Success, "Redis 장애 시 DB Fallback으로 2차 예약 성공해야 함")
        assertTrue(r3 is NodeResult.Failure, "Redis 장애 시에도 정원 초과는 DB 조건부 UPDATE에서 QUOTA_EXCEEDED로 차단되어야 함")
        assertEquals("QUOTA_EXCEEDED", r3.errorCode)
        assertTrue(rDup is NodeResult.Failure, "Redis 장애 시에도 중복 예약은 ALREADY_RESERVED로 차단되어야 함")
        assertEquals("ALREADY_RESERVED", rDup.errorCode)

        transaction(database) {
            val totalSaved = RewardReservations.selectAll().count()
            assertEquals(2L, totalSaved, "Redis 장애 상황에서도 DB에는 정확히 2명만 영속화되어야 함")
        }

        deadJedis.close()
    }

    @Test
    fun `이미 COMMITTED 상태인 예약에 대해 중복 COMMIT 호출 시 committedCount가 중복 증가되지 않아야 한다`() = runBlocking {
        val executor = AttendanceReservationExecutor(jedis)
        val playerUuid = UUID.randomUUID()
        val reserveInputs = mapOf(
            "action" to JsonPrimitive("RESERVE"),
            "total_limit" to JsonPrimitive("10")
        )
        val commitInputs = mapOf(
            "action" to JsonPrimitive("COMMIT")
        )

        // 1. 정상 예약 및 1차 커밋
        val rReserve = executor.execute(createTestContext(playerUuid, "corr_commit_1"), reserveInputs)
        assertTrue(rReserve is NodeResult.Success)

        val rCommit1 = executor.execute(createTestContext(playerUuid, "corr_commit_2"), commitInputs)
        assertTrue(rCommit1 is NodeResult.Success)

        // 2. 동일 유저에게 2차 커밋 재시도
        val rCommit2 = executor.execute(createTestContext(playerUuid, "corr_commit_3"), commitInputs)
        assertTrue(rCommit2 is NodeResult.Success)

        // 3. committedCount는 1이어야 하며 2로 부풀려지지 않아야 함
        transaction(database) {
            val quota = AttendanceQuotas.selectAll().where {
                (AttendanceQuotas.tenantId eq tenantId) and (AttendanceQuotas.rewardDate eq rewardDate)
            }.single()
            assertEquals(1, quota[AttendanceQuotas.committedCount], "중복 COMMIT에도 committedCount는 1로 유지되어야 함")
        }
    }

    @Test
    fun `미연동 Discord 유저의 출석 예약 시 랜덤 UUID를 생성하지 않고 ACCOUNT_NOT_LINKED로 거부해야 한다`() = runBlocking {
        val executor = AttendanceReservationExecutor(jedis, database)
        val unlinkedUser = "555666777888999000"
        val event = EventEnvelope(
            eventId = "evt_unlinked",
            eventType = "discord.command.executed",
            source = "discord",
            sourceInstanceId = "bot-01",
            tenantId = tenantId,
            occurredAt = "2026-12-22T00:00:00Z",
            receivedAt = "2026-12-22T00:00:00Z",
            correlationId = "corr_unlinked",
            idempotencyKey = "idemp_unlinked",
            actor = EventEntity("discord_user", unlinkedUser)
        )
        val res = executor.execute(
            WorkflowContext(tenantId, "corr_unlinked", event),
            mapOf("action" to JsonPrimitive("RESERVE"), "total_limit" to JsonPrimitive("10"))
        )
        assertTrue(res is NodeResult.Failure)
        assertEquals("ACCOUNT_NOT_LINKED", res.errorCode)
        assertEquals(0L, jedis.scard(AttendanceReservationExecutor.playersKey(tenantId, rewardDate)))
        transaction(database) {
            assertEquals(0L, RewardReservations.selectAll().count())
        }
    }

    @Test
    fun `연동된 Discord 유저의 2회 출석 시 동일 UUID로 ALREADY_RESERVED 차단 및 RELEASE 시 Redis Set 원복 검증`() = runBlocking {
        val linkedUser = "444555666777888999"
        val linkedUuid = UUID.randomUUID()
        transaction(database) {
            com.rubeacon.worker.db.AccountLinks.insert {
                it[id] = "link_att_1"
                it[com.rubeacon.worker.db.AccountLinks.tenantId] = this@AttendanceConcurrencyIntegrationTest.tenantId
                it[com.rubeacon.worker.db.AccountLinks.discordUserId] = linkedUser
                it[com.rubeacon.worker.db.AccountLinks.minecraftUuid] = linkedUuid
                it[com.rubeacon.worker.db.AccountLinks.minecraftUsername] = "AttPlayer"
                it[com.rubeacon.worker.db.AccountLinks.status] = "ACTIVE"
                it[com.rubeacon.worker.db.AccountLinks.verifiedAt] = OffsetDateTime.now()
            }
        }
        val executor = AttendanceReservationExecutor(jedis, database)
        val event = EventEnvelope(
            eventId = "evt_linked_1",
            eventType = "discord.button.clicked",
            source = "discord",
            sourceInstanceId = "bot-01",
            tenantId = tenantId,
            occurredAt = "2026-12-22T00:00:00Z",
            receivedAt = "2026-12-22T00:00:00Z",
            correlationId = "corr_linked_1",
            idempotencyKey = "idemp_linked_1",
            actor = EventEntity("discord_user", linkedUser)
        )
        val r1 = executor.execute(WorkflowContext(tenantId, "corr_linked_1", event), mapOf("action" to JsonPrimitive("RESERVE"), "total_limit" to JsonPrimitive("5")))
        assertTrue(r1 is NodeResult.Success)
        val r2 = executor.execute(WorkflowContext(tenantId, "corr_linked_2", event.copy(correlationId = "corr_linked_2")), mapOf("action" to JsonPrimitive("RESERVE"), "total_limit" to JsonPrimitive("5")))
        assertTrue(r2 is NodeResult.Failure)
        assertEquals("ALREADY_RESERVED", r2.errorCode)

        val rel = executor.execute(WorkflowContext(tenantId, "corr_linked_3", event.copy(correlationId = "corr_linked_3")), mapOf("action" to JsonPrimitive("RELEASE")))
        assertTrue(rel is NodeResult.Success)
        assertEquals(0L, jedis.scard(AttendanceReservationExecutor.playersKey(tenantId, rewardDate)))
    }

    @Test
    fun `Discord 이벤트에 variables Minecraft_UUID를 사전 주입해도 미연동 유저는 ACCOUNT_NOT_LINKED로 차단되어야 한다`() = runBlocking {
        val executor = AttendanceReservationExecutor(jedis, database)
        val unlinkedUser = "777666555444333222"
        val event = EventEnvelope(
            eventId = "evt_spoof_uuid",
            eventType = "discord.button.clicked",
            source = "discord",
            sourceInstanceId = "bot-01",
            tenantId = tenantId,
            occurredAt = "2026-12-22T00:00:00Z",
            receivedAt = "2026-12-22T00:00:00Z",
            correlationId = "corr_spoof_uuid",
            idempotencyKey = "idemp_spoof_uuid",
            actor = EventEntity("discord_user", unlinkedUser)
        )
        val spoofedCtx = WorkflowContext(
            tenantId = tenantId,
            correlationId = "corr_spoof_uuid",
            initialEvent = event,
            variables = mapOf("Minecraft_UUID" to UUID.randomUUID().toString())
        )
        val res = executor.execute(spoofedCtx, mapOf("action" to JsonPrimitive("RESERVE"), "total_limit" to JsonPrimitive("5")))
        assertTrue(res is NodeResult.Failure)
        assertEquals("ACCOUNT_NOT_LINKED", res.errorCode)
        assertEquals(0L, jedis.scard(AttendanceReservationExecutor.playersKey(tenantId, rewardDate)))
    }

    @Test
    fun `DB 쿼터 소진(updatedRows == 0) 시 Redis 선점 Set이 트랜잭션 외부에서 원복되어야 한다`() = runBlocking {
        val executor = AttendanceReservationExecutor(jedis, database)
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        // DB에는 이미 total_limit=1, reserved_count=1인 상태
        transaction(database) {
            AttendanceQuotas.insert {
                it[id] = "quota_${this@AttendanceConcurrencyIntegrationTest.tenantId}_${this@AttendanceConcurrencyIntegrationTest.rewardDate}"
                it[AttendanceQuotas.tenantId] = this@AttendanceConcurrencyIntegrationTest.tenantId
                it[rewardDate] = this@AttendanceConcurrencyIntegrationTest.rewardDate
                it[totalLimit] = 1
                it[reservedCount] = 1
                it[committedCount] = 0
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
        val res = executor.execute(
            createTestContext(p2, "corr_db_full"),
            mapOf("action" to JsonPrimitive("RESERVE"), "total_limit" to JsonPrimitive("1"))
        )
        assertTrue(res is NodeResult.Failure)
        assertEquals("QUOTA_EXCEEDED", res.errorCode)
        assertEquals(false, jedis.sismember(AttendanceReservationExecutor.playersKey(tenantId, rewardDate), p2.toString()))
        assertEquals(0L, jedis.scard(AttendanceReservationExecutor.playersKey(tenantId, rewardDate)))
        assertTrue(p1 != p2)
    }

    @Test
    fun `reapExpiredReservations는 만료된 RESERVED 행을 RELEASED로 회수하고 쿼터와 Redis Set을 복구해야 한다`() = runBlocking {
        val executor = AttendanceReservationExecutor(jedis, database)
        val expiredPlayer = UUID.randomUUID()
        val activePlayer = UUID.randomUUID()
        val playersKey = AttendanceReservationExecutor.playersKey(tenantId, rewardDate)

        // 두 플레이어 모두 정상 예약 후 expiredPlayer만 expires_at을 과거로 변경
        assertTrue(
            executor.execute(
                createTestContext(expiredPlayer, "corr_reap_exp"),
                mapOf("action" to JsonPrimitive("RESERVE"), "total_limit" to JsonPrimitive("5"))
            ) is NodeResult.Success
        )
        assertTrue(
            executor.execute(
                createTestContext(activePlayer, "corr_reap_act"),
                mapOf("action" to JsonPrimitive("RESERVE"), "total_limit" to JsonPrimitive("5"))
            ) is NodeResult.Success
        )
        transaction(database) {
            exec(
                "UPDATE reward_reservations SET expires_at = ? WHERE tenant_id = ? AND player_uuid = ?",
                listOf(
                    org.jetbrains.exposed.sql.javatime.JavaOffsetDateTimeColumnType() to OffsetDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(10),
                    org.jetbrains.exposed.sql.VarCharColumnType(64) to tenantId,
                    org.jetbrains.exposed.sql.UUIDColumnType() to expiredPlayer
                )
            )
        }

        val reaped = executor.reapExpiredReservations()
        assertEquals(1, reaped)

        val quota = transaction(database) {
            AttendanceQuotas.selectAll().where {
                (AttendanceQuotas.tenantId eq tenantId) and (AttendanceQuotas.rewardDate eq rewardDate)
            }.single()
        }
        assertEquals(1, quota[AttendanceQuotas.reservedCount])
        assertEquals(false, jedis.sismember(playersKey, expiredPlayer.toString()))
        assertEquals(true, jedis.sismember(playersKey, activePlayer.toString()))
    }
}
