package probe

import zhe.big.BigArchive
import zhe.render3d.Camera
import zhe.render3d.InstanceBatchPlanner
import zhe.render3d.ModelRenderData
import zhe.render3d.RenderTri
import zhe.render3d.SoftwareRenderer
import zhe.render3d.TextureLibrary
import zhe.render3d.UnitPose
import zhe.render3d.UnitPoseComposer
import zhe.render3d.UnitRig
import zhe.render3d.W3dAnimationExtractor
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dModel
import zhe.render3d.buildModelRenderData
import zhe.render3d.transformTris
import zhe.w3d.Vec3
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Stage 4 slice 16 proof, on real data: (1) a Crusader (AVLeopard)
 * whose turret yaws 0/45/90/135 degrees through the production pose
 * composer, with the muzzle's world yaw printed per frame; (2) a
 * Comanche (AVComanche) at embedded-clip frames 0/5/10/15, with the
 * main rotor's world angle printed per frame; (3) the per-frame
 * instance-byte accounting for a 40-unit mixed force built from the
 * real rigs, against slice 14's 40 x 76 B baseline. Both units are
 * rendered with the software renderer through the SAME part-geometry
 * path the game uses (buildModelRenderData with onlyMeshes,
 * UnitPoseComposer delta matrices).
 *
 * Args: <merged w3d .big> <merged textures .big> <out dir>
 */
fun main(args: Array<String>) {
    val w3d = BigArchive.parse(File(args[0]).readBytes())
    val tex = BigArchive.parse(File(args[1]).readBytes())
    val outDir = File(args[2]).apply { mkdirs() }
    val library = TextureLibrary(tex)

    val crusader = loadUnit(w3d, "AVLeopard")
    val comanche = loadUnit(w3d, "AVComanche")
    val humvee = loadUnit(w3d, "AVHummer")
    for (u in listOf(crusader, comanche, humvee)) u.describe()

    turretStrip(crusader, library, outDir)
    rotorStrip(comanche, library, outDir)
    byteAccounting(listOf(crusader to 20, humvee to 10, comanche to 10))
}

private class LoadedUnit(val stem: String, val model: W3dModel, val rig: UnitRig) {
    val partData = HashMap<Int, ModelRenderData>()

    fun describe() {
        val names = model.pivots
        println(
            "== $stem: parts=${rig.parts.size} (body meshes=${rig.bodyPart?.meshNames?.size ?: 0}, " +
                "moving=${rig.movingParts.map { "${names[it.pivotIndex].name}:${it.meshNames.size}" }}), " +
                "yaw=${rig.yawJoints.map { names[it].name }}, pitch=${rig.pitchJoints.map { names[it].name }}, " +
                "clip=${rig.clip?.name} kind=${rig.clipKind}"
        )
    }
}

private fun loadUnit(archive: BigArchive, stem: String): LoadedUnit {
    val file = "$stem.w3d"
    val entry = archive.entries.firstOrNull {
        it.name.substringAfterLast('\\').substringAfterLast('/').equals(file, ignoreCase = true)
    } ?: error("model $file absent")
    val bytes = archive.extract(entry)
    val model = W3dGeometryExtractor.extract(file, bytes)
    val anims = W3dAnimationExtractor.extract(file, bytes)
    val clip = anims
        .filter { it.hierarchyName.equals(model.hierarchyName, ignoreCase = true) && it.channels.isNotEmpty() }
        .sortedByDescending { it.name.equals(model.hierarchyName, ignoreCase = true) }
        .firstOrNull()
    return LoadedUnit(stem, model, UnitRig.build(model, clip))
}

/** Part geometry (bind model space, the part's meshes only) — the GameBundle.buildPartData recipe. */
private fun partDataOf(unit: LoadedUnit, library: TextureLibrary, pivotIndex: Int): ModelRenderData {
    return unit.partData.getOrPut(pivotIndex) {
        val part = unit.rig.parts.first { it.pivotIndex == pivotIndex }
        buildModelRenderData(unit.model, listOf(library), null, onlyMeshes = part.meshNames)
    }
}

/** All triangles of the unit posed by [posed], through the production part path. */
private fun posedTris(unit: LoadedUnit, library: TextureLibrary, posed: List<zhe.render3d.W3dPivot>): List<RenderTri> {
    val rel = UnitPoseComposer.partMatrices(unit.model, unit.rig, posed)
    val out = ArrayList<RenderTri>()
    if (unit.rig.bodyPart != null) {
        out += partDataOf(unit, library, -1).trisModelSpace
    }
    for (part in unit.rig.movingParts) {
        val m = rel[part.pivotIndex] ?: continue
        out += transformTris(partDataOf(unit, library, part.pivotIndex).trisModelSpace, m)
    }
    return out
}

private fun frameImage(tris: List<RenderTri>, camera: Camera, size: Int = 512): BufferedImage {
    val renderer = SoftwareRenderer(size, size)
    val fb = renderer.render(tris, camera, Vec3(0.45f, -0.35f, 0.85f))
    val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
    img.setRGB(0, 0, size, size, fb, 0, size)
    return img
}

