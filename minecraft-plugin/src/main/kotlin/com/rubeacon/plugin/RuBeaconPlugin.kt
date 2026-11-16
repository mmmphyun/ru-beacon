package com.rubeacon.plugin

import com.rubeacon.common.transport.CommandRequestPayload
import com.rubeacon.common.transport.CommandResponsePayload
import com.rubeacon.common.transport.WebSocketFrame
import com.rubeacon.plugin.client.RuBeaconWebSocketClient
import com.rubeacon.plugin.config.RuBeaconConfig
import com.rubeacon.plugin.listener.MinecraftEventListener
import com.rubeacon.plugin.map.DiscordStatusMapRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.bukkit.plugin.java.JavaPlugin
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.resume

/**
 * Ru-Beacon Paper 마인크래프트 메인 플러그인.
 *
 * DEC-071 및 DEC-072 규격에 따라 비동기 WSS I/O와 메인 틱 동기 명령어 디스패치를 격리 및 보장함.
 * MockBukkit 프록시 서브클래싱 지원을 위해 open 선언됨.
 */
open class RuBeaconPlugin : JavaPlugin() {

    private val pluginJob = SupervisorJob()
    private val pluginScope = CoroutineScope(pluginJob + Dispatchers.IO)

    lateinit var ruConfig: RuBeaconConfig
        private set

    var webSocketClient: RuBeaconWebSocketClient? = null
        private set

    val discordMapRenderer = DiscordStatusMapRenderer()
    private val activeMapViews = java.util.concurrent.CopyOnWriteArrayList<org.bukkit.map.MapView>()

    // 테스트 검증 및 최근 이벤트 디버깅용 아웃바운드 프레임 큐 (최대 50개 유지, 메모리 누수 방지)
    private val outboundQueue = ConcurrentLinkedQueue<WebSocketFrame>()

    companion object {
        private const val MAX_OUTBOUND_HISTORY = 50
    }

    override fun onEnable() {
        saveDefaultConfig()
        ruConfig = loadConfiguration()

        logger.info("[RuBeacon] 플러그인 활성화 중 (Tenant: ${ruConfig.tenantId}, Instance: ${ruConfig.instanceId})")

        // 1. WebSocket 클라이언트 초기화
        webSocketClient = RuBeaconWebSocketClient(
            config = ruConfig,
            scope = pluginScope,
            logger = logger,
            commandHandler = { payload, _ -> executeCommandOnMainTick(payload) },
            discordDeliveredHandler = { payload ->
                logger.info("[RuBeacon] DISCORD_DELIVERED 수신: player=${payload.playerName}, event=${payload.eventType}, rtt=${payload.rttMs}ms, msgId=${payload.messageId}")
                discordMapRenderer.update(payload)
                if (isEnabled && activeMapViews.isNotEmpty()) {
                    server.scheduler.runTask(this, Runnable {
                        activeMapViews.forEach { mapView ->
                            server.onlinePlayers.forEach { it.sendMap(mapView) }
                        }
                    })
                }
            }
        ).apply {
            start()
        }

        // 2. 이벤트 리스너 등록
        val listener = MinecraftEventListener(ruConfig) { frame ->
            enqueueOutboundFrame(frame)
        }
        server.pluginManager.registerEvents(listener, this)

        logger.info("[RuBeacon] 플러그인 활성화 완료.")
    }

    override fun onDisable() {
        logger.info("[RuBeacon] 플러그인 비활성화 중...")
        webSocketClient?.close()
        pluginScope.cancel()
        outboundQueue.clear()
        logger.info("[RuBeacon] 플러그인이 정상적으로 종료되었습니다.")
    }

    /**
     * 외부(이벤트 등)에서 생성된 프레임을 큐에 넣고 WSS 클라이언트로 전달함.
     * 메모리 누수를 방지하기 위해 최대 50개의 최근 프레임만 보관함.
     */
    fun enqueueOutboundFrame(frame: WebSocketFrame) {
        while (outboundQueue.size >= MAX_OUTBOUND_HISTORY) {
            outboundQueue.poll()
        }
        outboundQueue.add(frame)
        webSocketClient?.let { client ->
            pluginScope.launch {
                client.sendFrame(frame)
            }
        }
    }

