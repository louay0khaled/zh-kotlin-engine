package probe

import zhe.big.BigArchive
import zhe.map.ZhMap
import java.io.File

/**
 * Slice 30 D5 probe: what edge (blend-alpha) texture classes and
 * blend-record shapes does a retail map actually carry?
 * Args: <MapsZH.big> <mapEntryName>
 */
fun main(args: Array<String>) {
    val arc = BigArchive.parse(File(args[0]).readBytes())
    val entry = arc.entries.firstOrNull { it.name.contains(args[1], ignoreCase = true) }
        ?: error("map entry not found")
    val map = ZhMap.parse(arc.extract(entry))
    val bt = map.blendTile ?: error("no BlendTileData")
    println("map=${entry.name} grid=${bt.width}x${bt.height} bitmapTiles=${bt.numBitmapTiles} edgeTiles=${bt.numEdgeTiles}")
    println("texture classes:")
    for (c in bt.textureClasses) println("  ${c.name} first=${c.firstTile} num=${c.numTiles} perRow=${c.tilesPerRow}")
    println("edge classes:")
    for (c in bt.edgeTextureClasses) println("  ${c.name} first=${c.firstTile} num=${c.numTiles} perRow=${c.tilesPerRow}")
    val shapes = LinkedHashMap<String, Int>()
    var custom = 0
    for (rec in bt.blendedTiles.drop(1)) {
        val key = "h=${rec.horiz} v=${rec.vert} rd=${rec.rightDiagonal} ld=${rec.leftDiagonal} inv=${rec.inverted} long=${rec.longDiagonal}"
        shapes[key] = (shapes[key] ?: 0) + 1
        if (rec.customBlendEdgeClass >= 0) custom++
    }
    println("blend records=${bt.blendedTiles.size - 1} customEdgeClass>=0: $custom")
    for ((k, v) in shapes.entries.sortedByDescending { it.value }.take(12)) println("  $v x $k")
    println("================ EDGE PROBE DONE ================")
}
