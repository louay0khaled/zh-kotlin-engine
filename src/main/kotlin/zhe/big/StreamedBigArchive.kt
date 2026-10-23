package zhe.big

import zhe.io.BinReader
import zhe.io.FormatException
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * Streaming reader for a BIG archive on disk (slice 11). Construction
 * reads only the 16-byte header and the index region that precedes the
 * first file's data (a few hundred KB even for the largest retail
 * archives); entry payloads are never held — every [extract] seeks and
 * reads exactly that entry's bytes. This is what lets the Android scene
 * builder work over W3DZH.big (190 MB) + W3D.big (185 MB) +
 * Textures.big (333 MB) + the terrain archives inside a phone heap.
 *
 * The index parse mirrors [BigArchive.parse] field-for-field (same
 * endianness quirk, same implausible-count guard, same name
 * normalization, last duplicate wins), and the test suite proves the
 * two implementations agree on every real archive on disk.
 *
 * [extract] is synchronized: one [RandomAccessFile] cursor is shared.
 * Callers own the instance and should [close] it when done; the JVM
 * probes and the Android loader keep theirs for the data's lifetime.
 */
class StreamedBigArchive(val file: File) : BigSource, Closeable {

    private val raf = RandomAccessFile(file, "r")
    private val fileLength: Long = raf.length()

    override val magic: String
    override val declaredSize: Long
    override val firstFileOffset: Long
    override val entries: List<BigEntry>

    private val byName: Map<String, BigEntry>

    init {
        try {
            val header = ByteArray(16)
            raf.readFully(header)
            val hr = BinReader(header)
            val parsedMagic = hr.latin1(4)
            if (parsedMagic != "BIGF" && parsedMagic != "BIG4") {
                throw FormatException("not a BIG archive: magic='$parsedMagic' (expected BIGF or BIG4)")
            }
            magic = parsedMagic
            declaredSize = hr.u32le()
            val count = hr.u32be()
            if (count > 1_000_000) throw FormatException("implausible BIG file count: $count")
            firstFileOffset = hr.u32be()
            if (firstFileOffset < 16 || firstFileOffset > fileLength) {
                throw FormatException(
                    "implausible BIG first file offset: $firstFileOffset (file is $fileLength bytes)"
                )
            }
            val indexBytes = ByteArray((firstFileOffset - 16).toInt())
            raf.readFully(indexBytes)
            val r = BinReader(indexBytes)
            val parsed = ArrayList<BigEntry>(count.toInt())
            repeat(count.toInt()) {
                val offset = r.u32be()
                val size = r.u32be()
                val name = r.cString()
                parsed += BigEntry(name, offset, size)
            }
            entries = parsed
            byName = entries.associateBy { normalizeBigName(it.name) }
        } catch (e: Exception) {
            try {
                raf.close()
            } catch (_: Exception) {
                // The parse failure is the error that matters.
            }
            throw e
        }
    }

    override fun find(name: String): BigEntry? = byName[normalizeBigName(name)]

    override fun contains(name: String): Boolean = find(name) != null

    override fun extract(entry: BigEntry): ByteArray {
        val start = entry.offset
        val stop = start + entry.size
        if (start < 0 || entry.size < 0 || entry.size > Int.MAX_VALUE || stop > fileLength) {
            throw FormatException(
                "entry '${entry.name}' range [$start, $stop) exceeds archive size $fileLength"
            )
        }
        val out = ByteArray(entry.size.toInt())
        synchronized(raf) {
            raf.seek(start)
            raf.readFully(out)
        }
        return out
    }

    override fun extract(name: String): ByteArray? = find(name)?.let { extract(it) }

    override fun close() {
        raf.close()
    }
}
