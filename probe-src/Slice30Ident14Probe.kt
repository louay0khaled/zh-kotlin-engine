package probe

import zhe.big.BigArchive
import zhe.render3d.Camera
import zhe.render3d.SceneBuilder
import zhe.render3d.SoftwareRenderer
import zhe.render3d.TextureLibrary
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.buildModelRenderData
import zhe.w3d.Vec3
import java.io.File

/**
 * Slice 30 identification probe #14 (D1 visual verdict): software-
 * render the Supply Dock over a grass-green background from a
 * game-like angle. If the JVM (authored-data) render shows the same
 * bright solid cones as the device, the engine is faithful to the
 * data; if it shows faint glows, a GL-side divergence remains.
 * Args: <W3DZH.big> <W3D.big> <TexturesZH.big> <Textures.big> <outPng>
 */
fun main(args: Array<String>) {
    val w3dArchives = listOf(BigArchive.parse(File(args[0]).readBytes()), BigArchive.parse(File(args[1]).readBytes()))
    val libraries = listOf(BigArchive.parse(File(args[2]).readBytes()), BigArchive.parse(File(args[3]).readBytes()))
        .map { TextureLibrary(it) }
    val found = w3dArchives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, "ZBSupplyDK") }!!
    val model = W3dGeometryExtractor.extract(found.first, found.second)
    val data = buildModelRenderData(model, libraries, null)
    // Game-like camera: dock is 92x112x44; view from front-left above.
    val renderer = SoftwareRenderer(720, 540)
    val camera = Camera(Vec3(95f, -95f, 85f), Vec3(0f, 0f, 8f), Vec3(0f, 0f, 1f), 42f)
    val img = renderer.render(data.trisModelSpace, camera, Vec3(0.45f, -0.35f, 0.85f), 0xFF5A7038.toInt())
    val bi = java.awt.image.BufferedImage(720, 540, java.awt.image.BufferedImage.TYPE_INT_RGB)
    bi.setRGB(0, 0, 720, 540, img, 0, 720)
    javax.imageio.ImageIO.write(bi, "png", File(args[4]))
    println("wrote ${args[4]}")
    println("================ IDENT14 DONE ================")
}
