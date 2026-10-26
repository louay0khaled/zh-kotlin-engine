package zhe.big

import java.io.ByteArrayOutputStream

/**
 * Writer for EA's BIG archive format (.big) — the counterpart of
 * [BigArchive] / [StreamedBigArchive]. Slice 24 lays the groundwork
 * for a Zero Hour UI override mod: a .big whose entries shadow the
 * retail ones by the game's own load-order rule (the mechanism
 * ControlBar Pro and the Community Patch already use), so packing a
 * spec-valid archive is the first thing that has to be provably right.
 *
 * The layout written here is byte-for-byte the layout the readers
 * parse (see [BigArchive]'s header comment):
 *   0  char[4]  magic "BIGF"
 *   4  u32 LE   total archive size in bytes
 *   8  u32 BE   number of files
 *  12  u32 BE   offset of the first file's data (= 16 + index size)
 *  16  index    per file: u32 BE data offset, u32 BE data size,
 *               NUL-terminated ASCII name
 *  ..  payloads concatenated in index order, no padding or alignment.
 *
 * The test suite proves the round trip twice over: writer output
 * parses back through both readers with byte-identical payloads, and
 * for the same inputs the writer reproduces the hand-built fixture
 * archive byte-for-byte.
 */
object BigWriter {

    /**
     * Build a complete BIG archive from [entries] (archive name ->
     * payload), payloads laid out in the given order.
     *
     * Names must be non-empty ASCII with no NUL — the retail corpus is
     * backslash paths like "Window\Menus\MainMenu.wnd", and the
     * readers treat names case-insensitively with '/' == '\\', so two
     * entries whose names collide under that normalization are
     * rejected instead of silently shadowing each other.
     */
    fun build(entries: List<Pair<String, ByteArray>>): ByteArray {
        val seen = HashSet<String>()
        var indexSize = 0
        for ((name, _) in entries) {
            validateName(name)
            val key = normalizeBigName(name)
            require(seen.add(key)) { "duplicate BIG entry name after normalization: '$name'" }
            indexSize += 8 + name.length + 1
        }
        val firstFileOffset = 16L + indexSize
        var total = firstFileOffset
        for ((_, bytes) in entries) total += bytes.size
        require(total <= 0xFFFF_FFFFL) { "BIG archive too large: $total bytes" }

        val out = ByteArrayOutputStream(total.toInt())
        fun u32le(v: Long) {
            out.write((v and 0xFF).toInt())
            out.write(((v shr 8) and 0xFF).toInt())
            out.write(((v shr 16) and 0xFF).toInt())
            out.write(((v shr 24) and 0xFF).toInt())
        }
        fun u32be(v: Long) {
            out.write(((v shr 24) and 0xFF).toInt())
            out.write(((v shr 16) and 0xFF).toInt())
            out.write(((v shr 8) and 0xFF).toInt())
            out.write((v and 0xFF).toInt())
        }

        out.write(byteArrayOf('B'.code.toByte(), 'I'.code.toByte(), 'G'.code.toByte(), 'F'.code.toByte()))
        u32le(total)
        u32be(entries.size.toLong())
        u32be(firstFileOffset)
        var offset = firstFileOffset
        for ((name, bytes) in entries) {
            u32be(offset)
            u32be(bytes.size.toLong())
            out.write(name.toByteArray(Charsets.US_ASCII))
            out.write(0)
            offset += bytes.size
        }
        for ((_, bytes) in entries) out.write(bytes)
        return out.toByteArray()
    }

    private fun validateName(name: String) {
        require(name.isNotEmpty()) { "BIG entry name must not be empty" }
        for (c in name) {
            require(c.code in 1..0x7F) {
                "BIG entry name must be plain ASCII without NUL: '$name'"
            }
        }
    }
}
