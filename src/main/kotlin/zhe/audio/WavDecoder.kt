package zhe.audio

import zhe.io.FormatException

/**
 * RIFF/WAVE reader for the game's audio archives (stage 4, slice 5).
 *
 * The four ZH audio archives are 100% .wav by entry census (3,523 files):
 * two encodings actually occur — PCM (format 1) and Microsoft IMA-ADPCM
 * (format 17, 4-bit) — and both are fully decoded here. Any other encoding
 * parses at header level but is rejected by [WavDecoder.decode] with a
 * [FormatException], so a decode sweep can itemize it instead of guessing.
 *
 * Samples are returned as interleaved signed 16-bit values.
 */
class WavHeader(
    /** WAVE audio format tag: 1 = PCM, 3 = IEEE float, 17 = IMA-ADPCM. */
    val encoding: Int,
    val channels: Int,
    val sampleRate: Int,
    val bitsPerSample: Int,
    val blockAlign: Int,
    /** IMA-ADPCM only: sample frames per block (per channel), from the fmt extension. */
    val samplesPerBlock: Int?,
    /** Total sample frames declared by the `fact` chunk, when present. */
    val factFrames: Long?,
    /** Offset of the first `data` chunk's payload inside the source bytes. */
    val dataOffset: Int,
    val dataSize: Int
) {
    val encodingName: String
        get() = when (encoding) {
            WavDecoder.ENCODING_PCM -> "PCM"
            WavDecoder.ENCODING_FLOAT -> "IEEE float"
            WavDecoder.ENCODING_IMA_ADPCM -> "IMA-ADPCM"
            else -> "unknown($encoding)"
        }

    /**
     * Expected sample-frame count derived from the header alone: the `fact`
     * chunk wins when present, then exact block math per encoding.
     */
    fun expectedFrames(): Long {
        factFrames?.let { return it }
        if (blockAlign <= 0) return 0
        return when (encoding) {
            WavDecoder.ENCODING_PCM -> (dataSize / blockAlign).toLong()
            WavDecoder.ENCODING_IMA_ADPCM -> {
                val spb = samplesPerBlock ?: return 0
                val full = dataSize / blockAlign
                val rem = dataSize % blockAlign
                var frames = full.toLong() * spb
                if (rem > 0) frames += partialImaFrames(rem)
                frames
            }
            else -> 0
        }
    }

    /** Frames in one trailing partial IMA block of [blockBytes] bytes. */
    private fun partialImaFrames(blockBytes: Int): Long {
        val headerBytes = 4 * channels
        if (blockBytes <= headerBytes) return if (blockBytes >= 4) 1 else 0
        return if (channels == 1) {
            1L + (blockBytes - 4) * 2L
        } else {
            // Stereo data is 4-byte groups per channel, alternating:
            // each complete 8-byte pair of groups adds 8 frames.
            val dataBytes = blockBytes - headerBytes
            1L + (dataBytes / (4 * channels)).toLong() * 8 +
                (if (dataBytes % (4 * channels) >= 4) 4 else 0)
        }
    }
}

/** A fully decoded WAV: header plus interleaved signed 16-bit samples. */
class WavAudio(
    val header: WavHeader,
    val samples: ShortArray
) {
    val frames: Int get() = if (header.channels > 0) samples.size / header.channels else 0
    val durationMillis: Long
        get() = if (header.sampleRate > 0) frames.toLong() * 1000 / header.sampleRate else 0
}

object WavDecoder {
    const val ENCODING_PCM = 1
    const val ENCODING_FLOAT = 3
    const val ENCODING_IMA_ADPCM = 17

