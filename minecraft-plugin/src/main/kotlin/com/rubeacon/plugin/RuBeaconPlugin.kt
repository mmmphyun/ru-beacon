package com.rubeacon.plugin

import com.rubeacon.common.transport.ChatRelayPayload
import com.rubeacon.common.transport.CommandRequestPayload
import com.rubeacon.common.transport.CommandResponsePayload
import com.rubeacon.common.transport.WebSocketFrame
import com.rubeacon.plugin.client.AccountVerifyHttpClient
import com.rubeacon.plugin.client.RuBeaconWebSocketClient
import com.rubeacon.plugin.config.RuBeaconConfig
import com.rubeacon.plugin.listener.MinecraftEventListener
import com.rubeacon.plugin.map.DiscordStatusMapRenderer
import com.rubeacon.plugin.map.WallEntryState
import com.rubeacon.plugin.map.WallStateStore
import com.rubeacon.plugin.map.WallTileState
import com.rubeacon.plugin.security.LocalCommandGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.map.MapView
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume

/**
 * Ru-Beacon Paper 마인크래프트 메인 플러그인.
 *
 * DEC-071/DEC-072/DEC-083 규격에 따라 비동기 WSS I/O와 메인 틱 동기 명령어 디스패치를 격리하고
 * 로컬 위험 명령 하드 차단·allowlist·extra-blocklist 및 /rubeacon reload|verify를 제공함.
 * MockBukkit 프록시 서브클래싱 지원을 위해 open 선언됨.
 */
open class RuBeaconPlugin : JavaPlugin() {

    private val pluginJob = SupervisorJob()
    private val pluginScope = CoroutineScope(pluginJob + Dispatchers.IO)

    @Volatile
    lateinit var ruConfig: RuBeaconConfig
        private set

    @Volatile
    var commandGuard: LocalCommandGuard = LocalCommandGuard()
        private set

    @Volatile
    var webSocketClient: RuBeaconWebSocketClient? = null
        private set

    internal var accountVerifyClient: AccountVerifyHttpClient = AccountVerifyHttpClient()
    internal val verifyCooldowns = ConcurrentHashMap<UUID, Long>()

    private data class ActiveMapBinding(
        val mapView: MapView,
        val worldName: String,
        val x: Double,
        val y: Double,
        val z: Double,
        val isWall: Boolean
    )

    private data class ChunkKey(val world: String, val x: Int, val z: Int)

    val discordMapRenderer = DiscordStatusMapRenderer()
    private val activeMapBindings = ConcurrentHashMap<Int, ActiveMapBinding>()
    private val wallEntries = mutableListOf<WallEntryState>()
    private val pendingChunkVerifications = ConcurrentHashMap<ChunkKey, CopyOnWriteArrayList<WallTileState>>()
    private val wallSaveMutex = Mutex()

    @Volatile
    private var wallStateVersion = 0L
    @Volatile
    private var savedWallStateVersion = 0L
    internal lateinit var wallStateStore: WallStateStore
    internal var glowFrameVerifier: (World, Int, Int, Int, Int) -> Boolean = ::hasGlowItemFrameAt

    // 테스트 검증 및 최근 이벤트 디버깅용 아웃바운드 프레임 큐 (최대 50개 유지, 메모리 누수 방지)
    private val outboundQueue = ConcurrentLinkedQueue<WebSocketFrame>()

    companion object {
        private const val MAX_OUTBOUND_HISTORY = 50
        private const val MAX_SINGLE_MAP_BINDINGS = 32
        private const val MAX_VERIFY_COOLDOWN_ENTRIES = 10_000
        private const val VERIFY_COOLDOWN_MS = 5_000L
        private const val WALL_SEND_MAP_RADIUS_SQUARED = 64.0 * 64.0
        private val VERIFY_CODE_REGEX = Regex("^[A-Za-z0-9]{4,16}$")
        private const val PERM_ADMIN = "rubeacon.admin"
        private const val PERM_VERIFY = "rubeacon.verify"
    }

