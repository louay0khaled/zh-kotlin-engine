package probe

import zhe.big.BigArchive
import zhe.map.BlendTileData
import zhe.map.ZhMap
import java.io.File

/**
 * Slice 30 D5 probe #2: derive the blend-flag geometry from the map
 * itself. For each single-flag blend record, check which NEIGHBOUR
 * cell's base texture class equals the record's blend-target class —
 * aggregated counts reveal which side each flag (and the inverted
 * bit) points to. Args: <MapsZH.big> <mapEntryName>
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
    // counts[flagKey][neighbour] = matches
    val counts = HashMap<String, IntArray>()
    fun bump(key: String, idx: Int) { counts.getOrPut(key) { IntArray(8) }[idx]++ }
    // neighbour indices: 0=L 1=R 2=Ym 3=Yp 4=TL 5=TR 6=BL 7=BR (map coords, y down as stored)
    for (y in 1 until h - 1) for (x in 1 until w - 1) {
        val cell = y * w + x
        for (rec in listOfNotNull(bt.blendAt(cell)?.takeIf { bt.blendIndexAt(cell) > 0 },
                                  bt.extraBlendAt(cell)?.takeIf { bt.extraBlendIndexAt(cell) > 0 })) {
            val dirs = listOf(rec.horiz, rec.vert, rec.rightDiagonal, rec.leftDiagonal).count { it }
            if (dirs != 1) continue
            val key = when {
                rec.horiz -> "h"
                rec.vert -> "v"
                rec.rightDiagonal -> "rd"
                else -> "ld"
            } + if (rec.inverted) "_inv" else ""
            val tc = targetClass(rec.tileIndex)
            if (tc < 0) continue
            val neigh = intArrayOf(
                classOfCell(cell - 1), classOfCell(cell + 1),
                classOfCell(cell - w), classOfCell(cell + w),
                classOfCell(cell - w - 1), classOfCell(cell - w + 1),
                classOfCell(cell + w - 1), classOfCell(cell + w + 1)
            )
            for (i in 0..7) if (neigh[i] == tc) bump(key, i)
        }
    }
    val names = arrayOf("L", "R", "Y-", "Y+", "TL", "TR", "BL", "BR")
    for ((k, v) in counts.entries.sortedBy { it.key }) {
        println("$k: " + v.indices.joinToString(" ") { "${names[it]}=${v[it]}" })
    }
    println("================ BLENDDIR DONE ================")
}
