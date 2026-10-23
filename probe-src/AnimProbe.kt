package probe

import zhe.big.BigArchive
import zhe.render3d.Animator
import zhe.render3d.Camera
import zhe.render3d.HouseColor
import zhe.render3d.PlacedMesh
import zhe.render3d.RenderTexture
import zhe.render3d.RenderTri
import zhe.render3d.SoftwareRenderer
import zhe.render3d.TextureLibrary
import zhe.render3d.W3dAnimationExtractor
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dModel
import zhe.w3d.Vec3
import zhe.w3d.W3dFile
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Stage 4 slice 8 proof: (1) decode census of the merged W3D archive
 * (ZH layered over vanilla) with the real animation extractor —
 * channel counts by type, key totals, quaternion-norm violations,
 * exporter-padding totals; (2) UVRadarVan proof: the GLA Radar Van's
 * dish pivot carries a single quaternion channel keyed to frames
 * 1..79 whose keys step a constant ~0.0785 rad/frame about a fixed
 * axis (measured from the data), so six frames across the loop show
 * the dish at ~0/59/122/180/243/301 degrees of swing. Per frame the
 * probe prints the sampled dish delta angle and the dish meshes'
 * placed centroid, then renders the posed model.
 *
 * Args: <merged w3d .big> <merged tex .big> <outDir>
 */
fun main(args: Array<String>) {
    val w3dArchive = BigArchive.parse(File(args[0]).readBytes())
    val texArchive = BigArchive.parse(File(args[1]).readBytes())
    val outDir = File(args[2]).apply { mkdirs() }
    val library = TextureLibrary(texArchive)

    census(w3dArchive)
    radarVan(w3dArchive, library, outDir)
}

// ---------------------------------------------------------------- census

private fun census(archive: BigArchive) {
    var files = 0
    var parseBroken = 0
    var decodeFailures = 0
    var filesPlain = 0
    var filesCompressed = 0
    var filesBoth = 0
    var plainChannels = 0
    var compChannels = 0
    var visChannels = 0
    var unsupportedVis = 0
    var totalKeys = 0L
    val byType = sortedMapOf<Int, Int>()
    var quatKeysChecked = 0L
    var quatNormViolations = 0L
    var paddedChannels = 0
    var paddingSlots = 0L

    for (entry in archive.entries) {
        if (!entry.name.lowercase().endsWith(".w3d")) continue
        files++
        val bytes = archive.extract(entry) ?: continue
        val parsed = try {
            W3dFile.parse(bytes)
        } catch (e: Exception) {
            parseBroken++
            continue
        }
        val anims = try {
            W3dAnimationExtractor.extract(entry.name, bytes)
        } catch (e: Exception) {
            decodeFailures++
            continue
        }
        if (anims.isEmpty()) continue
        val hasPlain = anims.any { !it.compressed }
        val hasComp = anims.any { it.compressed }
        if (hasPlain && hasComp) filesBoth++ else if (hasPlain) filesPlain++ else filesCompressed++
        for (anim in anims) {
            if (anim.compressed) compChannels += anim.channels.size else plainChannels += anim.channels.size
            visChannels += anim.visChannels.size
            unsupportedVis += anim.unsupportedVisChannels
            for (ch in anim.channels) {
                byType.merge(ch.type, 1, Int::plus)
                totalKeys += ch.keyCount
                if (ch.type == 6) {
                    for (k in 0 until ch.keyCount) {
                        val x = ch.values[k * 4]; val y = ch.values[k * 4 + 1]
                        val z = ch.values[k * 4 + 2]; val w = ch.values[k * 4 + 3]
                        val n = sqrt(x * x + y * y + z * z + w * w)
                        quatKeysChecked++
                        if (abs(n - 1f) > 0.01f) quatNormViolations++
                    }
                }
            }
        }
        // Exporter padding: channel chunks may hold more value groups
        // than the keyed range (last-first+1); count the surplus.
        val animChunks = parsed.chunks.flatMap { listOf(it) + it.children }
            .filter { it.type == 0x200 }
        for (animChunk in animChunks) {
            for (child in animChunk.children) {
                if (child.type != 0x202) continue
                val r = child.payloadReader()
                if (r.remaining < 12) continue
                val first = r.u16le(); val last = r.u16le(); val vecLen = r.u16le()
                if (vecLen <= 0) continue
                val stored = (child.dataSize - 12) / (vecLen * 4)
                val keys = last - first + 1
                if (stored > keys) {
                    paddedChannels++
                    paddingSlots += (stored - keys).toLong()
                }
            }
        }
    }
    println("================ ANIMATION CENSUS (merged archive) ================")
    println("w3d files: $files; rejected by the stage-1 chunk parser: $parseBroken; animation decode failures: $decodeFailures")
    println("files with animation: plain ${filesPlain + filesBoth}, compressed ${filesCompressed + filesBoth}, both: $filesBoth")
    println("channels: plain $plainChannels, compressed $compChannels, bit (visibility) $visChannels, unsupported compressed-bit met: $unsupportedVis")
    println("channels by type: " + byType.entries.joinToString(", ") { (t, n) -> "$t -> $n" })
    println("total keys decoded: $totalKeys")
    println("quaternion keys norm-checked: $quatKeysChecked, violations (|norm-1| > 0.01): $quatNormViolations")
    println("plain channels with exporter padding: $paddedChannels, padding slots ignored: $paddingSlots")
}

