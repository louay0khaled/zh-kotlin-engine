package zhe.io

/** Thrown when a binary or text asset does not match the expected format. */
class FormatException(message: String) : Exception(message)

/**
 * Bounds-checked cursor over a byte range with little/big-endian primitives.
 * All multi-byte integers in the game's formats are read through here so a
 * truncated file fails loudly instead of silently producing garbage.
 */
class BinReader(
    val bytes: ByteArray,
    var pos: Int = 0,
    val end: Int = bytes.size
) {
    val remaining: Int get() = end - pos

    fun require(n: Int) {
        if (n < 0 || pos + n > end) {
            throw FormatException("unexpected end of data at offset $pos (need $n bytes, have $remaining)")
        }
    }

    private fun b(i: Int): Int = bytes[i].toInt() and 0xFF

    fun u8(): Int {
        require(1)
        return b(pos++)
    }

    fun u16le(): Int {
        require(2)
        val v = b(pos) or (b(pos + 1) shl 8)
        pos += 2
        return v
    }

    fun u16be(): Int {
        require(2)
        val v = (b(pos) shl 8) or b(pos + 1)
        pos += 2
        return v
    }

    /** Unsigned 32-bit little-endian, returned as Long so values > 2^31 stay positive. */
    fun u32le(): Long {
        require(4)
        val v = b(pos).toLong() or (b(pos + 1).toLong() shl 8) or
            (b(pos + 2).toLong() shl 16) or (b(pos + 3).toLong() shl 24)
        pos += 4
        return v
    }

    /** Unsigned 32-bit big-endian (the BIG archive index is big-endian). */
    fun u32be(): Long {
        require(4)
        val v = (b(pos).toLong() shl 24) or (b(pos + 1).toLong() shl 16) or
            (b(pos + 2).toLong() shl 8) or b(pos + 3).toLong()
        pos += 4
        return v
    }

    fun f32le(): Float = Float.fromBits(u32le().toInt())

    fun bytes(n: Int): ByteArray {
        require(n)
        val out = bytes.copyOfRange(pos, pos + n)
        pos += n
        return out
    }

    /** Fixed-length byte field decoded 1:1 (ISO-8859-1 never fails and preserves ASCII exactly). */
    fun latin1(n: Int): String = String(bytes(n), Charsets.ISO_8859_1)

    /** Fixed-length name field: bytes up to the first NUL, trimmed. */
    fun fixedName(n: Int): String {
        val raw = bytes(n)
        val stop = raw.indexOf(0)
        val len = if (stop >= 0) stop else raw.size
        return String(raw, 0, len, Charsets.ISO_8859_1).trim()
    }

    /** NUL-terminated string starting at the cursor. */
    fun cString(): String {
        val start = pos
        var i = pos
        while (i < end && bytes[i] != 0.toByte()) i++
        if (i >= end) throw FormatException("unterminated string at offset $start")
        val s = String(bytes, start, i - start, Charsets.ISO_8859_1)
        pos = i + 1
        return s
    }

    fun skip(n: Int) {
        require(n)
        pos += n
    }
}
