package com.rubeacon.bot

import com.rubeacon.bot.consumer.DiscordActionConsumer
import com.rubeacon.bot.consumer.DiscordSendSpec
import com.rubeacon.bot.consumer.KordDiscordRestPort
import dev.kord.common.entity.TextInputStyle
import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.modal
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.event.gateway.ReadyEvent
import dev.kord.core.event.interaction.ButtonInteractionCreateEvent
import dev.kord.core.event.interaction.ChatInputCommandInteractionCreateEvent
import dev.kord.core.event.interaction.ModalSubmitInteractionCreateEvent
import dev.kord.core.event.message.MessageCreateEvent
import dev.kord.core.on
import dev.kord.gateway.Intent
import dev.kord.gateway.PrivilegedIntent
import dev.kord.rest.builder.interaction.string
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import javax.sql.DataSource

/**
 * Kord 라이브러리 기반 Discord Gateway 봇 수명주기 및 인터랙션 디스패처.
 */
class RuBeaconBot(
    val config: DiscordBotConfig,
    val publisher: DiscordEventPublisher,
    val jedis: JedisPooled? = null,
    val readRepository: BotReadRepository? = null,
    val accountLinkClient: AccountLinkApiClient = AccountLinkApiClient(config.apiBaseUrl, config.internalServiceSecret)
) {
    private val log = LoggerFactory.getLogger(RuBeaconBot::class.java)
    private val botScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val resolver = GuildTenantResolver(jedis, readRepository)
    val metricsServer = BotMetricsServer(config.metricsPort)

    var kord: Kord? = null
        private set
    var actionConsumer: DiscordActionConsumer? = null
        private set
    var chatRelayBridge: ChatRelayBridge? = null
        private set
    private var chatRelayJob: Job? = null

    suspend fun start() {
        runCatching { metricsServer.start() }
            .onFailure { log.warn("BotMetricsServer 기동 실패: {}", it.message) }

        if (config.token.isBlank()) {
            log.warn("DISCORD_BOT_TOKEN이 설정되지 않아 Kord Gateway 연결을 건너뜁니다.")
            return
        }

        val kordInstance = Kord(config.token)
        this.kord = kordInstance
        val restPort = KordDiscordRestPort(kordInstance)

        val relayBridge = ChatRelayBridge(
            jedis = jedis,
            resolver = resolver,
            sendToDiscord = { channelId, content ->
                restPort.sendMessage(DiscordSendSpec(channelId = channelId, content = content))
            },
            onRelayed = { metricsServer.chatRelayCounter.increment() },
            onRateLimited = { metricsServer.discord429Counter.increment() }
        )
        this.chatRelayBridge = relayBridge

        registerListeners(kordInstance)

        if (jedis != null) {
            val consumer = DiscordActionConsumer(
                jedis = jedis,
                kord = kordInstance,
                resolver = resolver,
                restPort = restPort,
                onRateLimited = { metricsServer.discord429Counter.increment() },
                onDlq = { metricsServer.dlqCounter.increment() },
                onThrottled = { metricsServer.throttledCounter.increment() }
            )
            this.actionConsumer = consumer
            consumer.start(botScope)
            chatRelayJob = relayBridge.startSubscriber(botScope)
        }

        @OptIn(PrivilegedIntent::class)
        kordInstance.login {
            intents += Intent.GuildMessages
            intents += Intent.MessageContent
        }
    }

    suspend fun registerGlobalCommands(kordInstance: Kord) {
        try {
            kordInstance.createGlobalChatInputCommand("verify", "마인크래프트 계정을 디스코드와 연동합니다.") {
                string("code", "인게임에서 발급받은 6자리 인증 코드") { required = true }
            }
            kordInstance.createGlobalChatInputCommand("attend", "오늘의 마인크래프트 일일 출석 체크를 진행합니다.")
        } catch (e: Exception) {
            log.error("글로벌 슬래시 명령어 등록 실패: {}", e.message, e)
        }
    }

    fun registerListeners(kordInstance: Kord) {
        kordInstance.on<ReadyEvent> {
            log.info("Discord Bot Ready 완료: tag={}", kordInstance.getSelf().tag)
            registerGlobalCommands(kordInstance)
        }

        kordInstance.on<ChatInputCommandInteractionCreateEvent> {
            val command = interaction.command
            val commandName = command.rootName
            val userId = interaction.user.id.toString()
            val guildId = interaction.data.guildId.value?.toString()
            val interactionId = interaction.id.toString()

            try {
                val deferred = interaction.deferEphemeralResponse()
                val tenantId = resolver.resolveTenantId(guildId)
                if (tenantId == null) {
                    deferred.respond { content = DiscordResponseRenderer.guildNotRegistered() }
                    return@on
                }
                if (!publisher.tryAcquireInteractionCooldown(tenantId, userId, cooldownSec = 3L)) {
                    deferred.respond { content = DiscordResponseRenderer.error("요청이 너무 빠릅니다. 잠시 후 다시 시도해 주세요.") }
                    return@on
                }

                when (commandName) {
                    "verify" -> {
                        val code = command.strings["code"]?.trim() ?: ""
                        val res = accountLinkClient.verify(tenantId, userId, code)
                        if (res.status == VerifyLinkStatus.SUCCESS) {
                            publisher.publish(
                                DiscordEventNormalizer.normalizeCommand(tenantId, userId, "verify", emptyMap(), interactionId)
                            )
                        }
                        deferred.respond { content = DiscordResponseRenderer.verifyResult(res.status) }
                    }
                    "attend" -> {
                        publisher.publish(DiscordEventNormalizer.normalizeCommand(tenantId, userId, "attend", interactionId = interactionId))
                        deferred.respond { content = DiscordResponseRenderer.attendanceRequested(userId) }
                    }
                    else -> deferred.respond { content = DiscordResponseRenderer.error("알 수 없는 명령어입니다: /$commandName") }
                }
            } catch (e: Exception) {
                log.error("[corr_discord_{}] 슬래시 커맨드 처리 실패: {}", interactionId, e.message, e)
            }
        }

        // 버튼 클릭: Discord API 규격상 모달 팝업은 반드시 deferEphemeralResponse() 호출 전에 수행
        kordInstance.on<ButtonInteractionCreateEvent> {
            val customId = interaction.componentId
            val userId = interaction.user.id.toString()
            val guildId = interaction.data.guildId.value?.toString()
            val interactionId = interaction.id.toString()
            val messageId = interaction.message.id.toString()

            try {
                val tenantId = resolver.resolveTenantId(guildId)
                if (tenantId == null) {
                    interaction.deferEphemeralResponse().respond { content = DiscordResponseRenderer.guildNotRegistered() }
                    return@on
                }
                if (!publisher.tryAcquireInteractionCooldown(tenantId, userId, cooldownSec = 2L)) {
                    interaction.deferEphemeralResponse().respond { content = DiscordResponseRenderer.error("요청이 너무 빠릅니다. 잠시 후 다시 시도해 주세요.") }
                    return@on
                }

                val modalSchema = resolver.resolveModalSchema(tenantId, customId, messageId)
                if (modalSchema != null) {
                    interaction.modal(modalSchema.title.take(45), modalSchema.customId) {
                        modalSchema.fields.take(5).forEach { field ->
                            actionRow {
                                val style = if (field.style.equals("PARAGRAPH", ignoreCase = true)) {
                                    TextInputStyle.Paragraph
                                } else {
                                    TextInputStyle.Short
                                }
                                textInput(style, field.customId, field.label.take(45)) {
                                    required = field.required
                                }
                            }
                        }
                    }
                    botScope.launch(Dispatchers.IO) {
                        publisher.publish(DiscordEventNormalizer.normalizeButton(tenantId, userId, customId, messageId, interactionId))
                    }
                    return@on
                }

                val deferred = interaction.deferEphemeralResponse()
                publisher.publish(DiscordEventNormalizer.normalizeButton(tenantId, userId, customId, messageId, interactionId))
                val responseMessage = when {
                    customId.startsWith("attend_claim_btn") -> DiscordResponseRenderer.attendanceRequested(userId)
                    customId.startsWith("reward_claim_btn") -> DiscordResponseRenderer.rewardClaimRequested(userId, customId.substringAfter(":", ""))
                    else -> DiscordResponseRenderer.interactionAcknowledged(customId)
                }
                deferred.respond { content = responseMessage }
            } catch (e: Exception) {
                log.error("[corr_discord_{}] 버튼 인터랙션 처리 실패: {}", interactionId, e.message, e)
            }
        }

        kordInstance.on<ModalSubmitInteractionCreateEvent> {
            val modalId = interaction.modalId
            val userId = interaction.user.id.toString()
            val guildId = interaction.data.guildId.value?.toString()
            val interactionId = interaction.id.toString()
            val textInputs = interaction.textInputs.mapValues { it.value.value ?: "" }

            try {
                val deferred = interaction.deferEphemeralResponse()
                val tenantId = resolver.resolveTenantId(guildId)
                if (tenantId == null) {
                    deferred.respond { content = DiscordResponseRenderer.guildNotRegistered() }
                    return@on
                }
                if (!publisher.tryAcquireInteractionCooldown(tenantId, userId, cooldownSec = 3L)) {
                    deferred.respond { content = DiscordResponseRenderer.error("요청이 너무 빠릅니다. 잠시 후 다시 시도해 주세요.") }
                    return@on
                }
                publisher.publish(DiscordEventNormalizer.normalizeModal(tenantId, userId, modalId, textInputs, interactionId))
                deferred.respond { content = DiscordResponseRenderer.interactionAcknowledged(modalId) }
            } catch (e: Exception) {
                log.error("[corr_discord_{}] 모달 제출 처리 실패: {}", interactionId, e.message, e)
            }
        }

        kordInstance.on<MessageCreateEvent> {
            val bridge = chatRelayBridge ?: return@on
            val msg = message
            val author = msg.author
            bridge.handleDiscordMessage(
                guildId = guildId?.toString(),
                channelId = msg.channelId.toString(),
                authorId = author?.id?.toString(),
                authorName = author?.username ?: "DiscordUser",
                isBot = author?.isBot == true,
                isWebhook = msg.webhookId != null,
                selfBotId = kordInstance.selfId.toString(),
                content = msg.content
            )
        }
    }

    suspend fun shutdown() {
        log.info("RuBeaconBot 안전 종료 시작...")
        chatRelayBridge?.close()
        chatRelayJob?.cancel()
        actionConsumer?.stop()
        metricsServer.stop()
        botScope.cancel()
        kord?.shutdown()
        jedis?.close()
    }
}

