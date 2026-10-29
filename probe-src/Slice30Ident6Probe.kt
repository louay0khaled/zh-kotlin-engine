package probe

import zhe.big.BigArchive
import zhe.render3d.AnimChannelType
import zhe.render3d.Animator
import zhe.render3d.Mat4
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
 * Slice 30 identification probe #6 (D2 decision): the Animator reads
 * animation channels as DELTAS over bind (translation added, rotation
 * composed bind x delta). Test that reading against the alternatives
 * (absolute; mixed) for BONE-GUN, scoring each by two retail
 * invariants: the rifle's grip end must sit at the R HAND bone, and
 * MUZZLE01 (child of BONE-GUN) must land on the rifle at its tip.
 * Args: <W3DZH.big> <W3D.big>
 */
fun main(args: Array<String>) {
    val archives = listOf(BigArchive.parse(File(args[0]).readBytes()), BigArchive.parse(File(args[1]).readBytes()))
    fun model(name: String) = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, name) }
        ?.let { W3dGeometryExtractor.extract(it.first, it.second) } ?: error("no model $name")
    val joined = Skinner.withSkeleton(model("AIRngr_SKN"), model("AIRngr_SKL"))
    val skin = joined.meshes.first { it.influences != null }
    val gunVerts = (0 until skin.vertexCount).filter { skin.influences!![it].boneIndex == 14 }
    val handVerts = (0 until skin.vertexCount).filter { skin.influences!![it].boneIndex == 8 }

    fun posedWith(anim: W3dAnimation, frame: Float, mode: Int): List<W3dPivot> {
        val byPivot = anim.channels.groupBy { it.pivot }
        val scratch = FloatArray(4)
        return joined.pivots.mapIndexed { index, bind ->
            val chs = byPivot[index] ?: return@mapIndexed bind
            var t = bind.translation
            var r = bind.rotation
            for (channel in chs) {
                channel.sample(frame, true, anim.numFrames, scratch)
                when (channel.type) {
                    AnimChannelType.X_TRANSLATION ->
                        t = Vec3(if (mode == 2 || mode == 3) scratch[0] else bind.translation.x + scratch[0], t.y, t.z)
                    AnimChannelType.Y_TRANSLATION ->
                        t = Vec3(t.x, if (mode == 2 || mode == 3) scratch[0] else bind.translation.y + scratch[0], t.z)
                    AnimChannelType.Z_TRANSLATION ->
                        t = Vec3(t.x, t.y, if (mode == 2 || mode == 3) scratch[0] else bind.translation.z + scratch[0])
                    AnimChannelType.QUATERNION -> {
                        val q = Quat(scratch[0], scratch[1], scratch[2], scratch[3]).normalized()
                        r = if (mode == 1 || mode == 3) q else (bind.rotation * q).normalized()
                    }
                }
            }
            bind.copy(translation = t, rotation = r)
        }
    }
    // mode: 0 = current (delta T, delta R); 1 = delta T, absolute R;
    //       2 = absolute T, delta R;      3 = absolute T, absolute R

    for (animName in listOf("AIRngr_RNA", "AIRngr_STA")) {
        val found = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, animName) }!!
        val anim = W3dAnimationExtractor.extract(found.first, found.second).first { it.name.equals(animName, true) }
        for (mode in 0..3) {
            val posed = posedWith(anim, 8f, mode)
            val boneMats = Skinner.boneMatrices(joined, posed)
            fun skinned(v: Int): Vec3 {
                val bone = skin.influences!![v].boneIndex
                return boneMats[bone].transformPoint(
                    Vec3(skin.positions[v * 3], skin.positions[v * 3 + 1], skin.positions[v * 3 + 2])
                )
            }
            val gunPts = gunVerts.map { skinned(it) }
            val handC = centroid(handVerts.map { skinned(it) })
            val gunC = centroid(gunPts)
            val minGrip = gunPts.minOf { d(it, handC) }
            // Muzzle world position: pivot 15 world matrix applied to its origin.
            val worlds = joined.pivotWorldMatrices(posed)
            val muzzle = worlds[15].transformPoint(Vec3(0f, 0f, 0f))
            val muzzleToGun = gunPts.minOf { d(it, muzzle) }
            println(
                "$animName mode=$mode gunC=${f3(gunC)} minDist(gunVerts,RHandC)=${f(minGrip)} " +
                    "muzzle=${f3(muzzle)} minDist(gunVerts,muzzle)=${f(muzzleToGun)}"
            )
        }
        // Current-semantics reference via the real Animator for cross-check:
        val posedA = Animator.posedPivots(joined, anim, 8f)
        println("  animator pivot14 matches mode0: ${posedA[14].translation == posedWith(anim, 8f, 0)[14].translation}")
    }
    println("================ IDENT6 DONE ================")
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
