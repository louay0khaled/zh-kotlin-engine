package zhe.test

import zhe.fx.FxEvent
import zhe.fx.FxListDb
import zhe.fx.FxReferences
import zhe.fx.FxRng
import zhe.fx.ParticleEmitter
import zhe.fx.ParticleSystemDb
import zhe.fx.ParticleSystemTemplate
import zhe.fx.FxWorld
import zhe.ini.IniParser
import zhe.render3d.Quat
import zhe.render3d.TemplateConditionStates
import zhe.render3d.TemplateModels
import zhe.render3d.UnitPoseComposer
import zhe.render3d.UnitRig
import zhe.render3d.W3dMeshGeometry
import zhe.render3d.W3dModel
import zhe.render3d.W3dPivot
import zhe.w3d.Vec3
import java.io.File
import kotlin.math.abs

/**
 * Stage 4 slice 27 (Track A) tests — the FX layer (ParticleSystem
 * templates, FXLists, deterministic particle sim, the FxWorld event
 * queue), condition-state model resolution, and wheel/tread pose
 * support. Real-data sections are guarded on the retail INI extract
 * being present, like the other real-asset tests. Registered in
 * runAllTests.
 */
fun testFx() {
    testFxRngDeterminism()
    testParticleTemplateFixture()
    testParticleSimDeterminism()
    testFxWorldEventQueue()
    testConditionStatesFixture()
    testWheelAndTread()
    testFxRealData()
    testConditionStatesRealData()
    testWheelRealModel()
}

// ------------------------------------------------------------------ fixtures

private val SPARKS_INI = """
    ParticleSystem TestSparks
      Priority = WEAPON_EXPLOSION
      IsOneShot = Yes
      Shader = ADDITIVE
      Type = PARTICLE
      ParticleName = EXexplo03.tga
      AngleZ = 0 0
      AngularRateZ = 0 0
      AngularDamping = 0 0
      VelocityDamping = 1 1
      Gravity = 0
      Lifetime = 10 10
      SystemLifetime = 0
      Size = 2 2
      StartSizeRate = 0 0
      SizeRate = 0 0
      SizeRateDamping = 0 0
      Alpha1 = 1 1 0
      Alpha2 = 0 0 10
      Color1 = R:255 G:200 B:100 0
      ColorScale = 1 1
      BurstDelay = 1 1
      BurstCount = 5 5
      InitialDelay = 0 0
      DriftVelocity = X:0 Y:0 Z:0
      VelocityType = SPHERICAL
      VelSpherical = 1 1
      VolumeType = POINT
    End

    FXList FX_TestBoom
      ParticleSystem
        Name = TestSparks
      End
      Sound
        Name = TestBoomSound
      End
    End
""".trimIndent()

private fun sparksTemplate(): ParticleSystemTemplate {
    val doc = IniParser.parse(SPARKS_INI.toByteArray())
    val db = ParticleSystemDb.fromDocuments(listOf(doc))
    return db.get("TestSparks")!!
}

private fun approxFx(name: String, expected: Float, actual: Float, eps: Float = 0.001f) {
    Check.isTrue("$name (expected ~$expected, was $actual)", abs(expected - actual) <= eps)
}

// ------------------------------------------------------------------ RNG + templates

private fun testFxRngDeterminism() {
    val a = FxRng(1234)
    val b = FxRng(1234)
    var same = true
    repeat(1000) { if (a.nextLong() != b.nextLong()) same = false }
    Check.isTrue("fx.rng.sameSeedSameStream", same)
    val c = FxRng(99)
    var inRange = true
    repeat(1000) { val f = c.nextFloat(); if (f < 0f || f >= 1f) inRange = false }
    Check.isTrue("fx.rng.floatRange", inRange)
}

private fun testParticleTemplateFixture() {
    val t = sparksTemplate()
    Check.eq("fx.tpl.name", "TestSparks", t.name)
    Check.eq("fx.tpl.type", "PARTICLE", t.type)
    Check.eq("fx.tpl.shader", "ADDITIVE", t.shader)
    Check.eq("fx.tpl.texture", "EXexplo03.tga", t.particleTexture)
    Check.isTrue("fx.tpl.oneShot", t.isOneShot)
    approxFx("fx.tpl.burstCount", 5f, t.burstCount.min)
    approxFx("fx.tpl.life", 10f, t.lifetime.min)
    Check.eq("fx.tpl.alphaKeys", 8, t.alphaKeys.size)
    approxFx("fx.tpl.alpha2", 0f, t.alphaKeys[1].value.min)
    Check.eq("fx.tpl.alpha2Frame", 10, t.alphaKeys[1].frame)
    Check.eq("fx.tpl.color1", Triple(255, 200, 100), Triple(t.colorKeys[0].r, t.colorKeys[0].g, t.colorKeys[0].b))
    Check.eq("fx.tpl.velType", "SPHERICAL", t.velocityType)
    Check.eq("fx.tpl.volType", "POINT", t.volumeType)
}

