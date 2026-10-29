package probe

import zhe.big.BigArchive
import zhe.render3d.SceneBuilder
import zhe.w3d.W3dFile
import java.io.File

/**
 * Slice 30 identification probe #15 (D1 culling decision): dump the
 * MESH_HEADER3 attributes word for the Supply Dock meshes and a few
 * control meshes (tree canopy cards, a fence, a rotor disc), testing
 * the W3D_MESH_FLAG_TWO_SIDED bit 0x2000. Args: <W3DZH.big> <W3D.big>
 */
fun main(args: Array<String>) {
    val archives = listOf(BigArchive.parse(File(args[0]).readBytes()), BigArchive.parse(File(args[1]).readBytes()))
    for (name in listOf("ZBSupplyDK", "PMLamp01", "ABWarFact", "AVHUMMER")) {
        val found = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, name) }
        if (found == null) { println("MODEL $name MISSING"); continue }
        val file = W3dFile.parse(found.second)
        println("MODEL $name")
        for (mesh in file.meshes()) {
            val h = mesh.header ?: continue
            println("  header attrs=0x${h.attributes.toString(16)} twoSided=${h.attributes and 0x2000L != 0L} tris=${h.numTris}")
        }
    }
    println("================ IDENT15 DONE ================")
}
