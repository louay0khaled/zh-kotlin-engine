package zhe.map

import zhe.io.FormatException

/**
 * EA "RefPack" (also called QFS) decompression — the compression used inside
 * the EAR wrapper of .map files and several other EA formats of the era.
 *
 * Stream layout:
 *   0  u8   0x10 (flags byte; bit 0x01 would mean a 4-byte big-endian size
 *           follows instead of the 3-byte one — not seen in .map files)
 *   1  u8   0xFB (magic)
 *   2  u24 BE  decompressed size
 *   5  ...  command stream, terminated by an end opcode (0xFC..0xFF)
 *
 * Commands (first byte c decides; plain literals always come FIRST within a
 * command, then the back-reference copy, which reads byte-by-byte from
 * `outPos - copyOffset` so overlapping copies repeat patterns):
 *   0xE0..0xFB  literal run:        count = ((c & 0x1F) << 2) + 4 literal bytes
 *   0xC0..0xDF  4-byte command:     plain = c & 3,
 *                                   copyCount  = ((c & 0x0C) << 6) + c4 + 5,
 *                                   copyOffset = ((c & 0x10) << 12) + (c2 << 8) + c3 + 1
 *   0x80..0xBF  3-byte command:     plain = (c2 & 0xC0) >> 6,
 *                                   copyCount  = (c & 0x3F) + 4,
 *                                   copyOffset = ((c2 & 0x3F) << 8) + c3 + 1
 *   0x00..0x7F  2-byte command:     plain = c & 3,
 *                                   copyCount  = ((c & 0x1C) >> 2) + 3,
 *                                   copyOffset = ((c & 0x60) << 3) + c2 + 1
 *   0xFC..0xFF  end:                (c & 3) trailing literal bytes, then done
 *
 * Verified against real MapsZH.big maps: the decompressed length matches the
 * declared size exactly and the consumed input ends one byte before the end of
 * the stored .map entry on every map tested.
 */
object RefPack {

    private const val MAX_DECOMPRESSED = 1 shl 30 // 1 GiB sanity cap

    /**
     * Decompresses the RefPack stream that starts at [offset] in [src].
     * [expectedSize] is the decompressed size declared by the outer container
     * (the EAR header for .map files); the stream's own header must agree.
     * Returns exactly [expectedSize] bytes.
     */
    fun decompress(src: ByteArray, offset: Int, expectedSize: Int): ByteArray {
        if (offset < 0 || offset + 5 > src.size) {
            throw FormatException("RefPack stream at offset $offset is truncated (no 5-byte header)")
        }
        if (src[offset] != 0x10.toByte() || src[offset + 1] != 0xFB.toByte()) {
            throw FormatException(
                "bad RefPack header at offset $offset: " +
                    "%02x %02x (expected 10 fb)".format(src[offset], src[offset + 1])
            )
        }
        val declared = ((src[offset + 2].toInt() and 0xFF) shl 16) or
            ((src[offset + 3].toInt() and 0xFF) shl 8) or
            (src[offset + 4].toInt() and 0xFF)
        if (declared != expectedSize) {
            throw FormatException("RefPack size mismatch: header declares $declared, container declares $expectedSize")
        }
        if (declared < 0 || declared > MAX_DECOMPRESSED) {
            throw FormatException("implausible RefPack decompressed size: $declared")
        }

        val out = ByteArray(declared)
        var ip = offset + 5
        var op = 0

        fun literals(n: Int) {
            if (n == 0) return
            if (ip + n > src.size) throw FormatException("RefPack literal run overruns input at $ip")
            if (op + n > declared) throw FormatException("RefPack literal run overruns output at $op")
            src.copyInto(out, op, ip, ip + n)
            ip += n
            op += n
        }

        fun copyBack(copyOffset: Int, n: Int) {
            var from = op - copyOffset
            if (from < 0) throw FormatException("RefPack back-reference offset $copyOffset reaches before output start")
            if (op + n > declared) throw FormatException("RefPack back-reference copy overruns output at $op")
            repeat(n) { out[op++] = out[from++] }
        }

        fun nextByte(what: String): Int {
            if (ip >= src.size) throw FormatException("RefPack stream truncated while reading $what")
            return src[ip++].toInt() and 0xFF
        }

        while (true) {
            val c = nextByte("command byte")
            when {
                c >= 0xFC -> {
                    literals(c and 0x03)
                    if (op != declared) {
                        throw FormatException("RefPack produced $op bytes, expected $declared")
                    }
                    return out
                }
                c >= 0xE0 -> literals(((c and 0x1F) shl 2) + 4)
                c >= 0xC0 -> {
                    val c2 = nextByte("4-byte command")
                    val c3 = nextByte("4-byte command")
                    val c4 = nextByte("4-byte command")
                    literals(c and 0x03)
                    copyBack(((c and 0x10) shl 12) + (c2 shl 8) + c3 + 1, ((c and 0x0C) shl 6) + c4 + 5)
                }
                c >= 0x80 -> {
                    val c2 = nextByte("3-byte command")
                    val c3 = nextByte("3-byte command")
                    literals((c2 and 0xC0) shr 6)
                    copyBack(((c2 and 0x3F) shl 8) + c3 + 1, (c and 0x3F) + 4)
                }
                else -> {
                    val c2 = nextByte("2-byte command")
                    literals(c and 0x03)
                    copyBack(((c and 0x60) shl 3) + c2 + 1, ((c and 0x1C) shr 2) + 3)
                }
            }
        }
    }
}
