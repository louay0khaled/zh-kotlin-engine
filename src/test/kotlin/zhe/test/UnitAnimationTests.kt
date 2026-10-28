package zhe.test

import zhe.game.GameSession
import zhe.ini.IniParser
import zhe.map.ZhMap
import zhe.render3d.Animator
import zhe.render3d.ClipKind
import zhe.render3d.InstanceBatchPlanner
import zhe.render3d.Mat4
import zhe.render3d.Quat
import zhe.render3d.UnitPose
import zhe.render3d.UnitPoseComposer
import zhe.render3d.UnitRig
import zhe.render3d.W3dAnimChannel
import zhe.render3d.W3dAnimation
import zhe.render3d.W3dMeshGeometry
import zhe.render3d.W3dModel
import zhe.render3d.W3dPivot
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.TemplateDb
import zhe.w3d.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Stage 4 slice 16 tests — live unit animation: rig building
 * (turret-joint detection + the mesh partition), clip classification
 * from key data, the pose composer's aim math (including under a
 * non-identity turret bind), the planner's part-instance contract,
 * and the GameSession snapshot's presentation-only animation state
 * (moving/speed/last-fired/target — derived read-only; the sim
 * digests that gate it live in the probe gates of build.sh).
 * Registered in runAllTests.
 */
fun testUnitAnimation() {
    testRigDetectionAndPartition()
    testRigNoTurretWithoutWeapon()
    testClipClassification()
    testComposerYawPitch()
    testComposerYawUnderRotatedBind()
    testComposerClipAgreement()
    testComposerEndToEndPlacement()
    testPlannerPartInstances()
    testSnapshotAnimationState()
}

private fun approxF(name: String, expected: Float, actual: Float, eps: Float = 0.002f) {
    Check.isTrue("$name (expected ~$expected, was $actual)", abs(expected - actual) <= eps)
}

private fun approxVec(name: String, expected: Vec3, actual: Vec3, eps: Float = 0.002f) {
    approxF("$name.x", expected.x, actual.x, eps)
    approxF("$name.y", expected.y, actual.y, eps)
    approxF("$name.z", expected.z, actual.z, eps)
}


/** W3dPivot with a zero euler (the field is informational; localMatrix uses the quaternion). */
private fun pivot(name: String, parent: Int, t: Vec3, q: Quat): W3dPivot =
    W3dPivot(name, parent, t, Vec3(0f, 0f, 0f), q)

// ---------------------------------------------------------------- fixtures

private fun meshGeo(container: String, name: String): W3dMeshGeometry = W3dMeshGeometry(
    meshName = name,
    containerName = container,
    positions = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f),
    normals = null,
    texcoords = null,
    triangleTextureIds = null,
    singleTextureIndex = -1,
    triangles = intArrayOf(0, 1, 2),
    textureNames = emptyList(),
    hasInfluences = false,
    headerNumTris = 1,
    headerNumVertices = 3
)

private fun modelOf(
    source: String,
    pivots: List<W3dPivot>,
    meshes: List<W3dMeshGeometry>,
    pivotOfMesh: Map<String, Int>
): W3dModel = W3dModel(
    sourceName = source,
    meshes = meshes,
    pivots = pivots,
    hierarchyName = source,
    pivotOfMesh = pivotOfMesh,
    skinMeshes = emptySet(),
    hasHlod = true,
    hasHModel = false,
    animationChunks = 0,
    compressedAnimationChunks = 0,
    morphAnimationChunks = 0,
    animationChannels = 0
)

/** A generic tank: CHASSIS -> TURRET -> TURRETEL -> BARREL01 (+ an FX pivot under the barrel). */
private fun tankModel(turretBind: Quat = Quat.IDENTITY): W3dModel {
    val pivots = listOf(
        pivot("ROOTTRANSFORM", -1, Vec3(0f, 0f, 0f), Quat.IDENTITY),
        pivot("CHASSIS", 0, Vec3(0f, 0f, 1f), Quat.IDENTITY),
        pivot("TURRET", 1, Vec3(0f, 0f, 2f), turretBind),
        pivot("TURRETEL", 2, Vec3(1f, 0f, 0.5f), Quat.IDENTITY),
        pivot("BARREL01", 3, Vec3(1f, 0f, 0f), Quat.IDENTITY),
        pivot("TURRETFX01", 4, Vec3(3f, 0f, 0f), Quat.IDENTITY)
    )
    val hull = meshGeo("TANK", "HULL")
    val turret = meshGeo("TANK", "TURRETMESH")
    val gun = meshGeo("TANK", "GUN")
    val flash = meshGeo("TANK", "FLASH")
    return modelOf(
        "TANK", pivots, listOf(hull, turret, gun, flash),
        mapOf("TANK.HULL" to 1, "TANK.TURRETMESH" to 2, "TANK.GUN" to 4, "TANK.FLASH" to 5)
    )
}

