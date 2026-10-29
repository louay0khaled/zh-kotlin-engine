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
import zhe.audio.GameAudioFeed
import zhe.fx.FxEvent
import zhe.fx.FxWorld
import zhe.game.GameSession
import zhe.game.SelectionModel
import zhe.gui.ResolvedCommandButton
import zhe.fx.ParticleRenderKind
import zhe.fx.StreakGeometry
import zhe.render3d.ClipKind
import zhe.render3d.InstanceBatch
import zhe.render3d.InstanceBatchPlanner
import zhe.render3d.Mat4
import zhe.render3d.ModelRenderData
import zhe.render3d.RenderTri
import zhe.render3d.Skinner
import zhe.render3d.UnitPose
import zhe.render3d.UnitPoseComposer
import zhe.render3d.UnitRig
import zhe.render3d.W3dAnimation
import zhe.render3d.buildModelRenderData
import zhe.render3d.transformTris
import zhe.sim.SimEvent
import zhe.w3d.Vec3
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.atan2
import kotlin.math.hypot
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

    // Slice 17: building placement mode, armed from a selected
    // builder's panel. The ghost follows taps/drag-ends; its validity
    // always comes from the kernel (GameSession.validateBuild) via a
    // queued loop-thread check — the UI never guesses buildability.
    @Volatile
    private var placementTemplate: String? = null

    @Volatile
    private var placementBuilderId: Int = -1

    @Volatile
    private var ghostXMilli: Long = 0

    @Volatile
    private var ghostYMilli: Long = 0

    @Volatile
    private var ghostValid: Boolean = false

    @Volatile
    private var ghostReason: String? = null

    // Slice 20: superweapon targeting mode, armed from a selected
    // own superweapon structure's panel once its charge completes.
    // The next ground tap is the strike point (GameSession
    // .orderLaunchSuperweapon validates readiness on the loop
    // thread — the UI never fires blind).
    @Volatile
    private var targetingStructureId: Int = -1

    @Volatile
    private var lastAction: String = ""

    @Volatile
    private var loopRunning = false
    private var loopThread: Thread? = null

    // Phase 0 perf HUD: measured sim-step and snapshot durations
    // (nanoTime around the actual phases on the loop thread),
    // averaged over the last 30 samples; the HUD reads them.
    val simStepRing = NanoRing(30)
    val snapshotRing = NanoRing(30)

    // Slice 19: in-game audio. The feed + WAV player live on the
    // loop thread (the feed's single-thread contract); the music
    // player is UI-thread only. All three stay null when the
    // background audio load has not landed (or failed): the match
    // then plays silent, exactly as slices 12-18 did.
    private var audioFeed: GameAudioFeed? = null
    private var audioPlayer: AndroidAudioPlayer? = null
    private var musicPlayer: MusicPlayer? = null
    private var audioMatchEnded = false
    private var musicStarted = false

    @Volatile
    private var audioMuted = false
    private var muteButton: Button? = null

    /** Phase 0: set when an audio-drain failure disabled the audio layer for this match. */
    @Volatile
    private var audioDisabled = false

    // ------------------------------------------------------------ parity: FX + ControlBar

    /**
     * Parity integration: the match's FX world (presentation only —
     * stepped on the GL thread at a fixed 30 Hz, fed from the kernel's
     * event log on the loop thread; the two sides meet under [fxLock]
     * because FxWorld's queue is a plain deque). Null when the match
     * loaded without FX assets.
     */
    private var fxWorld: FxWorld? = null
    private val fxLock = Any()

    /** Loop-thread cursor over the kernel's append-only event log (the audio feed keeps its own). */
    private var fxEventCursor = 0

    /** Per-target last tick a DamageFX fired, loop thread only — a hit stream must not stack emitters. */
    private val lastDamageFxTick = HashMap<Int, Int>()

    /** GL-thread fixed-step accumulator for the FX world. */
    private var fxLastStepNanos = 0L
    private var fxAccNanos = 0L

    /** Parity integration: the selection/order model behind the original ControlBar. Loop thread only. */
    private var selectionModel: SelectionModel? = null

    /** True while a bar button's targeting state is armed (mirrors SelectionModel.hasPendingTarget). */
    @Volatile
    private var barArmed = false

    private var controlBarView: ControlBarView? = null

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
        // Phase 0 crash trap: installed before anything else can throw.
        CrashTrap.install(this)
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

        // Parity integration: the original ControlBar strip under
        // the map, when the match loaded its assets. Slot taps route
        // through the SelectionModel on the loop thread.
        val cbAssets = bundle.controlBar
        if (cbAssets != null) {
            val side = bundle.session.sim.players[bundle.session.human.id]?.faction
            val bar = ControlBarView(this, cbAssets, cbAssets.modelFor(side))
            bar.onSlotTap = { slot -> onBarSlotTapped(slot) }
            bar.onQueueTap = { index -> onBarQueueTapped(index) }
            controlBarView = bar
            root.addView(
                bar,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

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
        // Slice 19: master mute — one tap silences cues and music.
        val muteBtn = Button(this).apply {
            text = "🔊"
            setOnClickListener { onMuteClicked() }
        }
        bottom.addView(muteBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        muteButton = muteBtn
        panelLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val scroll = HorizontalScrollView(this)
        scroll.addView(panelLayout)
        bottom.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(bottom)
        setContentView(root)

        // Static board + live-unit provider + RTS camera over the human base.
        val packet = RenderPacket(
            id = "game",
            label = bundle.matchTitle,
            detail = bundle.matchDetail,
            staticTris = bundle.staticTris,
            model = null, anim = null,
            libraries = emptyList(),
            focusCenter = bundle.focusCenter,
            focusRadius = bundle.focusRadius,
            suggestedDistance = 260f,
            suggestedElevation = 50f
        )
        glView.renderer.applyPacket(packet)
        // Slice 14: units draw through the instanced path (geometry
        // resident per template; per-frame data is matrices only) and
        // the bars/discs through the small overlay soup. The slice-12
        // full-triangle rebuild is gone from the frame path.
        glView.renderer.unitGeometry = { name -> bundle.geometryFor(name) }
        glView.renderer.unitProvider = { buildUnitPlan() }
        matchStartNanos = System.nanoTime()
        glView.renderer.overlayProvider = { buildOverlayTris() + buildDebrisTris() }
        // Parity integration: the FX world + particle provider, and
        // the selection model behind the ControlBar. Fixed seed: the
        // FX layer is deterministic presentation, seeded once.
        fxWorld = bundle.fxAssets?.newWorld(0x5EEDL)
        glView.renderer.particleProvider = { buildParticleQuads() }
        selectionModel = SelectionModel(bundle.session)
        glView.renderer.targetX = bundle.humanStartWorld.x
        glView.renderer.targetY = bundle.humanStartWorld.y
        glView.renderer.targetZ = bundle.humanStartWorld.z
        glView.renderer.azimuthDeg = -38f
        glView.renderer.elevationDeg = 50f
        glView.renderer.distance = 260f
        glView.renderer.minDistance = 25f
        glView.renderer.maxDistance = bundle.focusRadius * 2.5f
        glView.gameInput = this
        lastAction = if (bundle.session.humanKit != null) {
            // Slice 18: from-scratch matches start with a command
            // center and a builder only — the player raises the base.
            "Match started — build your base: select your dozer and raise structures."
        } else {
            "Match started — build units at your War Factory."
        }
        setupAudio()
        requestPanelRefresh()
    }

    override fun onResume() {
        super.onResume()
        if (::glView.isInitialized) glView.onResume()
        if (::bundle.isInitialized && loopThread?.isAlive != true) startLoop()
        // Slice 19: audio output follows the user's mute toggle, and
        // music resumes with the match.
        audioPlayer?.setMuted(audioMuted)
        if (musicStarted && !audioMuted) musicPlayer?.resume()
        hudHandler.post(hudRunnable)
    }

    override fun onPause() {
        hudHandler.removeCallbacks(hudRunnable)
        stopLoop()
        // Slice 19: silence output while paused (voices are dropped,
        // not deferred — a resumed match hears only fresh cues).
        audioPlayer?.setMuted(true)
        musicPlayer?.pause()
        if (::glView.isInitialized) glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        audioPlayer?.release()
        audioPlayer = null
        musicPlayer?.stop()
        musicPlayer = null
        super.onDestroy()
    }

    /**
     * Slice 19: build the feed + players when the background audio
     * load has landed. The feed's lookups read the live session (the
     * loop thread owns both, so no synchronization is needed); the
     * WAV player starts its output track immediately.
     */
    private fun setupAudio() {
        if (!GameAudioHolder.ready) return
        val resolver = GameAudioHolder.resolver ?: return
        val session = bundle.session
        audioFeed = GameAudioFeed(
            resolver, session.db,
            entityTemplateName = { id -> session.sim.entity(id)?.template?.name },
            entityOwner = { id -> session.sim.entity(id)?.takeIf { it.alive }?.ownerId },
            entityIsStructure = { id -> session.sim.entity(id)?.isStatic == true },
            playerFaction = { id -> session.sim.players[id]?.faction },
            humanPlayerId = session.human.id,
            ticksPerSecond = session.ticksPerSecond
        )
        audioPlayer = AndroidAudioPlayer().also { it.start() }
        musicPlayer = MusicPlayer()
    }

    /**
     * Slice 19: one audio drain per published snapshot, on the loop
     * thread (which owns the session and the feed): consume new
     * kernel events, edge-detect the human's low-power flag from the
     * snapshot, fire the match-end dialogs once, start the faction
     * music on the first drain, then hand every queued cue to the
     * player (bytes resolved lazily, only on a cache miss).
     */
    private fun drainAudio(session: GameSession) {
        // Lazy join: the background audio load may land after the
        // match started — pick it up at the next drain instead of
        // playing the whole match silent.
        if (audioFeed == null && !audioDisabled && GameAudioHolder.ready) setupAudio()
        val feed = audioFeed ?: return
        val player = audioPlayer ?: return
        val clipBytes = GameAudioHolder.clipBytes ?: return
        feed.consume(session.sim.events)
        val snap = latest
        if (snap != null) feed.onPowerState(snap.tick, snap.human.lowPower)
        if (session.isOver && !audioMatchEnded) {
            audioMatchEnded = true
            when (session.outcome()) {
                GameSession.Outcome.HUMAN_WON ->
                    feed.onMatchEnd(session.tick, session.human.id, session.aiPlayer.id)
                GameSession.Outcome.AI_WON ->
                    feed.onMatchEnd(session.tick, session.aiPlayer.id, session.human.id)
                else -> Unit // draws/timeouts play no dialogs
            }
        }
        if (!musicStarted) {
            musicStarted = true
            startMusic()
        }
        for (cue in feed.drain()) {
            player.play(cue) { clipBytes.bytesFor(cue) }
        }
    }

    /**
     * Parity integration: feed the FX world from the kernel's event
     * log — the loop thread walks the same append-only log the audio
     * feed consumes, with its own cursor, and translates combat
     * events into FX events at the entities' world positions:
     * Fire → the weapon's FireFX chain at the shooter (muzzle),
     * Damage → the victim template's DamageFX chain (throttled per
     * target — a hit stream must not stack an emitter every tick),
     * Death → the template's DeathFX chain at its last position.
     * Positions of dead entities come from the kernel's entity table
     * (it keeps the dead), exactly like the audio feed's lookups.
     * Presentation only: nothing here writes back into the session.
     */
    private fun drainFx(session: GameSession) {
        val assets = bundle.fxAssets ?: return
        val world = fxWorld ?: return
        val events = session.sim.events
        fun worldPosOfEntity(id: Int): Vec3? {
            val e = session.sim.entity(id) ?: return null
            val wx = e.xMilli / 1000f + bundle.borderWorld
            val wy = e.yMilli / 1000f + bundle.borderWorld
            return Vec3(wx, wy, bundle.heightfield.heightAtWorld(wx, wy) + 2f)
        }
        while (fxEventCursor < events.size) {
            val ev = events[fxEventCursor++]
            when (ev) {
                is SimEvent.Fire -> {
                    val pos = worldPosOfEntity(ev.shooterId) ?: continue
                    val names = assets.weaponFireFx[ev.weaponName.lowercase()] ?: continue
                    synchronized(fxLock) {
                        for (n in names) world.enqueue(FxEvent.Muzzle(n, pos))
                    }
                }
                is SimEvent.Damage -> {
                    val last = lastDamageFxTick[ev.targetId] ?: Int.MIN_VALUE / 2
                    if (ev.tick - last < 10) continue
                    val e = session.sim.entity(ev.targetId) ?: continue
                    val names = assets.templateDamageFx[e.template.name.lowercase()] ?: continue
                    val pos = worldPosOfEntity(ev.targetId) ?: continue
                    lastDamageFxTick[ev.targetId] = ev.tick
                    synchronized(fxLock) {
                        for (n in names) world.enqueue(FxEvent.Damage(n, pos))
                    }
                }
                is SimEvent.Death -> {
                    val pos = worldPosOfEntity(ev.entityId) ?: continue
                    // Slice 28: a skinned unit's DYING clip becomes a
                    // dying entry — the kernel removes the entity at
                    // death, so the presentation layer keeps the body
                    // for exactly its authored clip (+ a short hold).
                    val skin = bundle.skinAssetsFor(ev.templateName)
                    if (skin != null) {
                        val dyingState = assets.conditionStates.stateFor(
                            ev.templateName, setOf("DYING")
                        )?.takeIf { "DYING" in it.conditions }
                        val anim = dyingState?.animationName?.let { skin.animation(it) }
                        if (anim != null) {
                            val nowSec = (System.nanoTime() - matchStartNanos) / 1e9
                            synchronized(dyingLock) {
                                dyingEntries += DyingEntry(
                                    ev.templateName, pos,
                                    animStates[ev.entityId]?.facing ?: 0f,
                                    nowSec, anim
                                )
                            }
                        }
                    }
                    val names = assets.templateDeathFx[ev.templateName.lowercase()] ?: continue
                    synchronized(fxLock) {
                        for (n in names) world.enqueue(FxEvent.Death(n, pos))
                    }
                }
                else -> Unit
            }
        }
    }

    /**
     * Parity integration: step the FX world (fixed 30 Hz presentation
     * steps, accumulated from the GL frame clock — never the sim's
     * clock) and build this frame's billboards. Runs on the GL thread
     * as the renderer's particle provider. Live particles are capped
     * per frame; the cap drops the tail of the emitter list, it does
     * not alter the sim.
     */
    private fun buildParticleQuads(): List<ParticleQuad> {
        // Slice 28 integration fix (flagged by Track A, verified):
        // Particle.color() and StreakSegment colors are on the
        // AUTHORED 0..255 scale (the INI ColorN keys), while the GL
        // particle attribute/shader expects 0..1 floats like the
        // alpha track already is. Before this fix the raw 0..255
        // values went straight into the shader, so every channel
        // above 1/255 saturated — additive FX in particular blew
        // out to white. This provider is the single normalization
        // point: EVERY ParticleQuad kind built here (PARTICLE
        // billboards, VOLUME flares, STREAK ribbons) divides its
        // color by 255 exactly once, here. (DRAWABLE debris does
        // not pass through ParticleQuad and carries no particle
        // tint — its tris keep their model texture colors.)
        val world = fxWorld ?: return emptyList()
        val now = System.nanoTime()
        if (fxLastStepNanos == 0L) fxLastStepNanos = now
        fxAccNanos += now - fxLastStepNanos
        fxLastStepNanos = now
        val (right, up) = glView.renderer.cameraBasis()
        val out = ArrayList<ParticleQuad>(256)
        synchronized(fxLock) {
            world.drainEvents()
            val stepNs = 1_000_000_000L / 30
            var steps = 0
            while (fxAccNanos >= stepNs && steps < 4) {
                world.step()
                fxAccNanos -= stepNs
                steps++
            }
            if (steps == 4) fxAccNanos = 0 // long stall: drop the backlog, don't spiral
            var count = 0
            outer@ for (emitter in world.emitters) {
                val t = emitter.template
                val tex = bundle.particleTexture(t.particleTexture)
                val additive = t.shader.contains("ADDITIVE", ignoreCase = true)
                if (t.renderKind == ParticleRenderKind.STREAK) {
                    // Slice 28: a streak is a ribbon through its
                    // particles in spawn order (see StreakGeometry).
                    // The side vector is the segment direction crossed
                    // with the camera forward (right x up), so each
                    // segment faces the camera at its authored width.
                    val fx = right.y * up.z - right.z * up.y
                    val fy = right.z * up.x - right.x * up.z
                    val fz = right.x * up.y - right.y * up.x
                    for (seg in StreakGeometry.segments(emitter)) {
                        if (count >= MAX_PARTICLE_QUADS) break@outer
                        val dx = seg.x1 - seg.x0
                        val dy = seg.y1 - seg.y0
                        val dz = seg.z1 - seg.z0
                        var sx = dy * fz - dz * fy
                        var sy = dz * fx - dx * fz
                        var sz = dx * fy - dy * fx
                        val sl = kotlin.math.sqrt(sx * sx + sy * sy + sz * sz)
                        if (sl < 1e-6f) continue
                        sx /= sl; sy /= sl; sz /= sl
                        val w0 = seg.width0 / 2f
                        val w1 = seg.width1 / 2f
                        out += ParticleQuad(
                            tex,
                            floatArrayOf(
                                seg.x0 - sx * w0, seg.y0 - sy * w0, seg.z0 - sz * w0,
                                seg.x0 + sx * w0, seg.y0 + sy * w0, seg.z0 + sz * w0,
                                seg.x1 + sx * w1, seg.y1 + sy * w1, seg.z1 + sz * w1,
                                seg.x1 - sx * w1, seg.y1 - sy * w1, seg.z1 - sz * w1
                            ),
                            seg.r / 255f, seg.g / 255f, seg.b / 255f, seg.a, additive
                        )
                        count++
                    }
                    continue@outer
                }
                for (p in emitter.particles) {
                    if (count >= MAX_PARTICLE_QUADS) break@outer
                    val (cr, cg, cb) = p.color(t)
                    val half = p.size / 2f
                    if (half <= 0f) continue
                    // Slice 28: VOLUME particles are unrotated
                    // expanding flares — their authored angleZ spin
                    // does not apply (all four corpus templates are
                    // lens flares); PARTICLE billboards keep it.
                    val ang = if (t.renderKind == ParticleRenderKind.VOLUME) 0f else p.angleZ
                    val cosA = kotlin.math.cos(ang.toDouble()).toFloat()
                    val sinA = kotlin.math.sin(ang.toDouble()).toFloat()
                    // Billboard corners: the (sx, sy) offset pair is
                    // rotated by the particle's angleZ in the screen
                    // plane, then mapped through the camera basis.
                    fun corner(sx0: Float, sy0: Float): Triple<Float, Float, Float> {
                        val sx = sx0 * cosA - sy0 * sinA
                        val sy = sx0 * sinA + sy0 * cosA
                        return Triple(
                            p.x + right.x * sx + up.x * sy,
                            p.y + right.y * sx + up.y * sy,
                            p.z + right.z * sx + up.z * sy
                        )
                    }
                    val c0 = corner(-half, -half)
                    val c1 = corner(half, -half)
                    val c2 = corner(half, half)
                    val c3 = corner(-half, half)
                    out += ParticleQuad(
                        tex,
                        floatArrayOf(
                            c0.first, c0.second, c0.third,
                            c1.first, c1.second, c1.third,
                            c2.first, c2.second, c2.third,
                            c3.first, c3.second, c3.third
                        ),
                        cr / 255f, cg / 255f, cb / 255f, p.alpha(t), additive
                    )
                    count++
                }
            }
        }
        return out
    }

    /**
     * Slice 19: the human faction's music track. The JVM engine has
     * no MP3 decoder, so the track's bytes are written once to an
     * app-private cache file and played with MediaPlayer (the
     * platform route), looped for the match's duration. Music is
     * decoration: any failure here leaves the match untouched.
     */
    private fun startMusic() {
        val fileName = GameAudioHolder.musicFileName ?: return
        val entry = GameAudioHolder.musicEntryName ?: return
        val clipBytes = GameAudioHolder.clipBytes ?: return
        val mp = musicPlayer ?: return
        try {
            val dir = java.io.File(cacheDir, "audio-music").apply { mkdirs() }
            val file = java.io.File(dir, fileName)
            if (!file.isFile || file.length() == 0L) {
                val bytes = clipBytes.bytesForEntry("Music.big", entry) ?: return
                file.writeBytes(bytes)
            }
            runOnUiThread { if (!audioMuted) mp.playFile(file, loop = true) }
        } catch (e: Exception) {
            // Silent by design: see the doc comment.
        }
    }

    /** Slice 19: master mute toggle — cues and music stop together, immediately. */
    private fun onMuteClicked() {
        audioMuted = !audioMuted
        audioFeed?.muted = audioMuted
        audioPlayer?.setMuted(audioMuted)
        if (audioMuted) {
            musicPlayer?.pause()
        } else if (musicStarted) {
            musicPlayer?.resume()
        }
        muteButton?.text = if (audioMuted) "🔇" else "🔊"
    }

    // ------------------------------------------------------------ game loop (owns the session)

    private fun startLoop() {
        val session = bundle.session
        loopRunning = true
        loopThread = Thread {
            val stepNs = 1_000_000_000L / session.ticksPerSecond
            var last = System.nanoTime()
            var acc = 0L
            // Phase 0: the whole iteration is trapped. Before this, a
            // throw out of session.step()/snapshot()/drainAudio killed
            // this thread silently — the match froze or the screen
            // died with no evidence anywhere ("sudden exits"). Now it
            // lands in the crash report, the loop stops cleanly, and
            // the HUD says where to find the report.
            try {
                while (loopRunning) {
                    while (true) {
                        val cmd = pendingCommands.poll() ?: break
                        try {
                            cmd()
                        } catch (e: Exception) {
                            // A bad UI command must never kill the match
                            // loop — but it is no longer swallowed
                            // silently: it joins the crash report's ring.
                            CrashTrap.recordNonFatal(e, "game-loop UI command")
                        }
                    }
                    val now = System.nanoTime()
                    acc += now - last
                    last = now
                    var stepped = false
                    var stepNanos = 0L
                    while (acc >= stepNs && loopRunning) {
                        val s0 = System.nanoTime()
                        session.step()
                        stepNanos += System.nanoTime() - s0
                        acc -= stepNs
                        stepped = true
                        if (session.isOver) break
                    }
                    if (stepped) {
                        simStepRing.add(stepNanos)
                        val snap0 = System.nanoTime()
                        val snap = session.snapshot()
                        snapshotRing.add(System.nanoTime() - snap0)
                        latest = snap
                        // Phase 1: texture residency rides along, so a
                        // crash report shows whether the texture cache
                        // was anywhere near its budget when it died.
                        val texR = glView.renderer
                        CrashTrap.matchState =
                            "tick=${snap.tick} entities=${snap.entities.size} outcome=${snap.outcome}" +
                                " tex=${texR.textureResidentCount}/${texR.textureResidentBytes / (1024 * 1024)}MB" +
                                " ev=${texR.textureEvictions}"
                        // Audio is decoration: a failure there is
                        // recorded and the audio layer is dropped —
                        // it must never take the match down with it.
                        try {
                            drainAudio(session)
                        } catch (e: Exception) {
                            CrashTrap.recordNonFatal(e, "audio drain (audio disabled)")
                            audioDisabled = true
                            audioFeed = null
                            try {
                                audioPlayer?.release()
                            } catch (_: Exception) {
                            }
                            audioPlayer = null
                        }
                        // Parity integration: FX is decoration too —
                        // a failure drops the layer, never the match.
                        try {
                            drainFx(session)
                        } catch (e: Exception) {
                            CrashTrap.recordNonFatal(e, "fx drain (fx disabled)")
                            fxWorld = null
                        }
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
            } catch (t: Throwable) {
                CrashTrap.recordFatal(t, "game loop thread")
                CrashTrap.matchState = "loop died: ${t.javaClass.simpleName}: ${t.message}"
                lastAction = "Match loop stopped by an error — reopen the app to see the crash report."
                loopRunning = false
            }
        }.apply { isDaemon = true; start() }
    }

    private fun stopLoop() {
        loopRunning = false
        loopThread?.join(600)
        loopThread = null
    }

    // ------------------------------------------------------------ dynamic rendering (GL thread)

    private var planCacheFor: GameSession.GameSnapshot? = null
    private var planCache: List<InstanceBatch> = emptyList()
    private var overlayCacheFor: GameSession.GameSnapshot? = null
    private var overlayCache: List<RenderTri> = emptyList()

    // ------------------------------------------------------------ slice 16: live animation state

    /** Per-entity presentation animation state (GL thread only; never touches the session). */
    private class EntityAnim {
        /** Eased turret yaw, model space (0 = bind facing). Held when the unit has no target. */
        var yaw: Float = 0f

        /** Eased turret pitch (elevation, positive = muzzle up). */
        var pitch: Float = 0f

        /** Accumulated FIRE_SPIN clip phase, in clip frames. */
        var spinFrame: Float = 0f

        /** Parity integration: presentation odometer (world units travelled) + last world position. */
        var odometer: Float = 0f
        var lastWp: Vec3? = null

        /** Slice 28: last facing seen for this entity (the death pose keeps it after the entity leaves the snapshot). */
        var facing: Float = 0f

        /** Slice 28: the embedded one-shot clip player (UNTRIGGERED rigs) + the last fire tick that triggered it. */
        val rigOneShot = zhe.render3d.OneShotClipPlayer()
        var lastRigFireTick: Int = -1
    }

    /** Slice 28: per-entity presentation state for skinned (infantry) units. */
    private class SkinState {
        /** The active one-shot (firing/preattack clips authored ONCE), played over the ambient clip. */
        val oneShot = zhe.render3d.OneShotClipPlayer()

        /** Last fire tick that (re)triggered the one-shot, so one shot triggers once. */
        var lastFireTriggerTick: Int = -1

        /** The current looped ambient clip (move/idle-state animation) + when it started. */
        var ambientAnim: W3dAnimation? = null
        var ambientStartSec: Double = 0.0

        /** Idle-cycle position: which IdleAnimation of the current state plays + when it started. */
        var idlePick: Int = 0
        var idleAnimName: String? = null
        var idleStartSec: Double = 0.0
    }

    private val skinStates = HashMap<Int, SkinState>()

    /** Slice 28: a dying skinned unit, kept on screen for its authored DYING clip after the kernel removes it. */
    private class DyingEntry(
        val templateName: String,
        val pos: Vec3,
        val facing: Float,
        val startSec: Double,
        val anim: W3dAnimation
    )

    private val dyingEntries = ArrayList<DyingEntry>()
    private val dyingLock = Any()

    private val animStates = HashMap<Int, EntityAnim>()

    /** Phase 0 hot-path fix: the alive-id scratch set, reused across plan rebuilds (GL thread only). */
    private val aliveScratch = HashSet<Int>()
    private var lastPlanBuildNanos = 0L
    private var matchStartNanos = 0L
    private var planHasRigged = false

    /**
     * Slice 14 + 16: the frame's unit draw plan — one pose per
     * player-owned entity (neutral map statics are part of the static
     * board), grouped into per-template instance batches by the pure
     * planner. No geometry is touched here: the renderer resolves each
     * batch's key through [GameBundle.geometryFor] and uploads it
     * once. Rig-less templates contribute exactly the slice-14 pose;
     * a rigged unit contributes its body pose plus one pose per
     * articulated part, the part's relative matrix composed from the
     * snapshot's animation state (turret aim eased toward the current
     * target, the embedded mechanism clip at its own rate).
     *
     * Rebuilt when the published snapshot changes; while any rigged
     * unit is on the field it ALSO rebuilds at the authored animation
     * rate (~30 Hz) so clips and turret easing move between sim
     * snapshots. Display-rate frames in between reuse the cached plan.
     */
    private fun buildUnitPlan(): List<InstanceBatch> {
        val snap = latest ?: return emptyList()
        val now = System.nanoTime()
        val animDue = planHasRigged && now - lastPlanBuildNanos >= ANIM_STEP_NANOS
        if (snap === planCacheFor && !animDue) return planCache
        val dtSec = if (lastPlanBuildNanos == 0L) {
            0f
        } else {
            ((now - lastPlanBuildNanos) / 1e9).toFloat().coerceAtMost(0.1f)
        }
        lastPlanBuildNanos = now
        val elapsedSec = (now - matchStartNanos) / 1e9
        val poses = ArrayList<UnitPose>(snap.entities.size * 2)
        var anyRigged = false
        // Was a fresh HashSet per rebuild (up to 30 Hz with rigged
        // units on the field); the scratch set is cleared instead.
        val aliveIds = aliveScratch.apply { clear() }
        for (ev in snap.entities) {
            if (ev.ownerId < 0) continue
            aliveIds += ev.id
            val wp = worldPosOf(ev)
            // Slice 17: a structure under construction rises from its
            // ground origin — a Z-scale in the instance's model-space
            // matrix, at the same 19 floats per instance.
            val scaleMat = if (ev.constructionPermille < 1000) {
                val s = (ev.constructionPermille / 1000f).coerceAtLeast(0.02f)
                Mat4(
                    floatArrayOf(
                        1f, 0f, 0f, 0f,
                        0f, 1f, 0f, 0f,
                        0f, 0f, s, 0f,
                        0f, 0f, 0f, 1f
                    )
                )
            } else {
                null
            }
            // Parity integration: the presentation odometer — distance
            // travelled, accumulated from world positions (never from
            // sim state; the snapshot stays read-only). It drives the
            // wheel spin and the tread-scroll channel below.
            val st = animStates.getOrPut(ev.id) { EntityAnim() }
            st.facing = ev.facingRad
            val prevWp = st.lastWp
            if (prevWp != null) {
                st.odometer += hypot(
                    (wp.x - prevWp.x).toDouble(), (wp.y - prevWp.y).toDouble()
                ).toFloat()
            }
            st.lastWp = wp
            val tread = UnitPoseComposer.treadOffset(st.odometer, TREAD_REPEAT_WORLD)
            // Parity integration: condition states — a damaged or
            // under-construction entity whose state model resolves
            // draws the STATE model (unrigged: the state variants are
            // whole models in the data) instead of the default one.
            val csKey = conditionStateKey(ev)
            if (csKey != null) {
                poses += UnitPose(csKey, wp, ev.facingRad, partMatrix = scaleMat, treadScrollUv = tread)
                continue
            }
            // Slice 28: skinned templates (infantry) are posed by
            // their condition-state animations — never drawn as
            // bind-pose instanced units.
            // Slice 30 (D8): the pose itself is now the instanced
            // geometry — one UnitPose per entity under a
            // "skin:<template>|<anim>|<frame>|<loop>" key the bundle
            // resolves to the posed render data (uploaded once per
            // pose, LRU-evicted in the GL layer). The pre-fix path
            // rebuilt + re-uploaded every skinned triangle on every
            // snapshot (~22 KB per infantry per frame — the bulk of
            // the audit's 328-393 KB/frame).
            val skinAssets = bundle.skinAssetsFor(ev.templateName)
            if (skinAssets != null) {
                anyRigged = true // poses advance between snapshots
                val fx = bundle.fxAssets
                if (fx != null) {
                    val st = skinStates.getOrPut(ev.id) { SkinState() }
                    val pose = skinPoseFor(ev, snap, st, skinAssets, fx.conditionStates, elapsedSec)
                    if (pose != null) {
                        val (anim, frame, loop) = pose
                        poses += UnitPose(
                            skinGeometryKey(ev.templateName, anim.name, frame.toInt(), loop),
                            wp, ev.facingRad
                        )
                    }
                }
                continue
            }
            val rig = bundle.rigFor(ev.templateName)
            val model = if (rig != null && rig.hasArticulation) bundle.model3dFor(ev.templateName) else null
            if (rig == null || model == null || !rig.hasArticulation) {
                poses += UnitPose(ev.templateName, wp, ev.facingRad, partMatrix = scaleMat, treadScrollUv = tread)
                continue
            }
            anyRigged = true
            updateAim(ev, rig, wp, st, dtSec)
            val (clipFrame, clipLoop) = clipFrameFor(rig, ev, snap, st, dtSec, elapsedSec)
            // Parity integration: wheel spin — one angle for all wheel
            // joints (the composer's contract), from the odometer and
            // the rig's median measured wheel radius.
            val wheelAngleRad = if (rig.wheelJoints.isEmpty()) {
                0f
            } else {
                val radii = rig.wheelRadius.values.sorted()
                val median = if (radii.isEmpty()) 0f else radii[radii.size / 2]
                UnitPoseComposer.wheelAngle(st.odometer, median)
            }
            val posed = UnitPoseComposer.posedPivots(model, rig, clipFrame, st.yaw, st.pitch, wheelAngleRad, clipLoop)
            val rel = UnitPoseComposer.partMatrices(model, rig, posed)
            if (rig.bodyPart != null) {
                poses += UnitPose(rig.partKey(ev.templateName, -1), wp, ev.facingRad, partMatrix = scaleMat, treadScrollUv = tread)
            }
            for (part in rig.movingParts) {
                val m = rel[part.pivotIndex] ?: continue
                // The construction Z-scale composes outside the part's
                // own pose so the whole model grows from the ground.
                val composed = if (scaleMat != null) scaleMat * m else m
                poses += UnitPose(rig.partKey(ev.templateName, part.pivotIndex), wp, ev.facingRad, partMatrix = composed, treadScrollUv = tread)
            }
        }
        if (snap !== planCacheFor) {
            animStates.keys.retainAll(aliveIds)
            skinStates.keys.retainAll(aliveIds)
        }
        // Slice 30 (D8): dying skinned entries ride the same plan —
        // the DYING clip plays once under its own pose keys, holds
        // the final frame, then the entry is let go (the slice-28
        // overlay behaviour, moved with the poses).
        synchronized(dyingLock) {
            val it = dyingEntries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (bundle.skinAssetsFor(entry.templateName) == null) { it.remove(); continue }
                val rate = if (entry.anim.frameRate > 0) entry.anim.frameRate else 30
                val frame = ((elapsedSec - entry.startSec) * rate).toFloat()
                if (frame >= entry.anim.numFrames + DYING_HOLD_FRAMES) {
                    it.remove()
                    continue
                }
                val frameInt = min(frame, (entry.anim.numFrames - 1).toFloat()).toInt()
                poses += UnitPose(
                    skinGeometryKey(entry.templateName, entry.anim.name, frameInt, false),
                    entry.pos, entry.facing
                )
            }
        }
        planHasRigged = anyRigged
        val plan = InstanceBatchPlanner.plan(poses)
        planCacheFor = snap
        planCache = plan
        return plan
    }

    /**
     * Parity integration: the condition-state geometry key for one
     * entity ("cs:<model name>"), or null to draw the default model.
     * The condition set comes from the snapshot only: health at or
     * below half → DAMAGED, at or below a quarter → REALLYDAMAGED
     * (presentation thresholds; retail derives them from each Body
     * module's own percentages, which the loaded template data does
     * not carry), and a structure being raised → the construction
     * triple. The state must resolve through the game's own tables
     * AND to a model file that exists — every failure falls back to
     * the default model, exactly as before this wiring.
     */
    private fun conditionStateKey(ev: GameSession.EntityView): String? {
        val assets = bundle.fxAssets ?: return null
        val conditions = HashSet<String>()
        if (ev.constructionPermille in 0..999) {
            conditions += "AWAITING_CONSTRUCTION"
            conditions += "PARTIALLY_CONSTRUCTED"
            conditions += "ACTIVELY_BEING_CONSTRUCTED"
        } else if (ev.healthPermille in 1..250) {
            conditions += "REALLYDAMAGED"
        } else if (ev.healthPermille in 251..500) {
            conditions += "DAMAGED"
        }
        if (conditions.isEmpty()) return null
        val state = assets.conditionStates.stateFor(ev.templateName, conditions) ?: return null
        val modelName = state.modelName ?: return null
        val base = bundle.baseModelNameOf(ev.templateName)
        if (base != null && base.equals(modelName, ignoreCase = true)) return null
        if (bundle.modelForModelName(modelName) == null) return null
        return "cs:$modelName"
    }

    /**
     * Ease the turret toward the snapshot's current target. Desired
     * yaw is the target's world bearing minus the unit's facing (the
     * composer's angles are model-space); pitch aims from the
     * turret's bind height at the target's ground point plus a small
     * body allowance, clamped to a sane gun arc. With no live target
     * the turret HOLDS its last aim (the retail units do not snap
     * back to center). Rates are presentation constants — the kernel
     * has no turret-traverse model and the INI's per-module rates are
     * not part of the loaded template data.
     */
    private fun updateAim(
        ev: GameSession.EntityView,
        rig: UnitRig,
        wp: Vec3,
        st: EntityAnim,
        dtSec: Float
    ) {
        if (dtSec <= 0f) return
        if (rig.yawJoints.isEmpty() && rig.pitchJoints.isEmpty()) return
        val txm = ev.targetXMilli ?: return
        val tym = ev.targetYMilli ?: return
        val tx = txm / 1000f + bundle.borderWorld
        val ty = tym / 1000f + bundle.borderWorld
        val dx = tx - wp.x
        val dy = ty - wp.y
        val dh = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (dh < 0.5f) return
        if (rig.yawJoints.isNotEmpty()) {
            val desiredYaw = wrapAngle(atan2(dy.toDouble(), dx.toDouble()).toFloat() - ev.facingRad)
            st.yaw = approachAngle(st.yaw, desiredYaw, TURRET_YAW_RATE * dtSec)
        }
        if (rig.pitchJoints.isNotEmpty()) {
            val aimZ = bundle.heightfield.heightAtWorld(tx, ty) + TARGET_AIM_LIFT
            val pivotIdx = rig.pitchJoints.first()
            val pivotZ = wp.z + rig.bindWorldZ(pivotIdx)
            val desiredPitch = atan2((aimZ - pivotZ).toDouble(), dh.toDouble()).toFloat()
                .coerceIn(MIN_PITCH_RAD, MAX_PITCH_RAD)
            st.pitch = approach(st.pitch, desiredPitch, TURRET_PITCH_RATE * dtSec)
        }
    }

    /**
     * The clip frame to pose with, by the clip's measured kind:
     * AMBIENT loops on the match clock at the clip's own rate;
     * FIRE_SPIN accumulates phase only while the unit fired within
     * the spin window (and holds it otherwise — the barrel coasts to
     * a stop wherever it was); UNTRIGGERED (one-shot) clips pose
     * through the entity's [EntityAnim.rigOneShot] player — slice
     * 28: the trigger is the entity's Fire events (the kernel models
     * no deployment state; in retail the deployment sequence runs
     * as the unit engages, and the first shot is the first modeled
     * moment it must have completed by). The shot plays once at the
     * clip's authored rate, unlooped, then the rig returns to bind.
     * Returns (frame, loop) — loop is false exactly for one-shots.
     */
    private fun clipFrameFor(
        rig: UnitRig,
        ev: GameSession.EntityView,
        snap: GameSession.GameSnapshot,
        st: EntityAnim,
        dtSec: Float,
        elapsedSec: Double
    ): Pair<Float?, Boolean> {
        val clip = rig.clip ?: return null to true
        return when (rig.clipKind) {
            ClipKind.AMBIENT -> ((elapsedSec * clip.frameRate) % clip.numFrames).toFloat() to true
            ClipKind.FIRE_SPIN -> {
                if (dtSec > 0f && ev.lastFiredTick >= 0 && snap.tick - ev.lastFiredTick <= SPIN_WINDOW_TICKS) {
                    st.spinFrame = (st.spinFrame + dtSec * clip.frameRate) % clip.numFrames
                }
                st.spinFrame to true
            }
            else -> {
                if (ev.lastFiredTick >= 0 && ev.lastFiredTick != st.lastRigFireTick) {
                    st.lastRigFireTick = ev.lastFiredTick
                    st.rigOneShot.trigger(clip, "ONCE", elapsedSec)
                }
                st.rigOneShot.frameAt(elapsedSec) to false
            }
        }
    }

    private fun wrapAngle(a: Float): Float {
        val twoPi = (2.0 * Math.PI).toFloat()
        var x = a % twoPi
        if (x > Math.PI.toFloat()) x -= twoPi
        if (x < -Math.PI.toFloat()) x += twoPi
        return x
    }

    /** Move [cur] toward [target] along the shortest arc by at most [maxStep]. */
    private fun approachAngle(cur: Float, target: Float, maxStep: Float): Float {
        val d = wrapAngle(target - cur)
        return when {
            d > maxStep -> cur + maxStep
            d < -maxStep -> cur - maxStep
            else -> target
        }
    }

    private fun approach(cur: Float, target: Float, maxStep: Float): Float = when {
        target > cur + maxStep -> cur + maxStep
        target < cur - maxStep -> cur - maxStep
        else -> target
    }

    private companion object {
        /** Plan rebuild cadence while rigged units are on the field: the authored clip rate (30 Hz). */
        const val ANIM_STEP_NANOS = 33_000_000L

        /** Turret yaw ease rate (rad/s), presentation constant. */
        const val TURRET_YAW_RATE = 2.6f

        /** Turret pitch ease rate (rad/s), presentation constant. */
        const val TURRET_PITCH_RATE = 1.6f

        /** Ticks after the last shot during which a FIRE_SPIN barrel keeps spinning (1.5 s at 30 Hz). */
        const val SPIN_WINDOW_TICKS = 45

        /** Aim point lift above the target's ground point (world units). */
        const val TARGET_AIM_LIFT = 1.5f

        /** Parity integration: world units per tread-texture repeat (presentation constant). */
        const val TREAD_REPEAT_WORLD = 10f

        /** Parity integration: per-frame billboard cap for the FX layer. */
        const val MAX_PARTICLE_QUADS = 2000

        /** Slice 28: frames a finished DYING pose is held before the body is released (1 s at the authored 30 fps). */
        const val DYING_HOLD_FRAMES = 30
        const val MIN_PITCH_RAD = -0.2f
        const val MAX_PITCH_RAD = 1.1f
    }

    /**
     * Slice 14: the overlay soup — selection discs + health bars, the
     * only triangles still built per snapshot. Discs draw for every
     * selected entity (model or not); bars need the model's bounds,
     * exactly as the slice-12 path behaved.
     */
    private fun buildOverlayTris(): List<RenderTri> {
        val snap = latest ?: return emptyList()
        if (snap === overlayCacheFor) return overlayCache
        val out = ArrayList<RenderTri>()
        val sel = selection
        for (ev in snap.entities) {
            if (ev.ownerId < 0) continue // neutral map statics are part of the static board
            val wp = worldPosOf(ev)
            // Slice 30 (D7): a blob shadow under every entity that
            // has a model — radius from the model's own bounds,
            // riding just above the ground (below the selection
            // disc's +0.4). No shadow pass exists in the engine;
            // this is the honest first step (see ShadowBlob).
            val modelData = bundle.modelFor(ev.templateName)
            if (modelData != null) {
                val extent = max(
                    modelData.boundsMax.x - modelData.boundsMin.x,
                    modelData.boundsMax.y - modelData.boundsMin.y
                ) / 2f
                if (extent > 0.5f) {
                    val groundZ = bundle.heightfield.heightAtWorld(wp.x, wp.y)
                    out += zhe.render3d.ShadowBlob.tris(wp.x, wp.y, groundZ + 0.25f, extent * 1.05f)
                }
            }
            if (ev.id in sel) {
                val own = ev.ownerId == snap.human.id
                out += selectionDisc(wp, ev.radiusMilli / 1000f + 3f, if (own) 0xFF2ECC40.toInt() else 0xFFE83838.toInt())
            }
            if (ev.healthPermille < 1000 || ev.id in sel) {
                val data = bundle.modelFor(ev.templateName) ?: continue
                val topZ = wp.z + (data.boundsMax.z - data.boundsMin.z) + 2.5f
                out += healthBar(wp.x, wp.y, topZ, max(ev.radiusMilli / 1000f, 4f), ev.healthPermille)
            }
            // Slice 17: a cyan construction-progress bar riding at the
            // structure's current (scaled) height.
            if (ev.constructionPermille < 1000) {
                val data = bundle.modelFor(ev.templateName)
                if (data != null) {
                    val topZ = wp.z +
                        (data.boundsMax.z - data.boundsMin.z) * ev.constructionPermille / 1000f + 2.5f
                    out += constructionBar(
                        wp.x, wp.y, topZ, max(ev.radiusMilli / 1000f, 4f), ev.constructionPermille
                    )
                }
            }
        }
        // Slice 17: the placement ghost — a flat footprint quad at the
        // ghost point, green when the kernel accepts the spot, red
        // with the reason in the panel when it does not.
        val pt = placementTemplate
        if (pt != null) {
            val r = (bundle.session.db.objectTemplate(pt)?.geometryMajorRadiusMilli ?: 10_000L) / 1000f
            val cx = ghostXMilli / 1000f + bundle.borderWorld
            val cy = ghostYMilli / 1000f + bundle.borderWorld
            val z = bundle.heightfield.heightAtWorld(cx, cy) + 0.6f
            val color = if (ghostValid) 0xFF2ECC40.toInt() else 0xFFE83838.toInt()
            val a = Vec3(cx - r, cy - r, z)
            val b = Vec3(cx + r, cy - r, z)
            val c = Vec3(cx + r, cy + r, z)
            val d = Vec3(cx - r, cy + r, z)
            out += flatTri(a, b, c, color)
            out += flatTri(a, c, d, color)
        }
        // Slice 30 (D8): skinned units no longer ride this soup —
        // their poses are instanced geometry in the unit plan (see
        // buildUnitPlan). The soup keeps only discs, bars, the
        // placement ghost and blob shadows.
        overlayCacheFor = snap
        overlayCache = out
        return out
    }

    // Slice 30 (D8): buildSkinnedTris + skinnedRenderData were
    // removed — posed skinned geometry is resolved by the bundle
    // (GameBundle.geometryFor "skin:" keys) and instanced through
    // the unit plan. skinPoseFor below still chooses the clips.

    /**
     * Slice 28: the presentation clip choice for one skinned unit,
     * driven only by authored data + modeled events:
     *  1. an active one-shot (firing clips authored ONCE) wins;
     *  2. firing (last shot inside the spin window): the state's
     *     USING_WEAPON_A / FIRING_A / PREATTACK_A animation — ONCE
     *     modes (re)trigger the one-shot on each new shot, LOOP
     *     modes become the ambient clip while the window lasts;
     *  3. moving: the MOVING state's animation, looped;
     *  4. idle: the current health state's IdleAnimation cycle —
     *     each entry plays its authored frame sub-range once (the
     *     authored mode is ONCE), then the next entry takes over;
     *     a state with only an Animation loops it.
     * Health conditions use the same presentation thresholds as the
     * condition-state model swap (<=25% REALLYDAMAGED, <=50%
     * DAMAGED). Returns (animation, frame, loop).
     */
    private fun skinPoseFor(
        ev: GameSession.EntityView,
        snap: GameSession.GameSnapshot,
        st: SkinState,
        assets: SkinAssets,
        states: zhe.render3d.TemplateConditionStates,
        nowSec: Double
    ): Triple<W3dAnimation, Float, Boolean>? {
        st.oneShot.frameAt(nowSec)?.let { f ->
            val clip = st.oneShot.activeClip
            if (clip != null) return Triple(clip, f, false)
        }
        val health = when {
            ev.healthPermille in 1..250 -> setOf("REALLYDAMAGED")
            ev.healthPermille in 251..500 -> setOf("DAMAGED")
            else -> emptySet()
        }
        fun stateWith(primary: String): zhe.render3d.ConditionStateRef? {
            val s = states.stateFor(ev.templateName, health + primary) ?: return null
            return if (primary in s.conditions) s else null
        }
        fun loopFrame(anim: W3dAnimation): Float {
            if (st.ambientAnim !== anim) {
                st.ambientAnim = anim
                st.ambientStartSec = nowSec
            }
            val rate = if (anim.frameRate > 0) anim.frameRate else 30
            return (((nowSec - st.ambientStartSec) * rate) % anim.numFrames).toFloat()
        }
        val firing = ev.lastFiredTick >= 0 && snap.tick - ev.lastFiredTick <= SPIN_WINDOW_TICKS
        if (firing) {
            val fireState = stateWith("USING_WEAPON_A") ?: stateWith("FIRING_A") ?: stateWith("PREATTACK_A")
            val anim = fireState?.animationName?.let { assets.animation(it) }
            if (fireState != null && anim != null) {
                val mode = fireState.animationMode ?: ""
                if (mode.contains("ONCE", ignoreCase = true)) {
                    if (st.lastFireTriggerTick != ev.lastFiredTick) {
                        st.lastFireTriggerTick = ev.lastFiredTick
                        st.oneShot.trigger(anim, fireState.animationMode, nowSec)
                    }
                    st.oneShot.frameAt(nowSec)?.let { f -> return Triple(anim, f, false) }
                } else {
                    return Triple(anim, loopFrame(anim), true)
                }
            }
        }
        if (ev.moving) {
            val moveState = stateWith("MOVING")
            val anim = moveState?.animationName?.let { assets.animation(it) }
            if (anim != null) return Triple(anim, loopFrame(anim), true)
        }
        val idleState = states.stateFor(ev.templateName, health)
        if (idleState != null && idleState.idleAnimations.isNotEmpty()) {
            val ref = idleState.idleAnimations[st.idlePick % idleState.idleAnimations.size]
            val anim = assets.animation(ref.animationName)
            if (anim != null) {
                val rate = if (anim.frameRate > 0) anim.frameRate else 30
                val start = (ref.startFrame ?: 0).coerceIn(0, anim.numFrames - 1)
                val end = (ref.endFrame ?: (anim.numFrames - 1)).coerceIn(start, anim.numFrames - 1)
                if (st.idleAnimName != ref.animationName) {
                    st.idleAnimName = ref.animationName
                    st.idleStartSec = nowSec
                }
                var frame = start + ((nowSec - st.idleStartSec) * rate).toFloat()
                if (frame > end) {
                    // This idle entry finished: advance the cycle.
                    st.idlePick++
                    st.idleAnimName = null
                    st.idleStartSec = nowSec
                    frame = start.toFloat()
                }
                return Triple(anim, frame, false)
            }
        }
        val idleAnim = idleState?.animationName?.let { assets.animation(it) }
        if (idleAnim != null) return Triple(idleAnim, loopFrame(idleAnim), true)
        // No authored clip resolved for the current state: hold the
        // first known animation at frame 0 rather than dropping the
        // unit (it still draws, in bind pose).
        val any = assets.animations.values.firstOrNull() ?: return null
        return Triple(any, 0f, false)
    }

    /**
     * Slice 28: DRAWABLE debris, rebuilt per GL frame from the FX
     * world's live pieces (the overlay cache is snapshot-paced, so
     * debris rides its own provider addition). Each piece draws its
     * named W3D model tumbling about +Z at its authored rate.
     */
    private fun buildDebrisTris(): List<RenderTri> {
        val world = fxWorld ?: return emptyList()
        val pieces = synchronized(fxLock) { world.debris.pieces.toList() }
        if (pieces.isEmpty()) return emptyList()
        val out = ArrayList<RenderTri>()
        for (p in pieces) {
            val data = bundle.modelForModelName(p.modelName) ?: continue
            val m = Mat4.translation(Vec3(p.x, p.y, p.z)) * Mat4.rotationZ(p.angleRad)
            out += transformTris(data.trisModelSpace, m)
        }
        return out
    }

    /** Slice 17: like [healthBar] but cyan — construction progress, not damage. */
    private fun constructionBar(cx: Float, cy: Float, z: Float, halfW: Float, permille: Int): List<RenderTri> {
        val halfD = 0.9f
        fun quad(x0: Float, x1: Float, color: Int): List<RenderTri> {
            val a = Vec3(x0, cy - halfD, z)
            val b = Vec3(x1, cy - halfD, z)
            val c = Vec3(x1, cy + halfD, z)
            val d = Vec3(x0, cy + halfD, z)
            return listOf(flatTri(a, b, c, color), flatTri(a, c, d, color))
        }
        val out = ArrayList<RenderTri>(4)
        out += quad(cx - halfW, cx + halfW, 0xFF202020.toInt())
        val fgW = 2f * halfW * permille / 1000f
        if (fgW > 0.05f) out += quad(cx - halfW, cx - halfW + fgW, 0xFF32C8E8.toInt())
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

    /** Ask the kernel about the current ghost spot (on the loop thread), then refresh the panel. */
    private fun refreshGhostValidity() {
        val t = placementTemplate ?: return
        val b = placementBuilderId
        val gx = ghostXMilli
        val gy = ghostYMilli
        pendingCommands += {
            val reason = bundle.session.validateBuild(b, t, gx, gy)
            ghostReason = reason
            ghostValid = reason == null
        }
        // Enqueued after the validity command, so the panel it computes
        // already carries the fresh verdict.
        requestPanelRefresh()
    }

    override fun onTap(x: Float, y: Float) {
        val snap = latest ?: return
        val ground = screenToGround(x, y) ?: return
        val (mx, my) = simMilliOf(ground)
        // Placement mode: a tap only moves the ghost.
        if (placementTemplate != null) {
            ghostXMilli = mx
            ghostYMilli = my
            refreshGhostValidity()
            return
        }
        // Slice 20: targeting mode — the tap IS the strike point.
        val swId = targetingStructureId
        if (swId >= 0) {
            targetingStructureId = -1
            pendingCommands += {
                val ok = bundle.session.orderLaunchSuperweapon(swId, mx, my)
                lastAction = if (ok) "Superweapon launched!" else "Superweapon not ready."
            }
            requestPanelRefresh()
            return
        }
        // Parity integration: a bar button's armed targeting state
        // completes on this tap, through the SelectionModel.
        if (barArmed) {
            barArmed = false
            pendingCommands += {
                val sm = selectionModel
                if (sm != null) {
                when (val r = sm.issueTarget(mx, my)) {
                    is SelectionModel.OrderResult.Applied ->
                        lastAction = "Order placed."
                    is SelectionModel.OrderResult.Rejected ->
                        lastAction = r.reason
                    is SelectionModel.OrderResult.Unsupported ->
                        lastAction = "Not supported yet — ${r.reason}"
                }
                }
                requestPanelRefresh()
            }
            return
        }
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
                // Slice 19: the selected template's own VoiceSelect line.
                val selName = h.templateName
                pendingCommands += { audioFeed?.select(bundle.session.tick, selName) }
            }
            h != null && h.ownerId == snap.ai.id -> {
                val mobiles = ownMobiles(snap, selection)
                if (mobiles.isNotEmpty()) {
                    val ids = mobiles
                    val targetId = h.id
                    val targetName = h.templateName
                    // Slice 19: the lead unit's VoiceAttack ack.
                    val ackName = snap.entities.firstOrNull { it.id == ids.first() }?.templateName
                    pendingCommands += {
                        val n = bundle.session.orderAttack(ids, targetId)
                        if (n > 0 && ackName != null) audioFeed?.attackAck(bundle.session.tick, ackName)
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
                        // Slice 19: the lead unit's VoiceMove ack.
                        val ackName = snap.entities.firstOrNull { it.id == ids.first() }?.templateName
                        pendingCommands += {
                            val n = bundle.session.orderMove(ids, mx, my)
                            if (n > 0 && ackName != null) audioFeed?.moveAck(bundle.session.tick, ackName)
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
        // Slice 20: in targeting mode a drag ends as a strike tap.
        if (targetingStructureId >= 0) {
            onTap(x1, y1)
            return
        }
        // Placement mode: a drag ends by moving the ghost to its end point.
        if (placementTemplate != null) {
            val ground = screenToGround(x1, y1) ?: return
            val (mx, my) = simMilliOf(ground)
            ghostXMilli = mx
            ghostYMilli = my
            refreshGhostValidity()
            return
        }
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
        val label: String,
        // Slice 17: builder palette (template name + cost) for the
        // selected builder, the cancel target for a selected site, and
        // the armed placement mode's verdict.
        val buildBuilderId: Int = -1,
        val buildOptions: List<Pair<String, Int>> = emptyList(),
        val siteId: Int = -1,
        val placementTemplate: String? = null,
        val placementValid: Boolean = false,
        // Slice 20: the selected own structure's superweapon state
        // (charge permille from the snapshot; -1 = not a superweapon
        // structure) and its research options, plus the armed
        // targeting mode's owner.
        val swStructureId: Int = -1,
        val swChargePermille: Int = -1,
        val swReady: Boolean = false,
        val research: List<GameSession.ResearchOptionView> = emptyList(),
        val targetingId: Int = -1,
        /** The single selected structure's id (research enqueue target). */
        val selectedId: Int = -1
    )

    /** The bar page as last computed on the loop thread (slot → button), for tap routing. */
    @Volatile
    private var currentBarButtons: Map<Int, ResolvedCommandButton> = emptyMap()

    /**
     * Parity integration: recompute the ControlBar's contents on the
     * loop thread (the SelectionModel syncs to the activity's
     * selection, resolves the primary's page, and reads the primary
     * factory's queue), then hand the immutable result to the view.
     * The armed mirror follows the model: a selection change that
     * drops the armed primary cancels the pending target there, and
     * [barArmed] follows it here.
     */
    private fun refreshBar() {
        val bar = controlBarView ?: return
        val assets = bundle.controlBar ?: return
        val sm = selectionModel ?: return
        pendingCommands += {
            val snap = latest
            if (snap != null) {
            sm.select(snap, selection)
            sm.prune(snap)
            barArmed = sm.hasPendingTarget
            val page = sm.barPage(assets.commandResolver, snap)
            val buttons = page?.buttons?.associateBy { it.slot } ?: emptyMap()
            currentBarButtons = buttons
            val primary = sm.primary(snap)
            val queue = if (primary != null && primary.isStructure) {
                try {
                    bundle.session.factoryQueue(primary.id)
                } catch (e: Exception) {
                    emptyList()
                }
            } else {
                emptyList()
            }
            val armedSlot = if (barArmed) {
                page?.buttons?.firstOrNull { it.def.name == sm.pendingButton?.def?.name }?.slot ?: -1
            } else {
                -1
            }
            // Slice 30 (D3): the bar shows CSF display labels and
            // Object-block cameo art — never raw template names.
            // Queue art falls back to the producer page's build
            // button for the same product when the Object corpus
            // does not name the item itself.
            val primaryName = primary?.templateName ?: ""
            val queueArt = queue.map { entry ->
                val byButton = buttons.values.firstOrNull {
                    it.def.objectName?.equals(entry.templateName, ignoreCase = true) == true
                }
                ControlBarView.QueueArt(
                    label = assets.displayLabel(entry.templateName)
                        ?: byButton?.label
                        ?: entry.templateName,
                    imageName = assets.cameoImageName(entry.templateName),
                    image = byButton?.image
                )
            }
            bar.setData(
                buttons = buttons,
                queue = queue,
                money = "$" + snap.human.cash,
                power = "${snap.human.powerProduced}/${snap.human.powerUsed}",
                primary = assets.displayLabel(primaryName) ?: primaryName,
                armed = armedSlot,
                primaryImage = assets.cameoImageName(primaryName),
                queueArt = queueArt
            )
            }
        }
    }

    /**
     * Parity integration: one command-slot tap. The press itself
     * runs on the loop thread through the SelectionModel — immediate
     * buttons dispatch now (produce / research / stop / cancel),
     * targeting buttons arm and complete on the next map tap, and
     * unsupported kinds come back as a status line + a bar shake,
     * never a fake success.
     */
    private fun onBarSlotTapped(slot: Int) {
        val button = currentBarButtons[slot]
        if (button == null) {
            lastAction = "Empty command slot."
            return
        }
        pendingCommands += {
            val snap = latest
            val sm = selectionModel
            if (snap != null && sm != null) {
            sm.select(snap, selection)
            when (val r = sm.pressButton(button, snap)) {
                is SelectionModel.PressResult.Applied ->
                    lastAction = if (r.result.detail.isNotEmpty()) {
                        "${button.label} — done (${r.result.detail})."
                    } else {
                        "${button.label} — done."
                    }
                is SelectionModel.PressResult.Armed -> {
                    barArmed = true
                    lastAction = "${button.label} — tap the target on the map."
                }
                is SelectionModel.PressResult.Rejected -> {
                    lastAction = "${button.label}: ${r.reason}"
                    controlBarView?.shake()
                }
                is SelectionModel.PressResult.Unsupported -> {
                    lastAction = "${button.label}: not supported yet — ${r.reason}"
                    controlBarView?.shake()
                }
            }
            }
            requestPanelRefresh()
        }
    }

    /**
     * Slice 28: one production-queue slot tap on the bar. The
     * queue the bar draws is the primary structure's, so the tap
     * cancels exactly that item through the SelectionModel on the
     * loop thread — the kernel refunds it (full cost before it
     * starts, the remaining tick fraction for the head item) and
     * the status line reports the refund. An empty slot or a
     * non-factory primary answers with the model's refusal and a
     * shake, never a fake cancel.
     */
    private fun onBarQueueTapped(index: Int) {
        pendingCommands += {
            val snap = latest
            val sm = selectionModel
            if (snap != null && sm != null) {
                sm.select(snap, selection)
                val primary = sm.primary(snap)
                if (primary == null || !primary.isStructure) {
                    lastAction = "Select a factory to cancel queued items."
                    controlBarView?.shake()
                } else {
                    when (val r = sm.issue(SelectionModel.OrderIntent.CancelQueueItem(primary.id, index))) {
                        is SelectionModel.OrderResult.Applied ->
                            lastAction = "Cancelled — ${r.detail}."
                        is SelectionModel.OrderResult.Rejected -> {
                            lastAction = "Cancel refused: ${r.reason}"
                            controlBarView?.shake()
                        }
                        is SelectionModel.OrderResult.Unsupported -> {
                            lastAction = "Cancel not supported — ${r.reason}"
                            controlBarView?.shake()
                        }
                    }
                }
            }
            requestPanelRefresh()
        }
    }

    /** Compute panel contents on the loop thread (it owns the session), then render on the UI thread. */
    private fun requestPanelRefresh() {
        refreshBar()
        if (!::bundle.isInitialized) return
        val session = bundle.session
        pendingCommands += {
            val sel = selection
            val armedTemplate = placementTemplate
            val data = if (armedTemplate != null) {
                // Slice 17: placement mode owns the panel.
                PanelData(
                    factoryId = null, factoryName = null, products = emptyList(),
                    label = "Place $armedTemplate — " +
                        (ghostReason ?: if (ghostValid) "ready" else "tap the map to preview the spot"),
                    placementTemplate = armedTemplate,
                    placementValid = ghostValid
                )
            } else if (targetingStructureId >= 0) {
                // Slice 20: targeting mode owns the panel until the
                // strike lands or the player cancels.
                PanelData(
                    factoryId = null, factoryName = null, products = emptyList(),
                    label = "Superweapon armed — tap a target on the map",
                    targetingId = targetingStructureId
                )
            } else if (sel.size == 1) {
                val id = sel.single()
                val view = latest?.entities?.firstOrNull { it.id == id }
                val buildable = if (view != null && view.ownerId == session.human.id) {
                    session.buildableStructures(id)
                } else {
                    emptyList()
                }
                when {
                    buildable.isNotEmpty() -> PanelData(
                        factoryId = null, factoryName = null, products = emptyList(),
                        label = "${view?.templateName ?: "Builder"} — build:",
                        buildBuilderId = id,
                        buildOptions = buildable.map { it.name to it.buildCost }
                    )
                    view != null && view.ownerId == session.human.id && view.constructionPermille < 1000 ->
                        PanelData(
                            factoryId = null, factoryName = null, products = emptyList(),
                            label = "${view.templateName} — under construction ${view.constructionPermille / 10}%",
                            siteId = id
                        )
                    else -> singleSelectionPanel(session, id, view)
                }
            } else if (sel.isEmpty()) {
                PanelData(null, null, emptyList(), "")
            } else {
                PanelData(null, null, emptyList(), "${sel.size} selected")
            }
            runOnUiThread { renderPanel(data) }
        }
    }

    /** The pre-slice-17 single-selection panel: factory products or an info label. */
    private fun singleSelectionPanel(
        session: GameSession, id: Int, view: GameSession.EntityView?
    ): PanelData {
        val products = session.productsOf(id)
        // Slice 20: research options + superweapon state ride the
        // same panel (a structure can offer any combination).
        val research = if (view != null && view.ownerId == session.human.id) {
            session.researchOptions(id)
        } else {
            emptyList()
        }
        val swId = if (view != null && view.ownerId == session.human.id &&
            view.superweaponChargePermille >= 0
        ) id else -1
        return if (products.isNotEmpty()) {
                    val queue = session.factoryQueue(id)
                    val name = session.sim.entity(id)?.template?.name ?: "Factory"
                    PanelData(
                        factoryId = id,
                        factoryName = name,
                        products = products.map { t ->
                            Triple(t.name, t.buildCost, queue.count { q -> q.templateName == t.name })
                        },
                        label = name,
                        swStructureId = swId,
                        swChargePermille = view?.superweaponChargePermille ?: -1,
                        swReady = view?.superweaponReady ?: false,
                        research = research,
                        selectedId = id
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
                    PanelData(
                        null, null, emptyList(), label,
                        swStructureId = swId,
                        swChargePermille = view?.superweaponChargePermille ?: -1,
                        swReady = view?.superweaponReady ?: false,
                        research = research,
                        selectedId = id
                    )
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
        // Slice 20: targeting mode offers only cancellation; the
        // strike itself is the next map tap (see onTap).
        if (data.targetingId >= 0) {
            panelLayout.addView(Button(this).apply {
                text = "Cancel targeting"
                setOnClickListener {
                    targetingStructureId = -1
                    lastAction = ""
                    requestPanelRefresh()
                }
            })
            return
        }
        // Slice 17: placement-mode actions.
        val pt = data.placementTemplate
        if (pt != null) {
            panelLayout.addView(Button(this).apply {
                text = "Place $pt here"
                isEnabled = data.placementValid
                setOnClickListener {
                    val b = placementBuilderId
                    val gx = ghostXMilli
                    val gy = ghostYMilli
                    pendingCommands += {
                        val err = bundle.session.orderBuild(b, pt, gx, gy)
                        if (err == null) {
                            placementTemplate = null
                            placementBuilderId = -1
                            ghostReason = null
                            lastAction = "Building $pt."
                        } else {
                            lastAction = "Cannot build: $err"
                        }
                    }
                    requestPanelRefresh()
                }
            })
            panelLayout.addView(Button(this).apply {
                text = "Cancel"
                setOnClickListener {
                    placementTemplate = null
                    placementBuilderId = -1
                    ghostReason = null
                    lastAction = ""
                    requestPanelRefresh()
                }
            })
            return
        }
        // Slice 17: a selected builder's build palette — tapping arms
        // placement mode for that structure.
        if (data.buildBuilderId >= 0) {
            val builderId = data.buildBuilderId
            for ((name, cost) in data.buildOptions) {
                panelLayout.addView(Button(this).apply {
                    text = "$name $$cost"
                    setOnClickListener {
                        placementBuilderId = builderId
                        placementTemplate = name
                        ghostValid = false
                        ghostReason = "tap the map to preview the spot"
                        lastAction = "Placing $name — tap a spot."
                        requestPanelRefresh()
                    }
                })
            }
            return
        }
        // Slice 17: a selected construction site offers cancellation
        // (the kernel refunds the un-built fraction).
        if (data.siteId >= 0) {
            val siteId = data.siteId
            panelLayout.addView(Button(this).apply {
                text = "Cancel construction (refund)"
                setOnClickListener {
                    pendingCommands += {
                        val ok = bundle.session.orderCancelConstruction(siteId)
                        lastAction = if (ok) "Construction cancelled." else "Cannot cancel."
                    }
                    requestPanelRefresh()
                }
            })
            return
        }
        // Slice 20: research buttons (real cost/time from the data;
        // researched/queued states disable the button) and the
        // superweapon launch button (charge % until READY).
        val researchFactoryId = data.selectedId
        for (opt in data.research) {
            val secs = (opt.totalTicks + 29) / 30
            panelLayout.addView(Button(this).apply {
                text = when {
                    opt.researched -> "✓ ${opt.upgradeName}"
                    opt.queued -> "Researching ${opt.upgradeName}…"
                    else -> "Research ${opt.upgradeName} $${opt.cost} (${secs}s)"
                }
                isEnabled = !opt.researched && !opt.queued && researchFactoryId >= 0
                setOnClickListener {
                    val fid2 = researchFactoryId
                    pendingCommands += {
                        val ok = bundle.session.enqueueResearch(fid2, opt.upgradeName)
                        lastAction = if (ok) "Researching ${opt.upgradeName}." else "Cannot research ${opt.upgradeName}."
                    }
                    requestPanelRefresh()
                }
            })
        }
        if (data.swStructureId >= 0) {
            val swId = data.swStructureId
            panelLayout.addView(Button(this).apply {
                text = if (data.swReady) {
                    "🚀 LAUNCH SUPERWEAPON"
                } else {
                    "Superweapon charging ${data.swChargePermille / 10}%"
                }
                isEnabled = data.swReady
                setOnClickListener {
                    targetingStructureId = swId
                    lastAction = "Superweapon armed — tap a target."
                    requestPanelRefresh()
                }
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
        // Slice 30 (D4): pin Locale.US like every other HUD format in
        // this file — the default locale localized the digits on an
        // Arabic device (Arabic-Indic digits, RTL-flipped order in
        // the screenshots). String.format without a locale is the
        // bug; Int.toString elsewhere was never affected.
        val time = String.format(java.util.Locale.US, "%d:%02d", secs / 60, secs % 60)
        // Slice 17: the human side's power balance; the low-power
        // warning blinks on a one-second cadence.
        val power = "⚡${snap.human.powerProduced}/${snap.human.powerUsed}" +
            if (snap.human.lowPower) {
                if (secs % 2 == 0) " ⚠ LOW POWER" else " ⚠"
            } else {
                ""
            }
        val base = "$${snap.human.cash} · Units ${snap.human.combatUnitCount} · " +
            "Structures ${snap.human.structureCount} · $time · $power" +
            if (audioMuted) " · 🔇" else ""
        // Slice 14: the renderer's frame counters, small under the
        // match line — the device-side numbers builds are compared by.
        val stats = glView.renderer.frameStats.summary()
        // Phase 0: measured phase timings (nanoTime around the real
        // phases, averaged over the last 30 samples) + the frame's
        // batch/instance counts — the numbers that separate "sim is
        // slow" from "render is slow" from "the frame pacing is off"
        // on the device itself.
        val r = glView.renderer
        val perf = String.format(
            java.util.Locale.US,
            "frame %.1f ms · draw %.1f ms · sim %.2f ms · snap %.2f ms · draws %d · batches %d · inst %d" +
                " · tex %d/%.0f MB ev %d",
            r.frameIntervalRing.avgMs(), r.drawTimeRing.avgMs(),
            simStepRing.avgMs(), snapshotRing.avgMs(),
            r.frameStats.lastDrawCalls, r.lastBatches, r.lastInstances,
            r.textureResidentCount, r.textureResidentBytes / 1048576.0, r.textureEvictions
        )
        hudView.text = (if (lastAction.isEmpty()) base else "$base\n$lastAction") + "\n" + stats + "\n" + perf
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
