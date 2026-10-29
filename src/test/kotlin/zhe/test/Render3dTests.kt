package zhe.test

import zhe.big.BigArchive
import zhe.render3d.Camera
import zhe.render3d.Mat4
import zhe.render3d.Quat
import zhe.render3d.RenderTexture
import zhe.render3d.RenderTri
import zhe.render3d.SceneBuilder
import zhe.render3d.SoftwareRenderer
import zhe.render3d.W3dGeometryExtractor
import zhe.w3d.Vec3
import java.io.File
import kotlin.math.abs

/**
 * Stage 4 slice 6 tests: rasterizer math (projection, z-buffer occlusion,
 * barycentric UV interpolation), bind-pose placement, and geometry
 * extraction invariants — synthetic fixtures for the mechanics, plus the
 * real AVCrusader file from W3DZH.big when it is present on this machine.
 * Registered in runAllTests.
 */
fun testRender3d() {
    testRender3dMath()
    testRender3dZBuffer()
    testRender3dUvSampling()
    testRender3dSamplingStep0()
    testRender3dExtractionFixture()
    testRender3dRealModel()
    testRender3dTwoSided()
    testRender3dShadowBlob()
}

/**
 * Slice 30 (D7): the blob-shadow asset — a radial alpha gradient
 * (opaque centre, transparent corners/edges) on a shared texture,
 * and the ground quad built from it: two triangles, alpha-blended,
 * no depth write, spanning exactly the requested radius.
 */
private fun testRender3dShadowBlob() {
    val tex = zhe.render3d.ShadowBlob.texture
    val s = zhe.render3d.ShadowBlob.SIZE
    fun alpha(x: Int, y: Int) = (tex.argb[y * s + x] ushr 24) and 0xFF
    Check.isTrue("r3d.blob.centerOpaque (was ${alpha(s / 2, s / 2)})", alpha(s / 2, s / 2) > 150)
    Check.isTrue("r3d.blob.cornerClear", alpha(0, 0) == 0 && alpha(s - 1, s - 1) == 0)
    Check.isTrue(
        "r3d.blob.fallsOff",
        alpha(s / 2, s / 2) > alpha(s / 2 + s / 4, s / 2) && alpha(s / 2 + s / 4, s / 2) > 0
    )
    val tris = zhe.render3d.ShadowBlob.tris(10f, 20f, 3f, 5f)
    Check.isTrue("r3d.blob.twoTris", tris.size == 2)
    Check.isTrue("r3d.blob.sharedTexture", tris.all { it.texture === tex })
    Check.isTrue("r3d.blob.blendPass", tris.all { it.blend.needsBlendPass && !it.blend.depthWrite })
    val xs = tris.flatMap { listOf(it.p0.x, it.p1.x, it.p2.x) }
    val ys = tris.flatMap { listOf(it.p0.y, it.p1.y, it.p2.y) }
    val zs = tris.flatMap { listOf(it.p0.z, it.p1.z, it.p2.z) }
    Check.isTrue(
        "r3d.blob.extent (x ${xs.min()}-${xs.max()}, y ${ys.min()}-${ys.max()}, z ${zs.toSet()})",
        xs.min() == 5f && xs.max() == 15f && ys.min() == 15f && ys.max() == 25f && zs.all { it == 3f }
    )
}

/**
 * Slice 30 (D1): the extractor reads W3D_MESH_FLAG_TWO_SIDED
 * (MESH_HEADER3 attributes bit 0x2000). Measured on the real files:
 * every ZBSupplyDK mesh header has attributes 0 (its four Lightbeam
 * floodlight cones are single-sided — drawn two-sided they
 * double-blend into the solid white cones of the device audit),
 * while AVHUMMER's HEADLIGHT01 carries 0x2170 and is genuinely
 * two-sided.
 */
