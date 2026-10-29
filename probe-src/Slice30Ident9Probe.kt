package probe

import zhe.big.BigArchive
import zhe.render3d.SceneBuilder
import zhe.render3d.W3dGeometryExtractor
import zhe.w3d.W3dFile
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Slice 30 identification probe #9 (D9 fix design): for the known
 * two-texture models, dump each material pass's SHADER_IDS value and
 * the W3dShader it indexes — which pass is the opaque base and which
 * is the environment/reflection overlay. Args: <W3DZH.big> <W3D.big>
 */
fun main(args: Array<String>) {
    val archives = listOf(BigArchive.parse(File(args[0]).readBytes()), BigArchive.parse(File(args[1]).readBytes()))
    for (name in listOf("CBTownHs01", "CBTownHs02", "CBTSchlhs", "ABArFrcCmd", "ABStrategy")) {
        val found = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, name) }
        if (found == null) { println("$name MISSING"); continue }
        val model = W3dGeometryExtractor.extract(found.first, found.second)
        val root = W3dFile.parse(found.second).chunks
        println("==== $name")
        for (mesh in model.meshes) {
            if (mesh.textureNames.size < 2) continue
            println("  MESH ${mesh.fullName} textures=${mesh.textureNames} shaders=${mesh.shaders}")
        }
        // Raw per-pass SHADER_IDS:
        fun walk(c: zhe.w3d.W3dChunk, depth: Int) {
            if (c.typeName == "MESH") {
                for (pass in c.children.filter { it.typeName == "MATERIAL_PASS" }) {
                    val ids = pass.children.firstOrNull { it.typeName == "SHADER_IDS" }
                    val stage = pass.children.firstOrNull { it.typeName == "TEXTURE_STAGE" }
                    val texIds = stage?.children?.firstOrNull { it.typeName == "TEXTURE_IDS" }
                    println(
                        "  PASS shaderIds=${ids?.let { u32s(bytesOf(it)) }} texIds=${texIds?.let { u32s(bytesOf(it)) }}"
                    )
                }
            }
            c.children.forEach { walk(it, depth + 1) }
        }
        root.forEach { walk(it, 0) }
    }
    println("================ IDENT9 DONE ================")
}

private fun bytesOf(c: zhe.w3d.W3dChunk): ByteArray {
    val r = c.payloadReader()
    val out = ByteArray(c.dataSize)
    for (i in out.indices) out[i] = r.u8().toByte()
    return out
}

private fun u32s(data: ByteArray): List<Long> {
    val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val out = ArrayList<Long>()
    while (bb.remaining() >= 4) out += bb.int.toLong() and 0xFFFFFFFFL
    return out
}
