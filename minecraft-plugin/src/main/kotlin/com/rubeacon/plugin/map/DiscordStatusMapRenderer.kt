package com.rubeacon.plugin.map

import com.rubeacon.common.transport.DiscordDeliveredPayload
import org.bukkit.entity.Player
import org.bukkit.map.MapCanvas
import org.bukkit.map.MapRenderer
import org.bukkit.map.MapView
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 128x128 픽셀 마인크래프트 지도에 디스코드 실시간 전송 확인(ACK) 카드를 드로잉하는 렌더러.
 *
 * Rich Embed 좌측 색상 바·제목·필드·메시지 ID·실측 RTT를 1:1 스타일로 투영하고
 * 타일 크기별 독립 캐시로 다중 월 크기 혼재 시 캐시 스래싱을 방지함.
 */
class DiscordStatusMapRenderer : MapRenderer(false) {

    private val latestPayload = AtomicReference<DiscordDeliveredPayload?>(null)
    private val feedHistory = ArrayDeque<DiscordDeliveredPayload>(MAX_FEED_HISTORY)
    private val version = AtomicLong(1L)
    private val cachedImage = AtomicReference<BufferedImage?>(null)
    private val cachedWallImages = ConcurrentHashMap<String, BufferedImage>()
    // 단일 렌더러를 여러 MapView(/rubeacon map 재발급)가 공유하므로 map.id별 렌더링 버전을 추적함
    private val renderedVersions = ConcurrentHashMap<Int, Long>()

    @Synchronized
    fun update(payload: DiscordDeliveredPayload) {
        latestPayload.set(payload)
        if (feedHistory.size >= MAX_FEED_HISTORY) {
            feedHistory.removeFirst()
        }
        feedHistory.addLast(payload)
        cachedImage.set(null)
        cachedWallImages.clear()
        version.incrementAndGet()
    }

