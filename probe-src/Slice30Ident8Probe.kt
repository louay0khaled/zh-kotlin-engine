package probe

import zhe.big.BigArchive
import zhe.render3d.AnimChannelType
import zhe.render3d.BlendSpec
import zhe.render3d.Camera
import zhe.render3d.Quat
import zhe.render3d.RenderTri
import zhe.render3d.SceneBuilder
import zhe.render3d.Skinner
import zhe.render3d.SoftwareRenderer
import zhe.render3d.W3dAnimation
import zhe.render3d.W3dAnimationExtractor
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dPivot
import zhe.w3d.Vec3
import java.io.File

/**
 * Slice 30 identification probe #8 (D2 visual decision): render the
 * Ranger under the candidate channel semantics (translation mode x
 * rotation mode) with gun triangles red. The retail-correct reading
 * shows a coherent soldier holding the rifle in both hands.
 * Args: <W3DZH.big> <W3D.big> <outDir>
 */
fun main(args: Array<String>) {
    val archives = listOf(BigArchive.parse(File(args[0]).readBytes()), BigArchive.parse(File(args[1]).readBytes()))
    fun model(name: String) = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, name) }
        ?.let { W3dGeometryExtractor.extract(it.first, it.second) } ?: error("no model $name")
    val joined = Skinner.withSkeleton(model("AIRngr_SKN"), model("AIRngr_SKL"))
    val skin = joined.meshes.first { it.influences != null }
    val gunVerts = (0 until skin.vertexCount).filter { skin.influences!![it].boneIndex == 14 }.toSet()

    fun posedWith(anim: W3dAnimation, frame: Float, tMode: Int, rMode: Int): List<W3dPivot> {
        val byPivot = anim.channels.groupBy { it.pivot }
        val scratch = FloatArray(4)
        return joined.pivots.mapIndexed { index, bind ->
            val chs = byPivot[index] ?: return@mapIndexed bind
            var dx = 0f; var dy = 0f; var dz = 0f; var hasT = false
            var r = bind.rotation
            for (channel in chs) {
                channel.sample(frame, true, anim.numFrames, scratch)
                when (channel.type) {
                    AnimChannelType.X_TRANSLATION -> { dx = scratch[0]; hasT = true }
                    AnimChannelType.Y_TRANSLATION -> { dy = scratch[0]; hasT = true }
                    AnimChannelType.Z_TRANSLATION -> { dz = scratch[0]; hasT = true }
                    AnimChannelType.QUATERNION -> {
                        val q = Quat(scratch[0], scratch[1], scratch[2], scratch[3]).normalized()
                        r = when (rMode) {
                            0 -> (bind.rotation * q).normalized()
                            1 -> (q * bind.rotation).normalized()
                            2 -> q
                            else -> bind.rotation
                        }
                    }
                }
            }
            var t = bind.translation
            if (hasT) {
                t = when (tMode) {
                    0 -> Vec3(t.x + dx, t.y + dy, t.z + dz)
                    1 -> {
                        val q = bind.rotation
                        val qc = Quat(-q.x, -q.y, -q.z, q.w)
                        val rr = q * Quat(dx, dy, dz, 0f) * qc
                        Vec3(t.x + rr.x, t.y + rr.y, t.z + rr.z)
                    }
                    else -> Vec3(dx, dy, dz)
                }
            }
            bind.copy(translation = t, rotation = r)
        }
    }

    val outDir = File(args[2]); outDir.mkdirs()
    for (animName in listOf("AIRngr_RNA", "AIRngr_STA")) {
        val found = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, animName) }!!
        val anim = W3dAnimationExtractor.extract(found.first, found.second).first { it.name.equals(animName, true) }
        for ((tMode, rMode) in listOf(0 to 0, 1 to 0, 1 to 1, 1 to 2, 0 to 2)) {
            val posed = posedWith(anim, 8f, tMode, rMode)
            val placed = Skinner.placedMeshesPosed(joined, posed)
            val pm = placed.first { it.geometry.fullName == skin.fullName }
            val tris = ArrayList<RenderTri>()
            for (t in 0 until skin.triCount) {
                val ia = skin.triangles[t * 3]; val ib = skin.triangles[t * 3 + 1]; val ic = skin.triangles[t * 3 + 2]
                fun v(i: Int) = Vec3(pm.positions[i * 3], pm.positions[i * 3 + 1], pm.positions[i * 3 + 2])
                val nrm = pm.normals
                fun n(i: Int) = if (nrm != null) Vec3(nrm[i * 3], nrm[i * 3 + 1], nrm[i * 3 + 2]) else Vec3(0f, 0f, 1f)
                val isGun = ia in gunVerts || ib in gunVerts || ic in gunVerts
                tris += RenderTri(
                    v(ia), v(ib), v(ic), n(ia), n(ib), n(ic), null, null,
                    if (isGun) 0xFFFF2020.toInt() else 0xFF9AA0A8.toInt(),
                    0xFFFFFF, BlendSpec.OPAQUE
                )
            }
            val renderer = SoftwareRenderer(360, 360)
            val camera = Camera(Vec3(24f, -24f, 15f), Vec3(0f, 0f, 7f), Vec3(0f, 0f, 1f), 40f)
            val img = renderer.render(tris, camera, Vec3(0.4f, -0.3f, 0.85f), 0xFF202830.toInt())
            val bi = java.awt.image.BufferedImage(360, 360, java.awt.image.BufferedImage.TYPE_INT_RGB)
            bi.setRGB(0, 0, 360, 360, img, 0, 360)
            val out = File(outDir, "${animName}_t${tMode}r${rMode}.png")
            javax.imageio.ImageIO.write(bi, "png", out)
            println("wrote $out")
        }
    }
    println("================ IDENT8 DONE ================")
}