/** A spin channel: [keys] quaternion keys turning about +Z in equal steps of [stepDeg]. */
private fun spinChannel(pivot: Int, keys: Int, stepDeg: Float): W3dAnimChannel {
    val frames = IntArray(keys) { it }
    val values = FloatArray(keys * 4)
    for (k in 0 until keys) {
        val half = Math.toRadians((k * stepDeg / 2f).toDouble()).toFloat()
        values[k * 4 + 0] = 0f
        values[k * 4 + 1] = 0f
        values[k * 4 + 2] = sin(half)
        values[k * 4 + 3] = cos(half)
    }
    return W3dAnimChannel(
        pivot = pivot, type = 6, vecLen = 4,
        firstFrame = 0, lastFrame = keys - 1,
        keyFrames = frames, values = values
    )
}

private fun animOf(name: String, numFrames: Int, channels: List<W3dAnimChannel>): W3dAnimation =
    W3dAnimation(name, name, 0, numFrames, 30, channels, emptyList(), false)

// ---------------------------------------------------------------- rig building

private fun testRigDetectionAndPartition() {
    val rig = UnitRig.build(tankModel(), null)
    Check.eq("rig16.yawJoints", listOf(2), rig.yawJoints)
    Check.eq("rig16.pitchJoints", listOf(3), rig.pitchJoints)
    Check.eq("rig16.clipNull", null, rig.clip)
    Check.eq("rig16.clipKindNull", null, rig.clipKind)
    Check.isTrue("rig16.hasArticulation", rig.hasArticulation)
    // Partition: hull -> body, turret mesh -> turret part, gun + the
    // FX mesh (hanging under BARREL01) -> the TURRETEL part (nearest
    // articulated ancestor). TURRETFX01 is NOT itself a joint.
    Check.eq("rig16.bodyMeshes", setOf("TANK.HULL"), rig.bodyPart?.meshNames)
    Check.eq(
        "rig16.partMeshes",
        mapOf(2 to setOf("TANK.TURRETMESH"), 3 to setOf("TANK.GUN", "TANK.FLASH")),
        rig.movingParts.associate { it.pivotIndex to it.meshNames }
    )
    Check.eq("rig16.partKeyBody", "TankTemplate#body", rig.partKey("TankTemplate", -1))
    Check.eq("rig16.partKeyPart", "TankTemplate#part3", rig.partKey("TankTemplate", 3))
    // Turret bind height: CHASSIS z=1 + TURRET z=2.
    approxF("rig16.turretBindZ", 3f, rig.bindWorldZ(2))
}

private fun testRigNoTurretWithoutWeapon() {
    // A pivot NAMED TURRET whose subtree carries no weapon pivot and
    // no mesh (a decorative stub) must not become a yaw joint.
    val pivots = listOf(
        pivot("ROOTTRANSFORM", -1, Vec3(0f, 0f, 0f), Quat.IDENTITY),
        pivot("CHASSIS", 0, Vec3(0f, 0f, 0f), Quat.IDENTITY),
        pivot("TURRET", 1, Vec3(0f, 0f, 1f), Quat.IDENTITY),
        pivot(" knobs", 2, Vec3(0f, 0f, 0f), Quat.IDENTITY)
    )
    val hull = meshGeo("BOX", "HULL")
    val model = modelOf("BOX", pivots, listOf(hull), mapOf("BOX.HULL" to 1))
    val rig = UnitRig.build(model, null)
    Check.eq("rig16.stubTurret.yaw", emptyList<Int>(), rig.yawJoints)
    Check.isTrue("rig16.stubTurret.noArticulation", !rig.hasArticulation)
}