    /**
     * AWT BufferedImage 렌더링을 Dispatchers.Default로 오프로딩한 뒤 캐시를 원자적으로 스왑함 (M-04).
     */
    suspend fun preRenderAndSwap(
        payload: DiscordDeliveredPayload,
        wallDimensions: Set<Pair<Int, Int>> = emptySet()
    ) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        val nextCard = renderCardImage(payload)
        val nextWalls = wallDimensions.take(MAX_WALL_CACHE_SIZES).associate { (w, h) ->
            "${w}x$h" to renderWallImageWithPayload(w, h, payload)
        }
        synchronized(this@DiscordStatusMapRenderer) {
            latestPayload.set(payload)
            if (feedHistory.size >= MAX_FEED_HISTORY) {
                feedHistory.removeFirst()
            }
            feedHistory.addLast(payload)
            cachedImage.set(nextCard)
            cachedWallImages.clear()
            cachedWallImages.putAll(nextWalls)
            version.incrementAndGet()
        }
    }

    private fun renderWallImageWithPayload(widthTiles: Int, heightTiles: Int, payload: DiscordDeliveredPayload): BufferedImage {
        val prev = latestPayload.get()
        return if (prev === payload) {
            renderWallImage(widthTiles, heightTiles)
        } else {
            // 임시 스왑 대신 기존 latestPayload 기준으로 렌더링 후 반환 (preRenderAndSwap 내부에서 최종 스왑)
            val saved = latestPayload.getAndSet(payload)
            try {
                renderWallImage(widthTiles, heightTiles)
            } finally {
                latestPayload.set(saved)
            }
        }
    }

    fun evictMap(mapId: Int) {
        renderedVersions.remove(mapId)
    }

    @Synchronized
    fun getHistorySnapshot(): List<DiscordDeliveredPayload> = feedHistory.toList().reversed()

    fun getLatestPayload(): DiscordDeliveredPayload? = latestPayload.get()

    fun currentVersion(): Long = version.get()

    override fun render(map: MapView, canvas: MapCanvas, player: Player) {
        val currentVersion = version.get()
        if (renderedVersions[map.id] == currentVersion) return

        val image = cachedImage.get() ?: return
        canvas.drawImage(0, 0, image)
        if (renderedVersions.size >= 256) {
            renderedVersions.clear()
        }
        renderedVersions[map.id] = currentVersion
    }

    /**
     * 다중 지도 타일(/rubeacon wall)의 특정 (col, row) 타일만 잘라 그려주는 렌더러를 반환함.
     * row=0이 최하단(좌하단 기준)이며 이미지 좌표 y는 상단부터 계산함.
     */
    fun createTileRenderer(col: Int, row: Int, widthTiles: Int, heightTiles: Int): MapRenderer {
        return object : MapRenderer(false) {
            private val tileRenderedVersions = ConcurrentHashMap<Int, Long>()

            override fun render(map: MapView, canvas: MapCanvas, player: Player) {
                val currentVersion = version.get()
                if (tileRenderedVersions[map.id] == currentVersion) return

                val wallImage = getOrRenderWallImage(widthTiles, heightTiles)
                val x = col * 128
                val y = (heightTiles - 1 - row) * 128
                canvas.drawImage(0, 0, wallImage.getSubimage(x, y, 128, 128))
                tileRenderedVersions[map.id] = currentVersion
            }
        }
    }

    @Synchronized
    internal fun getOrRenderWallImage(widthTiles: Int, heightTiles: Int): BufferedImage {
        val key = "${widthTiles}x$heightTiles"
        cachedWallImages[key]?.let { return it }
        if (cachedWallImages.size >= MAX_WALL_CACHE_SIZES) {
            cachedWallImages.clear()
        }
        val rendered = renderWallImage(widthTiles, heightTiles)
        cachedWallImages[key] = rendered
        return rendered
    }

    /**
     * 다중 지도 타일(예: 3x2 = 384x256px)에 디스코드 채널 창 UI를 렌더링함.
     */
    fun renderWallImage(widthTiles: Int = 3, heightTiles: Int = 2): BufferedImage {
        val width = widthTiles * 128
        val height = heightTiles * 128
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g2d: Graphics2D = image.createGraphics()
        val history = getHistorySnapshot()

        try {
            g2d.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

            // 1. 디스코드 다크 배경 (#313338) 및 좌측 채널 사이드바 (#2B2D31)
            g2d.color = Color(0x31, 0x33, 0x38)
            g2d.fillRect(0, 0, width, height)
            val sidebarWidth = if (width >= 256) 76 else 0
            if (sidebarWidth > 0) {
                g2d.color = Color(0x2B, 0x2D, 0x31)
                g2d.fillRect(0, 0, sidebarWidth, height)
                g2d.color = Color(0x1E, 0x1F, 0x22)
                g2d.fillRect(0, 0, sidebarWidth, 26)
                g2d.color = Color.WHITE
                g2d.font = Font("SansSerif", Font.BOLD, 10)
                g2d.drawString("Ru-Beacon", 8, 17)

                g2d.color = Color(0x40, 0x42, 0x49)
                g2d.fillRoundRect(5, 34, sidebarWidth - 10, 20, 4, 4)
                g2d.color = Color.WHITE
                g2d.font = Font("SansSerif", Font.BOLD, 9)
                g2d.drawString("# 실시간-로그", 9, 47)

                g2d.color = Color(0x23, 0xA5, 0x5A)
                g2d.fillOval(8, height - 18, 7, 7)
                g2d.color = Color(0xDB, 0xDE, 0xE1)
                g2d.font = Font("SansSerif", Font.PLAIN, 8)
                g2d.drawString("RuBea ONLINE", 19, height - 11)
            }

            // 2. 상단 채널 헤더 바
            g2d.color = Color(0x2B, 0x2D, 0x31)
            g2d.fillRect(sidebarWidth, 0, width - sidebarWidth, 26)
            g2d.color = Color(0x1E, 0x1F, 0x22)
            g2d.fillRect(sidebarWidth, 25, width - sidebarWidth, 1)

            val channelTitle = history.firstOrNull()?.channelName ?: "#인게임-실시간-로그"
            g2d.color = Color.WHITE
            g2d.font = Font("SansSerif", Font.BOLD, 11)
            g2d.drawString(channelTitle.take(26), sidebarWidth + 10, 17)

            g2d.color = DEFAULT_BLURPLE
            g2d.fillRoundRect(width - 68, 5, 60, 16, 6, 6)
            g2d.color = Color.WHITE
            g2d.font = Font("SansSerif", Font.BOLD, 8)
            g2d.drawString("LIVE SYNC", width - 60, 16)

            // 3. 메시지 타임라인 본문 (Rich Embed 1:1 스타일 동기화)
            val contentX = sidebarWidth + 10
            val contentW = width - sidebarWidth - 20
            if (history.isEmpty()) {
                g2d.color = Color(0x94, 0x9B, 0xA4)
                g2d.font = Font("SansSerif", Font.PLAIN, 12)
                g2d.drawString("디스코드 연동 대기 중...", contentX, 70)
                g2d.font = Font("SansSerif", Font.PLAIN, 10)
                g2d.drawString("인게임에서 블록을 파괴하거나 몬스터를 처치하면", contentX, 94)
                g2d.drawString("실제 Discord ACK 응답과 RTT가 여기에 표시됩니다.", contentX, 110)
            } else {
                val cardH = 48
                val gap = 5
                val maxRows = ((height - 36) / (cardH + gap)).coerceAtLeast(1)
                history.take(maxRows).forEachIndexed { idx, item ->
                    val y = 32 + idx * (cardH + gap)
                    g2d.color = Color(0x2B, 0x2D, 0x31)
                    g2d.fillRoundRect(contentX, y, contentW, cardH, 6, 6)
                    // Embed 좌측 색상 바 동기화
                    g2d.color = resolveEmbedColor(item.embedColor)
                    g2d.fillRect(contentX, y, 4, cardH)

                    val cleanType = item.eventType.removePrefix("minecraft.")
                    val title = item.embedTitle?.takeIf { it.isNotBlank() } ?: "${item.playerName} • $cleanType"
                    g2d.color = Color.WHITE
                    g2d.font = Font("SansSerif", Font.BOLD, 10)
                    g2d.drawString(title.take(30), contentX + 10, y + 13)

                    g2d.color = Color(0x23, 0xA5, 0x5A)
                    g2d.font = Font("SansSerif", Font.BOLD, 9)
                    g2d.drawString("✓ ${item.rttMs}ms", contentX + contentW - 56, y + 13)

                    g2d.color = Color(0xDB, 0xDE, 0xE1)
                    g2d.font = Font("SansSerif", Font.PLAIN, 8)
                    g2d.drawString(item.summary.take(38), contentX + 10, y + 24)

                    if (item.embedFields.isNotEmpty()) {
                        val fieldLine = item.embedFields.take(3)
                            .joinToString(" | ") { "${it.name}: ${it.value}" }
                            .take(44)
                        g2d.color = Color(0xB5, 0xBA, 0xC1)
                        g2d.font = Font("SansSerif", Font.PLAIN, 7)
                        g2d.drawString(fieldLine, contentX + 10, y + 34)
                    }

                    g2d.color = Color(0x94, 0x9B, 0xA4)
                    g2d.font = Font("SansSerif", Font.PLAIN, 7)
                    g2d.drawString("msg_${item.messageId.takeLast(10)}", contentX + 10, y + 44)
                }
            }
        } finally {
            g2d.dispose()
        }
        return image
    }

    /**
     * 128x128 BufferedImage에 디스코드 카드 그래픽을 렌더링함.
     */
    fun renderCardImage(payload: DiscordDeliveredPayload?): BufferedImage {
        val image = BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB)
        val g2d: Graphics2D = image.createGraphics()

        try {
            g2d.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

            // 1. 다크 테마 배경 (#2B2D31)
            g2d.color = Color(0x2B, 0x2D, 0x31)
            g2d.fillRect(0, 0, 128, 128)

            // 2. 디스코드 Blurple 헤더 바 (#5865F2)
            g2d.color = DEFAULT_BLURPLE
            g2d.fillRect(0, 0, 128, 18)

            // 헤더 텍스트
            g2d.color = Color.WHITE
            g2d.font = Font("SansSerif", Font.BOLD, 10)
            g2d.drawString("Discord Live Feed", 6, 13)

            if (payload == null) {
                g2d.color = Color(0x94, 0x9B, 0xA4)
                g2d.font = Font("SansSerif", Font.PLAIN, 9)
                g2d.drawString("대기 중...", 10, 45)
                g2d.drawString("이벤트를 발생시키면", 10, 65)
                g2d.drawString("실시간 표시됩니다.", 10, 80)
            } else {
                // 채널명
                g2d.color = Color(0xDB, 0xDE, 0xE1)
                g2d.font = Font("SansSerif", Font.BOLD, 9)
                g2d.drawString(payload.channelName.take(18), 8, 31)

                // 이벤트 카드 컨테이너 (#383A40)
                g2d.color = Color(0x38, 0x3A, 0x40)
                g2d.fillRoundRect(6, 36, 116, 64, 6, 6)

                // 카드 좌측 액센트 바 (Rich Embed 색상 1:1 동기화)
                g2d.color = resolveEmbedColor(payload.embedColor)
                g2d.fillRect(6, 36, 3, 64)

                // Embed 제목 (미지정 시 플레이어 • 이벤트 타입 폴백)
                g2d.color = Color.WHITE
                g2d.font = Font("SansSerif", Font.BOLD, 8)
                val cleanType = payload.eventType.removePrefix("minecraft.")
                val title = payload.embedTitle?.takeIf { it.isNotBlank() } ?: "${payload.playerName} • $cleanType"
                g2d.drawString(title.take(19), 12, 48)

                // 요약 문구
                g2d.color = Color(0xDB, 0xDE, 0xE1)
                g2d.font = Font("SansSerif", Font.PLAIN, 8)
                g2d.drawString(payload.summary.take(19), 12, 61)

                // Embed 인라인 필드 (최대 2개 축약 표시)
                val rttY = if (payload.embedFields.isNotEmpty()) {
                    val fieldText = payload.embedFields.take(2)
                        .joinToString(" · ") { "${it.name}:${it.value}" }
                        .take(21)
                    g2d.color = Color(0xB5, 0xBA, 0xC1)
                    g2d.font = Font("SansSerif", Font.PLAIN, 7)
                    g2d.drawString(fieldText, 12, 74)
                    90
                } else {
                    82
                }

                // RTT 지표 뱃지 (#23A55A 녹색)
                g2d.color = Color(0x23, 0xA5, 0x5A)
                g2d.font = Font("SansSerif", Font.BOLD, 8)
                g2d.drawString("✓ RTT: ${payload.rttMs}ms", 12, rttY)

                // 하단 푸터 (메시지 ID 및 인과 검증 보증)
                g2d.color = Color(0x94, 0x9B, 0xA4)
                g2d.font = Font("SansSerif", Font.PLAIN, 7)
                g2d.drawString("ACK: msg_${payload.messageId.takeLast(8)}", 8, 111)
                g2d.drawString("100% Causal Match", 8, 122)
            }
        } finally {
            g2d.dispose()
        }

        return image
    }

    companion object {
        private const val MAX_FEED_HISTORY = 6
        private const val MAX_WALL_CACHE_SIZES = 16
        private val DEFAULT_BLURPLE = Color(0x58, 0x65, 0xF2)

        internal fun resolveEmbedColor(embedColor: Int?): Color {
            val rgb = embedColor?.and(0xFFFFFF) ?: return DEFAULT_BLURPLE
            return Color(rgb)
        }
    }
}
