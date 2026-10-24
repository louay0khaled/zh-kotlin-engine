package probe

import zhe.big.BigArchive
import zhe.map.ZhMap
import zhe.render3d.Camera
import zhe.render3d.RenderTexture
import zhe.render3d.RenderTri
import zhe.render3d.SoftwareRenderer
import zhe.render3d.TerrainBaker
import zhe.render3d.TerrainHeightfield
import zhe.render3d.TerrainTextureSet
import zhe.render3d.TextureLibrary
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dModel
import zhe.render3d.buildModelRenderData
import zhe.render3d.transformTris
import zhe.render3d.Mat4
import zhe.w3d.Vec3
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Slice 15 visual proof harness: renders the three defect scenes from
 * the owner's device screenshots on REAL data with the software
 * renderer — the Chinook (rotor discs), a snow-pine cluster (canopy
 * cards), the USA dozer (headlight cones) — plus a steep-slope terrain
 * crop from Tournament Tundra with seam/gradient metrics. Run it once
 * against the pre-fix jar (tag "before") and once after (tag "after");
 * the PNGs land in out/ as alpha-<tag>-*.png and the metrics on stdout.
 *
 * Args: <tag> <outDir> [terrainMode]
 * terrainMode: legacy (default for "before") | gutter | steep |
 * gutter+steep — selects the bake variant for the slope scene; the
 * output file is alpha-<tag>-slope[-<mode>].png.
 */
object AlphaFixProof {

    private val light = Vec3(0.45f, -0.35f, 0.85f)
    private const val W = 760
    private const val H = 570

    @JvmStatic
    fun main(args: Array<String>) {
        val tag = args[0]
        val outDir = File(args[1]).apply { mkdirs() }
        val home = "/home/hatch"
        val w3dArc = BigArchive.parse(File("out/merged/w3d-layered.big").readBytes())
        val texArc = BigArchive.parse(File("out/merged/tex-layered.big").readBytes())
        val libraries = listOf(TextureLibrary(texArc))

        val terrainMode = args.getOrNull(2) ?: "legacy"
        textureEvidence(texArc)
        modelScene(w3dArc, libraries, "Art\\W3D\\AVChinook.W3D", "chinook", tag, outDir, azimuth = -35f, elevation = 24f)
        propsOnly(w3dArc, libraries, tag, outDir)
        pineCluster(w3dArc, libraries, tag, outDir)
        modelScene(w3dArc, libraries, "Art\\W3D\\avconstdoz.W3D", "dozer", tag, outDir, azimuth = -125f, elevation = 26f)
        terrainSlope(tag, outDir, home, terrainMode)
    }

    // ---------------- texture evidence ----------------

    private fun textureEvidence(texArc: BigArchive) {
        val lib = TextureLibrary(texArc)
        val tex = lib.resolve("AVComanche_p.tga") ?: lib.resolve("AVComanche_p.dds")
        if (tex == null) {
            println("TEXTURE AVComanche_p: UNRESOLVED")
            return
        }
        var n0 = 0; var nPartial = 0; var nFull = 0
        var rSum = 0L; var gSum = 0L; var bSum = 0L
        var rB = 0L; var gB = 0L; var bB = 0L; var nBlade = 0
        for (px in tex.argb) {
            val a = (px ushr 24) and 0xFF
            val r = (px shr 16) and 0xFF; val g = (px shr 8) and 0xFF; val b = px and 0xFF
            when {
                a == 0 -> { n0++; rSum += r; gSum += g; bSum += b }
                a == 255 -> { nFull++; nBlade++; rB += r; gB += g; bB += b }
                else -> nPartial++
            }
        }
        val total = tex.argb.size
        println("TEXTURE AVComanche_p (${tex.width}x${tex.height}): alpha0=${pct(n0, total)}% partial=${pct(nPartial, total)}% full=${pct(nFull, total)}%")
        if (n0 > 0) println("  mean RGB where alpha==0: (${rSum / n0}, ${gSum / n0}, ${bSum / n0})  <- what an opaque draw paints across the empty disc")
        if (nBlade > 0) println("  mean RGB where alpha==255: (${rB / nBlade}, ${gB / nBlade}, ${bB / nBlade})")
    }

    // ---------------- model scenes ----------------

    private fun loadModel(w3dArc: BigArchive, entry: String): W3dModel {
        val bytes = w3dArc.extract(entry) ?: error("entry not found: $entry")
        return W3dGeometryExtractor.extract(entry, bytes)
    }

    private fun groundPlane(half: Float, z: Float, color: Int): List<RenderTri> {
        val n = Vec3(0f, 0f, 1f)
        val a = Vec3(-half, -half, z); val b = Vec3(half, -half, z)
        val c = Vec3(half, half, z); val d = Vec3(-half, half, z)
        return listOf(
            RenderTri(a, b, c, n, n, n, null, null, color),
            RenderTri(a, c, d, n, n, n, null, null, color)
        )
    }

