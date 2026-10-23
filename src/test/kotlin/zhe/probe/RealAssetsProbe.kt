package zhe.probe

import zhe.big.BigArchive
import zhe.dds.DdsParser
import zhe.ini.IniParser
import zhe.w3d.W3dFile
import java.io.File

/**
 * Runs the stage-1 parsers against REAL game files found on this machine:
 * the ControlBar Pro mod archives in ~/workspace/user/files (genuine retail-era
 * .big files containing genuine .ini and .dds payloads) and the standalone
 * Generals INI files under ~/workspace/projects/round6.
 */
/** The JVM's user.home can differ from the shell's $HOME on this machine; probe both. */
private fun workspaceDir(): File {
    val candidates = listOfNotNull(
        System.getenv("HOME"),
        System.getProperty("user.home"),
        "/home/hatch"
    )
    for (c in candidates) {
        val w = File(c, "workspace")
        if (w.isDirectory) return w
    }
    return File(System.getProperty("user.home"), "workspace")
}

fun runProbe() {
    val ws = workspaceDir()
    println("== REAL .big archives ==")
    val userFiles = File(ws, "user/files")
    val bigs = userFiles.listFiles { f -> f.extension.equals("big", ignoreCase = true) }
        ?.sortedBy { it.name } ?: emptyList()
    if (bigs.isEmpty()) println("  (no .big files found in ${userFiles.path})")
    bigs.forEach { probeBig(it) }

    println("== REAL standalone .ini files ==")
    val iniRoots = listOf(
        File(ws, "projects/round6/pro/Data/INI"),
        File(ws, "projects/round10/art")
    )
    var standaloneCount = 0
    iniRoots.forEach { root ->
        if (!root.exists()) return@forEach
        root.walkTopDown()
            .filter { it.isFile && it.extension.equals("ini", ignoreCase = true) }
            .sortedBy { it.path }
            .forEach { f ->
                standaloneCount++
                runCatching { probeIniBytes(f.name, f.readBytes(), detail = standaloneCount <= 4) }
                    .onFailure { println("  ${f.name}: INI PARSE FAILED: ${it.message}") }
            }
    }
    if (standaloneCount == 0) println("  (no standalone .ini files found)")
    println("  standalone .ini files parsed: $standaloneCount")

    println("== REAL standalone .w3d / .dds files ==")
    var found = 0
    listOf(File(ws, "projects"), File(ws, "user")).forEach { root ->
        if (!root.exists()) return@forEach
        root.walkTopDown()
            .onEnter { dir -> dir.name != "node_modules" }
            .filter { it.isFile && (it.extension.equals("w3d", true) || it.extension.equals("dds", true)) }
            .forEach { f ->
                found++
                println("  ${f.path}: ${f.length()} bytes")
            }
    }
    if (found == 0) println("  (none on disk outside the .big archives)")
}

private fun probeBig(file: File) {
    val bytes = file.readBytes()
    println("-- ${file.name} (${bytes.size} bytes)")
    val big = try {
        BigArchive.parse(bytes)
    } catch (e: Exception) {
        println("   BIG PARSE FAILED: ${e.message}")
        return
    }
    println("   magic=${big.magic} declaredSize=${big.declaredSize} entries=${big.entries.size} firstDataOffset=${big.firstFileOffset}")
    val extCounts = big.entries.groupingBy { extOf(it.name) }.eachCount()
        .entries.sortedByDescending { it.value }
    println("   entry types: " + extCounts.joinToString(", ") { "${it.key} x${it.value}" })

    var extractedOk = 0
    big.entries.forEach { e ->
        val data = runCatching { big.extract(e) }.getOrNull()
        if (data != null && data.size.toLong() == e.size) extractedOk++
    }
    println("   extraction check: $extractedOk/${big.entries.size} entries extracted at exact declared size")

    val iniEntries = big.entries.filter { it.name.endsWith(".ini", ignoreCase = true) }
    iniEntries.take(6).forEach { e ->
        runCatching { probeIniBytes(e.name, big.extract(e), detail = true) }
            .onFailure { println("  ${e.name}: INI PARSE FAILED: ${it.message}") }
    }
    if (iniEntries.size > 6) println("  (+ ${iniEntries.size - 6} more .ini entries not detailed)")

    val ddsEntries = big.entries.filter { it.name.endsWith(".dds", ignoreCase = true) }
    ddsEntries.take(8).forEach { e ->
        runCatching {
            val info = DdsParser.parse(big.extract(e))
            println("  DDS ${e.name}: ${info.width}x${info.height} ${info.formatName} mips=${info.mipMapCount} (${e.size} bytes)")
        }.onFailure { println("  DDS ${e.name}: PARSE FAILED: ${it.message}") }
    }
    if (ddsEntries.size > 8) println("  (+ ${ddsEntries.size - 8} more .dds entries not detailed)")

    val w3dEntries = big.entries.filter { it.name.endsWith(".w3d", ignoreCase = true) }
    w3dEntries.take(5).forEach { e ->
        runCatching {
            val w3d = W3dFile.parse(big.extract(e))
            val meshes = w3d.meshes()
            println("  W3D ${e.name}: ${w3d.chunks.size} top-level chunks, ${meshes.size} meshes")
            meshes.forEach { m ->
                println("      mesh ${m.name}: verts=${m.vertexCount} faces=${m.faceCount}")
            }
        }.onFailure { println("  W3D ${e.name}: PARSE FAILED: ${it.message}") }
    }
}

private fun probeIniBytes(label: String, bytes: ByteArray, detail: Boolean) {
    val doc = IniParser.parse(bytes)
    val kinds = doc.blocks.groupingBy { it.kind }.eachCount()
        .entries.sortedByDescending { it.value }
        .joinToString(", ") { "${it.key} x${it.value}" }
    println("  INI $label: ${doc.blocks.size} top-level blocks [$kinds]")
    if (detail) {
        doc.blocks.take(12).forEach { b ->
            val fields = b.fields.size
            val kids = b.children.size
            println("      - $b (scalar fields: $fields, child blocks: $kids)")
        }
        if (doc.blocks.size > 12) println("      (+ ${doc.blocks.size - 12} more blocks)")
    }
}

private fun extOf(name: String): String =
    name.substringAfterLast('.', "").lowercase().ifEmpty { "(none)" }