    /**
     * 테스트 및 모니터링용 아웃바운드 큐 복사본 반환.
     */
    fun getOutboundQueue(): List<WebSocketFrame> = outboundQueue.toList()

    /**
     * WSS에서 수신된 COMMAND_REQ를 메인 틱 루프로 디스패치하여 안전하게 실행함.
     *
     * DEC-071: IllegalStateException: Asynchronous entity track 크래시 원천 방지.
     */
    suspend fun executeCommandOnMainTick(payload: CommandRequestPayload): CommandResponsePayload {
        if (!isEnabled) {
            return CommandResponsePayload(
                requestId = payload.requestId,
                success = false,
                output = "Plugin is disabled"
            )
        }
        return suspendCancellableCoroutine { continuation ->
            if (server.isPrimaryThread) {
                val result = runDispatchCommand(payload)
                continuation.resume(result)
            } else {
                server.scheduler.runTask(this, Runnable {
                    val result = runDispatchCommand(payload)
                    continuation.resume(result)
                })
            }
        }
    }

    private fun runDispatchCommand(payload: CommandRequestPayload): CommandResponsePayload {
        val fullCommand = if (payload.args.isEmpty()) {
            payload.command
        } else {
            "${payload.command} ${payload.args.joinToString(" ")}"
        }

        return try {
            val success = server.dispatchCommand(server.consoleSender, fullCommand)
            CommandResponsePayload(
                requestId = payload.requestId,
                success = success,
                output = if (success) "Executed: $fullCommand" else "Failed to execute: $fullCommand"
            )
        } catch (e: Exception) {
            logger.severe("[RuBeacon] 명령어 실행 중 예외 발생: $fullCommand, error=${e.message}")
            CommandResponsePayload(
                requestId = payload.requestId,
                success = false,
                output = "Error: ${e.message}"
            )
        }
    }