    private fun renderToFile(
        tris: List<RenderTri>, camera: Camera, outDir: File, name: String
    ): IntArray {
        val renderer = SoftwareRenderer(W, H)
        val fb = renderer.render(tris, camera, light)
        val img = BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, W, H, fb, 0, W)
        ImageIO.write(img, "png", File(outDir, name))
        return fb
    }

    private fun modelScene(
        w3dArc: BigArchive, libraries: List<TextureLibrary>, entry: String,
        slug: String, tag: String, outDir: File, azimuth: Float, elevation: Float
    ) {
        val model = loadModel(w3dArc, entry)
        val data = buildModelRenderData(model, libraries, null)
        val (min, max) = model.placedBounds()
        val center = Vec3((min.x + max.x) / 2, (min.y + max.y) / 2, (min.z + max.z) / 2)
        val dx = max.x - min.x; val dy = max.y - min.y; val dz = max.z - min.z
        val radius = maxOf(1f, sqrt(dx * dx + dy * dy + dz * dz) / 2f)
        val ground = groundPlane(radius * 2.2f, min.z - 0.01f, 0xFFC9D2DC.toInt())
        val camera = Camera.orbit(center, radius * 2.7f, azimuth, elevation, 40f)
        val fb = renderToFile(ground + data.trisModelSpace, camera, outDir, "alpha-$tag-$slug.png")
        val covered = fb.count { it != SoftwareRenderer.DEFAULT_BACKGROUND }
        println("SCENE $slug: ${data.trisModelSpace.size} tris (textured=${data.texturedTris} flat=${data.flatTris}), frame coverage ${pct(covered, W * H)}%")
    }

    /** Rotor meshes alone over a bright backdrop — the black-disc metric lives here. */
    private fun propsOnly(
        w3dArc: BigArchive, libraries: List<TextureLibrary>, tag: String, outDir: File
    ) {
        val model = loadModel(w3dArc, "Art\\W3D\\AVChinook.W3D")
        val propsMeshes = model.meshes.filter { it.meshName.contains("PROPS") }
        val filtered = W3dModel(
            model.sourceName, propsMeshes, model.pivots, model.hierarchyName,
            model.pivotOfMesh, model.skinMeshes, model.hasHlod, model.hasHModel,
            model.animationChunks, model.compressedAnimationChunks, model.morphAnimationChunks,
            model.animationChannels
        )
        val data = buildModelRenderData(filtered, libraries, null)
        val (min, max) = filtered.placedBounds()
        val center = Vec3((min.x + max.x) / 2, (min.y + max.y) / 2, (min.z + max.z) / 2)
        val dx = max.x - min.x; val dy = max.y - min.y; val dz = max.z - min.z
        val radius = maxOf(1f, sqrt(dx * dx + dy * dy + dz * dz) / 2f)
        // Bright backdrop so "painted darkness" is measurable against it.
        val ground = groundPlane(radius * 2.4f, min.z - 0.01f, 0xFFF2F4F6.toInt())
        val camera = Camera.orbit(center, radius * 2.6f, -35f, 30f, 40f)
        val fb = renderToFile(ground + data.trisModelSpace, camera, outDir, "alpha-$tag-chinook-props.png")
        var dark = 0; var painted = 0
        for (px in fb) {
            if (px == SoftwareRenderer.DEFAULT_BACKGROUND) continue
            painted++
            val r = (px shr 16) and 0xFF; val g = (px shr 8) and 0xFF; val b = px and 0xFF
            if (r < 45 && g < 45 && b < 45) dark++
        }
        println("PROPS-ONLY: painted=${painted}px, near-black(r,g,b<45)=${dark}px (${pct(dark, maxOf(1, painted))}% of painted)")
    }

    private fun pineCluster(
        w3dArc: BigArchive, libraries: List<TextureLibrary>, tag: String, outDir: File
    ) {
        val model = loadModel(w3dArc, "Art\\W3D\\PTPine02_s.W3D")
        val data = buildModelRenderData(model, libraries, null)
        val (min, max) = model.placedBounds()
        val height = max.z - min.z
        val tris = mutableListOf<RenderTri>()
        tris += groundPlane(60f, min.z - 0.01f, 0xFFD8DEE6.toInt())
        for ((i, ox) in listOf(-16f, 0f, 16f).withIndex()) {
            val m = Mat4.translation(Vec3(ox, (i - 1) * 5f, -min.z)) *
                Mat4.rotationZ(i * 1.1f)
            tris += transformTris(data.trisModelSpace, m)
        }
        val center = Vec3(0f, 0f, height * 0.45f)
        val camera = Camera.orbit(center, height * 2.6f, -40f, 18f, 40f)
        val fb = renderToFile(tris, camera, outDir, "alpha-$tag-pines.png")
        val covered = fb.count { it != SoftwareRenderer.DEFAULT_BACKGROUND }
        println("PINES: ${data.trisModelSpace.size} tris/tree (textured=${data.texturedTris}), frame coverage ${pct(covered, W * H)}%")
    }

    // ---------------- terrain slope ----------------

    private fun terrainSlope(tag: String, outDir: File, home: String, mode: String) {
        val mapsArc = BigArchive.parse(File("$home/workspace/user/files/MapsZH_2_7444.big").readBytes())
        val inizh = BigArchive.parse(File("$home/workspace/user/files/INIZH_0_awf8.big").readBytes())
        val entry = mapsArc.entries.firstOrNull {
            it.name.replace('/', '\\').substringAfterLast('\\').equals("Tournament Tundra.map", ignoreCase = true)
        } ?: error("Tundra map not found")
        val map = ZhMap.parse(mapsArc.extract(entry))
        val hf = TerrainHeightfield.fromHeightMap(map.heightMap!!)
        val texArcs = listOf("data/TerrainZH.big", "data/Terrain.big", "data/TexturesZH.big")
            .map { BigArchive.parse(File(it).readBytes()) }
        val texSet = TerrainTextureSet(texArcs, inizh)
        // Modes: legacy (no gutter) | gutter. (A third mode — steep-
        // slope dominant-axis reprojection — was tried and rejected
        // on this proof's evidence; see the README slice-15 section.)
        val bake = when (mode) {
            "gutter" -> TerrainBaker.bake(map.blendTile!!, texSet, pixelsPerCell = 4, gutter = 1)
            else -> TerrainBaker.bake(map.blendTile!!, texSet, pixelsPerCell = 4)
        }
        val tris = hf.buildTriangles(bake.atlas, bake.pixelsPerCell, bake.gutter)
        println("TERRAIN MODE=$mode: gutter=${bake.gutter}")

        // Steepest cell in the lattice (max height gradient).
        var bestX = 0; var bestY = 0; var bestSlope = -1f
        for (y in 1 until hf.height - 1) {
            for (x in 1 until hf.width - 1) {
                val dzdx = abs(hf.vertexHeight(x + 1, y) - hf.vertexHeight(x - 1, y)) / 20f
                val dzdy = abs(hf.vertexHeight(x, y + 1) - hf.vertexHeight(x, y - 1)) / 20f
                val s = dzdx + dzdy
                if (s > bestSlope) { bestSlope = s; bestX = x; bestY = y }
            }
        }
        val cx = (bestX + 0.5f) * TerrainHeightfield.CELL_WORLD
        val cy = (bestY + 0.5f) * TerrainHeightfield.CELL_WORLD
        val cz = hf.heightAtWorld(cx, cy)
        println("TERRAIN: steepest cell ($bestX,$bestY) slope=${"%.2f".format(bestSlope)} world=($cx,$cy,$cz), atlas ${bake.atlas.width}x${bake.atlas.height}, texelCells=${bake.texelCells} paletteCells=${bake.paletteCells}")

        // Grazing view at the slope (stretch + seams show at low elevation).
        val target = Vec3(cx, cy, cz)
        val camera = Camera.orbit(target, 120f, -90f, 26f, 40f)
        val renderer = SoftwareRenderer(W, H)
        val fb = renderer.render(tris, camera, light)
        val img = BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, W, H, fb, 0, W)
        val suffix = if (mode == "legacy") "" else "-$mode"
        ImageIO.write(img, "png", File(outDir, "alpha-$tag-slope$suffix.png"))

        // Metrics: luma gradient energy over the terrain-covered area,
        // and overall coverage.
        var covered = 0; var gradSum = 0.0; var gradN = 0
        fun luma(px: Int): Int = ((px shr 16) and 0xFF) * 3 + ((px shr 8) and 0xFF) * 5 + (px and 0xFF) * 2
        for (y in 0 until H) {
            for (x in 0 until W) {
                val px = fb[y * W + x]
                if (px == SoftwareRenderer.DEFAULT_BACKGROUND) continue
                covered++
                if (x + 1 < W && fb[y * W + x + 1] != SoftwareRenderer.DEFAULT_BACKGROUND) {
                    gradSum += abs(luma(px) - luma(fb[y * W + x + 1])); gradN++
                }
                if (y + 1 < H && fb[(y + 1) * W + x] != SoftwareRenderer.DEFAULT_BACKGROUND) {
                    gradSum += abs(luma(px) - luma(fb[(y + 1) * W + x])); gradN++
                }
            }
        }
        println("SLOPE RENDER: coverage ${pct(covered, W * H)}%, mean|luma grad|=${"%.2f".format(if (gradN > 0) gradSum / gradN else 0.0)} over $gradN edges")
    }

    private fun pct(n: Int, d: Int): String = if (d == 0) "0.0" else "%.1f".format(100.0 * n / d)
}

fun main(args: Array<String>) = AlphaFixProof.main(args)
