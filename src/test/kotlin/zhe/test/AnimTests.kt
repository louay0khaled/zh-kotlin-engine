package zhe.test

import zhe.big.BigArchive
import zhe.render3d.AnimChannelType
import zhe.render3d.Animator
import zhe.render3d.Mat4
import zhe.render3d.Quat
import zhe.render3d.W3dAnimChannel
import zhe.render3d.W3dAnimation
import zhe.render3d.W3dAnimationExtractor
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dModel
import zhe.render3d.W3dPivot
import zhe.w3d.Vec3
import zhe.w3d.W3dFile
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Stage 4 slice 8 tests: W3D animation decoding + playback.
 *
 * Synthetic fixtures pin the measured chunk layouts exactly (plain
 * channels keyed to first..last WITH uninitialized exporter padding
 * past the range, time-coded compressed channels, bit channels) and
 * the delta-over-bind playback semantics; real-file checks run
 * against W3DZH.big when present: ABBarracks_AC (plain, 3 quaternion
 * channels), NICNSC_ATA2 (compressed, 52 channels), and a
 * whole-archive decode census.
 * Registered in runAllTests.
 */
fun testAnim() {
    testAnimQuatMath()
    testAnimSyntheticDecode()
    testAnimSampling()
    testAnimAnimatorSynthetic()
    testAnimLocalFrameDelta()
    testAnimRealPlain()
    testAnimRealCompressed()
    testAnimRealCensus()
}

/**
 * Slice 30 (D2): translation deltas apply in the pivot's OWN
 * bind-rotated local frame. The fixture's pivot has a rotZ(90) bind
 * rotation, so a +2 X channel delta must land as +2 in world Y —
 * under the pre-fix parent-frame addition it landed as +2 in X and
 * threw rigid attachments (infantry rifles on rotated gun bones)
 * off the body.
 */
private fun testAnimLocalFrameDelta() {
    val s = sqrt(2f) / 2f
    val model = W3dModel(
        sourceName = "FIXTURE.W3D",
        meshes = emptyList(),
        pivots = listOf(
            W3dPivot("ROOT", -1, Vec3(0f, 0f, 0f), Vec3(0f, 0f, 0f), Quat(0f, 0f, 0f, 1f)),
            W3dPivot("GUN", 0, Vec3(1f, 2f, 3f), Vec3(0f, 0f, 0f), Quat(0f, 0f, s, s))
        ),
        hierarchyName = "FIXTURE",
        pivotOfMesh = emptyMap(),
        skinMeshes = emptySet(),
        hasHlod = false, hasHModel = false,
        animationChunks = 0, compressedAnimationChunks = 0,
        morphAnimationChunks = 0, animationChannels = 1
    )
    val anim = W3dAnimation(
        name = "FIXTURE_A", hierarchyName = "FIXTURE", version = 1,
        numFrames = 5, frameRate = 30,
        channels = listOf(
            W3dAnimChannel(
                pivot = 1, type = AnimChannelType.X_TRANSLATION, vecLen = 1,
                firstFrame = 0, lastFrame = 4,
                keyFrames = intArrayOf(0, 1, 2, 3, 4),
                values = floatArrayOf(2f, 2f, 2f, 2f, 2f)
            )
        ),
        visChannels = emptyList(), compressed = false
    )
    val posed = Animator.posedPivots(model, anim, 2f)
    val t = posed[1].translation
    approxA("anim.localFrame.x", 1f, t.x)
    approxA("anim.localFrame.y", 4f, t.y)
    approxA("anim.localFrame.z", 3f, t.z)
    Check.isTrue("anim.localFrame.rotationKept", posed[1].rotation == model.pivots[1].rotation)
    Check.isTrue("anim.localFrame.rootUntouched", posed[0] == model.pivots[0])
}

private fun approxA(name: String, expected: Float, actual: Float, eps: Float = 0.001f) {
    Check.isTrue("$name (expected ~$expected, was $actual)", abs(expected - actual) <= eps)
}

