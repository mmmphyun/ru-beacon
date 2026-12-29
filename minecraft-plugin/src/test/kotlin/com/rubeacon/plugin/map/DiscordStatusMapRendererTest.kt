package com.rubeacon.plugin.map

import com.rubeacon.common.transport.DiscordDeliveredPayload
import com.rubeacon.common.transport.EmbedFieldDto
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage

class DiscordStatusMapRendererTest {

    @Test
    fun `대기 상태(null 페이로드) 렌더링 시 128x128 이미지가 정상 생성된다`() {
        val renderer = DiscordStatusMapRenderer()
        val image: BufferedImage = renderer.renderCardImage(null)

        assertEquals(128, image.width)
        assertEquals(128, image.height)
        val headerPixel = image.getRGB(10, 5)
        assertEquals(0x58, (headerPixel shr 16) and 0xFF)
        assertEquals(0x65, (headerPixel shr 8) and 0xFF)
        assertEquals(0xF2, headerPixel and 0xFF)
    }

    @Test
    fun `디스코드 Rich Embed 색상·제목·필드가 카드와 월 좌측 액센트 바에 1대1 반영된다`() {
        val renderer = DiscordStatusMapRenderer()
        val payload = DiscordDeliveredPayload(
            eventId = "evt_01",
            eventType = "minecraft.block.break",
            playerName = "Steve",
            messageId = "987654321012345678",
            channelName = "#인게임-실시간-로그",
            occurredAt = "2026-11-10T12:00:00Z",
            confirmedAt = "2026-11-10T12:00:00.125Z",
            rttMs = 125L,
            summary = "다이아몬드 원석 채굴",
            embedTitle = "다이아몬드 채굴 달성",
            embedColor = 0x00FF88,
            embedFields = listOf(
                EmbedFieldDto("월드", "world", inline = true),
                EmbedFieldDto("블록", "DIAMOND_ORE", inline = true)
            )
        )

        renderer.update(payload)
        assertEquals(payload, renderer.getLatestPayload())

        val card: BufferedImage = renderer.renderCardImage(payload)
        assertEquals(128, card.width)
        assertEquals(128, card.height)
        val cardBar = card.getRGB(7, 50)
        assertEquals(0x00, (cardBar shr 16) and 0xFF)
        assertEquals(0xFF, (cardBar shr 8) and 0xFF)
        assertEquals(0x88, cardBar and 0xFF)

        val wall: BufferedImage = renderer.renderWallImage(3, 2)
        assertEquals(384, wall.width)
        assertEquals(256, wall.height)
        // 사이드바(76) + 여백(10) = 86, 상단 카드 시작 y=32 -> 액센트 바 픽셀 확인
        val wallBar = wall.getRGB(87, 45)
        assertEquals(0x00, (wallBar shr 16) and 0xFF)
        assertEquals(0xFF, (wallBar shr 8) and 0xFF)
        assertEquals(0x88, wallBar and 0xFF)
        assertEquals(1, renderer.getHistorySnapshot().size)
        assertNotNull(wall)
    }

    @Test
    fun `타일 크기별 독립 캐시는 스래싱 없이 재사용되고 update 시 즉시 무효화된다`() {
        val renderer = DiscordStatusMapRenderer()
        val img3x2First = renderer.getOrRenderWallImage(3, 2)
        val img2x1 = renderer.getOrRenderWallImage(2, 1)
        val img3x2Second = renderer.getOrRenderWallImage(3, 2)

        assertSame(img3x2First, img3x2Second)
        assertNotSame(img3x2First, img2x1)

        renderer.update(
            DiscordDeliveredPayload(
                eventId = "evt_02",
                eventType = "minecraft.player.level_up",
                playerName = "Alex",
                messageId = "123456789012345678",
                channelName = "#알림",
                occurredAt = "2026-11-10T12:01:00Z",
                confirmedAt = "2026-11-10T12:01:00.090Z",
                rttMs = 90L,
                summary = "레벨 30 달성"
            )
        )
        val img3x2AfterUpdate = renderer.getOrRenderWallImage(3, 2)
        assertNotSame(img3x2First, img3x2AfterUpdate)
    }

    @Test
    fun `embedColor가 null이면 Blurple 기본 색상을 사용하고 캐시 상한(16) 초과 시 기존 항목을 비운다`() {
        val renderer = DiscordStatusMapRenderer()
        val fallback = DiscordStatusMapRenderer.resolveEmbedColor(null)
        assertEquals(0x58, fallback.red)
        assertEquals(0x65, fallback.green)
        assertEquals(0xF2, fallback.blue)

        val first = renderer.getOrRenderWallImage(1, 1)
        for (w in 1..4) {
            for (h in 1..4) {
                renderer.getOrRenderWallImage(w, h)
            }
        }
        // 17번째 서로 다른 크기를 삽입해 캐시 상한 eviction을 트리거
        renderer.getOrRenderWallImage(5, 1)
        val afterEvict = renderer.getOrRenderWallImage(1, 1)
        assertNotSame(first, afterEvict)
    }

    @Test
    fun `preRenderAndSwap은 백그라운드에서 카드와 월 이미지를 사전 렌더링해 캐시에 적재한다`() = kotlinx.coroutines.runBlocking {
        val renderer = DiscordStatusMapRenderer()
        val payload = DiscordDeliveredPayload(
            eventId = "evt_pre_1",
            eventType = "minecraft.player.level_up",
            playerName = "PreRender",
            messageId = "999888777666555444",
            channelName = "#알림",
            occurredAt = "2026-11-10T12:00:00Z",
            confirmedAt = "2026-11-10T12:00:00.050Z",
            rttMs = 50L,
            summary = "비동기 스왑"
        )
        renderer.preRenderAndSwap(payload, setOf(2 to 1))
        assertEquals("PreRender", renderer.getLatestPayload()?.playerName)
        assertEquals(2L, renderer.currentVersion())
        renderer.evictMap(1)
    }
}
