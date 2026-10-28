package zhe.test

import zhe.big.BigArchive
import zhe.fx.FxListDb
import zhe.fx.FxWorld
import zhe.fx.ParticleRenderKind
import zhe.fx.ParticleSystemDb
import zhe.fx.StreakGeometry
import zhe.fx.ParticleEmitter
import zhe.ini.IniParser
import zhe.render3d.InstanceBatchPlanner
import zhe.render3d.Mat4
import zhe.render3d.OneShotClipPlayer
import zhe.render3d.Quat
import zhe.render3d.Skinner
import zhe.render3d.TemplateConditionStates
import zhe.render3d.TreadTracks
import zhe.render3d.UnitPose
import zhe.render3d.UnitPoseComposer
import zhe.render3d.UnitRig
import zhe.render3d.W3dAnimChannel
import zhe.render3d.W3dAnimation
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dMeshGeometry
import zhe.render3d.W3dModel
import zhe.render3d.W3dPivot
import zhe.render3d.buildModelRenderData
import zhe.w3d.Vec3
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Stage 4 slice 28 (Track A) tests — tread-scroll identity through
 * geometry building + the packed instance channel, one-shot clip
 * playback, rigid CPU skinning (influences + fixups + skeleton
 * join), and the STREAK / VOLUME / DRAWABLE render kinds. Real-data
 * sections are guarded like the other real-asset tests. Registered
 * in runAllTests.
 */
fun testFx2() {
    testTreadIdentity()
    testTreadPacking()
    testInfluenceDecode()
    testSkinningSynthetic()
    testOneShotPlayer()
    testOneShotRig()
    testFxRenderKinds()
    testIdleAnimationParsing()
    testFx2RealModels()
    testSkinningRealRanger()
}

private fun approx28(name: String, expected: Float, actual: Float, eps: Float = 0.01f) {
    Check.isTrue("$name (expected ~$expected, was $actual)", abs(expected - actual) <= eps)
}

// ------------------------------------------------------------------ treads

private fun treadMesh(name: String, texNames: List<String>, triTexIds: IntArray): W3dMeshGeometry =
    W3dMeshGeometry(
        meshName = name,
        containerName = "TANK",
        positions = floatArrayOf(
            0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f,
            2f, 0f, 0f, 3f, 0f, 0f, 2f, 1f, 0f
        ),
        normals = null,
        texcoords = FloatArray(12) { 0.5f },
        triangleTextureIds = triTexIds,
        singleTextureIndex = -1,
        triangles = intArrayOf(0, 1, 2, 3, 4, 5),
        textureNames = texNames,
        hasInfluences = false,
        headerNumTris = 2,
        headerNumVertices = 6
    )

private fun testTreadIdentity() {
    // One mesh, two faces: face 0 samples the dedicated tread
    // texture, face 1 the vehicle atlas — identity is per-triangle.
    val mesh = treadMesh("TREADSL01", listOf("NVTREADS.TGA", "AVCRUSADER.TGA"), intArrayOf(0, 1))
    Check.isTrue("fx2.tread.texName", TreadTracks.isTreadTexture("NVTREADS.TGA"))
    Check.isTrue("fx2.tread.texPath", TreadTracks.isTreadTexture("Art\\Textures\\UVTreads.tga"))
    Check.isTrue("fx2.tread.texAtlasNot", !TreadTracks.isTreadTexture("AVCRUSADER.TGA"))
    Check.isTrue("fx2.tread.tri0", TreadTracks.isTreadTriangle(mesh, 0))
    Check.isTrue("fx2.tread.tri1Not", !TreadTracks.isTreadTriangle(mesh, 1))
    // The rejected signal: a TREADS-named mesh whose faces sample
    // the whole vehicle atlas is NOT a scrolling belt (Crusader).
    val atlasMesh = treadMesh("TREADS01", listOf("AVCRUSADER.TGA"), intArrayOf(0, 0))
    Check.isTrue("fx2.tread.atlasNameNot", !TreadTracks.isTreadTriangle(atlasMesh, 0))

    val model = W3dModel(
        sourceName = "TANK", meshes = listOf(mesh), pivots = emptyList(),
        hierarchyName = null, pivotOfMesh = emptyMap(), skinMeshes = emptySet(),
        hasHlod = false, hasHModel = false,
        animationChunks = 0, compressedAnimationChunks = 0, morphAnimationChunks = 0, animationChannels = 0
    )
    val data = buildModelRenderData(model, emptyList(), null)
    Check.eq("fx2.tread.count", 1, data.treadTriCount)
    Check.eq("fx2.tread.flags", listOf(true, false), data.trisModelSpace.map { it.tread })
    // transformTris (the world-placement path) preserves the flag.
    val moved = zhe.render3d.transformTris(data.trisModelSpace, Mat4.translation(Vec3(5f, 0f, 0f)))
    Check.eq("fx2.tread.flagsSurviveTransform", listOf(true, false), moved.map { it.tread })
}

