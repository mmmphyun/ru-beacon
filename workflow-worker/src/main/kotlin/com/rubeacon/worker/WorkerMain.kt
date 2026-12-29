package com.rubeacon.worker

import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.worker.consumer.RedisStreamsConsumer
import com.rubeacon.worker.db.AuditLogger
import com.rubeacon.worker.engine.Admin2faMonitorHandler
import com.rubeacon.worker.engine.AttendanceReservationExecutor
import com.rubeacon.worker.engine.ConditionBranchExecutor
import com.rubeacon.worker.engine.DagWorkflowDispatcher
import com.rubeacon.worker.engine.DiscordAddRoleExecutor
import com.rubeacon.worker.engine.DiscordOpenModalExecutor
import com.rubeacon.worker.engine.DiscordSendEmbedExecutor
import com.rubeacon.worker.engine.DiscordSendMessageExecutor
import com.rubeacon.worker.engine.MinecraftDispatchCommandExecutor
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.netty.Netty
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics
import io.micrometer.core.instrument.binder.system.ProcessorMetrics
import io.micrometer.prometheus.PrometheusConfig
import io.micrometer.prometheus.PrometheusMeterRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.Database
import org.slf4j.LoggerFactory
import org.apache.commons.pool2.impl.GenericObjectPoolConfig
import redis.clients.jedis.Connection
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.JedisPooled
import javax.sql.DataSource

fun createWorkerDataSource(
    url: String,
    user: String,
    pass: String,
    maxPoolSize: Int = System.getenv("DB_POOL_MAX_SIZE")?.toIntOrNull() ?: 5
): DataSource {
    val config = HikariConfig().apply {
        jdbcUrl = url
        username = user
        password = pass
        driverClassName = "org.postgresql.Driver"
        maximumPoolSize = maxPoolSize.coerceAtLeast(1)
        minimumIdle = 1
        addDataSourceProperty("reWriteBatchedInserts", "true")
    }
    return HikariDataSource(config)
}

fun createWorkerJedisPooled(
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
 * workflow-worker 독립 실행 엔트리포인트.
 */
fun main() {
    val log = LoggerFactory.getLogger("com.rubeacon.worker.WorkerMain")
    val metricsPort = System.getenv("METRICS_PORT")?.toIntOrNull() ?: 8081
    val jdbcUrl = System.getenv("DATABASE_URL") ?: "jdbc:postgresql://localhost:5432/rubeacon"
    val dbUser = System.getenv("DATABASE_USER") ?: "postgres"
    val dbPass = System.getenv("DATABASE_PASSWORD") ?: "postgres"
    val redisHost = System.getenv("REDIS_HOST") ?: "localhost"
    val redisPort = System.getenv("REDIS_PORT")?.toIntOrNull() ?: 6379

    log.info("Workflow Worker 기동 중... (MetricsPort: {}, DB: {}, Redis: {}:{})", metricsPort, jdbcUrl, redisHost, redisPort)

    // 스키마 마이그레이션 소유권은 api-service 단일 지점으로 일원화됨 (C-03).
    val dataSource = createWorkerDataSource(jdbcUrl, dbUser, dbPass)
    val database = Database.connect(dataSource)
    val jedis = createWorkerJedisPooled(redisHost, redisPort)

    val auditLogger = AuditLogger()
    val mcCommandExecutor = MinecraftDispatchCommandExecutor(jedis)
    val discordMessageExecutor = DiscordSendMessageExecutor(jedis)
    val discordEmbedExecutor = DiscordSendEmbedExecutor(jedis)
    val discordAddRoleExecutor = DiscordAddRoleExecutor(jedis)
    val discordOpenModalExecutor = DiscordOpenModalExecutor(jedis)
    val conditionExecutor = ConditionBranchExecutor()
    val attendanceExecutor = AttendanceReservationExecutor(jedis, database)

    val executors = listOf(
        mcCommandExecutor,
        discordMessageExecutor,
        discordEmbedExecutor,
        discordAddRoleExecutor,
        discordOpenModalExecutor,
        conditionExecutor,
        attendanceExecutor
    ).associateBy { it.supportedNodeType }

    val dispatcher = DagWorkflowDispatcher(executors, auditLogger, jedis = jedis, database = database)
    val admin2faMonitorHandler = Admin2faMonitorHandler(database, jedis, auditLogger)
    val json = Json { ignoreUnknownKeys = true }

    val cachedWorkflowLookup = CachedWorkflowLookup(
        database = database,
        json = json,
        maxSize = 10_000,
        expireDuration = java.time.Duration.ofMinutes(5)
    )

    val consumer = RedisStreamsConsumer(
        jedis = jedis,
        dispatcher = dispatcher,
        workflowLookup = { event ->
            cachedWorkflowLookup.lookupAll(event.eventType, event.tenantId, event.payload)
        },
        onEventProcessed = { event ->
            admin2faMonitorHandler.handleIfApplicable(event)
        }
    )
    val workerScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    // Metrics & Health Server
    val meterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT).apply {
        ClassLoaderMetrics().bindTo(this)
        JvmMemoryMetrics().bindTo(this)
        JvmGcMetrics().bindTo(this)
        ProcessorMetrics().bindTo(this)
        JvmThreadMetrics().bindTo(this)
    }

    val server = embeddedServer(Netty, port = metricsPort, host = "0.0.0.0") {
        workerMetricsModule(meterRegistry)
    }

    val invalidationJob = cachedWorkflowLookup.startInvalidationSubscriber(workerScope, jedis)
    auditLogger.start(workerScope)
    val reaperJob = workerScope.launch(Dispatchers.IO) {
        while (isActive) {
            delay(60_000L)
            runCatching { attendanceExecutor.reapExpiredReservations() }
                .onFailure { log.warn("만료 출석 예약 회수 실패: {}", it.message) }
        }
    }

    log.info("공유 스트림({}) 단일 컨슈머 루프 시작", RedisNamespaces.STREAM_EVENTS_ALL)
    val consumerJob = consumer.start(workerScope, RedisNamespaces.STREAM_EVENTS_ALL)

    Runtime.getRuntime().addShutdownHook(Thread {
        log.info("Workflow Worker 안전 종료 중 (Graceful Drain)...")
        cachedWorkflowLookup.stopInvalidationSubscriber()
        runBlocking {
            withTimeoutOrNull(20_000L) {
                consumerJob.cancelAndJoin()
                reaperJob.cancelAndJoin()
                invalidationJob.cancelAndJoin()
            } ?: log.warn("컨슈머 작업 종료 대기 타임아웃(20s), 강제 취소 진행")
            withTimeoutOrNull(5_000L) {
                auditLogger.closeAndFlush()
            } ?: log.warn("감사 로그 플러시 타임아웃(5s)")
            workerScope.cancel()
        }
        server.stop(1000, 3000)
        jedis.close()
        (dataSource as? AutoCloseable)?.close()
        log.info("Workflow Worker 종료 완료")
    })

    server.start(wait = false)
    log.info("Metrics 서버 기동 완료 (포트: {})", metricsPort)

    // 블로킹 대기
    Thread.currentThread().join()
}

/**
 * workflow-worker 헬스체크 및 Prometheus 메트릭 모듈.
 */
fun Application.workerMetricsModule(meterRegistry: PrometheusMeterRegistry) {
    install(MicrometerMetrics) {
        registry = meterRegistry
    }
    routing {
        get("/healthz") {
            call.respondText("OK")
        }
        get("/metrics") {
            call.respond(meterRegistry.scrape())
        }
    }
}


