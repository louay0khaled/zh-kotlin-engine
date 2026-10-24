package zhe.render3d

/**
 * Material render state carried from the W3D SHADERS chunk (slice 15).
 *
 * Why this exists: the device screenshots showed rotor discs painted
 * solid black, tree-canopy cards painted solid grey, and headlight
 * cones painted as opaque pale wedges. The slice-15 census (see
 * README) proved the cause is not missing texture data — the DDS/TGA
 * decoders preserve alpha, and [RenderTexture] kept it — but that the
 * engine dropped the per-material BLEND / ALPHA-TEST state the
 * original game authored in every mesh's SHADERS chunk: the extractor
 * never read it, [RenderTri] could not carry it, and both renderers
 * drew everything opaque.
 *
 * The fix carries the authored state verbatim: the two blend factors,
 * the alpha-test flag and the depth-write flag, resolved per triangle
 * from the mesh's pass-0 SHADER_IDS. Both renderers implement the
 * exact factor equation, so the software proofs and the GL device
 * path agree by construction.
 */

/** W3D blend factor codes, numeric values exactly as stored (w3d_file.h). */
object W3dBlendFactor {
    const val ZERO = 0
    const val ONE = 1
    const val SRC_COLOR = 2
    const val ONE_MINUS_SRC_COLOR = 3
    const val SRC_ALPHA = 4
    const val ONE_MINUS_SRC_ALPHA = 5
    const val DST_ALPHA = 6
    const val ONE_MINUS_DST_ALPHA = 7
}

/**
 * One decoded W3D shader struct (16 bytes, w3d_file.h W3dShaderStruct).
 * Field order in the file: DepthCompare, DepthMask, ColorMask,
 * DestBlend, FogFunc, PriGradient, SecGradient, SrcBlend, Texturing,
 * DetailColorFunc, DetailAlphaFunc, ShaderPreset, AlphaTest, then
 * 3 pad bytes. The slice-15 census validated this layout across all
 * 70,557 meshes of the layered W3D corpus (DepthCompare ≡ 3 "LESS",
 * AlphaTest ∈ {0,1}, Texturing ∈ {0,1} everywhere).
 */
class W3dShader(
    val depthCompare: Int,
    val depthMask: Boolean,
    val colorMask: Int,
    val destBlend: Int,
    val fogFunc: Int,
    val priGradient: Int,
    val secGradient: Int,
    val srcBlend: Int,
    val texturing: Boolean,
    val detailColorFunc: Int,
    val detailAlphaFunc: Int,
    val shaderPreset: Int,
    val alphaTest: Boolean
) {
    /** The render classification both renderers consume. */
    fun blendSpec(): BlendSpec =
        BlendSpec(srcBlend, destBlend, alphaTest, depthMask)

    override fun toString(): String =
        "W3dShader(src=$srcBlend dst=$destBlend aTest=$alphaTest dMask=$depthMask tex=$texturing)"
}

/**
 * The resolved per-triangle render state: blend factors plus the
 * alpha-test and depth-write flags. Value semantics (equals/hashCode)
 * so renderers can group batches by it.
 *
 * [needsBlendPass] is true when the factor pair is not the identity
 * (ONE, ZERO): such triangles render in the transparent pass, sorted
 * back-to-front, testing depth but writing it only when the authored
 * shader says so ([depthWrite]).
 *
 * [ALPHA_TEST_CUTOFF] is the discard threshold for alpha-tested
 * materials (the pine canopies, fences, grates of the corpus: 20,121
 * meshes with shader (ONE, ZERO, test on)). 0.5 matches the retail
 * fixed-function convention (GL_ALPHA_TEST ref 0.5 in the D3D7/8-era
 * renderer this data was authored for).
 */