private fun quatAngle(a: Quat, b: Quat): Float {
    val dot = abs(a.dot(b)).coerceIn(0f, 1f)
    return 2f * kotlin.math.acos(dot)
}

// ---------------------------------------------------------------- quat math

private fun testAnimQuatMath() {
    val s45 = kotlin.math.sin(Math.PI / 8).toFloat() // sin(22.5 deg)
    val c45 = kotlin.math.cos(Math.PI / 8).toFloat()
    val rotZ90 = Quat(0f, 0f, kotlin.math.sin(Math.PI / 4).toFloat(), kotlin.math.cos(Math.PI / 4).toFloat())
    // Slerp midpoint identity -> rotZ90 is rotZ45.
    val mid = Quat.slerp(Quat.IDENTITY, rotZ90, 0.5f)
    approxA("anim.quat.slerpMid.z", s45, mid.z)
    approxA("anim.quat.slerpMid.w", c45, mid.w)
    // Slerp takes the shortest arc: b and -b are the same rotation.
    val midNeg = Quat.slerp(Quat.IDENTITY, Quat(0f, 0f, -rotZ90.z, -rotZ90.w), 0.5f)
    approxA("anim.quat.slerpShortArc.z", s45, midNeg.z)
    // Hamilton composition agrees with matrix composition.
    val a = Quat(0.1f, -0.2f, 0.3f, 0.9f).normalized()
    val b = Quat(-0.4f, 0.1f, 0.2f, 0.85f).normalized()
    val p = Vec3(0.7f, -1.1f, 2.0f)
    val viaQuat = Mat4.fromQuaternion(a * b).transformPoint(p)
    val viaMat = Mat4.fromQuaternion(a).transformPoint(Mat4.fromQuaternion(b).transformPoint(p))
    approxA("anim.quat.compose.x", viaMat.x, viaQuat.x)
    approxA("anim.quat.compose.y", viaMat.y, viaQuat.y)
    approxA("anim.quat.compose.z", viaMat.z, viaQuat.z)
}

// ---------------------------------------------------------------- fixtures

private fun aChunk(type: Int, payload: ByteArray, container: Boolean): ByteArray {
    val size = payload.size.toLong() or (if (container) 0x8000_0000L else 0L)
    return ByteBuilder().u32le(type.toLong()).u32le(size).raw(payload).build()
}

private fun aName16(s: String): ByteArray {
    val b = ByteArray(16)
    s.toByteArray(Charsets.US_ASCII).copyInto(b)
    return b
}

private fun rotZ(deg: Float): FloatArray {
    val half = Math.toRadians(deg.toDouble() / 2).toFloat()
    return floatArrayOf(0f, 0f, kotlin.math.sin(half), kotlin.math.cos(half))
}

private fun plainChannel(first: Int, last: Int, type: Int, pivot: Int, keys: List<FloatArray>): ByteArray {
    val vl = keys.first().size
    val b = ByteBuilder()
        .u16le(first).u16le(last).u16le(vl).u16le(type).u16le(pivot).u16le(0)
    for (k in keys) for (v in k) b.f32(v)
    return aChunk(0x202, b.build(), container = false)
}

private fun animHeader(name: String, hier: String, frames: Int, rate: Int, version: Long): ByteArray {
    val payload = ByteBuilder().u32le(version).raw(aName16(name)).raw(aName16(hier))
        .u32le(frames.toLong()).u32le(rate.toLong()).build()
    return payload
}

