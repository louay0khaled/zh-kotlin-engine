package zhe.render3d

import zhe.w3d.Vec3
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Stage 4 slice 16 — live unit animation: the measured rig model, the
 * clip classification, and the pose composer that feeds slice 14's
 * instanced planner.
 *
 * WHAT THE DATA ACTUALLY CONTAINS (measured 2026-10-24 over the full
 * 8,889-file merged W3D corpus; census scripts and outputs in the
 * slice-16 working notes): of the 245 production-graph templates (+2
 * haulers), 240 resolve to a model and only 60 carry an animation for
 * their own hierarchy — and every one of those 60 is a SINGLE
 * mechanism clip embedded in the model file itself, named after the
 * hierarchy. A header scan of all 8,889 files proves the headline
 * ground vehicles (AVLeopard/AVHummer/UVLiteTank/NVBtMstr/NVDragon/
 * UVQuadCann guns/AVTomahawk/UVTechTrck/UVRockBug/UVScudLchr…)
 * have NO animation chunk anywhere in the corpus: retail moves them
 * PROCEDURALLY — turret traverse/elevation toward the target, wheel
 * rotation, tread scroll. Infantry are *_SKN skin files whose motion
 * lives in the 21 compressed clips of slice 8; vertex skinning is
 * not implemented, so infantry stay in bind pose (documented limit).
 *
 * So this slice implements exactly the three motion sources the data
 * supports, and invents nothing:
 *
 * 1. EMBEDDED MECHANISM CLIPS, classified from their own key data
 *    (see [classifyClip]): seamless cycles that are not weapon
 *    barrels loop forever ([ClipKind.AMBIENT] — Chinook/Comanche
 *    rotors, Overlord/QuadCannon radar dishes, the Sentry sweep);
 *    a seamless cycle on BARREL* pivots only advances while the
 *    unit fired recently ([ClipKind.FIRE_SPIN] — the Gattling
 *    Tank's spinning barrel); anything whose end pose does not
 *    return near its start is a one-shot whose trigger the kernel
 *    does not model ([ClipKind.UNTRIGGERED] — the Nuke Cannon's
 *    deployment sequence) and is held at bind pose.
 * 2. TURRET AIMING: pivots named TURRET / TURRETnn / TURRETUPnn /
 *    DUM_TURRET whose subtree carries a weapon pivot are yaw joints;
 *    their TURRETEL* descendants above a barrel/muzzle are pitch
 *    joints. The renderer eases them toward the snapshot's target
 *    direction (see [UnitPoseComposer]) — the retail behavior.
 * 3. WHEELS (slice 27): TIREnn / WHEEL* pivots are articulation
 *    joints of their own ([UnitRig.wheelJoints]); the composer
 *    rotates them about the world axle (+Y in model space) through
 *    the same bind-conjugation machinery as turret pitch, so the
 *    spin is correct for any bind orientation the data carries.
 *    The SIGN is proven, not assumed: a positive rotation about +Y
 *    moves the wheel's top toward +X, the model's forward — so
 *    `wheelAngle = distance / radius` with forward distance rolls
 *    the wheel forward. Each joint's radius is MEASURED at rig
 *    build from its subtree meshes' bind-pose extents
 *    ([UnitRig.wheelRadius]). TREAD SCROLL: tracked vehicles have
 *    no wheel pivots to spin — their motion is a UV offset over
 *    the track texture, carried as a presentation channel on the
 *    pose ([zhe.render3d.UnitPose.treadScrollUv], computed by
 *    [UnitPoseComposer.treadOffset]); the instanced program's
 *    packed format is unchanged and the GL layer applies the
 *    offset when app integration lands.
 *
 * THE RIG: a model's meshes are partitioned by their nearest
 * ARTICULATED ancestor pivot (a yaw/pitch joint or a clip-animated
 * pivot): [RigPart]s. Part geometry is built ONCE per template from
 * the part's meshes only, in ordinary BIND MODEL space (see
 * [buildModelRenderData]'s `onlyMeshes`) — the same space slice
 * 14's whole-model geometry lives in. Per frame, [UnitPoseComposer]
 * produces one DELTA matrix per part (`posedWorld x
 * inverse(bindWorld)`): applied to the part's bind-space vertices
 * it lands them exactly where the posed model puts them, and the
 * planner streams each part as one more 19-float instance of its
 * own geometry. Vertex work per frame stays zero; the per-frame
 * byte cost is 76 B x (units + parts), measured in the README
 * against slice 14's ~3 KB scenario figure.
 */
enum class ClipKind {
    /** Seamless cycle, loops unconditionally (rotors, radar dishes, sweeps). */
    AMBIENT,

    /** Seamless cycle on weapon-barrel pivots: phase advances only while the unit fired recently. */
    FIRE_SPIN,

    /**
     * One-shot sequence: plays ONCE from its trigger, then the pose
     * returns to the ambient/state clip. Slice 16 held these at bind
     * pose because their trigger was unmodeled; slice 28 wires the
     * trigger through [OneShotClipPlayer] — the classification (a
     * non-cycle clip) is unchanged, only the playback is new.
     */
    UNTRIGGERED
}

/**
 * Slice 28: event-driven one-shot clip playback. A one-shot is
 * TRIGGERED at a presentation event (a weapon fired, a state entry,
 * a death); it then plays once at the clip's own authored frame
 * rate and, when its frames run out, control returns to whatever
 * ambient/state clip the caller loops underneath. Triggering again
 * while one plays RESTARTS it only when [restart] is set — a firing
 * unit re-fires every few ticks and its muzzle/recoil clip should
 * restart, while a deployment should not be interrupted by a
 * second event of the same kind; the caller picks per trigger.
 *
 * Pure presentation state (seconds from the caller's frame clock);
 * nothing here touches the sim.
 */
class OneShotClipPlayer {
    /** The clip currently playing, or null when no one-shot is active. */
    var activeClip: W3dAnimation? = null
        private set

    /** Playback direction: -1 for ONCE_BACKWARDS clips, +1 otherwise. */
    private var direction = 1
    private var startSec = 0.0

    /** True while a one-shot is within its frame range at [nowSec]. */
    fun isActive(nowSec: Double): Boolean {
        val clip = activeClip ?: return false
        val e = elapsedFrames(nowSec)
        return e >= 0f && e < clip.numFrames
    }

    /** Start [clip] at [nowSec] (authored mode: ONCE / ONCE_BACKWARDS / anything else plays forward once). */
    fun trigger(clip: W3dAnimation, animationMode: String?, nowSec: Double, restart: Boolean = true) {
        if (activeClip != null && !restart && activeClip !== clip) return
        activeClip = clip
        direction = if (animationMode?.contains("BACKWARDS", ignoreCase = true) == true) -1 else 1
        startSec = nowSec
    }

    /** Cancel the active one-shot (the unit died, the state was forced). */
    fun clear() {
        activeClip = null
    }

    private fun elapsedFrames(nowSec: Double): Float {
        val clip = activeClip ?: return 0f
        val rate = if (clip.frameRate > 0) clip.frameRate else 30
        return ((nowSec - startSec) * rate).toFloat()
    }

    /**
     * The frame to pose [activeClip] at [nowSec], or null when no
     * one-shot is active or it has finished (the caller then poses
     * its ambient/state clip). Sampling is NOT looped: the frame
     * clamps inside the clip's range and the shot ends exactly at
     * its last frame.
     */
    fun frameAt(nowSec: Double): Float? {
        val clip = activeClip ?: return null
        val elapsed = elapsedFrames(nowSec)
        if (elapsed < 0f) return if (direction < 0) (clip.numFrames - 1).toFloat() else 0f
        if (elapsed >= clip.numFrames) {
            activeClip = null
            return null
        }
        return if (direction < 0) {
            (clip.numFrames - 1) - elapsed
        } else {
            elapsed
        }
    }
}

/** One draw partition of a rigged model: the meshes owned by one articulated pivot (or the body). */
class RigPart(
    /** The articulated pivot this part hangs on; -1 = the body (everything unarticulated). */
    val pivotIndex: Int,
    /** Mesh full names (uppercase "CONTAINER.MESH") whose nearest articulated ancestor is [pivotIndex]. */
    val meshNames: Set<String>
)

/**
 * A model's animation rig: its draw partition, its turret joints, and
 * its embedded mechanism clip with its measured classification.
 * Built once per template from the extracted model (+ the model's
 * own embedded animation when one matches the hierarchy).
 */
class UnitRig(
    val parts: List<RigPart>,
    /** Turret yaw joints (pivot indices), in pivot order. */
    val yawJoints: List<Int>,
    /** Turret pitch joints (TURRETEL* descendants of a yaw joint, above a weapon pivot). */
    val pitchJoints: List<Int>,
    /** The model's embedded same-hierarchy animation, or null when it carries none. */
    val clip: W3dAnimation?,
    /** [classifyClip]'s verdict for [clip]; null exactly when [clip] is null. */
    val clipKind: ClipKind?,
    /** Pivots the clip animates (its channels' pivots). */
    val clipJoints: Set<Int>,
    /** Bind-pose world matrices of every articulated pivot (yaw/pitch/clip), for part math + aiming. */
    val jointBindWorld: Map<Int, Mat4>,
    /** Bind-pose world rotations (quaternions) of every articulated pivot, for aim deltas. */
    val jointBindWorldQuat: Map<Int, Quat>,
    /** Slice 27: wheel joints (TIREnn / WHEEL* pivots) — they spin about the world +Y axle. */
    val wheelJoints: List<Int> = emptyList(),
    /** Slice 27: per-wheel-joint radius measured from subtree mesh extents (bind pose, world units). */
    val wheelRadius: Map<Int, Float> = emptyMap()
) {
    /** The body part (meshes with no articulated ancestor), when the model has any. */
    val bodyPart: RigPart? get() = parts.firstOrNull { it.pivotIndex < 0 }

    /** Slice 28: the rig's one-shot clip (an embedded non-cycle clip), or null when the clip loops or is absent. */
    val oneShotClip: W3dAnimation? get() = if (clipKind == ClipKind.UNTRIGGERED) clip else null

    /** The articulated parts (each becomes its own instanced geometry). */
    val movingParts: List<RigPart> get() = parts.filter { it.pivotIndex >= 0 }

    /** True when the articulated path has anything to draw beyond the bind-pose body. */
    val hasArticulation: Boolean get() = movingParts.isNotEmpty()

    /** Geometry key the planner/GL layer uses for one part of [templateKey]. */
    fun partKey(templateKey: String, pivotIndex: Int): String =
        if (pivotIndex < 0) "$templateKey#body" else "$templateKey#part$pivotIndex"

    /** Bind-pose world height of a joint (the turret's height above the model origin), 0 when unknown. */
    fun bindWorldZ(pivotIndex: Int): Float = jointBindWorld[pivotIndex]?.m?.get(11) ?: 0f

    companion object {

        private val TURRET_NUM = Regex("TURRET\\d+")
        private val TURRETUP_NUM = Regex("TURRETUP\\d+")
        private val TURRETEL_NUM = Regex("TURRETEL\\d*")
        private val TIRE_NUM = Regex("TIRE\\d+")

        /** Weapon-mount pivot name prefixes, as authored across the corpus. */
        private val WEAPON_PREFIXES = listOf("BARREL", "MUZZLE", "WEAPON", "MISSILE", "MISSLERACK", "FIREPOINT")

        /** Turret yaw-joint names, as authored: TURRET, TURRETnn, TURRETUPnn, DUM_TURRET. */
        fun isYawJointName(upperName: String): Boolean =
            upperName == "TURRET" || upperName == "DUM_TURRET" ||
                TURRET_NUM.matches(upperName) || TURRETUP_NUM.matches(upperName)

        /** Turret pitch-joint names, as authored: TURRETEL, TURRETELnn. */
        fun isPitchJointName(upperName: String): Boolean = TURRETEL_NUM.matches(upperName)

        /** Wheel-joint names, as authored: TIREnn, plus the WHEEL* family. */
        fun isWheelJointName(upperName: String): Boolean =
            TIRE_NUM.matches(upperName) || upperName.startsWith("WHEEL")

        private fun isWeaponish(upperName: String): Boolean =
            WEAPON_PREFIXES.any { upperName.startsWith(it) }

        /**
         * Classify [clip] from its own key data. A channel is a
         * seamless cycle when its end pose is close to its start pose
         * RELATIVE to how far it travels: `gap <= max(eps, 25% of
         * path)`, with the path measured by dense sampling (the
         * slice-8 sampler interpolates the wrap segment, so a spin
         * channel's keys need not end where they started — a 348°
         * spin measures a 12° gap over a ~348° path). A clip is a
         * cycle when every channel is. Cycles on BARREL* pivots are
         * [ClipKind.FIRE_SPIN]; other cycles are [ClipKind.AMBIENT];
         * non-cycles are [ClipKind.UNTRIGGERED].
         */
        fun classifyClip(model: W3dModel, clip: W3dAnimation): ClipKind {
            val scratch = FloatArray(4)
            val scratchPrev = FloatArray(4)
            for (c in clip.channels) {
                val first = c.keyFrames.first()
                val last = c.keyFrames.last()
                c.sample(first.toFloat(), false, clip.numFrames, scratch)
                val startPose = scratch.copyOf(c.vecLen)
                c.sample(last.toFloat(), false, clip.numFrames, scratch)
                val endPose = scratch.copyOf(c.vecLen)
                // Dense path: sum of per-frame pose distances.
                var path = 0f
                c.sample(first.toFloat(), false, clip.numFrames, scratchPrev)
                var f = first + 1
                while (f <= last) {
                    c.sample(f.toFloat(), false, clip.numFrames, scratch)
                    path += poseDistance(c, scratchPrev, scratch)
                    scratchPrev.copyFrom(scratch)
                    f++
                }
                val gap = poseDistance(c, startPose, endPose)
                val eps = if (c.type == AnimChannelType.QUATERNION) GAP_EPS_RAD else GAP_EPS_TRANS
                if (gap > maxOf(eps, GAP_PATH_RATIO * path)) return ClipKind.UNTRIGGERED
            }
            val joints = clip.channels.map { it.pivot }.toSet()
            val allBarrels = joints.isNotEmpty() && joints.all {
                (model.pivots.getOrNull(it)?.name ?: "").uppercase().startsWith("BARREL")
            }
            return if (allBarrels) ClipKind.FIRE_SPIN else ClipKind.AMBIENT
        }

        private fun FloatArray.copyFrom(o: FloatArray) {
            for (i in indices) this[i] = o[i]
        }

        /** Pose distance between two sampled channel values (angle for quaternions, |delta| for translations). */
        private fun poseDistance(c: W3dAnimChannel, a: FloatArray, b: FloatArray): Float =
            if (c.type == AnimChannelType.QUATERNION && c.vecLen == 4) {
                val qa = Quat(a[0], a[1], a[2], a[3]).normalized()
                val qb = Quat(b[0], b[1], b[2], b[3]).normalized()
                val d = abs(qa.dot(qb)).coerceIn(0f, 1f)
                2f * acos(d)
            } else {
                var s = 0f
                for (i in 0 until c.vecLen) s += abs(b[i] - a[i])
                s
            }

        /** Quaternion gap tolerated outright for a cycle (rad, ~5.7°): sweeps that nearly close. */
        const val GAP_EPS_RAD = 0.10f

        /** Translation gap tolerated outright for a cycle (world units). */
        const val GAP_EPS_TRANS = 0.25f

        /** A channel also cycles when its end gap is at most this fraction of its traveled path. */
        const val GAP_PATH_RATIO = 0.25f

        /**
         * Build the rig for [model] and its embedded [clip] (already
         * selected by the caller as the same-hierarchy animation of
         * the model file, or null). Pure data work: joint detection
         * from pivot names + subtree contents, the mesh partition,
         * bind world transforms, and the clip classification.
         */
        fun build(model: W3dModel, clip: W3dAnimation?): UnitRig {
            val pivots = model.pivots
            val n = pivots.size
            // Children index + ancestor walk (parent -1 or self = root).
            val children = Array(n) { mutableListOf<Int>() }
            for (i in 0 until n) {
                val p = pivots[i].parent
                if (p in 0 until n && p != i) children[p] += i
            }
            fun descendants(root: Int): Set<Int> {
                val out = HashSet<Int>()
                val stack = ArrayDeque<Int>()
                stack.add(root)
                while (stack.isNotEmpty()) {
                    val cur = stack.removeLast()
                    if (out.add(cur)) for (c in children[cur]) stack.add(c)
                }
                return out
            }
            fun ancestors(idx: Int): List<Int> {
                val out = ArrayList<Int>()
                var cur = pivots[idx].parent
                var guard = 0
                while (cur in 0 until n && cur != out.lastOrNull() && guard++ <= n) {
                    out += cur
                    if (pivots[cur].parent == cur) break
                    cur = pivots[cur].parent
                }
                return out
            }
            fun upper(i: Int): String = pivots[i].name.uppercase()

            // Mesh pivots per subtree root, for the has-geometry test.
            val meshPivots = model.pivotOfMesh.values.toSet()

            val yawJoints = (0 until n).filter { i ->
                isYawJointName(upper(i)) && descendants(i).any { d ->
                    isWeaponish(upper(d)) || d in meshPivots
                }
            }
            val yawSet = yawJoints.toSet()
            val pitchJoints = (0 until n).filter { i ->
                isPitchJointName(upper(i)) &&
                    ancestors(i).any { it in yawSet } &&
                    descendants(i).any { d -> isWeaponish(upper(d)) }
            }
            // Slice 27: wheel joints. A wheel pivot only counts when
            // its subtree actually carries geometry (steering-only or
            // placeholder pivots without meshes would split parts for
            // nothing — the same test the yaw detection applies).
            val wheelJoints = (0 until n).filter { i ->
                isWheelJointName(upper(i)) && descendants(i).any { d -> d in meshPivots }
            }
            val usableClip = clip?.takeIf { it.channels.isNotEmpty() }
            val clipKind = usableClip?.let { classifyClip(model, it) }
            val clipJoints: Set<Int> = usableClip?.channels?.map { it.pivot }?.toSet() ?: emptySet()
            // An UNTRIGGERED (one-shot) clip's pivots DO articulate
            // since slice 28 — the one-shot player poses them when
            // the clip is triggered. Slice 16 excluded them because
            // nothing ever posed them, which would have split the
            // model into dozens of identity-delta parts (the Nuke
            // Cannon's deployment rig measures 25) for zero motion;
            // the parts are static geometry either way and their
            // deltas are identity until the shot fires, so the cost
            // is the same partition the clip always implied.
            val clipArticulation: Set<Int> = clipJoints
            val articulated: Set<Int> = yawSet + pitchJoints.toSet() + clipArticulation + wheelJoints.toSet()

            // Partition: each mesh belongs to its nearest articulated
            // ancestor (or itself); no articulated ancestor = body.
            // Skin meshes (absent from pivotOfMesh) stay in the body:
            // vertex skinning is not animated (documented limit).
            fun nearestArticulated(pivotIdx: Int): Int {
                var cur = pivotIdx
                var guard = 0
                while (cur in 0 until n && guard++ <= n) {
                    if (cur in articulated) return cur
                    val p = pivots[cur].parent
                    if (p == cur) break
                    cur = p
                }
                return -1
            }
            val byPart = LinkedHashMap<Int, MutableSet<String>>()
            for (mesh in model.meshes) {
                val pi = model.pivotOfMesh[mesh.fullName]
                val part = if (pi == null) -1 else nearestArticulated(pi)
                byPart.getOrPut(part) { LinkedHashSet() } += mesh.fullName
            }
            val parts = ArrayList<RigPart>()
            byPart[-1]?.let { parts += RigPart(-1, it) }
            for (p in byPart.keys.filter { it >= 0 }.sorted()) {
                parts += RigPart(p, byPart.getValue(p))
            }

            // Bind world matrices + world quaternions for articulated pivots.
            val bindWorld = model.pivotWorldMatrices()
            val worldQuat = arrayOfNulls<Quat>(n)
            for (i in 0 until n) {
                val p = pivots[i].parent
                worldQuat[i] = if (p in 0 until n && p != i && worldQuat[p] != null) {
                    (worldQuat[p]!! * pivots[i].rotation).normalized()
                } else {
                    pivots[i].rotation.normalized()
                }
            }
            val jointBindWorld = HashMap<Int, Mat4>()
            val jointBindWorldQuat = HashMap<Int, Quat>()
            for (j in articulated) {
                if (j in 0 until n) {
                    jointBindWorld[j] = bindWorld[j]
                    jointBindWorldQuat[j] = worldQuat[j] ?: Quat.IDENTITY
                }
            }
            // Slice 27: wheel radii, measured from the bind-pose
            // extents of each wheel joint's subtree meshes: the
            // farthest vertex distance from the joint's world centre
            // in the spin plane (XZ — the axle is +Y). Vertices are
            // pivot-local, so each is placed by its own pivot's bind
            // world matrix first.
            val wheelRadius = HashMap<Int, Float>()
            for (j in wheelJoints) {
                val centre = bindWorld[j].transformPoint(Vec3(0f, 0f, 0f))
                val subtree = descendants(j)
                var best = 0f
                for (mesh in model.meshes) {
                    val pi = model.pivotOfMesh[mesh.fullName] ?: continue
                    if (pi !in subtree) continue
                    val w = bindWorld[pi]
                    val pos = mesh.positions
                    var v = 0
                    while (v + 2 < pos.size) {
                        val p = w.transformPoint(Vec3(pos[v], pos[v + 1], pos[v + 2]))
                        val dx = p.x - centre.x
                        val dz = p.z - centre.z
                        val r = sqrt(dx * dx + dz * dz)
                        if (r > best) best = r
                        v += 3
                    }
                }
                if (best > 0f) wheelRadius[j] = best
            }
            return UnitRig(
                parts = parts,
                yawJoints = yawJoints,
                pitchJoints = pitchJoints,
                clip = usableClip,
                clipKind = clipKind,
                clipJoints = clipJoints,
                jointBindWorld = jointBindWorld,
                jointBindWorldQuat = jointBindWorldQuat,
                wheelJoints = wheelJoints,
                wheelRadius = wheelRadius
            )
        }
    }
}

/**
 * Composes a rigged unit's per-frame pose: the embedded clip (through
 * the slice-8 [Animator], delta-over-bind semantics) plus renderer
 * turret aiming, expressed as one relative matrix per part.
 *
 * Aiming math: the desired world rotation of a joint is
 * `R_aim x R_bind` — yaw is a rotation about the WORLD +Z axis
 * through the joint, pitch a rotation about the (already yawed) +Y
 * axis. Composing the joint's local delta as
 * `conj(W) x R_axis x W` with `W` the joint's BIND world rotation
 * produces exactly that world result, for any bind orientation the
 * data carries (most turret binds are identity; the Dragon Tank's
 * turret bind is a -90° X rotation and the Gattling's a 180° Z
 * rotation — both measured, both handled by this conjugation, and
 * the reason a naive "rotate about the pivot's local axis" would be
 * wrong). Because the conjugation uses each joint's own bind world
 * rotation, nested pitch joints compose correctly under a yawed
 * parent with no special cases.
 */
object UnitPoseComposer {

    private val WORLD_Z = Vec3(0f, 0f, 1f)
    private val WORLD_Y = Vec3(0f, 1f, 0f)

    /** Quaternion for a rotation of [angleRad] about [axis] (axis need not be normalized). */
    fun axisAngle(axis: Vec3, angleRad: Float): Quat {
        val len = sqrt(axis.x * axis.x + axis.y * axis.y + axis.z * axis.z)
        if (len < 1e-9f) return Quat.IDENTITY
        val s = sin(angleRad / 2f) / len
        return Quat(axis.x * s, axis.y * s, axis.z * s, kotlin.math.cos(angleRad / 2f))
    }

    private fun conjugate(q: Quat): Quat = Quat(-q.x, -q.y, -q.z, q.w)

    /** The local-space delta that rotates [joint] by [angleRad] about the world [axis]. */
    private fun localDelta(rig: UnitRig, joint: Int, axis: Vec3, angleRad: Float): Quat {
        val w = rig.jointBindWorldQuat[joint] ?: return Quat.IDENTITY
        return (conjugate(w) * axisAngle(axis, angleRad) * w).normalized()
    }

    /**
     * Wheel spin angle for a unit that travelled [distance] world
     * units with wheel radius [radius]: `distance / radius`, sign
     * positive = forward roll (see the slice-27 note in the file
     * header for the proof). 0 when the radius is unknown.
     */
    fun wheelAngle(distance: Float, radius: Float): Float =
        if (radius > 0f) distance / radius else 0f

    /**
     * Tread-scroll UV offset for a tracked unit that travelled
     * [distance] world units over a track texture that repeats every
     * [repeatLength] world units: the offset wraps into [0, 1).
     */
    fun treadOffset(distance: Float, repeatLength: Float): Float {
        if (repeatLength <= 0f) return 0f
        val r = (distance / repeatLength) % 1f
        return if (r < 0f) r + 1f else r
    }

    /**
     * The posed pivot list for one unit: the clip pose (when
     * [clipFrame] is non-null and the rig has a clip) with the
     * turret aim overrides applied on top — yaw [yawRad] about world
     * +Z for every yaw joint, elevation [pitchRad] (positive =
     * muzzle up) for every pitch joint, and (slice 27) wheel spin
     * [wheelAngleRad] about the world +Y axle for every wheel joint
     * (positive = forward roll; callers pass
     * [wheelAngle] of the distance travelled). Angles are
     * MODEL-space: 0 = the model's bind facing (+X).
     */
    fun posedPivots(
        model: W3dModel,
        rig: UnitRig,
        clipFrame: Float?,
        yawRad: Float,
        pitchRad: Float,
        wheelAngleRad: Float = 0f,
        clipLoop: Boolean = true
    ): List<W3dPivot> {
        val base = if (clipFrame != null && rig.clip != null) {
            Animator.posedPivots(model, rig.clip, clipFrame, loop = clipLoop)
        } else {
            model.pivots
        }
        if ((yawRad == 0f && pitchRad == 0f && wheelAngleRad == 0f) ||
            (rig.yawJoints.isEmpty() && rig.pitchJoints.isEmpty() && rig.wheelJoints.isEmpty())
        ) {
            return base
        }
        val yawSet = rig.yawJoints.toSet()
        val pitchSet = rig.pitchJoints.toSet()
        val wheelSet = rig.wheelJoints.toSet()
        val out = ArrayList<W3dPivot>(base.size)
        for ((i, p) in base.withIndex()) {
            val delta = when {
                i in yawSet && yawRad != 0f -> localDelta(rig, i, WORLD_Z, yawRad)
                i in pitchSet && pitchRad != 0f -> localDelta(rig, i, WORLD_Y, -pitchRad)
                i in wheelSet && wheelAngleRad != 0f -> localDelta(rig, i, WORLD_Y, wheelAngleRad)
                else -> null
            }
            out += if (delta == null) p else p.copy(rotation = (p.rotation * delta).normalized())
        }
        return out
    }

    /**
     * One delta matrix per moving part: `posedWorld(part) x
     * inverse(bindWorld(part))`. The planner composes
     * `unitPlacement x delta` per part instance; applied to the
     * part's bind-model-space geometry it lands every vertex exactly
     * where the posed model puts it, ancestors' motion included
     * (the unit tests verify this vertex-for-vertex against
     * [W3dModel.placedMeshes] of the posed pivots).
     */
    fun partMatrices(model: W3dModel, rig: UnitRig, posed: List<W3dPivot>): Map<Int, Mat4> {
        if (rig.movingParts.isEmpty()) return emptyMap()
        val posedWorld = model.pivotWorldMatrices(posed)
        val out = LinkedHashMap<Int, Mat4>()
        for (part in rig.movingParts) {
            val bind = rig.jointBindWorld[part.pivotIndex] ?: continue
            out[part.pivotIndex] = posedWorld[part.pivotIndex] * bind.inversedRigid()
        }
        return out
    }
}