class BlendSpec(
    val srcBlend: Int,
    val dstBlend: Int,
    val alphaTest: Boolean,
    val depthWrite: Boolean
) {
    val needsBlendPass: Boolean
        get() = !(srcBlend == W3dBlendFactor.ONE && dstBlend == W3dBlendFactor.ZERO)

    /** Additive glow family: (ONE, ONE) — light beams' cousins, muzzle glows, red lights. */
    val isAdditive: Boolean
        get() = srcBlend == W3dBlendFactor.ONE && dstBlend == W3dBlendFactor.ONE

    override fun equals(other: Any?): Boolean =
        other is BlendSpec && srcBlend == other.srcBlend && dstBlend == other.dstBlend &&
            alphaTest == other.alphaTest && depthWrite == other.depthWrite

    override fun hashCode(): Int {
        var h = srcBlend
        h = h * 31 + dstBlend
        h = h * 31 + if (alphaTest) 1 else 0
        h = h * 31 + if (depthWrite) 1 else 0
        return h
    }

    override fun toString(): String =
        "BlendSpec(src=$srcBlend dst=$dstBlend aTest=$alphaTest depthWrite=$depthWrite)"

    companion object {
        /** The pre-slice-15 behaviour: draw opaque, write depth, no test. */
        val OPAQUE = BlendSpec(W3dBlendFactor.ONE, W3dBlendFactor.ZERO, alphaTest = false, depthWrite = true)

        const val ALPHA_TEST_CUTOFF: Float = 0.5f
        /** Same threshold in byte space: discard when texel alpha < 128. */
        const val ALPHA_TEST_CUTOFF_BYTE: Int = 128
    }
}

/**
 * One blend factor evaluated in 0..255 channel space: returns the
 * multiplier (numerator over 255) for a source or destination term
 * given the source pixel (sr, sg, sb, sa) and the framebuffer pixel
 * (dr, dg, db). The framebuffer is opaque, so DST_ALPHA reads 255.
 * Shared by [SoftwareRenderer] and the tests; the GL path maps the
 * same codes to the identically-named GL enum values.
 */
fun blendFactorTimes255(
    factor: Int, channel: Int,
    sr: Int, sg: Int, sb: Int, sa: Int,
    dr: Int, dg: Int, db: Int
): Int = when (factor) {
    W3dBlendFactor.ZERO -> 0
    W3dBlendFactor.ONE -> 255
    W3dBlendFactor.SRC_COLOR -> when (channel) { 0 -> sr; 1 -> sg; else -> sb }
    W3dBlendFactor.ONE_MINUS_SRC_COLOR -> when (channel) { 0 -> 255 - sr; 1 -> 255 - sg; else -> 255 - sb }
    W3dBlendFactor.SRC_ALPHA -> sa
    W3dBlendFactor.ONE_MINUS_SRC_ALPHA -> 255 - sa
    W3dBlendFactor.DST_ALPHA -> 255
    W3dBlendFactor.ONE_MINUS_DST_ALPHA -> 0
    else -> 255
}

/** out = src*srcFactor + dst*dstFactor per channel, all in 0..255 space. */
fun blendPixel(
    spec: BlendSpec,
    sr: Int, sg: Int, sb: Int, sa: Int,
    dr: Int, dg: Int, db: Int
): Int {
    val or = (sr * blendFactorTimes255(spec.srcBlend, 0, sr, sg, sb, sa, dr, dg, db) +
        dr * blendFactorTimes255(spec.dstBlend, 0, sr, sg, sb, sa, dr, dg, db)) / 255
    val og = (sg * blendFactorTimes255(spec.srcBlend, 1, sr, sg, sb, sa, dr, dg, db) +
        dg * blendFactorTimes255(spec.dstBlend, 1, sr, sg, sb, sa, dr, dg, db)) / 255
    val ob = (sb * blendFactorTimes255(spec.srcBlend, 2, sr, sg, sb, sa, dr, dg, db) +
        db * blendFactorTimes255(spec.dstBlend, 2, sr, sg, sb, sa, dr, dg, db)) / 255
    return (0xFF shl 24) or
        (or.coerceIn(0, 255) shl 16) or (og.coerceIn(0, 255) shl 8) or ob.coerceIn(0, 255)
}