private fun testRender3dTwoSided() {
    val home = listOfNotNull(System.getenv("HOME"), System.getProperty("user.home")).firstOrNull()
    // ZBSupplyDK ships in the Classic W3D.big; AVHUMMER in W3DZH.big.
    val archiveFiles = listOfNotNull(
        home?.let { File(it, "workspace/user/files/W3DZH.big") },
        File("data/W3D.big"),
        home?.let { File(it, "workspace/projects/zh-kotlin-engine/data/W3D.big") }
    ).filter { it.isFile }
    if (archiveFiles.isEmpty()) {
        println("  (r3d two-sided checks skipped: no W3D archive present)")
        return
    }
    val archives = archiveFiles.map { BigArchive.parse(it.readBytes()) }
    fun model(name: String) = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, name) }
        ?.let { W3dGeometryExtractor.extract(it.first, it.second) }
    val dock = model("ZBSupplyDK")
    Check.isTrue("r3d.twoSided.dockFound", dock != null)
    if (dock != null) {
        Check.isTrue(
            "r3d.twoSided.dockAllSingle (twoSided=${dock.meshes.count { it.twoSided }}/${dock.meshes.size})",
            dock.meshes.all { !it.twoSided }
        )
    }
    val hummer = model("AVHUMMER")
    Check.isTrue("r3d.twoSided.hummerFound", hummer != null)
    if (hummer != null) {
        val headlight = hummer.meshes.firstOrNull { it.fullName == "AVHUMMER.HEADLIGHT01" }
        Check.isTrue("r3d.twoSided.headlightFound", headlight != null)
        Check.isTrue("r3d.twoSided.headlightTwoSided", headlight?.twoSided == true)
    }
}

private fun approx(name: String, expected: Float, actual: Float, eps: Float = 0.01f) {
    Check.isTrue("$name (expected ~$expected, was $actual)", abs(expected - actual) <= eps)
}

private fun testRender3dMath() {
    // Mat4: translation moves points, leaves directions alone (renormalized).
    val t = Mat4.translation(Vec3(10f, 20f, 30f))
    val p = t.transformPoint(Vec3(1f, 2f, 3f))
    Check.eq("r3d.mat.translate", Vec3(11f, 22f, 33f), p)
    val rz = Mat4.fromQuaternion(Quat(0f, 0f, 1f, 0f)) // 180 degrees about Z
    val rp = rz.transformPoint(Vec3(1f, 0f, 0f))
    approx("r3d.mat.rotZ180.x", -1f, rp.x, 0.001f)
    approx("r3d.mat.rotZ180.y", 0f, rp.y, 0.001f)
    val ident = Mat4.fromQuaternion(Quat(0f, 0f, 0f, 1f))
    Check.eq("r3d.mat.quatIdentity", Vec3(3f, -2f, 5f), ident.transformPoint(Vec3(3f, -2f, 5f)))

    // Camera projection: eye at origin looking down -Y... use a Z-up setup:
    // eye (0,-10,0), target origin, up +Z. Center point -> screen center.
    val cam = Camera(Vec3(0f, -10f, 0f), Vec3(0f, 0f, 0f), Vec3(0f, 0f, 1f), 40f)
    val center = cam.project(Vec3(0f, 0f, 0f), 512, 512)
    Check.isTrue("r3d.proj.center.exists", center != null)
    approx("r3d.proj.center.x", 256f, center!![0], 0.5f)
    approx("r3d.proj.center.y", 256f, center[1], 0.5f)
    approx("r3d.proj.center.depth", 10f, center[2], 0.001f)
    // A point to the camera's right (+X world here) lands right of center.
    val right = cam.project(Vec3(2f, 0f, 0f), 512, 512)
    Check.isTrue("r3d.proj.right", right != null && right[0] > 256f)
    // A point above center (+Z) lands above center (smaller screen y).
    val above = cam.project(Vec3(0f, 0f, 2f), 512, 512)
    Check.isTrue("r3d.proj.above", above != null && above[1] < 256f)
    // Behind the camera -> null.
    Check.eq("r3d.proj.behind", null, cam.project(Vec3(0f, -20f, 0f), 512, 512))
}

private fun flatTri(z: Float, extent: Float, color: Int): RenderTri {
    // Triangle in the plane y=0 facing the camera used below (eye at -Y).
    val n = Vec3(0f, -1f, 0f)
    return RenderTri(
        Vec3(-extent, 0f, -extent), Vec3(extent, 0f, -extent), Vec3(0f, 0f, extent),
        n, n, n, null, null, color
    )
}