private fun testTreadPacking() {
    val plan = InstanceBatchPlanner.plan(
        listOf(UnitPose("TankA", Vec3(0f, 0f, 0f), 0f, treadScrollUv = 0.37f))
    )
    val packed = InstanceBatchPlanner.packInstances(plan[0])
    Check.eq("fx2.pack.floats", 20, InstanceBatchPlanner.INSTANCE_FLOATS)
    approx28("fx2.pack.treadOffset", 0.37f, packed[InstanceBatchPlanner.TREAD_OFFSET], 0.0001f)
    // A pose without scroll packs an exact zero (no stale channel).
    val plan0 = InstanceBatchPlanner.plan(listOf(UnitPose("TankA", Vec3(0f, 0f, 0f), 0f)))
    approx28("fx2.pack.treadZero", 0f, InstanceBatchPlanner.packInstances(plan0[0])[InstanceBatchPlanner.TREAD_OFFSET], 0.0001f)
}

// ------------------------------------------------------------------ influences decode

private fun chunk28(type: Int, payload: ByteArray, container: Boolean): ByteArray {
    val sizeField = payload.size.toLong() or (if (container) 0x8000_0000L else 0L)
    return ByteBuilder().u32le(type.toLong()).u32le(sizeField).raw(payload).build()
}

private fun skinMeshFile(influenceRecords: List<Int>): ByteArray {
    val header3 = ByteBuilder()
        .u32le(0x00040002).u32le(2)
        .fixedName("SKINMESH", 16).fixedName("SKNBOX", 16)
        .u32le(1) // numTris
        .u32le(3) // numVertices
        .u32le(1).u32le(0).u32le(0).u32le(0).u32le(0).u32le(3).u32le(1)
        .f32(-1f).f32(-1f).f32(0f).f32(1f).f32(1f).f32(2f)
        .f32(0f).f32(0f).f32(1f).f32(1.5f)
        .build()
    val vertices = ByteBuilder()
        .f32(0f).f32(0f).f32(0f).f32(1f).f32(0f).f32(0f).f32(0f).f32(1f).f32(0f)
        .build()
    val triangles = ByteBuilder()
        .u32le(0).u32le(1).u32le(2).u32le(0).f32(0f).f32(0f).f32(1f).f32(0f)
        .build()
    val inf = ByteBuilder()
    for (bone in influenceRecords) {
        inf.u16le(bone).u16le(0).u16le(0).u16le(0)
    }
    val meshPayload = ByteBuilder()
        .raw(chunk28(0x1F, header3, false))
        .raw(chunk28(0x02, vertices, false))
        .raw(chunk28(0x20, triangles, false))
        .raw(chunk28(0x0E, inf.build(), false))
        .build()
    return chunk28(0x00, meshPayload, true)
}

private fun testInfluenceDecode() {
    val model = W3dGeometryExtractor.extract("SKNBOX.W3D", skinMeshFile(listOf(5, 7, 5)))
    val mesh = model.meshes.single()
    Check.isTrue("fx2.inf.has", mesh.hasInfluences)
    Check.eq("fx2.inf.bones", listOf(5, 7, 5), mesh.influences?.map { it.boneIndex })
    Check.eq("fx2.inf.secondZero", listOf(0, 0, 0), mesh.influences?.map { it.secondBoneIndex })
    // A chunk that does not hold exactly one record per vertex is
    // not guessed at: the mesh decodes with no influences.
    val broken = W3dGeometryExtractor.extract("SKNBOX.W3D", skinMeshFile(listOf(5, 7)))
    Check.eq("fx2.inf.brokenNull", null, broken.meshes.single().influences)
    Check.isTrue("fx2.inf.brokenStillFlagged", broken.meshes.single().hasInfluences)
}

// ------------------------------------------------------------------ skinning (synthetic)

