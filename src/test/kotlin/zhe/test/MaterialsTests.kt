package zhe.test

import zhe.big.BigArchive
import zhe.render3d.BlendSpec
import zhe.render3d.Camera
import zhe.render3d.RenderTexture
import zhe.render3d.RenderTri
import zhe.render3d.SceneCache
import zhe.render3d.SoftwareRenderer
import zhe.render3d.TerrainHeightfield
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.blendPixel
import zhe.w3d.Vec3
import java.io.File

/**
 * Stage 4 slice 15 — material alpha/blend classification and rendering.
 *
 * Coverage: (1) SHADERS + SHADER_IDS decoding from a synthetic W3D
 * (uniform + per-vertex id layouts, missing materials = OPAQUE);
 * (2) the shared blend-factor math against hand-computed values;
 * (3) RenderTexture.sample returning real interpolated alpha;
 * (4) the software renderer's two passes (alpha-test discard shows
 * what is behind, blend factors composite, transparent fragments
 * still depth-test against the opaque pass); (5) SceneCache v2
 * round-tripping blend state; (6) terrain buildTriangles UVs for a
 * guttered atlas; (7) real-data classification of the exact models
 * from the owner's screenshots (Chinook rotors, dozer headlights,
 * snow pine) when the layered archives are present.
 */
fun testMaterials() {
    testMaterialFixture()
    testBlendMath()
    testSampleAlpha()
    testRendererMaterialPasses()
    testSceneCacheBlendRoundTrip()
    testGutterUvs()
    testMaterialRealData()
}

// ---------------------------------------------------------------- fixture

private fun matChunk(type: Int, payload: ByteArray, container: Boolean): ByteArray {
    val size = payload.size.toLong() or (if (container) 0x8000_0000L else 0L)
    return ByteBuilder().u32le(type.toLong()).u32le(size).raw(payload).build()
}

/** One 16-byte W3dShaderStruct in file field order. */
private fun shaderBytes(srcBlend: Int, dstBlend: Int, alphaTest: Boolean, depthMask: Boolean): ByteArray =
    ByteBuilder()
        .u8(3) // DepthCompare = LESS
        .u8(if (depthMask) 1 else 0) // DepthMask
        .u8(0) // ColorMask
        .u8(dstBlend) // DestBlend
        .u8(0) // FogFunc
        .u8(1) // PriGradient = MODULATE
        .u8(0) // SecGradient
        .u8(srcBlend) // SrcBlend
        .u8(1) // Texturing on
        .u8(0).u8(0) // Detail funcs
        .u8(0) // ShaderPreset
        .u8(if (alphaTest) 1 else 0) // AlphaTest
        .zeros(3)
        .build()

/**
 * One quad mesh (4 verts, 2 tris: (0,1,2) and (2,3,0)) carrying the
 * given shaders and SHADER_IDS payload; null shaderIds = no material
 * chunks at all.
 */