// ---------------------------------------------------------------- clip classification

private fun testClipClassification() {
    // Ambient cycle: an 8-key full turn on a PROPELLER pivot (45 deg
    // steps; end gap 45 deg over a 315 deg path -> cycle).
    val heli = modelOf(
        "HELI",
        listOf(
            pivot("ROOTTRANSFORM", -1, Vec3(0f, 0f, 0f), Quat.IDENTITY),
            pivot("CHASSIS", 0, Vec3(0f, 0f, 0f), Quat.IDENTITY),
            pivot("PROPELLER01", 1, Vec3(0f, 0f, 3f), Quat.IDENTITY)
        ),
        listOf(meshGeo("HELI", "BODY"), meshGeo("HELI", "ROTOR")),
        mapOf("HELI.BODY" to 1, "HELI.ROTOR" to 2)
    )
    val spin = animOf("HELI", 8, listOf(spinChannel(pivot = 2, keys = 8, stepDeg = 45f)))
    Check.eq("clip16.ambient", ClipKind.AMBIENT, UnitRig.classifyClip(heli, spin))
    val heliRig = UnitRig.build(heli, spin)
    Check.eq("clip16.ambient.partPivots", listOf(2), heliRig.movingParts.map { it.pivotIndex })
    Check.eq("clip16.ambient.joints", setOf(2), heliRig.clipJoints)

    // Fire spin: the same full turn, but on the tank's BARREL01.
    val tank = tankModel()
    val barrelSpin = animOf("TANK", 8, listOf(spinChannel(pivot = 4, keys = 8, stepDeg = 45f)))
    Check.eq("clip16.fireSpin", ClipKind.FIRE_SPIN, UnitRig.classifyClip(tank, barrelSpin))

    // Untriggered: a one-way rotation (identity -> 120 deg, no return).
    val deploy = animOf(
        "TANK", 8,
        listOf(spinChannel(pivot = 4, keys = 2, stepDeg = 120f).let {
            W3dAnimChannel(
                pivot = 4, type = 6, vecLen = 4, firstFrame = 0, lastFrame = 7,
                keyFrames = intArrayOf(0, 7), values = it.values.copyOf(8)
            )
        })
    )
    Check.eq("clip16.untriggeredQuat", ClipKind.UNTRIGGERED, UnitRig.classifyClip(tank, deploy))

    // Untriggered: a one-way translation (an extending arm).
    val slide = W3dAnimChannel(
        pivot = 4, type = 0, vecLen = 1, firstFrame = 0, lastFrame = 7,
        keyFrames = intArrayOf(0, 7), values = floatArrayOf(0f, 5f)
    )
    Check.eq(
        "clip16.untriggeredTrans", ClipKind.UNTRIGGERED,
        UnitRig.classifyClip(tank, animOf("TANK", 8, listOf(slide)))
    )

    // Slice 16 excluded an UNTRIGGERED clip's pivots from
    // articulation because nothing posed them. Slice 28 supersedes
    // that: OneShotClipPlayer poses them on their trigger event, so
    // the barrel splits into its own part (meshes hanging under the
    // clip pivot follow it), the rig exposes the clip as
    // oneShotClip, and until a trigger fires its deltas are the
    // identity (frame 0 = bind), so the static partition cost is
    // one extra part, not wrong geometry.
    val deployRig = UnitRig.build(tank, deploy)
    Check.eq("clip16.untriggered.kind", ClipKind.UNTRIGGERED, deployRig.clipKind)
    Check.isTrue("clip16.untriggered.oneShotClip", deployRig.oneShotClip === deploy)
    Check.eq(
        "clip16.untriggered.parts",
        mapOf(2 to setOf("TANK.TURRETMESH"), 4 to setOf("TANK.GUN", "TANK.FLASH")),
        deployRig.movingParts.associate { it.pivotIndex to it.meshNames }
    )
}

// ---------------------------------------------------------------- composer

private fun muzzleDir(model: W3dModel, posed: List<W3dPivot>, pivot: Int): Vec3 {
    val world = model.pivotWorldMatrices(posed)
    return world[pivot].transformDirection(Vec3(1f, 0f, 0f))
}