/**
 * Synthetic animated W3D: hierarchy (ROOT + MOVER at x=10) + quad mesh
 * linked to MOVER + one plain ANIMATION + one COMPRESSED_ANIMATION.
 *
 * Plain "TESTANIM" (5 frames @ 30):
 *  - A: quat channel, pivot 1, first=1, last=3, FIVE stored value
 *       groups: the three keys rotZ45@1, rotZ90@2, rotZ45@3 followed
 *       by two rotZ170 PADDING slots that decoding must ignore (the
 *       exporter-padding layout measured on the retail corpus).
 *  - B: X-translation channel, pivot 1, first=0, last=1, two keys:
 *       0, 20 (no padding).
 *  - bit channel, pivot 1, frames 0..7: bits [1,0,1,1,0,0,1,0].
 * Compressed "TESTANIMC" (5 frames @ 30):
 *  - C: quat channel, pivot 1, time-coded keys {0: identity, 4: rotZ90}.
 *  - D: Z-translation channel, pivot 0, single key {1: 3.5}.
 * Plain "TESTANIM0" (3 frames @ 30): one quat channel, pivot 1,
 * first=0, keys identity@0, rotZ45@1, rotZ90@2 — pins the exact
 * frame-0-equals-bind property.
 */
private fun syntheticAnimW3d(): ByteArray {
    // --- mesh (same quad layout as the slice-6 fixture)
    val header = ByteBuilder()
        .u32le(0x00040002L).u32le(0L)
        .raw(aName16("QUAD")).raw(aName16("TESTBOX"))
        .u32le(2).u32le(4).u32le(1).u32le(0).u32le(0).u32le(0).u32le(0)
        .u32le(3).u32le(1)
        .f32(0f).f32(0f).f32(0f).f32(1f).f32(1f).f32(0f)
        .f32(0.5f).f32(0.5f).f32(0f).f32(0.75f)
        .build()
    val verts = ByteBuilder()
        .f32(0f).f32(0f).f32(0f).f32(1f).f32(0f).f32(0f)
        .f32(1f).f32(1f).f32(0f).f32(0f).f32(1f).f32(0f).build()
    val tris = ByteBuilder()
        .u32le(0).u32le(1).u32le(2).zeros(20)
        .u32le(0).u32le(2).u32le(3).zeros(20).build()
    val mesh = aChunk(
        0x00,
        aChunk(0x1F, header, false) + aChunk(0x02, verts, false) + aChunk(0x20, tris, false),
        container = true
    )

    // --- hierarchy: ROOT (parent -1) + MOVER (parent 0, x=10)
    val hierHeader = ByteBuilder().u32le(0x100).raw(aName16("TESTBOX")).u32le(2)
        .f32(0f).f32(0f).f32(0f).build()
    fun pivot(name: String, parent: Long, tx: Float): ByteArray = ByteBuilder()
        .raw(aName16(name)).u32le(parent)
        .f32(tx).f32(0f).f32(0f)
        .f32(0f).f32(0f).f32(0f)
        .f32(0f).f32(0f).f32(0f).f32(1f)
        .build()
    val pivots = pivot("ROOT", 0xFFFF_FFFFL, 0f) + pivot("MOVER", 0, 10f)
    val hierarchy = aChunk(
        0x100,
        aChunk(0x101, hierHeader, false) + aChunk(0x102, pivots, false),
        container = true
    )

    // --- HLOD linking TESTBOX.QUAD to pivot 1
    val hlodHeader = ByteBuilder().u32le(0x100).u32le(1).raw(aName16("TESTBOX")).raw(aName16("TESTBOX")).build()
    val subHeader = ByteBuilder().u32le(1).u32le(1).build()
    val subName = ByteArray(32)
    "TESTBOX.QUAD".toByteArray(Charsets.US_ASCII).copyInto(subName)
    val subObject = aChunk(0x704, ByteBuilder().u32le(1).raw(subName).build(), false)
    val lodArray = aChunk(0x702, aChunk(0x703, subHeader, false) + subObject, true)
    val hlod = aChunk(0x700, aChunk(0x701, hlodHeader, false) + lodArray, true)

    // --- plain animation
    val chanA = plainChannel(
        1, 3, 6, 1,
        listOf(
            rotZ(45f), rotZ(90f), rotZ(45f), rotZ(170f), rotZ(170f) // 3 keys + 2 padding slots
        )
    )
    val chanB = plainChannel(0, 1, 0, 1, listOf(floatArrayOf(0f), floatArrayOf(20f)))
    val bitPayload = ByteBuilder().u16le(0).u16le(7).u16le(0).u16le(1)
        .u8(0x4D).u8(0) // bits [1,0,1,1,0,0,1,0] LSB-first + exporter pad byte
        .build()
    val bitChunk = aChunk(0x203, bitPayload, false)
    val plainAnim = aChunk(
        0x200,
        aChunk(0x201, animHeader("TESTANIM", "TESTBOX", 5, 30, 0x40001), false) + chanA + chanB + bitChunk,
        container = true
    )

    // --- compressed animation (time-coded)
    fun compChannel(pivot: Int, type: Int, keys: List<Pair<Int, FloatArray>>): ByteArray {
        val vl = keys.first().second.size
        val b = ByteBuilder().u32le(keys.size.toLong()).u16le(pivot).u8(vl).u8(type)
        for ((tc, v) in keys) {
            b.u32le(tc.toLong())
            for (x in v) b.f32(x)
        }
        return aChunk(0x282, b.build(), false)
    }
    val chanC = compChannel(1, 6, listOf(0 to floatArrayOf(0f, 0f, 0f, 1f), 4 to rotZ(90f)))
    val chanD = compChannel(0, 2, listOf(1 to floatArrayOf(3.5f)))
    val compAnim = aChunk(
        0x280,
        aChunk(0x281, animHeader("TESTANIMC", "TESTBOX", 5, 30, 1), false) + chanC + chanD,
        container = true
    )

    // --- plain animation whose frame 0 is exactly the bind pose
    val chanE = plainChannel(
        0, 2, 6, 1,
        listOf(floatArrayOf(0f, 0f, 0f, 1f), rotZ(45f), rotZ(90f))
    )
    val plainAnim0 = aChunk(
        0x200,
        aChunk(0x201, animHeader("TESTANIM0", "TESTBOX", 3, 30, 0x40001), false) + chanE,
        container = true
    )

    return hierarchy + mesh + hlod + plainAnim + compAnim + plainAnim0
}