private fun materialW3d(shaders: List<ByteArray>, shaderIds: IntArray?): ByteArray {
    fun name16(s: String): ByteArray {
        val b = ByteArray(16)
        s.toByteArray(Charsets.US_ASCII).copyInto(b)
        return b
    }
    val header = ByteBuilder()
        .u32le(0x00040002L).u32le(0L)
        .raw(name16("QUAD")).raw(name16("MATBOX"))
        .u32le(2).u32le(4).u32le(1).u32le(0).u32le(0).u32le(0).u32le(0)
        .u32le(3).u32le(1)
        .f32(0f).f32(0f).f32(0f).f32(1f).f32(1f).f32(0f)
        .f32(0.5f).f32(0.5f).f32(0f).f32(0.75f)
        .build()
    val verts = ByteBuilder()
        .f32(0f).f32(0f).f32(0f).f32(1f).f32(0f).f32(0f)
        .f32(1f).f32(1f).f32(0f).f32(0f).f32(1f).f32(0f).build()
    val norms = ByteBuilder()
        .f32(0f).f32(0f).f32(1f).f32(0f).f32(0f).f32(1f)
        .f32(0f).f32(0f).f32(1f).f32(0f).f32(0f).f32(1f).build()
    val tris = ByteBuilder()
        .u32le(0).u32le(1).u32le(2).zeros(20)
        .u32le(2).u32le(3).u32le(0).zeros(20).build()
    val textureName = matChunk(0x32, ByteBuilder().cString("TESTTEX.DDS").build(), container = false)
    val textures = matChunk(0x30, matChunk(0x31, textureName, container = true), container = true)
    val texIds = matChunk(0x49, ByteBuilder().u32le(0).build(), container = false)
    val texcoords = matChunk(
        0x4A,
        ByteBuilder().f32(0f).f32(0f).f32(1f).f32(0f).f32(1f).f32(1f).f32(0f).f32(1f).build(),
        container = false
    )
    val stage = matChunk(0x48, texIds + texcoords, container = true)

    var materials = ByteArray(0)
    var pass = stage
    if (shaderIds != null) {
        val info = ByteBuilder().u32le(1).u32le(1).u32le(shaders.size.toLong()).u32le(1).build()
        materials = matChunk(0x28, info, container = false) +
            matChunk(0x29, shaders.fold(ByteArray(0)) { a, b -> a + b }, container = false)
        val idsPayload = ByteBuilder()
        for (id in shaderIds) idsPayload.u32le(id.toLong())
        pass = matChunk(0x3A, idsPayload.build(), container = false) + stage
    }
    val matPass = matChunk(0x38, pass, container = true)
    return matChunk(
        0x00,
        matChunk(0x1F, header, container = false) +
            matChunk(0x02, verts, container = false) +
            matChunk(0x03, norms, container = false) +
            matChunk(0x20, tris, container = false) +
            textures + materials + matPass,
        container = true
    )
}

private fun testMaterialFixture() {
    val opaque = shaderBytes(srcBlend = 1, dstBlend = 0, alphaTest = false, depthMask = true)
    val cutout = shaderBytes(srcBlend = 1, dstBlend = 0, alphaTest = true, depthMask = true)
    val additive = shaderBytes(srcBlend = 1, dstBlend = 1, alphaTest = false, depthMask = false)

    // Per-vertex ids [1, 0, 2, 0]: tri (0,1,2) takes vertex 0 -> shader 1
    // (cutout); tri (2,3,0) takes vertex 2 -> shader 2 (additive).
    val model = W3dGeometryExtractor.extract(
        "MATBOX.W3D", materialW3d(listOf(opaque, cutout, additive), intArrayOf(1, 0, 2, 0))
    )
    val mesh = model.meshes.single()
    Check.eq("mat.fix.shaderCount", 3, mesh.shaders.size)
    Check.eq("mat.fix.s1.src", 1, mesh.shaders[1].srcBlend)
    Check.eq("mat.fix.s1.dst", 0, mesh.shaders[1].destBlend)
    Check.isTrue("mat.fix.s1.alphaTest", mesh.shaders[1].alphaTest)
    Check.isTrue("mat.fix.s1.depthMask", mesh.shaders[1].depthMask)
    Check.isTrue("mat.fix.s2.noDepthMask", !mesh.shaders[2].depthMask)
    Check.eq("mat.fix.tri0.blend", BlendSpec(1, 0, alphaTest = true, depthWrite = true), mesh.blendForTriangle(0))
    Check.eq("mat.fix.tri1.blend", BlendSpec(1, 1, alphaTest = false, depthWrite = false), mesh.blendForTriangle(1))
    Check.isTrue("mat.fix.tri0.noBlendPass", !mesh.blendForTriangle(0).needsBlendPass)
    Check.isTrue("mat.fix.tri1.blendPass", mesh.blendForTriangle(1).needsBlendPass)
    Check.isTrue("mat.fix.tri1.additive", mesh.blendForTriangle(1).isAdditive)

    // Uniform ids: one entry classifies the whole mesh.
    val uniform = W3dGeometryExtractor.extract(
        "MATBOX.W3D", materialW3d(listOf(opaque, cutout, additive), intArrayOf(2))
    ).meshes.single()
    Check.eq("mat.fix.uniform.singleIdx", 2, uniform.singleShaderIndex)
    Check.eq("mat.fix.uniform.tri0", BlendSpec(1, 1, false, false), uniform.blendForTriangle(0))
    Check.eq("mat.fix.uniform.tri1", BlendSpec(1, 1, false, false), uniform.blendForTriangle(1))

    // No material chunks at all: everything classifies OPAQUE (the
    // pre-slice-15 behaviour for hand-built fixtures).
    val bare = W3dGeometryExtractor.extract(
        "MATBOX.W3D", materialW3d(emptyList(), null)
    ).meshes.single()
    Check.isTrue("mat.fix.bare.noShaders", bare.shaders.isEmpty())
    Check.eq("mat.fix.bare.blend", BlendSpec.OPAQUE, bare.blendForTriangle(0))
}

