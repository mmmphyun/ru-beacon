package com.rubeacon.worker

import org.junit.jupiter.api.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlywayMigrationSyncTest : BaseWorkerIntegrationTest() {

    @Test
    fun `workflow-worker는 중복 마이그레이션을 보유하지 않고 api-service V1-V4 스키마로 검증되어야 한다`() {
        assertNull(
            javaClass.classLoader.getResource("db/migration/V1__init_schema.sql"),
            "workflow-worker 리소스에 중복 V1 마이그레이션이 남아있으면 안 됩니다 (C-03)"
        )

        dataSource.connection.use { conn ->
            val meta = conn.metaData

            val adminRoleCol = meta.getColumns(null, null, "tenants", "admin_role_id")
            assertTrue(adminRoleCol.next(), "tenants.admin_role_id 컬럼(V2)이 존재해야 합니다")

            for (table in listOf("funnel_events", "chat_relay_configs", "discord_panels", "beta_feedback")) {
                val rs = meta.getTables(null, null, table, arrayOf("TABLE"))
                assertTrue(rs.next(), "$table 테이블(V3/V4)이 존재해야 합니다")
            }
        }
    }
}