// ---------------------------------------------------------------- synthetic decode

private fun testAnimSyntheticDecode() {
    val anims = W3dAnimationExtractor.extract("TEST.W3D", syntheticAnimW3d())
    Check.eq("anim.syn.count", 3, anims.size)
    val plain = anims[0]
    Check.eq("anim.syn.plain.name", "TESTANIM", plain.name)
    Check.eq("anim.syn.plain.hier", "TESTBOX", plain.hierarchyName)
    Check.eq("anim.syn.plain.frames", 5, plain.numFrames)
    Check.eq("anim.syn.plain.rate", 30, plain.frameRate)
    Check.isTrue("anim.syn.plain.notCompressed", !plain.compressed)
    Check.eq("anim.syn.plain.channels", 2, plain.channels.size)
    Check.eq("anim.syn.plain.visChannels", 1, plain.visChannels.size)

    val a = plain.channels[0]
    Check.eq("anim.syn.A.pivot", 1, a.pivot)
    Check.eq("anim.syn.A.type", 6, a.type)
    // Keys are exactly the keyed range first..last; the two stored
    // rotZ170 groups past the range are exporter padding, not keys.
    Check.eq("anim.syn.A.keyCount", 3, a.keyCount)
    Check.isTrue("anim.syn.A.keyFrames", a.keyFrames.contentEquals(intArrayOf(1, 2, 3)))
    val b = plain.channels[1]
    Check.eq("anim.syn.B.type", 0, b.type)
    Check.isTrue("anim.syn.B.keyFrames", b.keyFrames.contentEquals(intArrayOf(0, 1)))

    val plain0 = anims[2]
    Check.eq("anim.syn.plain0.name", "TESTANIM0", plain0.name)
    Check.eq("anim.syn.plain0.frames", 3, plain0.numFrames)
    Check.isTrue(
        "anim.syn.plain0.keyFrames",
        plain0.channels.single().keyFrames.contentEquals(intArrayOf(0, 1, 2))
    )

    val vis = plain.visChannels[0]
    Check.eq("anim.syn.vis.pivot", 1, vis.pivot)
    val expect = booleanArrayOf(true, false, true, true, false, false, true, false)
    Check.isTrue("anim.syn.vis.bits", vis.bits.contentEquals(expect))
    Check.isTrue("anim.syn.vis.outsideRangeVisible", vis.visibleAt(40))

    val comp = anims[1]
    Check.isTrue("anim.syn.comp.flag", comp.compressed)
    Check.eq("anim.syn.comp.channels", 2, comp.channels.size)
    val c = comp.channels[0]
    Check.isTrue("anim.syn.C.sparse", c.sparseKeys)
    Check.isTrue("anim.syn.C.keyFrames", c.keyFrames.contentEquals(intArrayOf(0, 4)))
    val dch = comp.channels[1]
    Check.isTrue("anim.syn.D.keyFrames", dch.keyFrames.contentEquals(intArrayOf(1)))
}

