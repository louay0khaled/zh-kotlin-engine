package probe

import zhe.big.BigArchive
import zhe.map.BlendTileData
import zhe.map.ZhMap
import java.io.File

/**
 * Slice 30 D5 probe #3: does longDiagonal correlate with the blend
 * target region extending further along the ramp direction?
 * Args: <MapsZH.big> <mapEntryName>
 */
fun main(args: Array<String>) {
    val arc = BigArchive.parse(File(args[0]).readBytes())
    val entry = arc.entries.firstOrNull { it.name.contains(args[1], ignoreCase = true) } ?: error("map?")
    val bt = ZhMap.parse(arc.extract(entry)).blendTile ?: error("no blendtile")
    val w = bt.width; val h = bt.height
    fun classOfCell(cell: Int): Int {
        val src = BlendTileData.sourceTileOf(bt.tileIndexAt(cell))
        val cls = BlendTileData.classFor(bt.textureClasses, src) ?: return -1
        return bt.textureClasses.indexOf(cls)
    }
    fun targetClass(recTileIndex: Int): Int {
        val src = BlendTileData.sourceTileOf(recTileIndex)
        val cls = BlendTileData.classFor(bt.textureClasses, src) ?: return -1
        return bt.textureClasses.indexOf(cls)
    }
    // depth histogram by (kind, long): how many consecutive target-class
    // cells lie along the encroachment direction from this cell.
    val hist = HashMap<String, IntArray>()
    fun bump(k: String, d: Int) { hist.getOrPut(k) { IntArray(5) }[minOf(d, 4)]++ }
    for (y in 2 until h - 2) for (x in 2 until w - 2) {
        val cell = y * w + x
        val rec = bt.blendAt(cell)?.takeIf { bt.blendIndexAt(cell) > 0 } ?: continue
        val dirs = listOf(rec.horiz, rec.vert, rec.rightDiagonal, rec.leftDiagonal).count { it }
        if (dirs != 1) continue
        val tc = targetClass(rec.tileIndex); if (tc < 0) continue
        val (dx, dy, kind) = when {
            rec.horiz -> Triple(if (rec.inverted) -1 else 1, 0, "h")
            rec.vert -> Triple(0, if (rec.inverted) -1 else 1, "v")
            rec.rightDiagonal -> Triple(1, if (rec.inverted) -1 else 1, "d")
            else -> Triple(-1, if (rec.inverted) -1 else 1, "d")
        }
        var depth = 0
        var cx = x; var cy = y
        while (true) {
            cx += dx; cy += dy
            if (cx !in 0 until w || cy !in 0 until h) break
            if (classOfCell(cy * w + cx) == tc) depth++ else break
            if (depth > 4) break
        }
        bump(kind + if (rec.longDiagonal) "_long" else "_short", depth)
    }
    for ((k, v) in hist.entries.sortedBy { it.key }) {
        val total = v.sum()
        println("$k n=$total depth0=${v[0]} 1=${v[1]} 2=${v[2]} 3=${v[3]} 4+=${v[4]}")
    }
    println("================ BLENDLONG DONE ================")
}
