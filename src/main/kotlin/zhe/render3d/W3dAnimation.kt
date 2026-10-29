package zhe.render3d

import zhe.io.FormatException
import zhe.w3d.Vec3
import zhe.w3d.W3dChunk
import zhe.w3d.W3dChunkTypes
import zhe.w3d.W3dFile
import kotlin.math.floor

/**
 * Stage 4 slice 8: W3D animation decoding and playback.
 *
 * Structures below were documented from the retail data itself (full
 * census of the merged W3DZH + vanilla archives: 8,889 files, 4,093
 * with animation chunks), not from the format's folklore:
 *
 * ANIMATION (0x0200, "plain") — 4,072 files:
 *  - ANIMATION_HEADER (0x0201), 44 bytes: u32 version, char[16] name,
 *    char[16] hierarchyName, u32 numFrames, u32 frameRate. Every one
 *    of the 4,072 headers is exactly 44 bytes and every frameRate is 30.
 *  - ANIMATION_CHANNEL (0x0202), 12-byte header + float payload:
 *    u16 firstFrame, u16 lastFrame, u16 vectorLen, u16 type,
 *    u16 pivot, u16 pad, then f32 key values.
 *    Channel types in the data: 0/1/2 = X/Y/Z translation (vectorLen 1)
 *    and 6 = quaternion rotation (vectorLen 4, xyzw). 78,413 channels.
 *    The key count is ALWAYS lastFrame-firstFrame+1, keyed to frames
 *    firstFrame..lastFrame — proven over the whole merged corpus:
 *    all 36,216 quaternion channels have unit-norm keys
 *    (|norm - 1| <= 0.01) at every in-range key, and no channel stores
 *    fewer values than its range. A channel chunk may, however, carry
 *    EXTRA trailing slots — uninitialized exporter padding, up to
 *    numFrames slots in total (21,490 channels carry 1,121,225
 *    padding slots corpus-wide). The padding is literal garbage: in
 *    ABBarracks_AC.W3D the two slots past the keyed range hold the
 *    ASCII bytes " Width:80 Height:25 Align:#Cente..." in all three
 *    channels, identical because the stale buffer was shared. Padding
 *    MUST be ignored: reading it as keys manufactures artifacts (the
 *    UVRadarVan dish channel's two padding slots masquerade as pi
 *    flips after an otherwise perfectly uniform spin).
 *  - BIT_CHANNEL (0x0203), 8-byte header (u16 firstFrame, u16 lastFrame,
 *    u16 type, u16 pivot) + bit payload: payload bytes equal
 *    ceil(frames/8)+1 across all 1,042 channels in the corpus. Type is
 *    always 0 (visibility). Bits are read LSB-first (bit i of the
 *    stream is frame firstFrame+i) — the format's convention; the
 *    corpus carries no ground truth that could arbitrate bit order.
 *
 * COMPRESSED_ANIMATION (0x0280) — only 21 files:
 *  - COMPRESSED_ANIMATION_HEADER (0x0281): same 44-byte layout.
 *  - COMPRESSED_ANIMATION_CHANNEL (0x0282): u32 numKeys, u16 pivot,
 *    u8 vectorLen, u8 type, then numKeys entries of (u32 timeCode +
 *    vectorLen f32). The identity size == 8 + numKeys*(4 + vectorLen*4)
 *    holds for all 2,434 channels; all 357,371 quaternion keys are
 *    unit-norm within 0.01; all time codes are monotone and inside
 *    [0, numFrames). Types are the same 0/1/2/6 set.
 *  - COMPRESSED_BIT_CHANNEL (0x0283): ZERO occurrences in the corpus.
 *    If one is ever met it is counted as unsupported, not guessed at.
 *
 * MORPH_ANIMATION (0x02C0): zero occurrences in the corpus; not decoded.
 *
 * PLAYBACK SEMANTICS — channels are DELTAS over the hierarchy bind
 * pose, measured, not assumed: across the 12,575 quaternion channels
 * of self-contained files, the frame-0 key sits a median 0.026 rad
 * from the IDENTITY quaternion but 0.56 rad from the bind quaternion;
 * translation frame-0 values sit a median 0.26 units from ZERO but
 * 20.3 from the bind component. Decisive single case: UVRadarVan's
 * LIGHT02 pivot (bind translation (-12.28, -1.35, 23.33)) has X/Z
 * channel values in [0, 0.01] / [0, 1.03] — as absolute positions the
 * lamp would sit inside the hull floor; as deltas it stays on its
 * mast. So a posed pivot is:
 *   translation = bind.translation + bind.rotation x channel deltas
 *                 (the deltas are measured in the pivot's OWN
 *                 bind-rotated local frame — slice-30 identification
 *                 D2: BONE-GUN's large correction rotation proved it;
 *                 componentwise parent-frame addition threw the
 *                 Ranger's rifle ~3.5 units off his hands)
 *   rotation    = bind.rotation * channel delta (delta applied in
 *                 the pivot's own local space, so a mounted part
 *                 spins about its own axle)
 * The Radar Van's dish channel is a constant 0.0785 rad/frame spin
 * about a fixed axis — the visual proof in probe-src/AnimProbe.kt.
 */