// ---------------------------------------------------------------- sampling

private fun testAnimSampling() {
    val anims = W3dAnimationExtractor.extract("TEST.W3D", syntheticAnimW3d())
    val plain = anims[0]
    val a = plain.channels[0]
    val b = plain.channels[1]
    val out = FloatArray(4)

    // Exact keys (frames 1..3 = rotZ45, rotZ90, rotZ45).
    a.sample(1f, loop = true, numFrames = 5, out = out)
    approxA("anim.sample.A.f1.z", kotlin.math.sin(Math.PI / 8).toFloat(), out[2])
    approxA("anim.sample.A.f1.w", kotlin.math.cos(Math.PI / 8).toFloat(), out[3])
    a.sample(2f, loop = true, numFrames = 5, out = out)
    approxA("anim.sample.A.f2.z", kotlin.math.sin(Math.PI / 4).toFloat(), out[2])
    // Frame 0 precedes the keyed range: the first key HOLDS (rotZ45).
    a.sample(0f, loop = true, numFrames = 5, out = out)
    approxA("anim.sample.A.f0hold.z", kotlin.math.sin(Math.PI / 8).toFloat(), out[2])
    // Slerp midpoint between rotZ45 (f1) and rotZ90 (f2) = rotZ67.5.
    a.sample(1.5f, loop = true, numFrames = 5, out = out)
    val half675 = Math.toRadians(67.5 / 2).toFloat()
    approxA("anim.sample.A.f1_5.z", kotlin.math.sin(half675), out[2])
    approxA("anim.sample.A.f1_5.w", kotlin.math.cos(half675), out[3])
    // Padding is not keyed motion: frames 3.5 and 4 still hold rotZ45
    // (had the rotZ170 padding groups been read as keys, the sampled
    // value here would swing toward them).
    a.sample(3.5f, loop = false, numFrames = 5, out = out)
    approxA("anim.sample.A.paddingIgnored.z", kotlin.math.sin(Math.PI / 8).toFloat(), out[2])
    a.sample(4f, loop = false, numFrames = 5, out = out)
    approxA("anim.sample.A.holdHi.z", kotlin.math.sin(Math.PI / 8).toFloat(), out[2])
    // Loop wrap: frame 6 == frame 1; frame -1 == frame 4 (held rotZ45).
    val out1 = FloatArray(4); val out6 = FloatArray(4)
    a.sample(1f, loop = true, numFrames = 5, out = out1)
    a.sample(6f, loop = true, numFrames = 5, out = out6)
    Check.isTrue("anim.sample.A.loopWrap", out1.contentEquals(out6))
    a.sample(-1f, loop = true, numFrames = 5, out = out)
    approxA("anim.sample.A.negWrap.z", kotlin.math.sin(Math.PI / 8).toFloat(), out[2])
    // Non-loop clamps to the edge keys.
    a.sample(99f, loop = false, numFrames = 5, out = out)
    approxA("anim.sample.A.clampHi.w", kotlin.math.cos(Math.PI / 8).toFloat(), out[3])
    // Range channel: linear interp + hold outside.
    val o1 = FloatArray(1)
    b.sample(0.5f, loop = true, numFrames = 5, out = o1)
    approxA("anim.sample.B.mid", 10f, o1[0])
    b.sample(4f, loop = false, numFrames = 5, out = o1)
    approxA("anim.sample.B.holdHi", 20f, o1[0])
    // Sparse time-coded channel: slerp across the authored key gap.
    val c = anims[1].channels[0]
    c.sample(2f, loop = true, numFrames = 5, out = out)
    approxA("anim.sample.C.f2.z", kotlin.math.sin(Math.PI / 8).toFloat(), out[2])
    approxA("anim.sample.C.f2.w", kotlin.math.cos(Math.PI / 8).toFloat(), out[3])
    // Seam interpolation: frame 4.5 loops halfway rotZ90 -> identity.
    c.sample(4.5f, loop = true, numFrames = 5, out = out)
    approxA("anim.sample.C.seam.z", kotlin.math.sin(Math.PI / 8).toFloat(), out[2])
}