private fun testRender3dZBuffer() {
    val red = 0xFFFF0000.toInt()
    val green = 0xFF00FF00.toInt()
    val cam = Camera(Vec3(0f, -10f, 0f), Vec3(0f, 0f, 0f), Vec3(0f, 0f, 1f), 40f)
    val light = Vec3(0f, -1f, 0f) // head-on: diffuse = 1 -> unshaded color survives
    val expected = SoftwareRenderer.shadeColor(red, 1f)

    val near = flatTri(0f, 3f, red)
    val far = flatTri(0f, 3f, green)
    // Far triangle is the same shape but pushed away: rebuild with y=+4.
    val farMoved = RenderTri(
        Vec3(-3f, 4f, -3f), Vec3(3f, 4f, -3f), Vec3(0f, 4f, 3f),
        Vec3(0f, -1f, 0f), Vec3(0f, -1f, 0f), Vec3(0f, -1f, 0f), null, null, green
    )
    Check.isTrue("r3d.zbuf.farSanity", far !== farMoved)

    val r1 = SoftwareRenderer(64, 64)
    val fb1 = r1.render(listOf(farMoved, near), cam, light, background = 0)
    Check.eq("r3d.zbuf.nearWins.farDrawnFirst", expected, fb1[32 * 64 + 32])

    val r2 = SoftwareRenderer(64, 64)
    val fb2 = r2.render(listOf(near, farMoved), cam, light, background = 0)
    Check.eq("r3d.zbuf.nearWins.nearDrawnFirst", expected, fb2[32 * 64 + 32])
}

private fun testRender3dUvSampling() {
    // 2x2 texture: TL red, TR green, BL blue, BR white (top row first).
    val tex = RenderTexture(
        2, 2,
        intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFFFF.toInt())
    )
    // Texel centers are exact.
    Check.eq("r3d.uv.tl", 0xFFFF0000.toInt(), tex.sample(0.25f, 0.25f))
    Check.eq("r3d.uv.tr", 0xFF00FF00.toInt(), tex.sample(0.75f, 0.25f))
    Check.eq("r3d.uv.bl", 0xFF0000FF.toInt(), tex.sample(0.25f, 0.75f))
    Check.eq("r3d.uv.br", 0xFFFFFFFF.toInt(), tex.sample(0.75f, 0.75f))
    // Center = mean of all four = (128,128,128)-ish gray.
    val c = tex.sample(0.5f, 0.5f)
    val cr = (c shr 16) and 0xFF; val cg = (c shr 8) and 0xFF; val cb = c and 0xFF
    Check.isTrue("r3d.uv.centerGray (was r=$cr g=$cg b=$cb)", abs(cr - 128) <= 1 && abs(cg - 128) <= 1 && abs(cb - 128) <= 1)

    // End-to-end: one textured triangle whose vertex UVs sit exactly on
    // texel centers (A = TL red, B = TR green, C = BL blue). The pixel at
    // the projected CENTROID interpolates UV (5/12, 5/12); the bilinear
    // rule gives rgb(142, 85, 85) there (hand-computed) — asserted with
    // a small per-channel tolerance for the pixel-center offset. (The
    // pre-step-0 version of this check relied on clamp-to-edge forming
    // a pure-color plateau near A; sampling now WRAPS — the retail
    // behavior — so no such plateau exists and the blend value itself
    // is the expectation.)
    val cam = Camera(Vec3(0f, -10f, 0f), Vec3(0f, 0f, 0f), Vec3(0f, 0f, 1f), 40f)
    val n = Vec3(0f, -1f, 0f)
    val tri = RenderTri(
        Vec3(-2f, 0f, -2f), Vec3(2f, 0f, -2f), Vec3(0f, 0f, 2f),
        n, n, n,
        floatArrayOf(0.25f, 0.25f, 0.75f, 0.25f, 0.25f, 0.75f),
        tex, 0
    )
    val r = SoftwareRenderer(128, 128)
    val fb = r.render(listOf(tri), cam, Vec3(0f, -1f, 0f), background = 0)
    val pa = cam.project(Vec3(-2f, 0f, -2f), 128, 128)!!
    val pb = cam.project(Vec3(2f, 0f, -2f), 128, 128)!!
    val pc = cam.project(Vec3(0f, 0f, 2f), 128, 128)!!
    val px = ((pa[0] + pb[0] + pc[0]) / 3f).toInt()
    val py = ((pa[1] + pb[1] + pc[1]) / 3f).toInt()
    val atCentroid = fb[py * 128 + px]
    val er = (atCentroid shr 16) and 0xFF; val eg = (atCentroid shr 8) and 0xFF; val eb = atCentroid and 0xFF
    Check.isTrue(
        "r3d.uv.triangleCentroidBlend (was r=$er g=$eg b=$eb, expected ~(142, 85, 85))",
        abs(er - 142) <= 8 && abs(eg - 85) <= 8 && abs(eb - 85) <= 8
    )
}

