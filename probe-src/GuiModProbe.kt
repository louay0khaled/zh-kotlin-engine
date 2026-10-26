package probe

import zhe.big.BigArchive
import zhe.big.BigWriter
import zhe.big.StreamedBigArchive
import zhe.dds.DdsParser
import zhe.gui.GuiImageResolver
import zhe.gui.GuiImageStatus
import zhe.gui.MappedImages
import zhe.gui.WndParser
import zhe.io.BinReader
import java.io.File
import kotlin.system.exitProcess

/**
 * Stage-4 slice 24: groundwork for a Zero Hour UI override mod — a
 * .big that layers above the game files and shadows the retail GUI
 * entries by the game's own load-order rule (the ControlBar Pro /
 * Community Patch mechanism). NO art is redesigned here; this probe
 * produces the verified foundation a reskin will stand on:
 *
 *  1. GUI ART INVENTORY (out/gui-mod-inventory.txt): for the three
 *     mod surfaces (MainMenu, SkirmishGameOptionsMenu, ControlBar)
 *     every texture resolved through the game's own MappedImage
 *     chain, with the texture's archive, its REAL header dimensions
 *     and format (DDS/TGA headers read from the actual archive
 *     entries), and the atlas sub-rect when the MappedImage defines
 *     one — plus per-surface totals of distinct texture files.
 *  2. SKELETON ARCHIVE (out/zh-ui-mod-skeleton.big): the three .wnd
 *     files packed UNMODIFIED (byte-identical payloads from
 *     WindowZH.big) with zhe.big.BigWriter.
 *  3. ROUND-TRIP PROOF: the skeleton is re-opened with BOTH engine
 *     readers, its entries byte-compared against the WindowZH.big
 *     originals, and each extracted .wnd re-parsed with the zhe.gui
 *     parser — window counts must match the slice-22 census
 *     (MainMenu 63, Skirmish 73, ControlBar 98). Any mismatch exits
 *     non-zero, so build.sh re-validates all of it on every build.
 *
 * Args: <WindowZH.big> <Ini.big> <INIZH.big> <TexturesZH.big>
 *       <Textures.big> <W3DZH.big> <inventoryFile> <skeletonFile>
 */
