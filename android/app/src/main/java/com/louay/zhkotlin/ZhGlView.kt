package com.louay.zhkotlin

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.MotionEvent
import zhe.render3d.BlendSpec
import zhe.render3d.FrameStats
import zhe.render3d.InstanceBatch
import zhe.render3d.InstanceBatchPlanner
import zhe.render3d.ModelRenderData
import zhe.render3d.RenderTexture
import zhe.render3d.RenderTri
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.tan

/**
 * Parity integration: one camera-facing particle billboard, built by
 * the game activity from the FX sim's live particles. [corners] is 4
 * world-space corners (xyz each) in bottom-left, bottom-right,
 * top-right, top-left order; the renderer pairs them with UVs
 * (0,0) (1,0) (1,1) (0,1). Color/alpha are the particle's sampled
 * keyframe values at its current age, as 0..1 GL floats — the
 * provider normalizes the engine's authored 0..255 color scale
 * by 255 when building quads (slice 28 integration fix);
 * [additive] selects the blend bucket (the template's ADDITIVE
 * shader family).
 */
class ParticleQuad(
    val texture: RenderTexture?,
    val corners: FloatArray,
    val r: Float, val g: Float, val b: Float, val a: Float,
    val additive: Boolean
)

/**
 * Slice 9 GL renderer: the engine's RenderTri world (the same triangles
 * the JVM software rasterizer draws) uploaded to OpenGL ES 3.0.
 *
 * Why ES 3.0 (not 2.0): VAOs keep per-batch state setup trivial, and
 * ES 3.0 textures have no power-of-two restrictions — the engine's
 * baked terrain atlas is 1640x1640 and needs repeat wrapping AND
 * mipmaps, which ES 2.0 cannot do on NPOT textures. minSdk 26
 * hardware supports ES 3.0 essentially universally.
 *
 * Shading mirrors the software renderer: one fixed directional light,
 * Lambert diffuse with the same 0.38 ambient floor, two-sided normal
 * flip, per-texel tint multiply (house-color surfaces). UVs pass
 * through unchanged — RenderTexture rows are already stored in W3D
 * UV order (v = 0 is the first uploaded row), so GL sampling with
 * REPEAT wrap matches RenderTexture.sample's wrap semantics.
 */
class ZhRenderer : GLSurfaceView.Renderer {

    @Volatile
    var packet: RenderPacket? = null
    @Volatile
    var azimuthDeg: Float = -38f
    @Volatile
    var elevationDeg: Float = 30f
    @Volatile
    var distance: Float = 60f
    @Volatile
    var targetX: Float = 0f
    @Volatile
    var targetY: Float = 0f
    @Volatile
    var targetZ: Float = 0f
    @Volatile
    var minDistance: Float = 5f
    @Volatile
    var maxDistance: Float = 400f

    /**
     * Slice 12: live per-frame triangles for the playable match (unit
     * models at sim positions, health bars, selection markers), built
     * by the game activity from the latest published snapshot. When
     * set, it replaces the animated-model path. The provider runs on
     * the GL thread and must only read immutable snapshots.
     */
    @Volatile
    var dynamicProvider: (() -> List<RenderTri>)? = null

    /**
     * Slice 14: the instanced unit path — the game activity's draw
     * plan (per-template instance batches from the latest snapshot,
     * built by the pure [InstanceBatchPlanner]) plus the resolver
     * that turns a template key into its model-space geometry. When
     * [unitProvider] is set it takes over unit drawing from
     * [dynamicProvider]: template geometry uploads ONCE per key into
     * static VBOs, and a frame uploads only instance matrices
     * (19 floats per unit). The resolver runs on the GL thread (the
     * bundle's model cache is synchronized) and may return null for
     * a template with no renderable model — that batch is skipped.
     */
    @Volatile
    var unitProvider: (() -> List<InstanceBatch>)? = null

    @Volatile
    var unitGeometry: ((String) -> ModelRenderData?)? = null

    /**
     * Slice 14: the small flat-quad overlay (health bars + selection
     * discs) drawn after the instanced units through the legacy
     * dynamic buffer — the only triangle soup left on the per-frame
     * path, and tiny by construction. Runs on the GL thread.
     */
    @Volatile
    var overlayProvider: (() -> List<RenderTri>)? = null

    /**
     * Parity integration: live particle billboards from the FX sim,
     * built per frame by the game activity (GL thread). Drawn after
     * the overlay with the dedicated particle program (no lighting —
     * the templates' colors are authored final), depth-tested but
     * not depth-writing, in two blend buckets (additive / alpha).
     */
    @Volatile
    var particleProvider: (() -> List<ParticleQuad>)? = null

    /**
     * The camera's right and up vectors in world space, for billboard
     * construction on the activity side. Derived from the same
     * azimuth/elevation the view matrix uses (world up = +Z).
     */
    fun cameraBasis(): Pair<zhe.w3d.Vec3, zhe.w3d.Vec3> {
        val az = Math.toRadians(azimuthDeg.toDouble())
        val el = Math.toRadians(elevationDeg.toDouble())
        // Forward: from the eye toward the target.
        val fx = (-cos(el) * cos(az)).toFloat()
        val fy = (-cos(el) * sin(az)).toFloat()
        val fz = (-sin(el)).toFloat()
        // Right = forward x worldUp(0,0,1) = (fy, -fx, 0), normalized.
        var rx = fy
        var ry = -fx
        var rz = 0f
        val rl = Math.sqrt((rx * rx + ry * ry + rz * rz).toDouble()).toFloat()
        if (rl > 1e-6f) { rx /= rl; ry /= rl; rz /= rl }
        // Up = right x forward.
        val ux = ry * fz - rz * fy
        val uy = rz * fx - rx * fz
        val uz = rx * fy - ry * fx
        return zhe.w3d.Vec3(rx, ry, rz) to zhe.w3d.Vec3(ux, uy, uz)
    }

    /** Slice 14: per-frame counters (fps / tris / draws / upload bytes) for the game HUD. */
    val frameStats = FrameStats()

    @Volatile
    var viewportWidth: Int = 0
        private set
    @Volatile
    var viewportHeight: Int = 0
        private set

    /** Called from the UI/loader thread when a packet becomes current. */
    fun applyPacket(p: RenderPacket) {
        packet = p
        targetX = p.focusCenter.x
        targetY = p.focusCenter.y
        targetZ = p.focusCenter.z
        distance = p.suggestedDistance
        elevationDeg = p.suggestedElevation
        minDistance = max(1f, p.focusRadius * 0.2f)
        maxDistance = p.focusRadius * 8f + p.suggestedDistance
    }

    private var program = 0
    private var uMvp = 0
    private var uTex = 0
    private var uLightDir = 0
    private var uAlphaCutoff = 0
    private var uTwoSided = 0
    private var instProgram = 0
    private var uInstMvp = 0
    private var uInstTex = 0
    private var uInstLightDir = 0
    private var uInstAlphaCutoff = 0
    private var uInstTwoSided = 0
    private var particleProgram = 0
    private var uParticleMvp = 0
    private var uParticleTex = 0
    private var particleVao = 0
    private var particleVbo = 0

    /** GL_TEXTURE_MAX_ANISOTROPY_EXT value to apply (0 = extension absent). */
    private var maxAniso = 0f
    private var whiteTexture = 0

    // ------------------------------------------------------------ phase 1: bounded texture cache

    /**
     * Phase 1: one cached GL texture. [pixelBytes] is the base-level
     * pixel footprint (width × height × 4) — the CPU IntArray the key
     * holds, and the number the GPU allocation starts from (mipmaps
     * add ≈ 1/3 on top). [lastUsedFrame] is the renderer frame stamp
     * of the last bind/upload through [textureFor].
     */
    private class TextureEntry(val glId: Int, val pixelBytes: Long, var lastUsedFrame: Long)

