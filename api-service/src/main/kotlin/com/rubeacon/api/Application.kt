package com.rubeacon.api

import com.rubeacon.api.auth.ClientIpResolver
import com.rubeacon.api.auth.DiscordOAuthService
import com.rubeacon.api.auth.UserSession
import com.rubeacon.api.redis.RedisCommandConsumer
import com.rubeacon.api.redis.RedisEventPublisher
import com.rubeacon.api.routes.accountLinkRoutes
import com.rubeacon.api.routes.auditLogRoutes
import com.rubeacon.api.routes.authRoutes
import com.rubeacon.api.routes.eventSimulationRoutes
import com.rubeacon.api.routes.minecraftWebSocketRoutes
import com.rubeacon.api.routes.panelAndChatRoutes
import com.rubeacon.api.routes.telemetryAndFeedbackRoutes
import com.rubeacon.api.routes.tenantRoutes
import com.rubeacon.api.routes.workflowRoutes
import com.rubeacon.api.service.AccountLinkService
import com.rubeacon.api.service.DiscordBotRestService
import com.rubeacon.api.service.InstanceAuthService
import com.rubeacon.api.service.SessionRegistry
import com.rubeacon.common.redis.RedisNamespaces
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.rubeacon.api.service.TokenBucketRateLimiter
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.origin
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.sessions.Sessions
import io.ktor.server.sessions.cookie
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.sessions.SessionTransportTransformerMessageAuthentication
import io.ktor.server.websocket.WebSockets
import java.security.MessageDigest
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics
import io.micrometer.core.instrument.binder.system.ProcessorMetrics
import io.micrometer.prometheus.PrometheusConfig
import io.micrometer.prometheus.PrometheusMeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.apache.commons.pool2.impl.GenericObjectPoolConfig
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.sql.Database
import org.slf4j.LoggerFactory
import redis.clients.jedis.Connection
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.JedisPooled
import java.net.InetSocketAddress
import javax.sql.DataSource

/**
 * HikariCP 커넥션 풀을 생성함 (meterRegistry 전달 시 풀 메트릭 자동 바인딩).
 */
fun createDataSource(
    jdbcUrl: String,
    user: String,
    pass: String,
    meterRegistry: MeterRegistry? = null,
    maxPoolSize: Int = System.getenv("DB_POOL_MAX_SIZE")?.toIntOrNull() ?: 6
): DataSource {
    val config = HikariConfig().apply {
        this.jdbcUrl = jdbcUrl
        this.username = user
        this.password = pass
        this.maximumPoolSize = maxPoolSize.coerceAtLeast(1)
        this.minimumIdle = 1
        this.connectionTimeout = 5_000L
        this.driverClassName = "org.postgresql.Driver"
        this.addDataSourceProperty("reWriteBatchedInserts", "true")
        if (meterRegistry != null) {
            this.metricRegistry = meterRegistry
        }
    }
    return HikariDataSource(config)
}

fun createApiJedisPooled(
    host: String,
    port: Int,
    password: String = System.getenv("REDIS_PASSWORD") ?: "",
    maxTotal: Int = 24
): JedisPooled {
    val poolConfig = GenericObjectPoolConfig<Connection>().apply {
        this.maxTotal = maxTotal
    }
    val clientConfig = DefaultJedisClientConfig.builder().apply {
        if (password.isNotBlank()) {
            password(password)
        }
    }.build()
    return JedisPooled(HostAndPort(host, port), clientConfig, poolConfig)
}

/**
 * Flyway V1 마이그레이션을 실행함.
 */
fun runFlyway(dataSource: DataSource) {
    Flyway.configure()
        .dataSource(dataSource)
        .locations("classpath:db/migration")
        .baselineOnMigrate(true)
        .load()
        .migrate()
}

/**
 * JVM 표준 메트릭이 바인딩된 PrometheusMeterRegistry 생성 헬퍼.
 */
fun createPrometheusRegistry(): PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT).apply {
    ClassLoaderMetrics().bindTo(this)
    JvmMemoryMetrics().bindTo(this)
    JvmGcMetrics().bindTo(this)
    ProcessorMetrics().bindTo(this)
    JvmThreadMetrics().bindTo(this)
}

/**
 * Ktor API Service 메인 모듈.
 */
