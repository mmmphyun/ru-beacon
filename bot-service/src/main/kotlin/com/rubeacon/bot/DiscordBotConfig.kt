package com.rubeacon.bot

/**
 * Discord 봇 및 외부 연동 설정.
 */
data class DiscordBotConfig(
    val token: String = System.getenv("DISCORD_BOT_TOKEN") ?: "",
    val redisHost: String = System.getenv("REDIS_HOST") ?: "localhost",
    val redisPort: Int = System.getenv("REDIS_PORT")?.toIntOrNull() ?: 6379,
    val redisPassword: String = System.getenv("REDIS_PASSWORD") ?: "",
    val defaultTenantId: String = System.getenv("DEFAULT_TENANT_ID") ?: "default-tenant",
    val databaseUrl: String = System.getenv("DATABASE_URL") ?: "",
    val databaseUser: String = System.getenv("DATABASE_USER") ?: "postgres",
    val databasePassword: String = System.getenv("DATABASE_PASSWORD") ?: "",
    val apiBaseUrl: String = System.getenv("API_INTERNAL_URL") ?: "http://localhost:8080",
    val internalServiceSecret: String = System.getenv("INTERNAL_SERVICE_SECRET") ?: "",
    val metricsPort: Int = System.getenv("METRICS_PORT")?.toIntOrNull() ?: 8082
)