    /**
     * The texture residency budget, in base-level pixel bytes.
     *
     * Justification from the shipped corpus (measured 2026-10-26 by
     * censusing the DDS headers of Textures.big + TexturesZH.big:
     * 7,112 DDS files, ~1.75 GB of base-level pixels in total, so
     * residency must stay a small slice of the corpus): the modal
     * texture is 256×256 = 256 KiB, the largest common class is
     * 512×512 = 1 MiB, and the engine's baked terrain atlas is
     * 1640×1640 ≈ 10.3 MiB. A 128 MiB budget therefore holds the
     * atlas plus ~120 largest-class or ~500 modal textures — far
     * above one frame's binds (the static batch groups + the visible
     * templates' groups, dozens of draw calls) — while capping the
     * pre-phase-1 behaviour, where the cache grew monotonically for
     * the context's whole life and nothing ever called
     * glDeleteTextures (the phase-0 audit's top OOM suspect: cycling
     * viewer models or maps accumulated every texture ever shown).
     *
     * Slice 26 (owner's headroom order: «خليه ياخذ 2 جيجا ذاكرة لكل
     * تحميل» — let it take 2 GB per load): this cache's share of the
     * combined ~2 GB per-load budget is a 1 GiB ceiling (was
     * 128 MiB). The manifest already requests
     * android:largeHeap="true" — the maximum heap the device
     * grants — so the heap was never the binding limit; this
     * conservative cap was. The ceiling fills only as textures are
     * actually bound, and LRU eviction stays in force, so a device
     * that grants less heap degrades instead of dying. 1 GiB holds
     * the atlas plus ~1000 largest-class or ~4000 modal textures.
     */
    private val textureCacheByteCap = TEXTURE_CACHE_BYTE_CAP

    /** Access-ordered: iteration order is least-recently-used first. GL thread only. */
    private val textureCache = LinkedHashMap<RenderTexture, TextureEntry>(64, 0.75f, true)
    private var textureCacheBytes = 0L

    /** Monotonic frame counter, bumped at the top of every draw; stamps texture uses. */
    private var frameStamp = 0L

    /**
     * GL ids a live batch has BAKED IN: the current static batches'
     * textures and every resident template group's textures. Those
     * ids are stored in [Batch]/[TemplateGroup] at build time and
     * are NOT re-resolved through [textureFor] per frame, so the
     * frame stamp alone cannot prove them unused — evicting one
     * would leave a live batch sampling a deleted texture. The set
     * is recomputed whenever the static batches are rebuilt or a
     * template batch lands (both rare, GL-thread events).
     */
    private val pinnedTextureIds = HashSet<Int>()

    /** Textures evicted by the budget since this renderer was created (HUD + crash state). */
    @Volatile
    var textureEvictions: Int = 0
        private set

    /** Textures currently resident in the cache (HUD + crash state). */
    @Volatile
    var textureResidentCount: Int = 0
        private set

    /** Base-level pixel bytes currently resident in the cache (HUD + crash state). */
    @Volatile
    var textureResidentBytes: Long = 0L
        private set
    private var builtFor: RenderPacket? = null
    private var staticBatches: List<Batch> = emptyList()
    private var dynamicVao = 0
    private var dynamicVbo = 0
    private var startNanos = 0L

    private class Batch(
        val textureGl: Int, val vao: Int, val vbo: Int, val vertexCount: Int,
        /** Slice 15: the authored material state this batch draws under. */
        val blend: BlendSpec,
        /** Slice 30 (D1): false = cull back faces for this batch. */
        val twoSided: Boolean = true
    )

    /**
     * Slice 14: one template's GPU residency — its model-space
     * geometry split into texture groups (each a static VBO + VAO
     * that also binds the shared instance VBO at attributes 4..8),
     * uploaded exactly once. Null values in [templateBatches] mark a
     * key whose resolver found no renderable model.
     */
    private class TemplateBatch(
        val groups: List<TemplateGroup>,
        val instanceVbo: Int,
        var instanceCapacity: Int
    ) {
        /**
         * Phase 0 hot-path fix: the reusable direct buffer this
         * batch's packed instances are staged through. Before, every
         * batch on every frame allocated a fresh direct ByteBuffer
         * (a native allocation + GC pressure at 60 Hz × batches).
         * Grow-only: reallocated only when a frame needs more room.
         */
        var stagingBuffer: FloatBuffer? = null
        var stagingFloats: Int = 0
    }

    private class TemplateGroup(
        val textureGl: Int, val vao: Int, val vertexCount: Int,
        /** Slice 15: the authored material state this group draws under. */
        val blend: BlendSpec,
        /** Slice 30 (D1): false = cull back faces for this group. */
        val twoSided: Boolean = true,
        /** Slice 30 (D8): the geometry VBO behind [vao], kept so LRU eviction can free it. */
        val geoVbo: Int = 0
    )

    /** Insertion-ordered: slice 30 (D8) evicts the oldest skin poses first. */
    private val templateBatches = LinkedHashMap<String, TemplateBatch?>()

    /** Geometry keys already uploaded — the GL mirror of the planner's contract. */
    private val uploadedGeometryKeys = HashSet<String>()

    /** Per-frame counters, reset at the top of onDrawFrame and published to [frameStats] at the end. */
    private class FrameCounters {
        var triangles = 0
        var drawCalls = 0
        var uploadCalls = 0
        var uploadBytes = 0L

        /** Phase 0 HUD: non-empty unit batches drawn this frame. */
        var batches = 0

        /** Phase 0 HUD: unit instances drawn this frame. */
        var instances = 0
        fun reset() {
            triangles = 0; drawCalls = 0; uploadCalls = 0; uploadBytes = 0L
            batches = 0; instances = 0
        }
        fun uploaded(bytes: Int) {
            uploadCalls++
            uploadBytes += bytes
        }
    }

    private val frameCounters = FrameCounters()

    // ------------------------------------------------------------ phase 0: perf HUD timings

    /** Frame interval (start-to-start), averaged over the last 30 frames. GL thread writes. */
    val frameIntervalRing = NanoRing(30)

    /** onDrawFrame body duration, averaged over the last 30 frames. GL thread writes. */
    val drawTimeRing = NanoRing(30)

    /** Unit batches drawn by the most recent frame (0 on the viewer paths). */
    @Volatile
    var lastBatches: Int = 0
        private set

    /** Unit instances drawn by the most recent frame. */
    @Volatile
    var lastInstances: Int = 0
        private set

