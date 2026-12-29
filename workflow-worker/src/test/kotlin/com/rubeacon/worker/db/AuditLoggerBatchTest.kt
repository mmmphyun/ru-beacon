package com.rubeacon.worker.db

import com.rubeacon.worker.BaseWorkerIntegrationTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class AuditLoggerBatchTest : BaseWorkerIntegrationTest() {

    private val tenantId = "tenant_audit_batch"

    @BeforeEach
    fun setUp() {
        cleanupData()
        ensureTenant(tenantId)
    }

    @Test
    fun `start 이후 배치 INSERT와 closeAndFlush 및 FK 실패 단건 폴백이 정상 동작해야 한다`() = runBlocking {
        val logger = AuditLogger(batchSize = 10, flushIntervalMs = 200L, maxBufferSize = 100)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        logger.start(scope)
        try {
            // 정상 2건 + 존재하지 않는 tenantId FK 위반 1건
            logger.record(tenantId, "corr_b1", "system", "worker", "EXEC", "SUCCESS", "{}")
            logger.record("nonexistent_tenant_fk", "corr_bad", "system", "worker", "EXEC", "FAILURE", "{}")
            logger.record(tenantId, "corr_b2", "system", "worker", "EXEC", "SUCCESS", "{}")
        } finally {
            logger.closeAndFlush()
            scope.cancel()
        }

        val count = transaction(database) {
            AuditLogs.selectAll().where { AuditLogs.tenantId eq tenantId }.count()
        }
        assertEquals(2L, count, "배치 내 FK 위반 1건이 있어도 정상 2건은 단건 폴백으로 보존되어야 합니다")
    }
}
