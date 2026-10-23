package probe

import zhe.big.BigArchive
import zhe.ini.IniParser
import zhe.map.BlendTileData
import zhe.map.MapObject
import zhe.map.TgaImage
import zhe.map.ZhMap
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Renders one real .map to a PNG: per-cell terrain color resolved through
 * the BlendTileData texture classes -> Terrain.ini (name -> Texture file +
 * semantic Class), blend layers mixed by their direction flags, cliff
 * cells darkened, hillshading from the heightmap, and object markers on
 * top (buildings = squares, units/props = dots, player starts = rings).
 *
 * The terrain .tga PIXELS are not on this machine (no archive provided
 * contains Art\Terrain), so the texture classes are drawn with a
 * documented per-Class color palette + per-tile brightness jitter instead
 * of sampled texels; everything else (which texture goes where, blends,
 * cliffs, heights, objects) is the real decoded data. Display orientation:
 * world +y up (image row 0 = highest cell row), matching the game's
 * north-up tactical view; data lookups use sample row = cell y directly
 * (validated against placed-object heights on cinematic maps).
 */

private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

/** Semantic terrain colors keyed by the Terrain.ini `Class` vocabulary. */
private val CLASS_COLORS: Map<String, Color> = mapOf(
    "SNOW_FLAT" to Color(233, 237, 242),
    "SNOW_RUGGED" to Color(196, 204, 214),
    "Desert_1" to Color(222, 196, 138),
    "Desert_2" to Color(213, 181, 119),
    "DESERT_DRY" to Color(205, 171, 103),
    "Desert_1 " to Color(222, 196, 138),
    "SAND_ACCENT" to Color(233, 211, 153),
    "GRASS_COBBLESTONE" to Color(117, 147, 83),
    "GRASS_ACCENT" to Color(95, 137, 73),
    "FIELD" to Color(157, 171, 91),
    "MOUNTAIN_RUGGED" to Color(127, 115, 103),
    "ROCK_ACCENT" to Color(141, 127, 111),
    "TRANSITION" to Color(169, 159, 139),
    "BEACH_TROPICAL" to Color(239, 221, 161),
    "BEACH_PARK" to Color(227, 207, 151),
    "RESIDENTIAL" to Color(173, 161, 141),
    "CONCRETE" to Color(159, 159, 159),
    "ASPHALT" to Color(95, 95, 99)
)

private val PLAYER_COLORS = listOf(
    Color(64, 110, 255), Color(235, 60, 50), Color(70, 200, 90), Color(255, 165, 40),
    Color(180, 90, 230), Color(60, 200, 220), Color(255, 110, 200), Color(245, 230, 80)
)

private fun shade(c: Color, f: Double): Color {
    fun ch(v: Int) = (v * f).toInt().coerceIn(0, 255)
    return Color(ch(c.red), ch(c.green), ch(c.blue))
}

private fun mix(a: Color, b: Color, wB: Double): Color {
    fun ch(x: Int, y: Int) = (x * (1 - wB) + y * wB).toInt().coerceIn(0, 255)
    return Color(ch(a.red, b.red), ch(a.green, b.green), ch(a.blue, b.blue))
}