// ---------------------------------------------------------------- animator (synthetic)

private fun testAnimAnimatorSynthetic() {
    val bytes = syntheticAnimW3d()
    val model = W3dGeometryExtractor.extract("TEST.W3D", bytes)
    val anims = W3dAnimationExtractor.extract("TEST.W3D", bytes)
    val plain = anims[0]
    val comp = anims[1]

    val bind = model.placedMeshes().single()
    // TESTANIM0's frame-0 delta is the identity quaternion, so its
    // frame-0 placement is bit-exact the bind placement.
    val at0 = Animator.placedMeshesAt(model, anims[2], 0f).single()
    Check.isTrue("anim.animator.t0EqualsBind", bind.positions.contentEquals(at0.positions))

    // Frame 1: MOVER gets +20 X delta (bind x=10 -> 30) and rotZ45 delta.
    val at1 = Animator.placedMeshesAt(model, plain, 1f).single()
    val diag = 1f / sqrt(2f)
    approxA("anim.animator.f1.v1x", 30f + diag, at1.positions[3])
    approxA("anim.animator.f1.v1y", diag, at1.positions[4])
    approxA("anim.animator.f1.v1z", 0f, at1.positions[5])

    // Loop equivalence on real placement math: frame 6 == frame 1.
    val at6 = Animator.placedMeshesAt(model, plain, 6f).single()
    Check.isTrue("anim.animator.loopEquals", at1.positions.contentEquals(at6.positions))

    // Compressed at frame 2: rotZ45 delta on MOVER, +3.5 Z on ROOT.
    val atC = Animator.placedMeshesAt(model, comp, 2f).single()
    approxA("anim.animator.comp.v1x", 10f + diag, atC.positions[3])
    approxA("anim.animator.comp.v1y", diag, atC.positions[4])
    approxA("anim.animator.comp.v1z", 3.5f, atC.positions[5])

    // Visibility follows the bit channel.
    Check.isTrue("anim.animator.vis.f1Hidden", !Animator.visibilityAt(plain, 1f, 2)[1])
    Check.isTrue("anim.animator.vis.f2Shown", Animator.visibilityAt(plain, 2f, 2)[1])
    Check.isTrue("anim.animator.vis.rootAlways", Animator.visibilityAt(plain, 1f, 2)[0])
}

// ---------------------------------------------------------------- real data

private fun realW3dZh(): File? {
    val candidates = listOfNotNull(System.getenv("HOME"), System.getProperty("user.home"))
        .map { File(it, "workspace/user/files/W3DZH.big") }
    return candidates.firstOrNull { it.isFile }
}