private fun skinFixture(): W3dModel {
    // ROOT(0) -> BONE(1) at +10 X. Vertices are stored BONE-LOCAL
    // (the retail convention): vertex 0 is stored at (1,0,0) in
    // BONE's frame (assembles to (11,0,0)); vertex 1 is stored at
    // (1,2,3) in ROOT's frame; vertex 2 at BONE's origin.
    // Fixups are the identity correction, as in retail files.
    val pivots = listOf(
        W3dPivot("ROOT", -1, Vec3(0f, 0f, 0f), Vec3(0f, 0f, 0f), Quat.IDENTITY),
        W3dPivot("BONE", 0, Vec3(10f, 0f, 0f), Vec3(0f, 0f, 0f), Quat.IDENTITY)
    )
    val mesh = W3dMeshGeometry(
        meshName = "SKIN", containerName = "MAN",
        positions = floatArrayOf(1f, 0f, 0f, 1f, 2f, 3f, 0f, 0f, 0f),
        normals = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f),
        texcoords = FloatArray(6) { 0f },
        triangleTextureIds = null, singleTextureIndex = -1,
        triangles = intArrayOf(0, 1, 2),
        textureNames = emptyList(), hasInfluences = true,
        headerNumTris = 1, headerNumVertices = 3,
        influences = listOf(
            zhe.render3d.VertexInfluence(1, 0),
            zhe.render3d.VertexInfluence(0, 0),
            zhe.render3d.VertexInfluence(1, 0)
        )
    )
    val fixups = listOf(Mat4.identity(), Mat4.identity())
    return W3dModel(
        "MAN", listOf(mesh), pivots, "MAN", emptyMap(), setOf("MAN.SKIN"),
        fixups, false, true, 0, 0, 0, 0
    )
}

private fun testSkinningSynthetic() {
    val model = skinFixture()
    Check.isTrue("fx2.skin.hasSkinned", Skinner.hasSkinnedMeshes(model))
    // Bind pose ASSEMBLES the bone-local vertices into model
    // space: vertex 0 lands at (11,0,0), vertex 2 at the bone
    // origin (10,0,0), the root vertex stays at (1,2,3).
    val emptyAnim = W3dAnimation("IDLE", "MAN", 0, 30, 30, emptyList(), emptyList(), false)
    val bindPlaced = Skinner.placedMeshesSkinned(model, emptyAnim, 0f)
    approx28("fx2.skin.bindAssembledX", 11f, bindPlaced[0].positions[0], 1e-4f)
    approx28("fx2.skin.bindRootY", 2f, bindPlaced[0].positions[4], 1e-4f)
    approx28("fx2.skin.bindBoneOriginX", 10f, bindPlaced[0].positions[6], 1e-4f)
    // Rotate the bone +90 degrees about Z (one quaternion channel
    // keyed at frame 0): the bone-local vertex (1,0,0) lands at
    // (10,1,0); the root vertex does not move.
    val half = (Math.PI / 4).toFloat()
    val chan = W3dAnimChannel(
        pivot = 1, type = 6, vecLen = 4, firstFrame = 0, lastFrame = 0,
        keyFrames = intArrayOf(0),
        values = floatArrayOf(0f, 0f, kotlin.math.sin(half), kotlin.math.cos(half))
    )
    val anim = W3dAnimation("WAVE", "MAN", 0, 30, 30, listOf(chan), emptyList(), false)
    val posed = Skinner.placedMeshesSkinned(model, anim, 0f)
    approx28("fx2.skin.boneVertexX", 10f, posed[0].positions[0], 1e-4f)
    approx28("fx2.skin.boneVertexY", 1f, posed[0].positions[1], 1e-4f)
    approx28("fx2.skin.rootVertexX", 1f, posed[0].positions[3], 1e-4f)
    approx28("fx2.skin.rootVertexY", 2f, posed[0].positions[4], 1e-4f)
    // withSkeleton joins a mesh-only model with a pivot-only one.
    val meshOnly = W3dModel(
        "MAN_SKN", model.meshes, emptyList(), null, emptyMap(), setOf("MAN.SKIN"),
        null, false, true, 0, 0, 0, 0
    )
    val skelOnly = W3dModel(
        "MAN_SKL", emptyList(), model.pivots, "MAN", emptyMap(), emptySet(),
        model.pivotFixups, true, false, 0, 0, 0, 0
    )
    val joined = Skinner.withSkeleton(meshOnly, skelOnly)
    Check.eq("fx2.skin.joinPivots", 2, joined.pivots.size)
    Check.isTrue("fx2.skin.joinFixups", joined.pivotFixups != null)
    val joinedPosed = Skinner.placedMeshesSkinned(joined, anim, 0f)
    approx28("fx2.skin.joinPosedX", 10f, joinedPosed[0].positions[0], 1e-4f)
}

