package probe

import zhe.big.BigArchive
import zhe.render3d.SceneBuilder
import zhe.render3d.TemplateModels
import zhe.render3d.W3dGeometryExtractor
import java.io.File

/**
 * Slice 30 identification probe #3: enumerate EVERY America template in
 * the real template data (families census) and dump ALL meshes of each
 * distinct base model — hunting the pad + corner-pole/cone geometry of
 * screenshot 1 without hand-picked template names.
 * Args: <extractDir> <W3DZH.big> <W3D.big>
 */
fun main(args: Array<String>) {
    val extractDir = File(args[0])
    val w3dArchives = listOf(BigArchive.parse(File(args[1]).readBytes()), BigArchive.parse(File(args[2]).readBytes()))
    val models = TemplateModels.load(extractDir)

    val america = models.families.keys.filter { it.startsWith("america") }.sorted()
    println("America templates: ${america.size}")
    val dumped = HashSet<String>()
    for (tpl in america) {
        val base = models.baseModelOf(tpl) ?: continue
        if (!dumped.add(base.modelName.lowercase())) continue
        val found = w3dArchives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, base.modelName) }
        if (found == null) { println("MODEL ${base.modelName} (for $tpl) MISSING"); continue }
        val model = try {
            W3dGeometryExtractor.extract(found.first, found.second)
        } catch (e: Exception) {
            println("MODEL ${base.modelName} extract failed: ${e.message}"); continue
        }
        println("MODEL ${base.modelName} (template $tpl) meshes=${model.meshes.size}")
        for (g in model.meshes) {
            if (g.triCount == 0) continue
            var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
            var i = 0
            while (i < g.positions.size) {
                val x = g.positions[i]; val y = g.positions[i + 1]; val z = g.positions[i + 2]
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
                if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
                i += 3
            }
            println(
                "  MESH ${g.meshName} tris=${g.triCount} " +
                    "bounds=x[${f(minX)}..${f(maxX)}] y[${f(minY)}..${f(maxY)}] z[${f(minZ)}..${f(maxZ)}] " +
                    "size=${f(maxX - minX)}x${f(maxY - minY)}x${f(maxZ - minZ)} tex=${g.textureNames.take(3)} blend=${g.blendForTriangle(0)}"
            )
        }
    }
    println("================ IDENT3 DONE ================")
}

private fun f(v: Float): String = String.format(java.util.Locale.US, "%.1f", v)