fun main(args: Array<String>) {
    val windowBig = File(args[0])
    val iniBig = File(args[1])
    val iniZh = File(args[2])
    val texZh = File(args[3])
    val texBase = File(args[4])
    val w3dZh = File(args[5])
    val inventoryFile = File(args[6])
    val skeletonFile = File(args[7])

    val out = StringBuilder()
    fun line(s: String = "") {
        out.append(s).append('\n')
        println(s)
    }
    var failures = 0
    fun fail(what: String) {
        failures++
        line("FAIL: $what")
    }

    // The three mod surfaces and their slice-22 census window counts.
    val surfaces = listOf(
        "Window\\Menus\\MainMenu.wnd" to 63,
        "Window\\Menus\\SkirmishGameOptionsMenu.wnd" to 73,
        "Window\\ControlBar.wnd" to 98
    )

    line("== GUI MOD FOUNDATION (slice 24) ==")
    line("surfaces: ${surfaces.joinToString(", ") { it.first }}")

    // ---- MappedImage layers (base under ZH, as the game layers them) -----
    val mapped = MappedImages()
    fun loadMapped(f: File, layer: String) {
        StreamedBigArchive(f).use { big ->
            for (e in big.entries) {
                if (!e.name.lowercase().replace('/', '\\').contains("data\\ini\\mappedimages\\")) continue
                mapped.loadLayer(String(big.extract(e), Charsets.ISO_8859_1))
            }
        }
        line("MappedImages after $layer: ${mapped.size} definitions")
    }
    loadMapped(iniBig, "Ini.big (base)")
    loadMapped(iniZh, "INIZH (ZH override)")

    // ---- texture index with archive attribution (first layer wins) -------
    // basename -> (archive file, full entry name); matches the resolver's
    // own index order in GuiMenuProbe (WindowZH, TexturesZH, Textures, W3DZH).
    val textureOwner = LinkedHashMap<String, Pair<File, String>>()
    val resolverIndex = LinkedHashMap<String, String>()
    fun indexTextures(f: File) {
        if (!f.exists()) {
            line("texture archive MISSING: ${f.path}")
            return
        }
        StreamedBigArchive(f).use { big ->
            for (e in big.entries) {
                val base = e.name.replace('\\', '/').substringAfterLast('/').lowercase()
                if (textureOwner.putIfAbsent(base, f to e.name) == null) {
                    resolverIndex[base] = e.name
                }
            }
            line("texture index ${f.name}: ${big.entries.size} entries (cumulative files=${textureOwner.size})")
        }
    }
    indexTextures(windowBig)
    indexTextures(texZh)
    indexTextures(texBase)
    indexTextures(w3dZh)
    val resolver = GuiImageResolver(mapped, resolverIndex)

    // ---- texture headers, read from the real archive entries --------------
    data class TexHeader(val dims: String, val format: String)
    val headerCache = HashMap<String, TexHeader>() // "archive :: entry" -> header
    fun headerOfBytes(entry: String, bytes: ByteArray): TexHeader =
        when {
            entry.lowercase().endsWith(".dds") -> {
                val info = DdsParser.parse(bytes)
                TexHeader("${info.width}x${info.height}", "DDS ${info.formatName} mips=${info.mipMapCount}")
            }
            entry.lowercase().endsWith(".tga") -> {
                val r = BinReader(bytes)
                r.u8() // id length
                r.u8() // color map type
                val type = r.u8()
                r.u16le(); r.u16le(); r.u8() // color map spec
                r.u16le(); r.u16le() // x/y origin
                val w = r.u16le()
                val h = r.u16le()
                val bpp = r.u8()
                val rle = if (type in 9..11) " RLE" else ""
                TexHeader("${w}x${h}", "TGA type$type ${bpp}bpp$rle")
            }
            else -> TexHeader("?", "unknown extension (header not parsed)")
        }

    fun headerOf(archive: File, entry: String): TexHeader {
        val key = "${archive.name} :: $entry"
        headerCache[key]?.let { return it }
        val bytes = StreamedBigArchive(archive).use { it.extract(entry) }
        val header = if (bytes == null) {
            TexHeader("?", "ENTRY NOT EXTRACTABLE")
        } else try {
            headerOfBytes(entry, bytes)
        } catch (e: Exception) {
            TexHeader("?", "HEADER PARSE FAILED: ${e.javaClass.simpleName}: ${e.message}")
        }
        headerCache[key] = header
        return header
    }

    // ---- per-surface inventory ---------------------------------------------
    val originalPayloads = LinkedHashMap<String, ByteArray>()
    val allTextureFiles = LinkedHashSet<String>() // "archive :: entry"
    StreamedBigArchive(windowBig).use { big ->
        for ((surface, expectedWindows) in surfaces) {
            val bytes = big.extract(surface)
                ?: throw IllegalStateException("$surface missing from ${windowBig.name}")
            originalPayloads[surface] = bytes
            val file = WndParser.parseBytes(bytes, surface)
            val windows = file.walk().size
            line()
            line("== $surface ==")
            line("windows=$windows (slice-22 census: $expectedWindows)")
            if (windows != expectedWindows) fail("$surface window count $windows != census $expectedWindows")

            val refs = file.imageRefs()
                .filter { it != "NoImage" }
                .sortedBy { it.lowercase() }
            val surfaceFiles = LinkedHashSet<String>()
            val formatTally = sortedMapOf<String, Int>()
            var resolved = 0
            val unresolvedRows = ArrayList<String>()
            for (ref in refs) {
                val res = resolver.resolve(ref)
                if (!res.resolved) {
                    val mappedNote = res.mappedTexture?.let { " mapped->$it" } ?: ""
                    unresolvedRows += "$ref\t${res.status}$mappedNote"
                    continue
                }
                resolved++
                val entry = res.textureEntry!!
                val owner = textureOwner[entry.replace('\\', '/').substringAfterLast('/').lowercase()]
                if (owner == null) {
                    fail("$surface: no owner archive recorded for resolved entry $entry")
                    continue
                }
                val archiveFile = owner.first
                val header = headerOf(archiveFile, entry)
                val fileKey = "${archiveFile.name} :: $entry"
                if (surfaceFiles.add(fileKey)) {
                    formatTally[header.format] = (formatTally[header.format] ?: 0) + 1
                }
                val coords = res.coords
                val coordsText = when {
                    res.status == GuiImageStatus.RESOLVED_DIRECT -> "(whole file)"
                    coords != null -> "(${coords.left},${coords.top})-(${coords.right},${coords.bottom})" +
                        " ${coords.right - coords.left + 1}x${coords.bottom - coords.top + 1}"
                    else -> "-"
                }
                val declaredNote =
                    if (res.textureWidth > 0 && "${res.textureWidth}x${res.textureHeight}" != header.dims)
                        " INI-declares ${res.textureWidth}x${res.textureHeight}" else ""
                line(
                    "$ref\t${entry.replace('\\', '/').substringAfterLast('/')}\t$entry\t${archiveFile.name}" +
                        "\t${header.dims}\t${header.format}\tcoords=$coordsText$declaredNote"
                )
            }
            allTextureFiles += surfaceFiles
            line("-- $surface totals: image refs=${refs.size} resolved=$resolved " +
                "unresolved=${refs.size - resolved} distinct texture files=${surfaceFiles.size}")
            line("-- formats of distinct files: " +
                formatTally.entries.joinToString(", ") { "${it.key} x${it.value}" })
            if (unresolvedRows.isNotEmpty()) {
                line("-- unresolved refs (a reskin cannot touch what the chain cannot find):")
                unresolvedRows.forEach { line("   $it") }
            }
        }
    }
    line()
    line("== ALL SURFACES: distinct texture files a full reskin touches: ${allTextureFiles.size} ==")

    // ---- skeleton override archive ------------------------------------------
    line()
    line("== SKELETON OVERRIDE ARCHIVE ==")
    val skeletonBytes = BigWriter.build(originalPayloads.map { (name, payload) -> name to payload })
    skeletonFile.parentFile?.mkdirs()
    skeletonFile.writeBytes(skeletonBytes)
    line("wrote ${skeletonFile.path}: ${skeletonBytes.size} bytes, ${originalPayloads.size} entries")

    // ---- round-trip proof -----------------------------------------------------
    line()
    line("== ROUND-TRIP PROOF ==")
    val parsed = BigArchive.parse(skeletonBytes)
    line("in-memory reader: magic=${parsed.magic} declaredSize=${parsed.declaredSize} " +
        "firstFileOffset=${parsed.firstFileOffset} entries=${parsed.entries.size}")
    if (parsed.declaredSize != skeletonBytes.size.toLong()) {
        fail("skeleton declaredSize ${parsed.declaredSize} != actual ${skeletonBytes.size}")
    }
    if (parsed.entries.map { it.name } != originalPayloads.keys.toList()) {
        fail("skeleton entry names/order differ: ${parsed.entries.map { it.name }}")
    }
    fun prove(source: String, extract: (String) -> ByteArray?) {
        for ((surface, expectedWindows) in surfaces) {
            val original = originalPayloads[surface]!!
            val got = extract(surface)
            if (got == null) {
                fail("$source: $surface not extractable")
                continue
            }
            val identical = got.contentEquals(original)
            val count = try {
                WndParser.parseBytes(got, surface).walk().size
            } catch (e: Exception) {
                fail("$source: $surface re-parse threw ${e.javaClass.simpleName}: ${e.message}")
                -1
            }
            line("$source $surface: bytes ${got.size} identical=$identical windows=$count (expected $expectedWindows)")
            if (!identical) fail("$source: $surface payload differs from WindowZH.big original")
            if (count != expectedWindows) fail("$source: $surface window count $count != $expectedWindows")
        }
    }
    prove("BigArchive") { parsed.extract(it) }
    StreamedBigArchive(skeletonFile).use { streamed -> prove("StreamedBigArchive") { streamed.extract(it) } }

    line()
    line(if (failures == 0) "GUI MOD FOUNDATION: ALL CHECKS PASSED" else "GUI MOD FOUNDATION: $failures FAILURE(S)")

    inventoryFile.parentFile?.mkdirs()
    inventoryFile.writeText(out.toString())
    println("gui mod inventory written to ${inventoryFile.path}")
    if (failures > 0) exitProcess(1)
}