/** Channel type codes, exactly as stored in the chunks. */
object AnimChannelType {
    const val X_TRANSLATION = 0
    const val Y_TRANSLATION = 1
    const val Z_TRANSLATION = 2
    const val QUATERNION = 6
}

/**
 * One decoded motion channel: keyframed values for one pivot.
 * [keyFrames] are sorted animation-frame indices; [values] holds
 * keyFrames.size * [vecLen] floats (one key's components contiguous).
 * Plain dense channels decode to one key per stored frame; compressed
 * time-coded channels keep their sparse authored keys.
 */
class W3dAnimChannel(
    val pivot: Int,
    val type: Int,
    val vecLen: Int,
    val firstFrame: Int,
    val lastFrame: Int,
    val keyFrames: IntArray,
    val values: FloatArray,
    /**
     * True for compressed time-coded channels: their sparse authored
     * keys are the channel's whole definition, so looping wraps the
     * last key back into the first (the retail engine's looping walk
     * cycles rely on the seam being interpolated). Plain channels
     * wrap only when their keys span the full frame range; otherwise
     * they HOLD their edge values outside the keyed range — frames
     * outside first..last were never keyed, and inventing a ramp
     * across them would fabricate motion the file does not contain.
     */
    val sparseKeys: Boolean = false
) {
    init {
        require(values.size == keyFrames.size * vecLen) { "channel value count mismatch" }
        for (i in 1 until keyFrames.size) {
            require(keyFrames[i] > keyFrames[i - 1]) { "key frames must be strictly increasing" }
        }
    }

    val keyCount: Int get() = keyFrames.size

    /**
     * Sample the channel at fractional [frame] into [out] (vecLen
     * floats). With [loop] on a cyclic channel (see [sparseKeys]),
     * the frame wraps over [numFrames] and the final segment
     * interpolates from the last key back to the first key (at
     * +numFrames); otherwise the pose clamps to the edge keys.
     * Type 6 interpolates by quaternion slerp, all other types
     * componentwise (linear).
     */
    fun sample(frame: Float, loop: Boolean, numFrames: Int, out: FloatArray) {
        if (keyCount == 0) {
            out.fill(0f)
            return
        }
        if (keyCount == 1) {
            copyKey(0, out)
            return
        }
        var f = frame
        val cyclic = sparseKeys || (keyFrames[0] == 0 && keyFrames[keyCount - 1] == numFrames - 1)
        if (loop && numFrames > 0) {
            f = ((f % numFrames) + numFrames) % numFrames
            if (cyclic) {
                // Wrap segment: last key -> first key (+numFrames).
                if (f < keyFrames[0]) {
                    blend(keyCount - 1, 0, segmentT(keyFrames[keyCount - 1] - numFrames, keyFrames[0], f), out)
                    return
                }
                if (f >= keyFrames[keyCount - 1]) {
                    blend(keyCount - 1, 0, segmentT(keyFrames[keyCount - 1], keyFrames[0] + numFrames, f), out)
                    return
                }
            }
        }
        f = f.coerceIn(keyFrames[0].toFloat(), keyFrames[keyCount - 1].toFloat())
        // Binary search for the bracketing key pair.
        var lo = 0
        var hi = keyCount - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (keyFrames[mid] <= f) lo = mid else hi = mid
        }
        blend(lo, hi, segmentT(keyFrames[lo], keyFrames[hi], f), out)
    }

    private fun segmentT(from: Int, to: Int, f: Float): Float {
        val span = (to - from).toFloat()
        return if (span <= 0f) 0f else ((f - from) / span).coerceIn(0f, 1f)
    }

    private fun copyKey(k: Int, out: FloatArray) {
        val base = k * vecLen
        for (c in 0 until vecLen) out[c] = values[base + c]
    }

    private fun blend(k0: Int, k1: Int, t: Float, out: FloatArray) {
        if (t <= 0f) {
            copyKey(k0, out)
            return
        }
        if (t >= 1f) {
            copyKey(k1, out)
            return
        }
        val b0 = k0 * vecLen
        val b1 = k1 * vecLen
        if (type == AnimChannelType.QUATERNION && vecLen == 4) {
            val q = Quat.slerp(
                Quat(values[b0], values[b0 + 1], values[b0 + 2], values[b0 + 3]),
                Quat(values[b1], values[b1 + 1], values[b1 + 2], values[b1 + 3]),
                t
            )
            out[0] = q.x; out[1] = q.y; out[2] = q.z; out[3] = q.w
        } else {
            for (c in 0 until vecLen) out[c] = values[b0 + c] + (values[b1 + c] - values[b0 + c]) * t
        }
    }
}

