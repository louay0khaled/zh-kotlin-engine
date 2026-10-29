package probe

import zhe.big.BigArchive
import zhe.render3d.AnimChannelType
import zhe.render3d.Quat
import zhe.render3d.SceneBuilder
import zhe.render3d.Skinner
import zhe.render3d.W3dAnimation
import zhe.render3d.W3dAnimationExtractor
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dPivot
import zhe.w3d.Vec3
import java.io.File
import kotlin.math.sqrt

/**
 * Slice 30 identification probe #7 (D2 decision, brute force): score
 * 3 translation readings x 4 rotation readings of the animation
 * channels by the two-hands invariant — in a carried-rifle pose the
 * rifle's vertices must come within ~1.5 units of BOTH hand-bone
 * vertex centroids. Args: <W3DZH.big> <W3D.big>
 */
fun main(args: Array<String>) {
    val archives = listOf(BigArchive.parse(File(args[0]).readBytes()), BigArchive.parse(File(args[1]).readBytes()))
    fun model(name: String) = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, name) }
        ?.let { W3dGeometryExtractor.extract(it.first, it.second) } ?: error("no model $name")
    val joined = Skinner.withSkeleton(model("AIRngr_SKN"), model("AIRngr_SKL"))
    val skin = joined.meshes.first { it.influences != null }
    fun vertsOf(bone: Int) = (0 until skin.vertexCount).filter { skin.influences!![it].boneIndex == bone }

    fun posedWith(anim: W3dAnimation, frame: Float, tMode: Int, rMode: Int): List<W3dPivot> {
        val byPivot = anim.channels.groupBy { it.pivot }
        val scratch = FloatArray(4)
        return joined.pivots.mapIndexed { index, bind ->
            val chs = byPivot[index] ?: return@mapIndexed bind
            var tx = bind.translation.x; var ty = bind.translation.y; var tz = bind.translation.z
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
                            0 -> (bind.rotation * q).normalized()   // current
                            1 -> (q * bind.rotation).normalized()   // flipped order
                            2 -> q                                  // absolute
                            else -> bind.rotation                   // ignore channel
                        }
                    }
                }
            }
            if (hasT) {
                when (tMode) {
                    0 -> { tx += dx; ty += dy; tz += dz }                        // parent-frame delta (current)
                    1 -> {                                                       // bone-local delta
                        val q = bind.rotation
                        val qc = Quat(-q.x, -q.y, -q.z, q.w)
                        val p = Quat(dx, dy, dz, 0f)
                        val r = q * p * qc
                        tx += r.x; ty += r.y; tz += r.z
                    }
                    2 -> { tx = dx; ty = dy; tz = dz }                           // absolute
                }
            }
            bind.copy(translation = Vec3(tx, ty, tz), rotation = r)
        }
    }

    for (animName in listOf("AIRngr_RNA", "AIRngr_STA")) {
        val found = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, animName) }!!
        val anim = W3dAnimationExtractor.extract(found.first, found.second).first { it.name.equals(animName, true) }
        for (frame in listOf(8f, 30f)) {
            for (tMode in 0..2) {
                for (rMode in 0..3) {
                    val posed = posedWith(anim, frame, tMode, rMode)
                    val boneMats = Skinner.boneMatrices(joined, posed)
                    fun skinned(v: Int): Vec3 {
                        val bone = skin.influences!![v].boneIndex
                        return boneMats[bone].transformPoint(
                            Vec3(skin.positions[v * 3], skin.positions[v * 3 + 1], skin.positions[v * 3 + 2])
                        )
                    }
                    val gunPts = vertsOf(14).map { skinned(it) }
                    val rC = centroid(vertsOf(8).map { skinned(it) })
                    val lC = centroid(vertsOf(6).map { skinned(it) })
                    val dR = gunPts.minOf { d(it, rC) }
                    val dL = gunPts.minOf { d(it, lC) }
                    println("$animName f=${frame.toInt()} t=$tMode r=$rMode score=${f(dR + dL)} (R=${f(dR)} L=${f(dL)}) gunC=${f3(centroid(gunPts))}")
                }
            }
        }
    }
    println("================ IDENT7 DONE ================")
}

private fun centroid(pts: List<Vec3>): Vec3 {
    var sx = 0f; var sy = 0f; var sz = 0f
    for (p in pts) { sx += p.x; sy += p.y; sz += p.z }
    return Vec3(sx / pts.size, sy / pts.size, sz / pts.size)
}
private fun d(a: Vec3, b: Vec3): Float {
    val dx = a.x - b.x; val dy = a.y - b.y; val dz = a.z - b.z
    return sqrt(dx * dx + dy * dy + dz * dz)
}
private fun f(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)
private fun f3(v: Vec3): String = "(${f(v.x)},${f(v.y)},${f(v.z)})"
