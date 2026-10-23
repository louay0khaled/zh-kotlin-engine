package probe

import zhe.big.BigArchive
import zhe.ini.IniParser
import zhe.map.BlendTileData
import zhe.map.ZhMap
import java.io.File

private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

fun main(args: Array<String>) {
    val arc = BigArchive.parse(File(args[0]).readBytes())
    val inizh = BigArchive.parse(File(args[1]).readBytes())
    val mapEntries = arc.entries.filter { it.name.lowercase().endsWith(".map") }

    // ---- Terrain.ini resolution table (Default first, then Terrain.ini overrides by name) ----
    val terrainByName = LinkedHashMap<String, Pair<String?, String?>>() // name -> (texture, class)
    var rawTerrainBlocks = 0
    for (suffix in listOf("default\\terrain.ini", "\\terrain.ini")) {
        val e = inizh.entries.firstOrNull {
            val n = it.name.lowercase().replace('/', '\\')
            n.endsWith(suffix) && (suffix.startsWith("default") == n.contains("\\default\\"))
        } ?: continue
        val doc = IniParser.parse(inizh.extract(e))
        val blocks = doc.blocks("Terrain")
        rawTerrainBlocks += blocks.size
        println("TERRAIN source: ${e.name} -> ${blocks.size} Terrain blocks")
        for (b in blocks) {
            val n = b.name ?: continue
            terrainByName[n] = b.field("Texture") to b.field("Class")
        }
    }
    println("TERRAIN.INI: $rawTerrainBlocks raw blocks, ${terrainByName.size} distinct names")

    var ok = 0
    var failures = 0
    var totalCells = 0L
    var cellsBlend = 0L
    var cellsExtra = 0L
    var cellsCliff = 0L
    var cellsCliffState = 0L
    var tileOutOfClass = 0L
    var classesUnresolved = sortedSetOf<String>()
    var classesResolved = 0
    var classesSeen = 0
    val versions = sortedMapOf<Int, Int>()
    var tundra: ZhMap? = null

    for (e in mapEntries) {
        val base = baseName(e.name)
        try {
            val m = ZhMap.parse(arc.extract(e))
            val bt = m.blendTile ?: throw IllegalStateException("no BlendTileData")
            val hm = m.heightMap!!
            versions[bt.version] = (versions[bt.version] ?: 0) + 1
            // range validation (the retail loader clamps these; report raw violations)
            var oob = 0
            for (cell in 0 until bt.tileCount) {
                val src = BlendTileData.sourceTileOf(bt.tileIndexAt(cell))
                if (BlendTileData.classFor(bt.textureClasses, src) == null) oob++
                if (bt.blendIndexAt(cell) !in 0 until bt.blendedTiles.size)
                    throw IllegalStateException("blend idx ${bt.blendIndexAt(cell)} >= ${bt.blendedTiles.size}")
                if (bt.cliffIndexAt(cell) !in 0 until bt.cliffTiles.size)
                    throw IllegalStateException("cliff idx ${bt.cliffIndexAt(cell)} >= ${bt.cliffTiles.size}")
                if (bt.blendIndexAt(cell) > 0) cellsBlend++
                if (bt.extraBlendIndexAt(cell) > 0) cellsExtra++
                if (bt.cliffIndexAt(cell) > 0) cellsCliff++
            }
            for (y in 0 until hm.height) for (x in 0 until hm.width) if (bt.cliffStateAt(x, y)) cellsCliffState++
            tileOutOfClass += oob
            totalCells += bt.tileCount
            for (c in bt.textureClasses) {
                classesSeen++
                if (terrainByName.containsKey(c.name)) classesResolved++ else classesUnresolved += c.name
            }
            ok++
            if (base.equals("Tournament Tundra.map", ignoreCase = true)) tundra = m
        } catch (ex: Exception) {
            failures++
            println("  BLEND FAIL $base: ${ex.javaClass.simpleName}: ${ex.message}")
        }
    }
    println("BLEND DECODE: $ok/${mapEntries.size} maps OK (failures=$failures), versions=$versions")
    println("  cells total=$totalCells blended=$cellsBlend extraBlend=$cellsExtra cliffIdx=$cellsCliff cliffStateBits=$cellsCliffState")
    println("  base tiles with no covering texture class: $tileOutOfClass")
    println("  texture classes seen=$classesSeen resolved in Terrain.ini=$classesResolved unresolved=${classesUnresolved.size} ${classesUnresolved.take(10)}")

    // ---- Tundra detail + orientation test + owner census ----
    tundra?.let { m ->
        val bt = m.blendTile!!
        val hm = m.heightMap!!
        println("TUNDRA classes (${bt.textureClasses.size}), bitmapTiles=${bt.numBitmapTiles}, blended=${bt.blendedTiles.size}, cliff=${bt.cliffTiles.size}, edgeTiles=${bt.numEdgeTiles}, edgeClasses=${bt.edgeTextureClasses.size}")
        for (c in bt.textureClasses) {
            val t = terrainByName[c.name]
            println("   class '${c.name}' first=${c.firstTile} n=${c.numTiles} grid=${c.tilesPerRow}x${c.tilesPerRow} -> texture=${t?.first} iniClass=${t?.second}")
        }
        for (c in bt.edgeTextureClasses) println("   edge class '${c.name}' first=${c.firstTile} n=${c.numTiles} grid=${c.tilesPerRow}")
        val owners = m.objects.groupingBy { (it.property("originalOwner") as? String) ?: "<none>" }.eachCount()
        println("TUNDRA owners: " + owners.entries.sortedByDescending { it.value }.joinToString(", ") { "'${it.key}' x${it.value}" })
        println("TUNDRA sides: " + m.sides.map { s -> s.joinToString("/") { "${it.key}=${it.value}" } })
        val starts = m.waypoints.filter { (it.property("waypointName") as? String)?.contains("Start") == true }
        println("TUNDRA start waypoints: ${starts.size}")
        for (s in starts) {
            val cx = (s.x / 10).toInt(); val cy = (s.y / 10).toInt()
            val hDirect = if (cx in 0 until hm.width && cy in 0 until hm.height) hm.sampleAt(cx, cy) else -1
            val hFlipped = if (cx in 0 until hm.width && cy in 0 until hm.height) hm.sampleAt(cx, hm.height - 1 - cy) else -1
            println("   '${s.property("waypointName")}' cell=($cx,$cy) height[row=cy]=$hDirect height[row=h-1-cy]=$hFlipped")
        }
        // cliff-state correlation: fraction of cliffState cells with steep local slope
        var bits = 0; var bitsSteep = 0; var noBits = 0; var noBitsSteep = 0
        for (y in 1 until hm.height - 1) for (x in 1 until hm.width - 1) {
            val h = hm.sampleAt(x, y)
            val steep = maxOf(
                kotlin.math.abs(h - hm.sampleAt(x - 1, y)), kotlin.math.abs(h - hm.sampleAt(x + 1, y)),
                kotlin.math.abs(h - hm.sampleAt(x, y - 1)), kotlin.math.abs(h - hm.sampleAt(x, y + 1))
            ) >= 20
            if (bt.cliffStateAt(x, y)) { bits++; if (steep) bitsSteep++ } else { noBits++; if (steep) noBitsSteep++ }
        }
        println("TUNDRA cliffState bits=$bits (steep $bitsSteep = ${if (bits > 0) bitsSteep * 100 / bits else 0}%), non-bits steep=${if (noBits > 0) noBitsSteep * 100 / noBits else 0}%")
        // preview tga header
        val prev = arc.entries.firstOrNull { it.name.lowercase().endsWith("tournament tundra.tga") }
        if (prev != null) {
            val b = arc.extract(prev)
            println("TUNDRA preview tga: ${b.size} B header: id=${b[0]} cmapType=${b[1]} type=${b[2]} w=${(b[12].toInt() and 0xFF) or ((b[13].toInt() and 0xFF) shl 8)} h=${(b[14].toInt() and 0xFF) or ((b[15].toInt() and 0xFF) shl 8)} bpp=${b[16]} desc=${b[17]}")
        }
    }

    // ---- Orientation test on the asymmetric ShellMap: object z vs terrain sample ----
    val shellEntry = mapEntries.firstOrNull { baseName(it.name).equals("MD_ShellMap.map", ignoreCase = true) }
    if (shellEntry != null) {
        val m = ZhMap.parse(arc.extract(shellEntry))
        val hm = m.heightMap!!
        fun err(flip: Boolean): Pair<Double, Int> {
            var sum = 0.0; var n = 0
            for (o in m.objects) {
                if (o.isWaypoint || o.z <= 0f) continue
                val cx = (o.x / 10).toInt(); val cy = (o.y / 10).toInt()
                if (cx !in 0 until hm.width || cy !in 0 until hm.height) continue
                val row = if (flip) hm.height - 1 - cy else cy
                // world height of a sample: sample * 10 * MAP_HEIGHT_SCALE(0.1) = sample * 1.0
                sum += kotlin.math.abs(o.z - hm.sampleAt(cx, row))
                n++
            }
            return (if (n > 0) sum / n else -1.0) to n
        }
        val (eDirect, n) = err(false)
        val (eFlip, _) = err(true)
        println("SHELLMAP orientation: objects used=$n meanAbsErr z-vs-sample row=cy: $eDirect, row=h-1-cy: $eFlip")
    }
}
