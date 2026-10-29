package zhe.render3d

import zhe.big.BigEntry
import zhe.big.BigSource
import zhe.dds.DdsImage
import zhe.io.FormatException
import zhe.map.TgaImage

/**
 * A decoded texture ready for the software rasterizer: ARGB pixels,
 * row-major, TOP row first (the DDS/TGA storage order that
 * [DdsImage]/[TgaImage] already normalize to).
 */
class RenderTexture(val width: Int, val height: Int, val argb: IntArray) {

    /**
     * Bilinear sample at UV (u, v), indexing the stored rows downward
     * (v = 0 is the first stored row). Coordinates WRAP (repeat) in
     * both axes — the W3D texture default, and required by the data:
     * retail meshes address tiled regions far outside [0, 1] (the
     * Detention Camp's ground/building mesh spans v 0..55.6; the
     * Scorpion's scrolling tread mapper spans u -2.4..3.3). Clamping —
     * the slice-6 behavior — smeared edge texels across those faces.
     * The bilinear tap neighbors wrap too, so tile seams blend.
     *
     * ALPHA: since slice 15 the returned alpha is the texel's REAL
     * interpolated alpha, not a forced 0xFF — the renderers consume
     * it through [RenderTri.blend] (alpha test + blend factors).
     * Forcing it opaque painted the RGB stored under transparent
     * texels (pure black in the Chinook's AVComanche_p rotor texture)
     * as solid geometry.
     */
    fun sample(u: Float, v: Float): Int {
        if (width <= 0 || height <= 0) return 0xFF808080.toInt()
        val wu = u - kotlin.math.floor(u)
        val wv = v - kotlin.math.floor(v)
        val fx = wu * width - 0.5f
        val fy = wv * height - 0.5f
        var x0 = kotlin.math.floor(fx).toInt()
        var y0 = kotlin.math.floor(fy).toInt()
        val tx = fx - x0; val ty = fy - y0
        x0 = ((x0 % width) + width) % width
        y0 = ((y0 % height) + height) % height
        val x1 = (x0 + 1) % width; val y1 = (y0 + 1) % height
        val c00 = argb[y0 * width + x0]; val c10 = argb[y0 * width + x1]
        val c01 = argb[y1 * width + x0]; val c11 = argb[y1 * width + x1]
        fun mix(a: Int, b: Int, t: Float): Int = (a + (b - a) * t + 0.5f).toInt()
        fun chan(c: Int, shift: Int): Int = (c shr shift) and 0xFF
        val a = mix(mix(chan(c00, 24), chan(c10, 24), tx), mix(chan(c01, 24), chan(c11, 24), tx), ty)
        val r = mix(mix(chan(c00, 16), chan(c10, 16), tx), mix(chan(c01, 16), chan(c11, 16), tx), ty)
        val g = mix(mix(chan(c00, 8), chan(c10, 8), tx), mix(chan(c01, 8), chan(c11, 8), tx), ty)
        val b = mix(mix(chan(c00, 0), chan(c10, 0), tx), mix(chan(c01, 0), chan(c11, 0), tx), ty)
        return (a.coerceIn(0, 255) shl 24) or (r shl 16) or (g shl 8) or b
    }
}

/**
 * Resolves W3D texture names (e.g. "AVCRUSADER.DDS", sometimes stored
 * without an extension or with a path) to decoded textures in the
 * TexturesZH.big-style archive. Lookup is case-insensitive and
 * extension-tolerant, exactly as the game's virtual file system is.
 *
 * ORIENTATION: decoded images are flipped vertically on the way in, so
 * the returned texture's rows are in W3D UV order — v = 0 addresses the
 * FIRST stored row. W3D texcoords were authored with v growing UP the
 * image as displayed (the displayed top of a unit texture sits at high
 * v); the DDS/TGA decoders emit display order (top row first), which
 * put every model's skin on upside down (slice-7 step-0 finding: tank
 * decks sampled the running-gear strip of the atlas while the treads
 * wore the deck panels). The A/B proof is in the slice-7 README
 * section: with rows flipped, decks, treads and road wheels land on
 * their authored regions on AVCrusader and UVScorpion alike. The flip
 * lives HERE, at the W3D boundary, because the shared DDS/TGA decoders
 * also feed the stage-2 map pipeline, whose convention is pinned by
 * the game's own map previews and must not change.
 */
