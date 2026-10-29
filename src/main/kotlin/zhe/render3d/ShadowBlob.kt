package zhe.render3d

import zhe.w3d.Vec3
import kotlin.math.sqrt

/**
 * Slice 30 (D7): blob shadows — the honest first shadow step. The
 * engine has no shadow pass at all (no shadow maps, no stencil
 * volumes; retail's are texture-projected). A soft dark disc under
 * each entity, sized from the model's own bounds, grounds units
 * and structures visually without inventing a lighting model:
 * the disc is a radial-gradient alpha texture (generated here —
 * a presentation asset, not game data) drawn on the ground plane
 * with the standard alpha blend, depth test on, depth write off.
 *
 * The texture is radially symmetric by construction, so UV
 * orientation conventions cannot distort it.
 */
object ShadowBlob {

    /** Edge length of the generated gradient texture. */
    const val SIZE = 64

    /** Peak alpha at the disc centre (of 255). */
    const val PEAK_ALPHA = 170

    /** The shared gradient texture: white RGB, radial alpha falloff. */
    val texture: RenderTexture by lazy {
        val argb = IntArray(SIZE * SIZE)
        val c = (SIZE - 1) / 2.0
        for (y in 0 until SIZE) {
            for (x in 0 until SIZE) {
                val dx = (x - c) / c
                val dy = (y - c) / c
                val d = sqrt(dx * dx + dy * dy)
                val a = if (d >= 1.0) 0 else {
                    val t = 1.0 - d
                    (PEAK_ALPHA * t * t).toInt().coerceIn(0, 255)
                }
                argb[y * SIZE + x] = (a shl 24) or 0xFFFFFF
            }
        }
        RenderTexture(SIZE, SIZE, argb)
    }

    /** (SRC_ALPHA, ONE_MINUS_SRC_ALPHA), no alpha test, no depth write. */
    val blend: BlendSpec = BlendSpec(
        srcBlend = W3dBlendFactor.SRC_ALPHA,
        dstBlend = W3dBlendFactor.ONE_MINUS_SRC_ALPHA,
        alphaTest = false,
        depthWrite = false
    )

    /**
     * The two triangles of one entity's shadow: a flat quad centred
     * at ([cx], [cy]) on the ground height [z], half-extent
     * [radius], black-tinted so the sampled gradient reads as a
     * dark disc under either renderer.
     */
    fun tris(cx: Float, cy: Float, z: Float, radius: Float): List<RenderTri> {
        val up = Vec3(0f, 0f, 1f)
        val a = Vec3(cx - radius, cy - radius, z)
        val b = Vec3(cx + radius, cy - radius, z)
        val c = Vec3(cx + radius, cy + radius, z)
        val d = Vec3(cx - radius, cy + radius, z)
        val uv = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f)
        val uv2 = floatArrayOf(0f, 0f, 1f, 1f, 0f, 1f)
        return listOf(
            RenderTri(a, b, c, up, up, up, uv, texture, 0xFF000000.toInt(), 0x000000, blend),
            RenderTri(a, c, d, up, up, up, uv2, texture, 0xFF000000.toInt(), 0x000000, blend)
        )
    }
}