/** One decoded bit channel: per-frame visibility for one pivot. */
class W3dVisChannel(
    val pivot: Int,
    val firstFrame: Int,
    val lastFrame: Int,
    val bits: BooleanArray
) {
    fun visibleAt(frame: Int): Boolean {
        val i = frame - firstFrame
        return if (i in bits.indices) bits[i] else true
    }
}

/** A decoded animation: header + motion channels + visibility channels. */
class W3dAnimation(
    val name: String,
    val hierarchyName: String,
    val version: Int,
    val numFrames: Int,
    val frameRate: Int,
    val channels: List<W3dAnimChannel>,
    val visChannels: List<W3dVisChannel>,
    val compressed: Boolean,
    /** 0x0283 chunks met while decoding (none exist in the corpus). */
    val unsupportedVisChannels: Int = 0
) {
    val durationSeconds: Float get() = if (frameRate > 0) numFrames.toFloat() / frameRate else 0f

    fun channelsFor(pivot: Int): List<W3dAnimChannel> = channels.filter { it.pivot == pivot }
}

object W3dAnimationExtractor {

    /** All animations in a .w3d file's bytes (usually exactly one). */
    fun extract(fileName: String, bytes: ByteArray): List<W3dAnimation> {
        val file = W3dFile.parse(bytes)
        val out = mutableListOf<W3dAnimation>()
        // Animations sit at the top level; a few files nest them one
        // level down inside wrapper chunks, so scan children too (the
        // same fallback the geometry extractor uses for meshes).
        val candidates = file.chunks.flatMap { chunk ->
            listOf(chunk) + chunk.children
        }
        for (chunk in candidates) {
            when (chunk.type) {
                W3dChunkTypes.ANIMATION -> out += decode(chunk, compressed = false)
                COMPRESSED_ANIMATION -> out += decode(chunk, compressed = true)
            }
        }
        return out
    }

    fun extract(bytes: ByteArray): List<W3dAnimation> = extract("", bytes)

    private class Header(
        val version: Int, val name: String, val hierarchyName: String,
        val numFrames: Int, val frameRate: Int
    )

    private fun decodeHeader(chunk: W3dChunk): Header {
        if (chunk.dataSize != HEADER_BYTES) {
            throw FormatException("animation header is ${chunk.dataSize} bytes, expected $HEADER_BYTES")
        }
        val r = chunk.payloadReader()
        val version = r.u32le().toInt()
        val name = r.fixedName(16)
        val hierarchyName = r.fixedName(16)
        val numFrames = r.u32le().toInt()
        val frameRate = r.u32le().toInt()
        return Header(version, name, hierarchyName, numFrames, frameRate)
    }

