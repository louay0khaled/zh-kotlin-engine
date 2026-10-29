package probe

import zhe.big.BigArchive
import zhe.render3d.SceneBuilder
import zhe.render3d.TextureLibrary
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.buildModelRenderData
import java.io.File

/**
 * Slice 30 identification probe #11 (D1 decision): build the Supply
 * Dock's render data exactly as the scene does and account, per mesh,
 * for textured vs flat triangles; then report which archive entry
 * "Lightbeam.tga" resolves to in the app-order libraries and that
 * entry's decoded alpha profile. Args: <W3DZH.big> <W3D.big>
 * <TexturesZH.big> <Textures.big>
 */
fun main(args: Array<String>) {
    val w3dArchives = listOf(BigArchive.parse(File(args[0]).readBytes()), BigArchive.parse(File(args[1]).readBytes()))
    val texArchives = listOf(BigArchive.parse(File(args[2]).readBytes()), BigArchive.parse(File(args[3]).readBytes()))
    val libraries = texArchives.map { TextureLibrary(it) }

    println("Lightbeam.tga resolution:")
    for ((i, lib) in libraries.withIndex()) {
        val entry = lib.resolveEntryName("Lightbeam.tga")
        println("  lib[$i] -> $entry")
        if (entry != null) {
            val tex = lib.resolve("Lightbeam.tga")
            if (tex != null) {
                var sumA = 0L; var minA = 255; var maxA = 0; var sumR = 0L
                for (p in tex.argb) {
                    val a = (p ushr 24) and 0xFF
                    sumA += a; sumR += (p ushr 16) and 0xFF
                    if (a < minA) minA = a; if (a > maxA) maxA = a
                }
                val n = tex.argb.size
                println("    decoded ${tex.width}x${tex.height} avgA=${sumA / n} alpha[$minA..$maxA] avgR=${sumR / n}")
            }
        }
    }

    val found = w3dArchives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, "ZBSupplyDK") }!!
    val model = W3dGeometryExtractor.extract(found.first, found.second)
    val data = buildModelRenderData(model, libraries, null)
    println("ZBSupplyDK render data: tris=${data.trisModelSpace.size} bounds=${data.boundsMin}..${data.boundsMax} missing=${data.missingTextures}")
    // Per source mesh accounting via the placed meshes:
    for (mesh in model.meshes) {
        println("  MESH ${mesh.fullName} tris=${mesh.triCount} textures=${mesh.textureNames}")
    }
    var textured = 0; var flat = 0
    val flatByColor = HashMap<Int, Int>()
    for (tri in data.trisModelSpace) {
        if (tri.texture != null) textured++ else { flat++; flatByColor.merge(tri.flatColor, 1, Int::plus) }
    }
    println("render tris: textured=$textured flat=$flat flatColors=${flatByColor.entries.map { "0x${Integer.toHexString(it.key)} x${it.value}" }}")
    // Which tris are flat: print their centroid bounds to see if they are the beams.
    var flatMinX = Float.MAX_VALUE; var flatMaxX = -Float.MAX_VALUE
    var flatMinY = Float.MAX_VALUE; var flatMaxY = -Float.MAX_VALUE
    var flatMinZ = Float.MAX_VALUE; var flatMaxZ = -Float.MAX_VALUE
    for (tri in data.trisModelSpace) {
        if (tri.texture != null) continue
        for (p in listOf(tri.p0, tri.p1, tri.p2)) {
            if (p.x < flatMinX) flatMinX = p.x; if (p.x > flatMaxX) flatMaxX = p.x
            if (p.y < flatMinY) flatMinY = p.y; if (p.y > flatMaxY) flatMaxY = p.y
            if (p.z < flatMinZ) flatMinZ = p.z; if (p.z > flatMaxZ) flatMaxZ = p.z
        }
    }
    if (flat > 0) println("flat tri bounds: x[$flatMinX..$flatMaxX] y[$flatMinY..$flatMaxY] z[$flatMinZ..$flatMaxZ]")
    // Textured beam tris: check blend distribution.
    val blends = data.trisModelSpace.filter { it.texture != null }.groupingBy { it.blend }.eachCount()
    println("textured tri blends: $blends")
    println("================ IDENT11 DONE ================")
}
