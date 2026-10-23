package probe

import zhe.big.BigArchive
import zhe.map.ZhMap
import java.io.File

private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

fun main(args: Array<String>) {
    val arc = BigArchive.parse(File(args[0]).readBytes())
    val outDir = File(args[1]); outDir.mkdirs()
    val dumpNames = setOf(
        "bug_savedgameandenabledfolders.map", "tournament tundra.map",
        "md_shellmap.map", "md_gla05.map"
    )
    println("map,tiles,blendSize,u32[0],u32==tiles,sizePerTileX1000")
    for (e in arc.entries.filter { it.name.lowercase().endsWith(".map") }) {
        val base = baseName(e.name)
        val m = try { ZhMap.parse(arc.extract(e)) } catch (ex: Exception) { continue }
        val hm = m.heightMap ?: continue
        val sec = m.section("BlendTileData") ?: continue
        val bytes = m.sectionBytes("BlendTileData") ?: continue
        val u32 = (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8) or
            ((bytes[2].toInt() and 0xFF) shl 16) or ((bytes[3].toInt() and 0xFF) shl 24)
        val tiles = hm.width * hm.height
        println("$base,$tiles,${sec.size},$u32,${u32 == tiles},${sec.size * 1000 / tiles}")
        if (base.lowercase() in dumpNames) {
            val f = File(outDir, "blend-" + base.replace(' ', '_') + ".bin")
            f.writeBytes(bytes)
            val hmFile = File(outDir, "heights-" + base.replace(' ', '_') + ".bin")
            hmFile.writeBytes(hm.samples)
            println("  dumped ${f.path} (${bytes.size} B); first 48 bytes: " +
                bytes.take(48).joinToString(" ") { "%02x".format(it) })
        }
    }
}
