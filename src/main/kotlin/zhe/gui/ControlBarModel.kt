package zhe.gui

/**
 * Parity slice (Track B): a render-ready model of the ORIGINAL
 * in-match control bar, built from the game's own definition files —
 * `Window\ControlBar.wnd` (the bar's window tree: 98 windows in the
 * retail file) skinned by a [ControlBarScheme] — never from an
 * invented HUD layout.
 *
 * The flattened control list reuses the slice-23 menu model
 * ([GuiMenuModel]): same SCREENRECT absolutes, same draw-layer and
 * image-chain rules, because the bar is authored in the same .wnd
 * format against the same 800×600 design surface. What this class
 * adds is the bar's own structure, named the way the file names it:
 *
 *  - [commandSlots]: ButtonCommand01..14 — the 14 slots a selected
 *    object's [CommandBarPage] lands on, in slot order;
 *  - [queueSlots]: ButtonQueue01..09 of the ProductionQueueWindow;
 *  - the named sub-windows a renderer needs: CommandWindow (the
 *    button grid's parent), CameoWindow (the selected unit's
 *    portrait), WinUnitSelected, LeftHUD / RightHUD, MoneyDisplay,
 *    PowerWindow, UnderConstructionWindow, and the scheme-skinned
 *    fixed buttons (ButtonOptions, ButtonIdleWorker,
 *    ButtonPlaceBeacon, ButtonGeneral, ButtonSmall/Medium/Large —
 *    the min/max toggles).
 *
 * A window the retail file does not contain stays absent here; the
 * model never substitutes a look-alike.
 */
class ControlBarModel private constructor(
    val menu: GuiMenuModel,
    /** The scheme skinning this bar, when one was supplied. */
    val scheme: ControlBarScheme?
) {
    val sourceName: String get() = menu.sourceName
    val designWidth: Int get() = menu.designWidth
    val designHeight: Int get() = menu.designHeight
    val controls: List<MenuControl> get() = menu.controls
    val imagesResolved: Int get() = menu.imagesResolved
    val imagesTotal: Int get() = menu.imagesTotal

    fun control(controlName: String): MenuControl? = menu.control(controlName)

    /** The 14 command-button slots (ButtonCommand01..14), ascending; a slot the file omits is absent. */
    val commandSlots: List<MenuControl> = slotControls("ButtonCommand", COMMAND_SLOT_COUNT)

    /** The 9 production-queue slots (ButtonQueue01..09), ascending. */
    val queueSlots: List<MenuControl> = slotControls("ButtonQueue", QUEUE_SLOT_COUNT)

    /** The grid parent the command buttons live under ("CommandWindow"), or null. */
    val commandWindow: MenuControl? get() = control("CommandWindow")

    /** The selected-unit portrait window ("CameoWindow"), or null. */
    val cameoWindow: MenuControl? get() = control("CameoWindow")

    /** The rect a [CommandBarPage] button at [slot] (1..14) is drawn into, or null. */
    fun slotRect(slot: Int): GuiRect? =
        commandSlots.getOrNull(slot - 1)?.rect

    private fun slotControls(prefix: String, count: Int): List<MenuControl> =
        (1..count).mapNotNull { i -> control(prefix + i.toString().padStart(2, '0')) }

    companion object {
        /** Command buttons the retail bar carries (ButtonCommand01..14). */
        const val COMMAND_SLOT_COUNT = 14

        /** Production-queue buttons the retail bar carries (ButtonQueue01..09). */
        const val QUEUE_SLOT_COUNT = 9

        /**
         * Build from a parsed ControlBar.wnd [file]; [strings] and
         * [images] drive label/icon resolution exactly as in the
         * menu model, [scheme] is the faction skin (optional at the
         * model level — geometry comes from the .wnd either way).
         */
        fun build(
            file: GuiFile,
            sourceName: String,
            strings: GuiStringTable? = null,
            images: GuiImageResolver? = null,
            scheme: ControlBarScheme? = null
        ): ControlBarModel = ControlBarModel(
            GuiMenuModel.build(file, sourceName, strings, images),
            scheme
        )
    }
}
