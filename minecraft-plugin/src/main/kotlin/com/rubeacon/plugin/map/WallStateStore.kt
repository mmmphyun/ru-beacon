package com.rubeacon.plugin.map

import org.bukkit.block.BlockFace
import org.bukkit.configuration.file.YamlConfiguration
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.logging.Logger

data class WallTileState(
    val col: Int,
    val row: Int,
    val mapId: Int,
    val x: Int,
    val y: Int,
    val z: Int
)

data class WallEntryState(
    val world: String,
    val face: BlockFace,
    val widthTiles: Int,
    val heightTiles: Int,
    val tiles: List<WallTileState>
)

/**
 * `/rubeacon wall`로 설치한 다중 지도 월 메타데이터를 `wall-state.yml`에 원자적으로 저장·복원함.
 *
 * 손상된 YAML·범위 초과 치수·비정상 방향/음수 mapId는 건너뛰어 서버 부팅을 방해하지 않음.
 */
class WallStateStore(
    private val file: File,
    private val logger: Logger
) {
    fun load(): List<WallEntryState> {
        if (!file.exists()) return emptyList()
        val yaml = try {
            val cfg = YamlConfiguration()
            cfg.load(file)
            cfg
        } catch (e: Exception) {
            logger.warning("[RuBeacon] wall-state.yml 파싱 실패 (빈 상태로 계속 진행): ${e.message}")
            return emptyList()
        }

        val rawWalls = yaml.getMapList("walls")
        val result = mutableListOf<WallEntryState>()
        for (wallMap in rawWalls.take(MAX_WALLS)) {
            val world = (wallMap["world"] as? String)?.trim().orEmpty()
            val faceName = (wallMap["face"] as? String)?.trim()?.uppercase().orEmpty()
            val face = runCatching { BlockFace.valueOf(faceName) }.getOrNull()
            val width = (wallMap["width"] as? Number)?.toInt() ?: -1
            val height = (wallMap["height"] as? Number)?.toInt() ?: -1

            if (world.isEmpty() || face == null || face !in ALLOWED_FACES || width !in 1..5 || height !in 1..4) {
                continue
            }

            val rawTiles = (wallMap["tiles"] as? List<*>) ?: continue
            val tiles = mutableListOf<WallTileState>()
            for (tileObj in rawTiles.take(width * height)) {
                val tileMap = tileObj as? Map<*, *> ?: continue
                val col = (tileMap["col"] as? Number)?.toInt() ?: -1
                val row = (tileMap["row"] as? Number)?.toInt() ?: -1
                val mapId = (tileMap["mapId"] as? Number)?.toInt() ?: -1
                val x = (tileMap["x"] as? Number)?.toInt() ?: continue
                val y = (tileMap["y"] as? Number)?.toInt() ?: continue
                val z = (tileMap["z"] as? Number)?.toInt() ?: continue
                if (col !in 0 until width || row !in 0 until height || mapId < 0) continue
                tiles.add(WallTileState(col = col, row = row, mapId = mapId, x = x, y = y, z = z))
            }
            if (tiles.isNotEmpty()) {
                result.add(
                    WallEntryState(
                        world = world,
                        face = face,
                        widthTiles = width,
                        heightTiles = height,
                        tiles = tiles
                    )
                )
            }
        }
        return result
    }

    fun save(entries: List<WallEntryState>) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }

        val yaml = YamlConfiguration()
        val serialized = entries.take(MAX_WALLS).map { entry ->
            mapOf(
                "world" to entry.world,
                "face" to entry.face.name,
                "width" to entry.widthTiles,
                "height" to entry.heightTiles,
                "tiles" to entry.tiles.map { t ->
                    mapOf(
                        "col" to t.col,
                        "row" to t.row,
                        "mapId" to t.mapId,
                        "x" to t.x,
                        "y" to t.y,
                        "z" to t.z
                    )
                }
            )
        }
        yaml.set("walls", serialized)

        val parentDir = file.parentFile ?: File(".")
        if (!parentDir.exists()) {
            parentDir.mkdirs()
        }
        val tmpFile = Files.createTempFile(parentDir.toPath(), "${file.name}.", ".tmp").toFile()
        try {
            yaml.save(tmpFile)
            try {
                Files.move(
                    tmpFile.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            logger.warning("[RuBeacon] wall-state.yml 원자적 저장 실패(직접 저장 폴백): ${e.message}")
            runCatching { yaml.save(file) }
                .onFailure { logger.severe("[RuBeacon] wall-state.yml 저장 실패: ${it.message}") }
            runCatching { tmpFile.delete() }
        }
    }

    companion object {
        const val MAX_WALLS = 64
        private val ALLOWED_FACES = setOf(BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST)
    }
}