// ------------------------------------------------------------------ one-shot clips

private fun oneShotAnim(name: String, frames: Int): W3dAnimation =
    W3dAnimation(name, "HIER", 0, frames, 30, emptyList(), emptyList(), false)

private fun testOneShotPlayer() {
    val clip = oneShotAnim("DEPLOY", 30)
    val player = OneShotClipPlayer()
    Check.eq("fx2.once.idleFrame", null, player.frameAt(100.0))
    player.trigger(clip, "ONCE", 100.0)
    approx28("fx2.once.start", 0f, player.frameAt(100.0) ?: -1f, 1e-4f)
    approx28("fx2.once.mid", 15f, player.frameAt(100.5) ?: -1f, 1e-4f)
    Check.isTrue("fx2.once.activeMid", player.isActive(100.5))
    // At exactly one second (30 frames at 30 fps) the shot is over
    // and the player hands control back (frame null, clip cleared).
    Check.eq("fx2.once.finishedFrame", null, player.frameAt(101.0))
    Check.eq("fx2.once.finishedClip", null, player.activeClip)
    Check.isTrue("fx2.once.inactiveAfter", !player.isActive(101.0))
    // ONCE_BACKWARDS plays the range in reverse, once.
    val back = OneShotClipPlayer()
    back.trigger(clip, "ONCE_BACKWARDS", 0.0)
    approx28("fx2.once.backStart", 29f, back.frameAt(0.0) ?: -1f, 1e-4f)
    approx28("fx2.once.backMid", 14f, back.frameAt(0.5) ?: -1f, 1e-4f)
    Check.eq("fx2.once.backFinished", null, back.frameAt(1.0))
    // restart = false: a second, different trigger does not
    // interrupt the playing shot; the same clip may restart.
    val hold = OneShotClipPlayer()
    val other = oneShotAnim("OTHER", 30)
    hold.trigger(clip, "ONCE", 0.0)
    hold.trigger(other, "ONCE", 0.2, restart = false)
    Check.eq("fx2.once.noInterrupt", "DEPLOY", hold.activeClip?.name)
}

private fun testOneShotRig() {
    // A non-cycle clip: a translation channel sliding pivot 1 from
    // 0 to +5 over 10 frames (end pose far from start = one-shot).
    val slide = W3dAnimChannel(
        pivot = 1, type = 0, vecLen = 1, firstFrame = 0, lastFrame = 10,
        keyFrames = IntArray(11) { it },
        values = FloatArray(11) { it * 0.5f }
    )
    val clip = W3dAnimation("DEPLOY", "GUN", 0, 11, 30, listOf(slide), emptyList(), false)
    val pivots = listOf(
        W3dPivot("ROOT", -1, Vec3(0f, 0f, 0f), Vec3(0f, 0f, 0f), Quat.IDENTITY),
        W3dPivot("ARM", 0, Vec3(0f, 0f, 1f), Vec3(0f, 0f, 0f), Quat.IDENTITY)
    )
    val mesh = W3dMeshGeometry(
        meshName = "ARM", containerName = "GUN",
        positions = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f),
        normals = null, texcoords = FloatArray(6),
        triangleTextureIds = null, singleTextureIndex = -1,
        triangles = intArrayOf(0, 1, 2), textureNames = emptyList(),
        hasInfluences = false, headerNumTris = 1, headerNumVertices = 3
    )
    val model = W3dModel(
        "GUN", listOf(mesh), pivots, "GUN", mapOf("GUN.ARM" to 1), emptySet(),
        null, true, false, 1, 0, 0, 1
    )
    val rig = UnitRig.build(model, clip)
    Check.eq("fx2.rig.kind", zhe.render3d.ClipKind.UNTRIGGERED, rig.clipKind)
    Check.isTrue("fx2.rig.oneShotClip", rig.oneShotClip === clip)
    // Slice 28: the one-shot's pivots articulate (they pose when
    // the shot is triggered; identity deltas until then).
    Check.isTrue("fx2.rig.oneShotArticulates", rig.movingParts.any { it.pivotIndex == 1 })
    val posed = UnitPoseComposer.posedPivots(model, rig, 10f, 0f, 0f, 0f, clipLoop = false)
    val parts = UnitPoseComposer.partMatrices(model, rig, posed)
    val delta = parts[1]
    Check.isTrue("fx2.rig.oneShotDelta", delta != null)
    if (delta != null) approx28("fx2.rig.oneShotDeltaX", 5f, delta.m[3], 1e-4f)
}