    private fun decode(anim: W3dChunk, compressed: Boolean): W3dAnimation {
        val headerChunk = anim.child(
            if (compressed) COMPRESSED_ANIMATION_HEADER else W3dChunkTypes.ANIMATION_HEADER
        ) ?: throw FormatException("animation chunk without a header chunk")
        val header = decodeHeader(headerChunk)
        val channels = mutableListOf<W3dAnimChannel>()
        val visChannels = mutableListOf<W3dVisChannel>()
        var unsupportedVis = 0
        for (child in anim.children) {
            when (child.type) {
                W3dChunkTypes.ANIMATION_CHANNEL -> if (!compressed) channels += decodePlainChannel(child)
                COMPRESSED_ANIMATION_CHANNEL -> if (compressed) channels += decodeCompressedChannel(child)
                W3dChunkTypes.BIT_CHANNEL -> if (!compressed) visChannels += decodeBitChannel(child)
                COMPRESSED_BIT_CHANNEL -> unsupportedVis++
            }
        }
        return W3dAnimation(
            name = header.name,
            hierarchyName = header.hierarchyName,
            version = header.version,
            numFrames = header.numFrames,
            frameRate = header.frameRate,
            channels = channels,
            visChannels = visChannels,
            compressed = compressed,
            unsupportedVisChannels = unsupportedVis
        )
    }

    private fun decodePlainChannel(chunk: W3dChunk): W3dAnimChannel {
        val r = chunk.payloadReader()
        if (r.remaining < 12) throw FormatException("animation channel header truncated")
        val first = r.u16le()
        val last = r.u16le()
        val vecLen = r.u16le()
        val type = r.u16le()
        val pivot = r.u16le()
        r.u16le() // pad
        if (vecLen <= 0) throw FormatException("animation channel with vectorLen $vecLen")
        // Keys are always the first (last-first+1) value groups, keyed
        // to frames first..last. Any further slots in the chunk are
        // uninitialized exporter padding and are NOT read (see the
        // file header for the corpus proof).
        val keyCount = last - first + 1
        if (keyCount <= 0) {
            throw FormatException("animation channel with empty frame range $first..$last")
        }
        val payloadFloats = r.remaining / 4
        if (payloadFloats < keyCount * vecLen) {
            throw FormatException(
                "animation channel payload of $payloadFloats floats cannot hold " +
                    "$keyCount keys of vectorLen $vecLen"
            )
        }
        val values = FloatArray(keyCount * vecLen) { r.f32le() }
        val keyFrames = IntArray(keyCount) { first + it }
        return W3dAnimChannel(pivot, type, vecLen, first, last, keyFrames, values)
    }

    private fun decodeBitChannel(chunk: W3dChunk): W3dVisChannel {
        val r = chunk.payloadReader()
        if (r.remaining < 8) throw FormatException("bit channel header truncated")
        val first = r.u16le()
        val last = r.u16le()
        r.u16le() // type: always 0 (visibility) in the corpus
        val pivot = r.u16le()
        val frames = last - first + 1
        if (frames <= 0) throw FormatException("bit channel with empty frame range")
        if (r.remaining * 8 < frames) {
            throw FormatException("bit channel payload too small: ${r.remaining} bytes for $frames frames")
        }
        val payload = r.bytes(r.remaining)
        val bits = BooleanArray(frames) { i ->
            (payload[i / 8].toInt() shr (i % 8)) and 1 == 1 // LSB-first
        }
        return W3dVisChannel(pivot, first, last, bits)
    }

    private fun decodeCompressedChannel(chunk: W3dChunk): W3dAnimChannel {
        val r = chunk.payloadReader()
        if (r.remaining < 8) throw FormatException("compressed channel header truncated")
        val numKeys = r.u32le().toInt()
        val pivot = r.u16le()
        val vecLen = r.u8()
        val type = r.u8()
        if (vecLen <= 0) throw FormatException("compressed channel with vectorLen $vecLen")
        val expected = numKeys * (4 + vecLen * 4)
        if (r.remaining != expected) {
            throw FormatException(
                "compressed channel payload is ${r.remaining} bytes, expected $expected " +
                    "($numKeys keys x (4 + $vecLen floats)) — an unmodelled compression flavor"
            )
        }
        val keyFrames = IntArray(numKeys)
        val values = FloatArray(numKeys * vecLen)
        for (k in 0 until numKeys) {
            keyFrames[k] = r.u32le().toInt()
            for (c in 0 until vecLen) values[k * vecLen + c] = r.f32le()
        }
        return W3dAnimChannel(
            pivot = pivot,
            type = type,
            vecLen = vecLen,
            firstFrame = if (numKeys > 0) keyFrames[0] else 0,
            lastFrame = if (numKeys > 0) keyFrames[numKeys - 1] else 0,
            keyFrames = keyFrames,
            values = values,
            sparseKeys = true
        )
    }

