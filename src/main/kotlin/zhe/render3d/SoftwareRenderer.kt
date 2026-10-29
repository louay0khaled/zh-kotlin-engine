package zhe.render3d

import zhe.w3d.Vec3
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * One world-space triangle for the rasterizer: positions + normals +
 * per-vertex UVs, with either a [texture] or a [flatColor] fallback.
 */
class RenderTri(
    val p0: Vec3, val p1: Vec3, val p2: Vec3,
    val n0: Vec3, val n1: Vec3, val n2: Vec3,
    val uv: FloatArray?, // 6 floats: u0 v0 u1 v1 u2 v2, or null
    val texture: RenderTexture?,
    val flatColor: Int,
    /** Multiplicative tint applied to sampled texels (house-color surfaces). */
    val tint: Int = 0xFFFFFF,
    /**
     * Authored material state (slice 15): blend factors + alpha test +
     * depth write, resolved from the mesh's W3D shader. OPAQUE is the
     * default, so every pre-slice-15 construction renders unchanged.
     */
    val blend: BlendSpec = BlendSpec.OPAQUE,
    /**
     * Slice 28: true when this triangle's authored per-face texture
     * is a dedicated tread texture (see [TreadTracks]) — the GL
     * layer adds the instance's tread-scroll offset to these
     * triangles' U coordinates, and to no others. False for every
     * pre-slice-28 construction, so static/software renders are
     * unchanged.
     */
    val tread: Boolean = false,
    /**
     * Slice 30 (D1): false when the source mesh does NOT carry
     * W3D_MESH_FLAG_TWO_SIDED — renderers cull its back faces, as
     * retail does. True (the default) for every pre-slice-30
     * construction, so terrain/overlay/synthetic triangles render
     * exactly as before.
     */
    val twoSided: Boolean = true
)

/**
 * Pinhole camera in W3D's Z-up world. View depth is the distance along
 * [forward]; projection is a plain perspective divide by tan(fovY/2).
 */
class Camera(
    val eye: Vec3,
    val target: Vec3,
    val up: Vec3,
    val fovYDegrees: Float
) {
    val forward: Vec3
    val right: Vec3
    val trueUp: Vec3

    init {
        forward = normalize(sub(target, eye))
        right = normalize(cross(forward, up))
        trueUp = cross(right, forward)
    }

    /**
     * Project a world point to (screenX, screenY, viewDepth); null when
     * the point is behind the near plane. Screen Y grows downward.
     */
    fun project(p: Vec3, width: Int, height: Int): FloatArray? {
        val d = sub(p, eye)
        val xv = dot(d, right)
        val yv = dot(d, trueUp)
        val zv = dot(d, forward)
        if (zv <= NEAR) return null
        val t = tan(Math.toRadians(fovYDegrees.toDouble()) / 2.0).toFloat()
        val aspect = width.toFloat() / height.toFloat()
        val ndcX = xv / (zv * t * aspect)
        val ndcY = yv / (zv * t)
        val sx = (ndcX + 1f) * 0.5f * width
        val sy = (1f - ndcY) * 0.5f * height
        return floatArrayOf(sx, sy, zv)
    }

    companion object {
        const val NEAR = 0.05f

        fun add(a: Vec3, b: Vec3) = Vec3(a.x + b.x, a.y + b.y, a.z + b.z)
        fun sub(a: Vec3, b: Vec3) = Vec3(a.x - b.x, a.y - b.y, a.z - b.z)
        fun scale(a: Vec3, s: Float) = Vec3(a.x * s, a.y * s, a.z * s)
        fun dot(a: Vec3, b: Vec3) = a.x * b.x + a.y * b.y + a.z * b.z
        fun cross(a: Vec3, b: Vec3) = Vec3(
            a.y * b.z - a.z * b.y,
            a.z * b.x - a.x * b.z,
            a.x * b.y - a.y * b.x
        )
        fun normalize(a: Vec3): Vec3 {
            val len = sqrt(dot(a, a))
            return if (len > 1e-9f) scale(a, 1f / len) else Vec3(0f, 0f, 0f)
        }

        /**
         * Orbit camera around [center]: azimuth 0 looks from +X toward
         * the center, azimuth grows toward +Y; elevation above the
         * XY plane. World up is +Z.
         */
        fun orbit(
            center: Vec3, distance: Float, azimuthDegrees: Float, elevationDegrees: Float,
            fovYDegrees: Float = 40f
        ): Camera {
            val az = Math.toRadians(azimuthDegrees.toDouble())
            val el = Math.toRadians(elevationDegrees.toDouble())
            val eye = Vec3(
                center.x + (distance * Math.cos(el) * Math.cos(az)).toFloat(),
                center.y + (distance * Math.cos(el) * Math.sin(az)).toFloat(),
                center.z + (distance * Math.sin(el)).toFloat()
            )
            return Camera(eye, center, Vec3(0f, 0f, 1f), fovYDegrees)
        }
    }
}

