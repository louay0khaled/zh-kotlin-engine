package probe

import zhe.big.BigArchive
import zhe.ini.IniParser
import java.io.File

fun main(args: Array<String>) {
    val path = args[0]
    val bytes = File(path).readBytes()
    println("FILE: $path (${bytes.size} bytes)")
    val arc = BigArchive.parse(bytes)
    println("MAGIC: ${arc.magic}  declaredSize=${arc.declaredSize}  actual=${bytes.size}  match=${arc.declaredSize == bytes.size.toLong()}")
    println("ENTRIES: ${arc.entries.size}")

    val byExt = arc.entries.groupingBy { it.name.substringAfterLast('.', "").lowercase() }.eachCount()
    println("BY EXT: " + byExt.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key}=${it.value}" })

    // Extract EVERY entry and verify exact declared sizes.
    var extractOk = 0
    for (e in arc.entries) {
        val data = arc.extract(e)
        check(data.size.toLong() == e.size) { "size mismatch on ${e.name}" }
        extractOk++
    }
    println("EXTRACTED OK: $extractOk/${arc.entries.size}")

    // Parse every .ini entry; aggregate block statistics.
    var iniFiles = 0
    var iniFailed = 0
    var totalFields = 0L
    var totalChildren = 0L
    val kindCounts = sortedMapOf<String, Int>()
    val perFile = mutableListOf<Pair<String, Int>>()
    var sampleObjects = listOf<String>()
    var crusaderFields: Map<String, List<String>>? = null
    var crusaderModules: List<String> = emptyList()
    val wanted = listOf("AmericaTankCrusader", "ChinaTankOverlord", "GLATankScorpion", "AmericaVehicleHumvee")
    val foundWanted = mutableListOf<String>()

    fun walkCount(b: zhe.ini.IniBlock): Int = 1 + b.children.sumOf { walkCount(it) }

    for (e in arc.entries) {
        if (!e.name.lowercase().endsWith(".ini")) continue
        iniFiles++
        try {
            val doc = IniParser.parse(arc.extract(e))
            perFile += e.name to doc.blocks.size
            for (b in doc.blocks) {
                kindCounts[b.kind] = (kindCounts[b.kind] ?: 0) + 1
                totalChildren += b.children.size
            }
            totalFields += doc.blocks.sumOf { it.fields.values.sumOf { v -> v.size }.toLong() }
            if (e.name.lowercase().endsWith("object.ini") || e.name.lowercase().contains("\\object\\") || e.name.lowercase().contains("/object/")) {
                val objs = doc.blocks("Object").mapNotNull { it.name }
                if (objs.isNotEmpty() && sampleObjects.isEmpty()) sampleObjects = objs.take(15)
            }
            for (w in wanted) {
                val obj = doc.find("Object", w)
                if (obj != null) {
                    foundWanted += w
                    if (w == "AmericaTankCrusader") {
                        crusaderFields = obj.fields
                        crusaderModules = obj.children.map { it.toString() }
                    }
                }
            }
            // sanity: full tree walk must not blow the stack on the biggest files
            doc.blocks.forEach { walkCount(it) }
        } catch (t: Throwable) {
            iniFailed++
            println("INI PARSE FAILED: ${e.name}: ${t.message}")
        }
    }
    println("INI FILES: $iniFiles parsed, $iniFailed failed")
    println("TOTAL TOP-LEVEL BLOCKS BY KIND: " + kindCounts.entries.sortedByDescending { it.value }.take(20).joinToString(", ") { "${it.key}=${it.value}" })
    println("TOTAL SCALAR FIELDS: $totalFields   TOTAL MODULE (CHILD) BLOCKS: $totalChildren")
    println("TOP FILES BY BLOCKS: " + perFile.sortedByDescending { it.second }.take(10).joinToString(", ") { "${it.first.substringAfterLast('\\')}=${it.second}" })
    println("SAMPLE OBJECT NAMES: " + sampleObjects.joinToString(", "))
    println("WANTED OBJECTS FOUND: " + foundWanted.joinToString(", "))
    if (crusaderFields != null) {
        println("CRUSADER fields: " + crusaderFields!!.entries.take(12).joinToString(", ") { "${it.key}=${it.value.firstOrNull()}" })
        println("CRUSADER modules: " + crusaderModules.take(20).joinToString(" | "))
    }
}