    private fun u16le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u32le(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or ((b[off + 3].toLong() and 0xFF) shl 24)

    private fun s16le(b: ByteArray, off: Int): Int {
        val v = u16le(b, off)
        return if (v >= 0x8000) v - 0x10000 else v
    }

    /**
     * Parse the RIFF chunk structure and the `fmt ` chunk. Throws
     * [FormatException] on anything that is not a well-formed WAVE file
     * (bad magic, missing/short fmt, missing data chunk, truncated chunks).
     * The RIFF size field is not trusted — chunk walking is bounded by the
     * actual byte array, because retail files exist with a stale RIFF size.
     */
    fun parseHeader(bytes: ByteArray): WavHeader {
        if (bytes.size < 12) throw FormatException("WAV too short: ${bytes.size} bytes")
        if (String(bytes, 0, 4, Charsets.ISO_8859_1) != "RIFF")
            throw FormatException("not a RIFF file: magic='${String(bytes, 0, 4, Charsets.ISO_8859_1)}'")
        if (String(bytes, 8, 4, Charsets.ISO_8859_1) != "WAVE")
            throw FormatException("RIFF form is not WAVE: '${String(bytes, 8, 4, Charsets.ISO_8859_1)}'")

        var fmt: WavHeader? = null
        var factFrames: Long? = null
        var dataOffset = -1
        var dataSize = 0
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.ISO_8859_1)
            val size = u32le(bytes, pos + 4)
            val payload = pos + 8
            if (size > bytes.size - payload && id != "data")
                throw FormatException("chunk '$id' at $pos declares $size bytes, past end of file")
            when (id) {
                "fmt " -> {
                    if (size < 16) throw FormatException("fmt chunk too short: $size bytes")
                    if (payload + 16 > bytes.size) throw FormatException("fmt chunk truncated")
                    val encoding = u16le(bytes, payload)
                    val channels = u16le(bytes, payload + 2)
                    val sampleRate = u32le(bytes, payload + 4).toInt()
                    val blockAlign = u16le(bytes, payload + 12)
                    val bits = u16le(bytes, payload + 14)
                    val spb = if (encoding == ENCODING_IMA_ADPCM) {
                        if (size < 20) throw FormatException("IMA-ADPCM fmt chunk missing samplesPerBlock")
                        u16le(bytes, payload + 18)
                    } else null
                    fmt = WavHeader(encoding, channels, sampleRate, bits, blockAlign, spb, null, -1, 0)
                }
                "fact" -> {
                    if (size >= 4 && payload + 4 <= bytes.size) factFrames = u32le(bytes, payload)
                }
                "data" -> {
                    if (dataOffset < 0) {
                        dataOffset = payload
                        dataSize = minOf(size, (bytes.size - payload).toLong()).toInt()
                    }
                }
            }
            if (size > Int.MAX_VALUE - 9) break
            pos += 8 + size.toInt() + (size.toInt() and 1)
        }
        val f = fmt ?: throw FormatException("no fmt chunk")
        if (dataOffset < 0) throw FormatException("no data chunk")
        if (f.channels <= 0) throw FormatException("channel count ${f.channels}")
        return WavHeader(
            f.encoding, f.channels, f.sampleRate, f.bitsPerSample, f.blockAlign,
            f.samplesPerBlock, factFrames, dataOffset, dataSize
        )
    }

    /** Fully decode to 16-bit samples. Unsupported encodings throw [FormatException]. */
    fun decode(bytes: ByteArray): WavAudio {
        val h = parseHeader(bytes)
        val samples = when (h.encoding) {
            ENCODING_PCM -> decodePcm(bytes, h)
            ENCODING_IMA_ADPCM -> decodeIma(bytes, h)
            else -> throw FormatException("unsupported WAV encoding ${h.encoding} (${h.encodingName})")
        }
        return WavAudio(h, samples)
    }

    private fun decodePcm(bytes: ByteArray, h: WavHeader): ShortArray {
        val frames = h.dataSize / h.blockAlign
        val out = ShortArray(frames * h.channels)
        var src = h.dataOffset
        when (h.bitsPerSample) {
            8 -> {
                // 8-bit PCM is unsigned, centred at 128.
                for (i in out.indices) {
                    out[i] = (((bytes[src].toInt() and 0xFF) - 128) shl 8).toShort()
                    src++
                }
            }
            16 -> {
                for (i in out.indices) {
                    out[i] = s16le(bytes, src).toShort()
                    src += 2
                }
            }
            24 -> {
                for (i in out.indices) {
                    var v = (bytes[src].toInt() and 0xFF) or
                        ((bytes[src + 1].toInt() and 0xFF) shl 8) or
                        ((bytes[src + 2].toInt() and 0xFF) shl 16)
                    if (v >= 0x800000) v -= 0x1000000
                    out[i] = (v shr 8).toShort()
                    src += 3
                }
            }
            32 -> {
                for (i in out.indices) {
                    out[i] = (u32le(bytes, src).toInt() shr 16).toShort()
                    src += 4
                }
            }
            else -> throw FormatException("unsupported PCM bit depth ${h.bitsPerSample}")
        }
        return out
    }

    // Microsoft IMA-ADPCM: fixed step-size and index-adjust tables.
    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230,
        253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963,
        1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
        3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493,
        10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623,
        27086, 29794, 32767
    )
    private val INDEX_TABLE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

    /** One IMA channel's running state. */
    private class ImaState(var predictor: Int, var index: Int) {
        fun step(code: Int): Short {
            val step = STEP_TABLE[index]
            var diff = step shr 3
            if (code and 4 != 0) diff += step
            if (code and 2 != 0) diff += step shr 1
            if (code and 1 != 0) diff += step shr 2
            predictor = if (code and 8 != 0) predictor - diff else predictor + diff
            if (predictor > 32767) predictor = 32767 else if (predictor < -32768) predictor = -32768
            index += INDEX_TABLE[code and 7]
            if (index < 0) index = 0 else if (index > 88) index = 88
            return predictor.toShort()
        }
    }

    private fun decodeIma(bytes: ByteArray, h: WavHeader): ShortArray {
        val spb = h.samplesPerBlock
            ?: throw FormatException("IMA-ADPCM without samplesPerBlock")
        if (h.blockAlign < 4 * h.channels)
            throw FormatException("IMA-ADPCM blockAlign ${h.blockAlign} smaller than its ${h.channels}-channel header")
        val frames = h.expectedFrames().toInt()
        val out = ShortArray(frames * h.channels)
        val states = Array(h.channels) { ImaState(0, 0) }
        val dataEnd = h.dataOffset + h.dataSize
        var blockStart = h.dataOffset
        var blockIndex = 0
        while (blockStart + 4 * h.channels <= dataEnd) {
            val base = blockIndex * spb
            if (base >= frames) break
            val blockBytes = minOf(h.blockAlign, dataEnd - blockStart)
            val blockEnd = blockStart + blockBytes
            val framesHere = minOf(spb, frames - base)
            // Block header: per channel s16 predictor, u8 step index, u8 reserved.
            // The predictor itself is the block's first sample frame.
            for (ch in 0 until h.channels) {
                states[ch].predictor = s16le(bytes, blockStart + ch * 4)
                states[ch].index = bytes[blockStart + ch * 4 + 2].toInt() and 0xFF
                out[base * h.channels + ch] = states[ch].predictor.toShort()
            }
            var p = blockStart + 4 * h.channels
            if (h.channels == 1) {
                var f = 1
                while (p < blockEnd && f < framesHere) {
                    val byte = bytes[p].toInt() and 0xFF
                    out[(base + f) * h.channels] = states[0].step(byte and 0x0F)
                    f++
                    if (f < framesHere) {
                        out[(base + f) * h.channels] = states[0].step(byte shr 4)
                        f++
                    }
                    p++
                }
            } else {
                // Data is 4-byte groups (8 nibbles = 8 samples) alternating
                // between channels: group g belongs to channel g % channels
                // and fills frames (g / channels) * 8 + 1 .. + 8 of the block.
                var group = 0
                while (p < blockEnd) {
                    val ch = group % h.channels
                    val groupBase = 1 + (group / h.channels) * 8
                    if (groupBase >= framesHere) break
                    var s = 0
                    var q = p
                    while (s < 8 && q < blockEnd) {
                        val byte = bytes[q].toInt() and 0xFF
                        if (groupBase + s < framesHere)
                            out[(base + groupBase + s) * h.channels + ch] = states[ch].step(byte and 0x0F)
                        s++
                        if (groupBase + s < framesHere)
                            out[(base + groupBase + s) * h.channels + ch] = states[ch].step(byte shr 4)
                        s++
                        q++
                    }
                    p += 4
                    group++
                }
            }
            blockStart += h.blockAlign
            blockIndex++
        }
        return out
    }
}
