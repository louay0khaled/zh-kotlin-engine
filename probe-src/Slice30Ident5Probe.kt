package probe

import zhe.big.BigArchive
import zhe.render3d.Animator
import zhe.render3d.SceneBuilder
import zhe.render3d.Skinner
import zhe.render3d.W3dAnimationExtractor
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.Quat
import java.io.File

/**
 * Slice 30 identification probe #5 (D2 bisect): dump the RNA + STA
 * animation channels for BONE-GUN (14), MUZZLE01 (15) and two body
 * pivots (8 R HAND, 3 SPINE1): channel types, key ranges, and the
 * sampled values at the frames probe 4 measured — to decide whether
 * the gun's channel is absolute-valued where the Animator expects
 * deltas, or whether the gun simply has no business channel at all.
 * Args: <W3DZH.big> <W3D.big>
 */
fun main(args: Array<String>) {
    val archives = listOf(BigArchive.parse(File(args[0]).readBytes()), BigArchive.parse(File(args[1]).readBytes()))
    fun model(name: String) = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, name) }
        ?.let { W3dGeometryExtractor.extract(it.first, it.second) } ?: error("no model $name")
    val joined = Skinner.withSkeleton(model("AIRngr_SKN"), model("AIRngr_SKL"))
    for (animName in listOf("AIRngr_RNA", "AIRngr_STA")) {
        val found = archives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, animName) } ?: error("no $animName")
        val anim = W3dAnimationExtractor.extract(found.first, found.second).first { it.name.equals(animName, true) }
        println("==== $animName frames=${anim.numFrames} channels=${anim.channels.size} vis=${anim.visChannels.size}")
        println("  pivots with channels: ${anim.channels.map { it.pivot }.distinct().sorted()}")
        for (pivot in listOf(3, 8, 14, 15)) {
            val bind = joined.pivots[pivot]
            println("  PIVOT $pivot (${bind.name}) bindT=${bind.translation} bindQ=${bind.rotation}")
            for (ch in anim.channelsFor(pivot)) {
                val scratch = FloatArray(4)
                ch.sample(8f, true, anim.numFrames, scratch)
                val keys = ch.keyFrames.joinToString(",")
                val firstVals = (0 until ch.vecLen).map { ch.values[it] }
                println(
                    "    type=${ch.type} vecLen=${ch.vecLen} sparse=${ch.sparseKeys} keys=[$keys] " +
                        "firstKey=$firstVals sample@8=${scratch.toList()}"
                )
            }
            val posed = Animator.posedPivots(joined, anim, 8f)[pivot]
            println("    POSED@8 T=${posed.translation} Q=${posed.rotation}")
            // What the retail-absolute reading would give: channel value as-is.
            val q = anim.channelsFor(pivot).firstOrNull { it.type == zhe.render3d.AnimChannelType.QUATERNION }
            if (q != null) {
                val s = FloatArray(4); q.sample(8f, true, anim.numFrames, s)
                println("    channel quat@8 (raw) = ${Quat(s[0], s[1], s[2], s[3])}")
            }
        }
    }
    println("================ IDENT5 DONE ================")
}
