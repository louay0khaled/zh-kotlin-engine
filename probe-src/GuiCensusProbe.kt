package probe

import zhe.big.BigSource
import zhe.big.StreamedBigArchive
import zhe.gui.GuiFile
import zhe.gui.WndParser
import java.io.File

/**
 * Stage-4 slice 22 census: parses EVERY .wnd in WindowZH.big with the
 * new zhe.gui parser, extracts the files to out/gui/ for inspection,
 * and resolves every referenced image name through the game's own
 * chain — .wnd IMAGE name -> MappedImage definition (Data\INI\
 * MappedImages\*.INI, base Ini.big layered under ZH INIZH) -> texture
 * file (Art\Textures\*) in the layered texture archives.
 *
 * Args: <WindowZH.big> <Ini.big> <INIZH.big> <TexturesZH.big>
 *       <Textures.big> <W3DZH.big> <outGuiDir> <censusFile>
 * Exits non-zero if any .wnd fails to parse.
 */
fun main(args: Array<String>) {
    val windowBig = File(args[0])
    val iniBig = File(args[1])
    val iniZh = File(args[2])
    val texZh = File(args[3])
    val texBase = File(args[4])
    val w3dZh = File(args[5])
    val outGuiDir = File(args[6])
    val censusFile = File(args[7])

    val out = StringBuilder()
    fun line(s: String = "") {
        out.append(s).append('\n')
        println(s)
    }

    // ---- parse + extract every .wnd --------------------------------------
    val parsed = ArrayList<Pair<String, GuiFile>>()
    var parseFailures = 0
    StreamedBigArchive(windowBig).use { big ->
        val wndEntries = big.entries
            .filter { it.name.lowercase().endsWith(".wnd") }
            .sortedBy { it.name.lowercase() }
        line("== .wnd files in ${windowBig.name}: ${wndEntries.size} ==")
        for (e in wndEntries) {
            val bytes = big.extract(e)
            val target = File(outGuiDir, e.name.replace('\\', '/'))
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
            try {
                parsed += e.name to WndParser.parseBytes(bytes, e.name)
            } catch (ex: Exception) {
                parseFailures++
                line("PARSE FAILURE ${e.name}: ${ex.message}")
            }
        }
    }

    line()
    line("== per-file census (windows / types / maxDepth / images / texts) ==")
    var totalWindows = 0
    val totalByType = sortedMapOf<String, Int>()
    val refCounts = LinkedHashMap<String, Int>() // image name -> referencing windows
    for ((name, file) in parsed) {
        val wins = file.walk()
        totalWindows += wins.size
        val byType = wins.groupingBy { it.typeRaw }.eachCount()
        byType.forEach { (t, c) -> totalByType[t] = (totalByType[t] ?: 0) + c }
        val maxDepth = wins.maxOf { it.depth }
        val images = file.imageRefs()
        val texts = wins.count { it.text != null }
        for (w in wins) for (img in w.imageRefs) {
            if (img != "NoImage") refCounts[img] = (refCounts[img] ?: 0) + 1
        }
        line(
            "$name\twindows=${wins.size}\tdepth=$maxDepth\timages=${images.size}\ttexts=$texts\t" +
                byType.entries.sortedByDescending { it.value }
                    .joinToString(",") { "${it.key}:${it.value}" }
        )
    }
    line()
    line("TOTAL windows=$totalWindows across ${parsed.size} files; parse failures=$parseFailures")
    line("TOTAL by type: " + totalByType.entries.sortedByDescending { it.value }
        .joinToString(", ") { "${it.key}:${it.value}" })
    line("TOTAL distinct image refs (excl. NoImage sentinel): ${refCounts.size}")

    // ---- MappedImage layer (base Ini.big under ZH INIZH) ------------------
    val mapped = LinkedHashMap<String, String>() // lowercase image name -> texture file
    var mappedDefs = 0
    fun loadMapped(big: BigSource, layer: String) {
        for (e in big.entries) {
            if (!e.name.lowercase().replace('/', '\\').contains("data\\ini\\mappedimages\\")) continue
            val text = String(big.extract(e), Charsets.ISO_8859_1)
            var current: String? = null
            for (raw in text.split('\n')) {
                val t = raw.trim()
                if (t.startsWith(";") || t.isEmpty()) continue
                if (t.startsWith("MappedImage ", ignoreCase = true)) {
                    current = t.split(Regex("\\s+")).getOrNull(1)?.lowercase()
                } else if (current != null && t.startsWith("Texture =", ignoreCase = true)) {
                    val tex = t.substringAfter('=').trim()
                    if (tex.isNotEmpty()) {
                        mapped[current] = tex
                        mappedDefs++
                        current = null
                    }
                }
            }
        }
        line("MappedImage layer $layer: cumulative definitions=$mappedDefs, distinct names=${mapped.size}")
    }
    StreamedBigArchive(iniBig).use { loadMapped(it, "Ini.big (base)") }
    StreamedBigArchive(iniZh).use { loadMapped(it, "INIZH (ZH override)") }

    // ---- texture file index ----------------------------------------------
    val textureFiles = HashSet<String>() // lowercase basenames with extension
    val textureStems = HashSet<String>() // lowercase basenames without extension
    fun indexTextures(f: File) {
        if (!f.exists()) {
            line("texture archive MISSING: ${f.path}")
            return
        }
        StreamedBigArchive(f).use { big ->
            for (e in big.entries) {
                val base = e.name.replace('\\', '/').substringAfterLast('/').lowercase()
                textureFiles += base
                textureStems += base.substringBeforeLast('.', base)
            }
            line("texture index ${f.name}: ${big.entries.size} entries")
        }
    }
    indexTextures(windowBig)
    indexTextures(texZh)
    indexTextures(texBase)
    indexTextures(w3dZh)

    // ---- resolution --------------------------------------------------------
    line()
    line("== image reference resolution ==")
    var full = 0
    var mappedNoTexture = 0
    var direct = 0
    var unresolved = 0
    val rows = ArrayList<String>()
    for ((name, refs) in refCounts.entries.sortedBy { it.key.lowercase() }) {
        val key = name.lowercase()
        val tex = mapped[key]
        val status: String
        when {
            tex != null && tex.lowercase() in textureFiles -> {
                status = "RESOLVED mapped->$tex"
                full++
            }
            tex != null -> {
                status = "MAPPED-NO-TEXTURE mapped->$tex"
                mappedNoTexture++
            }
            key in textureStems -> {
                status = "RESOLVED direct-texture"
                direct++
            }
            else -> {
                status = "UNRESOLVED"
                unresolved++
            }
        }
        rows += "$name\trefs=$refs\t$status"
    }
    val total = refCounts.size
    fun pct(n: Int) = if (total == 0) "0.0" else String.format("%.1f", 100.0 * n / total)
    line("distinct refs=$total resolved(full chain)=$full (${pct(full)}%) " +
        "direct-texture=$direct (${pct(direct)}%) mapped-no-texture=$mappedNoTexture unresolved=$unresolved (${pct(unresolved)}%)")
    line("hit rate (full chain + direct) = ${pct(full + direct)}%")
    line()
    line("== every referenced image, with resolution status ==")
    rows.forEach { line(it) }

    censusFile.parentFile?.mkdirs()
    censusFile.writeText(out.toString())
    println("census written to ${censusFile.path}")
    if (parseFailures > 0) kotlin.system.exitProcess(1)
}