// ------------------------------------------------------------------ particle sim

private fun testParticleSimDeterminism() {
    val t = sparksTemplate()
    fun run(seed: Long): List<Triple<Float, Float, Float>> {
        val e = ParticleEmitter(t, Vec3(10f, 20f, 30f), seed)
        repeat(6) { e.step() }
        return e.particles.map { Triple(it.x, it.y, it.z) }
    }
    val a = run(7)
    val b = run(7)
    val c = run(8)
    Check.eq("fx.sim.burstCount", 5, a.size)
    Check.eq("fx.sim.deterministic", a, b)
    Check.isTrue("fx.sim.seedMatters", a != c)
    // One-shot: exactly one burst cycle, then emission stops and particles die out.
    val e = ParticleEmitter(t, Vec3(0f, 0f, 0f), 3)
    repeat(3) { e.step() }
    Check.isTrue("fx.sim.oneShotStops", !e.emitting)
    repeat(30) { e.step() }
    Check.isTrue("fx.sim.finished", e.finished)
    // Alpha track: starts opaque (Alpha1 = 1 at frame 0).
    val e2 = ParticleEmitter(t, Vec3(0f, 0f, 0f), 5)
    e2.step()
    val p = e2.particles.first()
    approxFx("fx.sim.alphaAtBirth", 1f, p.alpha(t), 0.01f)
    Check.isTrue("fx.sim.ages", p.ageFrames == 0 || p.ageFrames == 1)
}

// ------------------------------------------------------------------ FX world

private fun testFxWorldEventQueue() {
    val doc = IniParser.parse(SPARKS_INI.toByteArray())
    val psDb = ParticleSystemDb.fromDocuments(listOf(doc))
    val fxDb = FxListDb.fromDocuments(listOf(doc))
    Check.eq("fx.list.size", 1, fxDb.size)
    val list = fxDb.get("FX_TestBoom")!!
    Check.eq("fx.list.particles", 1, list.particles.size)
    Check.eq("fx.list.particleName", "TestSparks", list.particles[0].systemName)
    Check.eq("fx.list.sounds", listOf("TestBoomSound"), list.sounds)

    val world = FxWorld(psDb, fxDb, seed = 42)
    world.enqueue(FxEvent.Explosion("FX_TestBoom", Vec3(1f, 2f, 3f)))
    world.enqueue(FxEvent.Death("FX_NoSuchList", Vec3(0f, 0f, 0f)))
    Check.eq("fx.world.drained", 2, world.drainEvents())
    Check.eq("fx.world.emitters", 1, world.emitters.size)
    Check.isTrue("fx.world.soundHook", world.hooks.any { it.kind == "sound" && it.detail == "TestBoomSound" })
    repeat(3) { world.step() }
    Check.eq("fx.world.liveParticles", 5, world.liveParticleCount)
}

// ------------------------------------------------------------------ condition states

private val STATES_INI = """
    Object AliasTank
      Draw = W3DModelDraw ModuleTag_01
        DefaultConditionState
          Model = AliasTankModel
        End
        ConditionState = REALLYDAMAGED
          Model = AliasTankModel_D
        End
        AliasConditionState = RUBBLE
      End
    End
""".trimIndent()

private fun testConditionStatesFixture() {
    val docs = listOf(
        IniParser.parse(Fixtures.iniText.toByteArray()),
        IniParser.parse(STATES_INI.toByteArray())
    )
    val states = TemplateConditionStates.fromDocuments(docs)
    // Fixture tank: default + FIRING_A.
    Check.eq("fx.cs.default", "TestTankModel", states.stateFor("TestTank", emptySet())?.modelName)
    Check.eq("fx.cs.firingA", "TestTankModelFire", states.stateFor("TestTank", setOf("FIRING_A"))?.modelName)
    // Unknown condition: no exact/subset state -> default.
    Check.eq("fx.cs.fallbackDefault", "TestTankModel", states.stateFor("TestTank", setOf("DAMAGED"))?.modelName)
    // Alias: RUBBLE serves the REALLYDAMAGED state's model.
    val rubble = states.stateFor("AliasTank", setOf("RUBBLE"))
    Check.eq("fx.cs.alias", "AliasTankModel_D", rubble?.modelName)
    Check.isTrue("fx.cs.aliasVia", rubble?.via?.contains("Alias") == true)
    Check.eq("fx.cs.reallyDamaged", "AliasTankModel_D", states.stateFor("AliasTank", setOf("REALLYDAMAGED"))?.modelName)
    Check.eq("fx.cs.unknownTemplate", null, states.stateFor("NoSuchTemplate", emptySet()))
}

// ------------------------------------------------------------------ wheels + treads