// ------------------------------------------------------------------ FX render kinds

private val KINDS_INI = """
    ParticleSystem TestStreak
      Priority = WEAPON_TRAIL
      IsOneShot = No
      Shader = ALPHA
      Type = STREAK
      ParticleName = EXContrail.tga
      AngleZ = 0 0
      AngularRateZ = 0 0
      AngularDamping = 1 1
      VelocityDamping = 1 1
      Gravity = 0
      Lifetime = 20 20
      SystemLifetime = 0
      Size = 2 2
      StartSizeRate = 0 0
      SizeRate = 0 0
      SizeRateDamping = 1 1
      Alpha1 = 1 1 0
      Alpha2 = 0 0 20
      Color1 = R:200 G:200 B:200 0
      ColorScale = 1 1
      BurstDelay = 1 1
      BurstCount = 4 4
      InitialDelay = 0 0
      DriftVelocity = X:0 Y:0 Z:0
      VelocityType = ORTHO
      VelOrthoX = 1 1
      VelOrthoY = 0 0
      VelOrthoZ = 0 0
      VolumeType = POINT
    End

    ParticleSystem TestFlare
      Priority = WEAPON_EXPLOSION
      IsOneShot = Yes
      Shader = ADDITIVE
      Type = VOLUME_PARTICLE
      ParticleName = EXLnzFlar2.tga
      AngleZ = 0 0
      AngularRateZ = 0 0
      AngularDamping = 1 1
      VelocityDamping = 1 1
      Gravity = 0
      Lifetime = 50 50
      SystemLifetime = 0
      Size = 10 10
      StartSizeRate = 0 0
      SizeRate = 1 1
      SizeRateDamping = 1 1
      Alpha1 = 1 1 0
      Color1 = R:255 G:255 B:255 0
      ColorScale = 1 1
      BurstDelay = 1 1
      BurstCount = 2 2
      InitialDelay = 0 0
      DriftVelocity = X:0 Y:0 Z:0
      VelocityType = OUTWARD
      VelOutward = 0 0
      VolumeType = POINT
    End

    ParticleSystem TestShards
      Priority = DEBRIS_TRAIL
      IsOneShot = Yes
      Shader = ALPHA
      Type = DRAWABLE
      ParticleName = GlassShard01
      AngleZ = 0 0
      AngularRateZ = 0.5 0.5
      AngularDamping = 1 1
      VelocityDamping = 1 1
      Gravity = 0.25
      Lifetime = 10 10
      SystemLifetime = 0
      Size = 0 0
      StartSizeRate = 0 0
      SizeRate = 0 0
      SizeRateDamping = 1 1
      Alpha1 = 1 1 0
      Color1 = R:255 G:255 B:255 0
      ColorScale = 1 1
      BurstDelay = 1 1
      BurstCount = 3 3
      InitialDelay = 0 0
      DriftVelocity = X:0 Y:0 Z:0
      VelocityType = OUTWARD
      VelOutward = 2 2
      VolumeType = CYLINDER
      VolCylinderRadius = 1
      VolCylinderLength = 1
    End

    FXList FX_TestStreak
      ParticleSystem
        Name = TestStreak
      End
    End

    FXList FX_TestFlare
      ParticleSystem
        Name = TestFlare
      End
    End

    FXList FX_TestShards
      ParticleSystem
        Name = TestShards
      End
    End
""".trimIndent()

