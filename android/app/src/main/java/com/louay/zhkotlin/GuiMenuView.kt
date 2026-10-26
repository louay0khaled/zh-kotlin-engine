package com.louay.zhkotlin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import zhe.dds.DdsImage
import zhe.gui.GuiColor
import zhe.gui.GuiMenuModel
import zhe.gui.MenuControl
import zhe.gui.MenuLayer
import zhe.map.TgaImage

/**
 * Slice 23: renders one original menu screen from its [GuiMenuModel]
 * on a Canvas — the game's own layout, art and labels, scaled from
 * the 800x600 design space to the device screen (letterboxed, aspect
 * preserved). Menus are static 2D; the GL view stays for the match.
 *
 * Fidelity rules, all from the format itself:
 *  - paint order is the .wnd tree order (parents before children);
 *  - HIDDEN windows are not drawn and not tappable;
 *  - a draw layer whose image resolves through the game's chain is
 *    drawn as its texture (cropped to the MappedImage atlas rect);
 *    a layer whose image is `NoImage` or does not resolve contributes
 *    only its COLOR fill / BORDERCOLOR outline — never a substitute
 *    picture;
 *  - wired controls draw their ENABLED layers (HILITE while pressed);
 *    interactive controls with no backing feature draw their
 *    DISABLED layers and swallow taps — present, visibly inert.
 *
 * Main-menu panel flow: the five MapBorder* panels are alternative
 * pages of the one panel slot (identical screen region in the file);
 * exactly one is shown, mirroring the original shell navigation.
 * The difficulty page (MapBorder4) exists in the model but is only
 * reachable from the campaign buttons, which are inert here.
 *
 * All drawing runs under CrashTrap: a decode failure is recorded
 * non-fatally and that texture degrades to its color layers.
 */
class GuiMenuView(context: Context, private val assets: GuiMenuAssets) : View(context) {

    enum class Screen { MAIN, SKIRMISH }

    var screen: Screen = Screen.MAIN
        private set

    /** The visible MapBorder* panel root on the MAIN screen. */
    var mainPanel: String = PANEL_MAIN
        private set

    /** Control names the activity has wired on the current screen. */
    var liveControls: Set<String> = emptySet()

    /** Dynamic labels (faction picks, chosen map) by control name. */
    var textOverrides: Map<String, String> = emptyMap()

    /** Fired on tap-up of a live control. */
    var onControlTap: ((MenuControl) -> Unit)? = null

    private var pressed: MenuControl? = null

    private val bitmapCache = HashMap<String, Bitmap?>()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    private val model: GuiMenuModel
        get() = if (screen == Screen.MAIN) assets.mainMenu else assets.skirmishMenu

    fun showScreen(s: Screen) {
        screen = s
        pressed = null
        invalidate()
    }

    fun showPanel(panelRoot: String) {
        mainPanel = panelRoot
        pressed = null
        invalidate()
    }

    // ------------------------------------------------------------ geometry

    private var scale = 1f
    private var offX = 0f
    private var offY = 0f

    private fun computeTransform(w: Int, h: Int) {
        val m = model
        scale = minOf(w.toFloat() / m.designWidth, h.toFloat() / m.designHeight)
        offX = (w - m.designWidth * scale) / 2f
        offY = (h - m.designHeight * scale) / 2f
    }

    private fun dstRect(c: MenuControl): RectF? {
        val r = c.rect ?: return null
        return RectF(
            offX + r.left * scale, offY + r.top * scale,
            offX + r.right * scale, offY + r.bottom * scale
        )
    }

    // ------------------------------------------------------------ visibility

    private fun panelRootOf(c: MenuControl, byName: Map<String, MenuControl>): String? {
        var cur: MenuControl? = c
        val seen = HashSet<String>()
        while (cur != null) {
            if (cur.controlName in PANEL_ROOTS) return cur.controlName
            if (!seen.add(cur.controlName)) return null
            val parentName = cur.parentControlName ?: return null
            cur = byName[parentName]
        }
        return null
    }

