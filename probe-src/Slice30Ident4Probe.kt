package probe

import zhe.big.BigArchive
import zhe.render3d.Animator
import zhe.render3d.Camera
import zhe.render3d.SceneBuilder
import zhe.render3d.Skinner
import zhe.render3d.SoftwareRenderer
import zhe.render3d.W3dAnimationExtractor
import zhe.render3d.W3dGeometryExtractor
import zhe.w3d.Vec3
import java.io.File
import kotlin.math.sqrt

/**
 * Slice 30 identification probe #4 (D2, decisive): replicate the app's
 * exact skinning call chain for the Ranger's MOVING animation
 * (AIRngr_RNA, the state in the device screenshot) and measure, per
 * frame, where the BONE-GUN vertices land relative to the hands; then
 * software-render one frame with the gun triangles painted red.
 * Args: <W3DZH.big> <W3D.big> <outPng>
 */
fun main(args: Array<String>) {
    val archives = listOf(BigArchive.parse(File(args[0]).readBytes()), BigArchive.parse(File(args[1]).readBytes()))
    fun model(name: String) = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, name) }
        ?.let { W3dGeometryExtractor.extract(it.first, it.second) } ?: error("no model $name")
    val joined = Skinner.withSkeleton(model("AIRngr_SKN"), model("AIRngr_SKL"))
    val animFound = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, "AIRngr_RNA") } ?: error("no RNA")
    val anim = W3dAnimationExtractor.extract(animFound.first, animFound.second)
        .first { it.name.equals("AIRngr_RNA", true) }
    println("RNA frames=${anim.numFrames} rate=${anim.frameRate} pivots=${joined.pivots.size}")

    val skin = joined.meshes.first { it.influences != null }
    fun centroid(pos: FloatArray, bone: Int): Triple<Float, Float, Float> {
        var sx = 0f; var sy = 0f; var sz = 0f; var n = 0
        for (v in 0 until skin.vertexCount) {
            if (skin.influences!![v].boneIndex != bone) continue
            sx += pos[v * 3]; sy += pos[v * 3 + 1]; sz += pos[v * 3 + 2]; n++
        }
        return Triple(sx / n, sy / n, sz / n)
    }
    fun dist(a: Triple<Float, Float, Float>, b: Triple<Float, Float, Float>): Float {
        val dx = a.first - b.first; val dy = a.second - b.second; val dz = a.third - b.third
        return sqrt(dx * dx + dy * dy + dz * dz)
    }
    for (frame in listOf(0f, 4f, 8f, 12f, 16f, 20f, 24f)) {
        val placed = Skinner.placedMeshesSkinned(joined, anim, frame)
        val pm = placed.first { it.geometry.fullName == skin.fullName }
        val gun = centroid(pm.positions, 14)
        val rHand = centroid(pm.positions, 8)
        val lHand = centroid(pm.positions, 6)
        val root = centroid(pm.positions, 2)
        println(
            "frame ${frame.toInt()}: gun=${f3(gun)} distToRHand=${f(dist(gun, rHand))} " +
                "distToLHand=${f(dist(gun, lHand))} body=${f3(root)}"
        )
    }
    // Render frame 8 with gun triangles red, body grey.
    val frame = 8f
    val placed = Skinner.placedMeshesSkinned(joined, anim, frame)
    val pm = placed.first { it.geometry.fullName == skin.fullName }
    val tris = ArrayList<zhe.render3d.RenderTri>()
    val gunVerts = (0 until skin.vertexCount).filter { skin.influences!![it].boneIndex == 14 }.toSet()
    for (t in 0 until skin.triCount) {
        val ia = skin.triangles[t * 3]; val ib = skin.triangles[t * 3 + 1]; val ic = skin.triangles[t * 3 + 2]
        fun v(i: Int) = Vec3(pm.positions[i * 3], pm.positions[i * 3 + 1], pm.positions[i * 3 + 2])
        val isGun = ia in gunVerts || ib in gunVerts || ic in gunVerts
        val nrm = pm.normals
        fun n(i: Int) = if (nrm != null) Vec3(nrm[i * 3], nrm[i * 3 + 1], nrm[i * 3 + 2]) else Vec3(0f, 0f, 1f)
        tris += zhe.render3d.RenderTri(
            v(ia), v(ib), v(ic), n(ia), n(ib), n(ic), null, null,
            if (isGun) 0xFFFF2020.toInt() else 0xFF9AA0A8.toInt(),
            0xFFFFFF,
            zhe.render3d.BlendSpec.OPAQUE
        )
    }
    val renderer = SoftwareRenderer(480, 480)
    val camera = Camera(Vec3(26f, -26f, 16f), Vec3(0f, 0f, 7f), Vec3(0f, 0f, 1f), 40f)
    val img = renderer.render(tris, camera, Vec3(0.4f, -0.3f, 0.85f), 0xFF202830.toInt())
    val bi = java.awt.image.BufferedImage(480, 480, java.awt.image.BufferedImage.TYPE_INT_RGB)
    bi.setRGB(0, 0, 480, 480, img, 0, 480)
    javax.imageio.ImageIO.write(bi, "png", File(args[2]))
    println("render written to ${args[2]}")
    // Also print the posed pivot 14 vs bind pivot 14 (Animator channel check)
    val posed = Animator.posedPivots(joined, anim, frame)
    println("bind pivot14=${joined.pivots[14]}")
    println("posed pivot14=${posed[14]}")
    println("bind pivot8=${joined.pivots[8]}")
    println("posed pivot8=${posed[8]}")
    println("================ IDENT4 DONE ================")
}

private fun f(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)
private fun f3(t: Triple<Float, Float, Float>): String = "(${f(t.first)},${f(t.second)},${f(t.third)})"