private fun fxPivot(name: String, parent: Int, t: Vec3): W3dPivot =
    W3dPivot(name, parent, t, Vec3(0f, 0f, 0f), Quat.IDENTITY)

private fun fxMesh(container: String, name: String, positions: FloatArray): W3dMeshGeometry = W3dMeshGeometry(
    meshName = name,
    containerName = container,
    positions = positions,
    normals = null,
    texcoords = null,
    triangleTextureIds = null,
    singleTextureIndex = -1,
    triangles = intArrayOf(0, 1, 2),
    textureNames = emptyList(),
    hasInfluences = false,
    headerNumTris = 1,
    headerNumVertices = (positions.size / 3).toLong()
)

private fun testWheelAndTread() {
    // ROOT -> CHASSIS -> TIRE01, the tire mesh a radius-2 ring in the XZ plane.
    val pivots = listOf(
        fxPivot("ROOTTRANSFORM", -1, Vec3(0f, 0f, 0f)),
        fxPivot("CHASSIS", 0, Vec3(0f, 0f, 1f)),
        fxPivot("TIRE01", 1, Vec3(3f, 2f, 2f))
    )
    val ring = floatArrayOf(
        2f, 0f, 0f, -2f, 0f, 0f, 0f, 0f, 2f,
        0f, 0f, -2f, 1f, 0f, 1f, -1f, 0f, -1f
    )
    val tireMesh = fxMesh("CAR", "TIREMESH", ring)
    val hullMesh = fxMesh("CAR", "HULL", floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f))
    val model = W3dModel(
        sourceName = "CAR", meshes = listOf(hullMesh, tireMesh), pivots = pivots,
        hierarchyName = "CAR", pivotOfMesh = mapOf("CAR.HULL" to 1, "CAR.TIREMESH" to 2),
        skinMeshes = emptySet(), hasHlod = true, hasHModel = false,
        animationChunks = 0, compressedAnimationChunks = 0, morphAnimationChunks = 0, animationChannels = 0
    )
    val rig = UnitRig.build(model, null)
    Check.eq("fx.wheel.joints", listOf(2), rig.wheelJoints)
    approxFx("fx.wheel.radius", 2f, rig.wheelRadius[2] ?: -1f, 0.01f)
    Check.isTrue("fx.wheel.articulated", rig.movingParts.any { it.pivotIndex == 2 })

    // +90 degrees about the axle: the wheel's top point (local +Z) rolls to +X (forward).
    val posed = UnitPoseComposer.posedPivots(model, rig, null, 0f, 0f, wheelAngleRad = (Math.PI / 2).toFloat())
    val world = model.pivotWorldMatrices(posed)
    val centre = world[2].transformPoint(Vec3(0f, 0f, 0f))
    val top = world[2].transformPoint(Vec3(0f, 0f, 2f))
    approxFx("fx.wheel.topRollsForwardX", centre.x + 2f, top.x, 0.01f)
    approxFx("fx.wheel.topRollsForwardZ", centre.z, top.z, 0.01f)
    // Zero angle: bind pose untouched.
    val unposed = UnitPoseComposer.posedPivots(model, rig, null, 0f, 0f)
    Check.eq("fx.wheel.zeroIsBind", model.pivots[2].rotation, unposed[2].rotation)

    approxFx("fx.tread.wrap", 0.5f, UnitPoseComposer.treadOffset(2.5f, 1f))
    approxFx("fx.tread.negative", 0.75f, UnitPoseComposer.treadOffset(-0.25f, 1f))
    approxFx("fx.tread.badRepeat", 0f, UnitPoseComposer.treadOffset(5f, 0f))
    approxFx("fx.wheel.angleMath", 5f, UnitPoseComposer.wheelAngle(10f, 2f))
}

// ------------------------------------------------------------------ real data (guarded)