/**
 * Slice-7 step-0 regressions: (1) sampling WRAPS (repeat) — retail
 * meshes address tiled UV regions far outside [0, 1] (Detention Camp
 * v up to 55.6); clamping smeared edge texels across them. (2) The
 * texture library returns rows in W3D UV order — v = 0 is the
 * displayed image's BOTTOM row (proven by A/B render: un-flipped,
 * both proof tanks wore their running-gear atlas strip on the deck).
 * (3) House-color mesh recognition (name or Housecolor texture).
 */
private fun testRender3dSamplingStep0() {
    val tex = RenderTexture(
        2, 2,
        intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFFFF.toInt())
    )
    Check.eq("r3d.wrap.uPlus1", tex.sample(0.25f, 0.25f), tex.sample(1.25f, 0.25f))
    Check.eq("r3d.wrap.uNegative", tex.sample(0.75f, 0.25f), tex.sample(-0.25f, 0.25f))
    Check.eq("r3d.wrap.vTiled55", tex.sample(0.25f, 0.75f), tex.sample(0.25f, 55.75f))
    Check.eq("r3d.wrap.vTiledNotClamp", tex.sample(0.25f, 0.25f), tex.sample(0.25f, 55.25f))

    // 2x2 TGA, top-left origin: displayed top row RED, bottom row BLUE.
    fun px(b: Int, g: Int, r: Int) = byteArrayOf(b.toByte(), g.toByte(), r.toByte(), 0xFF.toByte())
    val tga = ByteBuilder()
        .u8(0).u8(0).u8(2)                 // no id, no color map, type 2 (true color)
        .u16le(0).u16le(0).u8(0)           // color map spec (unused)
        .u16le(0).u16le(0)                 // x/y origin
        .u16le(2).u16le(2)                 // 2x2
        .u8(32).u8(0x28)                   // 32 bpp, descriptor: top-origin + 8 alpha bits
        .raw(px(0, 0, 255)).raw(px(0, 0, 255))   // top row: red, red
        .raw(px(255, 0, 0)).raw(px(255, 0, 0))   // bottom row: blue, blue
        .build()
    val name = "Art\\Textures\\orient.tga"
    val indexSize = 8 + name.length + 1
    val firstOffset = 16 + indexSize
    val big = ByteBuilder()
        .ascii("BIGF").u32le((firstOffset + tga.size).toLong())
        .u32be(1).u32be(firstOffset.toLong())
        .u32be(firstOffset.toLong()).u32be(tga.size.toLong()).cString(name)
        .raw(tga)
        .build()
    val lib = zhe.render3d.TextureLibrary(BigArchive.parse(big))
    val resolved = lib.resolve("orient.tga")
    Check.isTrue("r3d.orient.resolved", resolved != null)
    if (resolved != null) {
        // v ~ 0 addresses the displayed BOTTOM (blue); v ~ 1 the TOP (red).
        Check.eq("r3d.orient.v0isBottom", 0xFF0000FF.toInt(), resolved.sample(0.5f, 0.25f))
        Check.eq("r3d.orient.v1isTop", 0xFFFF0000.toInt(), resolved.sample(0.5f, 0.75f))
    }

    fun geom(meshName: String, texNames: List<String>) = zhe.render3d.W3dMeshGeometry(
        meshName = meshName, containerName = "TANK",
        positions = FloatArray(0), normals = null, texcoords = null,
        triangleTextureIds = null, singleTextureIndex = -1,
        triangles = IntArray(0), textureNames = texNames,
        hasInfluences = false, headerNumTris = null, headerNumVertices = null
    )
    Check.isTrue("r3d.housecolor.byMeshName", zhe.render3d.HouseColor.isHouseColorMesh(geom("HOUSECOLOR01", listOf("x.tga"))))
    Check.isTrue("r3d.housecolor.byTexture", zhe.render3d.HouseColor.isHouseColorMesh(geom("SHELL", listOf("Housecolor2.tga"))))
    Check.isTrue("r3d.housecolor.negative", !zhe.render3d.HouseColor.isHouseColorMesh(geom("CHASSIS", listOf("avcrusader.tga"))))
    // Exclusion rule (step-0 second review): a house-color mesh is left
    // out of renders only while NONE of its textures resolve; a
    // resolved texture — or a non-house mesh — always renders.
    val houseMesh = geom("HOUSECOLOR01", listOf("Housecolor.tga"))
    Check.isTrue("r3d.housecolor.excludedWhenUnresolved", zhe.render3d.HouseColor.excludesFromRender(houseMesh) { false })
    Check.isTrue("r3d.housecolor.rendersWhenResolved", !zhe.render3d.HouseColor.excludesFromRender(houseMesh) { true })
    Check.isTrue(
        "r3d.housecolor.nonHouseNeverExcluded",
        !zhe.render3d.HouseColor.excludesFromRender(geom("CHASSIS", listOf("gone.tga"))) { false }
    )
    // Gap math behind the load-bearing rule (pure functions):
    // intervals [0,2] and [3,5] leave exactly one gap (2,3) at minGap 0.5
    val gaps = zhe.render3d.HouseColor.gapsInCoverage(listOf(0f to 2f, 3f to 5f), 0.5f)
    Check.isTrue("r3d.housecolor.gap.found", gaps.size == 1 && gaps[0] == (2f to 3f))
    // a 0.3-wide hole is below the threshold
    Check.isTrue(
        "r3d.housecolor.gap.belowThreshold",
        zhe.render3d.HouseColor.gapsInCoverage(listOf(0f to 2f, 2.3f to 5f), 0.5f).isEmpty()
    )
    // span coverage: exact plug = 1.0, half plug = 0.5, miss = 0
    approx("r3d.housecolor.cover.full", 1f, zhe.render3d.HouseColor.spanCoverage(1.8f to 3.2f, 2f to 3f), 1e-5f)
    approx("r3d.housecolor.cover.half", 0.5f, zhe.render3d.HouseColor.spanCoverage(0f to 2.5f, 2f to 3f), 1e-5f)
    approx("r3d.housecolor.cover.none", 0f, zhe.render3d.HouseColor.spanCoverage(4f to 5f, 2f to 3f), 1e-5f)
}

