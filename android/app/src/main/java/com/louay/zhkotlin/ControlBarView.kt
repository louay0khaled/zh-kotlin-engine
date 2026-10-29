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
import zhe.game.GameSession
import zhe.gui.ControlBarModel
import zhe.gui.GuiImageResolution
import zhe.gui.GuiRect
import zhe.gui.MenuLayer
import zhe.gui.ResolvedCommandButton
import zhe.map.TgaImage

/**
 * Parity integration: the original in-match ControlBar, drawn from
 * the game's own ControlBar.wnd geometry + faction scheme through
 * [ControlBarModel]. The view is a DESIGN-SPACE strip: the bar's
 * windows live at design y 435..600 of the 800x600 surface, mapped
 * onto this view's bounds. It draws the bar's frame art (the .wnd
 * controls' own layers), the selected entity's CommandSet page in
 * the 14 command slots (icons through the MappedImage chain, the
 * game's CSF label text when an icon texture is absent locally),
 * the production queue in the 9 queue slots, and live money/power
 * in the bar's own display windows.
 *
 * The view owns NO game state: the activity feeds it immutable
 * snapshots of what to draw and receives slot taps back. Unsupported
 * buttons are drawn like any other — the model behind the tap
 * answers Unsupported and the activity surfaces it; nothing here
 * fakes an effect.
 */