private fun testFxRenderKinds() {
    val doc = IniParser.parse(KINDS_INI.toByteArray())
    val psDb = ParticleSystemDb.fromDocuments(listOf(doc))
    val fxDb = FxListDb.fromDocuments(listOf(doc))
    Check.eq("fx2.kind.streak", ParticleRenderKind.STREAK, psDb.get("TestStreak")!!.renderKind)
    Check.eq("fx2.kind.volume", ParticleRenderKind.VOLUME, psDb.get("TestFlare")!!.renderKind)
    Check.eq("fx2.kind.drawable", ParticleRenderKind.DRAWABLE, psDb.get("TestShards")!!.renderKind)

    // STREAK: chain geometry in spawn order, widths = live sizes.
    val streakTemplate = psDb.get("TestStreak")!!
    val emitter = ParticleEmitter(streakTemplate, Vec3(0f, 0f, 0f), 9)
    repeat(3) { emitter.step() }
    val segs = StreakGeometry.segments(emitter)
    Check.eq("fx2.streak.count", emitter.particles.size - 1, segs.size)
    // The chain runs oldest -> newest (spawn order): with the
    // fixture's +X ortho velocity the older end sits further along
    // +X, so x never increases along a segment.
    Check.isTrue("fx2.streak.ordered", segs.all { it.x1 <= it.x0 })
    approx28("fx2.streak.width", 2f, segs.first().width0, 1e-4f)
    // A non-streak emitter yields no segments (kind gate).
    val flareTemplate = psDb.get("TestFlare")!!
    val flareEmitter = ParticleEmitter(flareTemplate, Vec3(0f, 0f, 0f), 9)
    repeat(3) { flareEmitter.step() }
    Check.isTrue("fx2.streak.kindGate", StreakGeometry.segments(flareEmitter).isEmpty())

    // VOLUME: still simulated as growing particles; the size grows
    // by the authored SizeRate (the render kind changes only the
    // quad construction, in the app layer).
    Check.isTrue("fx2.volume.grows", flareEmitter.particles.all { it.size > 10f })

    // DRAWABLE: firing spawns debris pieces, never an emitter, and
    // records the drawable hook with the model name.
    val world = FxWorld(psDb, fxDb, seed = 5)
    world.fire("FX_TestShards", Vec3(1f, 2f, 3f))
    Check.eq("fx2.drawable.noEmitter", 0, world.emitters.size)
    Check.eq("fx2.drawable.pieces", 3, world.debris.pieces.size)
    Check.eq("fx2.drawable.model", "GlassShard01", world.debris.pieces.first().modelName)
    Check.isTrue(
        "fx2.drawable.hook",
        world.hooks.any { it.kind == "drawable" && it.detail == "TestShards:GlassShard01" }
    )
    // Debris integrates: gravity pulls vz down, the tumble angle
    // advances, and the pieces die at the authored lifetime.
    val vz0 = world.debris.pieces.first().vz
    val ang0 = world.debris.pieces.first().angleRad
    repeat(3) { world.step() }
    val p = world.debris.pieces.first()
    Check.isTrue("fx2.drawable.gravity", p.vz < vz0)
    Check.isTrue("fx2.drawable.tumbles", p.angleRad > ang0)
    repeat(20) { world.step() }
    Check.isTrue("fx2.drawable.diesOut", world.debris.pieces.isEmpty())
}

// ------------------------------------------------------------------ idle animations

private fun testIdleAnimationParsing() {
    val ini = """
        Object IdleSoldier
          Draw = W3DModelDraw ModuleTag_01
            DefaultConditionState
              Model = SOLDIER_SKN
              IdleAnimation = SOLDIER_SKL.SOLDIER_STA 0 35
              IdleAnimation = SOLDIER_SKL.SOLDIER_IDA
              AnimationMode = ONCE
            End
            ConditionState = MOVING
              Animation = SOLDIER_SKL.SOLDIER_RUN
              AnimationMode = LOOP
            End
          End
        End
    """.trimIndent()
    val states = TemplateConditionStates.fromDocuments(listOf(IniParser.parse(ini.toByteArray())))
    val def = states.stateFor("IdleSoldier", emptySet())!!
    Check.eq("fx2.idle.count", 2, def.idleAnimations.size)
    Check.eq("fx2.idle.first", "SOLDIER_SKL.SOLDIER_STA", def.idleAnimations[0].animationName)
    Check.eq("fx2.idle.rangeStart", 0, def.idleAnimations[0].startFrame)
    Check.eq("fx2.idle.rangeEnd", 35, def.idleAnimations[0].endFrame)
    Check.eq("fx2.idle.secondNoRange", null, def.idleAnimations[1].startFrame)
    Check.eq("fx2.idle.moveAnim", "SOLDIER_SKL.SOLDIER_RUN",
        states.stateFor("IdleSoldier", setOf("MOVING"))?.animationName)
}

// ------------------------------------------------------------------ real data (guarded)

