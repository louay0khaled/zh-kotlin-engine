package probe

import zhe.big.BigArchive
import zhe.w3d.W3dChunk
import zhe.w3d.W3dFile
import java.io.File

/**
 * Full-archive W3D probe.
 *
 * Args: <archive.big> <rea-w3d-chunk-ids.json> [w3d_file.h]
 *
 * - REA JSON values are extracted tolerantly: keys may contain lowercase
 *   (the runtime table has W3D_CHUNK_SHDSUBMESH_TANGENT_BASIS_SxT — a strict
 *   [A-Z0-9_]+ key pattern silently dropped it, 142 vs 143 IDs) and values
 *   may be decimal or 0x-hex.
 * - If the runtime w3d_file.h is given, its chunk enum is walked with C
 *   auto-increment semantics (anchored at W3D_CHUNK_MESH = 0, mixed-case
 *   names allowed — same SxT trap) and used as the authoritative table:
 *   the REA extraction dropped the three OBSOLETE emitter keyframe entries,
 *   misnumbering EMITTER_LINE_PROPERTIES..EMITTER_EXTRA_INFO by 3 (so the
 *   real 0x50B = W3D_CHUNK_EMITTER_FRAME_KEYFRAMES is absent from the JSON).
 * - Files that fail the strict chunk walk get a recovery attempt:
 *   CRLF de-expansion (drop a 0x0D byte that directly precedes a 0x0A).
 *   The five Art\W3D\UISabotr_*.w3d files in W3DZH.big were run through a
 *   text-mode (CRLF) conversion at some point in their history: every 0x0A
 *   became 0x0D 0x0A, so their bytes are longer than their own chunk sizes
 *   declare. De-expansion restores three of them byte-exactly; Jump/Left
 *   each contain genuine CR+LF pairs inside float data, so the recovery
 *   also tries keep-sets of size 1-2 and accepts only a restoration the
 *   strict walk tiles exactly (unique solution for both).
 */