class TextureLibrary(private val archive: BigSource) {
    private val cache = mutableMapOf<String, RenderTexture?>()

    /** Basename (no directory) of every entry, for diagnostics/coverage. */
    val entryBasenames: Set<String> by lazy {
        archive.entries.map { basename(it.name).lowercase() }.toSet()
    }

    private fun basename(path: String): String =
        path.replace('/', '\\').substringAfterLast('\\')

    private fun keyOf(name: String): String = basename(name).lowercase()

    /**
     * Slice 26: first-match entry indexes, built once per library in
     * archive order. [decode] previously ran up to four linear scans
     * over the whole entry table per texture (each step re-deriving
     * every entry's key), which priced a fresh-library resolve at
     * ~3.6 ms per texture on the desktop JVM — a scene build resolves
     * hundreds. The maps record the FIRST entry per key, so lookups
     * return exactly the entry the scans found: same precedence
     * (exact basename, then stem.dds, then stem.tga, then any entry
     * sharing the stem), same winner.
     */
    private class EntryIndex(val byBasename: Map<String, BigEntry>, val byStem: Map<String, BigEntry>)

    private val entryIndex: EntryIndex by lazy {
        val byBasename = HashMap<String, BigEntry>()
        val byStem = HashMap<String, BigEntry>()
        for (e in archive.entries) {
            val key = keyOf(e.name)
            byBasename.putIfAbsent(key, e)
            byStem.putIfAbsent(key.substringBeforeLast('.'), e)
        }
        EntryIndex(byBasename, byStem)
    }

    /** Reverse the row order (display order -> W3D UV order; see the class doc). */
    private fun flipRows(argb: IntArray, width: Int, height: Int): IntArray {
        val out = IntArray(argb.size)
        for (y in 0 until height) {
            val srcRow = (height - 1 - y) * width
            val dstRow = y * width
            for (x in 0 until width) out[dstRow + x] = argb[srcRow + x]
        }
        return out
    }

    fun resolve(textureName: String): RenderTexture? {
        val key = keyOf(textureName)
        if (cache.containsKey(key)) return cache[key]
        val decoded = decode(key)
        cache[key] = decoded
        return decoded
    }

    /**
     * The archive entry [decode] selects for [key] — the single
     * selection source both the decoder and diagnostics use, so a
     * reported resolution can never drift from the real path.
     * Archive lookup keys are full paths; match on the basename with a
     * preference order: exact name, then .dds, then .tga, then any
     * entry whose stem matches. (Slice 26: served from the first-match
     * index — the same entries the four linear scans used to find.)
     */
    private fun selectEntry(key: String): BigEntry? {
        val stem = key.substringBeforeLast('.', key)
        val index = entryIndex
        return index.byBasename[key]
            ?: index.byBasename["$stem.dds"]
            ?: index.byBasename["$stem.tga"]
            ?: index.byStem[stem]
    }

    /**
     * Slice 30 diagnostic: the archive entry name [resolve] would
     * decode for [textureName] in this library, or null when the name
     * resolves nowhere here. Read-only; shares [selectEntry] with the
     * decoder, so the answer IS the decoder's answer.
     */
    fun resolveEntryName(textureName: String): String? =
        selectEntry(keyOf(textureName))?.name

    private fun decode(key: String): RenderTexture? {
        val entry = selectEntry(key) ?: return null
        val entryName = entry.name
        val bytes = archive.extract(entryName) ?: return null
        return try {
            if (entryName.lowercase().endsWith(".tga")) {
                val img = TgaImage.parse(bytes)
                RenderTexture(img.width, img.height, flipRows(img.argb, img.width, img.height))
            } else {
                val img = DdsImage.decode(bytes)
                RenderTexture(img.width, img.height, flipRows(img.argb, img.width, img.height))
            }
        } catch (e: FormatException) {
            null
        }
    }
}