// ---------------------------------------------------------------- blend math

private fun testBlendMath() {
    // Additive (ONE, ONE): src + dst.
    Check.eq(
        "mat.blend.additive", 0xFF6E461E.toInt(),
        blendPixel(BlendSpec(1, 1, false, false), 100, 50, 0, 255, 10, 20, 30)
    )
    // SRC_ALPHA / ONE_MINUS_SRC_ALPHA at alpha 128 over blue:
    // r = 200*128/255 = 100, g = 100*128/255 = 50, b = 200*127/255 = 99.
    Check.eq(
        "mat.blend.srcAlpha", (0xFF shl 24) or (100 shl 16) or (50 shl 8) or 99,
        blendPixel(BlendSpec(4, 5, false, false), 200, 100, 0, 128, 0, 0, 200)
    )
    // SRC_COLOR / ONE_MINUS_SRC_ALPHA at alpha 255 (the Chinook rotor +
    // dozer beam family): dst term vanishes, src squares:
    // r = 200*200/255 = 156, g = 100*100/255 = 39, b = 50*50/255 = 9.
    Check.eq(
        "mat.blend.srcColor", (0xFF shl 24) or (156 shl 16) or (39 shl 8) or 9,
        blendPixel(BlendSpec(2, 5, false, false), 200, 100, 50, 255, 10, 10, 10)
    )
    // Identity pair reports no blend pass; anything else does.
    Check.isTrue("mat.blend.opaqueNoPass", !BlendSpec.OPAQUE.needsBlendPass)
    Check.isTrue("mat.blend.cutoutNoPass", !BlendSpec(1, 0, true, true).needsBlendPass)
}

// ---------------------------------------------------------------- sample alpha

private fun testSampleAlpha() {
    val tex = RenderTexture(2, 1, intArrayOf(0x00000000, 0xFFFFFFFF.toInt()))
    Check.eq("mat.sample.alpha0", 0, (tex.sample(0.25f, 0.5f) ushr 24) and 0xFF)
    Check.eq("mat.sample.alpha255", 255, (tex.sample(0.75f, 0.5f) ushr 24) and 0xFF)
    val mid = (tex.sample(0.5f, 0.5f) ushr 24) and 0xFF
    Check.isTrue("mat.sample.alphaMid($mid)", mid in 120..135)
}

// ---------------------------------------------------------------- renderer passes

private fun matTri(
    cx: Float, cz: Float, extent: Float, y: Float,
    uv: FloatArray?, tex: RenderTexture?, flatColor: Int, blend: BlendSpec
): RenderTri {
    val n = Vec3(0f, -1f, 0f)
    return RenderTri(
        Vec3(cx - extent, y, cz - extent), Vec3(cx + extent, y, cz - extent), Vec3(cx, y, cz + extent),
        n, n, n, uv, tex, flatColor, 0xFFFFFF, blend
    )
}