private fun testAnimRealPlain() {
    val file = realW3dZh() ?: run {
        println("  (anim real checks skipped: W3DZH.big not present)")
        return
    }
    val archive = BigArchive.parse(file.readBytes())
    val bytes = archive.extract("Art\\W3D\\ABBarracks_AC.W3D")
    Check.isTrue("anim.real.entryExists", bytes != null)
    bytes!!
    val anims = W3dAnimationExtractor.extract("ABBarracks_AC.W3D", bytes)
    Check.eq("anim.real.count", 1, anims.size)
    val anim = anims[0]
    Check.eq("anim.real.name", "ABBARRACKS_AC", anim.name)
    Check.eq("anim.real.hier", "ABBARRACKS_AC", anim.hierarchyName)
    Check.eq("anim.real.frames", 91, anim.numFrames)
    Check.eq("anim.real.rate", 30, anim.frameRate)
    Check.isTrue("anim.real.notCompressed", !anim.compressed)
    Check.eq("anim.real.channels", 3, anim.channels.size)
    Check.isTrue("anim.real.allQuat", anim.channels.all { it.type == 6 && it.vecLen == 4 })
    Check.eq("anim.real.pivots", setOf(1, 2, 3), anim.channels.map { it.pivot }.toSet())
    // Keys are the keyed range 1..89 on every channel; the chunk's
    // two trailing slots per channel are exporter padding (ASCII
    // garbage in this file) and must NOT surface as keys.
    Check.isTrue(
        "anim.real.rangeKeys",
        anim.channels.all { it.keyCount == 89 && it.keyFrames.first() == 1 && it.keyFrames.last() == 89 }
    )
    // Every keyed quaternion is unit-norm (measured: exact in file).
    var worstNormDev = 0f
    for (ch in anim.channels) {
        for (k in 0 until ch.keyCount) {
            val x = ch.values[k * 4]; val y = ch.values[k * 4 + 1]
            val z = ch.values[k * 4 + 2]; val w = ch.values[k * 4 + 3]
            val dev = abs(sqrt(x * x + y * y + z * z + w * w) - 1f)
            if (dev > worstNormDev) worstNormDev = dev
        }
    }
    Check.isTrue("anim.real.quatNorms (worst dev $worstNormDev)", worstNormDev < 0.002f)

    val model = W3dGeometryExtractor.extract("ABBarracks_AC.W3D", bytes)
    fun maxDeviation(frame: Float): Float {
        val bindPlaced = model.placedMeshes()
        val posedPlaced = Animator.placedMeshesAt(model, anim, frame)
        var worst = 0f
        for (i in bindPlaced.indices) {
            val bp = bindPlaced[i].positions; val pp = posedPlaced[i].positions
            for (j in bp.indices) {
                val d = abs(bp[j] - pp[j])
                if (d > worst) worst = d
            }
        }
        return worst
    }
    // Frame 0 deltas on this file are ~0.002 rad: placement hugs bind.
    val dev0 = maxDeviation(0f)
    Check.isTrue("anim.real.devFrame0<0.5 (was $dev0)", dev0 < 0.5f)
    // Mid-animation the construction parts have genuinely swung.
    val dev45 = maxDeviation(45f)
    Check.isTrue("anim.real.devFrame45>0.05 (was $dev45)", dev45 > 0.05f)
    // Looping is exact: frame 101 poses identically to frame 10.
    val p10 = Animator.placedMeshesAt(model, anim, 10f)
    val p101 = Animator.placedMeshesAt(model, anim, 101f)
    Check.isTrue(
        "anim.real.loopExact",
        p10.indices.all { p10[it].positions.contentEquals(p101[it].positions) }
    )
}