/**
 * Synthetic W3D: HIERARCHY (root + child pivot at x=+10) + one MESH
 * (a 4-vertex, 2-triangle quad with normals, one texture, stage texcoords)
 * + HLOD linking the mesh to the child pivot. Extraction must decode the
 * geometry AND place the quad at x+10.
 */
private fun syntheticW3d(): ByteArray {
    fun chunk(type: Int, payload: ByteArray, container: Boolean): ByteArray {
        val size = payload.size.toLong() or (if (container) 0x8000_0000L else 0L)
        return ByteBuilder().u32le(type.toLong()).u32le(size).raw(payload).build()
    }
    fun name16(s: String): ByteArray {
        val b = ByteArray(16)
        s.toByteArray(Charsets.US_ASCII).copyInto(b)
        return b
    }

    // Mesh header3 (116 bytes), same layout as Fixtures.meshHeader3Payload.
    val header = ByteBuilder()
        .u32le(0x00040002L) // Version
        .u32le(0L) // Attributes
        .raw(name16("QUAD"))
        .raw(name16("TESTBOX"))
        .u32le(2) // NumTris
        .u32le(4) // NumVertices
        .u32le(1) // NumMaterials
        .u32le(0) // NumDamageStages
        .u32le(0) // SortLevel
        .u32le(0) // PrelitVersion
        .u32le(0) // FutureCounts
        .u32le(3) // VertexChannels
        .u32le(1) // FaceChannels
        .f32(0f).f32(0f).f32(0f) // Min
        .f32(1f).f32(1f).f32(0f) // Max
        .f32(0.5f).f32(0.5f).f32(0f) // SphCenter
        .f32(0.75f) // SphRadius
        .build()

    val verts = ByteBuilder()
        .f32(0f).f32(0f).f32(0f).f32(1f).f32(0f).f32(0f)
        .f32(1f).f32(1f).f32(0f).f32(0f).f32(1f).f32(0f).build()
    val norms = ByteBuilder()
        .f32(0f).f32(0f).f32(1f).f32(0f).f32(0f).f32(1f)
        .f32(0f).f32(0f).f32(1f).f32(0f).f32(0f).f32(1f).build()
    val tris = ByteBuilder()
        .u32le(0).u32le(1).u32le(2).zeros(20)
        .u32le(0).u32le(2).u32le(3).zeros(20).build()
    val textureName = chunk(0x32, ByteBuilder().cString("TESTTEX.DDS").build(), container = false)
    val texture = chunk(0x31, textureName, container = true)
    val textures = chunk(0x30, texture, container = true)
    val texIds = chunk(0x49, ByteBuilder().u32le(0).build(), container = false)
    val texcoords = chunk(
        0x4A,
        ByteBuilder().f32(0f).f32(0f).f32(1f).f32(0f).f32(1f).f32(1f).f32(0f).f32(1f).build(),
        container = false
    )
    val stage = chunk(0x48, texIds + texcoords, container = true)
    val matPass = chunk(0x38, stage, container = true)
    val mesh = chunk(
        0x00,
        chunk(0x1F, header, container = false) +
            chunk(0x02, verts, container = false) +
            chunk(0x03, norms, container = false) +
            chunk(0x20, tris, container = false) +
            textures + matPass,
        container = true
    )

    // Hierarchy: 2 pivots; pivot 1 ("MOVER") child of 0, translated +10 on X.
    val hierHeader = ByteBuilder().u32le(0x100).raw(name16("TESTBOX")).u32le(2)
        .f32(0f).f32(0f).f32(0f).build()
    fun pivot(name: String, parent: Long, tx: Float): ByteArray = ByteBuilder()
        .raw(name16(name)).u32le(parent)
        .f32(tx).f32(0f).f32(0f) // translation
        .f32(0f).f32(0f).f32(0f) // euler
        .f32(0f).f32(0f).f32(0f).f32(1f) // quaternion (x,y,z,w) identity
        .build()
    val pivots = pivot("ROOT", 0xFFFF_FFFFL, 0f) + pivot("MOVER", 0, 10f)
    val hierarchy = chunk(
        0x100,
        chunk(0x101, hierHeader, container = false) + chunk(0x102, pivots, container = false),
        container = true
    )

    // HLOD: one sub-object linking "TESTBOX.QUAD" to pivot 1.
    val hlodHeader = ByteBuilder().u32le(0x100).u32le(1).raw(name16("TESTBOX")).raw(name16("TESTBOX")).build()
    val subHeader = ByteBuilder().u32le(1).u32le(1).build()
    val subName = ByteArray(32)
    "TESTBOX.QUAD".toByteArray(Charsets.US_ASCII).copyInto(subName)
    val subObject = chunk(0x704, ByteBuilder().u32le(1).raw(subName).build(), container = false)
    val lodArray = chunk(
        0x702,
        chunk(0x703, subHeader, container = false) + subObject,
        container = true
    )
    val hlod = chunk(0x700, chunk(0x701, hlodHeader, container = false) + lodArray, container = true)

    return hierarchy + mesh + hlod
}

