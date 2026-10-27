package zhe.gui

import zhe.ini.IniDocument

/**
 * Parity slice (Track B): the original control bar's SCHEME data —
 * `Data\INI\ControlBarScheme.ini` (ZH layer; a one-scheme Default
 * file sits under it). A scheme is the per-faction skin of the
 * in-match bar: the design resolution it was authored at, the side
 * it belongs to, the button/frame image names for every fixed bar
 * element (options / idle-worker / beacon / general / min-max /
 * under-attack buttons, queue button, exp-bar foreground, power
 * purchase window), the named screen regions (UL/LR corner pairs),
 * border colors per button class, and the decorative ImagePart /
 * AnimatingPart layers.
 *
 * The retail file documents its own format in its header comments;
 * the fields are written in the INI parser's equals-less UI dialect
 * (`ScreenCreationRes X:800 Y:600`), which [zhe.ini.IniParser]
 * already reads (proven by the stage-1 fixture test). This class is
 * a typed view over that parse: every raw field is preserved in
 * [fields], so a scheme value this model does not name is never
 * lost, and a mod-authored scheme degrades field-by-field.
 *
 * Census (ZH file, measured by ControlBarProbe): 14 schemes —
 * America / GLA / China + Observer + the 10 challenge generals;
 * the Default file carries 1 more (the base Generals scheme the ZH
 * file layers over).
 */

/** An (x, y) point as written in scheme fields (`X:646 Y:432`). */
data class SchemePoint(val x: Int, val y: Int)

/** One decorative image layer of a scheme (`ImagePart` block). */
data class SchemeImagePart(
    val position: SchemePoint?,
    val size: SchemePoint?,
    val imageName: String?,
    /** Draw depth 0..5 as authored (0 = on top); -1 when absent. */
    val layer: Int
)

/** One `AnimatingPart`: an image part that slides to [finalPos] over [durationMs], looping. */
data class SchemeAnimatingPart(
    val part: SchemeImagePart,
    val animation: String?,
    val finalPos: SchemePoint?,
    val durationMs: Int
)

/** One ControlBarScheme block, typed. */
class ControlBarScheme internal constructor(
    val name: String,
    /** Every raw field of the block (lowercased keys, first values), ImagePart children excluded. */
    val fields: Map<String, String>,
    val imageParts: List<SchemeImagePart>,
    val animatingParts: List<SchemeAnimatingPart>
) {
    /** The faction/side this scheme skins (`Side America`); "Observer" for the observer scheme. */
    val side: String? get() = fields["side"]

    /** Authoring resolution (`ScreenCreationRes X:800 Y:600`). */
    val screenCreationRes: SchemePoint? get() = point(fields["screencreationres"])

    /** MappedImage name drawn on empty production-queue buttons. */
    val queueButtonImage: String? get() = fields["queuebuttonimage"]

    /** MappedImage name of the right-HUD logo. */
    val rightHudImage: String? get() = fields["righthudimage"]

    /** MappedImage name of the experience-bar foreground strip. */
    val expBarForegroundImage: String? get() = fields["expbarforegroundimage"]

    /** MappedImage name of the generals-powers purchase window art. */
    val powerPurchaseImage: String? get() = fields["powerpurchaseimage"]

    /** MappedImage name of the empty command-button frame. */
    val commandMarkerImage: String? get() = fields["commandmarkerimage"]

    /** MappedImage name of the rank-up arrow. */
    val genArrow: String? get() = fields["genarrow"]

    /** Any named image field of the scheme (e.g. "OptionsButtonEnable"), or null. */
    fun imageField(fieldName: String): String? = fields[fieldName.lowercase()]

    /** RGBA colors among the fields (values written `R:.. G:.. B:.. A:..`), keyed by field name. */
    val colors: Map<String, GuiColor> = run {
        val out = LinkedHashMap<String, GuiColor>()
        for ((k, v) in fields) parseColor(v)?.let { out[k] = it }
        out
    }

    /**
     * Named screen regions from the `<Name>UL` / `<Name>LR` field
     * pairs (MinMax, General, UAttack, Options, Worker, Chat,
     * Beacon, PowerBar, Money), as absolute design-space rects.
     * A pair with only one corner present is skipped.
     */
    val regions: Map<String, GuiRect> = run {
        val out = LinkedHashMap<String, GuiRect>()
        for ((k, v) in fields) {
            if (!k.endsWith("ul")) continue
            val base = k.dropLast(2)
            val lr = fields[base + "lr"] ?: continue
            val ul = point(v) ?: continue
            val lrp = point(lr) ?: continue
            out[base] = GuiRect(ul.x, ul.y, lrp.x, lrp.y)
        }
        out
    }

    /** One named region rect (case-insensitive base name, e.g. "PowerBar"). */
    fun region(baseName: String): GuiRect? = regions[baseName.lowercase()]

    companion object {
        private val POINT_PART = Regex("""([XY]):\s*(-?\d+)""")
        private val COLOR_PART = Regex("""([RGBA]):\s*(-?\d+)""")

        internal fun point(v: String?): SchemePoint? {
            if (v == null) return null
            var x: Int? = null
            var y: Int? = null
            for (m in POINT_PART.findAll(v)) {
                if (m.groupValues[1] == "X") x = m.groupValues[2].toInt()
                else y = m.groupValues[2].toInt()
            }
            val px = x ?: return null
            val py = y ?: return null
            return SchemePoint(px, py)
        }

        internal fun parseColor(v: String): GuiColor? {
            var r: Int? = null
            var g: Int? = null
            var b: Int? = null
            var a: Int? = null
            for (m in COLOR_PART.findAll(v)) {
                val n = m.groupValues[2].toInt()
                when (m.groupValues[1]) {
                    "R" -> r = n; "G" -> g = n; "B" -> b = n; "A" -> a = n
                }
            }
            val pr = r ?: return null
            val pg = g ?: return null
            val pb = b ?: return null
            return GuiColor(pr, pg, pb, a ?: 255)
        }
    }
}

