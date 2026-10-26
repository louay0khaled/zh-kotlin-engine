package zhe.gui

/**
 * Stage-4 slice 23: the game's own image chain for GUI art, made
 * reusable (slice 22 proved the chain inline in GuiCensusProbe):
 *
 *   .wnd IMAGE name
 *     -> MappedImage definition in Data\INI\MappedImages\*.INI
 *        (base Ini.big layered UNDER ZH INIZH — later layers win,
 *        the retail INI layering rule)
 *     -> texture file (Art\Textures\*) in the layered texture
 *        archives (WindowZH, TexturesZH, Textures, W3DZH)
 *
 * A MappedImage is a SUB-RECTANGLE of a texture atlas: the definition
 * carries the texture file, its full pixel size, and the inclusive
 * Coords (Left/Top/Right/Bottom) the image occupies inside it.
 * Rendering crops that rect — never the whole texture.
 *
 * Names with no MappedImage definition can still resolve DIRECTLY
 * when a texture file's stem equals the image name (one retail case:
 * MarketingScreen). Names that resolve neither way stay unresolved
 * and the caller falls back to the draw layer's COLOR/BORDERCOLOR —
 * exactly what the .wnd format itself does with `NoImage`. No name is
 * ever force-resolved to a different picture.
 */

/** One MappedImage definition: a named sub-rect of a texture file. */
data class MappedImageDef(
    val name: String,
    val texture: String,
    val textureWidth: Int,
    val textureHeight: Int,
    /** Inclusive corners inside the texture; null when the INI omits Coords. */
    val coords: GuiRect?
)

/** The layered MappedImage definitions from a set of INI texts. */
class MappedImages {
    private val byName = LinkedHashMap<String, MappedImageDef>()

    val size: Int get() = byName.size

    fun lookup(name: String): MappedImageDef? = byName[name.lowercase()]

    /**
     * Parse one MappedImages INI text into the layer stack. Blocks
     * are `MappedImage <name>` … `End`; within a block the `Texture =`,
     * `TextureWidth =`, `TextureHeight =` and `Coords = Left:.. Top:..
     * Right:.. Bottom:..` lines are read, everything else ignored.
     * A later call (a higher INI layer) overrides same-named entries.
     */
    fun loadLayer(iniText: String) {
        var currentName: String? = null
        var texture: String? = null
        var texW = 0
        var texH = 0
        var coords: GuiRect? = null
        fun flush() {
            val n = currentName
            val t = texture
            if (n != null && t != null) {
                byName[n.lowercase()] = MappedImageDef(n, t, texW, texH, coords)
            }
            currentName = null; texture = null; texW = 0; texH = 0; coords = null
        }
        for (raw in iniText.split('\n')) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith(";")) continue
            when {
                line.startsWith("MappedImage ", ignoreCase = true) -> {
                    flush()
                    currentName = line.split(Regex("\\s+")).getOrNull(1)
                }
                line.equals("End", ignoreCase = true) -> flush()
                currentName != null && line.startsWith("Texture =", ignoreCase = true) ->
                    texture = line.substringAfter('=').trim().ifEmpty { null }
                currentName != null && line.startsWith("TextureWidth =", ignoreCase = true) ->
                    texW = line.substringAfter('=').trim().toIntOrNull() ?: 0
                currentName != null && line.startsWith("TextureHeight =", ignoreCase = true) ->
                    texH = line.substringAfter('=').trim().toIntOrNull() ?: 0
                currentName != null && line.startsWith("Coords =", ignoreCase = true) ->
                    coords = parseCoords(line.substringAfter('='))
            }
        }
        flush()
    }

    private fun parseCoords(v: String): GuiRect? {
        fun field(name: String): Int? =
            Regex("""$name:\s*(-?\d+)""").find(v)?.groupValues?.get(1)?.toIntOrNull()
        val l = field("Left") ?: return null
        val t = field("Top") ?: return null
        val r = field("Right") ?: return null
        val b = field("Bottom") ?: return null
        // Coords are INCLUSIVE corners in the retail files: a 32x32
        // image reads Left:0 Top:0 Right:31 Bottom:31. GuiRect keeps
        // the file's own convention (right/bottom = last pixel), and
        // width = right - left + 1 for these atlas rects; window
        // SCREENRECTs are exclusive-corner and unaffected by this.
        return GuiRect(l, t, r, b)
    }
}

/** How a .wnd image name resolved through the chain. */
enum class GuiImageStatus {
    /** MappedImage definition found and its texture file exists. */
    RESOLVED_MAPPED,

    /** No definition, but a texture file stem matches the image name. */
    RESOLVED_DIRECT,

    /** Definition found, but its texture file is in no known archive. */
    MAPPED_NO_TEXTURE,

    /** Neither a definition nor a matching texture file. */
    UNRESOLVED
}

/** The outcome of resolving one .wnd image name. */
data class GuiImageResolution(
    val imageName: String,
    val status: GuiImageStatus,
    /** Full archive entry path of the texture file, when resolved. */
    val textureEntry: String?,
    /** Texture file name from the MappedImage definition, when any. */
    val mappedTexture: String?,
    /** Atlas sub-rect (inclusive corners), for RESOLVED_MAPPED. */
    val coords: GuiRect?,
    val textureWidth: Int,
    val textureHeight: Int
) {
    val resolved: Boolean
        get() = status == GuiImageStatus.RESOLVED_MAPPED || status == GuiImageStatus.RESOLVED_DIRECT
}

/**
 * Resolves .wnd image names against a texture index. The index maps
 * lowercase texture BASENAME (with extension) to the full archive
 * entry name; it is built by the caller from whatever layered
 * archives it has (BigSource.entries), keeping this class free of any
 * storage or Android dependency.
 */
class GuiImageResolver(
    private val mapped: MappedImages,
    private val textureIndex: Map<String, String>
) {
    /** Lowercase stem -> entry, for the direct-texture rule. */
    private val stems: Map<String, String> = run {
        val out = LinkedHashMap<String, String>()
        for ((base, entry) in textureIndex) {
            out.putIfAbsent(base.substringBeforeLast('.', base), entry)
        }
        out
    }

    fun resolve(imageName: String): GuiImageResolution {
        val def = mapped.lookup(imageName)
        if (def != null) {
            val base = def.texture.replace('\\', '/').substringAfterLast('/').lowercase()
            val entry = textureIndex[base]
            return if (entry != null) {
                GuiImageResolution(
                    imageName, GuiImageStatus.RESOLVED_MAPPED, entry,
                    def.texture, def.coords, def.textureWidth, def.textureHeight
                )
            } else {
                GuiImageResolution(
                    imageName, GuiImageStatus.MAPPED_NO_TEXTURE, null,
                    def.texture, def.coords, def.textureWidth, def.textureHeight
                )
            }
        }
        val direct = stems[imageName.lowercase()]
        return if (direct != null) {
            GuiImageResolution(imageName, GuiImageStatus.RESOLVED_DIRECT, direct, null, null, 0, 0)
        } else {
            GuiImageResolution(imageName, GuiImageStatus.UNRESOLVED, null, null, null, 0, 0)
        }
    }
}