private fun loadMergedModel(fileName: String): W3dModel? {
    val home = System.getenv("HOME") ?: return null
    val candidates = listOf(
        File(home, "workspace/user/files/W3DZH.big"),
        File(home, "workspace/projects/zh-kotlin-engine/data/W3D.big")
    )
    for (f in candidates) {
        if (!f.exists()) continue
        val arc = try { BigArchive.parse(f.readBytes()) } catch (e: Exception) { continue }
        val entry = arc.entries.firstOrNull {
            it.name.substringAfterLast('\\').substringAfterLast('/').equals(fileName, ignoreCase = true)
        } ?: continue
        return try {
            W3dGeometryExtractor.extract(entry.name, arc.extract(entry))
        } catch (e: Exception) {
            null
        }
    }
    return null
}

private fun testFx2RealModels() {
    val extractDir = File("out/extract")
    if (extractDir.exists()) {
        val psDb = ParticleSystemDb.load(extractDir)
        Check.eq("fx2.real.kindDrawable", ParticleRenderKind.DRAWABLE, psDb.get("CarCrushGlassDebris")?.renderKind)
        Check.eq("fx2.real.drawableModel", "GlassShard01", psDb.get("CarCrushGlassDebris")?.particleTexture)
        Check.eq("fx2.real.kindStreak", ParticleRenderKind.STREAK, psDb.get("JetContrailThin")?.renderKind)
        Check.eq("fx2.real.kindVolume", ParticleRenderKind.VOLUME, psDb.get("BombTruckDefaultLenzFlare")?.renderKind)
        // The Ranger's authored idle cycle, frame range included.
        val states = TemplateConditionStates.load(extractDir)
        val ranger = states.stateFor("AmericaInfantryRanger", emptySet())
        Check.isTrue("fx2.real.rangerIdles(${ranger?.idleAnimations?.size})",
            (ranger?.idleAnimations?.size ?: 0) >= 3)
        Check.isTrue(
            "fx2.real.rangerIdleRange",
            ranger?.idleAnimations?.any {
                it.animationName.endsWith("AIRngr_STA", ignoreCase = true) && it.startFrame == 0 && it.endFrame == 35
            } == true
        )
    }
    // Tread identity on real models: the Scorpion's belt samples
    // UVTREADS (scrolls); the Crusader's atlas-sampled TREADS
    // meshes and the Tomahawk's TRACK parts do not (documented).
    val scorpion = loadMergedModel("UVSCORPION.W3D")
    if (scorpion != null) {
        val data = buildModelRenderData(scorpion, emptyList(), null)
        Check.isTrue("fx2.real.scorpionTreads(${data.treadTriCount})", data.treadTriCount > 0)
    }
    val crusader = loadMergedModel("AVCRUSADER.W3D")
    if (crusader != null) {
        val data = buildModelRenderData(crusader, emptyList(), null)
        Check.eq("fx2.real.crusaderNoScroll", 0, data.treadTriCount)
    }
}

