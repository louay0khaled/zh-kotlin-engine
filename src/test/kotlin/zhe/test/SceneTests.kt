package zhe.test

import zhe.big.BigArchive
import zhe.map.ZhMap
import zhe.render3d.Mat4
import zhe.render3d.RenderTexture
import zhe.render3d.SceneBuilder
import zhe.render3d.TemplateModels
import zhe.render3d.TerrainHeightfield
import zhe.render3d.TextureLibrary
import zhe.w3d.Vec3
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Stage 4 slice 7 tests: terrain heightfield invariants (lattice dims,
 * vertex heights == heightmap samples, ground sampling agrees with the
 * mesh's own triangles), placement rotation math, the template->model
 * INI chain (NONE condition state, reskin inheritance, tree draw), and
 * a guarded end-to-end placement over the real Tournament Tundra data
 * (exactly one placeable object: the TechOilDerrick). Registered in
 * runAllTests.
 */
fun testScene() {
    testSceneHeightfield()
    testSceneRotation()
    testSceneTemplateChain()
    testSceneRealTundra()
}

private fun approxS(name: String, expected: Float, actual: Float, eps: Float = 0.01f) {
    Check.isTrue("$name (expected ~$expected, was $actual)", abs(expected - actual) <= eps)
}

/** 5x4 lattice, border 1; sample(x, y) = x + 10y so every height is distinct. */
private fun rampField(): TerrainHeightfield {
    val w = 5; val h = 4
    val samples = ByteArray(w * h) { i -> ((i % w) + 10 * (i / w)).toByte() }
    return TerrainHeightfield(w, h, 1, samples)
}

private fun testSceneHeightfield() {
    val f = rampField()
    Check.eq("scene.hf.width", 5, f.width)
    Check.eq("scene.hf.height", 4, f.height)
    Check.eq("scene.hf.vertexCount", 20, f.vertexCount)
    Check.eq("scene.hf.triangleCount", (5 - 1) * (4 - 1) * 2, f.triangleCount)

    // Vertex positions/heights equal the samples at probe cells.
    for ((x, y) in listOf(0 to 0, 2 to 1, 4 to 3, 1 to 2)) {
        val v = f.vertex(x, y)
        approxS("scene.hf.vertex($x,$y).x", x * 10f, v.x, 0.001f)
        approxS("scene.hf.vertex($x,$y).y", y * 10f, v.y, 0.001f)
        approxS("scene.hf.vertex($x,$y).z", (x + 10 * y).toFloat(), v.z, 0.001f)
        approxS("scene.hf.heightAtVertex($x,$y)", (x + 10 * y).toFloat(), f.heightAtWorld(x * 10f, y * 10f), 0.001f)
    }

    // Ground sampling == the mesh's own triangles (documented diagonal
    // SW-NE; expectations hand-computed barycentrically):
    // cell (0,0) center lies ON the diagonal: (hSW + hNE) / 2 = (0 + 11) / 2.
    approxS("scene.hf.diagCenter", 5.5f, f.heightAtWorld(5f, 5f))
    // cell (1,1), local (0.25, 0.75) -> tri (SW, NW, NE):
    // 0.25*11 + 0.5*21 + 0.25*22 = 18.75.
    approxS("scene.hf.barycentric", 18.75f, f.heightAtWorld(12.5f, 17.5f))

    // Flat field: normals straight up; mesh builds the full triangle count.
    val flat = TerrainHeightfield(3, 3, 0, ByteArray(9) { 7 })
    val n = flat.vertexNormal(1, 1)
    approxS("scene.hf.flatNormal.x", 0f, n.x, 0.001f)
    approxS("scene.hf.flatNormal.y", 0f, n.y, 0.001f)
    approxS("scene.hf.flatNormal.z", 1f, n.z, 0.001f)
    val atlas = RenderTexture(1, 1, intArrayOf(0xFF808080.toInt()))
    Check.eq("scene.hf.flatTris", flat.triangleCount, flat.buildTriangles(atlas).size)
    Check.eq("scene.hf.rampTris", f.triangleCount, f.buildTriangles(atlas).size)
}

private fun testSceneRotation() {
    // The derrick's real Tundra angle is -45 degrees: +X must map to
    // (cos, sin) = (0.70711, -0.70711) in the ground plane.
    val rz = Mat4.rotationZ((-PI / 4).toFloat())
    val p = rz.transformPoint(Vec3(1f, 0f, 0f))
    approxS("scene.rot.neg45.x", 0.70711f, p.x, 0.0001f)
    approxS("scene.rot.neg45.y", -0.70711f, p.y, 0.0001f)
    approxS("scene.rot.neg45.z", 0f, p.z, 0.0001f)
    val q = Mat4.rotationZ((PI / 2).toFloat()).transformPoint(Vec3(1f, 0f, 0f))
    approxS("scene.rot.pos90.x", 0f, q.x, 0.0001f)
    approxS("scene.rot.pos90.y", 1f, q.y, 0.0001f)
    // Rotation preserves length.
    val r = Mat4.rotationZ(0.37f).transformPoint(Vec3(3f, 4f, 0f))
    approxS("scene.rot.length", 5f, sqrt(r.x * r.x + r.y * r.y), 0.001f)
}

private fun testSceneTemplateChain() {
    val dir = Files.createTempDirectory("scene-ini-test").toFile()
    try {
        File(dir, "Data_INI_Object_Test.ini").writeText(
            """
            Object TestTurret
              Draw = W3DModelDraw ModuleTag_01
                DefaultConditionState
                  Model = None
                End
                ConditionState = NONE
                  Model = ZBRealModel
                End
              End
            End
            ObjectReskin TestTurretGold TestTurret
            End
            ObjectReskin TestTurretRed TestTurret
              Draw = W3DModelDraw ModuleTag_01
                DefaultConditionState
                  Model = ZBRedModel
                End
              End
            End
            Object TestTree
              Draw = W3DTreeDraw ModuleTag_01
                ModelName = PTTestTree
                TextureName = PTTestTree.tga
              End
            End
            """.trimIndent()
        )
        val models = TemplateModels.load(dir)
        val turret = models.baseModelOf("TestTurret")
        Check.isTrue("scene.chain.noneState.found", turret != null)
        Check.eq("scene.chain.noneState.model", "ZBRealModel", turret?.modelName)
        Check.isTrue(
            "scene.chain.noneState.via (was ${turret?.via})",
            turret?.via?.contains("ConditionState(NONE).Model") == true
        )
        // Reskin without its own Draw inherits the base template's model.
        Check.eq("scene.chain.reskinInherit", "ZBRealModel", models.baseModelOf("TestTurretGold")?.modelName)
        // Reskin with its own Draw wins.
        Check.eq("scene.chain.reskinOwn", "ZBRedModel", models.baseModelOf("TestTurretRed")?.modelName)
        // Tree draw: ModelName + texture override.
        val tree = models.baseModelOf("TestTree")
        Check.eq("scene.chain.treeModel", "PTTestTree", tree?.modelName)
        Check.eq("scene.chain.treeTexture", "PTTestTree.tga", tree?.treeTextureName)
        Check.eq("scene.chain.family", "Object", models.familyOf("TestTurret"))
        Check.isTrue("scene.chain.unknownIsNull", models.baseModelOf("NoSuchTemplate") == null)
    } finally {
        dir.deleteRecursively()
    }
}

/**
 * Guarded end-to-end check on the real Tournament Tundra: the census
 * found exactly ONE object in the whole map whose model file ships in
 * W3DZH.big (TechOilDerrick -> ZBODerrick); everything else skips by
 * cause. Runs only when the retail archives + INI extract are present.
 */
private fun testSceneRealTundra() {
    val home = System.getenv("HOME") ?: return
    val mapsFile = File(home, "workspace/user/files/MapsZH_2_7444.big")
    val w3dFile = File(home, "workspace/user/files/W3DZH.big")
    val texFile = File("data/TexturesZH.big")
    val extractDir = File("out/extract")
    if (!mapsFile.exists() || !w3dFile.exists() || !texFile.exists() || !extractDir.exists()) return

    val mapsArc = BigArchive.parse(mapsFile.readBytes())
    val entry = mapsArc.entries.first {
        it.name.substringAfterLast('\\').substringAfterLast('/')
            .equals("Tournament Tundra.map", ignoreCase = true)
    }
    val map = ZhMap.parse(mapsArc.extract(entry))
    val hm = map.heightMap!!
    val hf = TerrainHeightfield.fromHeightMap(hm)
    Check.eq("scene.real.hfWidth", hm.width, hf.width)
    Check.eq("scene.real.hfHeight", hm.height, hf.height)
    // Vertex heights equal the raw samples at probe cells.
    for ((x, y) in listOf(0 to 0, 200 to 200, hm.width - 1 to hm.height - 1)) {
        approxS(
            "scene.real.sample($x,$y)",
            (hm.samples[y * hm.width + x].toInt() and 0xFF).toFloat(),
            hf.vertex(x, y).z, 0.001f
        )
    }
    Check.eq("scene.real.terrainTris", (hm.width - 1) * (hm.height - 1) * 2, hf.triangleCount)

    val models = TemplateModels.load(extractDir)
    val w3dArc = BigArchive.parse(w3dFile.readBytes())
    val libraries = listOf(TextureLibrary(BigArchive.parse(texFile.readBytes())))
    val atlas = RenderTexture(1, 1, intArrayOf(0xFF808080.toInt()))
    val result = SceneBuilder.build(map, hf, hf.buildTriangles(atlas), models, w3dArc, libraries)

    Check.eq("scene.real.placedCount", 1, result.placed.size)
    val p = result.placed.singleOrNull() ?: return
    Check.eq("scene.real.template", "TechOilDerrick", p.templateName)
    Check.eq("scene.real.model", "ZBODerrick", p.modelName)
    // Playable-space (1347.81, 1352.66) + border 70 * 10 world units.
    approxS("scene.real.posX", 1347.81f + hm.borderSize * 10f, p.worldPos.x, 0.5f)
    approxS("scene.real.posY", 1352.66f + hm.borderSize * 10f, p.worldPos.y, 0.5f)
    approxS("scene.real.angle", -0.7853982f, p.angleRad, 0.001f)
    // Grounded: the placement height IS the heightfield sample there.
    approxS("scene.real.grounded", hf.heightAtWorld(p.worldPos.x, p.worldPos.y), p.worldPos.z, 0.01f)
    // The skip accounting covers every other non-waypoint object.
    val nonWaypoint = map.objects.count { !it.isWaypoint }
    Check.eq("scene.real.accounting", nonWaypoint, result.placed.size + result.skipCauses.values.sum())
    Check.isTrue(
        "scene.real.skipsCaused",
        result.skipCauses.keys.all { it in setOf(
            SceneBuilder.SKIP_MODEL_ABSENT, SceneBuilder.SKIP_ROAD, SceneBuilder.SKIP_NO_MODEL,
            SceneBuilder.SKIP_NO_TEMPLATE, SceneBuilder.SKIP_EXTRACTION_INCOMPLETE, SceneBuilder.SKIP_EXTRACTION_FAILED
        ) }
    )
}
