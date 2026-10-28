package zhe.render3d

import zhe.w3d.Vec3

/**
 * Slice 14: the pure draw plan for dynamic units — per-template
 * instancing. The slice-12 game screen rebuilt EVERY dynamic
 * triangle on the CPU for every snapshot (`transformTris` over each
 * unit's full model) and re-uploaded the whole soup to the GPU on
 * every display frame; the owner's device verdict was "it works,
 * with lots of lag and heaviness". This planner is the geometry-free
 * replacement contract:
 *
 * - A [UnitPose] is all the per-frame information a unit contributes:
 *   which template's geometry it uses, where it stands, which way it
 *   faces, and an optional house tint multiplier. No triangles.
 * - [InstanceBatchPlanner.plan] groups poses by template (first-
 *   appearance order, pose order kept inside a batch) and composes
 *   each instance's model matrix — `translation(position) *
 *   rotationZ(facing)`, the same composition the slice-12 path used.
 * - The plan names the geometry it needs ([requiredGeometry]) and
 *   nothing else. Geometry upload is a once-per-template decision the
 *   GL layer makes with [newGeometryKeys]: when only positions move,
 *   the answer is the empty set — provable here, on the JVM, without
 *   a GPU.
 *
 * Per-frame GPU traffic under this contract is instance data only:
 * [INSTANCE_FLOATS] floats per unit (a 4x4 model matrix + tint RGB),
 * packed by [packInstances] in the exact layout the GL layer uploads.
 * The model-space geometry itself keeps its per-mesh tints (the
 * slice-12 path silently dropped [RenderTri.tint] in `transformTris`;
 * instancing never transforms the geometry, so the tint survives).
 *
 * Animation readiness: everything per-frame lives in the instance
 * stream, everything static lives in the template geometry. Slice 16
 * realized exactly that: articulated parts arrive as extra poses
 * carrying a [UnitPose.partMatrix], grouped under their own part
 * geometry keys, at the same per-instance cost.
 */
class UnitPose(
    /** Geometry identity: the unit's template name (the GL layer resolves it to model data). */
    val templateKey: String,
    /** Full-grid world position of the model's origin (grounded on the heightfield). */
    val position: Vec3,
    /** Presentation facing, radians about +Z from +X. */
    val facingRad: Float,
    /**
     * Per-instance multiplicative house tint (RGB in the low 24 bits;
     * alpha ignored). Multiplies the geometry's own per-mesh tint in
     * the shader. [WHITE_TINT] is the identity — the sim's snapshot
     * carries no per-player colors yet, so callers pass white until
     * it does; the plumbing is here for when it is needed.
     */
    val tint: Int = WHITE_TINT,
    /**
     * Slice 16: an optional extra transform applied in MODEL space
     * after the unit's placement — the articulated-part deviation
     * (`posedWorld x inverse(bindWorld)` of the part's pivot, from
     * [UnitPoseComposer]). The instance matrix becomes
     * `translation(position) * rotationZ(facing) * partMatrix`, so a
     * turret/barrel/rotor part streams as just another instance of
     * its own static part geometry (keyed `template#part<pivot>` in
     * [templateKey]) at the same 19 floats. Null = the whole unit's
     * bind-pose body, exactly the slice-14 behavior.
     */
    val partMatrix: Mat4? = null,
    /**
     * Slice 27: tread-scroll UV offset in [0, 1) for tracked units —
     * the presentation channel that replaces wheel spin for vehicles
     * whose motion is a scrolling track texture. Computed by the
     * caller from distance travelled
     * ([UnitPoseComposer.treadOffset]). Slice 28: the offset is now
     * PACKED into the instance stream (at
     * [InstanceBatchPlanner.TREAD_OFFSET]) and the GL layer applies
     * it to the U coordinate of tread-flagged vertices only (see
     * [RenderTri.tread]) — the triangle soup no longer hides which
     * triangles are tracks. 0 = no scroll (the slice-14 behavior for
     * every existing caller).
     */
    val treadScrollUv: Float = 0f
) {
    companion object {
        const val WHITE_TINT: Int = 0xFFFFFF
    }
}