/** The layered ControlBarScheme documents (Default under ZH, as the game layers them). */
class ControlBarSchemes private constructor(
    private val byName: Map<String, ControlBarScheme>
) {
    val size: Int get() = byName.size

    fun scheme(name: String): ControlBarScheme? = byName[name.lowercase()]

    /** The scheme skinned for a side label (e.g. "America"); the first match in file order. */
    fun forSide(side: String): ControlBarScheme? =
        byName.values.firstOrNull { it.side.equals(side, ignoreCase = true) }

    fun all(): List<ControlBarScheme> = byName.values.toList()

    companion object {
        /**
         * Build from parsed INI documents in layer order: a later
         * document's same-named scheme replaces the earlier one
         * wholesale (the retail INI layering rule for this family —
         * schemes are complete skins, not partial overrides).
         */
        fun fromDocuments(docs: List<IniDocument>): ControlBarSchemes {
            val out = LinkedHashMap<String, ControlBarScheme>()
            for (doc in docs) {
                for (block in doc.blocks("ControlBarScheme")) {
                    val name = block.name ?: continue
                    val fields = LinkedHashMap<String, String>()
                    for ((k, values) in block.fields) {
                        values.firstOrNull()?.let { fields[k] = it }
                    }
                    val parts = block.children("ImagePart").map { imagePart(it.fields) }
                    val anims = block.children("AnimatingPart").map { ab ->
                        val inner = ab.child("ImagePart")
                        SchemeAnimatingPart(
                            part = imagePart(inner?.fields ?: emptyMap()),
                            animation = ab.field("animation")?.trim(),
                            finalPos = ControlBarScheme.point(ab.field("finalpos")),
                            durationMs = ab.field("duration")?.trim()?.toIntOrNull() ?: 0
                        )
                    }
                    out[name.lowercase()] = ControlBarScheme(name, fields, parts, anims)
                }
            }
            return ControlBarSchemes(out)
        }

        private fun imagePart(fields: Map<String, List<String>>): SchemeImagePart {
            fun f(k: String): String? = fields[k]?.firstOrNull()
            return SchemeImagePart(
                position = ControlBarScheme.point(f("position")),
                size = ControlBarScheme.point(f("size")),
                imageName = f("imagename")?.trim(),
                layer = f("layer")?.trim()?.toIntOrNull() ?: -1
            )
        }
    }
}
