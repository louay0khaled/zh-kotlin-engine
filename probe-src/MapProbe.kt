package probe

import zhe.big.BigArchive
import zhe.ini.IniParser
import zhe.map.ZhMap
import java.awt.image.BufferedImage
import java.io.File
import java.util.zip.CRC32
import javax.imageio.ImageIO

private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

private fun detail(map: ZhMap, label: String, storedSize: Int) {
    val hm = map.heightMap
    println("MAP $label (stored $storedSize B)")
    println("  sections: " + map.sections.joinToString(", ") { "${it.name}(type ${it.typeTag}, ${it.size} B)" })
    if (hm != null) {
        val playableX = hm.width - 2 * hm.borderSize
        val playableY = hm.height - 2 * hm.borderSize
        println(
            "  heightmap: ${hm.width}x${hm.height} border=${hm.borderSize} playable=${playableX}x$playableY" +
                " areas=${hm.areas} samples=${hm.samples.size} (w*h=${hm.width * hm.height})" +
                " min=${hm.minSample} max=${hm.maxSample}"
        )
    }
    println("  world: " + map.worldProperties.joinToString(", ") { "${it.key}=${it.value}" })
    val top = map.objects.groupingBy { it.typeName }.eachCount().entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).take(10)
    println("  objects: ${map.objects.size} total, ${map.objects.map { it.typeName }.distinct().size} distinct types")
    println("  top-10 types: " + top.joinToString(", ") { "${it.key} x${it.value}" })
    map.objects.firstOrNull()?.let {
        println(
            "  first object: '${it.typeName}' pos=(${it.x}, ${it.y}, ${it.z}) angle=${it.angle}" +
                " declaredProps=${it.declaredPropertyCount} dictEntries=${it.properties.size}" +
                " props=" + it.properties.joinToString(", ") { p -> "${p.key}=${p.value}" }
        )
    }
    println(
        "  waypoints: ${map.waypoints.size} waypoint objects, ${map.waypointLinks.size} link pairs" +
            (map.waypointLinks.firstOrNull()?.let { " first=${it} last=${map.waypointLinks.last()}" } ?: "")
    )
    val sidesSize = map.section("SidesList")?.size ?: 0
    println("  sides: ${map.sides.size} (dict bytes consumed ${map.sidesBytesConsumed}/$sidesSize)")
    map.sides.firstOrNull { s -> s.any { it.key == "playerName" && (it.value as? String)?.isNotEmpty() == true } }
        ?.let { s -> println("  example side: " + s.joinToString(", ") { "${it.key}=${it.value}" }) }
    println("  polygonTriggers: count=${map.polygonTriggerCount} (section ${map.section("PolygonTriggers")?.size} B)")
    println("  globalLighting: ${map.globalLightingFloatCount} f32 params after the leading u32 (section ${map.section("GlobalLighting")?.size} B)")
    map.blendTile?.let { bt ->
        var blended = 0; var cliffs = 0
        for (cell in 0 until bt.tileCount) {
            if (bt.blendIndexAt(cell) > 0) blended++
            if (bt.cliffIndexAt(cell) > 0) cliffs++
        }
        println(
            "  blendTileData: version=${bt.version} classes=${bt.textureClasses.size} " +
                "sourceTiles=${bt.numSourceTiles} blendRecords=${bt.blendedTiles.size} cliffRecords=${bt.cliffTiles.size} " +
                "cells blended=$blended cliff=$cliffs (section ${map.section("BlendTileData")?.size} B)"
        )
    }
    println("  mapName: ${map.mapName}")
}

