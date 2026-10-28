package zhe.test

import zhe.render3d.FrameStats
import zhe.render3d.InstanceBatchPlanner
import zhe.render3d.UnitPose
import zhe.w3d.Vec3
import kotlin.math.abs

/**
 * Slice 14: the instanced unit draw plan + frame stats.
 *
 * The planner contract under test is the performance claim itself:
 * a plan is geometry-free (template keys + matrices + tints only),
 * grouping is exact, and a position-only change between two plans
 * demands ZERO new geometry uploads — the property the GL layer's
 * once-per-template VBO cache relies on.
 */
fun testInstanceBatching() {
    fun near(name: String, expected: Float, actual: Float) {
        Check.isTrue(name, abs(expected - actual) < 1e-5f)
    }

    // ---- grouping: batches in first-appearance order, poses kept in order
    val poses = listOf(
        UnitPose("TankA", Vec3(10f, 20f, 3f), 0f),
        UnitPose("TankB", Vec3(1f, 2f, 0f), (Math.PI / 2).toFloat()),
        UnitPose("TankA", Vec3(30f, 40f, 5f), Math.PI.toFloat(), tint = 0x3D6DB5)
    )
    val plan = InstanceBatchPlanner.plan(poses)
    Check.eq("inst.batchCount", 2, plan.size)
    Check.eq("inst.batchOrder", listOf("TankA", "TankB"), plan.map { it.templateKey })
    Check.eq("inst.tankA.count", 2, plan[0].instances.size)
    Check.eq("inst.tankB.count", 1, plan[1].instances.size)
    Check.eq("inst.totalInstances", 3, InstanceBatchPlanner.totalInstances(plan))

    // ---- matrices: translation(position) * rotationZ(facing)
    val a0 = plan[0].instances[0].matrix
    Check.eq("inst.a0.origin", Vec3(10f, 20f, 3f), a0.transformPoint(Vec3(0f, 0f, 0f)))
    Check.eq("inst.a0.facing0", Vec3(1f, 0f, 0f), a0.transformDirection(Vec3(1f, 0f, 0f)))
    val b0 = plan[1].instances[0].matrix
    Check.eq("inst.b0.origin", Vec3(1f, 2f, 0f), b0.transformPoint(Vec3(0f, 0f, 0f)))
    val bDir = b0.transformDirection(Vec3(1f, 0f, 0f))
    near("inst.b0.facingX", 0f, bDir.x)
    near("inst.b0.facingY", 1f, bDir.y)
    // Composition order: a model-space point is rotated first, then moved.
    val bPoint = b0.transformPoint(Vec3(1f, 0f, 0f))
    near("inst.b0.pointX", 1f, bPoint.x)
    near("inst.b0.pointY", 3f, bPoint.y)
    // Second TankA instance kept its own pose (order preserved).
    Check.eq("inst.a1.origin", Vec3(30f, 40f, 5f), plan[0].instances[1].matrix.transformPoint(Vec3(0f, 0f, 0f)))

    // ---- tint: default is the white identity; a set tint passes through
    Check.eq("inst.tint.default", UnitPose.WHITE_TINT, plan[0].instances[0].tint)
    Check.eq("inst.tint.passthrough", 0x3D6DB5, plan[0].instances[1].tint)

    // ---- geometry demand: keys only; a position-only change demands nothing new
    Check.eq("inst.requiredGeometry", setOf("TankA", "TankB"), InstanceBatchPlanner.requiredGeometry(plan))
    val moved = InstanceBatchPlanner.plan(
        listOf(
            UnitPose("TankA", Vec3(-5f, 99f, 1f), 0.7f),
            UnitPose("TankB", Vec3(50f, 2f, 0f), 0f),
            UnitPose("TankA", Vec3(31f, 41f, 5f), 2.9f, tint = 0x102030)
        )
    )
    Check.eq(
        "inst.moved.requiredGeometry",
        InstanceBatchPlanner.requiredGeometry(plan),
        InstanceBatchPlanner.requiredGeometry(moved)
    )
    Check.isTrue(
        "inst.moved.noNewGeometry",
        InstanceBatchPlanner.newGeometryKeys(moved, InstanceBatchPlanner.requiredGeometry(plan)).isEmpty()
    )
    Check.eq(
        "inst.partialUpload",
        setOf("TankB"),
        InstanceBatchPlanner.newGeometryKeys(plan, setOf("TankA"))
    )
    // The moved plan's packed instance data differs (matrices moved) at equal size.
    val packedA = InstanceBatchPlanner.packInstances(plan[0])
    val packedMoved = InstanceBatchPlanner.packInstances(moved[0])
    Check.eq("inst.packed.sameSize", packedA.size, packedMoved.size)
    Check.isTrue("inst.packed.differs", !packedA.contentEquals(packedMoved))

    // ---- packing layout: 20 floats/instance, matrix column-major, tint at offset 16, tread at 19
    val single = InstanceBatchPlanner.plan(listOf(UnitPose("TankA", Vec3(5f, 6f, 7f), 0f, tint = 0x3D6DB5)))
    val packed = InstanceBatchPlanner.packInstances(single[0])
    Check.eq("inst.packed.size", InstanceBatchPlanner.INSTANCE_FLOATS, packed.size)
    near("inst.packed.m00", 1f, packed[0])
    near("inst.packed.col3x", 5f, packed[12])
    near("inst.packed.col3y", 6f, packed[13])
    near("inst.packed.col3z", 7f, packed[14])
    near("inst.packed.col3w", 1f, packed[15])
    near("inst.packed.tintR", 0x3D / 255f, packed[InstanceBatchPlanner.TINT_OFFSET])
    near("inst.packed.tintG", 0x6D / 255f, packed[InstanceBatchPlanner.TINT_OFFSET + 1])
    near("inst.packed.tintB", 0xB5 / 255f, packed[InstanceBatchPlanner.TINT_OFFSET + 2])
    Check.eq("inst.instanceBytes", 80, InstanceBatchPlanner.INSTANCE_BYTES)

    // ---- empty input
    Check.isTrue("inst.empty.plan", InstanceBatchPlanner.plan(emptyList()).isEmpty())
    Check.isTrue(
        "inst.empty.geometry",
        InstanceBatchPlanner.requiredGeometry(emptyList()).isEmpty()
    )

    // ---- frame stats: accumulation, last-frame values, FPS window math
    val stats = FrameStats()
    Check.eq("stats.fps.none", 0.0, stats.fps())
    Check.eq("stats.frames.none", 0L, stats.frames)
    val t0 = 1_000_000_000L
    val step = 16_666_666L // ~60 fps
    for (i in 0 until 61) {
        stats.onFrame(t0 + i * step, triangles = 100 + i, drawCalls = 5, uploadCalls = 1, uploadBytes = 2048)
    }
    Check.eq("stats.frames", 61L, stats.frames)
    Check.eq("stats.lastTriangles", 160, stats.lastTriangles)
    Check.eq("stats.lastDrawCalls", 5, stats.lastDrawCalls)
    Check.eq("stats.lastUploadCalls", 1, stats.lastUploadCalls)
    Check.eq("stats.lastUploadBytes", 2048L, stats.lastUploadBytes)
    Check.eq("stats.totalUploadBytes", 61L * 2048, stats.totalUploadBytes)
    Check.isTrue("stats.fps.60", abs(stats.fps() - 60.0) < 0.5)
    Check.isTrue("stats.summary.fps", stats.summary().contains("fps"))
    Check.isTrue("stats.summary.tris", stats.summary().contains("160"))
    Check.eq("stats.format.bytes", "512 B", FrameStats.formatBytes(512))
    Check.eq("stats.format.kb", "2.0 KB", FrameStats.formatBytes(2048))
}