private fun testRender3dExtractionFixture() {
    val model = W3dGeometryExtractor.extract("TESTBOX.W3D", syntheticW3d())
    Check.eq("r3d.fix.meshes", 1, model.meshes.size)
    Check.eq("r3d.fix.pivots", 2, model.pivots.size)
    Check.isTrue("r3d.fix.hasHlod", model.hasHlod)
    val mesh = model.meshes[0]
    Check.eq("r3d.fix.fullName", "TESTBOX.QUAD", mesh.fullName)
    Check.eq("r3d.fix.verts", 4, mesh.vertexCount)
    Check.eq("r3d.fix.tris", 2, mesh.triCount)
    Check.eq("r3d.fix.textureName", "TESTTEX.DDS", mesh.textureNames.singleOrNull())
    Check.eq("r3d.fix.singleTex", 0, mesh.singleTextureIndex)
    Check.isTrue("r3d.fix.complete", mesh.isComplete)
    Check.isTrue("r3d.fix.indices", mesh.indicesInRange)
    Check.eq("r3d.fix.uvRange", 1f, mesh.uvInRangeFraction)
    Check.eq("r3d.fix.link", 1, model.pivotOfMesh["TESTBOX.QUAD"])
    // Bind pose: the quad's vertex 1 sits at local (1,0,0) -> placed (11,0,0).
    val placed = model.placedMeshes().single()
    Check.eq("r3d.fix.placedPivot", 1, placed.pivotIndex)
    approx("r3d.fix.placed.x", 11f, placed.positions[3], 0.001f)
    approx("r3d.fix.placed.y", 0f, placed.positions[4], 0.001f)
    // Normals survive placement unchanged under a pure translation.
    approx("r3d.fix.placed.nz", 1f, placed.normals!![2], 0.001f)
}

