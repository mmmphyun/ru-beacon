package com.rubeacon.worker

import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

class FlywayMigrationSyncTest : BaseWorkerIntegrationTest() {

    @Test
    fun `workflow-worker Flyway V2 및 V3 마이그레이션이 api-service 스키마와 동기화되어야 한다`() {
        dataSource.connection.use { conn ->
            val meta = conn.metaData

            val adminRoleCol = meta.getColumns(null, null, "tenants", "admin_role_id")
            assertTrue(adminRoleCol.next(), "tenants.admin_role_id 컬럼(V2)이 존재해야 합니다")

            for (table in listOf("funnel_events", "chat_relay_configs", "discord_panels")) {
                val rs = meta.getTables(null, null, table, arrayOf("TABLE"))
                assertTrue(rs.next(), "$table 테이블(V3)이 존재해야 합니다")
            }
        }
    }
}