    override fun onCommand(
        sender: org.bukkit.command.CommandSender,
        command: org.bukkit.command.Command,
        label: String,
        args: Array<out String>
    ): Boolean {
        if (!command.name.equals("rubeacon", ignoreCase = true)) return false

        val subCommand = args.firstOrNull()?.lowercase() ?: "status"
        when (subCommand) {
            "status" -> {
                val isConn = webSocketClient?.connected ?: false
                sender.sendMessage("§b[RuBeacon] §fWSS: ${if (isConn) "§aONLINE" else "§cCONNECTING"} §7| §fTenant: §e${ruConfig.tenantId} §7| §fQueue: §a${outboundQueue.size}/$MAX_OUTBOUND_HISTORY")
                return true
            }
            "map" -> {
                val player = sender as? org.bukkit.entity.Player ?: run {
                    sender.sendMessage("[RuBeacon] /rubeacon map 명령어는 플레이어만 사용할 수 있습니다.")
                    return true
                }
                val mapItem = org.bukkit.inventory.ItemStack(org.bukkit.Material.FILLED_MAP)
                val meta = mapItem.itemMeta as? org.bukkit.inventory.meta.MapMeta
                if (meta != null) {
                    val mapView = server.createMap(player.world)
                    mapView.renderers.forEach { mapView.removeRenderer(it) }
                    mapView.addRenderer(discordMapRenderer)
                    activeMapViews.add(mapView)
                    meta.mapView = mapView
                    mapItem.itemMeta = meta
                }
                player.inventory.addItem(mapItem)
                player.sendMessage("§b[RuBeacon] §a디스코드 라이브 피드 지도가 지급되었습니다. 벽면 액자에 장착하십시오.")
                return true
            }
            "wall" -> {
                val player = sender as? org.bukkit.entity.Player ?: run {
                    sender.sendMessage("[RuBeacon] /rubeacon wall 명령어는 플레이어만 사용할 수 있습니다.")
                    return true
                }
                val widthTiles = args.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 5) ?: 3
                val heightTiles = args.getOrNull(2)?.toIntOrNull()?.coerceIn(1, 4) ?: 2
                placeDiscordWall(player, widthTiles, heightTiles)
                return true
            }
            else -> {
                sender.sendMessage("§b[RuBeacon] §f사용법: §e/rubeacon [status|map|wall [가로] [세로]]")
                return true
            }
        }
    }

    private fun placeDiscordWall(player: org.bukkit.entity.Player, widthTiles: Int, heightTiles: Int) {
        val hit = player.rayTraceBlocks(8.0)
        val anchorBlock = hit?.hitBlock
        val face = hit?.hitBlockFace
        if (anchorBlock == null || face == null || face.modY != 0) {
            player.sendMessage("§c[RuBeacon] 벽면 블록(수직 면)을 8칸 이내로 바라본 상태에서 실행하십시오.")
            return
        }

        // 플레이어가 벽을 바라볼 때 좌->우(+col) 방향 벡터 계산
        val (rightX, rightZ) = when (face) {
            org.bukkit.block.BlockFace.SOUTH -> 1 to 0
            org.bukkit.block.BlockFace.NORTH -> -1 to 0
            org.bukkit.block.BlockFace.EAST -> 0 to -1
            org.bukkit.block.BlockFace.WEST -> 0 to 1
            else -> {
                player.sendMessage("§c[RuBeacon] 수직 벽면만 지원합니다.")
                return
            }
        }

        for (col in 0 until widthTiles) {
            for (row in 0 until heightTiles) {
                val wallBlock = anchorBlock.getRelative(col * rightX, row, col * rightZ)
                val frontBlock = wallBlock.getRelative(face)
                if (!wallBlock.type.isSolid || !frontBlock.isPassable) {
                    player.sendMessage("§c[RuBeacon] ${widthTiles}x$heightTiles 벽면 공간이 부족합니다. (좌하단 기준 우측 ${widthTiles}칸, 상단 ${heightTiles}칸 필요)")
                    return
                }
            }
        }

        for (col in 0 until widthTiles) {
            for (row in 0 until heightTiles) {
                val wallBlock = anchorBlock.getRelative(col * rightX, row, col * rightZ)
                val frontBlock = wallBlock.getRelative(face)
                frontBlock.world.getNearbyEntities(frontBlock.location.add(0.5, 0.5, 0.5), 0.5, 0.5, 0.5)
                    .filterIsInstance<org.bukkit.entity.ItemFrame>()
                    .forEach { it.remove() }

                val mapView = server.createMap(player.world)
                mapView.renderers.forEach { mapView.removeRenderer(it) }
                mapView.addRenderer(discordMapRenderer.createTileRenderer(col, row, widthTiles, heightTiles))
                activeMapViews.add(mapView)

                val mapItem = org.bukkit.inventory.ItemStack(org.bukkit.Material.FILLED_MAP).apply {
                    val meta = itemMeta as? org.bukkit.inventory.meta.MapMeta
                    if (meta != null) {
                        meta.mapView = mapView
                        itemMeta = meta
                    }
                }

                val frame = frontBlock.world.spawn(frontBlock.location, org.bukkit.entity.GlowItemFrame::class.java) {
                    it.setFacingDirection(face, true)
                    it.setItem(mapItem, false)
                }
                if (frame.facing != face) {
                    frame.setFacingDirection(face, true)
                }
                player.sendMap(mapView)
            }
        }
        player.sendMessage("§b[RuBeacon] §a${widthTiles}x$heightTiles 디스코드 라이브 월이 설치되었습니다.")
    }

    private fun loadConfiguration(): RuBeaconConfig {
        val cfg = config
        return RuBeaconConfig(
            serverUrl = cfg.getString("server-url") ?: "ws://localhost:8080/ws/minecraft/v1",
            tenantId = cfg.getString("tenant-id") ?: "tenant_default",
            networkId = cfg.getString("network-id") ?: "net_default",
            instanceId = cfg.getString("instance-id") ?: "inst_default",
            instanceToken = cfg.getString("instance-token") ?: "token_default",
            pingIntervalMs = cfg.getLong("ping-interval-ms", 30_000L),
            reconnectInitialDelayMs = cfg.getLong("reconnect-initial-delay-ms", 1_000L),
            reconnectMaxDelayMs = cfg.getLong("reconnect-max-delay-ms", 60_000L),
            enabled = cfg.getBoolean("enabled", true)
        )
    }
}