private fun testComposerYawPitch() {
    val model = tankModel()
    val rig = UnitRig.build(model, null)
    // Bind: muzzle points +X.
    approxVec("composer16.bindDir", Vec3(1f, 0f, 0f), muzzleDir(model, model.pivots, 4))
    // Yaw +90 deg: muzzle points +Y.
    val yawed = UnitPoseComposer.posedPivots(model, rig, null, (Math.PI / 2).toFloat(), 0f)
    approxVec("composer16.yaw90", Vec3(0f, 1f, 0f), muzzleDir(model, yawed, 4), 0.01f)
    // Yaw -90 deg: muzzle points -Y.
    val yawedNeg = UnitPoseComposer.posedPivots(model, rig, null, (-Math.PI / 2).toFloat(), 0f)
    approxVec("composer16.yawNeg90", Vec3(0f, -1f, 0f), muzzleDir(model, yawedNeg, 4), 0.01f)
    // Pitch +0.5 rad: muzzle rises (z = sin, x = cos).
    val pitched = UnitPoseComposer.posedPivots(model, rig, null, 0f, 0.5f)
    val dir = muzzleDir(model, pitched, 4)
    approxF("composer16.pitch.x", cos(0.5f), dir.x, 0.01f)
    approxF("composer16.pitch.z", sin(0.5f), dir.z, 0.01f)
    // The part-matrix contract: partMatrix x bindWorld == posedWorld
    // for every moving part (this is what makes instanced parts land
    // exactly where the posed model puts them).
    val posed = UnitPoseComposer.posedPivots(model, rig, null, 0.7f, 0.3f)
    val rel = UnitPoseComposer.partMatrices(model, rig, posed)
    val posedWorld = model.pivotWorldMatrices(posed)
    Check.eq("composer16.relKeys", setOf(2, 3), rel.keys)
    for ((pivot, m) in rel) {
        val recomposed = m * rig.jointBindWorld.getValue(pivot)
        val expected = posedWorld[pivot]
        for (i in 0 until 16) {
            approxF("composer16.rel[$pivot].m$i", expected.m[i], recomposed.m[i], 0.01f)
        }
    }
    // The gun origin under yaw 90: bind (2, 0, 3.5) rotates about the
    // turret axis (0,0,*) to (0, 2, 3.5).
    val yaw90 = UnitPoseComposer.posedPivots(model, rig, null, (Math.PI / 2).toFloat(), 0f)
    val gunOrigin = model.pivotWorldMatrices(yaw90)[4].transformPoint(Vec3(0f, 0f, 0f))
    approxVec("composer16.gunOrbit", Vec3(0f, 2f, 3.5f), gunOrigin, 0.01f)
}

private fun testComposerYawUnderRotatedBind() {
    // The Dragon Tank case: the turret's bind rotation is -90 deg
    // about X. The aim conjugation must still rotate the muzzle
    // about the WORLD Z axis: final dir = Rz(yaw) x bind dir.
    val rotXminus90 = Quat(-sin(Math.PI / 4).toFloat(), 0f, 0f, cos(Math.PI / 4).toFloat())
    val model = tankModel(turretBind = rotXminus90)
    val rig = UnitRig.build(model, null)
    val bindDir = muzzleDir(model, model.pivots, 4)
    val yaw = (Math.PI / 2).toFloat()
    val posed = UnitPoseComposer.posedPivots(model, rig, null, yaw, 0f)
    val dir = muzzleDir(model, posed, 4)
    val expected = Mat4.rotationZ(yaw).transformDirection(bindDir)
    approxVec("composer16.rotatedBind.yaw", expected, dir, 0.01f)
}

