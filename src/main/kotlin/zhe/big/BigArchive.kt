package zhe.big

import zhe.io.BinReader
import zhe.io.FormatException

/** One file inside a BIG archive: where its bytes live and what they are called. */
data class BigEntry(val name: String, val offset: Long, val size: Long)

/**
 * Reader for EA's BIG archive format (.big), used by Generals / Zero Hour for
 * INI.big, W3D.big, Textures.big, Maps.big and every mod archive.
 *
 * Layout (verified against real archives):
 *   0  char[4]  magic "BIGF" (or "BIG4")
 *   4  u32 LE   total archive size in bytes
 *   8  u32 BE   number of files
 *  12  u32 BE   offset of the first file's data
 *  16  index    per file: u32 BE data offset, u32 BE data size,
 *               NUL-terminated ASCII name (backslash path, e.g. "Data\INI\Object.ini")
 * The index fields are big-endian while the archive-size field is little-endian;
 * that mix is a well-known quirk of the format.
 */
class BigArchive private constructor(
    private val bytes: ByteArray,
    override val magic: String,
    override val declaredSize: Long,
    override val firstFileOffset: Long,
    override val entries: List<BigEntry>
) : BigSource {
    private val byName: Map<String, BigEntry> = entries.associateBy { normalizeBigName(it.name) }

    /** Case-insensitive lookup; '/' and '\' are treated as the same separator. */
    override fun find(name: String): BigEntry? = byName[normalizeBigName(name)]

    override fun contains(name: String): Boolean = find(name) != null

    override fun extract(entry: BigEntry): ByteArray {
        val start = entry.offset
        val stop = start + entry.size
        if (start < 0 || stop > bytes.size) {
            throw FormatException(
                "entry '${entry.name}' range [$start, $stop) exceeds archive size ${bytes.size}"
            )
        }
        return bytes.copyOfRange(start.toInt(), stop.toInt())
    }

    override fun extract(name: String): ByteArray? = find(name)?.let { extract(it) }

    companion object {
        fun parse(bytes: ByteArray): BigArchive {
            val r = BinReader(bytes)
            val magic = r.latin1(4)
            if (magic != "BIGF" && magic != "BIG4") {
                throw FormatException("not a BIG archive: magic='$magic' (expected BIGF or BIG4)")
            }
            val declaredSize = r.u32le()
            val count = r.u32be()
            if (count > 1_000_000) throw FormatException("implausible BIG file count: $count")
            val firstFileOffset = r.u32be()
            val entries = ArrayList<BigEntry>(count.toInt())
            repeat(count.toInt()) {
                val offset = r.u32be()
                val size = r.u32be()
                val name = r.cString()
                entries += BigEntry(name, offset, size)
            }
            return BigArchive(bytes, magic, declaredSize, firstFileOffset, entries)
        }
    }
}
