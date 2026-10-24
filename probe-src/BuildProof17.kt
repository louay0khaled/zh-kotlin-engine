package probe

import zhe.big.BigArchive
import zhe.render3d.Camera
import zhe.render3d.Mat4
import zhe.render3d.SoftwareRenderer
import zhe.render3d.TemplateModels
import zhe.render3d.TextureLibrary
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.buildModelRenderData
import zhe.render3d.transformTris
import zhe.w3d.Vec3
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Stage 4 slice 17 visual proof, on real data: the real
 * AmericaPowerPlant model rendered by the software renderer at the
 * three construction heights the Android path produces — the
 * instance partMatrix is a pure Z-scale of 0.25 / 0.50 / 1.00 about
 * the model's ground origin (GameActivity.buildUnitPlan). Same
 * geometry path as the game (buildModelRenderData over the merged
 * archives), transformed by exactly that matrix via transformTris.
 *
 * Args: <merged w3d .big> <merged textures .big> <extract dir> <out dir>
 */
fun main(args: Array<String>) {
    val w3d = BigArchive.parse(File(args[0]).readBytes())
    val tex = BigArchive.parse(File(args[1]).readBytes())
    val extractDir = File(args[2])
    val outDir = File(args[3]).apply { mkdirs() }
    val library = TextureLibrary(tex)

    val ref = TemplateModels.load(extractDir).baseModelOf("AmericaPowerPlant")
        ?: error("AmericaPowerPlant has no resolvable base model")
    println("AmericaPowerPlant model: ${ref.modelName} (via ${ref.via})")
    val file = if (ref.modelName.lowercase().endsWith(".w3d")) ref.modelName else "${ref.modelName}.W3D"
    val entry = w3d.entries.firstOrNull {
        it.name.substringAfterLast('\\').substringAfterLast('/').equals(file, ignoreCase = true)
    } ?: error("model $file absent from the merged W3D archive")
    val model = W3dGeometryExtractor.extract(file, w3d.extract(entry))
    val whole = buildModelRenderData(model, listOf(library), null)
    println(
        "model bounds: min=${whole.boundsMin} max=${whole.boundsMax} tris=${whole.trisModelSpace.size}"
    )

    val min = whole.boundsMin
    val maxB = whole.boundsMax
    val center = Vec3((min.x + maxB.x) / 2, (min.y + maxB.y) / 2, (min.z + maxB.z) / 2)
    val dx = maxB.x - min.x; val dy = maxB.y - min.y; val dz = maxB.z - min.z
    val radius = max(1f, sqrt(dx * dx + dy * dy + dz * dz) / 2f)
    val camera = Camera.orbit(center, radius * 2.1f, azimuthDegrees = -38f, elevationDegrees = 32f)

    val scales = listOf(0.25f to "25%", 0.5f to "50%", 1.0f to "100%")
    val size = 512
    val images = ArrayList<BufferedImage>()
    for ((s, label) in scales) {
        val scaleMat = Mat4(
            floatArrayOf(
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, s, 0f,
                0f, 0f, 0f, 1f
            )
        )
        val tris = transformTris(whole.trisModelSpace, scaleMat)
        val renderer = SoftwareRenderer(size, size)
        val fb = renderer.render(tris, camera, Vec3(0.45f, -0.35f, 0.85f))
        val covered = fb.count { (it ushr 24) != 0 }
        println("scale $label: covered pixels=$covered / ${size * size}")
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, size, size, fb, 0, size)
        images += img
    }

    val strip = BufferedImage(size * images.size, size, BufferedImage.TYPE_INT_ARGB)
    val g = strip.createGraphics()
    images.forEachIndexed { i, img ->
        g.drawImage(img, i * size, 0, null)
        try {
            g.color = Color(0, 0, 0, 170)
            g.fillRect(i * size + 8, 8, 210, 30)
            g.color = Color.WHITE
            g.font = Font("SansSerif", Font.BOLD, 19)
            g.drawString("construction ${scales[i].second}", i * size + 16, 30)
        } catch (e: Exception) {
            // Labels are cosmetic.
        }
    }
    g.dispose()
    val outFile = File(outDir, "build17-progress-strip.png")
    ImageIO.write(strip, "png", outFile)
    println("strip: ${outFile.name} (${outFile.length()} bytes)")
}