    override fun onEnable() {
        saveDefaultConfig()
        applyConfig(loadConfiguration())
        wallStateStore = WallStateStore(File(dataFolder, "wall-state.yml"), logger)

        logger.info("[RuBeacon] 플러그인 활성화 중 (Tenant: ${ruConfig.tenantId}, Instance: ${ruConfig.instanceId})")

        // 1. WebSocket 클라이언트 초기화
        webSocketClient = createWebSocketClient(ruConfig).apply { start() }

        // 2. 이벤트 리스너 등록 (동적 configProvider로 reload 시 중복 등록 없이 즉시 반영)
        val listener = MinecraftEventListener(
            configProvider = { ruConfig },
            onPlayerQuitCallback = { uuid -> verifyCooldowns.remove(uuid) },
            onChunkLoadCallback = { chunk -> handleChunkLoad(chunk) }
        ) { frame ->
            enqueueOutboundFrame(frame)
        }
        server.pluginManager.registerEvents(listener, this)

        // 3. 저장된 3x2 지도 월 복원 (청크 강제 로드 없이 mapId 즉시 재바인딩)
        restoreWallsFromState()

        logger.info("[RuBeacon] 플러그인 활성화 완료.")
    }

    override fun onDisable() {
        logger.info("[RuBeacon] 플러그인 비활성화 중...")
        if (::wallStateStore.isInitialized) {
            runBlocking {
                wallSaveMutex.withLock {
                    if (wallStateVersion > savedWallStateVersion) {
                        val targetVer = wallStateVersion
                        wallStateStore.save(snapshotWallEntries())
                        savedWallStateVersion = targetVer
                    }
                }
            }
        }
        webSocketClient?.close()
        pluginScope.cancel()
        outboundQueue.clear()
        verifyCooldowns.clear()
        activeMapBindings.clear()
        pendingChunkVerifications.clear()
        logger.info("[RuBeacon] 플러그인이 정상적으로 종료되었습니다.")
    }

    private fun applyConfig(newConfig: RuBeaconConfig) {
        ruConfig = newConfig
        commandGuard = LocalCommandGuard(
            allowlist = newConfig.commandAllowlist,
            extraBlocklist = newConfig.commandExtraBlocklist,
            blockTargetSelectors = newConfig.blockTargetSelectors
        )
    }

    private fun createWebSocketClient(cfg: RuBeaconConfig): RuBeaconWebSocketClient =
        RuBeaconWebSocketClient(
            config = cfg,
            scope = pluginScope,
            logger = logger,
            commandHandler = { payload, _ -> executeCommandOnMainTick(payload) },
            discordDeliveredHandler = { payload ->
                logger.info("[RuBeacon] DISCORD_DELIVERED 수신: player=${payload.playerName}, event=${payload.eventType}, rtt=${payload.rttMs}ms, msgId=${payload.messageId}")
                val wallDims = synchronized(wallEntries) {
                    wallEntries.map { it.widthTiles to it.heightTiles }.toSet()
                }
                pluginScope.launch(kotlinx.coroutines.Dispatchers.Default) {
                    discordMapRenderer.preRenderAndSwap(payload, wallDims)
                    if (isEnabled && activeMapBindings.isNotEmpty()) {
                        server.scheduler.runTask(this@RuBeaconPlugin, Runnable {
                            broadcastMapUpdatesToNearbyPlayers()
                        })
                    }
                }
            },
            chatRelayHandler = { payload -> handleInboundChatRelay(payload) }
        )

    /**
     * Discord에서 릴레이된 인바운드 채팅을 정제해 순수 Adventure `Component.text`로 메인 틱 브로드캐스트함.
     * MiniMessage 태그 및 레거시 `§` 서식 코드를 해석하지 않고 평문으로 렌더링함.
     */
    internal fun handleInboundChatRelay(payload: ChatRelayPayload) {
        if (!isEnabled || payload.direction != "DISCORD_TO_MC") return
        val safeAuthor = MinecraftEventListener.sanitizeChatText(
            payload.author,
            MinecraftEventListener.MAX_CHAT_AUTHOR_LENGTH
        ).ifBlank { "DiscordUser" }
        val safeMessage = MinecraftEventListener.sanitizeChatText(
            payload.message,
            MinecraftEventListener.MAX_CHAT_MESSAGE_LENGTH
        )
        if (safeMessage.isBlank()) return

        val component = if (safeMessage.startsWith("[Discord] $safeAuthor:")) {
            Component.text(safeMessage, NamedTextColor.AQUA)
        } else {
            Component.text("[Discord] ", NamedTextColor.BLUE)
                .append(Component.text("$safeAuthor: ", NamedTextColor.WHITE))
                .append(Component.text(safeMessage, NamedTextColor.GRAY))
        }

        if (server.isPrimaryThread) {
            server.broadcast(component)
        } else {
            server.scheduler.runTask(this, Runnable {
                if (isEnabled) {
                    server.broadcast(component)
                }
            })
        }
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
        if (!ruConfig.enabled) return
        webSocketClient?.trySendFrame(frame)
    }