private fun strip(images: List<BufferedImage>, labels: List<String>, outFile: File) {
    val size = images.first().width
    val strip = BufferedImage(size * images.size, size, BufferedImage.TYPE_INT_ARGB)
    val g = strip.createGraphics()
    images.forEachIndexed { i, img ->
        g.drawImage(img, i * size, 0, null)
        try {
            g.color = Color(0, 0, 0, 170)
            g.fillRect(i * size + 8, 8, 190, 30)
            g.color = Color.WHITE
            g.font = Font("SansSerif", Font.BOLD, 19)
            g.drawString(labels[i], i * size + 16, 30)
        } catch (e: Exception) {
            // Labels are cosmetic.
        }
    }
    g.dispose()
    ImageIO.write(strip, "png", outFile)
    println("strip: ${outFile.name} (${outFile.length()} bytes)")
}

private fun unitCamera(unit: LoadedUnit, library: TextureLibrary): Camera {
    val whole = buildModelRenderData(unit.model, listOf(library), null)
    val min = whole.boundsMin
    val maxB = whole.boundsMax
    val center = Vec3((min.x + maxB.x) / 2, (min.y + maxB.y) / 2, (min.z + maxB.z) / 2)
    val dx = maxB.x - min.x; val dy = maxB.y - min.y; val dz = maxB.z - min.z
    val radius = max(1f, sqrt(dx * dx + dy * dy + dz * dz) / 2f)
    return Camera.orbit(center, radius * 2.1f, azimuthDegrees = -38f, elevationDegrees = 32f)
}

private fun turretStrip(unit: LoadedUnit, library: TextureLibrary, outDir: File) {
    val camera = unitCamera(unit, library)
    val barrelIdx = unit.model.pivots.indexOfFirst { it.name.equals("BARREL01", ignoreCase = true) }
    val yaws = listOf(0f, 45f, 90f, 135f)
    val images = ArrayList<BufferedImage>()
    for (yawDeg in yaws) {
        val yaw = Math.toRadians(yawDeg.toDouble()).toFloat()
        val posed = UnitPoseComposer.posedPivots(unit.model, unit.rig, null, yaw, 0f)
        val world = unit.model.pivotWorldMatrices(posed)
        val dir = world[barrelIdx].transformDirection(Vec3(1f, 0f, 0f))
        val worldYaw = Math.toDegrees(atan2(dir.y.toDouble(), dir.x.toDouble()))
        println(
            "crusader yaw input=${"%.0f".format(yawDeg)} deg -> muzzle world yaw=${"%.2f".format(worldYaw)} deg " +
                "(dir ${"%.3f".format(dir.x)}, ${"%.3f".format(dir.y)}, ${"%.3f".format(dir.z)})"
        )
        images += frameImage(posedTris(unit, library, posed), camera)
    }
    strip(images, yaws.map { "turret yaw ${it.toInt()} deg" }, File(outDir, "anim16-crusader-turret-strip.png"))
}

private fun rotorStrip(unit: LoadedUnit, library: TextureLibrary, outDir: File) {
    val camera = unitCamera(unit, library)
    val rotorIdx = unit.model.pivots.indexOfFirst { it.name.equals("PROPELLER01", ignoreCase = true) }
    val frames = listOf(0f, 5f, 10f, 15f)
    val images = ArrayList<BufferedImage>()
    for (f in frames) {
        val posed = UnitPoseComposer.posedPivots(unit.model, unit.rig, f, 0f, 0f)
        val world = unit.model.pivotWorldMatrices(posed)
        val m = world[rotorIdx].m
        val angle = Math.toDegrees(atan2(m[4].toDouble(), m[0].toDouble()))
        println("comanche clip frame=${"%.0f".format(f)} -> PROPELLER01 world X-basis angle=${"%.2f".format(angle)} deg")
        images += frameImage(posedTris(unit, library, posed), camera)
    }
    strip(images, frames.map { "clip frame ${it.toInt()}" }, File(outDir, "anim16-comanche-rotor-strip.png"))
}

private fun byteAccounting(force: List<Pair<LoadedUnit, Int>>) {
    val poses = ArrayList<UnitPose>()
    for ((unit, count) in force) {
        repeat(count) { i ->
            val pos = Vec3(i * 15f, 0f, 0f)
            if (unit.rig.bodyPart != null) {
                poses += UnitPose(unit.rig.partKey(unit.stem, -1), pos, 0f)
            }
            for (part in unit.rig.movingParts) {
                poses += UnitPose(unit.rig.partKey(unit.stem, part.pivotIndex), pos, 0f, partMatrix = zhe.render3d.Mat4.identity())
            }
        }
    }
    val plan = InstanceBatchPlanner.plan(poses)
    val instances = InstanceBatchPlanner.totalInstances(plan)
    val units = force.sumOf { it.second }
    val bytes = instances * InstanceBatchPlanner.INSTANCE_BYTES
    println(
        "byte accounting: $units units -> $instances instances " +
            "(${force.joinToString(", ") { "${it.first.stem} x${it.second} = ${it.second * (it.first.rig.parts.size)} inst" }}) " +
            "= $bytes B/frame of instance data; slice-14 baseline for $units plain units = " +
            "${units * InstanceBatchPlanner.INSTANCE_BYTES} B/frame; overlay unchanged (~5 KB in the slice-14 scenario)"
    )
}