fun Application.module(
    database: Database,
    jedis: JedisPooled,
    authService: InstanceAuthService = InstanceAuthService(),
    sessionRegistry: SessionRegistry = SessionRegistry(),
    accountLinkService: AccountLinkService = AccountLinkService(),
    redisPublisher: RedisEventPublisher = RedisEventPublisher(jedis),
    sessionSecret: String = System.getenv("SESSION_SECRET") ?: System.getProperty("SESSION_SECRET") ?: "",
    oauthService: DiscordOAuthService = DiscordOAuthService(
        jedis = jedis,
        sessionSecret = sessionSecret.ifBlank { "ru-beacon-local-dev-session" }
    ),
    botRestService: DiscordBotRestService = DiscordBotRestService(jedis),
    rateLimiter: TokenBucketRateLimiter = TokenBucketRateLimiter(jedis),
    tenantRateLimitCapacity: Long = 50L,
    tenantRateLimitRefillRate: Double = 20.0,
    ipRateLimitCapacity: Long = 20L,
    ipRateLimitRefillRate: Double = 10.0,
    wsFrameRateLimitCapacity: Long = 20L,
    wsFrameRateLimitRefillRate: Double = 20.0,
    dailyEventQuotaLimit: Long = 5_000L,
    meterRegistry: PrometheusMeterRegistry = createPrometheusRegistry(),
    enableSimulation: Boolean = System.getenv("ENABLE_SIMULATION")?.toBooleanStrictOrNull() ?: false,
    exposeMetricsOnMainPort: Boolean = !System.getenv("ENVIRONMENT").equals("production", ignoreCase = true) &&
        System.getenv("METRICS_PORT").isNullOrBlank(),
    startRedisCommandConsumer: Boolean = true,
    startStaleReaper: Boolean = true
) {
    val moduleLog = LoggerFactory.getLogger("com.rubeacon.api.Application")
    val isProduction = System.getenv("ENVIRONMENT").equals("production", ignoreCase = true)
    // 프로덕션 환경에서는 환경변수 오설정이 있어도 무인증 시뮬레이션 라우트를 강제 차단함 (L-03)
    val effectiveSimulation = if (isProduction) false else enableSimulation
    val effectiveSessionSecret = when {
        sessionSecret.isNotBlank() -> sessionSecret
        isProduction -> throw IllegalStateException("프로덕션 환경에서는 SESSION_SECRET 환경변수가 필수입니다.")
        else -> {
            moduleLog.warn("SESSION_SECRET 미설정: 비프로덕션 개발용 기본 서명 키를 사용합니다.")
            "ru-beacon-local-dev-session"
        }
    }
    val sessionSignKey = MessageDigest.getInstance("SHA-256")
        .digest("session-hmac:$effectiveSessionSecret".toByteArray(Charsets.UTF_8))

    org.jetbrains.exposed.sql.transactions.TransactionManager.defaultDatabase = database

    install(AutoHeadResponse)

    install(MicrometerMetrics) {
        registry = meterRegistry
    }

    val httpRateLimitRejected = Counter.builder("rubeacon_rate_limit_rejected_total")
        .tag("layer", "http")
        .register(meterRegistry)
    val wsRateLimitRejected = Counter.builder("rubeacon_rate_limit_rejected_total")
        .tag("layer", "ws")
        .register(meterRegistry)
    val dailyQuotaBlocked = Counter.builder("rubeacon_daily_quota_blocked_total")
        .register(meterRegistry)
    Gauge.builder("rubeacon_ws_active_sessions", sessionRegistry) { it.activeCount.toDouble() }
        .register(meterRegistry)
    Gauge.builder("rubeacon_dlq_entries", jedis) {
        runCatching { it.xlen(RedisNamespaces.STREAM_EVENTS_DLQ).toDouble() }.getOrDefault(0.0)
    }.register(meterRegistry)

    install(WebSockets) {
        maxFrameSize = 256 * 1024 // 256KB (일반 NBT/이벤트 수용 및 비인가 대용량 DoS 방어 안전 마진)
    }

    install(ContentNegotiation) {
        json(Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        })
    }

    install(Sessions) {
        cookie<UserSession>("RU_BEACON_SESSION") {
            cookie.path = "/"
            cookie.maxAgeInSeconds = 86400 * 7 // 7일
            cookie.httpOnly = true
            cookie.secure = isProduction
            cookie.extensions["SameSite"] = "Lax"
            transform(SessionTransportTransformerMessageAuthentication(sessionSignKey, "HmacSHA256"))
        }
    }

    intercept(ApplicationCallPipeline.Plugins) {
        val path = call.request.path()
        if (path == "/healthz" || (exposeMetricsOnMainPort && path == "/metrics")) {
            return@intercept
        }

        // 전역 Content-Length 바이트 상한 검사 (H-02: 피드백 멀티파트만 2.3MB 예외)
        val contentLength = call.request.headers["Content-Length"]?.toLongOrNull()
        val isFeedbackMultipart = path == "/api/v1/feedback" &&
            call.request.headers["Content-Type"]?.startsWith("multipart/form-data", ignoreCase = true) == true
        val maxContentBytes = if (isFeedbackMultipart) 2_300_000L else 131_072L
        if (contentLength != null && contentLength > maxContentBytes) {
            call.respondText(
                text = "Payload Too Large",
                status = HttpStatusCode.PayloadTooLarge
            )
            finish()
            return@intercept
        }

        val userId = call.sessions.get<UserSession>()?.discordUserId
        val clientIp = ClientIpResolver.resolve(call)

        // 미인증 X-Tenant-Id 헤더 스푸핑으로 인한 레이트리밋 우회 및 Redis 키 폭주 차단
        val (key, capacity, refillRate) = if (!userId.isNullOrBlank()) {
            Triple("ratelimit:user:$userId", tenantRateLimitCapacity, tenantRateLimitRefillRate)
        } else {
            Triple("ratelimit:ip:$clientIp", ipRateLimitCapacity, ipRateLimitRefillRate)
        }

        val result = rateLimiter.check(key, capacity, refillRate)
        call.response.header("X-RateLimit-Limit", capacity.toString())
        call.response.header("X-RateLimit-Remaining", result.remainingTokens.toString())

        if (!result.allowed) {
            httpRateLimitRejected.increment()
            call.response.header("Retry-After", result.retryAfterSeconds.toString())
            call.respondText(
                text = "Too Many Requests: Rate limit exceeded. Try again in ${result.retryAfterSeconds}s",
                status = HttpStatusCode.TooManyRequests
            )
            finish()
        }
    }

    routing {
        get("/healthz") {
            call.respondText("OK")
        }
        if (exposeMetricsOnMainPort) {
            get("/metrics") {
                call.respond(meterRegistry.scrape())
            }
        }
        authRoutes(oauthService, rateLimiter)
        auditLogRoutes(oauthService)
        minecraftWebSocketRoutes(
            authService = authService,
            sessionRegistry = sessionRegistry,
            redisPublisher = redisPublisher,
            rateLimiter = rateLimiter,
            wsFrameRateLimitCapacity = wsFrameRateLimitCapacity,
            wsFrameRateLimitRefillRate = wsFrameRateLimitRefillRate,
            dailyEventQuotaLimit = dailyEventQuotaLimit,
            onWsRateLimited = { wsRateLimitRejected.increment() },
            onDailyQuotaBlocked = { dailyQuotaBlocked.increment() }
        )
        accountLinkRoutes(
            accountLinkService = accountLinkService,
            authService = authService,
            rateLimiter = rateLimiter,
            onRateLimited = { httpRateLimitRejected.increment() },
            oauthService = oauthService
        )
        workflowRoutes(oauthService, redisPublisher, botRestService = botRestService)
        tenantRoutes(authService, oauthService, botRestService = botRestService)
        panelAndChatRoutes(oauthService, botRestService, redisPublisher, jedis)
        telemetryAndFeedbackRoutes(
            botRestService = botRestService,
            rateLimiter = rateLimiter,
            jedis = jedis,
            oauthService = oauthService,
            onRateLimited = { httpRateLimitRejected.increment() }
        )
        if (effectiveSimulation) {
            eventSimulationRoutes(jedis, redisPublisher)
        }
    }

    if (startRedisCommandConsumer) {
        sessionRegistry.startBroadcastSubscriber(jedis, this)
        val commandConsumer = RedisCommandConsumer(jedis, sessionRegistry)
        val consumerJob = commandConsumer.start(this)

        environment.monitor.subscribe(ApplicationStopped) {
            sessionRegistry.stopBroadcastSubscriber()
            consumerJob.cancel()
        }
    }

    if (startStaleReaper) {
        val reaperJob = launch(Dispatchers.IO) {
            while (isActive) {
                delay(60_000)
                try {
                    authService.reapStaleInstances(jedis)
                } catch (_: Exception) {
                    // 리퍼 예외 격리
                }
            }
        }
        environment.monitor.subscribe(ApplicationStopped) {
            reaperJob.cancel()
        }
    }
}