private fun testComposerClipAgreement() {
    // With no aim overrides, the composer's clip pose must agree with
    // the slice-8 Animator pivot-for-pivot, and its part matrix must
    // satisfy the same compose contract.
    val heli = modelOf(
        "HELI",
        listOf(
            pivot("ROOTTRANSFORM", -1, Vec3(0f, 0f, 0f), Quat.IDENTITY),
            pivot("CHASSIS", 0, Vec3(0f, 0f, 0f), Quat.IDENTITY),
            pivot("PROPELLER01", 1, Vec3(0f, 0f, 3f), Quat.IDENTITY)
        ),
        listOf(meshGeo("HELI", "BODY"), meshGeo("HELI", "ROTOR")),
        mapOf("HELI.BODY" to 1, "HELI.ROTOR" to 2)
    )
    val spin = animOf("HELI", 8, listOf(spinChannel(pivot = 2, keys = 8, stepDeg = 45f)))
    val rig = UnitRig.build(heli, spin)
    val viaComposer = UnitPoseComposer.posedPivots(heli, rig, 2f, 0f, 0f)
    val viaAnimator = Animator.posedPivots(heli, spin, 2f, loop = true)
    for (i in viaComposer.indices) {
        val d = abs(viaComposer[i].rotation.dot(viaAnimator[i].rotation))
        Check.isTrue("composer16.clipAgree[$i] (dot $d)", d > 0.9999f)
    }
    // At frame 2 the rotor (keyed in 45 deg steps) sits at 90 deg:
    // its part matrix rotates the bind +X point to +Y (about its own
    // origin at z=3, which the relative matrix leaves in place).
    val rel = UnitPoseComposer.partMatrices(heli, rig, viaComposer)
    val rotorRel = rel.getValue(2)
    approxVec(
        "composer16.rotorSpin",
        Vec3(0f, 1f, 3f),
        rotorRel.transformPoint(Vec3(1f, 0f, 3f)),
        0.01f
    )
}

private fun testComposerEndToEndPlacement() {
    // THE placement contract, vertex-for-vertex: for every moving
    // part, its delta matrix applied to the part meshes' BIND placed
    // positions must equal their positions under placedMeshes(posed)
    // — with a rotated turret bind, an aim override, AND a clip all
    // composing at once. Part geometry lives in bind model space;
    // the delta is the only transform. (A part-local geometry build
    // would double-apply the bind inverse and fail this by meters.)
    val rotXminus90 = Quat(-sin(Math.PI / 4).toFloat(), 0f, 0f, cos(Math.PI / 4).toFloat())
    val model = tankModel(turretBind = rotXminus90)
    val barrelSpin = animOf("TANK", 8, listOf(spinChannel(pivot = 4, keys = 8, stepDeg = 45f)))
    val rig = UnitRig.build(model, barrelSpin)
    val posed = UnitPoseComposer.posedPivots(model, rig, 2f, 0.7f, 0.3f)
    val rel = UnitPoseComposer.partMatrices(model, rig, posed)
    val bindPlaced = model.placedMeshes().associateBy { it.geometry.fullName }
    val posedPlaced = model.placedMeshes(posed).associateBy { it.geometry.fullName }
    for (part in rig.movingParts) {
        val m = rel.getValue(part.pivotIndex)
        for (name in part.meshNames) {
            val b = bindPlaced.getValue(name)
            val p = posedPlaced.getValue(name)
            for (i in b.positions.indices step 3) {
                val viaDelta = m.transformPoint(Vec3(b.positions[i], b.positions[i + 1], b.positions[i + 2]))
                approxVec(
                    "e2e16[$name@$i]",
                    Vec3(p.positions[i], p.positions[i + 1], p.positions[i + 2]),
                    viaDelta, 0.01f
                )
            }
        }
    }
    // Body meshes sit under no posed pivot: bind placement == posed.
    val hullB = bindPlaced.getValue("TANK.HULL")
    val hullP = posedPlaced.getValue("TANK.HULL")
    for (i in hullB.positions.indices step 3) {
        approxVec(
            "e2e16.hullStill[$i]",
            Vec3(hullB.positions[i], hullB.positions[i + 1], hullB.positions[i + 2]),
            Vec3(hullP.positions[i], hullP.positions[i + 1], hullP.positions[i + 2]),
            0.001f
        )
    }
}

// ---------------------------------------------------------------- planner contract

