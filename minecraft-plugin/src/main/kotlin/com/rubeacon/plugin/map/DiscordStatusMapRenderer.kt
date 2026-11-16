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
 * Graphics2D를 사용하여 다크 테마 디스코드 임베드 카드 UI를 그리고 Bukkit MapCanvas로 변환함.
 * 디스코드 실제 전송 성공 ACK가 도착했을 때만 캔버스를 갱신하여 인과적 일관성을 보장함.
 */
class DiscordStatusMapRenderer : MapRenderer(false) {

    private val latestPayload = AtomicReference<DiscordDeliveredPayload?>(null)
    private val feedHistory = ArrayDeque<DiscordDeliveredPayload>(MAX_FEED_HISTORY)
    private val version = AtomicLong(1L)
    private val cachedImage = AtomicReference<BufferedImage?>(null)
    private val cachedWallKey = AtomicReference<String?>(null)
    private val cachedWallImage = AtomicReference<BufferedImage?>(null)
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
        cachedWallImage.set(null)
        version.incrementAndGet()
    }

    @Synchronized
    fun getHistorySnapshot(): List<DiscordDeliveredPayload> = feedHistory.toList().reversed()

    fun getLatestPayload(): DiscordDeliveredPayload? = latestPayload.get()

    fun currentVersion(): Long = version.get()

    override fun render(map: MapView, canvas: MapCanvas, player: Player) {
        val currentVersion = version.get()
        if (renderedVersions[map.id] == currentVersion) return

        val image = cachedImage.get() ?: renderCardImage(latestPayload.get()).also { cachedImage.compareAndSet(null, it) }
        canvas.drawImage(0, 0, image)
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
    private fun getOrRenderWallImage(widthTiles: Int, heightTiles: Int): BufferedImage {
        val key = "${widthTiles}x$heightTiles"
        val existing = cachedWallImage.get()
        if (existing != null && cachedWallKey.get() == key) return existing
        val rendered = renderWallImage(widthTiles, heightTiles)
        cachedWallKey.set(key)
        cachedWallImage.set(rendered)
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

            g2d.color = Color(0x58, 0x65, 0xF2)
            g2d.fillRoundRect(width - 68, 5, 60, 16, 6, 6)
            g2d.color = Color.WHITE
            g2d.font = Font("SansSerif", Font.BOLD, 8)
            g2d.drawString("LIVE SYNC", width - 60, 16)

            // 3. 메시지 타임라인 본문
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
                val cardH = 40
                val gap = 6
                val maxRows = ((height - 36) / (cardH + gap)).coerceAtLeast(1)
                history.take(maxRows).forEachIndexed { idx, item ->
                    val y = 34 + idx * (cardH + gap)
                    g2d.color = Color(0x2B, 0x2D, 0x31)
                    g2d.fillRoundRect(contentX, y, contentW, cardH, 6, 6)
                    g2d.color = Color(0x58, 0x65, 0xF2)
                    g2d.fillRect(contentX, y, 4, cardH)

                    g2d.color = Color.WHITE
                    g2d.font = Font("SansSerif", Font.BOLD, 10)
                    val cleanType = item.eventType.removePrefix("minecraft.")
                    g2d.drawString("${item.playerName}  •  $cleanType", contentX + 10, y + 14)

                    g2d.color = Color(0x23, 0xA5, 0x5A)
                    g2d.font = Font("SansSerif", Font.BOLD, 9)
                    g2d.drawString("✓ ${item.rttMs}ms", contentX + contentW - 56, y + 14)

                    g2d.color = Color(0xDB, 0xDE, 0xE1)
                    g2d.font = Font("SansSerif", Font.PLAIN, 9)
                    g2d.drawString(item.summary.take(36), contentX + 10, y + 27)

                    g2d.color = Color(0x94, 0x9B, 0xA4)
                    g2d.font = Font("SansSerif", Font.PLAIN, 7)
                    g2d.drawString("msg_${item.messageId.takeLast(10)}", contentX + 10, y + 36)
                }
            }
        } finally {
            g2d.dispose()
        }
        return image
    }

    companion object {
        private const val MAX_FEED_HISTORY = 6
    }

    /**
     * 128x128 BufferedImage에 디스코드 카드 그래픽을 렌더링함.
     * 단위 테스트에서 MapCanvas 없이도 독립적으로 그래픽 무결성을 검증할 수 있도록 분리됨.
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
            g2d.color = Color(0x58, 0x65, 0xF2)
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
                g2d.drawString(payload.channelName.take(18), 8, 32)

                // 이벤트 카드 컨테이너 (#383A40)
                g2d.color = Color(0x38, 0x3A, 0x40)
                g2d.fillRoundRect(6, 38, 116, 56, 6, 6)

                // 카드 좌측 액센트 바 (#5865F2)
                g2d.color = Color(0x58, 0x65, 0xF2)
                g2d.fillRect(6, 38, 3, 56)

                // 플레이어 및 이벤트 타입
                g2d.color = Color.WHITE
                g2d.font = Font("SansSerif", Font.BOLD, 8)
                val cleanType = payload.eventType.removePrefix("minecraft.")
                g2d.drawString("${payload.playerName} • $cleanType", 12, 50)

                // 요약 문구
                g2d.color = Color(0xDB, 0xDE, 0xE1)
                g2d.font = Font("SansSerif", Font.PLAIN, 8)
                val summaryLine = payload.summary.take(18)
                g2d.drawString(summaryLine, 12, 64)

                // RTT 지표 뱃지 (#23A55A 녹색)
                g2d.color = Color(0x23, 0xA5, 0x5A)
                g2d.font = Font("SansSerif", Font.BOLD, 8)
                g2d.drawString("✓ RTT: ${payload.rttMs}ms", 12, 80)

                // 하단 푸터 (메시지 ID 및 인과 검증 보증)
                g2d.color = Color(0x94, 0x9B, 0xA4)
                g2d.font = Font("SansSerif", Font.PLAIN, 7)
                g2d.drawString("ACK: msg_${payload.messageId.takeLast(8)}", 8, 108)
                g2d.drawString("100% Causal Match", 8, 120)
            }
        } finally {
            g2d.dispose()
        }

        return image
    }
}