fun createBotJedisPooled(
    host: String,
    port: Int,
    password: String = "",
    maxTotal: Int = 20
): JedisPooled {
    val poolConfig = org.apache.commons.pool2.impl.GenericObjectPoolConfig<redis.clients.jedis.Connection>().apply {
        this.maxTotal = maxTotal
    }
    val clientConfig = redis.clients.jedis.DefaultJedisClientConfig.builder().apply {
        if (password.isNotBlank()) password(password)
    }.build()
    return JedisPooled(redis.clients.jedis.HostAndPort(host, port), clientConfig, poolConfig)
}

suspend fun main() {
    val config = DiscordBotConfig()
    val jedis = runCatching { createBotJedisPooled(config.redisHost, config.redisPort, config.redisPassword) }.getOrNull()
    var dataSource: DataSource? = null
    val readRepository = if (config.databaseUrl.isNotBlank() && config.databasePassword.isNotBlank()) {
        runCatching {
            createBotReadDataSource(config.databaseUrl, config.databaseUser, config.databasePassword).also {
                dataSource = it
            }
        }.onFailure {
            LoggerFactory.getLogger("Main").warn("봇 읽기 DB 연결 실패 (Redis 전용 폴백): {}", it.message)
        }.getOrNull()?.let { BotReadRepository(it) }
    } else null

    val bot = RuBeaconBot(config, DiscordEventPublisher(jedis), jedis, readRepository)
    Runtime.getRuntime().addShutdownHook(Thread {
        kotlinx.coroutines.runBlocking {
            bot.shutdown()
            (dataSource as? AutoCloseable)?.close()
        }
    })
    bot.start()
}