fun main(args: Array<String>) {
    val mapsArc = BigArchive.parse(File(args[0]).readBytes())
    val inizh = BigArchive.parse(File(args[1]).readBytes())
    val wanted = if (args.size > 2) args[2] else "Tournament Tundra.map"
    val scale = if (args.size > 3) args[3].toInt() else 4

    // ---- Terrain.ini: name -> (texture file, semantic class) ----
    val terrain = LinkedHashMap<String, Pair<String?, String?>>()
    for (suffix in listOf("default\\terrain.ini", "\\terrain.ini")) {
        val e = inizh.entries.firstOrNull {
            val n = it.name.lowercase().replace('/', '\\')
            n.endsWith(suffix) && (suffix.startsWith("default") == n.contains("\\default\\"))
        } ?: continue
        for (b in IniParser.parse(inizh.extract(e)).blocks("Terrain")) {
            val n = b.name ?: continue
            terrain[n] = b.field("Texture") to b.field("Class")
        }
    }

    // ---- Object templates: name -> KindOf (for building/unit split) ----
    val kindOf = HashMap<String, String>()
    for (e in inizh.entries) {
        if (!e.name.lowercase().endsWith(".ini")) continue
        val doc = try { IniParser.parse(inizh.extract(e)) } catch (ex: Exception) { continue }
        for (b in doc.blocks("Object")) {
            val n = b.name ?: continue
            val k = b.field("KindOf")
            if (k != null) kindOf[n.lowercase()] = k
        }
    }
    println("RENDER: terrain names=${terrain.size}, object KindOf entries=${kindOf.size}")

    val entry = mapsArc.entries.firstOrNull { baseName(it.name).equals(wanted, ignoreCase = true) }
        ?: throw IllegalArgumentException("map not found: $wanted")
    val map = ZhMap.parse(mapsArc.extract(entry))
    val hm = map.heightMap!!
    val bt = map.blendTile!!
    val w = hm.width; val h = hm.height
    val base = baseName(entry.name).removeSuffix(".map").removeSuffix(".MAP")
    println("RENDER: $base ${w}x$h border=${hm.borderSize} heights ${hm.minSample}..${hm.maxSample} objects=${map.objects.size}")

    fun classColor(className: String): Color? {
        val t = terrain[className] ?: return null
        val iniClass = t.second?.trim()
        return CLASS_COLORS[iniClass] ?: CLASS_COLORS.entries.firstOrNull { it.key.trim() == iniClass }?.value
    }

    // ---- per-cell colors ----
    val cells = Array(h) { y -> Array(w) { x -> Color.MAGENTA } }
    var paletteMisses = 0
    val classCells = sortedMapOf<String, Int>()
    for (y in 0 until h) for (x in 0 until w) {
        val cell = y * w + x
        val srcTile = BlendTileData.sourceTileOf(bt.tileIndexAt(cell))
        val quad = BlendTileData.quadrantOf(bt.tileIndexAt(cell))
        val cls = BlendTileData.classFor(bt.textureClasses, srcTile)
        var col: Color = cls?.let { classColor(it.name) }
            ?: run { paletteMisses++; Color(200, 200, 200) }
        // per-tile brightness jitter: same source tile+quadrant -> same shade
        val hash = (srcTile * 73856093) xor (quad * 19349663) xor ((cls?.firstTile ?: 0) * 83492791)
        col = shade(col, 0.94 + ((hash ushr 9) and 0xFF) / 255.0 * 0.12)
        if (cls != null) classCells[cls.name] = (classCells[cls.name] ?: 0) + 1

        // blend layers: mix toward the blend target's class color
        fun applyBlend(base: Color, recTile: Int, horiz: Boolean, vert: Boolean, rD: Boolean, lD: Boolean): Color {
            val tSrc = BlendTileData.sourceTileOf(recTile)
            val tCls = BlendTileData.classFor(bt.textureClasses, tSrc) ?: return base
            val tCol = classColor(tCls.name) ?: return base
            val dirs = listOf(horiz, vert, rD, lD).count { it }
            val weight = when {
                rD || lD -> 0.5
                dirs > 0 -> 0.35
                else -> 0.5 // single-tile blend: the whole cell is the other tile's quadrant
            }
            return mix(base, tCol, weight)
        }
        bt.blendAt(cell)?.let { r -> if (bt.blendIndexAt(cell) > 0) col = applyBlend(col, r.tileIndex, r.horiz, r.vert, r.rightDiagonal, r.leftDiagonal) }
        bt.extraBlendAt(cell)?.let { r -> if (bt.extraBlendIndexAt(cell) > 0) col = applyBlend(col, r.tileIndex, r.horiz, r.vert, r.rightDiagonal, r.leftDiagonal) }
        // cliff cells: darken toward the cliff tile's class color
        if (bt.cliffIndexAt(cell) > 0) {
            val rec = bt.cliffAt(cell)
            val tCls = rec?.let { BlendTileData.classFor(bt.textureClasses, BlendTileData.sourceTileOf(it.tileIndex)) }
            val tCol = tCls?.let { classColor(it.name) }
            col = if (tCol != null) mix(col, shade(tCol, 0.72), 0.65) else shade(col, 0.75)
        }
        cells[y][x] = col
    }

    // ---- hillshade + compose (row h-1 at top = world +y up) ----
    val img = BufferedImage(w * scale, h * scale, BufferedImage.TYPE_INT_RGB)
    val g = img.createGraphics()
    for (y in 0 until h) {
        val iy = h - 1 - y
        for (x in 0 until w) {
            val hx = hm.sampleAt(minOf(x + 1, w - 1), y) - hm.sampleAt(maxOf(x - 1, 0), y)
            val hy = hm.sampleAt(x, minOf(y + 1, h - 1)) - hm.sampleAt(x, maxOf(y - 1, 0))
            val shadeF = (0.76 + 0.0022 * (-hx - hy)).coerceIn(0.52, 1.12)
            g.color = shade(cells[y][x], shadeF)
            g.fillRect(x * scale, iy * scale, scale, scale)
        }
    }

    // ---- objects ----
    var buildings = 0; var units = 0; var props = 0; var starts = 0
    val ownerCounts = sortedMapOf<String, Int>()
    fun ownerColor(owner: String?): Color = when {
        owner == null -> Color(160, 160, 160)
        owner.contains("Civilian", ignoreCase = true) -> Color(216, 199, 150)
        owner.startsWith("team", ignoreCase = true) -> Color(178, 178, 178)
        else -> PLAYER_COLORS[(owner.hashCode() and Int.MAX_VALUE) % PLAYER_COLORS.size]
    }
    for (o in map.objects) {
        val cx = (o.x / 10).toInt(); val cy = (o.y / 10).toInt()
        if (cx !in 0 until w || cy !in 0 until h) continue
        val px = cx * scale + scale / 2; val py = (h - 1 - cy) * scale + scale / 2
        if (o.isWaypoint) {
            val wname = (o.property("waypointName") as? String) ?: ""
            if (wname.contains("Start")) {
                val num = wname.filter { it.isDigit() }.toIntOrNull() ?: 1
                g.color = Color.WHITE
                g.fillOval(px - 7, py - 7, 14, 14)
                g.color = PLAYER_COLORS[(num - 1).coerceIn(0, PLAYER_COLORS.size - 1)]
                g.fillOval(px - 5, py - 5, 10, 10)
                starts++
            }
            continue
        }
        val owner = o.property("originalOwner") as? String
        ownerCounts[owner ?: "<none>"] = (ownerCounts[owner ?: "<none>"] ?: 0) + 1
        val kof = kindOf[o.typeName.lowercase()] ?: ""
        val isNatural = o.typeName.startsWith("Tree") || o.typeName.startsWith("Rock") ||
            o.typeName.startsWith("Bush") || o.typeName.startsWith("Shrub")
        when {
            kof.contains("STRUCTURE") -> {
                g.color = Color(30, 30, 30); g.fillRect(px - 5, py - 5, 10, 10)
                g.color = ownerColor(owner); g.fillRect(px - 4, py - 4, 8, 8)
                buildings++
            }
            isNatural -> {
                g.color = Color(38, 84, 40); g.fillOval(px - 2, py - 2, 5, 5)
                props++
            }
            else -> {
                g.color = Color(30, 30, 30); g.fillOval(px - 4, py - 4, 8, 8)
                g.color = ownerColor(owner); g.fillOval(px - 3, py - 3, 6, 6)
                units++
            }
        }
    }
    g.dispose()
    val outFile = File("out/$base-render.png")
    ImageIO.write(img, "png", outFile)
    println("RENDER: wrote ${outFile.path} (${outFile.length()} B) scale=${scale}px/cell paletteMisses=$paletteMisses")
    println("RENDER: objects drawn: buildings=$buildings units/other=$units naturalProps=$props startMarkers=$starts")
    println("RENDER: owners: " + ownerCounts.entries.joinToString(", ") { "'${it.key}' x${it.value}" })
    println("RENDER: top texture classes by cells: " + classCells.entries.sortedByDescending { it.value }.take(8)
        .joinToString(", ") { "${it.key} '${terrain[it.key]?.first}' x${it.value}" })

    // ---- the map's own preview TGA, decoded with the new TGA reader ----
    val prevEntry = mapsArc.entries.firstOrNull { baseName(it.name).equals("$base.tga", ignoreCase = true) }
    if (prevEntry != null) {
        val tga = TgaImage.parse(mapsArc.extract(prevEntry))
        val pimg = BufferedImage(tga.width, tga.height, BufferedImage.TYPE_INT_ARGB)
        pimg.setRGB(0, 0, tga.width, tga.height, tga.argb, 0, tga.width)
        val pf = File("out/$base-preview.png")
        ImageIO.write(pimg, "png", pf)
        println("RENDER: wrote ${pf.path} (${pf.length()} B) from preview TGA ${tga.width}x${tga.height}")
    }
    // KindOf samples for the report
    for (o in map.objects.take(4000)) {
        // no-op; KindOf detail printed via distinct templates below
    }
    val distinctTemplates = map.objects.map { it.typeName }.distinct().sorted()
    println("RENDER: distinct templates=${distinctTemplates.size}; with KindOf=${distinctTemplates.count { kindOf.containsKey(it.lowercase()) }}")
    println("RENDER: template KindOf samples: " + distinctTemplates.take(6).joinToString(" | ") { "$it => ${kindOf[it.lowercase()]?.take(60) ?: "<none>"}" })
}