fun main(args: Array<String>) {
    val reaIds = parseIdJson(File(args[1]).readText())
    println("REA RUNTIME TABLE: ${reaIds.size} chunk IDs")

    val headerIds: Map<String, Int>? = if (args.size > 2) parseHeaderEnum(File(args[2]).readText()) else null
    if (headerIds != null) {
        println("RUNTIME HEADER TABLE (w3d_file.h): ${headerIds.size} chunk IDs")
        val reaById = reaIds.entries.groupBy({ it.value }, { it.key })
        val headById = headerIds.entries.groupBy({ it.value }, { it.key })
        val disagreements = (reaById.keys + headById.keys).sorted().filter { id ->
            reaById[id]?.toSet() != headById[id]?.toSet()
        }
        println("REA vs RUNTIME HEADER ID DISAGREEMENTS: ${disagreements.size}")
        for (id in disagreements) {
            println("  0x${id.toString(16)}: REA=${reaById[id]} RUNTIME=${headById[id]}")
        }
    }
    val headerIdSet = headerIds?.values?.toSet()

    val bytes = File(args[0]).readBytes()
    val arc = BigArchive.parse(bytes)
    println("ARCHIVE: ${args[0].substringAfterLast('/')} (${bytes.size} B) entries=${arc.entries.size} declaredMatch=${arc.declaredSize == bytes.size.toLong()}")
    val byExt = arc.entries.groupingBy { it.name.substringAfterLast('.', "").lowercase() }.eachCount()
    println("BY EXT: " + byExt.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key}=${it.value}" })

    val seenIds = sortedSetOf<Int>()
    val seenCounts = mutableMapOf<Int, Int>()
    fun collect(c: W3dChunk) {
        seenIds += c.type
        seenCounts[c.type] = (seenCounts[c.type] ?: 0) + 1
        c.children.forEach { collect(it) }
    }

    var w3dFiles = 0
    var strictOk = 0
    var strictFailed = 0
    var recovered = 0
    var unrecovered = 0
    var totalMeshes = 0
    var totalVerts = 0L
    var totalFaces = 0L
    var crossChecked = 0
    var crossMismatch = 0
    val topMeshes = mutableListOf<Triple<String, Long, Long>>()

    fun absorb(entryName: String, f: W3dFile) {
        f.chunks.forEach { collect(it) }
        for (m in f.meshes()) {
            totalMeshes++
            val v = m.vertexCount ?: 0
            val fc = m.faceCount ?: 0
            totalVerts += v; totalFaces += fc
            if (m.name != null) topMeshes += Triple("${entryName.substringAfterLast('\\')}:${m.name}", v, fc)
            val h = m.header
            if (h != null && (m.vertexCountFromChunk != null || m.triangleCountFromChunk != null)) {
                crossChecked++
                val vok = m.vertexCountFromChunk == null || m.vertexCountFromChunk!!.toLong() == h.numVertices
                val tok = m.triangleCountFromChunk == null || m.triangleCountFromChunk!!.toLong() == h.numTris
                if (!vok || !tok) crossMismatch++
            }
        }
    }

    for (e in arc.entries) {
        if (!e.name.lowercase().endsWith(".w3d")) continue
        w3dFiles++
        val raw = arc.extract(e)
        try {
            absorb(e.name, W3dFile.parse(raw))
            strictOk++
        } catch (t: Throwable) {
            strictFailed++
            // Recovery attempt: undo a text-mode CRLF expansion.
            val restored = tryRestoreCrlf(raw)
            if (restored != null) {
                recovered++
                val keptNote = if (restored.second.isEmpty()) ""
                    else " (kept ${restored.second.size} genuine CR byte(s) at raw offsets ${restored.second.joinToString(", ")})"
                println("W3D RECOVERED (CRLF-expanded source): ${e.name}: removed ${raw.size - restored.first.size} inserted CR bytes, ${raw.size} -> ${restored.first.size} B$keptNote; strict error was: ${t.message}")
                absorb(e.name, W3dFile.parse(restored.first))
            } else {
                unrecovered++
                println("W3D PARSE FAILED: ${e.name}: ${t.message}")
            }
        }
    }
    println("W3D FILES: $w3dFiles total, $strictOk strict-ok, $strictFailed strict-failed, $recovered recovered via de-CRLF, $unrecovered unrecovered")
    println("TOTAL MESHES: $totalMeshes  VERTICES: $totalVerts  FACES: $totalFaces")
    println("MESH HEADER vs CHUNK-SIZE CROSS-CHECK: $crossChecked meshes checked, $crossMismatch mismatches")
    println("TOP MESHES BY FACES: " + topMeshes.sortedByDescending { it.third }.take(10).joinToString(", ") { "${it.first} v=${it.second} f=${it.third}" })
    println("DISTINCT CHUNK IDS SEEN: ${seenIds.size}")
    val notInRea = seenIds - reaIds.values.toSet()
    println("IDS NOT IN REA TABLE: " + if (notInRea.isEmpty()) "none" else notInRea.joinToString(", ") { id -> "0x${id.toString(16)} (${seenCounts[id]} occurrences)" })
    if (headerIdSet != null) {
        val notInHeader = seenIds - headerIdSet
        println("IDS NOT IN RUNTIME HEADER TABLE: " + if (notInHeader.isEmpty()) "none" else notInHeader.joinToString(", ") { id -> "0x${id.toString(16)} (${seenCounts[id]} occurrences)" })
    }
    val reaOnly = reaIds.values.toSet() - seenIds
    println("REA IDS NOT SEEN IN THIS ARCHIVE: ${reaOnly.size} (normal — archive is a subset)")
}

/**
 * Undo a text-mode CRLF expansion, if the bytes carry its signature (at
 * least one 0x0D 0x0A pair and NO lone 0x0A anywhere — clean binary files
 * have plenty of lone 0x0A bytes inside float data).
 *
 * Plain de-expansion (drop every CR that precedes an LF) restores most
 * files byte-exactly. It fails when the ORIGINAL data itself contained a
 * genuine CR+LF pair inside a float: a non-doubling converter left that
 * pair untouched, so it is indistinguishable from an inserted CR, and
 * dropping it corrupts the tail of the file. For those, search keep-sets
 * of size 1, then 2: the restoration is accepted only when the strict
 * chunk walk tiles the restored bytes exactly (in W3DZH.big this yields a
 * unique solution each time — UISabotr_Jump keeps 1 genuine CR, Left 2).
 *
 * Returns (restored bytes, kept CR offsets) or null.
 */
