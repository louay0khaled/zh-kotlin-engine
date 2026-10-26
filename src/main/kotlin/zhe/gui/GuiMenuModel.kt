package zhe.gui

/**
 * Stage-4 slice 23: a render-ready model of one original menu screen,
 * built from a parsed .wnd tree ([GuiFile]), the game's string table
 * ([GuiStringTable]) and the game's image chain ([GuiImageResolver]).
 *
 * Coordinates: SCREENRECT in the retail files is ALREADY absolute in
 * the file's creation-resolution space — it is not parent-relative.
 * Evidence from the corpus: MainMenu's EarthMap4 child carries the
 * exact rect of its MapBorder4 parent (532,108–756,320); read as
 * parent-relative it would land at 1064,216–1512,640, off the 800×600
 * design surface entirely. The model therefore keeps the authored
 * rect as the absolute rect (accumulating parent offsets, the rule
 * for some other GUI formats, is measurably wrong for this one).
 *
 * Draw layers: each control contributes its ENABLED / DISABLED /
 * HILITE layer lists verbatim from the *DRAWDATA fields (the plain
 * state fields; sub-part variants like COMBOBOXEDITBOX* belong to the
 * composite parts of a control whose closed body the plain fields
 * draw). A layer whose image is `NoImage` or does not resolve carries
 * only its COLOR/BORDERCOLOR — the format's own fallback, never a
 * substitute picture.
 */

/** One drawable layer of a control state: an optional resolved texture plus its tints. */
data class MenuLayer(
    /** The .wnd IMAGE name as authored ("NoImage" sentinel included). */
    val imageName: String,
    val color: GuiColor,
    val borderColor: GuiColor,
    /** The chain resolution for [imageName]; null when no resolver was supplied. */
    val resolution: GuiImageResolution?
) {
    /** True when this layer has a texture to draw (else: color/border only). */
    val hasTexture: Boolean get() = resolution?.resolved == true
}

/** One control of a menu screen, flattened in paint order (parents before children). */
data class MenuControl(
    val name: String,
    val controlName: String,
    val parentControlName: String?,
    val type: GuiWindowType,
    /** Absolute rect in design space (the authored SCREENRECT — see class doc). */
    val rect: GuiRect?,
    val depth: Int,
    /** STATUS carries HIDDEN: the game starts this window invisible. */
    val hidden: Boolean,
    /** STATUS carries ENABLED. */
    val enabled: Boolean,
    /** STATUS carries NOINPUT: purely decorative, never a tap target. */
    val noInput: Boolean,
    /** TEXT key as authored, or null. */
    val textKey: String?,
    /** Display label: string table value, else the key-tail rule ([GuiLabels]). */
    val text: String,
    val fontSize: Int,
    val fontBold: Boolean,
    /** TEXTCOLOR ENABLED color, or null when the field omits it. */
    val textColor: GuiColor?,
    /** TEXTCOLOR ENABLEDBORDER color, or null. */
    val textBorderColor: GuiColor?,
    val layersEnabled: List<MenuLayer>,
    val layersDisabled: List<MenuLayer>,
    val layersHilite: List<MenuLayer>
) {
    /** Control classes that accept input in the original GUI. */
    val isInteractiveType: Boolean
        get() = type == GuiWindowType.PUSHBUTTON || type == GuiWindowType.COMBOBOX ||
            type == GuiWindowType.CHECKBOX || type == GuiWindowType.ENTRYFIELD ||
            type == GuiWindowType.RADIOBUTTON || type == GuiWindowType.HORZSLIDER ||
            type == GuiWindowType.VERTSLIDER || type == GuiWindowType.SCROLLLISTBOX
}

/** One menu screen: the flattened controls plus image-resolution statistics. */
class GuiMenuModel private constructor(
    val sourceName: String,
    val designWidth: Int,
    val designHeight: Int,
    val controls: List<MenuControl>,
    /** Distinct image refs (NoImage excluded) that resolved / total, across all states. */
    val imagesResolved: Int,
    val imagesTotal: Int
) {
    fun control(controlName: String): MenuControl? =
        controls.firstOrNull { it.controlName == controlName }

    /** Direct children of the named control ("" or null = the root's children). */
    fun childrenOf(controlName: String?): List<MenuControl> =
        controls.filter { it.parentControlName == controlName }

    companion object {
        private val TEXT_COLOR_PART = Regex("""(ENABLED|ENABLEDBORDER|DISABLED|DISABLEDBORDER|HILITE|HILITEBORDER):\s*(\d+)\s+(\d+)\s+(\d+)\s+(\d+)""")

        fun build(
            file: GuiFile,
            sourceName: String,
            strings: GuiStringTable?,
            images: GuiImageResolver?
        ): GuiMenuModel {
            val resolutions = HashMap<String, GuiImageResolution>()
            fun resolve(imageName: String): GuiImageResolution? {
                if (images == null || imageName == "NoImage") return null
                return resolutions.getOrPut(imageName) { images.resolve(imageName) }
            }
            fun layers(win: GuiWindow, field: String): List<MenuLayer> {
                val dd = win.drawData[field] ?: return emptyList()
                return dd.images.map { img ->
                    MenuLayer(img.image, img.color, img.borderColor, resolve(img.image))
                }
            }
            fun textColors(win: GuiWindow): Map<String, GuiColor> {
                val raw = win.fields["TEXTCOLOR"] ?: return emptyMap()
                val out = HashMap<String, GuiColor>()
                for (m in TEXT_COLOR_PART.findAll(raw)) {
                    val g = m.groupValues
                    out[g[1]] = GuiColor(g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toInt())
                }
                return out
            }
            val controls = file.walk().map { win ->
                val colors = textColors(win)
                MenuControl(
                    name = win.name,
                    controlName = win.controlName,
                    parentControlName = win.parent?.controlName,
                    type = win.type,
                    rect = win.rect,
                    depth = win.depth,
                    hidden = "HIDDEN" in win.status,
                    enabled = "ENABLED" in win.status,
                    noInput = "NOINPUT" in win.status,
                    textKey = win.text,
                    text = GuiLabels.resolve(win.text, strings),
                    fontSize = win.fontSize,
                    fontBold = win.fontBold,
                    textColor = colors["ENABLED"],
                    textBorderColor = colors["ENABLEDBORDER"],
                    layersEnabled = layers(win, "ENABLEDDRAWDATA"),
                    layersDisabled = layers(win, "DISABLEDDRAWDATA"),
                    layersHilite = layers(win, "HILITEDRAWDATA")
                )
            }
            var total = 0
            var resolved = 0
            for ((name, res) in resolutions) {
                if (name == "NoImage") continue
                total++
                if (res.resolved) resolved++
            }
            val root = file.root
            return GuiMenuModel(
                sourceName = sourceName,
                designWidth = if (root.creationWidth > 0) root.creationWidth else 800,
                designHeight = if (root.creationHeight > 0) root.creationHeight else 600,
                controls = controls,
                imagesResolved = resolved,
                imagesTotal = total
            )
        }
    }
}