/**
 * api-service 독립 실행 엔트리포인트.
 */
fun main() {
    val log = LoggerFactory.getLogger("com.rubeacon.api.Main")
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    val jdbcUrl = System.getenv("DATABASE_URL") ?: "jdbc:postgresql://localhost:5432/rubeacon"
    val dbUser = System.getenv("DATABASE_USER") ?: "postgres"
    val dbPass = System.getenv("DATABASE_PASSWORD") ?: "postgres"
    val redisHost = System.getenv("REDIS_HOST") ?: "localhost"
    val redisPort = System.getenv("REDIS_PORT")?.toIntOrNull() ?: 6379

    log.info("API Service 기동 중... (Port: {}, DB: {}, Redis: {}:{})", port, jdbcUrl, redisHost, redisPort)

    val meterRegistry = createPrometheusRegistry()
    val dataSource = createDataSource(jdbcUrl, dbUser, dbPass, meterRegistry)
    runFlyway(dataSource)
    val database = Database.connect(dataSource)
    val jedis = createApiJedisPooled(redisHost, redisPort)
    val metricsPort = System.getenv("METRICS_PORT")?.toIntOrNull()
    val metricsServer = if (metricsPort != null && metricsPort > 0) {
        com.sun.net.httpserver.HttpServer.create(InetSocketAddress("0.0.0.0", metricsPort), 0).apply {
            createContext("/metrics") { exchange ->
                val payload = meterRegistry.scrape().toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
            createContext("/healthz") { exchange ->
                val payload = "OK".toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
            start()
            log.info("내부 전용 Metrics 서버 기동 완료 (Port: {})", metricsPort)
        }
    } else {
        null
    }

    Runtime.getRuntime().addShutdownHook(Thread {
        metricsServer?.stop(1)
        runCatching { jedis.close() }
        runCatching { (dataSource as? AutoCloseable)?.close() }
    })

    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        module(database = database, jedis = jedis, meterRegistry = meterRegistry)
    }.start(wait = true)
}

