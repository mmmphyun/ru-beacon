package com.rubeacon.plugin.listener

import com.rubeacon.common.event.EventEntity
import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.common.transport.ChatRelayPayload
import com.rubeacon.common.transport.WebSocketFrame
import com.rubeacon.plugin.config.RuBeaconConfig
import io.papermc.paper.event.player.AsyncChatEvent
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Chunk
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerAdvancementDoneEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerLevelChangeEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.world.ChunkLoadEvent
import java.time.Instant
import java.util.UUID

/**
 * 블록 채굴 이벤트 페이로드 DTO.
 */
@Serializable
data class BlockBreakPayload(
    val playerUuid: String,
    val playerName: String,
    val blockType: String,
    val world: String,
    val x: Int,
    val y: Int,
    val z: Int
)

/**
 * 몬스터/엔티티 처치 이벤트 페이로드 DTO.
 */
@Serializable
data class EntityKillPayload(
    val playerUuid: String,
    val playerName: String,
    val entityType: String,
    val entityName: String,
    val world: String
)

/**
 * 플레이어 레벨 변경 이벤트 페이로드 DTO.
 */
@Serializable
data class PlayerLevelChangePayload(
    val playerUuid: String,
    val playerName: String,
    val oldLevel: Int,
    val newLevel: Int
)

/**
 * 플레이어 발전 과제 완료 이벤트 페이로드 DTO.
 */
@Serializable
data class PlayerAdvancementPayload(
    val playerUuid: String,
    val playerName: String,
    val advancementId: String
)

/**
 * 플레이어 접속 이벤트 페이로드 DTO (Admin2faMonitorHandler isOp 계약 연동).
 */
@Serializable
data class PlayerJoinPayload(
    val playerUuid: String,
    val playerName: String,
    val world: String,
    val isOp: Boolean
)

/**
 * 플레이어 퇴장 이벤트 페이로드 DTO.
 */
@Serializable
data class PlayerQuitPayload(
    val playerUuid: String,
    val playerName: String,
    val world: String
)

/**
 * 플레이어 사망 이벤트 페이로드 DTO.
 */
@Serializable
data class PlayerDeathPayload(
    val playerUuid: String,
    val playerName: String,
    val deathCause: String,
    val world: String
)

/**
 * Bukkit 게임 이벤트를 가로채 Ru-Beacon 공통 이벤트 봉투(EventEnvelope)로 정규화하는 리스너.
 *
 * docs/EVENT_CONTRACTS.md §1 및 DEC-071 규격을 준수함.
 *
 * @param config 테넌트 및 인스턴스 설정
 * @param onEventGenerated 생성된 WebSocketFrame을 아웃바운드 큐로 전달하는 콜백
 */
