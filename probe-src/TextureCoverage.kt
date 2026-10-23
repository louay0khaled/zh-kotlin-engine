package probe

import zhe.big.BigArchive
import zhe.ini.IniParser
import zhe.map.BlendTileData
import zhe.map.ZhMap
import java.io.File

private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

/**
 * Coverage check: for every map in MapsZH.big, which texture files do its
 * BlendTileData classes need (class name -> Terrain.ini -> Texture file),
 * and which of those files exist in the texture archives (args[2..]: one or
 * more .big files, consulted in the given order; exact name first under
 * Art\Textures\ and Art\Terrain\, then the same stem as .dds/.tga — the
 * forms the archives actually store)?
 */
fun main(args: Array<String>) {
    val mapsArc = BigArchive.parse(File(args[0]).readBytes())
    val inizh = BigArchive.parse(File(args[1]).readBytes())
    val texArcs = args.drop(2).map { File(it) to BigArchive.parse(File(it).readBytes()) }
    println("TEXTURE ARCHIVES: " + texArcs.joinToString(", ") { "${it.first.name} (${it.second.entries.size} entries)" })

    // Terrain.ini: class name -> Texture file (same merge order as MapRender).
    val terrainTex = LinkedHashMap<String, String>()
    for (suffix in listOf("default\\terrain.ini", "\\terrain.ini")) {
        val e = inizh.entries.firstOrNull {
            val n = it.name.lowercase().replace('/', '\\')
            n.endsWith(suffix) && (suffix.startsWith("default") == n.contains("\\default\\"))
        } ?: continue
        for (b in IniParser.parse(inizh.extract(e)).blocks("Terrain")) {
            val n = b.name ?: continue
            b.field("Texture")?.let { terrainTex[n] = it.trim() }
        }
    }
    println("TERRAIN CLASSES WITH TEXTURE: ${terrainTex.size}")

    fun present(file: String): String? {
        val f = file.substringAfterLast('\\').substringAfterLast('/')
        val stem = f.substringBeforeLast('.')
        // Pass 1: exact file name, archives in order, both storage prefixes.
        for ((arcFile, arc) in texArcs) {
            for (prefix in listOf("Art\\Textures\\", "Art\\Terrain\\")) {
                arc.find("$prefix$f")?.let { return "exact:${arcFile.name}:${it.name}" }
            }
        }
        // Pass 2: same stem with a stored extension (.dds/.tga).
        for ((arcFile, arc) in texArcs) {
            for (prefix in listOf("Art\\Textures\\", "Art\\Terrain\\")) {
                for (ext in listOf("dds", "tga")) {
                    arc.find("$prefix$stem.$ext")?.let { return "stem-as-$ext:${arcFile.name}:${it.name}" }
                }
            }
        }
        return null
    }

    // Which Terrain.ini files are present at all?
    val allFiles = terrainTex.values.map { it.substringAfterLast('\\').substringAfterLast('/') }.distinct()
    val presentFiles = allFiles.filter { present(it) != null }
    println("TERRAIN.INI FILES PRESENT IN TEXTURE ARCHIVES: ${presentFiles.size}/${allFiles.size}")
    presentFiles.forEach { println("  PRESENT: $it -> ${present(it)}") }

    // Per-map coverage by CELLS and by distinct files.
    data class Row(val map: String, val cellPct: Double, val filesOk: Int, val filesTotal: Int, val cells: Int)
    val rows = ArrayList<Row>()
    for (e in mapsArc.entries) {
        if (!e.name.lowercase().endsWith(".map")) continue
        val m = try { ZhMap.parse(mapsArc.extract(e)) } catch (ex: Exception) { continue }
        val bt = m.blendTile ?: continue
        val needed = LinkedHashSet<String>()
        for (c in bt.textureClasses) terrainTex[c.name]?.let { needed += it.substringAfterLast('\\').substringAfterLast('/') }
        val okFiles = needed.filter { present(it) != null }.toSet()
        var okCells = 0
        for (cell in 0 until bt.tileCount) {
            val src = BlendTileData.sourceTileOf(bt.tileIndexAt(cell))
            val cls = BlendTileData.classFor(bt.textureClasses, src) ?: continue
            val f = terrainTex[cls.name]?.substringAfterLast('\\')?.substringAfterLast('/') ?: continue
            if (f in okFiles) okCells++
        }
        rows += Row(baseName(e.name), if (bt.tileCount > 0) 100.0 * okCells / bt.tileCount else 0.0, okFiles.size, needed.size, bt.tileCount)
        if (baseName(e.name).equals("Tournament Tundra.map", ignoreCase = true)) {
            println("TUNDRA CLASSES:")
            for (c in bt.textureClasses) {
                val f = terrainTex[c.name]
                println("  class '${c.name}' firstTile=${c.firstTile} numTiles=${c.numTiles} tilesPerRow=${c.tilesPerRow} texture=$f present=${f?.let { present(it) }}")
            }
        }
    }
    val ranked = rows.sortedWith(compareByDescending<Row> { it.cellPct }.thenBy { it.map })
    println("TOP MAPS BY TEXTURED-CELL COVERAGE:")
    ranked.take(10).forEach {
        println("  ${it.map}: ${"%.1f".format(it.cellPct)}% cells, files ${it.filesOk}/${it.filesTotal}")
    }
    println("MAPS WITH ANY COVERAGE: ${rows.count { it.cellPct > 0 }}/${rows.size}")
    println("BEST-COVERAGE MAP: ${ranked.firstOrNull()?.let { "${it.map} (${"%.1f".format(it.cellPct)}% cells)" }}")
    println("FULL RANKING (all maps, by textured-cell coverage):")
    ranked.forEach {
        println("  ${it.map}: ${"%.1f".format(it.cellPct)}% cells, files ${it.filesOk}/${it.filesTotal}, cells=${it.cells}")
    }
}
