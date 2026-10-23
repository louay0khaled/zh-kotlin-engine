package com.louay.zhkotlin

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import zhe.game.GameSession
import zhe.render3d.Mat4
import zhe.render3d.RenderTri
import zhe.render3d.transformTris
import zhe.w3d.Vec3
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.max
import kotlin.math.min

/** Handoff slot for the match the loader built (set by MainActivity before starting GameActivity). */
object GameHolder {
    @Volatile
    var bundle: GameBundle? = null
}

/**
 * Slice 12 playable match screen: a live [GameSession] (human America
 * vs the GLA SkirmishAi on Tournament Tundra) rendered through the
 * slice-9 GLES view — the static scene packet as the board, unit
 * models posed per frame from the session's published snapshots.
 *
 * Threading follows GameSession's contract: ONE loop thread owns the
 * session (drains the UI's command queue, steps, snapshots). The UI
 * thread only enqueues commands and reads immutable snapshots; the GL
 * thread only reads the latest snapshot + the selection set. No locks
 * anywhere on the frame path.
 *
 * Controls (v1): tap own unit/building = select · drag = box-select
 * own units · tap ground with units selected = move · tap enemy =
 * attack (attack-move onto it) · tap ground with a factory selected =
 * set its rally point · two-finger drag = pan · pinch = zoom. The
 * camera keeps a fixed RTS tilt; it does not orbit.
 */
class GameActivity : Activity(), GameInputListener {

    private lateinit var bundle: GameBundle
    private lateinit var glView: ZhGlView
    private lateinit var overlay: DragOverlayView
    private lateinit var hudView: TextView
    private lateinit var infoView: TextView
    private lateinit var panelLayout: LinearLayout

    private val pendingCommands = ConcurrentLinkedQueue<() -> Unit>()

    @Volatile
    private var latest: GameSession.GameSnapshot? = null

    @Volatile
    private var selection: Set<Int> = emptySet()

    @Volatile
    private var lastAction: String = ""

    @Volatile
    private var loopRunning = false
    private var loopThread: Thread? = null

    private val hudHandler = Handler(Looper.getMainLooper())
    private var hudTick = 0
    private val hudRunnable = object : Runnable {
        override fun run() {
            refreshHud()
            if (hudTick++ % 2 == 0) requestPanelRefresh()
            hudHandler.postDelayed(this, 500)
        }
    }

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val b = GameHolder.bundle
        if (b == null) {
            setContentView(TextView(this).apply {
                text = "No match is loaded. Go back, load the game data, and wait for “Play match: READY” in the status."
                textSize = 15f
                setPadding(32, 32, 32, 32)
            })
            return
        }
        bundle = b

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hudView = TextView(this).apply {
            textSize = 14f
            setPadding(16, 8, 16, 4)
        }
        root.addView(hudView)