/**
 * Deterministic software rasterizer: perspective projection, z-buffer,
 * perspective-correct UV + normal interpolation, one fixed directional
 * light with Lambert diffuse + ambient. No external libraries.
 * Two-sided shading: normals facing away from the camera are flipped,
 * which keeps closed meshes lit correctly regardless of winding order.
 */
class SoftwareRenderer(val width: Int, val height: Int) {
    val framebuffer = IntArray(width * height)
    private val zbuffer = FloatArray(width * height)

    fun render(
        tris: List<RenderTri>,
        camera: Camera,
        lightDirection: Vec3,
        background: Int = DEFAULT_BACKGROUND
    ): IntArray {
        framebuffer.fill(background)
        zbuffer.fill(Float.MAX_VALUE)
        val light = Camera.normalize(lightDirection)
        // Slice 15 two-pass material rendering, mirroring the GL path:
        // pass 1 draws everything whose blend factors are the identity
        // (opaque + alpha-tested cutout) in scene order with depth
        // writes; pass 2 draws the blend-authored triangles
        // back-to-front (painter order by centroid distance) with
        // depth testing but per-shader depth writes.
        val transparent = ArrayList<RenderTri>()
        for (tri in tris) {
            if (tri.blend.needsBlendPass) transparent += tri else rasterize(tri, camera, light)
        }
        if (transparent.isNotEmpty()) {
            val eye = camera.eye
            transparent.sortByDescending { tri ->
                val cx = (tri.p0.x + tri.p1.x + tri.p2.x) / 3f - eye.x
                val cy = (tri.p0.y + tri.p1.y + tri.p2.y) / 3f - eye.y
                val cz = (tri.p0.z + tri.p1.z + tri.p2.z) / 3f - eye.z
                cx * cx + cy * cy + cz * cz
            }
            for (tri in transparent) rasterize(tri, camera, light)
        }
        return framebuffer
    }