class ControlBarView(
    context: Context,
    private val assets: ControlBarAssets,
    private val model: ControlBarModel
) : View(context) {

    var onSlotTap: ((Int) -> Unit)? = null
    var onQueueTap: ((Int) -> Unit)? = null

    @Volatile
    private var pageButtons: Map<Int, ResolvedCommandButton> = emptyMap()

    @Volatile
    private var queueEntries: List<GameSession.QueueEntryView> = emptyList()

    @Volatile
    private var moneyText: String = ""

    @Volatile
    private var powerText: String = ""

    @Volatile
    private var primaryText: String = ""

    /** Slice 30 (D3): the primary's Object-block ButtonImage name, when it has one. */
    @Volatile
    private var primaryImageName: String? = null

    /** Slice 30 (D3): per-queue-slot display art, parallel to [queueEntries]. */
    @Volatile
    private var queueArt: List<QueueArt> = emptyList()

    @Volatile
    private var armedSlot: Int = -1

    /** Slice 30 (D3): what a queue slot shows — a CSF label and/or a cameo image. */
    data class QueueArt(
        val label: String,
        val imageName: String? = null,
        val image: GuiImageResolution? = null
    )

    private val bitmapCache = HashMap<String, Bitmap?>()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint()
    private val borderPaint = Paint().apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    fun setData(
        buttons: Map<Int, ResolvedCommandButton>,
        queue: List<GameSession.QueueEntryView>,
        money: String,
        power: String,
        primary: String,
        armed: Int,
        primaryImage: String? = null,
        queueArt: List<QueueArt> = emptyList()
    ) {
        pageButtons = buttons
        queueEntries = queue
        moneyText = money
        powerText = power
        primaryText = primary
        armedSlot = armed
        primaryImageName = primaryImage
        this.queueArt = queueArt
        post { invalidate() }
    }

    /** A short horizontal shake — the bar's answer to an unsupported or refused press. */
    fun shake() {
        post {
            animate().translationX(7f).setDuration(45).withEndAction {
                animate().translationX(-5f).setDuration(45).withEndAction {
                    animate().translationX(0f).setDuration(45).start()
                }.start()
            }.start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * (STRIP_BOTTOM - STRIP_TOP) / 800f).toInt().coerceAtLeast(48)
        setMeasuredDimension(w, h)
    }

    private fun dx(designX: Int): Float = designX * width / 800f
    private fun dy(designY: Int): Float =
        (designY - STRIP_TOP) * height.toFloat() / (STRIP_BOTTOM - STRIP_TOP)

    private fun rectOf(r: GuiRect): RectF =
        RectF(dx(r.left), dy(r.top), dx(r.right), dy(r.bottom))

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        try {
            drawInner(canvas)
        } catch (e: Exception) {
            CrashTrap.recordNonFatal(e, "controlbar draw")
        }
    }

    private fun drawInner(canvas: Canvas) {
        canvas.drawColor(Color.argb(238, 13, 16, 22))
        // Frame art: the bar's non-button controls (windows, HUD
        // frames, the cameo frame), in the model's paint order.
        for (c in model.controls) {
            val r = c.rect ?: continue
            if (r.bottom <= STRIP_TOP || r.top >= STRIP_BOTTOM) continue
            val name = c.controlName
            if (name.startsWith("ButtonCommand") || name.startsWith("ButtonQueue")) continue
            if (c.type == zhe.gui.GuiWindowType.STATICTEXT) continue
            val dst = rectOf(r)
            for (layer in c.layersEnabled) drawLayer(canvas, dst, layer)
            drawSchemeArt(canvas, name, dst)
        }
        // Command slots with the current page's buttons.
        for (slot in 1..ControlBarModel.COMMAND_SLOT_COUNT) {
            val r = model.slotRect(slot) ?: continue
            val dst = rectOf(r)
            val button = pageButtons[slot]
            val slotControl = model.commandSlots.getOrNull(slot - 1)
            if (slotControl != null) {
                for (layer in slotControl.layersEnabled) drawLayer(canvas, dst, layer)
            }
            if (button == null) continue
            val icon = button.image?.let { bitmapFor(it) }
            if (icon != null) {
                val inset = dst.width() * 0.08f
                val iconDst = RectF(
                    dst.left + inset, dst.top + inset,
                    dst.right - inset, dst.bottom - inset
                )
                canvas.drawBitmap(icon, null, iconDst, bitmapPaint)
            } else {
                drawSlotLabel(canvas, dst, button.label)
            }
            if (slot == armedSlot) {
                borderPaint.color = Color.argb(255, 255, 214, 64)
                borderPaint.strokeWidth = maxOf(2f, width / 400f)
                canvas.drawRect(dst, borderPaint)
            }
        }
        // Queue slots: one filled cell per queued item, with the
        // head item's progress as a bottom bar. Slice 30 (D3): the
        // cell shows the item's cameo art when the data resolves it,
        // else its CSF label — never a truncated raw template name
        // (the pre-fix takeLast(9)).
        for ((i, slotControl) in model.queueSlots.withIndex()) {
            val r = slotControl.rect ?: continue
            val dst = rectOf(r)
            for (layer in slotControl.layersEnabled) drawLayer(canvas, dst, layer)
            val entry = queueEntries.getOrNull(i) ?: continue
            val art = queueArt.getOrNull(i)
            val icon = art?.image?.let { bitmapFor(it) }
                ?: art?.imageName?.let { name -> assets.resolutionOf(name)?.let { bitmapFor(it) } }
            if (icon != null) {
                val inset = dst.width() * 0.08f
                val iconDst = RectF(
                    dst.left + inset, dst.top + inset,
                    dst.right - inset, dst.bottom - inset
                )
                canvas.drawBitmap(icon, null, iconDst, bitmapPaint)
            } else if (art != null && art.label.isNotEmpty()) {
                drawSlotLabel(canvas, dst, art.label)
            }
            if (entry.totalTicks > 0) {
                val frac = 1f - entry.remainingTicks.toFloat() / entry.totalTicks.toFloat()
                fillPaint.color = Color.argb(220, 64, 200, 120)
                canvas.drawRect(
                    dst.left, dst.bottom - dst.height() * 0.14f,
                    dst.left + dst.width() * frac.coerceIn(0f, 1f), dst.bottom,
                    fillPaint
                )
            }
        }
        // Cameo window: retail shows the production queue INSTEAD of
        // the cameo when the selected structure is producing, so the
        // cameo draws only when the queue is empty. Slice 30 (D3):
        // the primary's own ButtonImage art when the data resolves
        // it (some cameo atlas pages are absent from the local
        // archives — measured), else its CSF display label fitted
        // into the window — never the raw template name, never
        // clipped mid-word.
        val cameo = model.cameoWindow?.rect
        if (cameo != null && queueEntries.isEmpty() &&
            (primaryText.isNotEmpty() || primaryImageName != null)
        ) {
            val dst = rectOf(cameo)
            val icon = primaryImageName?.let { name ->
                assets.resolutionOf(name)?.let { bitmapFor(it) }
            }
            if (icon != null) {
                canvas.drawBitmap(icon, null, dst, bitmapPaint)
            } else if (primaryText.isNotEmpty()) {
                drawCenteredText(canvas, dst, primaryText, dst.height() * 0.16f)
            }
        }
        // Money + power in the bar's own display windows.
        val moneyRect = model.control("MoneyDisplay")?.rect
        if (moneyRect != null && moneyText.isNotEmpty()) {
            drawCenteredText(canvas, rectOf(moneyRect), moneyText, rectOf(moneyRect).height() * 0.34f)
        }
        val powerRect = model.control("PowerWindow")?.rect
        if (powerRect != null && powerText.isNotEmpty()) {
            drawCenteredText(canvas, rectOf(powerRect), powerText, rectOf(powerRect).height() * 0.22f)
        }
    }

    private fun drawLayer(canvas: Canvas, dst: RectF, layer: MenuLayer) {
        val res = layer.resolution
        val bmp = if (layer.hasTexture && res != null) bitmapFor(res) else null
        if (bmp != null) {
            if (layer.color.a == 0) return
            bitmapPaint.alpha = layer.color.a
            canvas.drawBitmap(bmp, null, dst, bitmapPaint)
            bitmapPaint.alpha = 255
            return
        }
        // Slice 30 (D3): a NoImage layer paints NOTHING in the bar.
        // The ControlBar .wnd's draw-data colors are editor
        // placeholders (opaque red/blue/white per state entry);
        // painting them stacked — the pre-fix behaviour — buried the
        // whole strip under white fills (370 of 882 enabled layers
        // are color-only, the last of them white). Retail draws
        // these windows through the scheme art + command icons,
        // which is what the rest of this view does. (The menu view
        // keeps the format's color fallback: menu windows carry
        // real draw images, so it fires only where authored.)
    }

    /**
     * Slice 30 (D3): the scheme's own art for the bar's named
     * controls — the faction logo in the RightHUD window and the
     * Enable-state images of the options / idle-worker / buddy /
     * beacon / general buttons. All resolve through the same
     * MappedImage chain as everything else; a name the data does
     * not resolve simply draws nothing.
     */
    private fun drawSchemeArt(canvas: Canvas, controlName: String, dst: RectF) {
        val field = SCHEME_ART_FIELDS[controlName] ?: return
        val scheme = model.scheme ?: return
        val imageName = scheme.imageField(field) ?: return
        val res = assets.resolutionOf(imageName) ?: return
        val bmp = bitmapFor(res) ?: return
        canvas.drawBitmap(bmp, null, dst, bitmapPaint)
    }

    private fun drawSlotLabel(canvas: Canvas, dst: RectF, label: String) {
        if (label.isEmpty()) return
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = dst.height() * 0.17f
        val words = label.trim().split(Regex("\\s+"))
        val lines = ArrayList<String>()
        var cur = ""
        for (w in words) {
            if (cur.isEmpty()) {
                cur = w
            } else if ((cur.length + 1 + w.length) <= 11) {
                cur += " " + w
            } else {
                lines += cur
                cur = w
            }
            if (lines.size == 3) break
        }
        if (cur.isNotEmpty() && lines.size < 3) lines += cur
        val lineH = textPaint.textSize * 1.15f
        var y = dst.centerY() - lineH * (lines.size - 1) / 2f - (textPaint.ascent() + textPaint.descent()) / 2f
        for (line in lines) {
            canvas.drawText(line, dst.centerX(), y, textPaint)
            y += lineH
        }
    }

    private fun drawCenteredText(canvas: Canvas, dst: RectF, text: String, size: Float) {
        textPaint.textAlign = Paint.Align.CENTER
        // Slice 30 (D3): shrink to fit — the pre-fix fixed size let a
        // long label overflow the window and clip mid-word.
        var s = size
        textPaint.textSize = s
        val maxW = dst.width() * 0.94f
        while (s > 4f && textPaint.measureText(text) > maxW) {
            s *= 0.9f
            textPaint.textSize = s
        }
        val fm = textPaint.fontMetrics
        val y = dst.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, dst.centerX(), y, textPaint)
    }

    // ------------------------------------------------------------ textures

    private fun bitmapFor(res: GuiImageResolution): Bitmap? {
        val entry = res.textureEntry ?: return null
        val key = entry + "|" + (res.coords?.toString() ?: "full")
        if (bitmapCache.containsKey(key)) return bitmapCache[key]
        val bmp = try {
            decodeAndCrop(entry, res)
        } catch (e: Exception) {
            CrashTrap.recordNonFatal(e, "controlbar texture decode $entry")
            null
        }
        if (bitmapCache.size > 128) bitmapCache.clear()
        bitmapCache[key] = bmp
        return bmp
    }

    /** The GuiMenuView decode: DDS/TGA bytes → bitmap, cropped to the MappedImage's inclusive rect. */
    private fun decodeAndCrop(entry: String, res: GuiImageResolution): Bitmap? {
        val bytes = assets.textureBytes(entry) ?: return null
        val lower = entry.lowercase()
        val (w, h, argb) = when {
            lower.endsWith(".dds") -> DdsImage.decode(bytes).let { Triple(it.width, it.height, it.argb) }
            lower.endsWith(".tga") -> TgaImage.parse(bytes).let { Triple(it.width, it.height, it.argb) }
            else -> return null
        }
        val full = Bitmap.createBitmap(argb, 0, w, w, h, Bitmap.Config.ARGB_8888)
        val coords = res.coords ?: return full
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
        if (event.action == MotionEvent.ACTION_UP) {
            val designX = (event.x * 800f / width).toInt()
            val designY = STRIP_TOP + (event.y * (STRIP_BOTTOM - STRIP_TOP) / height).toInt()
            for (slot in 1..ControlBarModel.COMMAND_SLOT_COUNT) {
                val r = model.slotRect(slot) ?: continue
                if (designX in r.left..r.right && designY in r.top..r.bottom) {
                    onSlotTap?.invoke(slot)
                    return true
                }
            }
            for ((i, slotControl) in model.queueSlots.withIndex()) {
                val r = slotControl.rect ?: continue
                if (designX in r.left..r.right && designY in r.top..r.bottom) {
                    onQueueTap?.invoke(i)
                    return true
                }
            }
        }
        return true // the bar strip is ours; touches never fall through to the map
    }

    private companion object {
        /** The bar's windows occupy design y 435..600 of the 800x600 surface. */
        const val STRIP_TOP = 435
        const val STRIP_BOTTOM = 600

        /**
         * Slice 30 (D3): ControlBar.wnd control name -> the
         * ControlBarScheme field carrying its Enable-state art.
         * Field names are the scheme INI's own (see
         * Data_INI_ControlBarScheme.ini, e.g. America8x6).
         */
        val SCHEME_ART_FIELDS = mapOf(
            "RightHUD" to "RightHUDImage",
            "ButtonOptions" to "OptionsButtonEnable",
            "ButtonIdleWorker" to "IdleWorkerButtonEnable",
            "PopupCommunicator" to "BuddyButtonEnable",
            "ButtonPlaceBeacon" to "BeaconButtonEnable",
            "ButtonGeneral" to "GeneralButtonEnable"
        )
    }
}