    /**
     * 테스트 및 모니터링용 아웃바운드 큐 복사본 반환.
     */
    fun getOutboundQueue(): List<WebSocketFrame> = outboundQueue.toList()

    /**
     * WSS에서 수신된 COMMAND_REQ를 로컬 보안 가드로 검증한 뒤 메인 틱 루프로 디스패치함.
     */
    suspend fun executeCommandOnMainTick(payload: CommandRequestPayload): CommandResponsePayload {
        if (!isEnabled) {
            return CommandResponsePayload(
                requestId = payload.requestId,
                success = false,
                output = "Plugin is disabled"
            )
        }
        val decision = commandGuard.evaluate(payload.command, payload.args)
        if (!decision.allowed) {
            logger.warning("[RuBeacon][Security] 원격 명령 실행 차단: requestId=${payload.requestId}, reason=${decision.reason}")
            return CommandResponsePayload(
                requestId = payload.requestId,
                success = false,
                output = "Blocked: ${decision.reason}"
            )
        }
        return suspendCancellableCoroutine { continuation ->
            if (server.isPrimaryThread) {
                continuation.resume(runDispatchCommand(payload.requestId, decision.normalizedCommand))
            } else {
                server.scheduler.runTask(this, Runnable {
                    continuation.resume(runDispatchCommand(payload.requestId, decision.normalizedCommand))
                })
            }
        }
    }

    private fun runDispatchCommand(requestId: String, normalizedCommand: String): CommandResponsePayload {
        return try {
            val success = server.dispatchCommand(server.consoleSender, normalizedCommand)
            CommandResponsePayload(
                requestId = requestId,
                success = success,
                output = if (success) "Executed: $normalizedCommand" else "Failed to execute: $normalizedCommand"
            )
        } catch (e: Exception) {
            logger.severe("[RuBeacon] 명령어 실행 중 예외 발생: $normalizedCommand, error=${e.message}")
            CommandResponsePayload(
                requestId = requestId,
                success = false,
                output = "Error: ${e.message}"
            )
        }
    }

