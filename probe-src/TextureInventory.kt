package probe

import zhe.big.BigArchive
import zhe.dds.DdsParser
import zhe.map.TgaImage
import java.io.File

/** Inventory of data/TexturesZH.big: entry counts by path prefix + extension,
 * header-level decode of every texture, and coverage of the Texture files
 * named by Terrain.ini (both the retail tree and the Default tree). */
fun main(args: Array<String>) {
    val texArc = BigArchive.parse(File(args[0]).readBytes())
    val inizh = BigArchive.parse(File(args[1]).readBytes())
    println("ARCHIVE: declaredSize=${texArc.declaredSize} entries=${texArc.entries.size}")

    val byExt = texArc.entries.groupingBy {
        it.name.substringAfterLast('\\').substringAfterLast('/').substringAfterLast('.', "").lowercase()
    }.eachCount().toSortedMap()
    println("BY EXTENSION: " + byExt.entries.joinToString(", ") { "${it.key.ifEmpty { "<none>" }}=${it.value}" })
    val prefixes = texArc.entries.groupingBy {
        it.name.replace('/', '\\').substringBeforeLast('\\', "<root>")
    }.eachCount().toSortedMap()
    println("BY PREFIX: " + prefixes.entries.joinToString(", ") { "${it.key}=${it.value}" })
    println("SAMPLE NAMES:")
    texArc.entries.take(6).forEach { println("  ${it.name} (${it.size} B)") }
    texArc.entries.filter { it.name.lowercase().endsWith(".tga") }.take(8).forEach { println("  TGA: ${it.name} (${it.size} B)") }

    // Decode every header.
    var tgaOk = 0; var ddsOk = 0; var fail = 0
    var fullDecodes = 0; var decodeFails = 0; var decodedPixels = 0L
    val dims = LinkedHashMap<String, Int>()
    for (e in texArc.entries) {
        val bytes = texArc.extract(e)
        val name = e.name.lowercase()
        try {
            when {
                name.endsWith(".dds") -> {
                    val d = DdsParser.parse(bytes); ddsOk++
                    val key = "DDS ${d.formatName} ${d.width}x${d.height} mips=${d.mipMapCount}"
                    dims[key] = (dims[key] ?: 0) + 1
                    // Full pixel decode of level 0 — proves DdsImage on every real file.
                    try {
                        val img = zhe.dds.DdsImage.decode(bytes)
                        fullDecodes++
                        decodedPixels += img.argb.size.toLong()
                    } catch (ex: Exception) {
                        decodeFails++
                        if (decodeFails <= 5) println("  FULL DECODE FAIL ${e.name}: ${ex.message}")
                    }
                }
                name.endsWith(".tga") -> {
                    val t = TgaImage.parse(bytes); tgaOk++
                    val key = "TGA ${t.width}x${t.height}"
                    dims[key] = (dims[key] ?: 0) + 1
                }
                else -> fail++
            }
        } catch (ex: Exception) { fail++; println("  DECODE FAIL ${e.name}: ${ex.message}") }
    }
    println("DECODED: dds=$ddsOk tga=$tgaOk fail=$fail")
    println("FULL PIXEL DECODE (DdsImage, level 0): ok=$fullDecodes fail=$decodeFails pixels=$decodedPixels")
    // The three terrain textures Terrain.ini can resolve in this archive, decoded:
    for (stem in listOf("trtasflt", "tmdirt15a", "tlcliff01b")) {
        val e = texArc.find("Art\\Textures\\$stem.dds") ?: continue
        val img = zhe.dds.DdsImage.decode(texArc.extract(e))
        val avg = img.averageColor()
        println("  TERRAIN TEXTURE $stem.dds: ${img.width}x${img.height} avgRGB=(${avg.first},${avg.second},${avg.third})")
    }
    println("FORMATS/DIMENSIONS:")
    dims.entries.sortedByDescending { it.value }.take(30).forEach { println("  ${it.key} x${it.value}") }

    // ---- Terrain.ini coverage: every Texture file it names ----
    val terrainFiles = LinkedHashSet<String>()
    for (suffix in listOf("default\\terrain.ini", "\\terrain.ini")) {
        val e = inizh.entries.firstOrNull {
            val n = it.name.lowercase().replace('/', '\\')
            n.endsWith(suffix) && (suffix.startsWith("default") == n.contains("\\default\\"))
        } ?: continue
        val doc = zhe.ini.IniParser.parse(inizh.extract(e))
        for (b in doc.blocks("Terrain")) b.field("Texture")?.let { terrainFiles += it.trim() }
        println("TERRAIN.INI from ${e.name}: cumulative distinct Texture files=${terrainFiles.size}")
    }
    fun stem(name: String) = name.substringAfterLast('\\').substringAfterLast('/')
        .substringBeforeLast('.').lowercase()
    val archiveStems = texArc.entries.map { stem(it.name) }.toSet()
    val missing = terrainFiles.filter { stem(it) !in archiveStems }
    val presentDds = terrainFiles.count { f ->
        texArc.find("Art\\Textures\\" + f.substringBeforeLast('.') + ".dds") != null ||
            texArc.find("Art\\Textures\\" + f) != null
    }
    println("TERRAIN.INI TEXTURE FILES: total=${terrainFiles.size} present(by file)=$presentDds present(by stem)=${terrainFiles.size - missing.size} missing=${missing.size}")
    missing.forEach { println("  MISSING: $it") }

    // ---- Optional extra archives (args[2..]: data/TerrainZH.big, data/Terrain.big, ...) ----
    val seenStems = archiveStems.toMutableSet()
    for (ai in 2 until args.size) {
        val arcFile = File(args[ai])
        val arc = BigArchive.parse(arcFile.readBytes())
        println("==================== EXTRA ARCHIVE ${ai - 1}: ${arcFile.name} ====================")
        println("ARCHIVE: declaredSize=${arc.declaredSize} entries=${arc.entries.size}")
        val byExt = arc.entries.groupingBy {
            it.name.substringAfterLast('\\').substringAfterLast('/').substringAfterLast('.', "").lowercase()
        }.eachCount().toSortedMap()
        println("BY EXTENSION: " + byExt.entries.joinToString(", ") { "${it.key.ifEmpty { "<none>" }}=${it.value}" })
        val prefixes = arc.entries.groupingBy {
            it.name.replace('/', '\\').substringBeforeLast('\\', "<root>")
        }.eachCount().toSortedMap()
        println("BY PREFIX: " + prefixes.entries.joinToString(", ") { "${it.key}=${it.value}" })
        // Families: PT* = prop/vegetation dressing textures; the rest are ground tiles.
        fun baseOf(n: String) = n.substringAfterLast('\\').substringAfterLast('/')
        val prop = arc.entries.filter { baseOf(it.name).startsWith("PT", ignoreCase = true) }
        val ground = arc.entries.filterNot { baseOf(it.name).startsWith("PT", ignoreCase = true) }
        println("FAMILIES: PT* prop/vegetation=${prop.size}, ground tiles=${ground.size}")
        println("GROUND TILE FILES:")
        ground.forEach { println("  ${it.name} (${it.size} B)") }
        // Decode check: every entry through the TGA reader.
        var ok = 0; var fail = 0; var pixels = 0L
        val dims = LinkedHashMap<String, Int>()
        for (e in arc.entries) {
            try {
                val t = TgaImage.parse(arc.extract(e))
                ok++; pixels += t.argb.size.toLong()
                val key = "TGA ${t.width}x${t.height}"; dims[key] = (dims[key] ?: 0) + 1
            } catch (ex: Exception) { fail++; println("  DECODE FAIL ${e.name}: ${ex.message}") }
        }
        println("DECODED (TgaImage): ok=$ok fail=$fail pixels=$pixels")
        println("FORMATS/DIMENSIONS: " + dims.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} x${it.value}" })
        // Terrain.ini resolution contributed by this archive.
        val arcStems = arc.entries.map { stem(it.name) }.toSet()
        val present = terrainFiles.filter { stem(it) in arcStems }
        val newOnes = present.filter { stem(it) !in seenStems }
        println("TERRAIN.INI FILES RESOLVED BY ${arcFile.name} (by stem): ${present.size}")
        present.forEach { println("  RESOLVED: $it") }
        println("OF WHICH NEW (not resolvable from any previous archive): ${newOnes.size}")
        newOnes.forEach { println("  NEW: $it") }
        seenStems += arcStems
        val combined = terrainFiles.count { stem(it) in seenStems }
        println("COMBINED RESOLVABLE TERRAIN.INI FILES (all archives so far): $combined/${terrainFiles.size}; REMAINING MISSING: ${terrainFiles.size - combined}")
        if (ai == args.size - 1 && combined < terrainFiles.size) {
            terrainFiles.filter { stem(it) !in seenStems }.forEach { println("  STILL MISSING: $it") }
        }
    }
}
