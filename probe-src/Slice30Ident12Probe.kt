package probe

import zhe.big.BigArchive
import zhe.render3d.SceneBuilder
import zhe.render3d.W3dGeometryExtractor
import zhe.w3d.W3dFile
import java.io.File

/**
 * Slice 30 identification probe #12 (D1 gradient check): dump the
 * full W3dShader records of the Supply Dock beam meshes and whether
 * the mesh chunks carry a vertex-color stream. Args: <W3DZH.big>
 * <W3D.big>
 */
fun main(args: Array<String>) {
    val archives = listOf(BigArchive.parse(File(args[0]).readBytes()), BigArchive.parse(File(args[1]).readBytes()))
    val found = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, "ZBSupplyDK") }!!
    val model = W3dGeometryExtractor.extract(found.first, found.second)
    for (mesh in model.meshes) {
        if (mesh.textureNames.any { it.contains("lightbeam", true) }) {
            println("MESH ${mesh.fullName}")
            for ((i, s) in mesh.shaders.withIndex()) {
                println(
                    "  shader[$i] src=${s.srcBlend} dst=${s.destBlend} aTest=${s.alphaTest} dMask=${s.depthMask} " +
                        "tex=${s.texturing} priGrad=${s.priGradient} secGrad=${s.secGradient} " +
                        "detailColor=${s.detailColorFunc} detailAlpha=${s.detailAlphaFunc} preset=${s.shaderPreset} " +
                        "depthCmp=${s.depthCompare} colorMask=${s.colorMask} fog=${s.fogFunc}"
                )
            }
        }
    }
    // Raw chunk census of the beam mesh chunks: any vertex-color chunk?
    val root = W3dFile.parse(found.second).chunks
    fun walk(c: zhe.w3d.W3dChunk, path: String) {
        val p = if (path.isEmpty()) c.typeName else "$path/${c.typeName}"
        if (c.typeName.contains("COLOR", true) || c.typeName.contains("MATERIAL", true) && c.typeName.contains("VERTEX", true)) {
            println("  CHUNK $p size=${c.dataSize}")
        }
        c.children.forEach { walk(it, p) }
    }
    root.forEach { walk(it, "") }
    println("================ IDENT12 DONE ================")
}
