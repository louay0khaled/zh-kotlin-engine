package probe

import zhe.big.BigArchive
import zhe.render3d.SceneBuilder
import zhe.w3d.W3dFile
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Slice 30 identification probe #13 (D1 vertex-material check): dump
 * every VERTEX_MATERIAL_INFO record of the Supply Dock (attributes,
 * ambient/diffuse/specular/emissive, shininess, OPACITY,
 * translucency) plus the material name. Args: <W3DZH.big> <W3D.big>
 */
fun main(args: Array<String>) {
    val archives = listOf(BigArchive.parse(File(args[0]).readBytes()), BigArchive.parse(File(args[1]).readBytes()))
    val found = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, "ZBSupplyDK") }!!
    val root = W3dFile.parse(found.second).chunks
    var meshIdx = 0
    fun walk(c: zhe.w3d.W3dChunk) {
        if (c.typeName == "MESH") meshIdx++
        if (c.typeName == "VERTEX_MATERIAL") {
            var name = ""
            var info: ByteArray? = null
            for (ch in c.children) {
                val bytes = ByteArray(ch.dataSize)
                val r = ch.payloadReader()
                for (i in bytes.indices) bytes[i] = r.u8().toByte()
                when (ch.typeName) {
                    "VERTEX_MATERIAL_NAME" -> name = bytes.decodeToString().trim('\u0000')
                    "VERTEX_MATERIAL_INFO" -> info = bytes
                }
            }
            val bb = ByteBuffer.wrap(info!!).order(ByteOrder.LITTLE_ENDIAN)
            val attributes = bb.int
            fun rgba(): String {
                val v = bb.int
                return "rgba(${(v ushr 24) and 0xFF},${(v ushr 16) and 0xFF},${(v ushr 8) and 0xFF},${v and 0xFF})"
            }
            val ambient = rgba(); val diffuse = rgba(); val specular = rgba(); val emissive = rgba()
            val shininess = bb.float; val opacity = bb.float; val translucency = bb.float
            println(
                "mesh#$meshIdx material '$name' attributes=$attributes ambient=$ambient diffuse=$diffuse " +
                    "specular=$specular emissive=$emissive shininess=$shininess OPACITY=$opacity translucency=$translucency"
            )
        }
        c.children.forEach { walk(it) }
    }
    root.forEach { walk(it) }
    println("================ IDENT13 DONE ================")
}