/** One unit's worth of per-frame draw data: a model matrix + tint. */
class UnitInstance(
    /** Model matrix: `translation(position) * rotationZ(facing)`. */
    val matrix: Mat4,
    /** House tint multiplier, RGB in the low 24 bits. */
    val tint: Int,
    /** Slice 28: tread-scroll UV offset carried from the pose (0 for non-tracked units). */
    val treadScrollUv: Float = 0f
)

/** All instances that share one template's geometry — one GPU batch. */
class InstanceBatch(
    val templateKey: String,
    val instances: List<UnitInstance>
)

object InstanceBatchPlanner {

    /** Floats per instance in the packed layout: mat4 (16) + tint RGB (3) + tread scroll (1). */
    const val INSTANCE_FLOATS = 20

    /** Float offset of the tint RGB triple inside one packed instance. */
    const val TINT_OFFSET = 16

    /** Slice 28: float offset of the tread-scroll UV offset inside one packed instance. */
    const val TREAD_OFFSET = 19

    /** Bytes per instance in the packed layout (uploaded per frame). */
    const val INSTANCE_BYTES = INSTANCE_FLOATS * 4

    /**
     * Group [poses] by template and compose instance matrices.
     * Batch order is first-appearance order of the template keys —
     * deterministic for a given pose list.
     */
    fun plan(poses: List<UnitPose>): List<InstanceBatch> {
        if (poses.isEmpty()) return emptyList()
        val byKey = LinkedHashMap<String, MutableList<UnitInstance>>()
        for (pose in poses) {
            var matrix = Mat4.translation(pose.position) * Mat4.rotationZ(pose.facingRad)
            if (pose.partMatrix != null) matrix = matrix * pose.partMatrix
            byKey.getOrPut(pose.templateKey) { mutableListOf() } +=
                UnitInstance(matrix, pose.tint, pose.treadScrollUv)
        }
        return byKey.map { (key, instances) -> InstanceBatch(key, instances) }
    }

    /** The geometry keys a plan draws — the plan's complete upload demand. */
    fun requiredGeometry(plan: List<InstanceBatch>): Set<String> =
        plan.mapTo(LinkedHashSet()) { it.templateKey }

    /**
     * Geometry keys in [plan] that are not in [alreadyUploaded] yet.
     * This is the GL layer's upload decision, verbatim: a non-empty
     * result is the only circumstance under which unit geometry may
     * be uploaded. Position/facing/tint changes never appear here.
     */
    fun newGeometryKeys(plan: List<InstanceBatch>, alreadyUploaded: Set<String>): Set<String> =
        requiredGeometry(plan) - alreadyUploaded

    /** Total unit instances across all batches of a plan. */
    fun totalInstances(plan: List<InstanceBatch>): Int = plan.sumOf { it.instances.size }

    /**
     * Pack one batch's instances into the GL instance-buffer layout:
     * per instance, the model matrix in COLUMN-major order (GL's
     * native layout for attribute matrices; [Mat4] stores row-major,
     * so this transposes), then the tint as RGB floats in 0..1.
     * Stride is [INSTANCE_FLOATS] floats; the tint sits at
     * [TINT_OFFSET].
     */
    fun packInstances(batch: InstanceBatch): FloatArray {
        val out = FloatArray(batch.instances.size * INSTANCE_FLOATS)
        var o = 0
        for (inst in batch.instances) {
            val m = inst.matrix.m
            for (col in 0..3) {
                for (row in 0..3) {
                    out[o++] = m[row * 4 + col]
                }
            }
            out[o++] = ((inst.tint shr 16) and 0xFF) / 255f
            out[o++] = ((inst.tint shr 8) and 0xFF) / 255f
            out[o++] = (inst.tint and 0xFF) / 255f
            out[o++] = inst.treadScrollUv
        }
        return out
    }
}