private fun testPlannerPartInstances() {
    val pos = Vec3(10f, 20f, 30f)
    val rel = Mat4.rotationZ((Math.PI / 2).toFloat())
    val poses = listOf(
        UnitPose("TankTemplate", pos, 0f),
        UnitPose("TankTemplate#part2", pos, 0f, partMatrix = rel)
    )
    val plan = InstanceBatchPlanner.plan(poses)
    Check.eq("planner16.batchKeys", listOf("TankTemplate", "TankTemplate#part2"), plan.map { it.templateKey })
    // Body instance: the bind point lands at the unit position.
    approxVec(
        "planner16.bodyMatrix",
        Vec3(11f, 20f, 30f),
        plan[0].instances[0].matrix.transformPoint(Vec3(1f, 0f, 0f))
    )
    // Part instance: unit placement x part relative — (1,0,0) first
    // rotates to (0,1,0) in model space, then translates.
    approxVec(
        "planner16.partMatrix",
        Vec3(10f, 21f, 30f),
        plan[1].instances[0].matrix.transformPoint(Vec3(1f, 0f, 0f))
    )
    // Geometry stability: a second plan with the same keys but moved
    // poses/matrices demands NO new geometry uploads.
    val moved = InstanceBatchPlanner.plan(
        listOf(
            UnitPose("TankTemplate", Vec3(0f, 0f, 0f), 1f),
            UnitPose("TankTemplate#part2", Vec3(0f, 0f, 0f), 1f, partMatrix = Mat4.rotationZ(0.3f))
        )
    )
    Check.eq(
        "planner16.noNewGeometry",
        emptySet<String>(),
        InstanceBatchPlanner.newGeometryKeys(moved, InstanceBatchPlanner.requiredGeometry(plan))
    )
    Check.eq(
        "planner16.packedFloats",
        2 * InstanceBatchPlanner.INSTANCE_FLOATS,
        plan.sumOf { InstanceBatchPlanner.packInstances(it).size }
    )
}

// ---------------------------------------------------------------- snapshot state

private fun snapshotAnimDb(): TemplateDb {
    val objects = IniParser.parse(
        """
        Object AnimCC
          Side = Test
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 2000.0
          End
        End
        Object AnimFactory
          Side = Test
          BuildCost = 2000
          BuildTime = 30.0
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          CommandSet = AnimFactoryCommandSet
          Body = ActiveBody ModuleTag_01
            MaxHealth = 2000.0
          End
        End
        Object AnimSupply
          Side = Test
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 2000.0
          End
        End
        Object AnimTank
          Side = Test
          BuildCost = 500
          BuildTime = 5.0
          KindOf = VEHICLE SELECTABLE CAN_ATTACK
          WeaponSet
            Conditions = None
            Weapon = PRIMARY AnimGun
          End
          Body = ActiveBody ModuleTag_01
            MaxHealth = 400.0
          End
          Locomotor = SET_NORMAL AnimLoco
        End
        Object AnimHauler
          Side = Test
          BuildCost = 300
          BuildTime = 2.0
          KindOf = VEHICLE SELECTABLE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 300.0
          End
          Behavior = SupplyTruckAIUpdate ModuleTag_03
            MaxBoxes = 2
            SupplyCenterActionDelay = 400
            SupplyWarehouseActionDelay = 1000
          End
          Locomotor = SET_NORMAL AnimTruckLoco
        End
        Object AnimAiCC
          Side = Test
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 5.0
          End
        End
        Object AnimAiFactory
          Side = Test
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          CommandSet = AnimAiFactoryCommandSet
          Body = ActiveBody ModuleTag_01
            MaxHealth = 5.0
          End
        End
        Object AnimAiSupply
          Side = Test
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 5.0
          End
        End
        Object AnimAiHauler
          Side = Test
          BuildCost = 200
          BuildTime = 2.0
          KindOf = VEHICLE SELECTABLE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 20.0
          End
          Behavior = SupplyTruckAIUpdate ModuleTag_03
            MaxBoxes = 1
            SupplyCenterActionDelay = 150
            SupplyWarehouseActionDelay = 150
          End
          Locomotor = SET_NORMAL AnimLoco
        End
        """.trimIndent()
    )
    val weapons = IniParser.parse(
        """
        Weapon AnimGun
          PrimaryDamage = 10.0
          AttackRange = 150.0
          DamageType = ARMOR_PIERCING
          DelayBetweenShots = 1000
          WeaponSpeed = 1000
        End
        """.trimIndent()
    )
    val locos = IniParser.parse(
        """
        Locomotor AnimLoco
          Speed = 30
        End
        Locomotor AnimTruckLoco
          Speed = 60
        End
        """.trimIndent()
    )
    val gameData = IniParser.parse(
        """
        GameData
          DefaultStartingCash = 10000
          ValuePerSupplyBox = 75
        End
        """.trimIndent()
    )
    val commandSets = IniParser.parse(
        """
        CommandSet AnimFactoryCommandSet
          1 = Command_BuildAnimTank
        End
        CommandSet AnimAiFactoryCommandSet
          1 = Command_BuildAnimAiHauler
        End
        """.trimIndent()
    )
    val buttons = IniParser.parse(
        """
        CommandButton Command_BuildAnimTank
          Command = UNIT_BUILD
          Object = AnimTank
        End
        CommandButton Command_BuildAnimAiHauler
          Command = UNIT_BUILD
          Object = AnimAiHauler
        End
        """.trimIndent()
    )
    return TemplateDb.fromDocuments(
        listOf(objects), weapons, null, locos, gameData, commandSets, listOf(buttons)
    )
}

