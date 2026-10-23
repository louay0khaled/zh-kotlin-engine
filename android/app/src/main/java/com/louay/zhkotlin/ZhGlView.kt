package com.louay.zhkotlin

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.MotionEvent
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
    private var whiteTexture = 0
    private val textureCache = HashMap<RenderTexture, Int>()
    private var builtFor: RenderPacket? = null
    private var staticBatches: List<Batch> = emptyList()
    private var dynamicVao = 0
    private var dynamicVbo = 0
    private var startNanos = 0L

    private class Batch(val textureGl: Int, val vao: Int, val vertexCount: Int)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.066f, 0.078f, 0.102f, 1f) // SoftwareRenderer.DEFAULT_BACKGROUND
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE) // the software renderer is two-sided; match it
        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        uMvp = GLES30.glGetUniformLocation(program, "uMvp")
        uTex = GLES30.glGetUniformLocation(program, "uTex")
        uLightDir = GLES30.glGetUniformLocation(program, "uLightDir")
        whiteTexture = uploadTexture(1, 1, intArrayOf(0xFFFFFFFF.toInt()))
        textureCache.clear()
        staticBatches = emptyList()
        builtFor = null
        val vaoArr = IntArray(1)
        GLES30.glGenVertexArrays(1, vaoArr, 0)
        dynamicVao = vaoArr[0]
        val vboArr = IntArray(1)
        GLES30.glGenBuffers(1, vboArr, 0)
        dynamicVbo = vboArr[0]
        startNanos = System.nanoTime()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        viewportWidth = width
        viewportHeight = height
        if (height > 0) currentAspect = width.toFloat() / height.toFloat()
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        val p = packet ?: return
        if (builtFor !== p) {
            staticBatches = buildBatches(p.staticTris)
            builtFor = p
        }
        val aspect = currentAspect
        val mvp = computeMvp(aspect)

        GLES30.glUseProgram(program)
        GLES30.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        // Same fixed light as the JVM probes: normalize(0.45, -0.35, 0.85).
        val ll = 1f / Math.sqrt(0.45 * 0.45 + 0.35 * 0.35 + 0.85 * 0.85).toFloat()
        GLES30.glUniform3f(uLightDir, 0.45f * ll, -0.35f * ll, 0.85f * ll)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUniform1i(uTex, 0)

        for (batch in staticBatches) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, batch.textureGl)
            GLES30.glBindVertexArray(batch.vao)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, batch.vertexCount)
        }

        val provider = dynamicProvider
        if (provider != null) {
            val tris = provider()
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

    private fun computeMvp(aspectIn: Float): FloatArray {
        val aspect = if (aspectIn <= 0f) 1f else aspectIn
        currentAspect = aspect
        val proj = FloatArray(16)
        val near = max(0.1f, distance * 0.002f)
        val far = distance + maxDistance * 2f + 1000f
        Matrix.perspectiveM(proj, 0, 40f, aspect, near, far)
        val az = Math.toRadians(azimuthDeg.toDouble())
        val el = Math.toRadians(elevationDeg.toDouble())
        val ex = targetX + (distance * cos(el) * cos(az)).toFloat()
        val ey = targetY + (distance * cos(el) * sin(az)).toFloat()
        val ez = targetZ + (distance * sin(el)).toFloat()
        val view = FloatArray(16)
        Matrix.setLookAtM(view, 0, ex, ey, ez, targetX, targetY, targetZ, 0f, 0f, 1f)
        val mvp = FloatArray(16)
        Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)
        return mvp
    }

    // ------------------------------------------------------------ GL data

    private fun buildBatches(tris: List<RenderTri>): List<Batch> {
        if (tris.isEmpty()) return emptyList()
        val byTexture = LinkedHashMap<RenderTexture?, MutableList<RenderTri>>()
        for (t in tris) {
            val key = if (t.texture != null && t.uv != null) t.texture else null
            byTexture.getOrPut(key) { mutableListOf() } += t
        }
        val out = mutableListOf<Batch>()
        for ((tex, group) in byTexture) {
            val data = interleave(group)
            val vaoArr = IntArray(1)
            GLES30.glGenVertexArrays(1, vaoArr, 0)
            GLES30.glBindVertexArray(vaoArr[0])
            val vboArr = IntArray(1)
            GLES30.glGenBuffers(1, vboArr, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboArr[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.capacity() * 4, data, GLES30.GL_STATIC_DRAW)
            setupAttribs()
            GLES30.glBindVertexArray(0)
            val glTex = if (tex == null) whiteTexture else textureFor(tex)
            out += Batch(glTex, vaoArr[0], group.size * 3)
        }
        return out
    }

    private fun drawDynamic(tris: List<RenderTri>) {
        // Animated models in this engine are small (hundreds of
        // triangles); regroup + re-upload per frame is the simplest
        // correct path and costs nothing measurable at this scale.
        val byTexture = LinkedHashMap<RenderTexture?, MutableList<RenderTri>>()
        for (t in tris) {
            val key = if (t.texture != null && t.uv != null) t.texture else null
            byTexture.getOrPut(key) { mutableListOf() } += t
        }
        GLES30.glBindVertexArray(dynamicVao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, dynamicVbo)
        setupAttribs()
        for ((tex, group) in byTexture) {
            val data = interleave(group)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.capacity() * 4, data, GLES30.GL_DYNAMIC_DRAW)
            val glTex = if (tex == null) whiteTexture else textureFor(tex)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glTex)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, group.size * 3)
        }
        GLES30.glBindVertexArray(0)
    }

    /** Interleaved vertex layout: pos(3) normal(3) uv(2) colorRGB(3) = 11 floats. */
    private fun interleave(tris: List<RenderTri>): FloatBuffer {
        val buf = ByteBuffer.allocateDirect(tris.size * 3 * 11 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (t in tris) {
            val uv = t.uv
            val textured = t.texture != null && uv != null
            val color = if (textured) t.tint else t.flatColor
            val r = ((color shr 16) and 0xFF) / 255f
            val g = ((color shr 8) and 0xFF) / 255f
            val b = (color and 0xFF) / 255f
            val ps = arrayOf(t.p0, t.p1, t.p2)
            val ns = arrayOf(t.n0, t.n1, t.n2)
            for (k in 0 until 3) {
                buf.put(ps[k].x); buf.put(ps[k].y); buf.put(ps[k].z)
                buf.put(ns[k].x); buf.put(ns[k].y); buf.put(ns[k].z)
                if (textured) {
                    buf.put(uv[k * 2]); buf.put(uv[k * 2 + 1])
                } else {
                    buf.put(0f); buf.put(0f)
                }
                buf.put(r); buf.put(g); buf.put(b)
            }
        }
        buf.flip()
        return buf
    }

    private fun setupAttribs() {
        val stride = 11 * 4
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, stride, 3 * 4)
        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 2, GLES30.GL_FLOAT, false, stride, 6 * 4)
        GLES30.glEnableVertexAttribArray(3)
        GLES30.glVertexAttribPointer(3, 3, GLES30.GL_FLOAT, false, stride, 8 * 4)
    }

    private fun textureFor(tex: RenderTexture): Int =
        textureCache.getOrPut(tex) { uploadTexture(tex.width, tex.height, tex.argb) }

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
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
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

        private val FRAGMENT_SHADER = """#version 300 es
            precision mediump float;
            uniform sampler2D uTex;
            uniform vec3 uLightDir;
            in vec3 vNormal;
            in vec2 vUv;
            in vec3 vColor;
            out vec4 fragColor;
            void main() {
                vec3 n = normalize(vNormal);
                if (!gl_FrontFacing) n = -n;
                float diff = max(dot(n, uLightDir), 0.0);
                float shade = 0.38 + 0.62 * diff;
                vec4 tex = texture(uTex, vUv);
                fragColor = vec4(tex.rgb * vColor * shade, 1.0);
            }
        """.trimIndent()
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