private fun testAnimRealCompressed() {
    val file = realW3dZh() ?: return
    val archive = BigArchive.parse(file.readBytes())
    val bytes = archive.extract("Art\\W3D\\NICNSC_ATA2.W3D")
    Check.isTrue("anim.realComp.entryExists", bytes != null)
    bytes!!
    val anims = W3dAnimationExtractor.extract("NICNSC_ATA2.W3D", bytes)
    Check.eq("anim.realComp.count", 1, anims.size)
    val anim = anims[0]
    Check.isTrue("anim.realComp.flag", anim.compressed)
    Check.eq("anim.realComp.frames", 32, anim.numFrames)
    Check.eq("anim.realComp.channels", 52, anim.channels.size)
    val byType = anim.channels.groupingBy { it.type }.eachCount()
    Check.eq("anim.realComp.type0", 13, byType[0])
    Check.eq("anim.realComp.type1", 13, byType[1])
    Check.eq("anim.realComp.type2", 13, byType[2])
    Check.eq("anim.realComp.type6", 13, byType[6])
    Check.isTrue(
        "anim.realComp.keysInRange",
        anim.channels.all { ch -> ch.keyFrames.all { it in 0 until 32 } }
    )
    var worstNormDev = 0f
    for (ch in anim.channels) {
        if (ch.type != 6) continue
        for (k in 0 until ch.keyCount) {
            val x = ch.values[k * 4]; val y = ch.values[k * 4 + 1]
            val z = ch.values[k * 4 + 2]; val w = ch.values[k * 4 + 3]
            val dev = abs(sqrt(x * x + y * y + z * z + w * w) - 1f)
            if (dev > worstNormDev) worstNormDev = dev
        }
    }
    Check.isTrue("anim.realComp.quatNorms (worst dev $worstNormDev)", worstNormDev < 0.01f)
    // Sampling a compressed anim never produces NaNs at any frame.
    val model = W3dGeometryExtractor.extract("NICNSC_ATA2.W3D", bytes)
    var nanFree = true
    for (f in 0..31) {
        val posed = Animator.posedPivots(model, anim, f.toFloat())
        for (p in posed) {
            if (p.translation.x.isNaN() || p.translation.y.isNaN() || p.translation.z.isNaN() ||
                p.rotation.x.isNaN() || p.rotation.w.isNaN()
            ) nanFree = false
        }
    }
    Check.isTrue("anim.realComp.nanFree", nanFree)
}

private fun testAnimRealCensus() {
    val file = realW3dZh() ?: return
    val archive = BigArchive.parse(file.readBytes())
    var filesWithAnim = 0
    var plainChannels = 0
    var compChannels = 0
    var visChannels = 0
    var failures = 0
    var parseBroken = 0
    for (entry in archive.entries) {
        if (!entry.name.lowercase().endsWith(".w3d")) continue
        val bytes = archive.extract(entry) ?: continue
        try {
            val anims = W3dAnimationExtractor.extract(entry.name, bytes)
            if (anims.isNotEmpty()) filesWithAnim++
            for (anim in anims) {
                if (anim.compressed) compChannels += anim.channels.size else plainChannels += anim.channels.size
                visChannels += anim.visChannels.size
            }
        } catch (e: Exception) {
            // A file the stage-1 chunk parser itself rejects (the
            // slice-6 geometry census documented exactly 5 such files
            // in this archive) is pre-broken, not an animation
            // failure; anything that parses must decode cleanly.
            try {
                W3dFile.parse(bytes)
                failures++
            } catch (e2: Exception) {
                parseBroken++
            }
        }
    }
    // Measured on this archive (top-level + one nesting level):
    // 1,883 files carry animations; 32,894 plain + 201 compressed
    // channels at the top level alone. Floors sit safely below.
    Check.eq("anim.census.failures", 0, failures)
    Check.isTrue("anim.census.parseBroken<=5 (was $parseBroken)", parseBroken <= 5)
    Check.isTrue("anim.census.files>=1800 (was $filesWithAnim)", filesWithAnim >= 1800)
    Check.isTrue("anim.census.plainChannels>=30000 (was $plainChannels)", plainChannels >= 30000)
    Check.isTrue("anim.census.compChannels>=200 (was $compChannels)", compChannels >= 200)
    Check.isTrue("anim.census.visChannels>0 (was $visChannels)", visChannels > 0)
}