private fun testRender3dRealModel() {
    // The JVM's user.home is the passwd home (/root in this sandbox);
    // the workspace hangs off $HOME, so try both.
    val candidates = listOfNotNull(
        System.getenv("HOME"),
        System.getProperty("user.home")
    ).map { File(it, "workspace/user/files/W3DZH.big") }
    val w3dFile = candidates.firstOrNull { it.isFile }
    if (w3dFile == null) {
        println("  (r3d real-model checks skipped: W3DZH.big not present under any candidate home)")
        return
    }
    val archive = BigArchive.parse(w3dFile.readBytes())
    val bytes = archive.extract("Art\\W3D\\avcrusader.W3D")
    Check.isTrue("r3d.real.entryExists", bytes != null)
    val model = W3dGeometryExtractor.extract("avcrusader.W3D", bytes!!)
    Check.isTrue("r3d.real.meshes>=10 (was ${model.meshes.size})", model.meshes.size >= 10)
    Check.isTrue("r3d.real.pivots>=10 (was ${model.pivots.size})", model.pivots.size >= 10)
    Check.isTrue("r3d.real.allIndicesInRange", model.meshes.all { it.indicesInRange })
    Check.isTrue("r3d.real.allComplete", model.meshes.all { it.isComplete })
    val uvFrac = model.meshes.map { it.uvInRangeFraction }.average().toFloat()
    // Measured on the real file: 0.941 — most UVs live in [0,1]; the rest
    // address repeat-wrapped regions (the rasterizer currently clamps).
    Check.isTrue("r3d.real.uvInRange>=0.90 (was $uvFrac)", uvFrac >= 0.90f)
    // Load-bearing house meshes (second review): HOUSECOLOR03 is the
    // Crusader barrel's mid-tube segment — BARREL01 has a measured
    // 2.01-unit coverage gap it exactly plugs — while HOUSECOLOR01/02
    // are overlays over complete surfaces and must NOT count.
    val hc = { n: String -> model.meshes.first { it.fullName == n } }
    Check.isTrue(
        "r3d.real.house.hc03LoadBearing",
        zhe.render3d.HouseColor.isLoadBearing(model, hc("AVCRUSADER.HOUSECOLOR03"))
    )
    Check.isTrue(
        "r3d.real.house.hc01NotLoadBearing",
        !zhe.render3d.HouseColor.isLoadBearing(model, hc("AVCRUSADER.HOUSECOLOR01"))
    )
    Check.isTrue(
        "r3d.real.house.hc02NotLoadBearing",
        !zhe.render3d.HouseColor.isLoadBearing(model, hc("AVCRUSADER.HOUSECOLOR02"))
    )
    // Bind-pose coherence: the assembled tank is longer than it is tall.
    val (min, max) = model.placedBounds()
    val dx = max.x - min.x; val dy = max.y - min.y; val dz = max.z - min.z
    Check.isTrue(
        "r3d.real.tankProportions (dx=$dx dy=$dy dz=$dz)",
        max(dx, dy) > dz && min.z > -0.6f && dz > 1f
    )
}

private fun max(a: Float, b: Float): Float = if (a > b) a else b