private fun testSnapshotAnimationState() {
    val db = snapshotAnimDb()
    val humanSide = GameSession.SideConfig(
        playerName = "Human", factionLabel = "Test",
        commandCenterTemplate = "AnimCC", factoryTemplate = "AnimFactory",
        supplyTemplate = "AnimSupply", haulerTemplate = "AnimHauler",
        supplySideDyMilli = 90_000L
    )
    val aiSide = GameSession.SideConfig(
        playerName = "CPU", factionLabel = "Test",
        commandCenterTemplate = "AnimAiCC", factoryTemplate = "AnimAiFactory",
        supplyTemplate = "AnimAiSupply", haulerTemplate = "AnimAiHauler",
        supplySideDyMilli = -90_000L
    )
    val s = GameSession(
        db = db,
        world = SimWorld(ZhMap.parse(Fixtures.mapFile())),
        passability = null,
        humanSide = humanSide,
        aiSide = aiSide,
        starts = listOf(100_000L to 100_000L, 400_000L to 100_000L),
        maxTicks = 60_000
    )
    // Rest state: nothing moves, nothing has fired, no targets.
    val rest = s.snapshot()
    val restCc = rest.entities.first { it.id == s.humanBaseIds[0] }
    Check.isTrue("snap16.rest.notMoving", !restCc.moving)
    Check.eq("snap16.rest.speed", 0L, restCc.speedMilliPerTick)
    Check.eq("snap16.rest.lastFired", -1, restCc.lastFiredTick)
    Check.eq("snap16.rest.target", null, restCc.targetXMilli)

    // Produce a tank and send it across the map: it must report
    // movement + speed, then (attack-moving into the AI base) a
    // last-fired tick matching the kernel's Fire event and a live
    // target position.
    val factoryId = s.humanBaseIds[1]
    Check.isTrue("snap16.produce", s.enqueueProduction(factoryId, "AnimTank"))
    repeat(200) { s.step() }
    val tank = s.sim.combatUnitsOf(s.human.id).single()
    Check.eq("snap16.attackMove", 1, s.orderAttackMove(listOf(tank.id), 400_000L, 100_000L))
    var firedTick = -1
    var steps = 0
    while (firedTick < 0 && steps < 4000) {
        s.step()
        steps++
        val fire = s.sim.events.filterIsInstance<SimEvent.Fire>().lastOrNull { it.shooterId == tank.id }
        if (fire != null) firedTick = fire.tick
    }
    Check.isTrue("snap16.fired (steps=$steps)", firedTick >= 0)
    val snap = s.snapshot()
    val view = snap.entities.first { it.id == tank.id }
    Check.eq("snap16.lastFiredTick", firedTick, view.lastFiredTick)
    Check.isTrue("snap16.hasTarget", view.targetXMilli != null && view.targetYMilli != null)
    // Movement state: order a fresh move and confirm across two
    // snapshots straddling sim steps.
    Check.eq("snap16.moveOrder", 1, s.orderMove(listOf(tank.id), 100_000L, 300_000L))
    s.snapshot()
    repeat(5) { s.step() }
    val movingSnap = s.snapshot()
    val movingView = movingSnap.entities.first { it.id == tank.id }
    Check.isTrue("snap16.moving", movingView.moving)
    Check.isTrue("snap16.speedPositive", movingView.speedMilliPerTick > 0L)
}