    private fun hasAdminPermission(sender: org.bukkit.command.CommandSender): Boolean =
        sender.hasPermission(PERM_ADMIN) || sender.isOp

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
                if (!hasAdminPermission(sender)) {
                    sender.sendMessage("§c[RuBeacon] 권한이 없습니다.")
                    return true
                }
                val isConn = webSocketClient?.connected ?: false
                sender.sendMessage("§b[RuBeacon] §fWSS: ${if (isConn) "§aONLINE" else "§cCONNECTING"} §7| §fTenant: §e${ruConfig.tenantId} §7| §fQueue: §a${outboundQueue.size}/$MAX_OUTBOUND_HISTORY")
                return true
            }
            "reload" -> {
                if (!hasAdminPermission(sender)) {
                    sender.sendMessage("§c[RuBeacon] 권한이 없습니다.")
                    return true
                }
                handleReload(sender)
                return true
            }
            "verify" -> {
                handleVerify(sender, args)
                return true
            }
            "map" -> {
                if (!hasAdminPermission(sender)) {
                    sender.sendMessage("§c[RuBeacon] 권한이 없습니다.")
                    return true
                }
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
                    // 단일 지도 바인딩 상한(32) 초과 시 최선입 제거 및 렌더러 버전 캐시 회수 (M-04)
                    val singleEntries = activeMapBindings.entries.filter { !it.value.isWall }
                    if (singleEntries.size >= MAX_SINGLE_MAP_BINDINGS) {
                        val oldestId = singleEntries.minByOrNull { it.key }?.key
                        if (oldestId != null) {
                            activeMapBindings.remove(oldestId)
                            discordMapRenderer.evictMap(oldestId)
                        }
                    }
                    activeMapBindings[mapView.id] = ActiveMapBinding(
                        mapView = mapView,
                        worldName = player.world.name,
                        x = player.location.x,
                        y = player.location.y,
                        z = player.location.z,
                        isWall = false
                    )
                    meta.mapView = mapView
                    mapItem.itemMeta = meta
                }
                player.inventory.addItem(mapItem)
                player.sendMessage("§b[RuBeacon] §a디스코드 라이브 피드 지도가 지급되었습니다. 벽면 액자에 장착하십시오.")
                return true
            }
            "wall" -> {
                if (!hasAdminPermission(sender)) {
                    sender.sendMessage("§c[RuBeacon] 권한이 없습니다.")
                    return true
                }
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
                sender.sendMessage("§b[RuBeacon] §f사용법: §e/rubeacon [status|map|wall [가로] [세로]|reload|verify <code>]")
                return true
            }
        }
    }

    private fun handleReload(sender: org.bukkit.command.CommandSender) {
        var newClient: RuBeaconWebSocketClient? = null
        try {
            reloadConfig()
            val newConfig = loadConfiguration()
            val newGuard = LocalCommandGuard(
                allowlist = newConfig.commandAllowlist,
                extraBlocklist = newConfig.commandExtraBlocklist
            )
            newClient = createWebSocketClient(newConfig).apply { start() }
            val previousClient = webSocketClient
            ruConfig = newConfig
            commandGuard = newGuard
            webSocketClient = newClient
            previousClient?.close()
            sender.sendMessage("§b[RuBeacon] §a설정이 다시 로드되었으며 보안 가드와 WSS 연결이 갱신되었습니다.")
        } catch (e: Exception) {
            runCatching { newClient?.close() }
            logger.severe("[RuBeacon] 설정 리로드 실패: ${e.message}")
            sender.sendMessage("§c[RuBeacon] 설정 리로드에 실패했습니다. 기존 설정을 유지합니다.")
        }
    }

    private fun handleVerify(sender: org.bukkit.command.CommandSender, args: Array<out String>) {
        val player = sender as? org.bukkit.entity.Player ?: run {
            sender.sendMessage("[RuBeacon] /rubeacon verify 명령어는 플레이어만 사용할 수 있습니다.")
            return
        }
        if (!player.hasPermission(PERM_VERIFY) && !player.isOp) {
            player.sendMessage("§c[RuBeacon] 계정 연동 권한이 없습니다.")
            return
        }
        val code = args.getOrNull(1)?.trim()
        if (args.size != 2 || code == null || !VERIFY_CODE_REGEX.matches(code)) {
            player.sendMessage("§c[RuBeacon] 사용법: /rubeacon verify <4-16자 영문/숫자 코드>")
            return
        }

        val now = System.currentTimeMillis()
        val lastAt = verifyCooldowns[player.uniqueId]
        if (lastAt != null && now - lastAt < VERIFY_COOLDOWN_MS) {
            player.sendMessage("§c[RuBeacon] 잠시 후 다시 시도하십시오 (5초 쿨타임).")
            return
        }
        if (verifyCooldowns.size >= MAX_VERIFY_COOLDOWN_ENTRIES) {
            verifyCooldowns.entries.removeIf { now - it.value >= VERIFY_COOLDOWN_MS }
            if (verifyCooldowns.size >= MAX_VERIFY_COOLDOWN_ENTRIES) {
                player.sendMessage("§c[RuBeacon] 인증 요청이 혼잡합니다. 잠시 후 다시 시도하십시오.")
                return
            }
        }
        verifyCooldowns[player.uniqueId] = now

        val cfg = ruConfig
        val playerUuid = player.uniqueId
        val playerName = player.name
        player.sendMessage("§b[RuBeacon] §7인증 코드를 확인 중입니다...")

        pluginScope.launch {
            val result = accountVerifyClient.verify(cfg, playerUuid, code)
            if (!isEnabled) return@launch
            server.scheduler.runTask(this@RuBeaconPlugin, Runnable {
                val target = server.getPlayer(playerUuid)
                if (target != null && target.isOnline) {
                    target.sendMessage(result.userMessage)
                } else {
                    logger.info("[RuBeacon] verify 결과 수신(오프라인): player=$playerName, result=${result::class.simpleName}")
                }
            })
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

        val newTiles = mutableListOf<WallTileState>()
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
                activeMapBindings[mapView.id] = ActiveMapBinding(
                    mapView = mapView,
                    worldName = frontBlock.world.name,
                    x = frontBlock.x + 0.5,
                    y = frontBlock.y + 0.5,
                    z = frontBlock.z + 0.5,
                    isWall = true
                )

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
                newTiles.add(WallTileState(col, row, mapView.id, frontBlock.x, frontBlock.y, frontBlock.z))
                player.sendMap(mapView)
            }
        }
        val replacedFull = newTiles.map { "${player.world.name}:${it.x}:${it.y}:${it.z}" }.toSet()
        val evictedMapIds = mutableListOf<Int>()
        synchronized(wallEntries) {
            wallEntries.replaceAll { entry ->
                val removed = entry.tiles.filter { "${entry.world}:${it.x}:${it.y}:${it.z}" in replacedFull }
                evictedMapIds.addAll(removed.map { it.mapId })
                entry.copy(tiles = entry.tiles.filterNot { "${entry.world}:${it.x}:${it.y}:${it.z}" in replacedFull })
            }
            wallEntries.removeAll { it.tiles.isEmpty() }
            wallEntries.add(WallEntryState(player.world.name, face, widthTiles, heightTiles, newTiles))
            wallStateVersion++
        }
        evictedMapIds.forEach { oldId ->
            activeMapBindings.remove(oldId)
            discordMapRenderer.evictMap(oldId)
        }
        scheduleWallStateSave()
        player.sendMessage("§b[RuBeacon] §a${widthTiles}x$heightTiles 디스코드 라이브 월이 설치되었습니다.")
    }

    internal fun broadcastMapUpdatesToNearbyPlayers(
        sender: (org.bukkit.entity.Player, MapView) -> Unit = { p, m -> p.sendMap(m) }
    ) {
        val players = server.onlinePlayers
        if (players.isEmpty()) return
        for (binding in activeMapBindings.values) {
            for (player in players) {
                if (player.world.name != binding.worldName) continue
                val loc = player.location
                val dx = loc.x - binding.x
                val dy = loc.y - binding.y
                val dz = loc.z - binding.z
                if (dx * dx + dy * dy + dz * dz > WALL_SEND_MAP_RADIUS_SQUARED) continue
                sender(player, binding.mapView)
            }
        }
    }

    @Suppress("DEPRECATION")
    internal fun restoreWallsFromState() {
        val loaded = wallStateStore.load()
        if (loaded.isEmpty()) return

        var pruned = false
        val restoredEntries = mutableListOf<WallEntryState>()
        pendingChunkVerifications.clear()

        for (entry in loaded) {
            val world = server.getWorld(entry.world)
            val keptTiles = mutableListOf<WallTileState>()
            for (tile in entry.tiles) {
                val mapView = server.getMap(tile.mapId)
                if (mapView == null) {
                    pruned = true
                    continue
                }
                val chunkX = tile.x shr 4
                val chunkZ = tile.z shr 4
                if (world != null && world.isChunkLoaded(chunkX, chunkZ)) {
                    if (!glowFrameVerifier(world, tile.x, tile.y, tile.z, tile.mapId)) {
                        pruned = true
                        continue
                    }
                } else {
                    val key = ChunkKey(entry.world, chunkX, chunkZ)
                    pendingChunkVerifications.computeIfAbsent(key) { CopyOnWriteArrayList() }.add(tile)
                }

                mapView.renderers.forEach { mapView.removeRenderer(it) }
                mapView.addRenderer(discordMapRenderer.createTileRenderer(tile.col, tile.row, entry.widthTiles, entry.heightTiles))
                activeMapBindings[mapView.id] = ActiveMapBinding(
                    mapView = mapView,
                    worldName = entry.world,
                    x = tile.x + 0.5,
                    y = tile.y + 0.5,
                    z = tile.z + 0.5,
                    isWall = true
                )
                keptTiles.add(tile)
            }
            if (keptTiles.isNotEmpty()) {
                restoredEntries.add(entry.copy(tiles = keptTiles))
            }
        }

        synchronized(wallEntries) {
            wallEntries.clear()
            wallEntries.addAll(restoredEntries)
        }
        if (pruned) {
            synchronized(wallEntries) { wallStateVersion++ }
            scheduleWallStateSave()
        }
        logger.info("[RuBeacon] wall-state.yml 복원 완료: walls=${restoredEntries.size}, deferredChunks=${pendingChunkVerifications.size}")
    }

    internal fun handleChunkLoad(chunk: Chunk) {
        val key = ChunkKey(chunk.world.name, chunk.x, chunk.z)
        val pendingTiles = pendingChunkVerifications.remove(key) ?: return
        val orphanedMapIds = mutableSetOf<Int>()
        for (tile in pendingTiles) {
            if (!glowFrameVerifier(chunk.world, tile.x, tile.y, tile.z, tile.mapId)) {
                orphanedMapIds.add(tile.mapId)
            }
        }
        if (orphanedMapIds.isEmpty()) return

        orphanedMapIds.forEach { activeMapBindings.remove(it) }
        synchronized(wallEntries) {
            wallEntries.replaceAll { entry ->
                if (entry.world == chunk.world.name) {
                    entry.copy(tiles = entry.tiles.filterNot { it.mapId in orphanedMapIds })
                } else {
                    entry
                }
            }
            wallEntries.removeAll { it.tiles.isEmpty() }
            wallStateVersion++
        }
        scheduleWallStateSave()
        logger.info("[RuBeacon] 파괴된 액자 고아 타일 정리 완료: world=${chunk.world.name}, pruned=${orphanedMapIds.size}")
    }

    private fun hasGlowItemFrameAt(world: World, x: Int, y: Int, z: Int, mapId: Int): Boolean {
        val center = Location(world, x + 0.5, y + 0.5, z + 0.5)
        return world.getNearbyEntities(center, 0.75, 0.75, 0.75)
            .filterIsInstance<org.bukkit.entity.GlowItemFrame>()
            .any { frame ->
                val meta = frame.item.itemMeta as? org.bukkit.inventory.meta.MapMeta
                meta?.mapView?.id == mapId
            }
    }

    private fun snapshotWallEntries(): List<WallEntryState> = synchronized(wallEntries) { wallEntries.toList() }

    internal fun getWallEntriesSnapshot(): List<WallEntryState> = snapshotWallEntries()

    internal fun hasActiveMapBinding(mapId: Int): Boolean = activeMapBindings.containsKey(mapId)

    private fun scheduleWallStateSave() {
        val (snapshot, targetVersion) = synchronized(wallEntries) {
            wallEntries.toList() to wallStateVersion
        }
        pluginScope.launch(Dispatchers.IO) {
            wallSaveMutex.withLock {
                if (targetVersion > savedWallStateVersion) {
                    wallStateStore.save(snapshot)
                    savedWallStateVersion = targetVersion
                }
            }
        }
    }

    private fun loadConfiguration(): RuBeaconConfig {
        val cfg = config
        val pingInterval = cfg.getLong("ping-interval-ms", 30_000L).coerceAtLeast(1_000L)
        val reconnectInitial = cfg.getLong("reconnect-initial-delay-ms", 1_000L).coerceAtLeast(500L)
        val reconnectMax = cfg.getLong("reconnect-max-delay-ms", 60_000L).coerceAtLeast(reconnectInitial)
        return RuBeaconConfig(
            serverUrl = cfg.getString("server-url") ?: "ws://localhost:8080/ws/minecraft/v1",
            apiBaseUrl = cfg.getString("api-base-url") ?: "",
            tenantId = cfg.getString("tenant-id") ?: "tenant_default",
            networkId = cfg.getString("network-id") ?: "net_default",
            instanceId = cfg.getString("instance-id") ?: "inst_default",
            instanceToken = cfg.getString("instance-token") ?: "token_default",
            pingIntervalMs = pingInterval,
            reconnectInitialDelayMs = reconnectInitial,
            reconnectMaxDelayMs = reconnectMax,
            commandAllowlist = cfg.getStringList("command-allowlist"),
            commandExtraBlocklist = cfg.getStringList("command-extra-blocklist"),
            blockTargetSelectors = cfg.getBoolean("block-target-selectors", true),
            enabledEvents = cfg.getStringList("enabled-events").takeIf { cfg.isSet("enabled-events") }?.toSet()
                ?: RuBeaconConfig.DEFAULT_ENABLED_EVENTS,
            trackedBlockTypes = cfg.getStringList("tracked-block-types").map { it.uppercase() }.toSet(),
            trackedEntityTypes = cfg.getStringList("tracked-entity-types").map { it.uppercase() }.toSet(),
            enabled = cfg.getBoolean("enabled", true)
        )
    }
}