    private var lastFrameStartNanos = 0L

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // Phase 0: a shader/GL failure here used to kill the GL
        // thread silently (a "sudden exit"). Record it, then let it
        // propagate exactly as before.
        try {
            onSurfaceCreatedInner()
        } catch (t: Throwable) {
            CrashTrap.recordFatal(t, "GL onSurfaceCreated")
            throw t
        }
    }

    private fun onSurfaceCreatedInner() {
        GLES30.glClearColor(0.066f, 0.078f, 0.102f, 1f) // SoftwareRenderer.DEFAULT_BACKGROUND
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        // Slice 30 (D1): hardware culling stays OFF — per-mesh culling
        // is done in the shared fragment shader (uTwoSided discard),
        // keyed per batch like the material state.
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        // Slice 15: anisotropic filtering capability, probed once per
        // context (terrain atlas + ground textures at grazing angles).
        maxAniso = 0f
        val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
        if (extensions.split(' ').contains("GL_EXT_texture_filter_anisotropic")) {
            val values = FloatArray(1)
            GLES30.glGetFloatv(GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT, values, 0)
            if (values[0] > 1f) maxAniso = minOf(values[0], 8f)
        }
        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        uMvp = GLES30.glGetUniformLocation(program, "uMvp")
        uTex = GLES30.glGetUniformLocation(program, "uTex")
        uLightDir = GLES30.glGetUniformLocation(program, "uLightDir")
        uAlphaCutoff = GLES30.glGetUniformLocation(program, "uAlphaCutoff")
        uTwoSided = GLES30.glGetUniformLocation(program, "uTwoSided")
        instProgram = buildProgram(INSTANCED_VERTEX_SHADER, FRAGMENT_SHADER)
        uInstMvp = GLES30.glGetUniformLocation(instProgram, "uMvp")
        uInstTex = GLES30.glGetUniformLocation(instProgram, "uTex")
        uInstLightDir = GLES30.glGetUniformLocation(instProgram, "uLightDir")
        uInstAlphaCutoff = GLES30.glGetUniformLocation(instProgram, "uAlphaCutoff")
        uInstTwoSided = GLES30.glGetUniformLocation(instProgram, "uTwoSided")
        particleProgram = buildProgram(PARTICLE_VERTEX_SHADER, PARTICLE_FRAGMENT_SHADER)
        uParticleMvp = GLES30.glGetUniformLocation(particleProgram, "uMvp")
        uParticleTex = GLES30.glGetUniformLocation(particleProgram, "uTex")
        whiteTexture = uploadTexture(1, 1, intArrayOf(0xFFFFFFFF.toInt()))
        // The old context is dead: its texture ids are gone with it,
        // so this is bookkeeping only (no glDeleteTextures against a
        // fresh context), exactly like the batch clears below.
        textureCache.clear()
        textureCacheBytes = 0L
        pinnedTextureIds.clear()
        publishTextureStats()
        staticBatches = emptyList()
        builtFor = null
        // A fresh GL context invalidates every template batch handle.
        templateBatches.clear()
        uploadedGeometryKeys.clear()
        val vaoArr = IntArray(1)
        GLES30.glGenVertexArrays(1, vaoArr, 0)
        dynamicVao = vaoArr[0]
        val vboArr = IntArray(1)
        GLES30.glGenBuffers(1, vboArr, 0)
        dynamicVbo = vboArr[0]
        val pVaoArr = IntArray(1)
        GLES30.glGenVertexArrays(1, pVaoArr, 0)
        particleVao = pVaoArr[0]
        val pVboArr = IntArray(1)
        GLES30.glGenBuffers(1, pVboArr, 0)
        particleVbo = pVboArr[0]
        startNanos = System.nanoTime()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        viewportWidth = width
        viewportHeight = height
        if (height > 0) currentAspect = width.toFloat() / height.toFloat()
    }

    override fun onDrawFrame(gl: GL10?) {
        // Phase 0: measure the real frame interval + draw duration
        // (nanoTime around the actual phases), and trap any failure
        // into the crash report before it kills the GL thread.
        val frameStart = System.nanoTime()
        if (lastFrameStartNanos != 0L) frameIntervalRing.add(frameStart - lastFrameStartNanos)
        lastFrameStartNanos = frameStart
        try {
            drawFrameInner()
        } catch (t: Throwable) {
            CrashTrap.recordFatal(t, "GL onDrawFrame")
            throw t
        } finally {
            drawTimeRing.add(System.nanoTime() - frameStart)
        }
    }

    private fun drawFrameInner() {
        frameCounters.reset()
        frameStamp++
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        val p = packet
        if (p == null) {
            lastBatches = 0
            lastInstances = 0
            frameStats.onFrame(System.nanoTime(), 0, 0, 0, 0)
            return
        }
        // Static scene: batches are built (uploaded) exactly once per
        // packet identity and drawn from the resident VBOs every frame
        // after — zero per-frame upload for the 364,714-triangle board.
        if (builtFor !== p) {
            deleteBatches(staticBatches)
            staticBatches = buildBatches(p.staticTris)
            builtFor = p
            // The new batches baked their texture ids in; the old
            // packet's ids stop being pinned here (its batches were
            // just deleted above).
            refreshTexturePins()
        }
        val mvp = computeMvp(currentAspect)

        useMainProgram(mvp)
        for (batch in staticBatches) {
            applyBlendState(batch.blend, uAlphaCutoff)
            GLES30.glUniform1f(uTwoSided, if (batch.twoSided) 1f else 0f)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, batch.textureGl)
            GLES30.glBindVertexArray(batch.vao)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, batch.vertexCount)
            frameCounters.triangles += batch.vertexCount / 3
            frameCounters.drawCalls++
        }

        val units = unitProvider
        if (units != null) {
            // Slice 14 path: instanced units + the small overlay soup.
            drawInstancedUnits(units(), mvp)
            val overlay = overlayProvider
            if (overlay != null) {
                val tris = overlay()
                if (tris.isNotEmpty()) {
                    useMainProgram(mvp)
                    drawDynamic(tris)
                }
            }
            val particles = particleProvider
            if (particles != null) {
                val quads = particles()
                if (quads.isNotEmpty()) drawParticles(quads, mvp)
            }
        } else if (dynamicProvider != null) {
            val tris = dynamicProvider!!()
            if (tris.isNotEmpty()) {
                drawDynamic(tris)
            }
        } else if (p.isAnimated) {
            val anim = p.anim!!
            val elapsedSec = (System.nanoTime() - startNanos) / 1e9f
            val frame = (elapsedSec * anim.frameRate) % anim.numFrames
            val tris = p.modelTrianglesAt(frame)
            if (tris.isNotEmpty()) {
                drawDynamic(tris)
            }
        }
        GLES30.glBindVertexArray(0)
        // Leave the context in the neutral state the frame started
        // from, whatever the last material group set.
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDepthMask(true)
        lastBatches = frameCounters.batches
        lastInstances = frameCounters.instances
        frameStats.onFrame(
            System.nanoTime(),
            frameCounters.triangles, frameCounters.drawCalls,
            frameCounters.uploadCalls, frameCounters.uploadBytes
        )
    }

    /**
     * Slice 15: apply one material group's render state — the exact
     * blend factors the W3D shader authored (the factor codes map 1:1
     * onto the GL enums of the same names), its depth-write flag, and
     * the alpha-test cutoff (0 = test off) as a fragment uniform.
     */
    private fun applyBlendState(spec: BlendSpec, uCutoffLocation: Int) {
        if (spec.needsBlendPass) {
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(glFactor(spec.srcBlend), glFactor(spec.dstBlend))
        } else {
            GLES30.glDisable(GLES30.GL_BLEND)
        }
        GLES30.glDepthMask(spec.depthWrite)
        GLES30.glUniform1f(
            uCutoffLocation,
            if (spec.alphaTest) BlendSpec.ALPHA_TEST_CUTOFF else 0f
        )
    }

    /** W3D blend factor code -> the GL enum of the same name. */
    private fun glFactor(code: Int): Int = when (code) {
        0 -> GLES30.GL_ZERO
        1 -> GLES30.GL_ONE
        2 -> GLES30.GL_SRC_COLOR
        3 -> GLES30.GL_ONE_MINUS_SRC_COLOR
        4 -> GLES30.GL_SRC_ALPHA
        5 -> GLES30.GL_ONE_MINUS_SRC_ALPHA
        6 -> GLES30.GL_DST_ALPHA
        7 -> GLES30.GL_ONE_MINUS_DST_ALPHA
        else -> GLES30.GL_ONE
    }

    /** Bind the slice-9 program and set its per-frame uniforms (MVP + the fixed light). */
    private fun useMainProgram(mvp: FloatArray) {
        GLES30.glUseProgram(program)
        GLES30.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        // Same fixed light as the JVM probes: normalize(0.45, -0.35, 0.85).
        val ll = 1f / Math.sqrt(0.45 * 0.45 + 0.35 * 0.35 + 0.85 * 0.85).toFloat()
        GLES30.glUniform3f(uLightDir, 0.45f * ll, -0.35f * ll, 0.85f * ll)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUniform1i(uTex, 0)
    }

    /**
     * Cast the pick ray for NDC point ([ndcX], [ndcY]) and march it
     * against the ground surface ([heightAt] in full-grid world
     * coordinates), returning the world point where the ray meets the
     * terrain — the game input's ground truth. Coarse march (2-unit
     * steps) + bisection refinement; null when the ray never reaches
     * the ground inside the frustum's far range.
     */
    fun screenRayToGround(ndcX: Float, ndcY: Float, heightAt: (Float, Float) -> Float): zhe.w3d.Vec3? {
        val inv = FloatArray(16)
        if (!Matrix.invertM(inv, 0, computeMvp(currentAspect), 0)) return null
        fun unproject(z: Float): FloatArray {
            val v = floatArrayOf(ndcX, ndcY, z, 1f)
            val out = FloatArray(4)
            Matrix.multiplyMV(out, 0, inv, 0, v, 0)
            val w = out[3]
            if (w == 0f) return out
            return floatArrayOf(out[0] / w, out[1] / w, out[2] / w, 1f)
        }
        val near = unproject(-1f)
        val far = unproject(1f)
        val dx = far[0] - near[0]
        val dy = far[1] - near[1]
        val dz = far[2] - near[2]
        val len = Math.sqrt((dx * dx + dy * dy + dz * dz).toDouble()).toFloat()
        if (len <= 0f) return null
        val ux = dx / len; val uy = dy / len; val uz = dz / len
        fun groundGap(t: Float): Float =
            (near[2] + uz * t) - heightAt(near[0] + ux * t, near[1] + uy * t)
        var prevT = 0f
        var t = 2f
        while (t <= len) {
            if (groundGap(t) <= 0f) {
                var lo = prevT
                var hi = t
                repeat(10) {
                    val mid = (lo + hi) / 2f
                    if (groundGap(mid) <= 0f) hi = mid else lo = mid
                }
                val hit = (lo + hi) / 2f
                return zhe.w3d.Vec3(near[0] + ux * hit, near[1] + uy * hit, near[2] + uz * hit)
            }
            prevT = t
            t += 2f
        }
        return null
    }

    /** Project a world point to view pixels (null when behind the camera). For box-select hit tests. */
    fun projectToScreen(p: zhe.w3d.Vec3): FloatArray? {
        if (viewportWidth == 0 || viewportHeight == 0) return null
        val mvp = computeMvp(currentAspect)
        val v = floatArrayOf(p.x, p.y, p.z, 1f)
        val out = FloatArray(4)
        Matrix.multiplyMV(out, 0, mvp, 0, v, 0)
        val w = out[3]
        if (w <= 0f) return null
        val ndcX = out[0] / w
        val ndcY = out[1] / w
        return floatArrayOf(
            (ndcX + 1f) / 2f * viewportWidth,
            (1f - ndcY) / 2f * viewportHeight
        )
    }

    private var currentAspect: Float = 1f

    /**
     * Phase 0 hot-path fix: computeMvp used to allocate three fresh
     * FloatArray(16) per call — and it runs once per drawn frame AND
     * once per entity in a box-select hit test (projectToScreen).
     * The scratch arrays are now thread-local (the GL thread and the
     * UI thread both call in) and the RESULT is a fresh array only
     * where callers retain it; the frame path uses [mvpScratch].
     */
    private val mvpScratch = ThreadLocal.withInitial { FloatArray(16) }
    private val projScratch = ThreadLocal.withInitial { FloatArray(16) }
    private val viewScratch = ThreadLocal.withInitial { FloatArray(16) }

    private fun computeMvp(aspectIn: Float): FloatArray {
        val aspect = if (aspectIn <= 0f) 1f else aspectIn
        currentAspect = aspect
        val proj = projScratch.get()
        val near = max(0.1f, distance * 0.002f)
        val far = distance + maxDistance * 2f + 1000f
        Matrix.perspectiveM(proj, 0, 40f, aspect, near, far)
        val az = Math.toRadians(azimuthDeg.toDouble())
        val el = Math.toRadians(elevationDeg.toDouble())
        val ex = targetX + (distance * cos(el) * cos(az)).toFloat()
        val ey = targetY + (distance * cos(el) * sin(az)).toFloat()
        val ez = targetZ + (distance * sin(el)).toFloat()
        val view = viewScratch.get()
        Matrix.setLookAtM(view, 0, ex, ey, ez, targetX, targetY, targetZ, 0f, 0f, 1f)
        val mvp = mvpScratch.get()
        Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)
        return mvp
    }

    // ------------------------------------------------------------ GL data

    private fun buildBatches(tris: List<RenderTri>): List<Batch> {
        if (tris.isEmpty()) return emptyList()
        // Slice 15: batches are keyed by (texture, material state) and
        // ordered opaque/cutout first, blend-authored last — the GL
        // mirror of the software renderer's two passes.
        // Slice 30: the key gains the triangle's two-sided flag (D1).
        val byKey = LinkedHashMap<Triple<RenderTexture?, BlendSpec, Boolean>, MutableList<RenderTri>>()
        for (t in tris) {
            val texKey = if (t.texture != null && t.uv != null) t.texture else null
            byKey.getOrPut(Triple(texKey, t.blend, t.twoSided)) { mutableListOf() } += t
        }
        val out = mutableListOf<Batch>()
        for ((key, group) in byKey) {
            val (tex, blend, twoSided) = key
            val data = interleave(group)
            val vaoArr = IntArray(1)
            GLES30.glGenVertexArrays(1, vaoArr, 0)
            GLES30.glBindVertexArray(vaoArr[0])
            val vboArr = IntArray(1)
            GLES30.glGenBuffers(1, vboArr, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboArr[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.capacity() * 4, data, GLES30.GL_STATIC_DRAW)
            frameCounters.uploaded(data.capacity() * 4)
            setupAttribs()
            GLES30.glBindVertexArray(0)
            val glTex = if (tex == null) whiteTexture else textureFor(tex)
            out += Batch(glTex, vaoArr[0], vboArr[0], group.size * 3, blend, twoSided)
        }
        out.sortBy { if (it.blend.needsBlendPass) 1 else 0 }
        return out
    }

    /** Release a replaced packet's static batches (the pre-slice-14 code leaked them per switch). */
    private fun deleteBatches(batches: List<Batch>) {
        for (b in batches) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(b.vao), 0)
            GLES30.glDeleteBuffers(1, intArrayOf(b.vbo), 0)
        }
    }

    private fun drawDynamic(tris: List<RenderTri>) {
        // Animated models in this engine are small (hundreds of
        // triangles); regroup + re-upload per frame is the simplest
        // correct path and costs nothing measurable at this scale.
        // Slice 15: groups are keyed by (texture, material state) and
        // drawn opaque/cutout first, blend-authored last.
        // Slice 30: the key gains the triangle's two-sided flag (D1).
        val byKey = LinkedHashMap<Triple<RenderTexture?, BlendSpec, Boolean>, MutableList<RenderTri>>()
        for (t in tris) {
            val texKey = if (t.texture != null && t.uv != null) t.texture else null
            byKey.getOrPut(Triple(texKey, t.blend, t.twoSided)) { mutableListOf() } += t
        }
        val groups = byKey.entries.sortedBy { if (it.key.second.needsBlendPass) 1 else 0 }
        GLES30.glBindVertexArray(dynamicVao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, dynamicVbo)
        setupAttribs()
        for ((key, group) in groups) {
            val (tex, blend, twoSided) = key
            val data = interleave(group)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.capacity() * 4, data, GLES30.GL_DYNAMIC_DRAW)
            frameCounters.uploaded(data.capacity() * 4)
            val glTex = if (tex == null) whiteTexture else textureFor(tex)
            applyBlendState(blend, uAlphaCutoff)
            GLES30.glUniform1f(uTwoSided, if (twoSided) 1f else 0f)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glTex)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, group.size * 3)
            frameCounters.triangles += group.size
            frameCounters.drawCalls++
        }
        GLES30.glBindVertexArray(0)
    }

    // ------------------------------------------------------------ slice 14: instanced units

    /**
     * Draw one frame's unit plan: for each batch, make the template's
     * geometry resident if the planner's contract demands it (once
     * per key, ever), stream this frame's instance matrices into the
     * batch's instance VBO (the frame's only unit-geometry traffic:
     * [InstanceBatchPlanner.INSTANCE_BYTES] per unit), and draw each
     * texture group instanced.
     */
    /**
     * Parity integration: draw one frame of particle billboards.
     * Grouped by (texture, additive) so each group is one buffer
     * upload + one draw; interleaved layout pos(3) uv(2) color(4).
     * Blending is the templates' own family: ADDITIVE shaders use
     * (SRC_ALPHA, ONE), the ALPHA/ALPHA_TEST family uses
     * (SRC_ALPHA, ONE_MINUS_SRC_ALPHA). Depth test stays on, depth
     * writes go off (soft particles must not occlude each other).
     */
    private fun drawParticles(quads: List<ParticleQuad>, mvp: FloatArray) {
        val byKey = LinkedHashMap<Pair<RenderTexture?, Boolean>, MutableList<ParticleQuad>>()
        for (q in quads) byKey.getOrPut(q.texture to q.additive) { mutableListOf() } += q
        GLES30.glUseProgram(particleProgram)
        GLES30.glUniformMatrix4fv(uParticleMvp, 1, false, mvp, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUniform1i(uParticleTex, 0)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glDepthMask(false)
        GLES30.glBindVertexArray(particleVao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, particleVbo)
        val stride = 9 * 4
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, stride, 3 * 4)
        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 4, GLES30.GL_FLOAT, false, stride, 5 * 4)
        val uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        val order = intArrayOf(0, 1, 2, 0, 2, 3)
        for ((key, group) in byKey) {
            val (tex, additive) = key
            if (additive) {
                GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE)
            } else {
                GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            }
            GLES30.glBindTexture(
                GLES30.GL_TEXTURE_2D,
                if (tex == null) whiteTexture else textureFor(tex)
            )
            val data = FloatArray(group.size * 6 * 9)
            var o = 0
            for (q in group) {
                for (vi in order) {
                    val c = vi * 3
                    data[o++] = q.corners[c]
                    data[o++] = q.corners[c + 1]
                    data[o++] = q.corners[c + 2]
                    data[o++] = uvs[vi * 2]
                    data[o++] = uvs[vi * 2 + 1]
                    data[o++] = q.r
                    data[o++] = q.g
                    data[o++] = q.b
                    data[o++] = q.a
                }
            }
            val buf = ByteBuffer.allocateDirect(data.size * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
            buf.put(data)
            buf.position(0)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.size * 4, buf, GLES30.GL_DYNAMIC_DRAW)
            frameCounters.uploaded(data.size * 4)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, group.size * 6)
            frameCounters.triangles += group.size * 2
            frameCounters.drawCalls++
        }
        GLES30.glBindVertexArray(0)
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawInstancedUnits(batches: List<InstanceBatch>, mvp: FloatArray) {
        val resolver = unitGeometry ?: return
        if (batches.isEmpty()) return
        // The planner decides what may upload; the GL cache obeys it —
        // on a position-only frame this set is empty and no geometry
        // buffer is touched.
        for (key in InstanceBatchPlanner.newGeometryKeys(batches, uploadedGeometryKeys)) {
            templateBatchFor(key, resolver)
        }
        GLES30.glUseProgram(instProgram)
        GLES30.glUniformMatrix4fv(uInstMvp, 1, false, mvp, 0)
        val ll = 1f / Math.sqrt(0.45 * 0.45 + 0.35 * 0.35 + 0.85 * 0.85).toFloat()
        GLES30.glUniform3f(uInstLightDir, 0.45f * ll, -0.35f * ll, 0.85f * ll)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUniform1i(uInstTex, 0)
        for (batch in batches) {
            if (batch.instances.isEmpty()) continue
            val tb = templateBatches[batch.templateKey] ?: continue
            frameCounters.batches++
            frameCounters.instances += batch.instances.size
            val packed = InstanceBatchPlanner.packInstances(batch)
            // Phase 0 hot-path fix: stage through the batch's own
            // grow-only direct buffer instead of allocating a new
            // one per batch per frame.
            var data = tb.stagingBuffer
            if (data == null || tb.stagingFloats < packed.size) {
                data = directFloatBufferAlloc(packed.size)
                tb.stagingBuffer = data
                tb.stagingFloats = packed.size
                data.put(packed)
                data.flip()
            } else {
                data.clear()
                data.put(packed)
                data.flip()
            }
            val bytes = packed.size * 4
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, tb.instanceVbo)
            if (batch.instances.size > tb.instanceCapacity) {
                GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, bytes, data, GLES30.GL_DYNAMIC_DRAW)
                tb.instanceCapacity = batch.instances.size
            } else {
                GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, bytes, data)
            }
            frameCounters.uploaded(bytes)
        }
        // Slice 15: two material passes across ALL templates — every
        // opaque/cutout group draws before any blend-authored group,
        // so a rotor disc or light beam on one unit composites over
        // the finished opaque world like the software renderer does.
        for (pass in 0..1) {
            for (batch in batches) {
                if (batch.instances.isEmpty()) continue
                val tb = templateBatches[batch.templateKey] ?: continue
                for (group in tb.groups) {
                    if (group.blend.needsBlendPass != (pass == 1)) continue
                    applyBlendState(group.blend, uInstAlphaCutoff)
                    GLES30.glUniform1f(uInstTwoSided, if (group.twoSided) 1f else 0f)
                    GLES30.glBindVertexArray(group.vao)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, group.textureGl)
                    GLES30.glDrawArraysInstanced(
                        GLES30.GL_TRIANGLES, 0, group.vertexCount, batch.instances.size
                    )
                    frameCounters.triangles += group.vertexCount / 3 * batch.instances.size
                    frameCounters.drawCalls++
                }
            }
        }
        GLES30.glBindVertexArray(0)
    }

    /**
     * Resolve + upload one template's geometry (called at most once
     * per key; the result — possibly null for a model-less template —
     * is cached in [templateBatches]). Geometry stays in MODEL space:
     * no per-frame transform, and the per-mesh house tint baked into
     * the vertex colors by [interleave] survives (the slice-12 path
     * dropped it in `transformTris`).
     */
    private fun templateBatchFor(key: String, resolver: (String) -> ModelRenderData?): TemplateBatch? {
        if (templateBatches.containsKey(key)) return templateBatches[key]
        // Slice 30 (D8): skin pose keys churn (one per animation
        // frame), so their batches are LRU-capped — evict the oldest
        // BEFORE uploading a new one, freeing its GL objects. Other
        // keys (templates, parts, condition states) are bounded by
        // the data and stay resident as before.
        if (key.startsWith("skin:")) evictSkinBatchesDownTo(SKIN_BATCH_CAP - 1)
        val data = resolver(key)
        val built = data?.let { buildTemplateBatch(it) }
        templateBatches[key] = built
        if (built != null) {
            uploadedGeometryKeys += key
            // The new groups' texture ids are baked into the batch —
            // pin them against texture eviction for its whole life.
            refreshTexturePins()
        }
        return built
    }

    /** Slice 30 (D8): free the oldest resident skin-pose batches until at most [cap] remain. */
    private fun evictSkinBatchesDownTo(cap: Int) {
        val skinKeys = templateBatches.keys.filter { it.startsWith("skin:") }
        var remaining = skinKeys.size
        if (remaining <= cap) return
        for (key in skinKeys) {
            if (remaining <= cap) break
            val tb = templateBatches.remove(key) ?: continue
            uploadedGeometryKeys -= key
            for (g in tb.groups) {
                GLES30.glDeleteVertexArrays(1, intArrayOf(g.vao), 0)
                if (g.geoVbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(g.geoVbo), 0)
            }
            GLES30.glDeleteBuffers(1, intArrayOf(tb.instanceVbo), 0)
            remaining--
        }
        refreshTexturePins()
    }

    private fun buildTemplateBatch(data: ModelRenderData): TemplateBatch {
        val vboArr = IntArray(1)
        GLES30.glGenBuffers(1, vboArr, 0)
        val instanceVbo = vboArr[0]
        val byKey = LinkedHashMap<Triple<RenderTexture?, BlendSpec, Boolean>, MutableList<RenderTri>>()
        for (t in data.trisModelSpace) {
            val texKey = if (t.texture != null && t.uv != null) t.texture else null
            byKey.getOrPut(Triple(texKey, t.blend, t.twoSided)) { mutableListOf() } += t
        }
        val groups = mutableListOf<TemplateGroup>()
        for ((key, group) in byKey) {
            val (tex, blend, twoSided) = key
            val interleaved = interleave(group)
            val vaoArr = IntArray(1)
            GLES30.glGenVertexArrays(1, vaoArr, 0)
            GLES30.glBindVertexArray(vaoArr[0])
            val geoArr = IntArray(1)
            GLES30.glGenBuffers(1, geoArr, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, geoArr[0])
            GLES30.glBufferData(
                GLES30.GL_ARRAY_BUFFER, interleaved.capacity() * 4, interleaved, GLES30.GL_STATIC_DRAW
            )
            frameCounters.uploaded(interleaved.capacity() * 4)
            setupAttribs()
            setupInstanceAttribs(instanceVbo)
            GLES30.glBindVertexArray(0)
            val glTex = if (tex == null) whiteTexture else textureFor(tex)
            groups += TemplateGroup(glTex, vaoArr[0], group.size * 3, blend, twoSided, geoArr[0])
        }
        return TemplateBatch(groups, instanceVbo, 0)
    }

    /** Instance attributes: locations 4..7 = the model matrix columns, 8 = tint RGB; all divisor 1. */
    private fun setupInstanceAttribs(instanceVbo: Int) {
        val stride = InstanceBatchPlanner.INSTANCE_FLOATS * 4
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instanceVbo)
        for (col in 0..3) {
            val loc = 4 + col
            GLES30.glEnableVertexAttribArray(loc)
            GLES30.glVertexAttribPointer(loc, 4, GLES30.GL_FLOAT, false, stride, col * 16)
            GLES30.glVertexAttribDivisor(loc, 1)
        }
        GLES30.glEnableVertexAttribArray(8)
        GLES30.glVertexAttribPointer(
            8, 3, GLES30.GL_FLOAT, false, stride, InstanceBatchPlanner.TINT_OFFSET * 4
        )
        GLES30.glVertexAttribDivisor(8, 1)
        // Slice 28: per-instance tread-scroll offset (location 10).
        GLES30.glEnableVertexAttribArray(10)
        GLES30.glVertexAttribPointer(
            10, 1, GLES30.GL_FLOAT, false, stride, InstanceBatchPlanner.TREAD_OFFSET * 4
        )
        GLES30.glVertexAttribDivisor(10, 1)
    }

    private fun directFloatBuffer(data: FloatArray): FloatBuffer {
        val buf = directFloatBufferAlloc(data.size)
        buf.put(data)
        buf.flip()
        return buf
    }

    /** One direct FloatBuffer with room for [floats] floats (position 0, limit = capacity). */
    private fun directFloatBufferAlloc(floats: Int): FloatBuffer =
        ByteBuffer.allocateDirect(floats * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()

    /** Interleaved vertex layout: pos(3) normal(3) uv(2) colorRGB(3) treadFlag(1) = 12 floats. */
    private fun interleave(tris: List<RenderTri>): FloatBuffer {
        val buf = ByteBuffer.allocateDirect(tris.size * 3 * 12 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        // Phase 0 hot-path fix: the per-vertex writes are unrolled —
        // the old body allocated two 3-element arrays (arrayOf of the
        // positions and normals) for EVERY triangle, including the
        // per-frame dynamic path.
        for (t in tris) {
            val uv = t.uv
            val textured = t.texture != null && uv != null
            val color = if (textured) t.tint else t.flatColor
            val r = ((color shr 16) and 0xFF) / 255f
            val g = ((color shr 8) and 0xFF) / 255f
            val b = (color and 0xFF) / 255f
            val treadFlag = if (t.tread) 1f else 0f
            buf.put(t.p0.x); buf.put(t.p0.y); buf.put(t.p0.z)
            buf.put(t.n0.x); buf.put(t.n0.y); buf.put(t.n0.z)
            if (textured) { buf.put(uv[0]); buf.put(uv[1]) } else { buf.put(0f); buf.put(0f) }
            buf.put(r); buf.put(g); buf.put(b); buf.put(treadFlag)
            buf.put(t.p1.x); buf.put(t.p1.y); buf.put(t.p1.z)
            buf.put(t.n1.x); buf.put(t.n1.y); buf.put(t.n1.z)
            if (textured) { buf.put(uv[2]); buf.put(uv[3]) } else { buf.put(0f); buf.put(0f) }
            buf.put(r); buf.put(g); buf.put(b); buf.put(treadFlag)
            buf.put(t.p2.x); buf.put(t.p2.y); buf.put(t.p2.z)
            buf.put(t.n2.x); buf.put(t.n2.y); buf.put(t.n2.z)
            if (textured) { buf.put(uv[4]); buf.put(uv[5]) } else { buf.put(0f); buf.put(0f) }
            buf.put(r); buf.put(g); buf.put(b); buf.put(treadFlag)
        }
        buf.flip()
        return buf
    }

    private fun setupAttribs() {
        val stride = 12 * 4
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, stride, 3 * 4)
        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 2, GLES30.GL_FLOAT, false, stride, 6 * 4)
        GLES30.glEnableVertexAttribArray(3)
        GLES30.glVertexAttribPointer(3, 3, GLES30.GL_FLOAT, false, stride, 8 * 4)
        // Slice 28: per-vertex tread flag (location 9). Only the
        // instanced program declares it; for the static program the
        // enabled array is simply never consumed.
        GLES30.glEnableVertexAttribArray(9)
        GLES30.glVertexAttribPointer(9, 1, GLES30.GL_FLOAT, false, stride, 11 * 4)
    }

    /**
     * Phase 1: resolve a texture to its GL id, uploading on first
     * use, under the bounded LRU cache. Every call — hit or upload —
     * stamps the entry with the current frame, so anything a batch
     * binds this frame is provably in use. An upload that pushes
     * residency over [textureCacheByteCap] triggers an eviction
     * sweep. GL thread only, like every caller.
     */
    private fun textureFor(tex: RenderTexture): Int {
        val hit = textureCache[tex]
        if (hit != null) {
            hit.lastUsedFrame = frameStamp
            return hit.glId
        }
        val glId = uploadTexture(tex.width, tex.height, tex.argb)
        val bytes = tex.width.toLong() * tex.height.toLong() * 4L
        textureCache[tex] = TextureEntry(glId, bytes, frameStamp)
        textureCacheBytes += bytes
        evictTexturesOverBudget()
        publishTextureStats()
        return glId
    }

    /**
     * Recompute [pinnedTextureIds] from the live batches: the static
     * scene's textures plus every resident template group's. Called
     * when the static batches are rebuilt and when a template batch
     * lands — the only two events that change what is baked in.
     */
    private fun refreshTexturePins() {
        pinnedTextureIds.clear()
        for (b in staticBatches) pinnedTextureIds += b.textureGl
        for (tb in templateBatches.values) {
            if (tb != null) for (g in tb.groups) pinnedTextureIds += g.textureGl
        }
    }

    /**
     * Evict least-recently-used textures until residency fits the
     * budget (or nothing evictable remains — residency may stay over
     * budget when everything left is pinned or in use this frame;
     * that is required residency, not leakage). An entry is
     * evictable only when BOTH hold:
     *  - its id is not baked into a live batch ([pinnedTextureIds]);
     *  - it was not used in the current frame (stamp check) — so a
     *    sweep can never delete a texture a batch of THIS frame has
     *    bound or is about to bind.
     * Eviction deletes the GL texture and drops the cache's strong
     * reference to the key, which is what held the CPU pixel array.
     * If the texture is needed again later it simply re-uploads from
     * the (library-cached) pixels.
     */
    private fun evictTexturesOverBudget() {
        if (textureCacheBytes <= textureCacheByteCap) return
        val ids = IntArray(1)
        val it = textureCache.entries.iterator()
        while (it.hasNext() && textureCacheBytes > textureCacheByteCap) {
            val entry = it.next().value
            if (entry.glId in pinnedTextureIds) continue
            if (entry.lastUsedFrame >= frameStamp) continue
            ids[0] = entry.glId
            GLES30.glDeleteTextures(1, ids, 0)
            textureCacheBytes -= entry.pixelBytes
            textureEvictions++
            it.remove()
        }
    }

    private fun publishTextureStats() {
        textureResidentCount = textureCache.size
        textureResidentBytes = textureCacheBytes
    }

    private fun uploadTexture(width: Int, height: Int, argb: IntArray): Int {
        val bytes = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
        for (px in argb) {
            bytes.put(((px shr 16) and 0xFF).toByte()) // R
            bytes.put(((px shr 8) and 0xFF).toByte()) // G
            bytes.put((px and 0xFF).toByte()) // B
            bytes.put(((px shr 24) and 0xFF).toByte()) // A
        }
        bytes.flip()
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_REPEAT)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, width, height, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bytes
        )
        // Slice 15: anisotropic filtering when the device exposes it —
        // the terrain atlas and ground textures are viewed at extreme
        // grazing angles, where isotropic mips smear them.
        if (maxAniso > 1f) {
            GLES30.glTexParameterf(
                GLES30.GL_TEXTURE_2D, GL_TEXTURE_MAX_ANISOTROPY_EXT, maxAniso
            )
        }
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        frameCounters.uploaded(width * height * 4)
        return ids[0]
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        fun shader(type: Int, src: String): Int {
            val id = GLES30.glCreateShader(type)
            GLES30.glShaderSource(id, src)
            GLES30.glCompileShader(id)
            val status = IntArray(1)
            GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, status, 0)
            check(status[0] == GLES30.GL_TRUE) { "shader compile failed: " + GLES30.glGetShaderInfoLog(id) }
            return id
        }
        val vs = shader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = shader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES30.GL_TRUE) { "program link failed: " + GLES30.glGetProgramInfoLog(prog) }
        return prog
    }

    companion object {
        /** Slice 26: GL texture residency ceiling — this cache's share of the owner's ~2 GB per-load budget (see the textureCacheByteCap doc and EngineLoader's budget block). */
        const val TEXTURE_CACHE_BYTE_CAP = 1024L * 1024 * 1024

        /** Slice 30 (D8): resident skin-pose batches ceiling (~64 poses x ~22 KB ≈ 1.4 MB). */
        const val SKIN_BATCH_CAP = 64

        // "#version" must be the very first bytes of the shader source:
        // strict GLSL drivers reject it on any later line, and a raw string
        // whose content starts on the next line prepends a newline.
        private val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec2 aUv;
            layout(location = 3) in vec3 aColor;
            uniform mat4 uMvp;
            out vec3 vNormal;
            out vec2 vUv;
            out vec3 vColor;
            void main() {
                vNormal = aNormal;
                vUv = aUv;
                vColor = aColor;
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """.trimIndent()

        // Slice 14: the instanced unit vertex shader — same lighting and
        // outputs as the slice-9 shader, plus a per-instance model
        // matrix (attribute mat4 at locations 4..7) and a per-instance
        // tint multiplier (location 8). Model matrices are pure
        // rotation + translation, so mat3(aModel) transforms normals
        // correctly without an inverse-transpose. Shares FRAGMENT_SHADER.
        private val INSTANCED_VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec2 aUv;
            layout(location = 3) in vec3 aColor;
            layout(location = 4) in mat4 aModel;
            layout(location = 8) in vec3 aTint;
            layout(location = 9) in float aTread;
            layout(location = 10) in float aTreadScroll;
            uniform mat4 uMvp;
            out vec3 vNormal;
            out vec2 vUv;
            out vec3 vColor;
            void main() {
                vNormal = mat3(aModel) * aNormal;
                // Slice 28: tread scroll — the per-instance offset
                // shifts U only on tread-flagged vertices (the belt
                // surface, identified per-triangle from its authored
                // tread texture at geometry build). The tread strip
                // wraps along U (up to 5.7 repeats measured), and the
                // texture is bound with REPEAT wrapping.
                vUv = vec2(aUv.x + aTreadScroll * aTread, aUv.y);
                vColor = aColor * aTint;
                gl_Position = uMvp * aModel * vec4(aPos, 1.0);
            }
        """.trimIndent()

        // Slice 15: the fragment shader now outputs the texel's REAL
        // alpha (flat-color triangles sample the 1x1 white texture,
        // alpha 1) and supports the fixed-function alpha test the
        // data was authored with: uAlphaCutoff > 0 discards texels
        // below the cutoff (canopy cards, grates); 0 disables it.
        // Blending itself is pipeline state (glBlendFunc with the
        // authored factors), set per material group.
        private val FRAGMENT_SHADER = """#version 300 es
            precision mediump float;
            uniform sampler2D uTex;
            uniform vec3 uLightDir;
            uniform float uAlphaCutoff;
            uniform float uTwoSided;
            in vec3 vNormal;
            in vec2 vUv;
            in vec3 vColor;
            out vec4 fragColor;
            void main() {
                // Slice 30 (D1): per-mesh backface culling, as retail
                // does — single-sided meshes (no W3D_MESH_FLAG_TWO_SIDED)
                // drop back faces. A discard in the shared shader keeps
                // GL_CULL_FACE off, so batching/order logic is untouched.
                if (uTwoSided < 0.5 && !gl_FrontFacing) discard;
                vec3 n = normalize(vNormal);
                if (!gl_FrontFacing) n = -n;
                float diff = max(dot(n, uLightDir), 0.0);
                float shade = 0.38 + 0.62 * diff;
                vec4 tex = texture(uTex, vUv);
                if (uAlphaCutoff > 0.0 && tex.a < uAlphaCutoff) discard;
                fragColor = vec4(tex.rgb * vColor * shade, tex.a);
            }
        """.trimIndent()

        // Parity integration: the particle program — no lighting (the
        // templates' color/alpha keyframes are authored final values),
        // per-vertex RGBA so each particle fades along its own track.
        private val PARTICLE_VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec2 aUv;
            layout(location = 2) in vec4 aColor;
            uniform mat4 uMvp;
            out vec2 vUv;
            out vec4 vColor;
            void main() {
                vUv = aUv;
                vColor = aColor;
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """.trimIndent()

        private val PARTICLE_FRAGMENT_SHADER = """#version 300 es
            precision mediump float;
            uniform sampler2D uTex;
            in vec2 vUv;
            in vec4 vColor;
            out vec4 fragColor;
            void main() {
                fragColor = texture(uTex, vUv) * vColor;
            }
        """.trimIndent()

        // GL_EXT_texture_filter_anisotropic enum values (not in GLES30).
        private const val GL_TEXTURE_MAX_ANISOTROPY_EXT = 0x84FE
        private const val GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT = 0x84FF
    }
}

/**
 * Touch contract for the playable match (slice 12). All coordinates
 * are view pixels. A tap is a quick touch without meaningful movement;
 * a one-finger drag is a selection box; camera moves live on two
 * fingers (drag = pan, pinch = zoom) and never reach this listener.
 */
interface GameInputListener {
    fun onTap(x: Float, y: Float)
    fun onDragStart(x: Float, y: Float)
    fun onDragUpdate(x0: Float, y0: Float, x1: Float, y1: Float)
    fun onDragEnd(x0: Float, y0: Float, x1: Float, y1: Float)
    fun onDragCancel()
}

/** GLSurfaceView with an orbit / pinch-zoom / two-finger-pan camera. */
class ZhGlView(context: Context) : GLSurfaceView(context) {
    val renderer = ZhRenderer()

    /**
     * When non-null, touches are interpreted as game input (tap /
     * selection drag / two-finger camera) instead of the viewer's
     * orbit control, and the camera's azimuth/elevation stay wherever
     * the game put them.
     */
    @Volatile
    var gameInput: GameInputListener? = null

    private var gameDownX = 0f
    private var gameDownY = 0f
    private var gameDownTime = 0L
    private var gameDragging = false
    private var gameGestureDead = false

    private val pointers = HashMap<Int, Pair<Float, Float>>()
    private var lastPinchDistance = 0f
    private var lastMidpoint: Pair<Float, Float>? = null

    init {
        setEGLContextClientVersion(3)
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val input = gameInput
        if (input != null) return onGameTouchEvent(e, input)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = e.actionIndex
                pointers[e.getPointerId(idx)] = e.getX(idx) to e.getY(idx)
                if (pointers.size == 2) {
                    lastPinchDistance = pinchDistance(e)
                    lastMidpoint = midpoint(e)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (pointers.size == 1 && e.pointerCount == 1) {
                    val id = e.getPointerId(0)
                    val prev = pointers[id]
                    if (prev != null) {
                        val dx = e.x - prev.first
                        val dy = e.y - prev.second
                        renderer.azimuthDeg += dx * 0.3f
                        renderer.elevationDeg = (renderer.elevationDeg + dy * 0.3f).coerceIn(2f, 85f)
                    }
                    pointers[id] = e.x to e.y
                } else if (pointers.size == 2 && e.pointerCount == 2) {
                    val d = pinchDistance(e)
                    if (lastPinchDistance > 0f && d > 0f) {
                        renderer.distance = (renderer.distance * lastPinchDistance / d)
                            .coerceIn(renderer.minDistance, renderer.maxDistance)
                    }
                    lastPinchDistance = d
                    val mid = midpoint(e)
                    val prevMid = lastMidpoint
                    if (prevMid != null && height > 0) {
                        panBy(prevMid.first - mid.first, mid.second - prevMid.second)
                    }
                    lastMidpoint = mid
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                pointers.remove(e.getPointerId(e.actionIndex))
                if (pointers.size < 2) {
                    lastPinchDistance = 0f
                    lastMidpoint = null
                }
                if (e.actionMasked == MotionEvent.ACTION_CANCEL) pointers.clear()
            }
        }
        return true
    }

    /** Game-mode touches: tap / one-finger selection drag / two-finger pan+zoom (no orbit). */
    private fun onGameTouchEvent(e: MotionEvent, input: GameInputListener): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gameDownX = e.x
                gameDownY = e.y
                gameDownTime = e.eventTime
                gameDragging = false
                gameGestureDead = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // A second finger converts the gesture to camera control;
                // any selection drag in progress is cancelled.
                if (gameDragging) {
                    gameDragging = false
                    input.onDragCancel()
                }
                gameGestureDead = true
                if (e.pointerCount == 2) {
                    lastPinchDistance = pinchDistance(e)
                    lastMidpoint = midpoint(e)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount == 2) {
                    val d = pinchDistance(e)
                    if (lastPinchDistance > 0f && d > 0f) {
                        renderer.distance = (renderer.distance * lastPinchDistance / d)
                            .coerceIn(renderer.minDistance, renderer.maxDistance)
                    }
                    lastPinchDistance = d
                    val mid = midpoint(e)
                    val prevMid = lastMidpoint
                    if (prevMid != null) {
                        panBy(prevMid.first - mid.first, mid.second - prevMid.second)
                    }
                    lastMidpoint = mid
                } else if (e.pointerCount == 1 && !gameGestureDead) {
                    val dx = e.x - gameDownX
                    val dy = e.y - gameDownY
                    if (!gameDragging && dx * dx + dy * dy > 30f * 30f) {
                        gameDragging = true
                        input.onDragStart(gameDownX, gameDownY)
                    }
                    if (gameDragging) {
                        input.onDragUpdate(gameDownX, gameDownY, e.x, e.y)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (e.pointerCount <= 2) {
                    lastPinchDistance = 0f
                    lastMidpoint = null
                }
            }
            MotionEvent.ACTION_UP -> {
                when {
                    gameDragging -> {
                        gameDragging = false
                        input.onDragEnd(gameDownX, gameDownY, e.x, e.y)
                    }
                    !gameGestureDead && e.eventTime - gameDownTime < 500 ->
                        input.onTap(e.x, e.y)
                }
                gameGestureDead = false
            }
            MotionEvent.ACTION_CANCEL -> {
                if (gameDragging) {
                    gameDragging = false
                    input.onDragCancel()
                }
                gameGestureDead = false
                lastPinchDistance = 0f
                lastMidpoint = null
            }
        }
        return true
    }

    /** Pan the camera target in the camera plane (two-finger drag). */
    private fun panBy(dxPx: Float, dyPx: Float) {
        if (height == 0) return
        val worldPerPixel = 2f * renderer.distance * tan(Math.toRadians(20.0)).toFloat() / height
        val az = Math.toRadians(renderer.azimuthDeg.toDouble())
        // Camera right in world space (Z-up orbit): (-sin az, cos az, 0).
        val rightX = (-sin(az)).toFloat()
        val rightY = cos(az).toFloat()
        // Camera true-up lies in the view plane; its world XY part:
        val el = Math.toRadians(renderer.elevationDeg.toDouble())
        val upX = (-sin(el) * cos(az)).toFloat()
        val upY = (-sin(el) * sin(az)).toFloat()
        val upZ = cos(el).toFloat()
        renderer.targetX += (rightX * dxPx + upX * dyPx) * worldPerPixel
        renderer.targetY += (rightY * dxPx + upY * dyPx) * worldPerPixel
        renderer.targetZ += upZ * dyPx * worldPerPixel
    }

    private fun pinchDistance(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        val dx = e.getX(0) - e.getX(1)
        val dy = e.getY(0) - e.getY(1)
        return Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
    }

    private fun midpoint(e: MotionEvent): Pair<Float, Float> =
        (e.getX(0) + e.getX(1)) / 2f to (e.getY(0) + e.getY(1)) / 2f
}