private fun testRendererMaterialPasses() {
    val cam = Camera(Vec3(0f, -10f, 0f), Vec3(0f, 0f, 0f), Vec3(0f, 0f, 1f), 40f)
    val light = Vec3(0f, -1f, 0f) // head-on: shade = 1
    val green = 0xFF00FF00.toInt()
    val red = 0xFFFF0000.toInt()

    // --- alpha test: a discarded texel lets the background show through.
    val halfAlpha = RenderTexture(2, 1, intArrayOf(0x00000000, 0xFFFF0000.toInt()))
    val uvLeft = floatArrayOf(0.25f, 0.5f, 0.25f, 0.5f, 0.25f, 0.5f)
    val uvRight = floatArrayOf(0.75f, 0.5f, 0.75f, 0.5f, 0.75f, 0.5f)
    val cutout = BlendSpec(1, 0, alphaTest = true, depthWrite = true)
    val bg = matTri(0f, 0f, 8f, 4f, null, null, green, BlendSpec.OPAQUE)
    val r1 = SoftwareRenderer(64, 64)
    val fb1 = r1.render(
        listOf(
            bg,
            matTri(-2f, 0f, 1.1f, 0f, uvLeft, halfAlpha, 0, cutout), // samples the alpha-0 texel
            matTri(2f, 0f, 1.1f, 0f, uvRight, halfAlpha, 0, cutout), // samples the opaque red texel
            matTri(0f, -2.4f, 1.0f, 0f, uvLeft, halfAlpha, 0, BlendSpec.OPAQUE) // no test: paints the texel RGB (black)
        ),
        cam, light, background = 0
    )
    Check.eq("mat.render.cutout.discardedShowsBg", green, fb1[32 * 64 + 14])
    Check.eq("mat.render.cutout.keptShowsTexel", red, fb1[32 * 64 + 50])
    Check.eq("mat.render.opaqueSpecPaintsBlack", 0xFF000000.toInt(), fb1[53 * 64 + 32])

    // --- blend pass: additive + src-alpha composites, depth-tested.
    val black = matTri(0f, 0f, 8f, 4f, null, null, 0xFF000000.toInt(), BlendSpec.OPAQUE)
    val r2 = SoftwareRenderer(64, 64)
    val fb2 = r2.render(
        listOf(
            black,
            // additive navy over black = the navy itself
            matTri(-2f, 0f, 1.1f, 0f, null, null, 0xFF000050.toInt(), BlendSpec(1, 1, false, false)),
            // src-alpha red (alpha 128) over black = half red
            matTri(2f, 0f, 1.1f, 0f, null, null, 0x80FF0000.toInt(), BlendSpec(4, 5, false, false)),
            // additive blue BEHIND an opaque red: must be occluded even
            // though it is listed (and sorted) into the later pass
            matTri(0f, -2.4f, 1.0f, 1f, null, null, 0xFF0000FF.toInt(), BlendSpec(1, 1, false, false)),
            matTri(0f, -2.4f, 1.0f, -1f, null, null, red, BlendSpec.OPAQUE),
            // additive blue IN FRONT of opaque red: red + blue = magenta
            matTri(0f, 2.4f, 1.0f, 1f, null, null, red, BlendSpec.OPAQUE),
            matTri(0f, 2.4f, 1.0f, -1f, null, null, 0xFF0000FF.toInt(), BlendSpec(1, 1, false, false))
        ),
        cam, light, background = 0
    )
    Check.eq("mat.render.additiveOverBlack", 0xFF000050.toInt(), fb2[32 * 64 + 14])
    Check.eq("mat.render.srcAlphaOverBlack", 0xFF800000.toInt(), fb2[32 * 64 + 50])
    Check.eq("mat.render.blendOccludedByOpaque", red, fb2[53 * 64 + 32])
    Check.eq("mat.render.additiveOverRed", 0xFFFF00FF.toInt(), fb2[11 * 64 + 32])
}

// ---------------------------------------------------------------- scene cache

private fun testSceneCacheBlendRoundTrip() {
    fun tri(blend: BlendSpec): RenderTri {
        val n = Vec3(0f, 0f, 1f)
        return RenderTri(
            Vec3(0f, 0f, 0f), Vec3(1f, 0f, 0f), Vec3(0f, 1f, 0f),
            n, n, n, null, null, 0xFF112233.toInt(), 0xFFFFFF, blend
        )
    }
    val specs = listOf(
        BlendSpec.OPAQUE,
        BlendSpec(1, 0, alphaTest = true, depthWrite = true),
        BlendSpec(2, 5, alphaTest = false, depthWrite = false),
        BlendSpec(1, 1, alphaTest = false, depthWrite = false)
    )
    val data = SceneCache.Data(specs.map { tri(it) }, terrainTriangleCount = 1, placedCount = 2)
    val file = File.createTempFile("zhsc-blend", ".bin")
    try {
        SceneCache.save(file, "fp", data)
        val loaded = SceneCache.load(file, "fp")
        Check.isTrue("mat.cache.loaded", loaded != null)
        if (loaded != null) {
            Check.eq("mat.cache.blends", specs, loaded.triangles.map { it.blend })
            Check.eq("mat.cache.hash", SceneCache.contentHash(data), SceneCache.contentHash(loaded))
        }
    } finally {
        file.delete()
    }
}