        val frame = FrameLayout(this)
        glView = ZhGlView(this)
        overlay = DragOverlayView(this)
        frame.addView(glView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        infoView = TextView(this).apply {
            textSize = 12.5f
            setPadding(16, 4, 16, 4)
            text = "Drag = select · tap unit = select · tap ground = move · tap enemy = attack · 2-finger drag = pan · pinch = zoom"
        }
        root.addView(infoView)

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val stopButton = Button(this).apply {
            text = "Stop"
            setOnClickListener { onStopClicked() }
        }
        bottom.addView(stopButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panelLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val scroll = HorizontalScrollView(this)
        scroll.addView(panelLayout)
        bottom.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(bottom)
        setContentView(root)

        // Static board + live-unit provider + RTS camera over the human base.
        val packet = RenderPacket(
            id = "game",
            label = "Skirmish — Tournament Tundra",
            detail = "America (you) vs GLA (AI)",
            staticTris = bundle.staticTris,
            model = null, anim = null,
            libraries = emptyList(),
            focusCenter = bundle.focusCenter,
            focusRadius = bundle.focusRadius,
            suggestedDistance = 260f,
            suggestedElevation = 50f
        )
        glView.renderer.applyPacket(packet)
        glView.renderer.dynamicProvider = { buildDynamicTris() }
        glView.renderer.targetX = bundle.humanStartWorld.x
        glView.renderer.targetY = bundle.humanStartWorld.y
        glView.renderer.targetZ = bundle.humanStartWorld.z
        glView.renderer.azimuthDeg = -38f
        glView.renderer.elevationDeg = 50f
        glView.renderer.distance = 260f
        glView.renderer.minDistance = 25f
        glView.renderer.maxDistance = bundle.focusRadius * 2.5f
        glView.gameInput = this
        lastAction = "Match started — build units at your War Factory."
        requestPanelRefresh()
    }

    override fun onResume() {
        super.onResume()
        if (::glView.isInitialized) glView.onResume()
        if (::bundle.isInitialized && loopThread?.isAlive != true) startLoop()
        hudHandler.post(hudRunnable)
    }

    override fun onPause() {
        hudHandler.removeCallbacks(hudRunnable)
        stopLoop()
        if (::glView.isInitialized) glView.onPause()
        super.onPause()
    }

    // ------------------------------------------------------------ game loop (owns the session)

    private fun startLoop() {
        val session = bundle.session
        loopRunning = true
        loopThread = Thread {
            val stepNs = 1_000_000_000L / session.ticksPerSecond
            var last = System.nanoTime()
            var acc = 0L
            while (loopRunning) {
                while (true) {
                    val cmd = pendingCommands.poll() ?: break
                    try {
                        cmd()
                    } catch (e: Exception) {
                        // A bad UI command must never kill the match loop.
                    }
                }
                val now = System.nanoTime()
                acc += now - last
                last = now
                var stepped = false
                while (acc >= stepNs && loopRunning) {
                    session.step()
                    acc -= stepNs
                    stepped = true
                    if (session.isOver) break
                }
                if (stepped) {
                    latest = session.snapshot()
                    if (session.isOver) {
                        lastAction = when (session.outcome()) {
                            GameSession.Outcome.HUMAN_WON -> "VICTORY — the GLA base is destroyed."
                            GameSession.Outcome.AI_WON -> "DEFEAT — your base has fallen."
                            GameSession.Outcome.DRAW -> "DRAW — both bases fell."
                            GameSession.Outcome.TIMEOUT -> "TIME — the match hit its tick cap undecided."
                            GameSession.Outcome.ONGOING -> lastAction
                        }
                        loopRunning = false
                    }
                }
                try {
                    Thread.sleep(2)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun stopLoop() {
        loopRunning = false
        loopThread?.join(600)
        loopThread = null
    }

    // ------------------------------------------------------------ dynamic rendering (GL thread)

    private var trisCacheFor: GameSession.GameSnapshot? = null
    private var trisCache: List<RenderTri> = emptyList()

    private fun buildDynamicTris(): List<RenderTri> {
        val snap = latest ?: return emptyList()
        if (snap === trisCacheFor) return trisCache
        val out = ArrayList<RenderTri>()
        val sel = selection
        for (ev in snap.entities) {
            if (ev.ownerId < 0) continue // neutral map statics are part of the static board
            val wp = worldPosOf(ev)
            if (ev.id in sel) {
                val own = ev.ownerId == snap.human.id
                out += selectionDisc(wp, ev.radiusMilli / 1000f + 3f, if (own) 0xFF2ECC40.toInt() else 0xFFE83838.toInt())
            }
            val data = bundle.modelFor(ev.templateName) ?: continue
            val m = Mat4.translation(wp) * Mat4.rotationZ(ev.facingRad)
            out += transformTris(data.trisModelSpace, m)
            if (ev.healthPermille < 1000 || ev.id in sel) {
                val topZ = wp.z + (data.boundsMax.z - data.boundsMin.z) + 2.5f
                out += healthBar(wp.x, wp.y, topZ, max(ev.radiusMilli / 1000f, 4f), ev.healthPermille)
            }
        }
        trisCacheFor = snap
        trisCache = out
        return out
    }

    private fun worldPosOf(ev: GameSession.EntityView): Vec3 {
        val wx = ev.xMilli / 1000f + bundle.borderWorld
        val wy = ev.yMilli / 1000f + bundle.borderWorld
        return Vec3(wx, wy, bundle.heightfield.heightAtWorld(wx, wy))
    }

    private fun flatTri(a: Vec3, b: Vec3, c: Vec3, color: Int): RenderTri {
        val up = Vec3(0f, 0f, 1f)
        return RenderTri(a, b, c, up, up, up, null, null, color)
    }

    private fun selectionDisc(center: Vec3, radius: Float, color: Int): List<RenderTri> {
        val out = ArrayList<RenderTri>(12)
        val z = center.z + 0.4f
        val c = Vec3(center.x, center.y, z)
        var prev = Vec3(center.x + radius, center.y, z)
        for (i in 1..12) {
            val ang = (i * 2.0 * Math.PI / 12).toFloat()
            val p = Vec3(
                center.x + radius * Math.cos(ang.toDouble()).toFloat(),
                center.y + radius * Math.sin(ang.toDouble()).toFloat(),
                z
            )
            out += flatTri(c, prev, p, color)
            prev = p
        }
        return out
    }

    private fun healthBar(cx: Float, cy: Float, z: Float, halfW: Float, permille: Int): List<RenderTri> {
        val halfD = 0.9f
        fun quad(x0: Float, x1: Float, color: Int): List<RenderTri> {
            val a = Vec3(x0, cy - halfD, z)
            val b = Vec3(x1, cy - halfD, z)
            val c = Vec3(x1, cy + halfD, z)
            val d = Vec3(x0, cy + halfD, z)
            return listOf(flatTri(a, b, c, color), flatTri(a, c, d, color))
        }
        val fg = when {
            permille > 500 -> 0xFF38C838.toInt()
            permille > 250 -> 0xFFE8C832.toInt()
            else -> 0xFFE83838.toInt()
        }
        val out = ArrayList<RenderTri>(4)
        out += quad(cx - halfW, cx + halfW, 0xFF202020.toInt())
        val fgW = 2f * halfW * permille / 1000f
        if (fgW > 0.05f) out += quad(cx - halfW, cx - halfW + fgW, fg)
        return out
    }

    // ------------------------------------------------------------ input (UI thread)

    private fun screenToGround(x: Float, y: Float): Vec3? {
        val w = glView.width
        val h = glView.height
        if (w == 0 || h == 0) return null
        val ndcX = x / w * 2f - 1f
        val ndcY = 1f - y / h * 2f
        return glView.renderer.screenRayToGround(ndcX, ndcY) { wx, wy ->
            bundle.heightfield.heightAtWorld(wx, wy)
        }
    }

    private fun simMilliOf(p: Vec3): Pair<Long, Long> =
        ((p.x - bundle.borderWorld) * 1000f).toLong() to ((p.y - bundle.borderWorld) * 1000f).toLong()

    override fun onTap(x: Float, y: Float) {
        val snap = latest ?: return
        val ground = screenToGround(x, y) ?: return
        val (mx, my) = simMilliOf(ground)
        // Nearest entity (any owner) whose body covers the tap point.
        var hit: GameSession.EntityView? = null
        var bestD2 = Long.MAX_VALUE
        for (ev in snap.entities) {
            val dx = ev.xMilli - mx
            val dy = ev.yMilli - my
            val d2 = dx * dx + dy * dy
            val r = max(ev.radiusMilli, 12_000L)
            if (d2 <= r * r && d2 < bestD2) {
                bestD2 = d2
                hit = ev
            }
        }
        val h = hit
        when {
            h != null && h.ownerId == snap.human.id -> {
                selection = setOf(h.id)
                lastAction = "Selected ${h.templateName}."
            }
            h != null && h.ownerId == snap.ai.id -> {
                val mobiles = ownMobiles(snap, selection)
                if (mobiles.isNotEmpty()) {
                    val ids = mobiles
                    val targetId = h.id
                    val targetName = h.templateName
                    pendingCommands += {
                        val n = bundle.session.orderAttack(ids, targetId)
                        lastAction = "Attacking $targetName ($n units)."
                    }
                } else {
                    selection = setOf(h.id)
                    lastAction = "${h.templateName} — enemy (HP ${h.healthPermille / 10}%)."
                }
            }
            else -> {
                val mobiles = ownMobiles(snap, selection)
                val factory = ownFactory(snap, selection)
                when {
                    mobiles.isNotEmpty() -> {
                        val ids = mobiles
                        pendingCommands += {
                            val n = bundle.session.orderMove(ids, mx, my)
                            lastAction = "Moving $n unit(s)."
                        }
                    }
                    factory != null -> {
                        pendingCommands += {
                            bundle.session.setRallyPoint(factory, mx, my)
                            lastAction = "Rally point set."
                        }
                    }
                    else -> {
                        selection = emptySet()
                        lastAction = ""
                    }
                }
            }
        }
        requestPanelRefresh()
    }

    override fun onDragStart(x: Float, y: Float) {
        overlay.rect = floatArrayOf(x, y, x, y)
        overlay.invalidate()
    }

    override fun onDragUpdate(x0: Float, y0: Float, x1: Float, y1: Float) {
        overlay.rect = floatArrayOf(min(x0, x1), min(y0, y1), max(x0, x1), max(y0, y1))
        overlay.invalidate()
    }

    override fun onDragEnd(x0: Float, y0: Float, x1: Float, y1: Float) {
        overlay.rect = null
        overlay.invalidate()
        val snap = latest ?: return
        val left = min(x0, x1)
        val right = max(x0, x1)
        val top = min(y0, y1)
        val bottom = max(y0, y1)
        val picked = LinkedHashSet<Int>()
        for (ev in snap.entities) {
            if (ev.ownerId != snap.human.id || ev.isStructure) continue
            val sp = glView.renderer.projectToScreen(worldPosOf(ev)) ?: continue
            if (sp[0] in left..right && sp[1] in top..bottom) picked += ev.id
        }
        selection = picked
        lastAction = if (picked.isEmpty()) "" else "${picked.size} unit(s) selected."
        requestPanelRefresh()
    }

    override fun onDragCancel() {
        overlay.rect = null
        overlay.invalidate()
    }

    private fun ownMobiles(snap: GameSession.GameSnapshot, ids: Set<Int>): List<Int> =
        snap.entities.filter { it.id in ids && it.ownerId == snap.human.id && !it.isStructure }
            .map { it.id }

    private fun ownFactory(snap: GameSession.GameSnapshot, ids: Set<Int>): Int? {
        if (ids.size != 1) return null
        val ev = snap.entities.firstOrNull { it.id == ids.single() } ?: return null
        if (ev.ownerId != snap.human.id || !ev.isStructure) return null
        return ev.id
    }

    private fun onStopClicked() {
        val snap = latest ?: return
        val mobiles = ownMobiles(snap, selection)
        if (mobiles.isEmpty()) return
        pendingCommands += {
            val n = bundle.session.orderStop(mobiles)
            lastAction = "Stopped $n unit(s)."
        }
    }

    // ------------------------------------------------------------ HUD + production panel

    private class PanelData(
        val factoryId: Int?,
        val factoryName: String?,
        val products: List<Triple<String, Int, Int>>, // template name, cost, queued count
        val label: String
    )

    /** Compute panel contents on the loop thread (it owns the session), then render on the UI thread. */
    private fun requestPanelRefresh() {
        if (!::bundle.isInitialized) return
        val session = bundle.session
        pendingCommands += {
            val sel = selection
            val data = if (sel.size == 1) {
                val id = sel.single()
                val products = session.productsOf(id)
                if (products.isNotEmpty()) {
                    val queue = session.factoryQueue(id)
                    val name = session.sim.entity(id)?.template?.name ?: "Factory"
                    PanelData(
                        factoryId = id,
                        factoryName = name,
                        products = products.map { t ->
                            Triple(t.name, t.buildCost, queue.count { q -> q.templateName == t.name })
                        },
                        label = name
                    )
                } else {
                    val ev = session.sim.entity(id)
                    val label = ev?.let {
                        val maxHp = it.template.maxHealthMilli
                        if (maxHp != null && maxHp > 0) {
                            "${it.template.name} — HP ${it.healthMilli * 100 / maxHp}%"
                        } else {
                            it.template.name
                        }
                    } ?: ""
                    PanelData(null, null, emptyList(), label)
                }
            } else if (sel.isEmpty()) {
                PanelData(null, null, emptyList(), "")
            } else {
                PanelData(null, null, emptyList(), "${sel.size} selected")
            }
            runOnUiThread { renderPanel(data) }
        }
    }

    private fun renderPanel(data: PanelData) {
        panelLayout.removeAllViews()
        if (data.label.isNotEmpty()) {
            panelLayout.addView(TextView(this).apply {
                text = data.label
                textSize = 12.5f
                setPadding(8, 12, 8, 8)
            })
        }
        val fid = data.factoryId ?: return
        for ((name, cost, queued) in data.products) {
            panelLayout.addView(Button(this).apply {
                text = if (queued > 0) "$name $$cost ×$queued" else "$name $$cost"
                setOnClickListener {
                    pendingCommands += {
                        val ok = bundle.session.enqueueProduction(fid, name)
                        lastAction = if (ok) "Queued $name." else "Cannot build $name (funds or queue)."
                    }
                    // Refresh after the command has been applied (it sits
                    // ahead of this refresh in the same queue).
                    requestPanelRefresh()
                }
            })
        }
    }

    private fun refreshHud() {
        if (!::hudView.isInitialized) return
        val snap = latest
        if (snap == null) {
            hudView.text = "Loading match…"
            return
        }
        val secs = snap.tick / snap.ticksPerSecond
        val time = "%d:%02d".format(secs / 60, secs % 60)
        val base = "$${snap.human.cash} · Units ${snap.human.combatUnitCount} · " +
            "Structures ${snap.human.structureCount} · $time"
        hudView.text = if (lastAction.isEmpty()) base else "$base\n$lastAction"
        if (snap.outcome != GameSession.Outcome.ONGOING) {
            infoView.text = when (snap.outcome) {
                GameSession.Outcome.HUMAN_WON -> "🏆 VICTORY"
                GameSession.Outcome.AI_WON -> "DEFEAT"
                GameSession.Outcome.DRAW -> "DRAW"
                GameSession.Outcome.TIMEOUT -> "TIME OUT"
                GameSession.Outcome.ONGOING -> infoView.text
            }
        }
    }

    /** Rubber-band rectangle for the selection drag, drawn over the GL view. */
    private class DragOverlayView(context: Context) : View(context) {
        @Volatile
        var rect: FloatArray? = null

        private val fill = Paint().apply {
            color = Color.argb(48, 46, 204, 64)
            style = Paint.Style.FILL
        }
        private val stroke = Paint().apply {
            color = Color.argb(200, 46, 204, 64)
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }

        override fun onDraw(canvas: Canvas) {
            val r = rect ?: return
            canvas.drawRect(r[0], r[1], r[2], r[3], fill)
            canvas.drawRect(r[0], r[1], r[2], r[3], stroke)
        }
    }
}