// ---------------------------------------------------------------- radar van

private val STRIP_FRAMES = listOf(0, 13, 27, 40, 54, 67)

private fun radarVan(archive: BigArchive, library: TextureLibrary, outDir: File) {
    val entry = archive.entries.firstOrNull { it.name.lowercase().endsWith("uvradarvan.w3d") }
    if (entry == null) {
        println("UVRadarVan.W3D NOT FOUND in merged archive")
        return
    }
    val bytes = archive.extract(entry)!!
    val model = W3dGeometryExtractor.extract(entry.name, bytes)
    val anims = W3dAnimationExtractor.extract(entry.name, bytes)
    val anim = anims.single()
    println("================ ANIMATION PROOF: UVRadarVan ================")
    println("entry: ${entry.name} (${bytes.size} bytes), pivots: ${model.pivots.size}, meshes: ${model.meshes.size}")
    println(
        "animation '${anim.name}' (hierarchy '${anim.hierarchyName}'): ${anim.numFrames} frames @ ${anim.frameRate}, " +
            "${anim.channels.size} channels, ${anim.visChannels.size} bit channels"
    )
    for (ch in anim.channels) {
        val pivotName = model.pivots.getOrNull(ch.pivot)?.name ?: "?"
        println(
            "  channel pivot ${ch.pivot} '$pivotName' type ${ch.type}: ${ch.keyCount} keys, frames ${ch.firstFrame}..${ch.lastFrame}"
        )
    }
    val radarPivot = model.pivots.indexOfFirst { it.name.equals("RADAR", ignoreCase = true) }
    println("RADAR pivot index: $radarPivot")
    val dishChannel = anim.channels.single { it.pivot == radarPivot && it.type == 6 }

    // Meshes that move with the dish: linked to RADAR or a descendant.
    val dishPivots = model.pivots.indices.filter { idx ->
        var p = idx
        var hit = false
        while (p >= 0) {
            if (p == radarPivot) { hit = true; break }
            p = model.pivots[p].parent
        }
        hit
    }.toSet()
    println("dish pivots (RADAR + descendants): $dishPivots")

    // Exclusions, same rules as the slice-6/7 render probes.
    val fxExcluded = model.meshes.filter { mesh ->
        val pivotIdx = model.pivotOfMesh[mesh.fullName]
        val pivotName = pivotIdx?.let { model.pivots.getOrNull(it)?.name } ?: ""
        pivotName.contains("FX") || mesh.meshName.contains("FX")
    }.map { it.fullName }.toSet()
    val houseExcluded = model.meshes.filter { mesh ->
        HouseColor.excludesFromRender(mesh) { name -> library.resolve(name) != null } &&
            !HouseColor.isLoadBearing(model, mesh)
    }.map { it.fullName }.toSet()
    val excluded = fxExcluded + houseExcluded
    if (excluded.isNotEmpty()) println("meshes excluded from render: ${excluded.joinToString(", ")}")

    // One fixed camera for the whole strip, framed on the union of
    // all six posed placements so frames are directly comparable.
    var min = Vec3(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
    var max = Vec3(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
    val posedByFrame = STRIP_FRAMES.associateWith { f ->
        Animator.placedMeshesAt(model, anim, f.toFloat())
    }
    for ((_, placed) in posedByFrame) {
        for (pm in placed) {
            if (pm.geometry.fullName in excluded) continue
            val p = pm.positions
            for (i in p.indices step 3) {
                min = Vec3(minOf(min.x, p[i]), minOf(min.y, p[i + 1]), minOf(min.z, p[i + 2]))
                max = Vec3(maxOf(max.x, p[i]), maxOf(max.y, p[i + 1]), maxOf(max.z, p[i + 2]))
            }
        }
    }
    val center = Vec3((min.x + max.x) / 2, (min.y + max.y) / 2, (min.z + max.z) / 2)
    val dx = max.x - min.x; val dy = max.y - min.y; val dz = max.z - min.z
    val radius = max(1f, sqrt(dx * dx + dy * dy + dz * dz) / 2f)
    val camera = Camera.orbit(center, radius * 2.3f, azimuthDegrees = -38f, elevationDegrees = 30f)
    val light = Vec3(0.45f, -0.35f, 0.85f)
    println("framing bounds: dx=${"%.2f".format(dx)} dy=${"%.2f".format(dy)} dz=${"%.2f".format(dz)}")

    val scratch = FloatArray(4)
    val frameImages = mutableListOf<BufferedImage>()
    for (f in STRIP_FRAMES) {
        // Numeric proof: sampled dish delta + dish centroid.
        dishChannel.sample(f.toFloat(), loop = true, numFrames = anim.numFrames, out = scratch)
        val w = abs(scratch[3]).coerceIn(0f, 1f)
        val angleDeg = Math.toDegrees(2.0 * acos(w.toDouble()))
        val s = sin(Math.toRadians(angleDeg) / 2).toFloat()
        val axis = if (s > 0.01f) {
            "(${"%.3f".format(scratch[0] / s)}, ${"%.3f".format(scratch[1] / s)}, ${"%.3f".format(scratch[2] / s)})"
        } else "(degenerate)"
        val placed = posedByFrame.getValue(f)
        var cx = 0f; var cy = 0f; var cz = 0f; var n = 0
        for (pm in placed) {
            if (pm.pivotIndex !in dishPivots) continue
            val p = pm.positions
            for (i in p.indices step 3) { cx += p[i]; cy += p[i + 1]; cz += p[i + 2]; n++ }
        }
        val centroid = if (n > 0) "(${"%.2f".format(cx / n)}, ${"%.2f".format(cy / n)}, ${"%.2f".format(cz / n)}) over $n verts" else "none"
        println("frame $f: dish delta angle ${"%.2f".format(angleDeg)} deg about axis $axis; dish centroid $centroid")

        val tris = buildTriangles(model, placed, library, excluded)
        val renderer = SoftwareRenderer(512, 512)
        val fb = renderer.render(tris, camera, light)
        val img = BufferedImage(512, 512, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, 512, 512, fb, 0, 512)
        val outFile = File(outDir, "anim-radarvan-frame$f.png")
        ImageIO.write(img, "png", outFile)
        val covered = fb.count { it != SoftwareRenderer.DEFAULT_BACKGROUND }
        println("  render: ${outFile.name} (${outFile.length()} bytes, model covers ${"%.1f".format(100.0 * covered / (512 * 512))}% of frame, ${tris.size} tris)")
        frameImages += img
    }

    // Composite strip with per-frame labels.
    val strip = BufferedImage(512 * STRIP_FRAMES.size, 512, BufferedImage.TYPE_INT_ARGB)
    val g = strip.createGraphics()
    STRIP_FRAMES.forEachIndexed { i, f ->
        g.drawImage(frameImages[i], i * 512, 0, null)
        try {
            g.color = Color(0, 0, 0, 170)
            g.fillRect(i * 512 + 8, 8, 118, 30)
            g.color = Color.WHITE
            g.font = Font("SansSerif", Font.BOLD, 20)
            g.drawString("frame $f", i * 512 + 16, 30)
        } catch (e: Exception) {
            // Labels are cosmetic; the frames carry their numbers in filenames.
        }
    }
    g.dispose()
    val stripFile = File(outDir, "anim-radarvan-strip.png")
    ImageIO.write(strip, "png", stripFile)
    println("strip: ${stripFile.name} (${stripFile.length()} bytes)")
}

// ---------------------------------------------------------------- rendering

/** Deterministic flat fallback per mesh when a texture is missing (as slice 6). */
private fun flatColor(name: String): Int {
    var h = 0
    for (c in name) h = h * 31 + c.code
    val r = 90 + (h and 0x3F)
    val g = 85 + ((h shr 6) and 0x3F)
    val b = 70 + ((h shr 12) and 0x1F)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

private fun buildTriangles(
    model: W3dModel, placed: List<PlacedMesh>, library: TextureLibrary, exclude: Set<String>
): List<RenderTri> {
    val out = ArrayList<RenderTri>()
    for (pm in placed) {
        val mesh = pm.geometry
        if (mesh.fullName in exclude) continue
        val pos = pm.positions
        val nrm = pm.normals
        val uv = mesh.texcoords
        val meshTint = if (HouseColor.isHouseColorMesh(mesh)) HouseColor.DEFAULT_TINT else 0xFFFFFF
        val texCache = HashMap<Int, RenderTexture?>()
        fun texFor(t: Int): RenderTexture? {
            val idx = mesh.textureIndexForTriangle(t)
            if (idx < 0 || idx >= mesh.textureNames.size) return null
            return texCache.getOrPut(idx) { library.resolve(mesh.textureNames[idx]) }
        }
        for (t in 0 until mesh.triCount) {
            val i0 = mesh.triangles[t * 3]; val i1 = mesh.triangles[t * 3 + 1]; val i2 = mesh.triangles[t * 3 + 2]
            fun p(i: Int) = Vec3(pos[i * 3], pos[i * 3 + 1], pos[i * 3 + 2])
            fun n(i: Int): Vec3 {
                if (nrm != null) return Vec3(nrm[i * 3], nrm[i * 3 + 1], nrm[i * 3 + 2])
                return Vec3(0f, 0f, 1f)
            }
            val tex = texFor(t)
            val uvArr = if (uv != null) floatArrayOf(
                uv[i0 * 2], uv[i0 * 2 + 1], uv[i1 * 2], uv[i1 * 2 + 1], uv[i2 * 2], uv[i2 * 2 + 1]
            ) else null
            out += RenderTri(p(i0), p(i1), p(i2), n(i0), n(i1), n(i2), uvArr, tex, flatColor(mesh.fullName), meshTint)
        }
    }
    return out
}