    private fun rasterize(tri: RenderTri, camera: Camera, light: Vec3) {
        val s0 = camera.project(tri.p0, width, height) ?: return
        val s1 = camera.project(tri.p1, width, height) ?: return
        val s2 = camera.project(tri.p2, width, height) ?: return

        val x0 = s0[0]; val y0 = s0[1]; val w0 = 1f / s0[2]
        val x1 = s1[0]; val y1 = s1[1]; val w1 = 1f / s1[2]
        val x2 = s2[0]; val y2 = s2[1]; val w2 = 1f / s2[2]

        val area = (x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0)
        if (abs(area) < 1e-6f) return
        // Slice 30 (D1): per-mesh backface culling, as retail does —
        // single-sided meshes (no W3D_MESH_FLAG_TWO_SIDED) drop their
        // back faces. Screen Y grows downward, so a front-facing
        // triangle winds with NEGATIVE signed area under this
        // projection (verified against the Supply Dock render: the
        // pad's top face survives and the floodlight cones halve).
        if (!tri.twoSided && area > 0f) return

        val minX = maxOf(0, minOf(x0, x1, x2).toInt())
        val maxX = minOf(width - 1, maxOf(x0, x1, x2).toInt())
        val minY = maxOf(0, minOf(y0, y1, y2).toInt())
        val maxY = minOf(height - 1, maxOf(y0, y1, y2).toInt())
        if (minX > maxX || minY > maxY) return

        val uv = tri.uv
        val tex = tri.texture

        for (py in minY..maxY) {
            val cy = py + 0.5f
            for (px in minX..maxX) {
                val cx = px + 0.5f
                val l0 = ((x1 - cx) * (y2 - cy) - (y1 - cy) * (x2 - cx)) / area
                val l1 = ((x2 - cx) * (y0 - cy) - (y2 - cy) * (x0 - cx)) / area
                val l2 = 1f - l0 - l1
                if (l0 < 0f || l1 < 0f || l2 < 0f) continue

                val invZ = l0 * w0 + l1 * w1 + l2 * w2
                if (invZ <= 0f) continue
                val z = 1f / invZ
                val idx = py * width + px
                if (z >= zbuffer[idx]) continue

                // Perspective-correct attribute interpolation.
                val a0 = l0 * w0 / invZ; val a1 = l1 * w1 / invZ; val a2 = l2 * w2 / invZ
                var nx = a0 * tri.n0.x + a1 * tri.n1.x + a2 * tri.n2.x
                var ny = a0 * tri.n0.y + a1 * tri.n1.y + a2 * tri.n2.y
                var nz = a0 * tri.n0.z + a1 * tri.n1.z + a2 * tri.n2.z
                val wx = a0 * tri.p0.x + a1 * tri.p1.x + a2 * tri.p2.x
                val wy = a0 * tri.p0.y + a1 * tri.p1.y + a2 * tri.p2.y
                val wz = a0 * tri.p0.z + a1 * tri.p1.z + a2 * tri.p2.z

                val nLen = sqrt(nx * nx + ny * ny + nz * nz)
                if (nLen > 1e-9f) { nx /= nLen; ny /= nLen; nz /= nLen }
                // Two-sided: flip the normal toward the viewer.
                val vx = camera.eye.x - wx; val vy = camera.eye.y - wy; val vz = camera.eye.z - wz
                if (nx * vx + ny * vy + nz * vz < 0f) { nx = -nx; ny = -ny; nz = -nz }
                val diffuse = maxOf(0f, nx * light.x + ny * light.y + nz * light.z)
                val shade = AMBIENT + (1f - AMBIENT) * diffuse

                val base = if (tex != null && uv != null) {
                    val u = a0 * uv[0] + a1 * uv[2] + a2 * uv[4]
                    val v = a0 * uv[1] + a1 * uv[3] + a2 * uv[5]
                    tintMultiply(tex.sample(u, v), tri.tint)
                } else {
                    tri.flatColor
                }
                val spec = tri.blend
                val srcAlpha = (base ushr 24) and 0xFF
                // Alpha test (cutout family): discard BEFORE any depth
                // write so a discarded texel never occludes what is
                // behind the card.
                if (spec.alphaTest && srcAlpha < BlendSpec.ALPHA_TEST_CUTOFF_BYTE) continue
                val shaded = shadeColor(base, shade)
                if (!spec.needsBlendPass) {
                    zbuffer[idx] = z
                    framebuffer[idx] = shaded
                } else {
                    if (spec.depthWrite) zbuffer[idx] = z
                    val dst = framebuffer[idx]
                    framebuffer[idx] = blendPixel(
                        spec,
                        (shaded shr 16) and 0xFF, (shaded shr 8) and 0xFF, shaded and 0xFF,
                        srcAlpha,
                        (dst shr 16) and 0xFF, (dst shr 8) and 0xFF, dst and 0xFF
                    )
                }
            }
        }
    }

    companion object {
        const val AMBIENT = 0.38f
        const val DEFAULT_BACKGROUND = 0xFF11141A.toInt()

        fun tintMultiply(argb: Int, tint: Int): Int {
            if (tint == 0xFFFFFF) return argb
            fun ch(shift: Int): Int = (((argb shr shift) and 0xFF) * ((tint shr shift) and 0xFF)) / 255
            // The texel's alpha is preserved (slice 15): tinting a
            // house-colour material must not change its coverage.
            return (argb and (0xFF shl 24)) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }

        fun shadeColor(argb: Int, shade: Float): Int {
            fun ch(shift: Int): Int {
                val c = ((argb shr shift) and 0xFF) * shade
                return c.toInt().coerceIn(0, 255)
            }
            return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
    }
}