class MinecraftEventListener(
    private val configProvider: () -> RuBeaconConfig,
    private val onPlayerQuitCallback: ((UUID) -> Unit)? = null,
    private val onChunkLoadCallback: ((Chunk) -> Unit)? = null,
    private val onEventGenerated: (WebSocketFrame) -> Unit
) : Listener {

    constructor(
        config: RuBeaconConfig,
        onEventGenerated: (WebSocketFrame) -> Unit
    ) : this({ config }, null, null, onEventGenerated)

    companion object {
        private val LEGACY_COLOR_REGEX = Regex("§[0-9A-Fa-fK-Ok-oRrXx]")
        private val CONTROL_CHARS_REGEX = Regex("[\\u0000-\\u001F\\u007F]")
        const val MAX_CHAT_AUTHOR_LENGTH = 64
        const val MAX_CHAT_MESSAGE_LENGTH = 1000
        private const val MAX_DEATH_CAUSE_LENGTH = 256

        fun sanitizeChatText(raw: String, maxLen: Int): String =
            raw.replace(LEGACY_COLOR_REGEX, "")
                .replace("§", "")
                .replace(CONTROL_CHARS_REGEX, " ")
                .trim()
                .take(maxLen)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerLevelChange(event: PlayerLevelChangeEvent) {
        if ("minecraft.player.level_up" !in configProvider().enabledEvents) return
        val player = event.player
        val payloadDto = PlayerLevelChangePayload(
            playerUuid = player.uniqueId.toString(),
            playerName = player.name,
            oldLevel = event.oldLevel,
            newLevel = event.newLevel
        )
        val frame = buildEventFrame(
            eventType = "minecraft.player.level_up",
            player = player,
            idempotencyKey = "mc:lvl:${player.uniqueId}:${event.newLevel}",
            payloadDto = payloadDto
        )
        onEventGenerated(frame)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerAdvancementDone(event: PlayerAdvancementDoneEvent) {
        if ("minecraft.player.advancement_done" !in configProvider().enabledEvents) return
        // 내부 레시피 언락 등 디스플레이가 없는 백그라운드 advancement는 이벤트 발행 대상에서 제외
        if (event.advancement.display == null) return
        val player = event.player
        val payloadDto = PlayerAdvancementPayload(
            playerUuid = player.uniqueId.toString(),
            playerName = player.name,
            advancementId = event.advancement.key.toString()
        )
        val frame = buildEventFrame(
            eventType = "minecraft.player.advancement_done",
            player = player,
            idempotencyKey = "mc:adv:${player.uniqueId}:${event.advancement.key}",
            payloadDto = payloadDto
        )
        onEventGenerated(frame)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockBreak(event: BlockBreakEvent) {
        val cfg = configProvider()
        if ("minecraft.block.break" !in cfg.enabledEvents) return
        val block = event.block
        if (cfg.trackedBlockTypes.isNotEmpty() && block.type.name !in cfg.trackedBlockTypes) return
        val player = event.player
        val payloadDto = BlockBreakPayload(
            playerUuid = player.uniqueId.toString(),
            playerName = player.name,
            blockType = block.type.name,
            world = block.world.name,
            x = block.x,
            y = block.y,
            z = block.z
        )
        val frame = buildEventFrame(
            eventType = "minecraft.block.break",
            player = player,
            idempotencyKey = "mc:brk:${player.uniqueId}:${block.x}_${block.y}_${block.z}:${System.currentTimeMillis()}",
            payloadDto = payloadDto
        )
        onEventGenerated(frame)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityDeath(event: EntityDeathEvent) {
        val cfg = configProvider()
        if ("minecraft.entity.kill" !in cfg.enabledEvents) return
        val killer = event.entity.killer ?: return
        val entity = event.entity
        if (cfg.trackedEntityTypes.isNotEmpty() && entity.type.name !in cfg.trackedEntityTypes) return
        val payloadDto = EntityKillPayload(
            playerUuid = killer.uniqueId.toString(),
            playerName = killer.name,
            entityType = entity.type.name,
            entityName = entity.name,
            world = entity.world.name
        )
        val frame = buildEventFrame(
            eventType = "minecraft.entity.kill",
            player = killer,
            idempotencyKey = "mc:kill:${killer.uniqueId}:${entity.entityId}:${System.currentTimeMillis()}",
            payloadDto = payloadDto
        )
        onEventGenerated(frame)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerJoin(event: PlayerJoinEvent) {
        if ("minecraft.player.joined" !in configProvider().enabledEvents) return
        val player = event.player
        val payloadDto = PlayerJoinPayload(
            playerUuid = player.uniqueId.toString(),
            playerName = player.name,
            world = player.world.name,
            isOp = player.isOp
        )
        val frame = buildEventFrame(
            eventType = "minecraft.player.joined",
            player = player,
            idempotencyKey = "mc:join:${player.uniqueId}:${System.currentTimeMillis()}",
            payloadDto = payloadDto
        )
        onEventGenerated(frame)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerQuit(event: PlayerQuitEvent) {
        val player = event.player
        onPlayerQuitCallback?.invoke(player.uniqueId)
        if ("minecraft.player.left" !in configProvider().enabledEvents) return
        val payloadDto = PlayerQuitPayload(
            playerUuid = player.uniqueId.toString(),
            playerName = player.name,
            world = player.world.name
        )
        val frame = buildEventFrame(
            eventType = "minecraft.player.left",
            player = player,
            idempotencyKey = "mc:quit:${player.uniqueId}:${System.currentTimeMillis()}",
            payloadDto = payloadDto
        )
        onEventGenerated(frame)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerDeath(event: PlayerDeathEvent) {
        if ("minecraft.player.death" !in configProvider().enabledEvents) return
        val player = event.entity
        val rawCause = event.deathMessage()
            ?.let { PlainTextComponentSerializer.plainText().serialize(it) }
            ?.takeIf { it.isNotBlank() }
            ?: player.lastDamageCause?.cause?.name
            ?: "UNKNOWN"
        val payloadDto = PlayerDeathPayload(
            playerUuid = player.uniqueId.toString(),
            playerName = player.name,
            deathCause = sanitizeChatText(rawCause, MAX_DEATH_CAUSE_LENGTH).ifBlank { "UNKNOWN" },
            world = player.world.name
        )
        val frame = buildEventFrame(
            eventType = "minecraft.player.death",
            player = player,
            idempotencyKey = "mc:death:${player.uniqueId}:${System.currentTimeMillis()}",
            payloadDto = payloadDto
        )
        onEventGenerated(frame)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onAsyncChat(event: AsyncChatEvent) {
        val rawMessage = PlainTextComponentSerializer.plainText().serialize(event.message())
        val safeMessage = sanitizeChatText(rawMessage, MAX_CHAT_MESSAGE_LENGTH)
        if (safeMessage.isBlank()) return

        val config = configProvider()
        val safeAuthor = sanitizeChatText(event.player.name, MAX_CHAT_AUTHOR_LENGTH).ifBlank { "Player" }
        val payload = ChatRelayPayload(
            direction = "MC_TO_DISCORD",
            author = safeAuthor,
            message = safeMessage,
            instanceId = config.instanceId
        )
        onEventGenerated(WebSocketFrame.chatRelay(payload = payload, traceId = "chat_${UUID.randomUUID()}"))
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkLoad(event: ChunkLoadEvent) {
        onChunkLoadCallback?.invoke(event.chunk)
    }

    private inline fun <reified T> buildEventFrame(
        eventType: String,
        player: org.bukkit.entity.Player,
        idempotencyKey: String,
        payloadDto: T
    ): WebSocketFrame {
        val now = Instant.now().toString()
        val eventId = "evt_${UUID.randomUUID()}"
        val traceId = "trc_${UUID.randomUUID()}"
        val config = configProvider()
        val envelope = EventEnvelope(
            eventId = eventId,
            eventType = eventType,
            source = "minecraft",
            sourceInstanceId = config.instanceId,
            tenantId = config.tenantId,
            minecraftNetworkId = config.networkId,
            occurredAt = now,
            receivedAt = now,
            correlationId = traceId,
            causationId = null,
            idempotencyKey = idempotencyKey,
            actor = EventEntity(type = "minecraft_player", id = player.uniqueId.toString()),
            subject = EventEntity(type = "minecraft_player", id = player.uniqueId.toString()),
            payload = RuBeaconJson.default.encodeToJsonElement(payloadDto).jsonObject
        )
        return WebSocketFrame.event(envelope)
    }
}