private fun tryRestoreCrlf(b: ByteArray): Pair<ByteArray, List<Int>>? {
    val pairs = mutableListOf<Int>()
    var loneLf = false
    for (i in b.indices) {
        if (b[i] == 0x0A.toByte() && (i == 0 || b[i - 1] != 0x0D.toByte())) loneLf = true
        if (b[i] == 0x0D.toByte() && i + 1 < b.size && b[i + 1] == 0x0A.toByte()) pairs += i
    }
    if (pairs.isEmpty() || loneLf) return null

    fun deCrlfKeeping(keep: Set<Int>): ByteArray {
        val out = java.io.ByteArrayOutputStream(b.size)
        var i = 0
        while (i < b.size) {
            if (i in keep || b[i] != 0x0D.toByte() || i + 1 >= b.size || b[i + 1] != 0x0A.toByte()) {
                out.write(b[i].toInt()); i++
            } else {
                i++ // drop an inserted CR
            }
        }
        return out.toByteArray()
    }

    fun parses(bytes: ByteArray): Boolean = try {
        W3dFile.parse(bytes); true
    } catch (t: Throwable) {
        false
    }

    val plain = deCrlfKeeping(emptySet())
    if (parses(plain)) return plain to emptyList()
    // Size-1, then size-2 keep-sets (lexicographic over pair offsets).
    for (a in pairs.indices) {
        val cand = deCrlfKeeping(setOf(pairs[a]))
        if (parses(cand)) return cand to listOf(pairs[a])
    }
    for (a in pairs.indices) {
        for (c in a + 1 until pairs.size) {
            val cand = deCrlfKeeping(setOf(pairs[a], pairs[c]))
            if (parses(cand)) return cand to listOf(pairs[a], pairs[c])
        }
    }
    return null
}

/** Tolerant `"NAME": value` extraction: any-case keys, decimal or 0x-hex values. */
private fun parseIdJson(text: String): Map<String, Int> {
    val out = linkedMapOf<String, Int>()
    val re = Regex(""""((?:[^"\\]|\\.)*)"\s*:\s*(0[xX][0-9a-fA-F]+|\d+)""")
    for (m in re.findAll(text)) {
        val v = m.groupValues[2]
        out[m.groupValues[1]] = if (v.startsWith("0x") || v.startsWith("0X")) v.substring(2).toInt(16) else v.toInt()
    }
    return out
}

/**
 * Walk the runtime header's chunk enum with C auto-increment semantics.
 * Anchored at the `W3D_CHUNK_MESH = 0...` entry line; stops at the enum's
 * closing `};`. Entry names may contain lowercase (…_SxT), which is why the
 * name pattern is [A-Za-z0-9_]+ rather than [A-Z0-9_]+.
 */
private fun parseHeaderEnum(text: String): Map<String, Int> {
    val entryRe = Regex("""^\s+((?:OBSOLETE_)?W3D_CHUNK_[A-Za-z0-9_]+)\s*(?:=\s*(0[xX][0-9a-fA-F]+|\d+))?""")
    val out = linkedMapOf<String, Int>()
    val lines = text.lines()
    val anchor = lines.indexOfFirst { it.trimStart().startsWith("W3D_CHUNK_MESH") && it.contains('=') }
    require(anchor >= 0) { "W3D_CHUNK_MESH anchor not found in header" }
    var value = -1
    for (i in anchor until lines.size) {
        val line = lines[i]
        val m = entryRe.find(line)
        if (m != null) {
            val explicit = m.groupValues[2]
            value = if (explicit.isNotEmpty()) {
                if (explicit.startsWith("0x") || explicit.startsWith("0X")) explicit.substring(2).toInt(16) else explicit.toInt()
            } else value + 1
            out.putIfAbsent(m.groupValues[1], value)
        }
        if (i > anchor && line.contains("};")) break
    }
    return out
}