    private const val HEADER_BYTES = 44
    private const val COMPRESSED_ANIMATION = 0x0280
    private const val COMPRESSED_ANIMATION_HEADER = 0x0281
    private const val COMPRESSED_ANIMATION_CHANNEL = 0x0282
    private const val COMPRESSED_BIT_CHANNEL = 0x0283
}

/**
 * Poses a [W3dModel] under a decoded [W3dAnimation]: per-pivot delta
 * channels compose over the bind pivots (see the semantics note at the
 * top of this file), then the model's own placement machinery runs on
 * the posed pivots.
 */
object Animator {

    /** Animation frame for a time in seconds (frameRate frames/second). */
    fun frameAt(anim: W3dAnimation, seconds: Float): Float = seconds * anim.frameRate

    /**
     * The model's pivots posed at fractional [frame]. Pivots without
     * channels keep their bind transform; a quaternion channel's delta
     * composes as bind.rotation * delta.
     *
     * Translation channels are deltas in the pivot's OWN bind-rotated
     * local frame: posed translation = bind.translation +
     * bind.rotation x (dx, dy, dz). Slice-30 identification (probe 7/8,
     * `slice30-identification.md` D2) proved this reading against the
     * retail Ranger rig: BONE-GUN's bind rotation is a large arbitrary
     * correction rotation, and only the local-frame reading keeps the
     * rifle in both hands across STA and RNA; adding the deltas in the
     * parent frame (the previous behaviour) threw the gun ~3.5 units
     * off the chest. Body bones have near-axial bind rotations, which
     * is why the error was invisible everywhere except rigid attachments
     * on rotated pivots (infantry weapons).
     */
    fun posedPivots(model: W3dModel, anim: W3dAnimation, frame: Float, loop: Boolean = true): List<W3dPivot> {
        if (anim.channels.isEmpty()) return model.pivots
        val byPivot = anim.channels.groupBy { it.pivot }
        val scratch = FloatArray(4)
        return model.pivots.mapIndexed { index, bind ->
            val pivotChannels = byPivot[index] ?: return@mapIndexed bind
            var dx = 0f
            var dy = 0f
            var dz = 0f
            var rotation = bind.rotation
            for (channel in pivotChannels) {
                channel.sample(frame, loop, anim.numFrames, scratch)
                when (channel.type) {
                    AnimChannelType.X_TRANSLATION -> dx = scratch[0]
                    AnimChannelType.Y_TRANSLATION -> dy = scratch[0]
                    AnimChannelType.Z_TRANSLATION -> dz = scratch[0]
                    AnimChannelType.QUATERNION -> {
                        val delta = Quat(scratch[0], scratch[1], scratch[2], scratch[3]).normalized()
                        rotation = (bind.rotation * delta).normalized()
                    }
                }
            }
            // Rotate the assembled delta by the bind rotation via the
            // quaternion sandwich q * (d, 0) * q^-1 — NOT
            // Mat4.transformDirection, which normalizes (it is the
            // normals helper) and would shrink every delta to unit
            // length.
            val q = bind.rotation
            val qc = Quat(-q.x, -q.y, -q.z, q.w)
            val rr = q * Quat(dx, dy, dz, 0f) * qc
            val local = Vec3(rr.x, rr.y, rr.z)
            bind.copy(
                translation = Vec3(
                    bind.translation.x + local.x,
                    bind.translation.y + local.y,
                    bind.translation.z + local.z
                ),
                rotation = rotation
            )
        }
    }

    /** Meshes placed at fractional [frame] of [anim] (bind pose when it has no channels). */
    fun placedMeshesAt(model: W3dModel, anim: W3dAnimation, frame: Float, loop: Boolean = true): List<PlacedMesh> =
        model.placedMeshes(posedPivots(model, anim, frame, loop))

    /**
     * Per-pivot visibility at [frame] from the animation's bit
     * channels (default true; inside a bit channel's frame range the
     * pivot is visible exactly where its bits are set, outside the
     * range the channel is inactive and the pivot stays visible).
     */
    fun visibilityAt(anim: W3dAnimation, frame: Float, pivotCount: Int): BooleanArray {
        val out = BooleanArray(pivotCount) { true }
        val f = floor(frame).toInt()
        for (vis in anim.visChannels) {
            if (vis.pivot in out.indices) out[vis.pivot] = vis.visibleAt(f)
        }
        return out
    }
}