private fun testFxRealData() {
    val extractDir = File("out/extract")
    if (!extractDir.exists()) return
    val psDb = ParticleSystemDb.load(extractDir)
    val fxDb = FxListDb.load(extractDir)
    // Census (out/fx-census-slice27.md): 1,087 templates / 431 FXLists in the retail files.
    Check.isTrue("fx.real.psCount(${psDb.size})", psDb.size >= 1000)
    Check.isTrue("fx.real.fxCount(${fxDb.size})", fxDb.size >= 400)
    val contrail = psDb.get("JetContrailThin")!!
    Check.eq("fx.real.contrailType", "STREAK", contrail.type)
    Check.eq("fx.real.contrailVel", "ORTHO", contrail.velocityType)
    Check.eq("fx.real.contrailTex", "EXContrail.tga", contrail.particleTexture)
    Check.eq("fx.real.contrailVol", "LINE", contrail.volumeType)
    Check.isTrue("fx.real.slaves(${psDb.names.count { psDb.get(it)?.slaveSystem != null }})",
        psDb.names.count { psDb.get(it)?.slaveSystem != null } >= 50)
    // Every particle system an FXList names in a sample of weapon lists resolves.
    val weaponFx = fxDb.get("WeaponFX_TechnicalGunFire")
    Check.isTrue("fx.real.technicalListExists", weaponFx != null)
    if (weaponFx != null) {
        Check.isTrue("fx.real.technicalParticles", weaponFx.particles.isNotEmpty())
        Check.isTrue("fx.real.technicalResolves", weaponFx.particles.all { psDb.contains(it.systemName) })
    }
    // Weapon -> FireFX resolution on real weapons (census-verified chains).
    val weaponDoc = IniParser.parse(File(extractDir, "Data_INI_Weapon.ini").readBytes())
    fun fireFxOf(weapon: String): List<String> {
        val b = weaponDoc.find("Weapon", weapon) ?: return emptyList()
        return FxReferences.names(b, fxDb)
    }
    Check.isTrue("fx.real.humveeFireFx", fireFxOf("HumveeGun").contains("WeaponFX_TechnicalGunFire"))
    Check.isTrue("fx.real.quadFireFx", fireFxOf("QuadCannonGun").contains("WeaponFX_QuadCannonGunFire"))
    Check.isTrue("fx.real.tomahawkDetonation", fireFxOf("TomahawkMissileWeapon").isNotEmpty())
    // Deterministic sim over a REAL template: same seed, same states.
    val smoke = psDb.get("TsingMaTrailSmoke")!!
    fun runReal(): List<Triple<Float, Float, Float>> {
        val e = ParticleEmitter(smoke, Vec3(0f, 0f, 0f), 11)
        repeat(50) { e.step() }
        return e.particles.map { Triple(it.x, it.y, it.z) }
    }
    Check.eq("fx.real.simDeterministic", runReal(), runReal())
    Check.isTrue("fx.real.simParticles", runReal().isNotEmpty())
}

private fun testConditionStatesRealData() {
    val extractDir = File("out/extract")
    if (!extractDir.exists()) return
    val states = TemplateConditionStates.load(extractDir)
    Check.isTrue("fx.real.csTemplates(${states.templateCount})", states.templateCount > 1000)
    Check.isTrue("fx.real.csDamaged(${states.countTemplatesWith("DAMAGED")})", states.countTemplatesWith("DAMAGED") > 500)
    Check.isTrue("fx.real.csConstruction(${states.countTemplatesWith("AWAITING_CONSTRUCTION")})",
        states.countTemplatesWith("AWAITING_CONSTRUCTION") > 150)
    // Tomahawk: REALLYDAMAGED model + RUBBLE alias (measured in the raw INI).
    Check.eq("fx.real.csTomahawkDamaged", "AVTomahawk_D",
        states.stateFor("AmericaVehicleTomahawk", setOf("REALLYDAMAGED"))?.modelName)
    Check.eq("fx.real.csTomahawkRubble", "AVTomahawk_D",
        states.stateFor("AmericaVehicleTomahawk", setOf("RUBBLE"))?.modelName)
    // Default state agrees with TemplateModels' base model.
    val models = TemplateModels.load(extractDir)
    val base = models.baseModelOf("AmericaVehicleTomahawk")?.modelName
    Check.eq("fx.real.csDefaultIsBase", base,
        states.stateFor("AmericaVehicleTomahawk", emptySet())?.modelName)
    // Subset fallback: DAMAGED + NIGHT requested, only DAMAGED declared for this template at worst default.
    val s = states.stateFor("AmericaVehicleTomahawk", setOf("DAMAGED", "NIGHT"))
    Check.isTrue("fx.real.csSubsetFallback", s != null)
}

private fun testWheelRealModel() {
    val home = System.getenv("HOME") ?: return
    val w3dFile = File(home, "workspace/user/files/W3DZH.big")
    val extractDir = File("out/extract")
    if (!w3dFile.exists() || !extractDir.exists()) return
    val models = TemplateModels.load(extractDir)
    val ref = models.baseModelOf("AmericaVehicleHumvee") ?: return
    val arc = zhe.big.BigArchive.parse(w3dFile.readBytes())
    val entry = arc.entries.firstOrNull {
        it.name.substringAfterLast('\\').substringAfterLast('/').equals(ref.modelName + ".w3d", ignoreCase = true)
    } ?: return
    val model = zhe.render3d.W3dGeometryExtractor.extract(entry.name, arc.extract(entry))
    val rig = UnitRig.build(model, null)
    Check.isTrue("fx.real.humveeWheels(${rig.wheelJoints.size})", rig.wheelJoints.isNotEmpty())
    Check.isTrue("fx.real.humveeRadii", rig.wheelJoints.all { (rig.wheelRadius[it] ?: 0f) > 0.1f })
}