    private fun visibleControls(): List<MenuControl> {
        val m = model
        val byName = HashMap<String, MenuControl>()
        for (c in m.controls) {
            if (c.controlName.isNotEmpty()) byName.putIfAbsent(c.controlName, c)
        }
        return m.controls.filter { c ->
            if (c.hidden) return@filter false
            if (screen == Screen.SKIRMISH) return@filter true
            val panel = panelRootOf(c, byName)
            panel == null || panel == mainPanel
        }
    }

    // ------------------------------------------------------------ drawing

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        try {
            computeTransform(width, height)
            canvas.drawColor(Color.BLACK)
            for (c in visibleControls()) {
                drawControl(canvas, c)
            }
        } catch (e: Exception) {
            CrashTrap.recordNonFatal(e, "gui menu draw")
            canvas.drawColor(Color.BLACK)
        }
    }

    private fun stateLayers(c: MenuControl): List<MenuLayer> = when {
        pressed === c && c.layersHilite.isNotEmpty() -> c.layersHilite
        c.isInteractiveType && !c.noInput && c.controlName !in liveControls &&
            c.layersDisabled.isNotEmpty() -> c.layersDisabled
        else -> c.layersEnabled
    }

    private fun drawControl(canvas: Canvas, c: MenuControl) {
        val dst = dstRect(c) ?: return
        for (layer in stateLayers(c)) {
            drawLayer(canvas, dst, layer)
        }
        val label = textOverrides[c.controlName] ?: c.text
        if (label.isNotEmpty() && c.type != zhe.gui.GuiWindowType.USER) {
            drawLabel(canvas, dst, c, label)
        }
    }

    private fun drawLayer(canvas: Canvas, dst: RectF, layer: MenuLayer) {
        val bmp = if (layer.hasTexture) bitmapFor(layer) else null
        if (bmp != null) {
            if (layer.color.a == 0) return
            bitmapPaint.alpha = layer.color.a
            canvas.drawBitmap(bmp, null, dst, bitmapPaint)
            return
        }
        // The format's own fallback: COLOR fill, BORDERCOLOR outline.
        if (layer.color.a > 0) {
            fillPaint.color = layer.color.toAndroid()
            canvas.drawRect(dst, fillPaint)
        }
        val bc = layer.borderColor
        if (bc.a > 0 && bc != layer.color) {
            borderPaint.color = bc.toAndroid()
            borderPaint.strokeWidth = maxOf(1f, scale)
            canvas.drawRect(dst, borderPaint)
        }
    }

    private fun drawLabel(canvas: Canvas, dst: RectF, c: MenuControl, label: String) {
        val inert = c.isInteractiveType && !c.noInput && c.controlName !in liveControls
        val base = c.textColor
        textPaint.color = when {
            base != null -> base.toAndroid()
            else -> Color.WHITE
        }
        if (inert) textPaint.alpha = 150
        textPaint.textSize = (if (c.fontSize > 0) c.fontSize else 14) * scale
        textPaint.isFakeBoldText = c.fontBold
        val entryField = c.type == zhe.gui.GuiWindowType.ENTRYFIELD
        val cx = if (entryField) dst.left + 8f * scale else dst.centerX()
        if (entryField) textPaint.textAlign = Paint.Align.LEFT else textPaint.textAlign = Paint.Align.CENTER
        val fm = textPaint.fontMetrics
        val cy = dst.centerY() - (fm.ascent + fm.descent) / 2f
        // The game's labels sit on a dark border: draw the border color
        // as a shadow pass first (TEXTCOLOR *BORDER), as the original does.
        val border = c.textBorderColor
        if (border != null && border.a > 0) {
            val main = textPaint.color
            textPaint.color = border.toAndroid()
            if (inert) textPaint.alpha = 150
            canvas.drawText(label, cx + scale, cy + scale, textPaint)
            textPaint.color = main
        }
        canvas.drawText(label, cx, cy, textPaint)
        textPaint.alpha = 255
    }

    // ------------------------------------------------------------ textures

    private fun bitmapFor(layer: MenuLayer): Bitmap? {
        val res = layer.resolution ?: return null
        val entry = res.textureEntry ?: return null
        val key = entry + "|" + (res.coords?.toString() ?: "full")
        if (bitmapCache.containsKey(key)) return bitmapCache[key]
        val bmp = try {
            decodeAndCrop(entry, layer)
        } catch (e: Exception) {
            CrashTrap.recordNonFatal(e, "gui texture decode $entry")
            null
        }
        if (bitmapCache.size > 128) bitmapCache.clear()
        bitmapCache[key] = bmp
        return bmp
    }

    private fun decodeAndCrop(entry: String, layer: MenuLayer): Bitmap? {
        val bytes = assets.textureBytes(entry) ?: return null
        val lower = entry.lowercase()
        val (w, h, argb) = when {
            lower.endsWith(".dds") -> DdsImage.decode(bytes).let { Triple(it.width, it.height, it.argb) }
            lower.endsWith(".tga") -> TgaImage.parse(bytes).let { Triple(it.width, it.height, it.argb) }
            else -> return null
        }
        val full = Bitmap.createBitmap(argb, 0, w, w, h, Bitmap.Config.ARGB_8888)
        val res = layer.resolution ?: return full
        val coords = res.coords ?: return full
        // MappedImage Coords are INCLUSIVE corners: width = right-left+1.
        val cw = coords.right - coords.left + 1
        val ch = coords.bottom - coords.top + 1
        if (cw <= 0 || ch <= 0) return full
        if (coords.left == 0 && coords.top == 0 && cw == w && ch == h) return full
        val x = coords.left.coerceIn(0, w - 1)
        val y = coords.top.coerceIn(0, h - 1)
        val cwid = cw.coerceAtMost(w - x)
        val chgt = ch.coerceAtMost(h - y)
        if (cwid <= 0 || chgt <= 0) return full
        return Bitmap.createBitmap(full, x, y, cwid, chgt)
    }

    // ------------------------------------------------------------ touch

    override fun onTouchEvent(event: MotionEvent): Boolean {
        try {
            val m = model
            val dx = (event.x - offX) / scale
            val dy = (event.y - offY) / scale
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pressed = hitTest(dx, dy)
                    if (pressed != null) invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val hit = hitTest(dx, dy)
                    val p = pressed
                    pressed = null
                    invalidate()
                    if (p != null && hit === p && p.controlName in liveControls) {
                        onControlTap?.invoke(p)
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    pressed = null
                    invalidate()
                    return true
                }
            }
        } catch (e: Exception) {
            CrashTrap.recordNonFatal(e, "gui menu touch")
        }
        return true
    }

    /** Topmost (last-painted) visible interactive control under the point, or null. */
    private fun hitTest(dx: Float, dy: Float): MenuControl? {
        val visible = visibleControls()
        for (i in visible.indices.reversed()) {
            val c = visible[i]
            if (!c.isInteractiveType || c.noInput) continue
            val r = c.rect ?: continue
            if (dx >= r.left && dx < r.right && dy >= r.top && dy < r.bottom) return c
        }
        return null
    }

    companion object {
        const val PANEL_MAIN = "MapBorder2"
        const val PANEL_SINGLE = "MapBorder"
        const val PANEL_MULTI = "MapBorder1"
        const val PANEL_REPLAY = "MapBorder3"
        const val PANEL_DIFFICULTY = "MapBorder4"
        private val PANEL_ROOTS = setOf(PANEL_MAIN, PANEL_SINGLE, PANEL_MULTI, PANEL_REPLAY, PANEL_DIFFICULTY)
    }
}

private fun GuiColor.toAndroid(): Int = Color.argb(a, r, g, b)
