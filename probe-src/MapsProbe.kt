package probe

import zhe.big.BigArchive
import zhe.ini.IniParser
import java.io.File

fun hexDump(b: ByteArray, n: Int): String {
    val sb = StringBuilder()
    for (i in 0 until minOf(n, b.size)) {
        if (i % 16 == 0) sb.append("\n%08x  ".format(i))
        sb.append("%02x ".format(b[i]))
        if (i % 16 == 15) {
            sb.append(" |")
            for (j in i - 15..i) sb.append(if (b[j] in 32..126) b[j].toInt().toChar() else '.')
            sb.append("|")
        }
    }
    return sb.toString()
}

fun main(args: Array<String>) {
    // ---- MapCache.ini ----
    val cacheDoc = IniParser.parse(File(args[1]).readBytes())
    val cacheBlocks = cacheDoc.blocks("MapCache")
    println("MAPCACHE: ${cacheBlocks.size} MapCache entries")
    cacheBlocks.take(5).forEach { b ->
        println("  map: size=${b.field("fileSize")} crc=${b.field("fileCRC")} official=${b.field("isOfficial")}")
    }

    // ---- MapsZH.big ----
    val bytes = File(args[0]).readBytes()
    val arc = BigArchive.parse(bytes)
    println("MAPS ARCHIVE: magic=${arc.magic} declared=${arc.declaredSize} actual=${bytes.size} match=${arc.declaredSize == bytes.size.toLong()}")
    println("ENTRIES: ${arc.entries.size}")
    val byExt = arc.entries.groupingBy { it.name.substringAfterLast('.', "").lowercase() }.eachCount()
    println("BY EXT: " + byExt.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key}=${it.value}" })
    var ok = 0
    for (e in arc.entries) { check(arc.extract(e).size.toLong() == e.size); ok++ }
    println("EXTRACTED OK: $ok/${arc.entries.size}")

    val maps = arc.entries.filter { it.name.lowercase().endsWith(".map") }.sortedBy { it.size }
    if (maps.isNotEmpty()) {
        println("MAP SIZES: smallest=${maps.first().size} largest=${maps.last().size}")
        println("FIRST MAPS: " + maps.take(8).joinToString(", ") { "${it.name.substringAfterLast('\\')} (${it.size} B)" })
        val smallest = maps.first()
        val data = arc.extract(smallest)
        println("SMALLEST MAP: ${smallest.name} (${data.size} B)")
        println("HEAD:" + hexDump(data, 96))
        // Generic chunk recon: [4-char id][u32 LE size] stepping from offset 0.
        var off = 0
        var steps = 0
        val seen = mutableListOf<String>()
        while (off + 8 <= data.size && steps < 40) {
            val id = String(data, off, 4, Charsets.US_ASCII)
            val size = (data[off + 4].toLong() and 0xFF) or ((data[off + 5].toLong() and 0xFF) shl 8) or
                ((data[off + 6].toLong() and 0xFF) shl 16) or ((data[off + 7].toLong() and 0xFF) shl 24)
            if (!id.all { it.code in 32..126 } || size < 0 || off + 8 + size > data.size) {
                println("CHUNK WALK STOP at off=$off id='$id' size=$size (not a clean chunk header)")
                break
            }
            seen += "'$id' @ $off size=$size"
            off += (8 + size).toInt()
            steps++
        }
        println("TOP-LEVEL CHUNKS (${seen.size}): " + seen.joinToString(", "))
        println("WALK END: off=$off of ${data.size}")
    }
}
