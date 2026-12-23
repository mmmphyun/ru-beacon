package com.rubeacon.plugin.map

import org.bukkit.block.BlockFace
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WallStateStoreTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `wall-state 저장 및 로드 왕복이 정확히 보존되어야 한다`() {
        val file = tempDir.resolve("wall-state.yml").toFile()
        val store = WallStateStore(file, Logger.getLogger("WallStateStoreTest"))
        val expected = listOf(
            WallEntryState(
                world = "world",
                face = BlockFace.SOUTH,
                widthTiles = 3,
                heightTiles = 2,
                tiles = listOf(
                    WallTileState(col = 0, row = 0, mapId = 1, x = 10, y = 64, z = 20),
                    WallTileState(col = 1, row = 0, mapId = 2, x = 11, y = 64, z = 20)
                )
            )
        )

        store.save(expected)
        assertTrue(file.exists())
        val loaded = store.load()
        assertEquals(expected, loaded)
    }

    @Test
    fun `손상된 YAML 파일 로드 시 예외 없이 빈 목록을 반환해야 한다`() {
        val file = tempDir.resolve("wall-state.yml").toFile()
        file.writeText(":::invalid_yaml:::\n\t[unclosed")
        val store = WallStateStore(file, Logger.getLogger("WallStateStoreTest"))

        val loaded = store.load()
        assertTrue(loaded.isEmpty())
    }

    @Test
    fun `범위 초과 치수·비정상 방향·음수 mapId 항목은 필터링되어야 한다`() {
        val file = tempDir.resolve("wall-state.yml").toFile()
        file.writeText(
            """
            walls:
              - world: world
                face: UP
                width: 3
                height: 2
                tiles:
                  - { col: 0, row: 0, mapId: 1, x: 0, y: 64, z: 0 }
              - world: world
                face: NORTH
                width: 9
                height: 2
                tiles:
                  - { col: 0, row: 0, mapId: 2, x: 0, y: 64, z: 0 }
              - world: world
                face: EAST
                width: 3
                height: 2
                tiles:
                  - { col: 0, row: 0, mapId: -5, x: 0, y: 64, z: 0 }
                  - { col: 5, row: 0, mapId: 3, x: 0, y: 64, z: 0 }
                  - { col: 1, row: 1, mapId: 7, x: 3, y: 65, z: 4 }
            """.trimIndent()
        )
        val store = WallStateStore(file, Logger.getLogger("WallStateStoreTest"))
        val loaded = store.load()

        assertEquals(1, loaded.size)
        assertEquals(BlockFace.EAST, loaded[0].face)
        assertEquals(1, loaded[0].tiles.size)
        assertEquals(7, loaded[0].tiles[0].mapId)
    }
}