// ---------------------------------------------------------------- gutter UVs

private fun testGutterUvs() {
    val samples = ByteArray(9) // 3x3 flat lattice
    val hf = TerrainHeightfield(3, 3, 0, samples)
    val atlas = RenderTexture(18, 18, IntArray(18 * 18))
    val tris = hf.buildTriangles(atlas, pixelsPerCell = 4, gutter = 1)
    // Cell (0,0): stride 6, inner rect starts at texel (1, 13) of 18.
    val uv0 = tris[0].uv!!
    Check.isTrue("mat.gutter.u0", kotlin.math.abs(uv0[0] - 1f / 18f) < 1e-6f)
    Check.isTrue("mat.gutter.u1", kotlin.math.abs(uv0[2] - 5f / 18f) < 1e-6f)
    Check.isTrue("mat.gutter.vSouth", kotlin.math.abs(uv0[1] - 17f / 18f) < 1e-6f)
    Check.isTrue("mat.gutter.vNorth", kotlin.math.abs(uv0[5] - 13f / 18f) < 1e-6f)
    // Legacy mode is untouched: whole-atlas fractions.
    val legacy = hf.buildTriangles(atlas)
    Check.isTrue("mat.gutter.legacyU1", kotlin.math.abs(legacy[0].uv!![2] - 1f / 3f) < 1e-6f)
}

// ---------------------------------------------------------------- real data

private fun testMaterialRealData() {
    val layered = File("out/merged/w3d-layered.big")
    if (!layered.isFile) {
        println("  (mat real-data checks skipped: out/merged/w3d-layered.big absent)")
        return
    }
    val arc = BigArchive.parse(layered.readBytes())

    fun meshOf(entry: String, fullName: String): zhe.render3d.W3dMeshGeometry {
        val bytes = arc.extract(entry) ?: error("missing entry $entry")
        val model = W3dGeometryExtractor.extract(entry, bytes)
        return model.meshes.first { it.fullName == fullName }
    }

    // The Chinook rotor discs: (SRC_COLOR, ONE_MINUS_SRC_ALPHA), no
    // depth write — the authored state behind the black discs.
    val props = meshOf("Art\\W3D\\AVChinook.W3D", "AVCHINOOK.PROPS01")
    Check.eq(
        "mat.real.chinook.propsBlend", BlendSpec(2, 5, alphaTest = false, depthWrite = false),
        props.blendForTriangle(0)
    )
    val chassis = meshOf("Art\\W3D\\AVChinook.W3D", "AVCHINOOK.CHASSIS")
    Check.eq("mat.real.chinook.chassisOpaque", BlendSpec.OPAQUE, chassis.blendForTriangle(0))

    // The dozer's headlight beam: same translucent family.
    val beam = meshOf("Art\\W3D\\avconstdoz.W3D", "AVCONSTDOZ.HEADLIGHT01")
    Check.eq(
        "mat.real.dozer.beamBlend", BlendSpec(2, 5, alphaTest = false, depthWrite = false),
        beam.blendForTriangle(0)
    )

    // Snow pine canopy: alpha-tested cutout, no blend pass, all meshes.
    val pineBytes = arc.extract("Art\\W3D\\PTPine02_s.W3D") ?: error("missing pine")
    val pine = W3dGeometryExtractor.extract("PTPine02_s.W3D", pineBytes)
    val pineSpecs = pine.meshes.flatMap { m -> (0 until m.triCount).map { m.blendForTriangle(it) } }.toSet()
    Check.isTrue(
        "mat.real.pine.allCutout ($pineSpecs)",
        pineSpecs.isNotEmpty() && pineSpecs.all { it.alphaTest && !it.needsBlendPass && it.depthWrite }
    )
}