private fun testSkinningRealRanger() {
    val skn = loadMergedModel("AIRNGR_SKN.W3D") ?: return
    val skl = loadMergedModel("AIRNGR_SKL.W3D") ?: return
    Check.isTrue("fx2.real.skinMeshes", Skinner.hasSkinnedMeshes(skn))
    Check.isTrue("fx2.real.sklPivots", skl.pivots.isNotEmpty())
    Check.isTrue("fx2.real.sklFixups", skl.pivotFixups?.size == skl.pivots.size)
    val joined = Skinner.withSkeleton(skn, skl)
    // The authored fixups are per-bone CORRECTIONS, not bind
    // inverses (measured): bones 2..13 of AIRNGR_SKL are the
    // identity to float epsilon, while BONE-GUN (14) carries a
    // real correction rotation. Asserting the measured truth
    // keeps a future "fixup = bind inverse" regression out.
    fun fixupDev(i: Int): Float {
        val f = joined.pivotFixups!![i]
        var d = 0f
        for (k in 0 until 16) {
            val want = if (k % 5 == 0) 1f else 0f
            d = maxOf(d, abs(f.m[k] - want))
        }
        return d
    }
    val bodyDev = (2..13).maxOf { fixupDev(it) }
    Check.isTrue("fx2.real.fixupsNearIdentity(dev=$bodyDev)", bodyDev < 0.01f)
    Check.isTrue("fx2.real.gunFixupIsRealCorrection(dev=${fixupDev(14)})", fixupDev(14) > 0.1f)
    // Bind ASSEMBLY on the real skin: skinning at the bind pose
    // must equal the hand-computed bindWorld[bone] x fixup[bone]
    // x v for every influenced vertex (the vertices are stored
    // bone-local; bind skinning assembles the character).
    val emptyAnim = W3dAnimation("NONE", "AIRNGR_SKL", 0, 1, 30, emptyList(), emptyList(), false)
    val bindPlaced = Skinner.placedMeshesSkinned(joined, emptyAnim, 0f)
    val bindWorld = joined.pivotWorldMatrices()
    var maxBindErr = 0f
    for (pm in bindPlaced) {
        val inf = pm.geometry.influences ?: continue
        val src = pm.geometry.positions
        for (v in 0 until pm.geometry.vertexCount) {
            val b = inf[v].boneIndex
            val want = (bindWorld[b] * joined.pivotFixups!![b])
                .transformPoint(Vec3(src[v * 3], src[v * 3 + 1], src[v * 3 + 2]))
            maxBindErr = maxOf(
                maxBindErr,
                abs(pm.positions[v * 3] - want.x),
                abs(pm.positions[v * 3 + 1] - want.y),
                abs(pm.positions[v * 3 + 2] - want.z)
            )
        }
    }
    Check.isTrue("fx2.real.bindAssembly(err=$maxBindErr)", maxBindErr < 0.001f)
    // The assembled character is coherent: feet near z=0, head
    // high (the skeleton stands ~14 units in bone space).
    var minZ = Float.MAX_VALUE
    var maxZ = -Float.MAX_VALUE
    for (pm in bindPlaced) {
        if (pm.geometry.influences == null) continue
        for (v in 0 until pm.geometry.vertexCount) {
            minZ = minOf(minZ, pm.positions[v * 3 + 2])
            maxZ = maxOf(maxZ, pm.positions[v * 3 + 2])
        }
    }
    Check.isTrue("fx2.real.assembledStands(z=$minZ..$maxZ)", minZ > -1f && maxZ > 10f)
    // The real attack clip moves the ASSEMBLED skin: AIRNGR_ATA
    // at a mid frame displaces vertices from their assembled
    // bind positions, and the pose stays in a sane volume (no
    // explosion — the failure mode of the wrong fixup reading).
    val ata = loadMergedAnim("AIRNGR_ATA.W3D") ?: return
    val mid = (ata.numFrames / 2).toFloat()
    val posed = Skinner.placedMeshesSkinned(joined, ata, mid, loop = false)
    val bindByName = bindPlaced.associateBy { it.geometry.fullName }
    var maxDisp = 0f
    var maxCoord = 0f
    for (pm in posed) {
        if (pm.geometry.influences == null) continue
        val bind = bindByName[pm.geometry.fullName] ?: continue
        for (v in 0 until pm.geometry.vertexCount) {
            val dx = pm.positions[v * 3] - bind.positions[v * 3]
            val dy = pm.positions[v * 3 + 1] - bind.positions[v * 3 + 1]
            val dz = pm.positions[v * 3 + 2] - bind.positions[v * 3 + 2]
            maxDisp = maxOf(maxDisp, sqrt(dx * dx + dy * dy + dz * dz))
            maxCoord = maxOf(
                maxCoord,
                abs(pm.positions[v * 3]), abs(pm.positions[v * 3 + 1]), abs(pm.positions[v * 3 + 2])
            )
        }
    }
    Check.isTrue("fx2.real.attackDisplaces(disp=$maxDisp)", maxDisp > 0.1f)
    Check.isTrue("fx2.real.attackSaneVolume(max=$maxCoord)", maxCoord < 30f)
}

private fun loadMergedAnim(fileName: String): W3dAnimation? {
    val home = System.getenv("HOME") ?: return null
    val candidates = listOf(
        File(home, "workspace/user/files/W3DZH.big"),
        File(home, "workspace/projects/zh-kotlin-engine/data/W3D.big")
    )
    for (f in candidates) {
        if (!f.exists()) continue
        val arc = try { BigArchive.parse(f.readBytes()) } catch (e: Exception) { continue }
        val entry = arc.entries.firstOrNull {
            it.name.substringAfterLast('\\').substringAfterLast('/').equals(fileName, ignoreCase = true)
        } ?: continue
        val anims = try {
            zhe.render3d.W3dAnimationExtractor.extract(entry.name, arc.extract(entry))
        } catch (e: Exception) {
            emptyList()
        }
        if (anims.isNotEmpty()) return anims.first()
    }
    return null
}
