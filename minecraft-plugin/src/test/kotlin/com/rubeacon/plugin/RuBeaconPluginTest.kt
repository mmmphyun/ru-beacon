package com.rubeacon.plugin

import be.seeseemelk.mockbukkit.MockBukkit
import be.seeseemelk.mockbukkit.ServerMock
import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.transport.CommandRequestPayload
import com.rubeacon.common.transport.Opcode
import com.rubeacon.plugin.listener.BlockBreakPayload
import com.rubeacon.plugin.listener.EntityKillPayload
import com.rubeacon.plugin.listener.PlayerAdvancementPayload
import com.rubeacon.plugin.listener.PlayerLevelChangePayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.advancement.Advancement
import org.bukkit.command.CommandSender
import org.bukkit.command.defaults.BukkitCommand
import org.bukkit.entity.Zombie
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.player.PlayerAdvancementDoneEvent
import org.bukkit.event.player.PlayerLevelChangeEvent
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RuBeaconPluginTest {

    private lateinit var server: ServerMock
    private lateinit var plugin: RuBeaconPlugin

    @BeforeEach
    fun setUp() {
        server = MockBukkit.mock()
        plugin = MockBukkit.load(RuBeaconPlugin::class.java)

        // MockBukkit 가상 환경용 give 명령어 모킹 등록
        server.commandMap.register("minecraft", object : BukkitCommand("give") {
            override fun execute(sender: CommandSender, commandLabel: String, args: Array<out String>): Boolean {
                if (args.isEmpty()) return false
                val target = server.getPlayer(args[0]) ?: return false
                val materialName = args.getOrNull(1)?.uppercase() ?: "DIAMOND"
                val material = Material.matchMaterial(materialName) ?: Material.DIAMOND
                val amount = args.getOrNull(2)?.toIntOrNull() ?: 1
                target.inventory.addItem(ItemStack(material, amount))
                return true
            }
        })
    }

    @AfterEach
    fun tearDown() {
        MockBukkit.unmock()
    }

    @Test
    fun `플러그인 로드 시 기본 설정과 컴포넌트가 정상 초기화되어야 한다`() {
        assertNotNull(plugin.ruConfig)
        assertNotNull(plugin.webSocketClient)
        assertTrue(plugin.isEnabled)
    }

    @Test
    fun `플레이어 레벨업 이벤트 수신 시 올바른 비즈니스 멱등키와 WSS 이벤트를 전송해야 한다`() {
        val player = server.addPlayer("Steve")
        player.setLevel(30)
        // MockBukkit에서 레벨 변경 이벤트 명시적 트리거
        server.pluginManager.callEvent(PlayerLevelChangeEvent(player, 0, 30))

        val outboundQueue = plugin.getOutboundQueue()
            .filter { it.op == Opcode.EVENT && it.decodePayload<EventEnvelope>().eventType == "minecraft.player.level_up" }
        assertEquals(1, outboundQueue.size)

        val frame = outboundQueue.first()
        assertEquals(Opcode.EVENT, frame.op)

        val envelope = frame.decodePayload<EventEnvelope>()
        assertEquals("minecraft.player.level_up", envelope.eventType)
        assertEquals("minecraft", envelope.source)
        assertEquals(player.uniqueId.toString(), envelope.actor?.id)
        // 비즈니스 멱등키 검증 (mc:lvl:{uuid}:{newLevel})
        assertEquals("mc:lvl:${player.uniqueId}:30", envelope.idempotencyKey)

        val payload = envelope.decodePayload<PlayerLevelChangePayload>()
        assertEquals(0, payload.oldLevel)
        assertEquals(30, payload.newLevel)
        assertEquals("Steve", payload.playerName)
    }

    @Test
    fun `디스플레이가 있는 발전과제 완료 이벤트 수신 시 올바른 비즈니스 멱등키와 WSS 이벤트를 전송해야 한다`() {
        val player = server.addPlayer("Alex")

        val display = Proxy.newProxyInstance(
            io.papermc.paper.advancement.AdvancementDisplay::class.java.classLoader,
            arrayOf(io.papermc.paper.advancement.AdvancementDisplay::class.java)
        ) { _, _, _ -> null } as io.papermc.paper.advancement.AdvancementDisplay

        val key = NamespacedKey.minecraft("story/mine_stone")
        val advancement = Proxy.newProxyInstance(
            Advancement::class.java.classLoader,
            arrayOf(Advancement::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getKey" -> key
                "getDisplay" -> display
                else -> null
            }
        } as Advancement

        server.pluginManager.callEvent(PlayerAdvancementDoneEvent(player, advancement))

        val outboundQueue = plugin.getOutboundQueue()
            .filter { it.op == Opcode.EVENT && it.decodePayload<EventEnvelope>().eventType == "minecraft.player.advancement_done" }
        assertEquals(1, outboundQueue.size)

        val frame = outboundQueue.first()
        assertEquals(Opcode.EVENT, frame.op)

        val envelope = frame.decodePayload<EventEnvelope>()
        assertEquals("minecraft.player.advancement_done", envelope.eventType)
        assertEquals("mc:adv:${player.uniqueId}:minecraft:story/mine_stone", envelope.idempotencyKey)

        val payload = envelope.decodePayload<PlayerAdvancementPayload>()
        assertEquals("Alex", payload.playerName)
        assertEquals("minecraft:story/mine_stone", payload.advancementId)
    }

    @Test
    fun `디스플레이가 없는 백그라운드 발전과제(레시피 등)는 이벤트를 발행하지 않아야 한다`() {
        val player = server.addPlayer("Alex")

        val key = NamespacedKey.minecraft("recipes/decorations/crafting_table")
        val advancementWithoutDisplay = Proxy.newProxyInstance(
            Advancement::class.java.classLoader,
            arrayOf(Advancement::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getKey" -> key
                "getDisplay" -> null
                else -> null
            }
        } as Advancement

        server.pluginManager.callEvent(PlayerAdvancementDoneEvent(player, advancementWithoutDisplay))

        val outboundQueue = plugin.getOutboundQueue()
            .filter { it.op == Opcode.EVENT && it.decodePayload<EventEnvelope>().eventType == "minecraft.player.advancement_done" }
        assertEquals(0, outboundQueue.size)
    }

    @Test
    fun `메인 스레드에서 직접 executeCommandOnMainTick 호출 시 즉시 동기 실행되어야 한다`() = runTest {
        val player = server.addPlayer("Steve")

        val commandPayload = CommandRequestPayload(
            requestId = "req_diamond_01",
            command = "give",
            args = listOf("Steve", "diamond", "1")
        )

        // 메인 스레드에서 직접 호출
        val response = plugin.executeCommandOnMainTick(commandPayload)
        assertEquals("req_diamond_01", response.requestId)
        assertTrue(response.success)

        // 플레이어 인벤토리에 다이아몬드가 들어왔는지 검증
        assertTrue(player.inventory.contains(Material.DIAMOND))
    }

    @Test
    fun `비동기 스레드에서 executeCommandOnMainTick 호출 시 메인 틱에서 안전하게 실행되고 결과를 반환해야 한다`() = runTest {
        val player = server.addPlayer("Alex")

        val commandPayload = CommandRequestPayload(
            requestId = "req_apple_01",
            command = "give",
            args = listOf("Alex", "apple", "5")
        )

        // 비동기 스레드 풀에서 디스패치 호출
        val deferredResponse = async(Dispatchers.IO) {
            plugin.executeCommandOnMainTick(commandPayload)
        }

        // 스케줄러가 메인 틱에서 실행할 수 있도록 틱 진행
        var ticks = 0
        while (!deferredResponse.isCompleted && ticks < 20) {
            server.scheduler.performOneTick()
            ticks++
            Thread.sleep(10)
        }

        val response = deferredResponse.await()
        assertEquals("req_apple_01", response.requestId)
        assertTrue(response.success)
        assertTrue(player.inventory.contains(Material.APPLE))
    }

    @Test
    fun `아웃바운드 큐는 50개를 초과할 때 오래된 항목을 제거하여 메모리 누수를 방어해야 한다`() {
        // 60개의 이벤트 프레임을 연속 적재
        for (i in 1..60) {
            val dummyFrame = com.rubeacon.common.transport.WebSocketFrame.ping(traceId = "trc_$i")
            plugin.enqueueOutboundFrame(dummyFrame)
        }

        val queue = plugin.getOutboundQueue()
        assertEquals(50, queue.size)
        // 가장 오래된 1~10번은 제거되고 11번부터 60번까지 유지되어야 함
        assertEquals("trc_11", queue.first().traceId)
        assertEquals("trc_60", queue.last().traceId)
    }

    @Test
    fun `플러그인이 비활성화된 상태에서 명령어 수신 시 실패 응답을 반환해야 한다`() = runTest {
        // 플러그인 비활성화
        server.pluginManager.disablePlugin(plugin)

        val commandPayload = CommandRequestPayload(
            requestId = "req_disabled_01",
            command = "say hello",
            args = emptyList()
        )

        val response = plugin.executeCommandOnMainTick(commandPayload)
        assertEquals("req_disabled_01", response.requestId)
        kotlin.test.assertFalse(response.success)
        assertEquals("Plugin is disabled", response.output)
    }

    @Test
    fun `기본 설정에서 고빈도 BlockBreakEvent는 발행되지 않고 enabled-events opt-in 및 tracked 필터 일치 시에만 발행된다`() {
        val player = server.addPlayer("Steve")
        val block = player.world.getBlockAt(10, 64, 20)
        block.type = Material.DIAMOND_ORE

        // 기본 설정: block.break 비활성 -> 0건
        server.pluginManager.callEvent(BlockBreakEvent(block, player))
        val dropped = plugin.getOutboundQueue()
            .filter { it.op == Opcode.EVENT && it.decodePayload<EventEnvelope>().eventType == "minecraft.block.break" }
        assertEquals(0, dropped.size, "기본 설정에서 block.break는 차단되어야 합니다")

        // opt-in 활성화 + DIAMOND_ORE 추적 지정
        plugin.config.set("enabled-events", listOf("minecraft.block.break", "minecraft.entity.kill"))
        plugin.config.set("tracked-block-types", listOf("DIAMOND_ORE"))
        plugin.saveConfig()
        val op = server.addPlayer("AdminOp")
        op.isOp = true
        plugin.onCommand(op, plugin.getCommand("rubeacon")!!, "rubeacon", arrayOf("reload"))

        // 비추적 블록(STONE) -> 0건
        val stoneBlock = player.world.getBlockAt(11, 64, 20)
        stoneBlock.type = Material.STONE
        server.pluginManager.callEvent(BlockBreakEvent(stoneBlock, player))
        assertEquals(
            0,
            plugin.getOutboundQueue().count { it.op == Opcode.EVENT && it.decodePayload<EventEnvelope>().eventType == "minecraft.block.break" }
        )

        // 추적 블록(DIAMOND_ORE) -> 1건
        server.pluginManager.callEvent(BlockBreakEvent(block, player))
        val queue = plugin.getOutboundQueue()
            .filter { it.op == Opcode.EVENT && it.decodePayload<EventEnvelope>().eventType == "minecraft.block.break" }
        assertEquals(1, queue.size)
        val envelope = queue.first().decodePayload<EventEnvelope>()
        val payload = envelope.decodePayload<BlockBreakPayload>()
        assertEquals("Steve", payload.playerName)
        assertEquals("DIAMOND_ORE", payload.blockType)
    }

    @Test
    fun `기본 설정에서 EntityDeathEvent는 발행되지 않고 opt-in 및 tracked-entity-types 일치 시에만 발행된다`() {
        val player = server.addPlayer("Alex")
        val zombie = player.world.spawn(player.location, Zombie::class.java)
        zombie.killer = player

        server.pluginManager.callEvent(EntityDeathEvent(zombie, mutableListOf()))
        assertEquals(
            0,
            plugin.getOutboundQueue().count { it.op == Opcode.EVENT && it.decodePayload<EventEnvelope>().eventType == "minecraft.entity.kill" }
        )

        plugin.config.set("enabled-events", listOf("minecraft.entity.kill"))
        plugin.config.set("tracked-entity-types", listOf("ZOMBIE"))
        plugin.saveConfig()
        val op = server.addPlayer("KillOp")
        op.isOp = true
        plugin.onCommand(op, plugin.getCommand("rubeacon")!!, "rubeacon", arrayOf("reload"))

        server.pluginManager.callEvent(EntityDeathEvent(zombie, mutableListOf()))
        val queue = plugin.getOutboundQueue()
            .filter { it.op == Opcode.EVENT && it.decodePayload<EventEnvelope>().eventType == "minecraft.entity.kill" }
        assertEquals(1, queue.size)
        val payload = queue.first().decodePayload<EventEnvelope>().decodePayload<EntityKillPayload>()
        assertEquals("Alex", payload.playerName)
        assertEquals("ZOMBIE", payload.entityType)
    }

    @Test
    fun `executeCommandOnMainTick은 로컬 하드 차단 명령을 실행하지 않고 실패 응답을 반환해야 한다`() = runTest {
        val blockedPayloads = listOf(
            CommandRequestPayload("req_blk_1", "minecraft:op", listOf("Steve")),
            CommandRequestPayload("req_blk_2", "///BUKKIT:RELOAD", emptyList()),
            CommandRequestPayload("req_blk_3", "execute", listOf("as", "@a", "run", "op", "Steve")),
            CommandRequestPayload("req_blk_4", "whitelist", listOf("off"))
        )

        blockedPayloads.forEach { payload ->
            val res = plugin.executeCommandOnMainTick(payload)
            assertEquals(payload.requestId, res.requestId)
            kotlin.test.assertFalse(res.success)
            assertTrue(res.output.startsWith("Blocked:"), "예상치 못한 응답: ${res.output}")
        }
    }

    @Test
    fun `비관리자 플레이어는 reload 명령을 실행할 수 없어야 한다`() {
        val player = server.addPlayer("NormalUser")
        player.isOp = false

        val cmd = server.getPluginCommand("rubeacon")!!
        plugin.onCommand(player, cmd, "rubeacon", arrayOf("reload"))

        val msg = player.nextMessage()
        assertNotNull(msg)
        assertTrue(msg.contains("권한"))
    }

    @Test
    fun `관리자 reload는 config를 다시 읽어 보안 가드에 즉시 반영해야 한다`() = runTest {
        val admin = server.addPlayer("AdminUser")
        admin.isOp = true
        plugin.config.set("command-extra-blocklist", listOf("give"))
        plugin.saveConfig()

        val cmd = server.getPluginCommand("rubeacon")!!
        plugin.onCommand(admin, cmd, "rubeacon", arrayOf("reload"))

        val res = plugin.executeCommandOnMainTick(CommandRequestPayload("req_give_blk", "give", listOf("AdminUser", "diamond", "1")))
        kotlin.test.assertFalse(res.success)
        assertTrue(res.output.contains("command-extra-blocklist"))
    }

    @Test
    fun `verify 명령은 비플레이어·잘못된 코드·쿨타임을 방어하고 정상 REST 호출 시 완료 메시지를 전송해야 한다`() = runTest {
        val cmd = server.getPluginCommand("rubeacon")!!
        val console = server.consoleSender
        plugin.onCommand(console, cmd, "rubeacon", arrayOf("verify", "ABC123"))

        val player = server.addPlayer("Linker")
        // 권한 미보유 차단 검증
        plugin.onCommand(player, cmd, "rubeacon", arrayOf("verify", "AB12CD"))
        assertTrue(player.nextMessage()!!.contains("권한"))

        // MockBukkit에서 plugin.yml default:true 명시 바인딩
        player.addAttachment(plugin, "rubeacon.verify", true)
        plugin.onCommand(player, cmd, "rubeacon", arrayOf("verify", "a!"))
        val invalidMsg = player.nextMessage()
        assertNotNull(invalidMsg)
        assertTrue(invalidMsg.contains("사용법"), "actual=$invalidMsg")

        var receivedPath: String? = null
        var receivedInstanceId: String? = null
        var receivedToken: String? = null
        var receivedBody: String? = null
        val port = java.net.ServerSocket(0).use { it.localPort }
        val httpServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", port), 0)
        httpServer.createContext("/api/v1/accounts/link/verify") { ex ->
            receivedPath = ex.requestURI.path
            receivedInstanceId = ex.requestHeaders.getFirst("X-Instance-Id")
            receivedToken = ex.requestHeaders.getFirst("X-Instance-Token")
            receivedBody = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            val bytes = """{"success":true}""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        httpServer.createContext("/redirect/api/v1/accounts/link/verify") { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:$port/api/v1/accounts/link/verify")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        httpServer.start()

        try {
            plugin.config.set("api-base-url", "http://127.0.0.1:$port")
            plugin.config.set("tenant-id", "tenant_verify")
            plugin.config.set("instance-id", "inst_verify")
            plugin.config.set("instance-token", "tok_verify")
            plugin.saveConfig()
            val admin = server.addPlayer("VerifyAdmin").apply { isOp = true }
            plugin.onCommand(admin, cmd, "rubeacon", arrayOf("reload"))

            // 정상 verify 호출
            plugin.onCommand(player, cmd, "rubeacon", arrayOf("verify", "AB12CD"))
            assertTrue(player.nextMessage()!!.contains("확인 중"))

            var delivered: String? = null
            for (i in 1..40) {
                server.scheduler.performOneTick()
                val next = player.nextMessage()
                if (next != null) {
                    delivered = next
                    break
                }
                Thread.sleep(25)
            }
            assertNotNull(delivered)
            assertTrue(delivered.contains("완료"))
            assertEquals("/api/v1/accounts/link/verify", receivedPath)
            assertEquals("inst_verify", receivedInstanceId)
            assertEquals("tok_verify", receivedToken)
            assertTrue(receivedBody!!.contains("tenant_verify"))
            assertTrue(receivedBody!!.contains(player.uniqueId.toString()))
            assertTrue(receivedBody!!.contains("AB12CD"))

            // 5초 쿨타임 차단
            plugin.onCommand(player, cmd, "rubeacon", arrayOf("verify", "AB12CD"))
            assertTrue(player.nextMessage()!!.contains("쿨타임"))

            // 비루프백 평문 HTTP 거부 및 302 리다이렉트 미추적 검증
            val insecureCfg = plugin.ruConfig.copy(apiBaseUrl = "http://example.com")
            assertEquals(null, insecureCfg.resolveVerifyBaseUrl())
            val redirectResult = plugin.accountVerifyClient.verify(
                plugin.ruConfig.copy(apiBaseUrl = "http://127.0.0.1:$port/redirect"),
                player.uniqueId,
                "AB12CD"
            )
            assertTrue(redirectResult is com.rubeacon.plugin.client.VerifyHttpResult.RedirectBlocked)
        } finally {
            httpServer.stop(0)
        }
    }

    @Test
    fun `플레이어 접속·퇴장·사망 이벤트가 계약 페이로드로 정규화되어야 한다`() {
        val opPlayer = server.addPlayer("AdminJoiner").apply { isOp = true }
        val normalPlayer = server.addPlayer("UserJoiner").apply { isOp = false }

        server.pluginManager.callEvent(org.bukkit.event.player.PlayerJoinEvent(opPlayer, net.kyori.adventure.text.Component.text("joined")))
        server.pluginManager.callEvent(org.bukkit.event.player.PlayerJoinEvent(normalPlayer, net.kyori.adventure.text.Component.text("joined")))
        server.pluginManager.callEvent(
            org.bukkit.event.player.PlayerQuitEvent(
                normalPlayer,
                net.kyori.adventure.text.Component.text("left"),
                org.bukkit.event.player.PlayerQuitEvent.QuitReason.DISCONNECTED
            )
        )
        server.pluginManager.callEvent(
            org.bukkit.event.entity.PlayerDeathEvent(
                normalPlayer,
                mutableListOf(),
                0,
                net.kyori.adventure.text.Component.text("§cUserJoiner fell from a high place")
            )
        )
        server.pluginManager.callEvent(
            org.bukkit.event.entity.PlayerDeathEvent(
                normalPlayer,
                mutableListOf(),
                0,
                null as net.kyori.adventure.text.Component?
            )
        )

        val envelopes = plugin.getOutboundQueue().map { it.decodePayload<EventEnvelope>() }
        val opJoin = envelopes.last { it.eventType == "minecraft.player.joined" && it.actor?.id == opPlayer.uniqueId.toString() }
            .decodePayload<com.rubeacon.plugin.listener.PlayerJoinPayload>()
        assertTrue(opJoin.isOp)
        assertEquals("AdminJoiner", opJoin.playerName)

        val normalJoin = envelopes.last { it.eventType == "minecraft.player.joined" && it.actor?.id == normalPlayer.uniqueId.toString() }
            .decodePayload<com.rubeacon.plugin.listener.PlayerJoinPayload>()
        kotlin.test.assertFalse(normalJoin.isOp)

        val quitPayload = envelopes.first { it.eventType == "minecraft.player.left" }
            .decodePayload<com.rubeacon.plugin.listener.PlayerQuitPayload>()
        assertEquals("UserJoiner", quitPayload.playerName)

        val deaths = envelopes.filter { it.eventType == "minecraft.player.death" }
            .map { it.decodePayload<com.rubeacon.plugin.listener.PlayerDeathPayload>() }
        assertEquals(2, deaths.size)
        assertEquals("UserJoiner fell from a high place", deaths[0].deathCause)
        assertEquals("UNKNOWN", deaths[1].deathCause)
    }

    @Test
    fun `AsyncChatEvent는 레거시 코드와 제어 문자를 제거하고 CHAT_RELAY MC_TO_DISCORD 프레임을 발행해야 한다`() {
        val player = server.addPlayer("Chatter")
        val chatEvent = io.papermc.paper.event.player.AsyncChatEvent(
            true,
            player,
            mutableSetOf(),
            io.papermc.paper.chat.ChatRenderer.defaultRenderer(),
            net.kyori.adventure.text.Component.text("§a안녕\n하세요 §l" + "x".repeat(1200)),
            net.kyori.adventure.text.Component.text("raw"),
            net.kyori.adventure.chat.SignedMessage.system("msg", net.kyori.adventure.text.Component.text("msg"))
        )
        val blankEvent = io.papermc.paper.event.player.AsyncChatEvent(
            true,
            player,
            mutableSetOf(),
            io.papermc.paper.chat.ChatRenderer.defaultRenderer(),
            net.kyori.adventure.text.Component.text("§c   \n\t "),
            net.kyori.adventure.text.Component.text("raw"),
            net.kyori.adventure.chat.SignedMessage.system("blank", net.kyori.adventure.text.Component.text("blank"))
        )

        val asyncThread = Thread {
            server.pluginManager.callEvent(chatEvent)
            server.pluginManager.callEvent(blankEvent)
        }
        asyncThread.start()
        asyncThread.join()

        val queue = plugin.getOutboundQueue().filter { it.op == Opcode.CHAT_RELAY }
        assertEquals(1, queue.size)
        val frame = queue.first()
        assertEquals(Opcode.CHAT_RELAY, frame.op)
        val relay = frame.decodePayload<com.rubeacon.common.transport.ChatRelayPayload>()
        assertEquals("MC_TO_DISCORD", relay.direction)
        assertEquals("Chatter", relay.author)
        kotlin.test.assertFalse(relay.message.contains('§'))
        kotlin.test.assertFalse(relay.message.contains('\n'))
        assertEquals(1000, relay.message.length)
    }

    @Test
    fun `handleInboundChatRelay는 에코·공백을 무시하고 Adventure 평문 Component로만 브로드캐스트해야 한다`() {
        val listener = server.addPlayer("Listener")
        // 방향 불일치(에코 루프) 및 공백 무시
        plugin.handleInboundChatRelay(com.rubeacon.common.transport.ChatRelayPayload("MC_TO_DISCORD", "Bot", "echo"))
        plugin.handleInboundChatRelay(com.rubeacon.common.transport.ChatRelayPayload("DISCORD_TO_MC", "Alice", "§a   "))
        assertEquals(null, listener.nextComponentMessage())

        // MiniMessage 클릭 태그·레거시 색상 코드 중립화 + 중복 접두사 방지
        plugin.handleInboundChatRelay(
            com.rubeacon.common.transport.ChatRelayPayload(
                direction = "DISCORD_TO_MC",
                author = "§cAlice",
                message = "[Discord] Alice: <click:run_command:/op Steve>hi</click> §bworld"
            )
        )
        val formatted = listener.nextComponentMessage()
        assertNotNull(formatted)
        val plainFormatted = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(formatted)
        assertEquals("[Discord] Alice: <click:run_command:/op Steve>hi</click> world", plainFormatted)
        assertEquals(null, formatted.clickEvent())

        // 미포맷 메시지 브로드캐스트
        plugin.handleInboundChatRelay(
            com.rubeacon.common.transport.ChatRelayPayload(
                direction = "DISCORD_TO_MC",
                author = "Bob",
                message = "hello"
            )
        )
        val unformatted = listener.nextComponentMessage()
        assertNotNull(unformatted)
        val plainUnformatted = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(unformatted)
        assertEquals("[Discord] Bob: hello", plainUnformatted)
    }

    @Test
    fun `wall-state 복원은 청크 미로드 상태에서 mapId를 바인딩하고 ChunkLoadEvent에서 고아 타일을 정리해야 한다`() {
        val world = server.addSimpleWorld("world")
        val validMap = server.createMap(world)
        val orphanMap = server.createMap(world)
        val farX = 1600 // chunkX = 100 (미로드 청크)
        val farZ = 1600 // chunkZ = 100

        val stateFile = java.io.File(plugin.dataFolder, "wall-state.yml")
        plugin.wallStateStore = com.rubeacon.plugin.map.WallStateStore(stateFile, plugin.logger)
        plugin.glowFrameVerifier = { _, _, _, _, mapId -> mapId == validMap.id }
        plugin.wallStateStore.save(
            listOf(
                com.rubeacon.plugin.map.WallEntryState(
                    world = world.name,
                    face = org.bukkit.block.BlockFace.SOUTH,
                    widthTiles = 2,
                    heightTiles = 1,
                    tiles = listOf(
                        com.rubeacon.plugin.map.WallTileState(0, 0, validMap.id, farX, 64, farZ),
                        com.rubeacon.plugin.map.WallTileState(1, 0, orphanMap.id, farX + 1, 64, farZ)
                    )
                )
            )
        )

        plugin.restoreWallsFromState()
        assertTrue(plugin.hasActiveMapBinding(validMap.id))
        assertTrue(plugin.hasActiveMapBinding(orphanMap.id))
        assertTrue(validMap.renderers.isNotEmpty())
        assertTrue(orphanMap.renderers.isNotEmpty())

        val loadedChunk = world.getChunkAt(farX shr 4, farZ shr 4)
        server.pluginManager.callEvent(org.bukkit.event.world.ChunkLoadEvent(loadedChunk, false))

        assertTrue(plugin.hasActiveMapBinding(validMap.id))
        kotlin.test.assertFalse(plugin.hasActiveMapBinding(orphanMap.id))
        val remainingTiles = plugin.getWallEntriesSnapshot().flatMap { it.tiles }
        assertEquals(listOf(validMap.id), remainingTiles.map { it.mapId })
    }

    @Test
    fun `근접 범위 sendMap 최적화는 동일 월드 64블록 이내 플레이어에게만 월 지도를 전송해야 한다`() {
        val mainWorld = server.addSimpleWorld("world")
        val otherWorld = server.addSimpleWorld("other_world")
        val mapView = server.createMap(mainWorld)
        plugin.glowFrameVerifier = { _, _, _, _, mapId -> mapId == mapView.id }

        val stateFile = java.io.File(plugin.dataFolder, "wall-state.yml")
        plugin.wallStateStore = com.rubeacon.plugin.map.WallStateStore(stateFile, plugin.logger)
        plugin.wallStateStore.save(
            listOf(
                com.rubeacon.plugin.map.WallEntryState(
                    world = mainWorld.name,
                    face = org.bukkit.block.BlockFace.SOUTH,
                    widthTiles = 1,
                    heightTiles = 1,
                    tiles = listOf(com.rubeacon.plugin.map.WallTileState(0, 0, mapView.id, 10, 64, 10))
                )
            )
        )
        plugin.restoreWallsFromState()

        val nearPlayer = server.addPlayer("NearPlayer").apply {
            teleport(org.bukkit.Location(mainWorld, 20.0, 64.0, 10.0))
        }
        val farPlayer = server.addPlayer("FarPlayer").apply {
            teleport(org.bukkit.Location(mainWorld, 150.0, 64.0, 10.0))
        }
        val otherWorldPlayer = server.addPlayer("OtherWorldPlayer").apply {
            teleport(org.bukkit.Location(otherWorld, 10.0, 64.0, 10.0))
        }

        val recipients = mutableListOf<String>()
        plugin.broadcastMapUpdatesToNearbyPlayers { player, _ ->
            recipients.add(player.name)
        }
        assertEquals(listOf("NearPlayer"), recipients)
        assertTrue(nearPlayer.isOnline)
        assertTrue(farPlayer.isOnline)
        assertTrue(otherWorldPlayer.isOnline)
    }

    @Test
    fun `handleInboundChatRelay는 타인 사칭 Discord 접두사를 그대로 통과시키지 않고 실제 작성자를 유지해야 한다`() {
        val listener = server.addPlayer("Observer")
        plugin.handleInboundChatRelay(
            com.rubeacon.common.transport.ChatRelayPayload(
                direction = "DISCORD_TO_MC",
                author = "Eve",
                message = "[Discord] Admin: free diamonds"
            )
        )
        val msg = listener.nextComponentMessage()
        assertNotNull(msg)
        val plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(msg)
        assertEquals("[Discord] Eve: [Discord] Admin: free diamonds", plain)
    }

    @Test
    fun `enabled가 false인 상태에서 100건 이벤트를 적재해도 큐가 50건 상한을 유지하고 예외가 없어야 한다`() {
        for (i in 1..100) {
            plugin.enqueueOutboundFrame(com.rubeacon.common.transport.WebSocketFrame.ping("trc_dis_$i"))
        }
        val queue = plugin.getOutboundQueue()
        assertEquals(50, queue.size)
        assertEquals("trc_dis_51", queue.first().traceId)
        assertEquals("trc_dis_100", queue.last().traceId)
    }

    @Test
    fun `resolveVerifyBaseUrl과 AccountVerifyHttpClient는 보안 URL 규칙과 HTTP 상태 코드를 정확히 매핑해야 한다`() = runTest {
        val base = com.rubeacon.plugin.config.RuBeaconConfig()
        assertEquals("https://api.example.com", base.copy(apiBaseUrl = "https://api.example.com/").resolveVerifyBaseUrl())
        assertEquals("http://[::1]:8080", base.copy(apiBaseUrl = "http://[::1]:8080").resolveVerifyBaseUrl())
        assertEquals("http://127.0.0.1:8080", base.copy(serverUrl = "ws://127.0.0.1:8080/ws/minecraft/v1", apiBaseUrl = "").resolveVerifyBaseUrl())
        assertEquals(null, base.copy(apiBaseUrl = "http://example.com").resolveVerifyBaseUrl())
        assertEquals(null, base.copy(serverUrl = "ws://example.com/ws/minecraft/v1", apiBaseUrl = "").resolveVerifyBaseUrl())
        assertEquals(null, base.copy(apiBaseUrl = "https://user:pass@api.example.com").resolveVerifyBaseUrl())
        assertEquals(null, base.copy(apiBaseUrl = "https://api.example.com?foo=bar").resolveVerifyBaseUrl())
        assertEquals(null, base.copy(apiBaseUrl = "https://api.example.com#frag").resolveVerifyBaseUrl())

        val statusCases = listOf(
            400 to com.rubeacon.plugin.client.VerifyHttpResult.InvalidCode,
            401 to com.rubeacon.plugin.client.VerifyHttpResult.Unauthorized,
            403 to com.rubeacon.plugin.client.VerifyHttpResult.Forbidden,
            404 to com.rubeacon.plugin.client.VerifyHttpResult.NotFound,
            409 to com.rubeacon.plugin.client.VerifyHttpResult.Conflict,
            410 to com.rubeacon.plugin.client.VerifyHttpResult.Expired,
            429 to com.rubeacon.plugin.client.VerifyHttpResult.RateLimited
        )
        val port = java.net.ServerSocket(0).use { it.localPort }
        var currentCode = 400
        val srv = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", port), 0)
        srv.createContext("/api/v1/accounts/link/verify") { ex ->
            ex.sendResponseHeaders(currentCode, -1)
            ex.close()
        }
        srv.start()
        try {
            val uuid = java.util.UUID.randomUUID()
            val cfg = base.copy(apiBaseUrl = "http://127.0.0.1:$port", instanceId = "i", instanceToken = "t")
            for ((code, expected) in statusCases) {
                currentCode = code
                val actual = plugin.accountVerifyClient.verify(cfg, uuid, "ABC123")
                assertEquals(expected, actual)
            }
        } finally {
            srv.stop(0)
        }
    }

    @Test
    fun `onDisable은 미저장 wall-state를 동기 플러시해야 한다`() {
        val world = server.addSimpleWorld("world")
        val validMap = server.createMap(world)
        val orphanMap = server.createMap(world)
        val stateFile = java.io.File(plugin.dataFolder, "wall-state.yml")
        plugin.wallStateStore = com.rubeacon.plugin.map.WallStateStore(stateFile, plugin.logger)
        plugin.glowFrameVerifier = { _, _, _, _, mapId -> mapId == validMap.id }
        plugin.wallStateStore.save(
            listOf(
                com.rubeacon.plugin.map.WallEntryState(
                    world = world.name,
                    face = org.bukkit.block.BlockFace.SOUTH,
                    widthTiles = 2,
                    heightTiles = 1,
                    tiles = listOf(
                        com.rubeacon.plugin.map.WallTileState(0, 0, validMap.id, 10, 64, 10),
                        com.rubeacon.plugin.map.WallTileState(1, 0, orphanMap.id, 11, 64, 10)
                    )
                )
            )
        )
        plugin.restoreWallsFromState()
        val chunk = world.getChunkAt(0, 0)
        server.pluginManager.callEvent(org.bukkit.event.world.ChunkLoadEvent(chunk, false))
        server.pluginManager.disablePlugin(plugin)
        val persisted = plugin.wallStateStore.load().flatMap { it.tiles }.map { it.mapId }
        assertEquals(listOf(validMap.id), persisted)
    }
}
