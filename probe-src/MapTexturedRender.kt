package probe

import zhe.big.BigArchive
import zhe.dds.DdsImage
import zhe.ini.IniParser
import zhe.map.BlendTileData
import zhe.map.TerrainTextureClass
import zhe.map.TgaImage
import zhe.map.ZhMap
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Textured sibling of MapRender.kt: same map, same Terrain.ini resolution,
 * same blend/cliff/hillshade/object treatment — but where MapRender paints
 * a per-Class palette color, this renderer samples REAL TEXELS from the
 * texture archives given on the command line.
 *
 * TEXTURE ARCHIVES: every argument after the INI archive that names a .big
 * file is a texture archive; resolution consults them IN THE ORDER GIVEN
 * (build.sh passes data/TexturesZH.big, data/TerrainZH.big, then
 * data/Terrain.big; any may be absent). For a Terrain.ini file name the
 * lookup is: pass 1 — the exact name in each archive in order (under
 * Art\Textures\ and Art\Terrain\, then bare); pass 2 — the same stem
 * with a stored extension (.dds/.tga) in each archive in order;
 * pass 3 — any entry whose basename (then stem) matches.
 *
 * Resolution chain (loader `readTexClass`, unchanged): a cell's tile index
 * is in x4 space (index shr 2 = source tile, index and 3 = quadrant;
 * bit 0 = right half in U, bit 1 = lower half in V — loader getUVForNdx);
 * the covering texture class gives (firstTile, tilesPerRow); the class NAME
 * keys Terrain.ini, whose Texture field names the file. In TexturesZH.big
 * the files live under Art\Textures\ and the few terrain tiles present are
 * stored as same-stem .dds (DXT-compressed; decoded by zhe.dds.DdsImage)
 * instead of the .tga the INI names; TerrainZH.big and Terrain.big store
 * their tiles as exact-name .tga under Art\Terrain\ (Terrain.big is the
 * vanilla Generals terrain set and completes the Terrain.ini names).
 *
 * SAMPLING CONVENTION: within a cell, texture U increases west->east and
 * texture V increases from the cell's north edge southward (image row 0 =
 * texture top = v 0); each output pixel box-averages the texels it covers
 * inside the cell's 32x32 quadrant of the 64x64 subtile.
 *
 * HONEST APPROXIMATIONS (labeled, as in MapRender): blend/extra-blend
 * layers mix the cell's texels toward the target tile's texels with the
 * same flag-derived constant weight MapRender used (0.5 diagonal or
 * single-tile, 0.35 edge) — the real per-pixel blend alpha masks are a
 * later refinement. Cliff cells sample their cliff tile's texture darkened
 * (the records' custom-UV stretch is not yet applied). Cells whose class
 * texture is not in any provided archive fall back to MapRender's palette
 * color + jitter, and the run prints the exact texel coverage.
 */

private fun baseNameT(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

private val CLASS_COLORS_T: Map<String, Color> = mapOf(
    "SNOW_FLAT" to Color(233, 237, 242),
    "SNOW_RUGGED" to Color(196, 204, 214),
    "Desert_1" to Color(222, 196, 138),
    "Desert_2" to Color(213, 181, 119),
    "DESERT_DRY" to Color(205, 171, 103),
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

private val PLAYER_COLORS_T = listOf(
    Color(64, 110, 255), Color(235, 60, 50), Color(70, 200, 90), Color(255, 165, 40),
    Color(180, 90, 230), Color(60, 200, 220), Color(255, 110, 200), Color(245, 230, 80)
)

private class Tex(val w: Int, val h: Int, val argb: IntArray) {
    fun rgb(x: Int, y: Int): Int = argb[y * w + x] and 0xFFFFFF
}

private class TexStats {
    var overflowCells = 0
    val overflowSeen = HashSet<Int>()
}

private fun shadeT(c: Color, f: Double): Color {
    fun ch(v: Int) = (v * f).toInt().coerceIn(0, 255)
    return Color(ch(c.red), ch(c.green), ch(c.blue))
}

private fun mixT(a: Color, b: Color, wB: Double): Color {
    fun ch(x: Int, y: Int) = (x * (1 - wB) + y * wB).toInt().coerceIn(0, 255)
    return Color(ch(a.red, b.red), ch(a.green, b.green), ch(a.blue, b.blue))
}

fun main(args: Array<String>) {
    val mapsArc = BigArchive.parse(File(args[0]).readBytes())
    val inizh = BigArchive.parse(File(args[1]).readBytes())
    // Texture archives: every following arg naming a .big file, in order.
    val texArcNames = args.drop(2).takeWhile { it.lowercase().endsWith(".big") }
    val texArcs = texArcNames.map { BigArchive.parse(File(it).readBytes()) }
    val wanted = if (args.size > 2 + texArcs.size) args[2 + texArcs.size] else "Tournament Tundra.map"
    val scale = if (args.size > 3 + texArcs.size) args[3 + texArcs.size].toInt() else 4
    println("TEXTURED RENDER: texture archives (in resolution order): " +
        texArcNames.mapIndexed { i, n -> "$n (${texArcs[i].entries.size} entries)" }.joinToString(", "))

    // ---- Terrain.ini: name -> (texture file, semantic class) — same merge as MapRender ----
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

    // ---- Object templates: name -> KindOf ----
    val kindOf = HashMap<String, String>()
    for (e in inizh.entries) {
        if (!e.name.lowercase().endsWith(".ini")) continue
        val doc = try { IniParser.parse(inizh.extract(e)) } catch (ex: Exception) { continue }
        for (b in doc.blocks("Object")) {
            val n = b.name ?: continue
            b.field("KindOf")?.let { kindOf[n.lowercase()] = it }
        }
    }

    // ---- texture store: Terrain.ini file name -> decoded pixels (cached) ----
    val texCache = HashMap<String, Tex?>()
    val resolvedFrom = LinkedHashMap<String, String>()
    fun loadTexture(fileName: String): Tex? {
        val key = fileName.lowercase()
        if (texCache.containsKey(key)) return texCache[key]
        val base = baseNameT(fileName)
        val stem = base.substringBeforeLast('.')
        // Documented order: archives in command-line order; exact name
        // (pass 1) before same-stem variants (pass 2) before the loose
        // basename/stem scan (pass 3).
        var hit: Pair<BigArchive, zhe.big.BigEntry>? = null
        for (arc in texArcs) {
            val candidates = ArrayList<String>()
            for (prefix in listOf("Art\\Textures\\", "Art\\Terrain\\")) candidates += prefix + base
            candidates += base
            hit = candidates.firstNotNullOfOrNull { c -> arc.find(c)?.let { e -> arc to e } }
            if (hit != null) break
        }
        if (hit == null) for (arc in texArcs) {
            val candidates = ArrayList<String>()
            for (prefix in listOf("Art\\Textures\\", "Art\\Terrain\\")) {
                candidates += prefix + stem + ".dds"
                candidates += prefix + stem + ".tga"
            }
            hit = candidates.firstNotNullOfOrNull { c -> arc.find(c)?.let { e -> arc to e } }
            if (hit != null) break
        }
        if (hit == null) for (arc in texArcs) {
            val en = arc.entries.firstOrNull { baseNameT(it.name).equals(base, ignoreCase = true) }
                ?: arc.entries.firstOrNull {
                    baseNameT(it.name).substringBeforeLast('.').equals(stem, ignoreCase = true)
                }
            if (en != null) { hit = arc to en; break }
        }
        val tex = hit?.let { (arc, en) ->
            val bytes = arc.extract(en)
            resolvedFrom[key] = en.name
            when {
                en.name.lowercase().endsWith(".dds") || (bytes.size >= 4 &&
                    bytes[0] == 'D'.code.toByte() && bytes[1] == 'D'.code.toByte() &&
                    bytes[2] == 'S'.code.toByte() && bytes[3] == ' '.code.toByte()) -> {
                    val d = DdsImage.decode(bytes); Tex(d.width, d.height, d.argb)
                }
                else -> { val t = TgaImage.parse(bytes); Tex(t.width, t.height, t.argb) }
            }
        }
        texCache[key] = tex
        return tex
    }

    val entry = mapsArc.entries.firstOrNull { baseNameT(it.name).equals(wanted, ignoreCase = true) }
        ?: throw IllegalArgumentException("map not found: $wanted")
    val map = ZhMap.parse(mapsArc.extract(entry))
    val hm = map.heightMap!!
    val bt = map.blendTile!!
    val w = hm.width; val h = hm.height
    val base = baseNameT(entry.name).removeSuffix(".map").removeSuffix(".MAP")
    println("TEXTURED RENDER: $base ${w}x$h heights ${hm.minSample}..${hm.maxSample} objects=${map.objects.size} scale=$scale")

    fun classColor(className: String): Color? {
        val t = terrain[className] ?: return null
        val iniClass = t.second?.trim()
        return CLASS_COLORS_T[iniClass] ?: CLASS_COLORS_T.entries.firstOrNull { it.key.trim() == iniClass }?.value
    }

    fun textureForClass(cls: TerrainTextureClass): Tex? {
        val file = terrain[cls.name]?.first ?: return null
        return loadTexture(file.trim())
    }

    val stats = TexStats()

    /**
     * Box-averaged texel color of sub-pixel (i, jFromNorth) of a cell whose
     * terrain is (cls, srcTile, quad). Returns (r, g, b) or null when the
     * class texture is unavailable. flipU/flipV exist for the verification
     * pass; the render itself passes false/false (loader convention).
     */
    fun sampleTexel(
        cls: TerrainTextureClass, srcTile: Int, quadIn: Int,
        i: Int, jFromNorth: Int, flipU: Boolean, flipV: Boolean, cell: Int
    ): IntArray? {
        val tex = textureForClass(cls) ?: return null
        var quad = quadIn
        if (flipU) quad = quad xor 1
        if (flipV) quad = quad xor 2
        val local = srcTile - cls.firstTile
        val subX = local % cls.tilesPerRow
        val subY = local / cls.tilesPerRow
        val regionX = subX * 64 + (quad and 1) * 32
        val regionY = subY * 64 + ((quad shr 1) and 1) * 32
        val u0 = regionX + i * 32.0 / scale
        val u1 = regionX + (i + 1) * 32.0 / scale
        val v0 = regionY + jFromNorth * 32.0 / scale
        val v1 = regionY + (jFromNorth + 1) * 32.0 / scale
        var tx0 = kotlin.math.floor(u0).toInt(); var tx1 = kotlin.math.ceil(u1).toInt()
        var ty0 = kotlin.math.floor(v0).toInt(); var ty1 = kotlin.math.ceil(v1).toInt()
        if (tx0 < 0 || ty0 < 0 || tx1 > tex.w || ty1 > tex.h) {
            if (stats.overflowSeen.add(cell)) stats.overflowCells++
        }
        tx0 = tx0.coerceIn(0, tex.w - 1); tx1 = tx1.coerceIn(tx0 + 1, tex.w)
        ty0 = ty0.coerceIn(0, tex.h - 1); ty1 = ty1.coerceIn(ty0 + 1, tex.h)
        var r = 0L; var g = 0L; var b = 0L; var n = 0L
        for (ty in ty0 until ty1) for (tx in tx0 until tx1) {
            val p = tex.rgb(tx, ty)
            r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF; n++
        }
        return intArrayOf((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
    }

    fun paletteFor(cls: TerrainTextureClass?, srcTile: Int, quad: Int): Color {
        var col = cls?.let { classColor(it.name) } ?: Color(200, 200, 200)
        val hash = (srcTile * 73856093) xor (quad * 19349663) xor ((cls?.firstTile ?: 0) * 83492791)
        return shadeT(col, 0.94 + ((hash ushr 9) and 0xFF) / 255.0 * 0.12)
    }

    fun blendWeight(horiz: Boolean, vert: Boolean, rD: Boolean, lD: Boolean): Double {
        val dirs = listOf(horiz, vert, rD, lD).count { it }
        return when {
            rD || lD -> 0.5
            dirs > 0 -> 0.35
            else -> 0.5
        }
    }

    // ---- per-cell, per-subpixel terrain ----
    val img = BufferedImage(w * scale, h * scale, BufferedImage.TYPE_INT_RGB)
    val g = img.createGraphics()
    var texelCells = 0; var blendTexelMixes = 0; var cliffTexelCells = 0
    val classCells = sortedMapOf<String, Int>()
    val cellAvg = IntArray(w * h) // per-cell pre-hillshade average RGB, for the verification pass
    for (y in 0 until h) {
        val iy = h - 1 - y
        for (x in 0 until w) {
            val cell = y * w + x
            val tileIdx = bt.tileIndexAt(cell)
            val srcTile = BlendTileData.sourceTileOf(tileIdx)
            val quad = BlendTileData.quadrantOf(tileIdx)
            val cls = BlendTileData.classFor(bt.textureClasses, srcTile)
            if (cls != null) classCells[cls.name] = (classCells[cls.name] ?: 0) + 1
            val hasTex = cls != null && textureForClass(cls) != null
            if (hasTex) texelCells++

            val blendRec = bt.blendAt(cell)?.takeIf { bt.blendIndexAt(cell) > 0 }
            val extraRec = bt.extraBlendAt(cell)?.takeIf { bt.extraBlendIndexAt(cell) > 0 }
            val cliffRec = if (bt.cliffIndexAt(cell) > 0) bt.cliffAt(cell) else null
            if (cliffRec != null && hasTex) cliffTexelCells++

            val hx = hm.sampleAt(minOf(x + 1, w - 1), y) - hm.sampleAt(maxOf(x - 1, 0), y)
            val hy = hm.sampleAt(x, minOf(y + 1, h - 1)) - hm.sampleAt(x, maxOf(y - 1, 0))
            val shadeF = (0.76 + 0.0022 * (-hx - hy)).coerceIn(0.52, 1.12)

            var ar = 0L; var ag = 0L; var ab = 0L
            for (j in 0 until scale) {
                // j = image row inside the cell block, 0 = north edge.
                for (i in 0 until scale) {
                    var col: Color = if (cls != null && hasTex) {
                        val s = sampleTexel(cls, srcTile, quad, i, j, false, false, cell)!!
                        Color(s[0], s[1], s[2])
                    } else paletteFor(cls, srcTile, quad)

                    fun applyBlendTex(base: Color, recTile: Int, horiz: Boolean, vert: Boolean, rD: Boolean, lD: Boolean): Color {
                        val weight = blendWeight(horiz, vert, rD, lD)
                        val tSrc = BlendTileData.sourceTileOf(recTile)
                        val tQuad = BlendTileData.quadrantOf(recTile)
                        val tCls = BlendTileData.classFor(bt.textureClasses, tSrc)
                        val tSample = tCls?.let { sampleTexel(it, tSrc, tQuad, i, j, false, false, cell) }
                        return if (tSample != null) {
                            blendTexelMixes++
                            mixT(base, Color(tSample[0], tSample[1], tSample[2]), weight)
                        } else {
                            val tCol = tCls?.let { classColor(it.name) } ?: return base
                            mixT(base, tCol, weight)
                        }
                    }
                    blendRec?.let { r -> col = applyBlendTex(col, r.tileIndex, r.horiz, r.vert, r.rightDiagonal, r.leftDiagonal) }
                    extraRec?.let { r -> col = applyBlendTex(col, r.tileIndex, r.horiz, r.vert, r.rightDiagonal, r.leftDiagonal) }
                    if (cliffRec != null) {
                        val cSrc = BlendTileData.sourceTileOf(cliffRec.tileIndex)
                        val cQuad = BlendTileData.quadrantOf(cliffRec.tileIndex)
                        val cCls = BlendTileData.classFor(bt.textureClasses, cSrc)
                        val cSample = cCls?.let { sampleTexel(it, cSrc, cQuad, i, j, false, false, cell) }
                        col = if (cSample != null) {
                            mixT(col, shadeT(Color(cSample[0], cSample[1], cSample[2]), 0.72), 0.65)
                        } else {
                            val tCol = cCls?.let { classColor(it.name) }
                            if (tCol != null) mixT(col, shadeT(tCol, 0.72), 0.65) else shadeT(col, 0.75)
                        }
                    }
                    ar += col.red; ag += col.green; ab += col.blue
                    g.color = shadeT(col, shadeF)
                    g.fillRect(x * scale + i, iy * scale + j, 1, 1)
                }
            }
            val nPx = (scale * scale).toLong()
            cellAvg[cell] = ((ar / nPx).toInt() shl 16) or ((ag / nPx).toInt() shl 8) or (ab / nPx).toInt()
        }
    }

    // ---- objects (identical treatment to MapRender) ----
    var buildings = 0; var units = 0; var props = 0; var starts = 0
    fun ownerColor(owner: String?): Color = when {
        owner == null -> Color(160, 160, 160)
        owner.contains("Civilian", ignoreCase = true) -> Color(216, 199, 150)
        owner.startsWith("team", ignoreCase = true) -> Color(178, 178, 178)
        else -> PLAYER_COLORS_T[(owner.hashCode() and Int.MAX_VALUE) % PLAYER_COLORS_T.size]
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
                g.color = PLAYER_COLORS_T[(num - 1).coerceIn(0, PLAYER_COLORS_T.size - 1)]
                g.fillOval(px - 5, py - 5, 10, 10)
                starts++
            }
            continue
        }
        val owner = o.property("originalOwner") as? String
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
    val outFile = File("out/$base-textured.png")
    ImageIO.write(img, "png", outFile)

    val totalCells = w * h
    println("TEXTURED RENDER: wrote ${outFile.path} (${outFile.length()} B)")
    println("TEXTURED RENDER: texel coverage: $texelCells/$totalCells cells = ${"%.1f".format(100.0 * texelCells / totalCells)}% real texels; blend texel mixes=$blendTexelMixes; cliff texel cells=$cliffTexelCells; grid-overflow cells=${stats.overflowCells}")
    println("TEXTURED RENDER: objects drawn: buildings=$buildings units/other=$units naturalProps=$props startMarkers=$starts")
    println("TEXTURED RENDER: textures resolved for this map:")
    val usedFiles = LinkedHashSet<String>()
    for (c in bt.textureClasses) terrain[c.name]?.first?.let { usedFiles += it.trim() }
    for (f in usedFiles) {
        val res = resolvedFrom[f.lowercase()]
        println("  ${if (res != null) "OK  " else "MISS"} $f${res?.let { " -> $it" } ?: ""}")
    }
    println("TEXTURED RENDER: top classes by cells: " + classCells.entries.sortedByDescending { it.value }.take(8)
        .joinToString(", ") { "${it.key} '${terrain[it.key]?.first}' x${it.value} tex=${terrain[it.key]?.first?.trim()?.lowercase()?.let { k -> resolvedFrom.containsKey(k) }}" })

    // ---- the map's own preview TGA (for the verification comparison) ----
    val prevEntry = mapsArc.entries.firstOrNull { baseNameT(it.name).equals("$base.tga", ignoreCase = true) }
    if (prevEntry == null) {
        println("VERIFY: no preview TGA for $base in MapsZH.big; comparison skipped")
        return
    }
    val prev = TgaImage.parse(mapsArc.extract(prevEntry))
    val pf = File("out/$base-preview.png")
    val pimg = BufferedImage(prev.width, prev.height, BufferedImage.TYPE_INT_ARGB)
    pimg.setRGB(0, 0, prev.width, prev.height, prev.argb, 0, prev.width)
    ImageIO.write(pimg, "png", pf)
    println("VERIFY: preview ${prev.width}x${prev.height} at ${pf.path}")

    if (texelCells == 0) {
        println("VERIFY: 0 textured cells on this map — quadrant variants are indistinguishable; skipped")
        return
    }
    // Variant pass: per-cell center sample under each quadrant-bit flip,
    // palette color for untextured cells (variant-invariant), downsampled to
    // the preview size in display orientation; MAE vs the game's preview.
    fun downsample(cellColors: IntArray, flipRows: Boolean): Double {
        var err = 0.0; var n = 0
        for (py in 0 until prev.height) {
            val cy0 = py * h / prev.height; val cy1 = maxOf(cy0 + 1, (py + 1) * h / prev.height)
            for (px in 0 until prev.width) {
                val cx0 = px * w / prev.width; val cx1 = maxOf(cx0 + 1, (px + 1) * w / prev.width)
                var r = 0L; var gg = 0L; var b = 0L; var cnt = 0L
                for (cy in cy0 until cy1) for (cx in cx0 until cx1) {
                    val dispY = if (flipRows) cy else h - 1 - cy
                    val c = cellColors[dispY * w + cx]
                    r += (c shr 16) and 0xFF; gg += (c shr 8) and 0xFF; b += c and 0xFF; cnt++
                }
                val pr = prev.argb[py * prev.width + px]
                err += kotlin.math.abs(r / cnt - ((pr shr 16) and 0xFF)) +
                    kotlin.math.abs(gg / cnt - ((pr shr 8) and 0xFF)) +
                    kotlin.math.abs(b / cnt - (pr and 0xFF))
                n++
            }
        }
        return err / (n * 3.0)
    }
    for (variant in 0..3) {
        val flipU = variant and 1 != 0
        val flipV = variant and 2 != 0
        val cells = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val cell = y * w + x
            val tileIdx = bt.tileIndexAt(cell)
            val srcTile = BlendTileData.sourceTileOf(tileIdx)
            val quad = BlendTileData.quadrantOf(tileIdx)
            val cls = BlendTileData.classFor(bt.textureClasses, srcTile)
            val s = cls?.let { sampleTexel(it, srcTile, quad, scale / 2, scale / 2, flipU, flipV, cell) }
            cells[cell] = if (s != null) (s[0] shl 16) or (s[1] shl 8) or s[2]
                else paletteFor(cls, srcTile, quad).rgb and 0xFFFFFF
        }
        println("VERIFY: quadrant variant flipU=$flipU flipV=$flipV -> preview MAE = ${"%.2f".format(downsample(cells, false))}" +
            " (row-flipped control: ${"%.2f".format(downsample(cells, true))})")
    }
    println("VERIFY: palette baseline (MapRender cell colors) -> preview MAE = ${"%.2f".format(downsample(cellAvg, false))}")
}
