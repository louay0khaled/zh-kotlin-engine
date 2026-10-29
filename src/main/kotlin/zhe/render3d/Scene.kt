package zhe.render3d

import zhe.big.BigSource
import zhe.dds.DdsImage
import zhe.ini.IniBlock
import zhe.ini.IniDocument
import zhe.ini.IniParser
import zhe.ini.splitOnWhitespace
import zhe.io.FormatException
import zhe.map.BlendTileData
import zhe.map.BlendTileRecord
import zhe.map.HeightMapData
import zhe.map.MapObject
import zhe.map.TerrainTextureClass
import zhe.map.TgaImage
import zhe.map.ZhMap
import zhe.w3d.Vec3
import java.io.File
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Stage 4 slice 7 — the 3D scene: a real map's heightfield as a textured
 * 3D mesh plus the map's real placed objects (W3D models resolved through
 * the INI template chain) standing on it, ready for [SoftwareRenderer].
 *
 * Coordinate conventions (all proven in earlier slices):
 *  - one heightmap tile = 10 world units; the heightfield lattice is the
 *    FULL grid (border included): lattice vertex (x, y) sits at world
 *    (x*10, y*10) with z = sample(x, y) * [heightScale].
 *  - map object positions are relative to the PLAYABLE area's corner
 *    (SimWorld's slice-2 finding): an object's full-grid world position is
 *    (obj.x + border*10, obj.y + border*10); its facing is [MapObject.angle]
 *    radians about +Z from +X.
 *  - The byte->world height factor is NOT pinned by any retail artifact on
 *    this machine (see SimWorld's header), so the scene uses the same
 *    labeled convention as the simulation: 1 sample = 1 world unit
 *    ([DEFAULT_HEIGHT_SCALE]). Every height in this file derives from that
 *    one constant, and the ground sampler below interpolates the very
 *    triangles the mesh is built from, so models always sit exactly on
 *    the rendered surface.
 */
class TerrainHeightfield(
    val width: Int,
    val height: Int,
    val borderSize: Int,
    private val samples: ByteArray,
    val heightScale: Float = DEFAULT_HEIGHT_SCALE
) {
    val vertexCount: Int get() = width * height
    val cellCount: Int get() = (width - 1) * (height - 1)
    val triangleCount: Int get() = cellCount * 2

    fun sampleAt(x: Int, y: Int): Int = samples[y * width + x].toInt() and 0xFF

    /** World z of lattice vertex (x, y). */
    fun vertexHeight(x: Int, y: Int): Float = sampleAt(x, y) * heightScale

    fun vertex(x: Int, y: Int): Vec3 = Vec3(x * CELL_WORLD, y * CELL_WORLD, vertexHeight(x, y))

    /**
     * Smooth per-vertex normal from central differences of the lattice
     * (one-sided at the borders): n = normalize(-dz/dx, -dz/dy, 1) with
     * the derivatives in world units.
     */
    fun vertexNormal(x: Int, y: Int): Vec3 {
        val xl = maxOf(x - 1, 0); val xr = minOf(x + 1, width - 1)
        val yl = maxOf(y - 1, 0); val yr = minOf(y + 1, height - 1)
        val dzdx = (vertexHeight(xr, y) - vertexHeight(xl, y)) / ((xr - xl) * CELL_WORLD)
        val dzdy = (vertexHeight(x, yr) - vertexHeight(x, yl)) / ((yr - yl) * CELL_WORLD)
        val inv = 1f / sqrt(dzdx * dzdx + dzdy * dzdy + 1f)
        return Vec3(-dzdx * inv, -dzdy * inv, inv)
    }

    /**
     * World height of the MESH surface at full-grid world (wx, wy):
     * barycentric interpolation inside the same two triangles per cell
     * that [buildTriangles] emits (diagonal SW-NE; the fx >= fy half is
     * triangle (SW, SE, NE), the other half is (SW, NE, NW)). Points
     * outside the lattice clamp to the border. This is the grounding
     * sampler scene placement uses — models can never float or sink.
     */
    fun heightAtWorld(wx: Float, wy: Float): Float {
        val gx = (wx / CELL_WORLD).coerceIn(0f, (width - 1).toFloat())
        val gy = (wy / CELL_WORLD).coerceIn(0f, (height - 1).toFloat())
        val x0 = minOf(floor(gx).toInt(), width - 2)
        val y0 = minOf(floor(gy).toInt(), height - 2)
        val fx = gx - x0
        val fy = gy - y0
        val hSW = vertexHeight(x0, y0)
        val hSE = vertexHeight(x0 + 1, y0)
        val hNE = vertexHeight(x0 + 1, y0 + 1)
        val hNW = vertexHeight(x0, y0 + 1)
        return if (fx >= fy) {
            hSW + (hSE - hSW) * fx + (hNE - hSE) * fy
        } else {
            hSW + (hNE - hNW) * fx + (hNW - hSW) * fy
        }
    }

    /**
     * The terrain mesh: one quad (two triangles) per lattice cell, with
     * duplicated corners because each cell samples its own rect of the
     * baked atlas (see [TerrainBaker]). UV orientation mirrors stage 2's
     * textured render: atlas row 0 (v = 0) is the map's NORTH edge, so a
     * cell's north corners take the smaller v.
     */
    /**
     * Builds the terrain triangles. With [pixelsPerCell] > 0 the UVs
     * address a guttered atlas baked with the same layout (see
     * [TerrainBaker.bake]): cell (x, y)'s texels start at
     * (x*stride + gutter, ...) with stride = pixelsPerCell + 2*gutter.
     * The default (0) keeps the legacy whole-atlas fraction mapping
     * for unguttered atlases.
     */
    fun buildTriangles(atlas: RenderTexture, pixelsPerCell: Int = 0, gutter: Int = 0): List<RenderTri> {
        val out = ArrayList<RenderTri>(triangleCount)
        val w = width.toFloat()
        val h = height.toFloat()
        val stride = pixelsPerCell + 2 * gutter
        for (y in 0 until height - 1) {
            for (x in 0 until width - 1) {
                val pSW = vertex(x, y); val pSE = vertex(x + 1, y); val pNE = vertex(x + 1, y + 1); val pNW = vertex(x, y + 1)
                val nSW = vertexNormal(x, y); val nSE = vertexNormal(x + 1, y); val nNE = vertexNormal(x + 1, y + 1); val nNW = vertexNormal(x, y + 1)
                val u0: Float; val u1: Float; val vSouth: Float; val vNorth: Float
                if (pixelsPerCell > 0) {
                    val aw = atlas.width.toFloat(); val ah = atlas.height.toFloat()
                    u0 = (x * stride + gutter) / aw
                    u1 = (x * stride + gutter + pixelsPerCell) / aw
                    val row0 = (height - 1 - y) * stride
                    vNorth = (row0 + gutter) / ah
                    vSouth = (row0 + gutter + pixelsPerCell) / ah
                } else {
                    u0 = x / w; u1 = (x + 1) / w
                    vSouth = (height - y) / h; vNorth = (height - 1 - y) / h
                }
                val uvSW = floatArrayOf(u0, vSouth)
                val uvSE = floatArrayOf(u1, vSouth)
                val uvNE = floatArrayOf(u1, vNorth)
                val uvNW = floatArrayOf(u0, vNorth)
                out += RenderTri(
                    pSW, pSE, pNE, nSW, nSE, nNE,
                    floatArrayOf(uvSW[0], uvSW[1], uvSE[0], uvSE[1], uvNE[0], uvNE[1]),
                    atlas, TERRAIN_FLAT_FALLBACK
                )
                out += RenderTri(
                    pSW, pNE, pNW, nSW, nNE, nNW,
                    floatArrayOf(uvSW[0], uvSW[1], uvNE[0], uvNE[1], uvNW[0], uvNW[1]),
                    atlas, TERRAIN_FLAT_FALLBACK
                )
            }
        }
        return out
    }

    companion object {
        /** One heightmap tile edge in world units (Generals' grid pitch). */
        const val CELL_WORLD = 10f

        /**
         * Byte-sample -> world height factor. NOT pinned by any retail
         * artifact on this machine; the simulation's documented choice
         * (1 sample = 1 world unit) is reused so the whole engine speaks
         * one height language.
         */
        const val DEFAULT_HEIGHT_SCALE = 1.0f

        private const val TERRAIN_FLAT_FALLBACK = 0xFF7A7A7A.toInt()

        fun fromHeightMap(hm: HeightMapData, heightScale: Float = DEFAULT_HEIGHT_SCALE): TerrainHeightfield =
            TerrainHeightfield(hm.width, hm.height, hm.borderSize, hm.samples, heightScale)
    }
}

/**
 * Terrain.ini resolution + terrain texture loading for the baker:
 * a texture class name keys Terrain.ini's `Terrain` blocks (name ->
 * `Texture` file + semantic `Class`); the file is then resolved across
 * the given texture archives with the SAME three-pass order stage 2's
 * MapTexturedRender documented (exact name under Art\Textures\ /
 * Art\Terrain\ / bare, then same-stem .dds/.tga, then a loose
 * basename/stem scan), archives consulted in the order given.
 */
class TerrainTextureSet(
    private val archives: List<BigSource>,
    inizh: BigSource
) {
    /** Terrain.ini class name -> (Texture file, semantic Class). */
    private val terrainIni = LinkedHashMap<String, Pair<String?, String?>>()
    private val texCache = HashMap<String, RenderTexture?>()

    /** Terrain.ini file name (lowercase) -> archive entry it resolved to. */
    val resolvedFrom = LinkedHashMap<String, String>()

    init {
        for (suffix in listOf("default\\terrain.ini", "\\terrain.ini")) {
            val e = inizh.entries.firstOrNull {
                val n = it.name.lowercase().replace('/', '\\')
                n.endsWith(suffix) && (suffix.startsWith("default") == n.contains("\\default\\"))
            } ?: continue
            for (b in IniParser.parse(inizh.extract(e)).blocks("Terrain")) {
                val n = b.name ?: continue
                terrainIni[n] = b.field("Texture") to b.field("Class")
            }
        }
    }

    fun textureFileOf(className: String): String? = terrainIni[className]?.first?.trim()
    fun iniClassOf(className: String): String? = terrainIni[className]?.second?.trim()

    /** Decoded texture for a texture class, or null when unresolvable. */
    fun textureForClass(className: String): RenderTexture? {
        val file = textureFileOf(className) ?: return null
        return loadTexture(file)
    }

    fun loadTexture(fileName: String): RenderTexture? {
        val key = fileName.lowercase()
        if (texCache.containsKey(key)) return texCache[key]
        val base = baseName(fileName)
        val stem = base.substringBeforeLast('.')
        var hit: Pair<BigSource, zhe.big.BigEntry>? = null
        for (arc in archives) {
            val candidates = ArrayList<String>()
            for (prefix in listOf("Art\\Textures\\", "Art\\Terrain\\")) candidates += prefix + base
            candidates += base
            hit = candidates.firstNotNullOfOrNull { c -> arc.find(c)?.let { e -> arc to e } }
            if (hit != null) break
        }
        if (hit == null) for (arc in archives) {
            val candidates = ArrayList<String>()
            for (prefix in listOf("Art\\Textures\\", "Art\\Terrain\\")) {
                candidates += prefix + stem + ".dds"
                candidates += prefix + stem + ".tga"
            }
            hit = candidates.firstNotNullOfOrNull { c -> arc.find(c)?.let { e -> arc to e } }
            if (hit != null) break
        }
        if (hit == null) for (arc in archives) {
            val en = arc.entries.firstOrNull { baseName(it.name).equals(base, ignoreCase = true) }
                ?: arc.entries.firstOrNull {
                    baseName(it.name).substringBeforeLast('.').equals(stem, ignoreCase = true)
                }
            if (en != null) { hit = arc to en; break }
        }
        val tex = hit?.let { (arc, en) ->
            val bytes = arc.extract(en)
            resolvedFrom[key] = en.name
            try {
                if (en.name.lowercase().endsWith(".dds") ||
                    (bytes.size >= 4 && bytes[0] == 'D'.code.toByte() && bytes[1] == 'D'.code.toByte() &&
                        bytes[2] == 'S'.code.toByte() && bytes[3] == ' '.code.toByte())
                ) {
                    val d = DdsImage.decode(bytes)
                    RenderTexture(d.width, d.height, d.argb)
                } else {
                    val t = TgaImage.parse(bytes)
                    RenderTexture(t.width, t.height, t.argb)
                }
            } catch (e: FormatException) {
                null
            }
        }
        texCache[key] = tex
        return tex
    }

    companion object {
        fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')
    }
}


/** Outcome of [TerrainBaker.bake]: the atlas plus coverage accounting. */
class TerrainBakeResult(
    val atlas: RenderTexture,
    /** Cells whose base color came from real texture texels. */
    val texelCells: Int,
    /** Cells that fell back to the stage-2 palette color (no texture). */
    val paletteCells: Int,
    /** Per-subpixel texel mixes applied from blend records (layer 1). */
    val blendMixes: Int,
    /** Per-subpixel texel mixes applied from extra-blend records (layer 2). */
    val extraBlendMixes: Int,
    /** Cells carrying a cliff record (index > 0). */
    val cliffRecordCells: Int,
    /** Cliff-record cells whose cliff tile texture resolved. */
    val cliffTexelCells: Int,
    /** Cells where a sampling box exceeded the class texture's bounds (clamped). */
    val overflowCells: Int,
    /** Atlas layout the mesh UVs must match (slice 15). */
    val pixelsPerCell: Int = 4,
    /** Gutter ring width baked around each cell's texels (slice 15). */
    val gutter: Int = 0
)

/**
 * Bakes a map's per-cell terrain texturing into one atlas texture the
 * heightfield mesh can sample. The per-cell math replicates stage 2's
 * MapTexturedRender EXACTLY (same x4 tile space, same quadrant layout,
 * same box-averaged sampling, same constant blend weights — 0.5 for
 * diagonal blends, 0.35 for edge blends — and the same cliff rule:
 * cliff tile texels darkened to 0.72 and mixed at 0.65), with ONE
 * deliberate difference: stage 2 multiplied a 2D hillshade into its
 * pixels; the baker stores pure ALBEDO and lets the 3D rasterizer's
 * Lambert term do the relief shading, as the retail renderer does.
 * Blend shapes are still approximations of the retail per-pixel alpha
 * masks (the same labeled simplification stage 2 made), now baked at
 * [pixelsPerCell] resolution per cell.
 *
 * Slice 15: with [gutter] > 0 each cell's texels are inset by a ring
 * of its own replicated edge texels. Without it, bilinear taps at a
 * cell border (and, on the GL path, every mip level below the top)
 * average the NEIGHBOUR cell's colors into the border — the diamond
 * bleed visible on device. The mesh UVs must be built with the same
 * layout ([TerrainHeightfield.buildTriangles]' pixelsPerCell/gutter).
 */
object TerrainBaker {

    /** Stage 2's semantic-class palette (MapTexturedRender CLASS_COLORS_T), packed RGB. */
    private val CLASS_COLORS: Map<String, Int> = mapOf(
        "SNOW_FLAT" to rgb(233, 237, 242),
        "SNOW_RUGGED" to rgb(196, 204, 214),
        "Desert_1" to rgb(222, 196, 138),
        "Desert_2" to rgb(213, 181, 119),
        "DESERT_DRY" to rgb(205, 171, 103),
        "SAND_ACCENT" to rgb(233, 211, 153),
        "GRASS_COBBLESTONE" to rgb(117, 147, 83),
        "GRASS_ACCENT" to rgb(95, 137, 73),
        "FIELD" to rgb(157, 171, 91),
        "MOUNTAIN_RUGGED" to rgb(127, 115, 103),
        "ROCK_ACCENT" to rgb(141, 127, 111),
        "TRANSITION" to rgb(169, 159, 139),
        "BEACH_TROPICAL" to rgb(239, 221, 161),
        "BEACH_PARK" to rgb(227, 207, 151),
        "RESIDENTIAL" to rgb(173, 161, 141),
        "CONCRETE" to rgb(159, 159, 159),
        "ASPHALT" to rgb(95, 95, 99)
    )

    private fun rgb(r: Int, g: Int, b: Int): Int = (r shl 16) or (g shl 8) or b

    private fun shade(c: Int, f: Double): Int {
        fun ch(v: Int) = (v * f).toInt().coerceIn(0, 255)
        return rgb(ch((c shr 16) and 0xFF), ch((c shr 8) and 0xFF), ch(c and 0xFF))
    }

    private fun mix(a: Int, b: Int, wB: Double): Int {
        fun ch(x: Int, y: Int) = (x * (1 - wB) + y * wB).toInt().coerceIn(0, 255)
        return rgb(
            ch((a shr 16) and 0xFF, (b shr 16) and 0xFF),
            ch((a shr 8) and 0xFF, (b shr 8) and 0xFF),
            ch(a and 0xFF, b and 0xFF)
        )
    }

    /**
     * Slice 30 (D5): the blend weight of one subpixel — a spatial
     * ramp along the record's flagged direction, replacing stage 2's
     * constant-per-cell weight (the diamond checkerboard of the
     * device audit). The flag geometry is DERIVED FROM THE MAP DATA
     * (probe Slice30BlendDirProbe, ~30k neighbour-coherence samples
     * on Alpine Assault, noise ~1%): the blend target encroaches
     * from the flagged side —
     *   horiz: from +x (inverted: −x)     vert: from +y (inverted: −y)
     *   rightDiagonal: from the (+x,+y) corner (inverted: (+x,−y))
     *   leftDiagonal:  from the (−x,+y) corner (inverted: (−x,−y))
     * so the weight is the subpixel's normalised coordinate along
     * that encroachment, reaching 1 at the target edge — continuous
     * with the neighbouring cell, which is pure target. Multi-flag
     * records (rare) take the max coordinate (union of
     * encroachments). The map carries no edge-alpha tiles on retail
     * maps (Alpine: edgeTiles=0, no custom edge classes), so this
     * procedural ramp IS the data's mechanism. longDiagonal's
     * distinct retail curve is not recoverable from the data (the
     * depth census shows no regional difference) and is NOT
     * modelled — long records use the same diagonal ramp.
     */
    private fun blendWeightAt(rec: BlendTileRecord, fx: Double, fy: Double): Double {
        var s = 0.0
        if (rec.horiz) s = maxOf(s, if (rec.inverted) 1.0 - fx else fx)
        if (rec.vert) s = maxOf(s, if (rec.inverted) 1.0 - fy else fy)
        if (rec.rightDiagonal) s = maxOf(s, if (rec.inverted) (fx + (1.0 - fy)) / 2.0 else (fx + fy) / 2.0)
        if (rec.leftDiagonal) s = maxOf(s, if (rec.inverted) ((1.0 - fx) + (1.0 - fy)) / 2.0 else ((1.0 - fx) + fy) / 2.0)
        return s.coerceIn(0.0, 1.0)
    }

    private class Thumbnail(val pixels: IntArray, val overflow: Boolean)

    fun bake(
        bt: BlendTileData,
        textures: TerrainTextureSet,
        pixelsPerCell: Int = 4,
        gutter: Int = 0
    ): TerrainBakeResult {
        val w = bt.width
        val h = bt.height
        val p = pixelsPerCell
        val stride = p + 2 * gutter
        val atlasW = w * stride
        val atlasH = h * stride
        val atlas = IntArray(atlasW * atlasH)

        fun classColor(className: String): Int? {
            val iniClass = textures.iniClassOf(className) ?: return null
            return CLASS_COLORS[iniClass]
                ?: CLASS_COLORS.entries.firstOrNull { it.key.trim() == iniClass }?.value
        }

        fun paletteFor(cls: TerrainTextureClass?, srcTile: Int, quad: Int): Int {
            val base = cls?.let { classColor(it.name) } ?: rgb(200, 200, 200)
            val hash = (srcTile * 73856093) xor (quad * 19349663) xor ((cls?.firstTile ?: 0) * 83492791)
            return shade(base, 0.94 + ((hash ushr 9) and 0xFF) / 255.0 * 0.12)
        }

        /** The 32x32 tile-quadrant region origin of (class, tileIndex) in its class texture. */
        fun tileRegion(cls: TerrainTextureClass, tileIndex: Int): Pair<Int, Int> {
            val srcTile = BlendTileData.sourceTileOf(tileIndex)
            val quad = BlendTileData.quadrantOf(tileIndex)
            val local = srcTile - cls.firstTile
            return ((local % cls.tilesPerRow) * 64 + (quad and 1) * 32) to
                ((local / cls.tilesPerRow) * 64 + ((quad shr 1) and 1) * 32)
        }

        // Per-(class, tileIndex) quadrant thumbnails, box-averaged with
        // stage 2's exact per-subpixel box formula; null = class texture
        // unavailable (the caller falls back to the palette).
        val thumbCache = HashMap<String, Thumbnail?>()
        fun thumbnail(cls: TerrainTextureClass, tileIndex: Int): Thumbnail? {
            val key = cls.name + "#" + tileIndex
            if (thumbCache.containsKey(key)) return thumbCache[key]
            val tex = textures.textureForClass(cls.name)
            val result = if (tex == null) {
                null
            } else {
                val (regionX, regionY) = tileRegion(cls, tileIndex)
                var overflow = false
                val px = IntArray(p * p)
                for (j in 0 until p) {
                    for (i in 0 until p) {
                        val u0 = regionX + i * 32.0 / p
                        val u1 = regionX + (i + 1) * 32.0 / p
                        val v0 = regionY + j * 32.0 / p
                        val v1 = regionY + (j + 1) * 32.0 / p
                        var tx0 = floor(u0).toInt(); var tx1 = ceil(u1).toInt()
                        var ty0 = floor(v0).toInt(); var ty1 = ceil(v1).toInt()
                        if (tx0 < 0 || ty0 < 0 || tx1 > tex.width || ty1 > tex.height) overflow = true
                        tx0 = tx0.coerceIn(0, tex.width - 1); tx1 = tx1.coerceIn(tx0 + 1, tex.width)
                        ty0 = ty0.coerceIn(0, tex.height - 1); ty1 = ty1.coerceIn(ty0 + 1, tex.height)
                        var r = 0L; var g = 0L; var b = 0L; var n = 0L
                        for (ty in ty0 until ty1) for (tx in tx0 until tx1) {
                            val c = tex.argb[ty * tex.width + tx]
                            r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF; n++
                        }
                        px[j * p + i] = rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
                    }
                }
                Thumbnail(px, overflow)
            }
            thumbCache[key] = result
            return result
        }

        fun thumbForTile(tileIndex: Int): Pair<TerrainTextureClass?, Thumbnail?> {
            val src = BlendTileData.sourceTileOf(tileIndex)
            val cls = BlendTileData.classFor(bt.textureClasses, src)
            return cls to (cls?.let { thumbnail(it, tileIndex) })
        }



        var texelCells = 0; var paletteCells = 0
        var blendMixes = 0; var extraBlendMixes = 0
        var cliffRecordCells = 0; var cliffTexelCells = 0
        val overflowSeen = HashSet<Int>()

        for (y in 0 until h) {
            val atlasRow0 = (h - 1 - y) * stride
            for (x in 0 until w) {
                val cellX0 = x * stride + gutter
                val cellY0 = atlasRow0 + gutter
                val cell = y * w + x
                val tileIdx = bt.tileIndexAt(cell)
                val srcTile = BlendTileData.sourceTileOf(tileIdx)
                val quad = BlendTileData.quadrantOf(tileIdx)
                val cls = BlendTileData.classFor(bt.textureClasses, srcTile)
                val thumb = cls?.let { thumbnail(it, tileIdx) }
                val hasTex = thumb != null
                if (hasTex) {
                    texelCells++
                    if (thumb!!.overflow) overflowSeen += cell
                } else {
                    paletteCells++
                }

                val blendRec = bt.blendAt(cell)?.takeIf { bt.blendIndexAt(cell) > 0 }
                val extraRec = bt.extraBlendAt(cell)?.takeIf { bt.extraBlendIndexAt(cell) > 0 }
                val cliffRec = if (bt.cliffIndexAt(cell) > 0) bt.cliffAt(cell) else null
                if (cliffRec != null) {
                    cliffRecordCells++
                    if (hasTex) cliffTexelCells++
                }
                val blendThumb = blendRec?.let { thumbForTile(it.tileIndex) }
                val extraThumb = extraRec?.let { thumbForTile(it.tileIndex) }
                val cliffThumb = cliffRec?.let { thumbForTile(it.tileIndex) }

                for (j in 0 until p) {
                    for (i in 0 until p) {
                        val sp = j * p + i
                        var col: Int = if (thumb != null) {
                            thumb.pixels[sp]
                        } else {
                            paletteFor(cls, srcTile, quad)
                        }

                        fun applyBlend(
                            rec: BlendTileRecord,
                            target: Pair<TerrainTextureClass?, Thumbnail?>?
                        ): Int {
                            val weight = blendWeightAt(
                                rec, (i + 0.5) / p, (j + 0.5) / p
                            )
                            val tSample = target?.second?.pixels?.get(sp)
                            if (tSample != null) return mix(col, tSample, weight)
                            val tCol = target?.first?.let { classColor(it.name) } ?: return col
                            return mix(col, tCol, weight)
                        }
                        if (blendRec != null) {
                            col = applyBlend(blendRec, blendThumb)
                            if (blendThumb?.second != null) blendMixes++
                        }
                        if (extraRec != null) {
                            col = applyBlend(extraRec, extraThumb)
                            if (extraThumb?.second != null) extraBlendMixes++
                        }
                        if (cliffRec != null) {
                            val cSample = cliffThumb?.second?.pixels?.get(sp)
                            col = if (cSample != null) {
                                mix(col, shade(cSample, 0.72), 0.65)
                            } else {
                                val tCol = cliffThumb?.first?.let { classColor(it.name) }
                                if (tCol != null) mix(col, shade(tCol, 0.72), 0.65) else shade(col, 0.75)
                            }
                        }
                        atlas[(cellY0 + j) * atlasW + cellX0 + i] = (0xFF shl 24) or col
                    }
                }

                // Gutter ring: replicate this cell's own edge texels
                // outward, so bilinear taps and the first mip levels at
                // a cell border average THIS cell's colors instead of
                // bleeding the neighbour's (the diamond-seam fix).
                if (gutter > 0) {
                    for (j in 0 until p) {
                        val rowBase = (cellY0 + j) * atlasW
                        val first = atlas[rowBase + cellX0]
                        val last = atlas[rowBase + cellX0 + p - 1]
                        for (g in 1..gutter) {
                            atlas[rowBase + cellX0 - g] = first
                            atlas[rowBase + cellX0 + p - 1 + g] = last
                        }
                    }
                    for (ci in -gutter until p + gutter) {
                        val colX = cellX0 + ci
                        val top = atlas[cellY0 * atlasW + colX]
                        val bot = atlas[(cellY0 + p - 1) * atlasW + colX]
                        for (g in 1..gutter) {
                            atlas[(cellY0 - g) * atlasW + colX] = top
                            atlas[(cellY0 + p - 1 + g) * atlasW + colX] = bot
                        }
                    }
                }
            }
        }

        return TerrainBakeResult(
            atlas = RenderTexture(atlasW, atlasH, atlas),
            texelCells = texelCells,
            paletteCells = paletteCells,
            blendMixes = blendMixes,
            extraBlendMixes = extraBlendMixes,
            cliffRecordCells = cliffRecordCells,
            cliffTexelCells = cliffTexelCells,
            overflowCells = overflowSeen.size,
            pixelsPerCell = p,
            gutter = gutter
        )
    }
}


/** A template's resolved base model: the W3D model name plus how the chain found it. */
class TemplateModelRef(
    val modelName: String,
    /** Resolution path, e.g. "Object/ConditionState(NONE).Model", "ObjectReskin-own/TreeDraw.ModelName", "inherited:Object/...". */
    val via: String,
    /** W3DTreeDraw's TextureName override (the tree draw swaps the model's texture for this file), when declared. */
    val treeTextureName: String?
)

/**
 * Slice 26: plain-data snapshot of a [TemplateModels]' resolution
 * maps — the form the TemplateStore binary cache serializes, so a
 * cold start can restore the model resolution without re-parsing
 * the INI corpus. [TemplateModelRef] fields are public, so the
 * store reads and rebuilds them directly.
 */
class TemplateModelsData(
    val ownModel: Map<String, TemplateModelRef>,
    val reskinBase: Map<String, String>,
    val families: Map<String, String>,
    val firstDrawClass: Map<String, String>
)

/**
 * The template -> W3D model chain, resolved from the real INI data the
 * way the retail engine picks an object's base (undamaged, at-rest)
 * model:
 *
 *   Object / ObjectReskin block
 *     -> its Draw modules, in file order (a reskin's own draws win;
 *        with none, the reskin inherits its base template's draws)
 *     -> the first draw that declares a base model:
 *          W3DTreeDraw            -> its `ModelName` field
 *          any other model draw   -> `DefaultConditionState`'s `Model`,
 *                                    else the `ConditionState` whose
 *                                    conditions are NONE (the parser
 *                                    names it "NONE"), else a Draw-level
 *                                    `Model` field
 *
 * Later condition states (DAMAGED / NIGHT / SNOW / ...) are state
 * variants, not the base model, and are never substituted for it.
 * Template families are recorded too (Object / ObjectReskin / Road), so
 * placement can itemize WHY an object has no model instead of lumping.
 */
class TemplateModels private constructor(
    private val ownModel: Map<String, TemplateModelRef>,
    private val reskinBase: Map<String, String>,
    /** lowercase template name -> "Object" | "ObjectReskin" | "Road". */
    val families: Map<String, String>,
    /** lowercase template name -> module class of its first Draw, when it has one. */
    private val firstDrawClass: Map<String, String>
) {
    fun familyOf(templateName: String): String? = families[templateName.lowercase()]

    fun firstDrawClassOf(templateName: String): String? = firstDrawClass[templateName.lowercase()]

    /** Slice 26: snapshot the resolution maps for the TemplateStore binary cache. */
    fun toData(): TemplateModelsData =
        TemplateModelsData(ownModel, reskinBase, families, firstDrawClass)

    /** The template's base model, following reskin inheritance; null when the chain declares none. */
    fun baseModelOf(templateName: String): TemplateModelRef? {
        var current = templateName.lowercase()
        val seen = HashSet<String>()
        var inherited = false
        while (seen.add(current)) {
            ownModel[current]?.let {
                return if (inherited) TemplateModelRef(it.modelName, "inherited:" + it.via, it.treeTextureName) else it
            }
            current = reskinBase[current] ?: return null
            inherited = true
        }
        return null
    }

    companion object {
        /** Slice 26: rebuild from a [TemplateModelsData] snapshot (TemplateStore binary cache). */
        fun fromData(data: TemplateModelsData): TemplateModels =
            TemplateModels(data.ownModel, data.reskinBase, data.families, data.firstDrawClass)

        /** Base model declared by ONE Draw module, or null. */
        private fun drawBaseModel(d: IniBlock): TemplateModelRef? {
            if (d.moduleClass.equals("W3DTreeDraw", ignoreCase = true)) {
                val m = d.field("ModelName")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return null
                return TemplateModelRef(m, "TreeDraw.ModelName", d.field("TextureName")?.trim()?.takeIf { it.isNotEmpty() })
            }
            d.child("DefaultConditionState")?.field("Model")?.trim()
                ?.takeIf { it.isNotEmpty() && !it.equals("None", ignoreCase = true) }
                ?.let { return TemplateModelRef(it, "DefaultConditionState.Model", null) }
            d.children("ConditionState").firstOrNull { it.name.equals("NONE", ignoreCase = true) }
                ?.field("Model")?.trim()
                ?.takeIf { it.isNotEmpty() && !it.equals("None", ignoreCase = true) }
                ?.let { return TemplateModelRef(it, "ConditionState(NONE).Model", null) }
            d.field("Model")?.trim()
                ?.takeIf { it.isNotEmpty() && !it.equals("None", ignoreCase = true) }
                ?.let { return TemplateModelRef(it, "Draw.Model", null) }
            return null
        }

        /** First base model across a block's Draw modules (file order), with its source prefix. */
        private fun blockModel(b: IniBlock, source: String): TemplateModelRef? {
            for (d in b.children("Draw")) {
                val m = drawBaseModel(d) ?: continue
                return TemplateModelRef(m.modelName, "$source/" + m.via, m.treeTextureName)
            }
            return null
        }

        /**
         * Load from an extracted-INI directory (the `out/extract` layout).
         * The model pass mirrors TemplateDb's layering (the Default
         * object file first, then the Object family in file-name order;
         * later definitions win). The family census scans every INI in
         * the directory so Road-family templates are recognized.
         */
        fun load(extractDir: File): TemplateModels = load(extractDir, emptyList())

        /**
         * Slice 21: as [load], with the Community Patch layer's object
         * documents applied OVER the directory's (family census and
         * model pass both see them last, so a patched definition wins
         * exactly as it does in [zhe.sim.TemplateDb]).
         */
        fun load(extractDir: File, patchObjectDocs: List<IniDocument>): TemplateModels {
            val files = extractDir.listFiles { f -> f.isFile && f.name.endsWith(".ini", ignoreCase = true) }
                ?.sortedBy { it.name } ?: emptyList()
            // Slice 26: each file is parsed ONCE into a (name, doc)
            // list the family scan and the model pass share — the
            // pre-26 code parsed the Object family twice (once per
            // pass) on every load.
            val docs = files.mapNotNull { f ->
                try { f.name to IniParser.parse(f.readBytes()) } catch (e: Exception) { null }
            }
            return build(docs, patchObjectDocs)
        }

        /**
         * Slice 26 (old-port adoption 3): the same resolution as
         * [load], reading the INI entries directly from the INI
         * archive's bytes (no extract-to-disk roundabout). Entries
         * are matched by their extract-flattened names in the same
         * order, so the result is identical to the directory load
         * over the same data (proven by test).
         */
        fun loadFromArchive(inizh: BigSource, patchObjectDocs: List<IniDocument>): TemplateModels {
            fun flat(name: String): String = name.replace('\\', '_').replace('/', '_')
            val docs = inizh.entries
                .filter { it.name.endsWith(".ini", ignoreCase = true) }
                .sortedBy { flat(it.name) }
                .mapNotNull { e ->
                    try { flat(e.name) to IniParser.parse(inizh.extract(e)) } catch (ex: Exception) { null }
                }
            return build(docs, patchObjectDocs)
        }

        private fun build(
            docs: List<Pair<String, IniDocument>>,
            patchObjectDocs: List<IniDocument>
        ): TemplateModels {
            val families = HashMap<String, String>()
            fun scanFamilies(doc: IniDocument) {
                for (kind in listOf("Object", "ObjectReskin", "Road")) {
                    for (b in doc.blocks(kind)) {
                        val raw = b.name ?: continue
                        val name = splitOnWhitespace(raw).firstOrNull() ?: continue
                        families.putIfAbsent(name.lowercase(), kind)
                    }
                }
            }
            for ((_, doc) in docs) scanFamilies(doc)
            for (doc in patchObjectDocs) scanFamilies(doc)

            val ownModel = HashMap<String, TemplateModelRef>()
            val reskinBase = HashMap<String, String>()
            val firstDrawClass = HashMap<String, String>()
            val objectDocs = mutableListOf<IniDocument>()
            docs.firstOrNull { it.first.equals("Data_INI_Default_Object.ini", ignoreCase = true) }
                ?.let { objectDocs += it.second }
            docs.filter { it.first.startsWith("Data_INI_Object", ignoreCase = true) }
                .forEach { objectDocs += it.second }
            objectDocs += patchObjectDocs
            // Slice 21: with patch documents present, Object blocks are
            // composed with the same engine semantics TemplateDb uses
            // (a partial override's Draw replaces by module tag; a
            // field-only override leaves the retail Draw in place).
            val objectBlocks: List<IniBlock> = if (patchObjectDocs.isEmpty()) {
                objectDocs.flatMap { it.blocks("Object") }
            } else {
                zhe.sim.mergeObjectBlocks(objectDocs.flatMap { it.blocks })
                    .filter { it.kind.equals("Object", ignoreCase = true) }
            }
            for (b in objectBlocks) {
                val n = b.name ?: continue
                val key = n.lowercase()
                b.children("Draw").firstOrNull()?.moduleClass?.let { firstDrawClass[key] = it }
                blockModel(b, "Object")?.let { ownModel[key] = it }
            }
            for (doc in objectDocs) {
                for (b in doc.blocks("ObjectReskin")) {
                    val raw = b.name ?: continue
                    val parts = splitOnWhitespace(raw)
                    if (parts.isEmpty()) continue
                    val key = parts[0].lowercase()
                    if (parts.size >= 2) reskinBase[key] = parts[1].lowercase()
                    b.children("Draw").firstOrNull()?.moduleClass?.let { firstDrawClass.putIfAbsent(key, it) }
                    blockModel(b, "ObjectReskin-own")?.let { ownModel[key] = it }
                }
            }
            return TemplateModels(ownModel, reskinBase, families, firstDrawClass)
        }
    }
}

/** Render data for one extracted model in MODEL space (bind pose), with texture accounting. */
class ModelRenderData(
    val trisModelSpace: List<RenderTri>,
    val meshCount: Int,
    val completeMeshCount: Int,
    val texturedTris: Int,
    val flatTris: Int,
    /** House-color overlay meshes left out of the render (texture unresolved — see HouseColor). */
    val houseColorExcludedMeshes: List<String>,
    /** House-color meshes KEPT flat because they are load-bearing surface (see HouseColor.isLoadBearing). */
    val houseColorLoadBearingMeshes: List<String>,
    val treeTextureOverrideApplied: Boolean,
    val referencedTextures: Set<String>,
    val resolvedTextures: Set<String>,
    val missingTextures: List<String>,
    val excludedFxMeshes: List<String>,
    val boundsMin: Vec3,
    val boundsMax: Vec3,
    /** Slice 28: triangles flagged as tread-belt surface (see [TreadTracks]); 0 for pre-28 callers' models without tread textures. */
    val treadTriCount: Int = 0
)

/**
 * Slice 28: tread (track-belt) triangle identity, preserved through
 * geometry building so the GL layer can scroll ONLY the belt.
 *
 * The rule is per-TRIANGLE and texture-based, measured over the
 * merged corpus (out/fx2-census-slice28.md): a triangle is a tread
 * triangle exactly when its authored per-face texture (the mesh's
 * TEXTURE_IDS assignment, already decoded by the extractor) is a
 * DEDICATED tread texture — a basename containing "TREAD"
 * (NVTREADS.TGA on 125 mesh instances, UVTREADS.TGA, CINE_TANKTREADS
 * .TGA). On those meshes the whole surface samples the tread strip
 * (V inside [0, 0.91], U wrapping up to 5.7 repeats on the Scorpion),
 * so a U offset scrolls the belt and nothing else.
 *
 * The two signals the census REJECTED:
 *  - mesh NAME: TRACK01..09 (52 models) are Tomahawk-Storm parts
 *    sampling a parts atlas, and TREADS01..04 (the Crusader family)
 *    sample the WHOLE vehicle atlas — their triangles' UV centroids
 *    cover the full 4x4 atlas grid, so no per-triangle signal
 *    separates belt from hull assembly; scrolling them would smear
 *    the hull. They get no tread triangles under this rule (a
 *    documented exclusion, not an oversight).
 *  - pivot NAME: 287 models carry a TRACK/TREAD-ish pivot (mostly
 *    unrelated bones), far beyond the tracked-vehicle set.
 */
object TreadTracks {

    /** True when [textureName]'s basename marks a dedicated tread texture. */
    fun isTreadTexture(textureName: String): Boolean =
        textureName.substringAfterLast('\\').substringAfterLast('/')
            .uppercase().contains("TREAD")

    /** True when triangle [t] of [mesh] is assigned a dedicated tread texture. */
    fun isTreadTriangle(mesh: W3dMeshGeometry, t: Int): Boolean {
        val idx = mesh.textureIndexForTriangle(t)
        if (idx < 0 || idx >= mesh.textureNames.size) return false
        return isTreadTexture(mesh.textureNames[idx])
    }
}

/** Deterministic flat fallback per mesh (same muted hash slice 6 used). */
private fun sceneFlatColor(name: String): Int {
    var h = 0
    for (c in name) h = h * 31 + c.code
    val r = 90 + (h and 0x3F)
    val g = 85 + ((h shr 6) and 0x3F)
    val b = 70 + ((h shr 12) and 0x1F)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

/**
 * Muzzle-flash / effect placeholder meshes (linked to pivots whose name
 * contains "FX", e.g. TURRETFX01) are excluded: in-game they are additive
 * sprites shown only at the firing instant (slice 6's presentation rule).
 */
private fun fxExcludedMeshes(model: W3dModel): Set<String> =
    model.meshes.filter { mesh ->
        val pivotIdx = model.pivotOfMesh[mesh.fullName]
        val pivotName = pivotIdx?.let { model.pivots.getOrNull(it)?.name } ?: ""
        pivotName.contains("FX") || mesh.meshName.contains("FX")
    }.map { it.fullName }.toSet()

/**
 * Build model-space render triangles for an extracted [W3dModel]: bind
 * pose placement (slice 6), per-mesh texture resolution through
 * [libraries] in order, deterministic flat-color fallback for missing
 * textures. Only meshes the extractor calls complete are rendered.
 * House-color overlays whose texture does not resolve are excluded
 * (see [HouseColor]). When [treeTextureName] resolves, it replaces
 * every mesh texture (the retail W3DTreeDraw behavior).
 *
 * Slice 16: [onlyMeshes] restricts the build to one [RigPart]'s mesh
 * set — the static per-part geometry the articulated instancing path
 * draws. The triangles stay in BIND MODEL space (exactly the space
 * the whole-model build produces); the per-frame part matrix is the
 * bind-to-posed delta that moves them (see [UnitPoseComposer]).
 * Defaults to the whole-model build every pre-16 caller uses.
 */
fun buildModelRenderData(
    model: W3dModel,
    libraries: List<TextureLibrary>,
    treeTextureName: String?,
    onlyMeshes: Set<String>? = null,
    placedOverride: List<PlacedMesh>? = null
): ModelRenderData {
    val overrideTex = treeTextureName?.let { name ->
        libraries.firstNotNullOfOrNull { it.resolve(name) }
    }
    val referenced = LinkedHashSet<String>()
    val resolved = HashSet<String>()
    val missing = mutableListOf<String>()
    var textured = 0
    var flat = 0
    val excludedHouse = mutableListOf<String>()
    val loadBearingHouse = mutableListOf<String>()
    val excluded = fxExcludedMeshes(model)
    val out = ArrayList<RenderTri>()
    var treadTris = 0
    var min = Vec3(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
    var max = Vec3(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
    var completeMeshes = 0

    for (placed in placedOverride ?: model.placedMeshes()) {
        val mesh = placed.geometry
        if (onlyMeshes != null && mesh.fullName !in onlyMeshes) continue
        if (mesh.fullName in excluded) continue
        if (!mesh.isComplete) continue
        completeMeshes++
        // House-color overlays with no resolvable texture are left out
        // (alpha-gated in retail; opaque draws fabricate slabs/crates).
        // They still count as complete meshes above — this is purely a
        // presentation exclusion, like the FX placeholders.
        if (overrideTex == null && HouseColor.excludesFromRender(mesh) { n ->
                libraries.any { it.resolve(n) != null }
            }
        ) {
            // A load-bearing house mesh (plugs a gap in its parent
            // part) stays and renders flat; the rest are excluded.
            if (HouseColor.isLoadBearing(model, mesh)) {
                loadBearingHouse += mesh.fullName
            } else {
                excludedHouse += mesh.fullName
                continue
            }
        }
        val pos = placed.positions
        val nrm = placed.normals
        val uv = mesh.texcoords
        for (i in pos.indices step 3) {
            min = Vec3(minOf(min.x, pos[i]), minOf(min.y, pos[i + 1]), minOf(min.z, pos[i + 2]))
            max = Vec3(maxOf(max.x, pos[i]), maxOf(max.y, pos[i + 1]), maxOf(max.z, pos[i + 2]))
        }
        val texCache = HashMap<Int, RenderTexture?>()
        val meshTint = if (HouseColor.isHouseColorMesh(mesh)) HouseColor.DEFAULT_TINT else 0xFFFFFF
        fun texFor(t: Int): RenderTexture? {
            if (overrideTex != null && uv != null) return overrideTex
            val idx = mesh.textureIndexForTriangle(t)
            if (idx < 0 || idx >= mesh.textureNames.size) return null
            return texCache.getOrPut(idx) {
                val name = mesh.textureNames[idx]
                referenced += name
                val tex = libraries.firstNotNullOfOrNull { it.resolve(name) }
                if (tex != null) resolved += name else if (name !in missing) missing += name
                tex
            }
        }
        for (t in 0 until mesh.triCount) {
            val i0 = mesh.triangles[t * 3]; val i1 = mesh.triangles[t * 3 + 1]; val i2 = mesh.triangles[t * 3 + 2]
            fun p(i: Int) = Vec3(pos[i * 3], pos[i * 3 + 1], pos[i * 3 + 2])
            fun n(i: Int): Vec3 =
                if (nrm != null) Vec3(nrm[i * 3], nrm[i * 3 + 1], nrm[i * 3 + 2]) else Vec3(0f, 0f, 1f)
            val tex = texFor(t)
            val uvArr = if (uv != null) floatArrayOf(
                uv[i0 * 2], uv[i0 * 2 + 1], uv[i1 * 2], uv[i1 * 2 + 1], uv[i2 * 2], uv[i2 * 2 + 1]
            ) else null
            val isTread = overrideTex == null && TreadTracks.isTreadTriangle(mesh, t)
            if (isTread) treadTris++
            out += RenderTri(
                p(i0), p(i1), p(i2), n(i0), n(i1), n(i2), uvArr, tex, sceneFlatColor(mesh.fullName),
                meshTint, mesh.blendForTriangle(t), isTread, mesh.twoSided
            )
            if (tex != null) textured++ else flat++
        }
    }
    if (completeMeshes == 0) {
        min = Vec3(0f, 0f, 0f); max = Vec3(0f, 0f, 0f)
    }
    return ModelRenderData(
        trisModelSpace = out,
        meshCount = model.meshes.size,
        completeMeshCount = completeMeshes,
        texturedTris = textured,
        flatTris = flat,
        houseColorExcludedMeshes = excludedHouse.sorted(),
        houseColorLoadBearingMeshes = loadBearingHouse.sorted(),
        treeTextureOverrideApplied = overrideTex != null,
        referencedTextures = referenced,
        resolvedTextures = resolved,
        missingTextures = missing,
        excludedFxMeshes = excluded.sorted(),
        boundsMin = min,
        boundsMax = max,
        treadTriCount = treadTris
    )
}

/** Apply a rigid transform (rotation + translation) to model-space triangles. */
fun transformTris(tris: List<RenderTri>, m: Mat4): List<RenderTri> =
    tris.map { t ->
        RenderTri(
            m.transformPoint(t.p0), m.transformPoint(t.p1), m.transformPoint(t.p2),
            m.transformDirection(t.n0), m.transformDirection(t.n1), m.transformDirection(t.n2),
            t.uv, t.texture, t.flatColor, t.tint, t.blend, t.tread, t.twoSided
        )
    }

/** One object placed into the scene. */
class PlacedObject(
    val templateName: String,
    val modelName: String,
    val via: String,
    /** Full-grid world position of the model's origin (grounded on the heightfield). */
    val worldPos: Vec3,
    val angleRad: Float,
    val data: ModelRenderData
)

/** The assembled scene: triangles plus the full placement accounting. */
class SceneResult(
    val triangles: List<RenderTri>,
    val terrainTriangleCount: Int,
    val placed: List<PlacedObject>,
    /** Skip cause -> object count. Causes are exact, data-derived labels. */
    val skipCauses: Map<String, Int>,
    /** Skip cause -> detail lines (template -> model (via) etc.), deduplicated, in first-seen order. */
    val skipDetails: Map<String, List<String>>,
    /** Editor waypoint objects (excluded from placement by design). */
    val waypointCount: Int
)

object SceneBuilder {

    const val SKIP_MODEL_ABSENT = "model file absent from W3DZH.big (the base model ships in the vanilla W3D.big, not on this machine)"
    const val SKIP_ROAD = "road object (Road INI family — retail draws roads as terrain-conforming ribbons, not W3D models)"
    const val SKIP_NO_MODEL = "template declares no base W3D model (invisible/ambient object)"
    const val SKIP_NO_TEMPLATE = "template not found in the INI extract"
    const val SKIP_EXTRACTION_INCOMPLETE = "model file present but extraction incomplete (no complete mesh)"
    const val SKIP_EXTRACTION_FAILED = "model file present but extraction failed"

    private fun baseName(path: String): String =
        path.replace('/', '\\').substringAfterLast('\\')

    /** Locate a model's entry bytes in the W3D archive (canonical Art\W3D path, then a basename scan). */
    fun findModelBytes(w3d: BigSource, modelName: String): Pair<String, ByteArray>? {
        val fileName = if (modelName.lowercase().endsWith(".w3d")) modelName else "$modelName.W3D"
        w3d.extract("Art\\W3D\\$fileName")?.let { return "Art\\W3D\\$fileName" to it }
        val e = w3d.entries.firstOrNull { baseName(it.name).equals(fileName, ignoreCase = true) } ?: return null
        return e.name to w3d.extract(e)
    }

    /** Single-archive convenience overload of the layered [build] below. */
    fun build(
        map: ZhMap,
        heightfield: TerrainHeightfield,
        terrainTris: List<RenderTri>,
        models: TemplateModels,
        w3dArchive: BigSource,
        libraries: List<TextureLibrary>
    ): SceneResult = build(map, heightfield, terrainTris, models, listOf(w3dArchive), libraries)

    /**
     * Assemble the scene for [map]: terrain triangles (already built by
     * the caller from the heightfield + baked atlas) plus every placed
     * object whose template resolves to a model that extracts from
     * [w3dArchives] (searched in order — layer ZH over vanilla, the way
     * the retail VFS stacks the archives). Placement: full-grid world
     * position (playable-origin offset by the border), grounded via
     * [TerrainHeightfield.heightAtWorld], rotated by the object's real
     * angle. No subsetting: the census in the result covers EVERY
     * non-waypoint object of the map.
     */
    fun build(
        map: ZhMap,
        heightfield: TerrainHeightfield,
        terrainTris: List<RenderTri>,
        models: TemplateModels,
        w3dArchives: List<BigSource>,
        libraries: List<TextureLibrary>
    ): SceneResult {
        val out = ArrayList<RenderTri>(terrainTris)
        val placed = ArrayList<PlacedObject>()
        val skipCauses = LinkedHashMap<String, Int>()
        val skipDetails = LinkedHashMap<String, LinkedHashSet<String>>()
        val modelCache = HashMap<String, ModelRenderData?>()
        var waypoints = 0

        fun skip(cause: String, detail: String) {
            skipCauses[cause] = (skipCauses[cause] ?: 0) + 1
            skipDetails.getOrPut(cause) { LinkedHashSet() } += detail
        }

        for (o in map.objects) {
            if (o.isWaypoint) { waypoints++; continue }
            val family = models.familyOf(o.typeName)
            if (family == null) {
                skip(SKIP_NO_TEMPLATE, o.typeName)
                continue
            }
            if (family.equals("Road", ignoreCase = true)) {
                skip(SKIP_ROAD, o.typeName)
                continue
            }
            val ref = models.baseModelOf(o.typeName)
            if (ref == null) {
                val dc = models.firstDrawClassOf(o.typeName)
                skip(SKIP_NO_MODEL, if (dc != null) "${o.typeName} (first Draw: $dc)" else o.typeName)
                continue
            }
            val found = w3dArchives.firstNotNullOfOrNull { findModelBytes(it, ref.modelName) }
            if (found == null) {
                skip(SKIP_MODEL_ABSENT, "${o.typeName} -> ${ref.modelName} (${ref.via})")
                continue
            }
            val data = modelCache.getOrPut(found.first.lowercase() + "|" + (ref.treeTextureName ?: "")) {
                val model = try {
                    W3dGeometryExtractor.extract(found.first, found.second)
                } catch (e: Exception) {
                    null
                }
                model?.let { buildModelRenderData(it, libraries, ref.treeTextureName) }
            }
            if (data == null) {
                skip(SKIP_EXTRACTION_FAILED, "${o.typeName} -> ${ref.modelName} (${ref.via})")
                continue
            }
            if (data.completeMeshCount == 0) {
                skip(SKIP_EXTRACTION_INCOMPLETE, "${o.typeName} -> ${ref.modelName} (${ref.via})")
                continue
            }
            val wx = o.x + heightfield.borderSize * TerrainHeightfield.CELL_WORLD
            val wy = o.y + heightfield.borderSize * TerrainHeightfield.CELL_WORLD
            val wz = heightfield.heightAtWorld(wx, wy)
            val worldPos = Vec3(wx, wy, wz)
            val transform = Mat4.translation(worldPos) * Mat4.rotationZ(o.angle)
            out += transformTris(data.trisModelSpace, transform)
            placed += PlacedObject(o.typeName, ref.modelName, ref.via, worldPos, o.angle, data)
        }

        return SceneResult(
            triangles = out,
            terrainTriangleCount = terrainTris.size,
            placed = placed,
            skipCauses = skipCauses,
            skipDetails = skipDetails.mapValues { it.value.toList() },
            waypointCount = waypoints
        )
    }
}