fun main(args: Array<String>) {
    val bigPath = args[0]
    val cachePath = args[1]
    val outDir = File(args[2])
    outDir.mkdirs()

    val bytes = File(bigPath).readBytes()
    val arc = BigArchive.parse(bytes)
    val mapEntries = arc.entries.filter { it.name.lowercase().endsWith(".map") }
    println("MAPS IN ARCHIVE: ${mapEntries.size}")

    // ---------- walk ALL maps: the framing proof ----------
    var ok = 0
    var totalObjects = 0L
    var failures = 0
    val headerAValues = sortedSetOf<Int>()
    var headerCNonZero = 0L
    val deltaHistogram = sortedMapOf<Int, Int>()
    var totalSides = 0
    var heightSamplesMatch = 0
    var mapsWithHeight = 0
    val parsed = HashMap<String, ZhMap>()
    for (e in mapEntries) {
        val base = baseName(e.name)
        try {
            val m = ZhMap.parse(arc.extract(e))
            parsed[base.lowercase()] = m
            ok++
            totalObjects += m.objects.size
            for (o in m.objects) {
                headerAValues += o.headerFieldA
                if (o.headerFieldC != 0L) headerCNonZero++
                val d = o.declaredPropertyCount - o.properties.size
                deltaHistogram[d] = (deltaHistogram[d] ?: 0) + 1
            }
            totalSides += m.sides.size
            m.heightMap?.let { hm ->
                mapsWithHeight++
                if (hm.samples.size == hm.width * hm.height) heightSamplesMatch++
            }
        } catch (ex: Exception) {
            failures++
            println("  WALK FAIL $base: ${ex.javaClass.simpleName}: ${ex.message}")
        }
    }
    println("WALK: $ok/${mapEntries.size} maps parsed, section walk ended exactly at EOF on each (failures=$failures)")
    println("TOTAL OBJECTS: $totalObjects")
    println("object headerFieldA values seen: $headerAValues")
    println("objects with headerFieldC != 0: $headerCNonZero")
    println("declaredPropertyCount - dictEntries: min=${deltaHistogram.keys.firstOrNull()} max=${deltaHistogram.keys.lastOrNull()} (declared always >= stored entries)")
    println("player sides decoded across all maps: $totalSides")
    println("HeightMapData sampleCount == width*height: $heightSamplesMatch/$mapsWithHeight maps")

    // ---------- detailed reports ----------
    for (name in listOf(
        "BUG_SavedGameandEnabledFolders.map",
        "MD_ShellMap.map",
        "Tournament Tundra.map",
        "MD_GLA05.map"
    )) {
        val e = mapEntries.firstOrNull { baseName(it.name).equals(name, ignoreCase = true) }
        val m = parsed[name.lowercase()]
        if (e == null) println("MAP $name: NOT IN ARCHIVE")
        else if (m == null) println("MAP $name: IN ARCHIVE BUT FAILED TO PARSE (see WALK FAIL above)")
        else detail(m, name, e.size.toInt())
        println()
    }

    // ---------- visual proof: Tundra heightmap as grayscale relief PNG ----------
    parsed["tournament tundra.map"]?.heightMap?.let { hm ->
        val img = BufferedImage(hm.width, hm.height, BufferedImage.TYPE_INT_RGB)
        val range = (hm.maxSample - hm.minSample).coerceAtLeast(1)
        for (y in 0 until hm.height) {
            for (x in 0 until hm.width) {
                val v = hm.sampleAt(x, y)
                val base = (v - hm.minSample) * 255 / range
                val west = if (x > 0) hm.sampleAt(x - 1, y) else v
                val shade = ((west - v) * 3).coerceIn(-70, 70)
                val g = (base + shade).coerceIn(0, 255)
                img.setRGB(x, y, (g shl 16) or (g shl 8) or g)
            }
        }
        val png = File(outDir, "Tournament Tundra-heightmap.png")
        ImageIO.write(img, "png", png)
        println("PNG: ${png.path} (${png.length()} B, ${hm.width}x${hm.height}, heights ${hm.minSample}..${hm.maxSample})")
    }

    // ---------- MapCache cross-check ----------
    val cacheDoc = IniParser.parse(File(cachePath).readBytes())
    val cacheBlocks = cacheDoc.blocks("MapCache")
    val archiveNames = mapEntries.map { baseName(it.name).lowercase() }.toSet()
    var matched = 0
    var crcMatches = 0
    val decodedExamples = mutableListOf<String>()
    for (b in cacheBlocks) {
        val escaped = b.name ?: continue
        val decoded = Regex("_([0-9A-Fa-f]{2})").replace(escaped) {
            it.groupValues[1].toInt(16).toChar().toString()
        }
        if (decodedExamples.size < 3) decodedExamples += decoded
        val base = baseName(decoded.replace('/', '\\')).lowercase()
        if (base in archiveNames) {
            matched++
            val e = mapEntries.first { baseName(it.name).lowercase() == base }
            val raw = arc.extract(e)
            val crc = CRC32()
            crc.update(raw)
            val want = b.field("fileCRC")?.toLongOrNull()
            val sizeOk = b.field("fileSize")?.toLongOrNull() == raw.size.toLong()
            println("  CACHE MATCH $base: fileSize matches=$sizeOk crc32=${crc.value} fileCRC=$want equal=${crc.value == want}")
            if (crc.value == want) crcMatches++
        }
    }
    println("MAPCACHE: ${cacheBlocks.size} entries; basenames also present in MapsZH.big: $matched; CRC32 matches: $crcMatches")
    println("MAPCACHE decoded key examples (phone user-map folder, [rank] community maps):")
    decodedExamples.forEach { println("   $it") }
}
