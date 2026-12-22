package com.rubeacon.bot

import org.junit.jupiter.api.BeforeAll
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import redis.clients.jedis.JedisPooled
import javax.sql.DataSource

class KGenericContainer(imageName: String) : GenericContainer<KGenericContainer>(DockerImageName.parse(imageName))

@Testcontainers
abstract class BaseBotIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        val redis: KGenericContainer = KGenericContainer("redis:7-alpine")
            .withExposedPorts(6379)

        @Container
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("rubeacon_bot_test")
            .withUsername("test")
            .withPassword("test")

        lateinit var jedis: JedisPooled
        lateinit var dataSource: DataSource
        lateinit var readRepository: BotReadRepository

        @BeforeAll
        @JvmStatic
        fun startContainers() {
            if (!redis.isRunning) redis.start()
            if (!postgres.isRunning) postgres.start()
            jedis = JedisPooled(redis.host, redis.getMappedPort(6379))

            // 테스트 데이터 시딩용 읽기/쓰기 풀로 V1/V2/V3 필수 테이블 초기화 후 읽기 전용 풀로 BotReadRepository 생성
            val adminDs = com.zaxxer.hikari.HikariDataSource(com.zaxxer.hikari.HikariConfig().apply {
                jdbcUrl = postgres.jdbcUrl
                username = postgres.username
                password = postgres.password
                driverClassName = "org.postgresql.Driver"
                maximumPoolSize = 2
            })
            adminDs.connection.use { conn ->
                conn.createStatement().use { st ->
                    st.execute(
                        """
                        CREATE TABLE IF NOT EXISTS tenants (
                            id VARCHAR(64) PRIMARY KEY,
                            name VARCHAR(100) NOT NULL,
                            discord_guild_id VARCHAR(32) NOT NULL UNIQUE,
                            timezone VARCHAR(50) NOT NULL DEFAULT 'Asia/Seoul',
                            max_account_links_per_user INT NOT NULL DEFAULT 2,
                            admin_role_id VARCHAR(32),
                            created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                            updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
                        );
                        CREATE TABLE IF NOT EXISTS chat_relay_configs (
                            tenant_id VARCHAR(64) PRIMARY KEY REFERENCES tenants(id) ON DELETE CASCADE,
                            enabled BOOLEAN NOT NULL DEFAULT FALSE,
                            discord_channel_id VARCHAR(32),
                            mc_format VARCHAR(128) NOT NULL DEFAULT '[Discord] {author}: {message}',
                            discord_format VARCHAR(128) NOT NULL DEFAULT '**[{author}]** {message}',
                            updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
                        );
                        CREATE TABLE IF NOT EXISTS discord_panels (
                            id VARCHAR(64) PRIMARY KEY,
                            tenant_id VARCHAR(64) NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
                            channel_id VARCHAR(32) NOT NULL,
                            message_id VARCHAR(32),
                            title VARCHAR(256) NOT NULL,
                            description TEXT NOT NULL DEFAULT '',
                            embed_color INT NOT NULL DEFAULT 5793266,
                            buttons JSONB NOT NULL DEFAULT '[]'::jsonb,
                            modal_schema JSONB,
                            created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                            updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
                        );
                        """.trimIndent()
                    )
                }
            }
            adminDs.close()

            dataSource = createBotReadDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            readRepository = BotReadRepository(dataSource)
        }

        fun execWriteSql(sql: String) {
            java.sql.DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
                conn.createStatement().use { it.execute(sql) }
            }
        }
    }
}
