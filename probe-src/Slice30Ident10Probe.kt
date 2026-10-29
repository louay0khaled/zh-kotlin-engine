package probe

import zhe.big.BigArchive
import zhe.render3d.SceneBuilder
import zhe.render3d.W3dGeometryExtractor
import java.io.File

/**
 * Slice 30 identification probe #10 (D1, last candidates): full mesh
 * dumps for the SupplyDock / SupplyStash-area models and the
 * Searchlight prop model. Args: <W3DZH.big> <W3D.big>
 */
fun main(args: Array<String>) {
    val archives = listOf(BigArchive.parse(File(args[0]).readBytes()), BigArchive.parse(File(args[1]).readBytes()))
    for (name in listOf("ZBSupplyDK", "Searchlight", "ZBSmalPile")) {
        val found = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, name) }
        if (found == null) { println("MODEL $name MISSING"); continue }
        val model = W3dGeometryExtractor.extract(found.first, found.second)
        println("MODEL $name meshes=${model.meshes.size}")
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
                    "size=${f(maxX - minX)}x${f(maxY - minY)}x${f(maxZ - minZ)} tex=${g.textureNames} blend=${g.blendForTriangle(0)}"
            )
        }
    }
    println("================ IDENT10 DONE ================")
}

private fun f(v: Float): String = String.format(java.util.Locale.US, "%.1f", v)
