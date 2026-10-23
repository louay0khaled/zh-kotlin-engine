package probe

import zhe.big.BigArchive
import zhe.map.ZhMap
import zhe.render3d.Camera
import zhe.render3d.SceneBuilder
import zhe.render3d.SoftwareRenderer
import zhe.render3d.TemplateModels
import zhe.render3d.TerrainBaker
import zhe.render3d.TerrainHeightfield
import zhe.render3d.TerrainTextureSet
import zhe.render3d.TextureLibrary
import zhe.w3d.Vec3
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Stage 4 slice 7 proof: build Tournament Tundra's 3D scene — heightfield
 * terrain mesh textured from a stage-2-faithful baked atlas, plus every
 * map object whose INI template chain resolves to a W3D model that
 * extracts from W3DZH.big — and software-render it from Generals-like
 * oblique cameras. The placement census covers EVERY object: skips are
 * itemized by cause, never lumped.
 *
 * Args: <MapsZH.big> <INIZH.big> <extractDir> <W3DZH.big>
 *       <TexturesZH.big> <TerrainZH.big> <Terrain.big> <outDir>
 */
fun main(args: Array<String>) {
    val mapsPath = args[0]
    val inizhPath = args[1]
    val extractDir = File(args[2])
    val w3dPath = args[3]
    val texPaths = args.slice(4..6)
    val outDir = File(args[7]).apply { mkdirs() }

    fun timed(label: String): Long {
        println("... $label")
        return System.nanoTime()
    }
    fun done(label: String, t0: Long) {
        println("    [$label: ${"%.1f".format((System.nanoTime() - t0) / 1e9)} s]")
    }

    var t = timed("parsing archives + map")
    val mapsArc = BigArchive.parse(File(mapsPath).readBytes())
    val inizh = BigArchive.parse(File(inizhPath).readBytes())
    val texArcs = texPaths.map { BigArchive.parse(File(it).readBytes()) }
    val w3dArc = BigArchive.parse(File(w3dPath).readBytes())
    val entry = mapsArc.entries.first {
        it.name.substringAfterLast('\\').substringAfterLast('/')
            .equals("Tournament Tundra.map", ignoreCase = true)
    }
    val map = ZhMap.parse(mapsArc.extract(entry))
    val hm = map.heightMap!!
    val bt = map.blendTile!!
    done("parse", t)
    println("MAP: Tournament Tundra ${hm.width}x${hm.height} border=${hm.borderSize} " +
        "heights ${hm.minSample}..${hm.maxSample} objects=${map.objects.size} waypoints=${map.waypoints.size}")
    println("WORLDINFO: " + map.worldProperties.joinToString(", ") { "${it.key}=${it.value}" } +
        "  (no water level field — terrain only, nothing invented)")

    // ---- terrain ----
    t = timed("baking terrain atlas (stage-2 rules, albedo only)")
    val heightfield = TerrainHeightfield.fromHeightMap(hm)
    val texSet = TerrainTextureSet(texArcs, inizh)
    val bake = TerrainBaker.bake(bt, texSet, pixelsPerCell = 4)
    done("bake", t)
    val totalCells = bt.width * bt.height
    println("ATLAS: ${bake.atlas.width}x${bake.atlas.height} (4 px/cell); texel cells ${bake.texelCells}/$totalCells " +
        "(${pct(bake.texelCells, totalCells)}%), palette fallback cells ${bake.paletteCells}; " +
        "blend mixes=${bake.blendMixes}, extra-blend mixes=${bake.extraBlendMixes}; " +
        "cliff record cells=${bake.cliffRecordCells} (texel-resolved ${bake.cliffTexelCells}); overflow cells=${bake.overflowCells}")
    println("TERRAIN CLASSES on this map:")
    for (cls in bt.textureClasses) {
        val file = texSet.textureFileOf(cls.name)
        val resolved = file?.lowercase()?.let { texSet.resolvedFrom[it] }
        println("  ${cls.name}: file=$file -> ${resolved ?: "UNRESOLVED"}")
    }

    t = timed("building terrain mesh")
    val terrainTris = heightfield.buildTriangles(bake.atlas)
    done("terrain mesh", t)
    println("TERRAIN MESH: vertices(lattice)=${heightfield.vertexCount}, triangles=${terrainTris.size} " +
        "(height scale ${heightfield.heightScale} sample=world unit — the sim's documented convention, not retail-pinned)")

    // ---- placement ----
    t = timed("resolving templates + placing objects")
    val models = TemplateModels.load(extractDir)
    val libraries = texArcs.map { TextureLibrary(it) }
    val scene = SceneBuilder.build(map, heightfield, terrainTris, models, w3dArc, libraries)
    done("placement", t)
    val nonWaypoint = map.objects.count { !it.isWaypoint }
    println("PLACEMENT CENSUS: objects=$nonWaypoint (waypoints excluded: ${scene.waypointCount}), placed=${scene.placed.size}")
    for (p in scene.placed) {
        val d = p.data
        val dx = d.boundsMax.x - d.boundsMin.x
        val dy = d.boundsMax.y - d.boundsMin.y
        val dz = d.boundsMax.z - d.boundsMin.z
        println("  PLACED ${p.templateName} -> ${p.modelName} (${p.via})")
        println("    at full-grid world (${fmt(p.worldPos.x)}, ${fmt(p.worldPos.y)}, ${fmt(p.worldPos.z)}) " +
            "angle=${"%.1f".format(Math.toDegrees(p.angleRad.toDouble()))} deg; meshes ${d.completeMeshCount}/${d.meshCount} complete" +
            (if (d.excludedFxMeshes.isNotEmpty()) ", FX excluded: ${d.excludedFxMeshes.joinToString(",")}" else "") +
            (if (d.houseColorExcludedMeshes.isNotEmpty()) ", house-color excluded (texture unresolved): ${d.houseColorExcludedMeshes.joinToString(",")}" else "") +
            (if (d.houseColorLoadBearingMeshes.isNotEmpty()) ", house-color kept FLAT (load-bearing): ${d.houseColorLoadBearingMeshes.joinToString(",")}" else "") +
            "; tris=${d.trisModelSpace.size} (textured ${d.texturedTris}, flat ${d.flatTris}); " +
            "model size ${fmt(dx)} x ${fmt(dy)} x ${fmt(dz)} world units")
        println("    textures: referenced ${d.referencedTextures.size}, resolved ${d.resolvedTextures.size}" +
            (if (d.missingTextures.isNotEmpty()) ", MISSING: ${d.missingTextures.joinToString(", ")}" else ""))
    }
    for ((cause, count) in scene.skipCauses.entries.sortedByDescending { it.value }) {
        println("  SKIP x$count — $cause")
        for (detail in scene.skipDetails[cause] ?: emptyList()) println("      $detail")
    }

    // ---- cameras ----
    val light = Vec3(0.45f, -0.35f, 0.85f)
    val hero = scene.placed.firstOrNull()
    val views = mutableListOf<Triple<String, Camera, String>>()
    if (hero != null) {
        val d = hero.data
        val dx = d.boundsMax.x - d.boundsMin.x
        val dy = d.boundsMax.y - d.boundsMin.y
        val dz = d.boundsMax.z - d.boundsMin.z
        val radius = max(10f, sqrt(dx * dx + dy * dy + dz * dz) / 2f)
        val center = Vec3(hero.worldPos.x, hero.worldPos.y, hero.worldPos.z + dz * 0.35f)
        val dist = (radius * 3.4f).coerceIn(240f, 700f)
        views += Triple(
            "close",
            Camera.orbit(center, dist, azimuthDegrees = -90f, elevationDegrees = 36f, fovYDegrees = 40f),
            "hero shot: camera due south of ${hero.templateName}, elevation 36 deg, distance ${fmt(dist)} " +
                "(Generals' classic from-the-south oblique)"
        )
    }
    val p1 = map.waypoints.firstOrNull {
        ((it.property("waypointName") as? String) ?: "").contains("Player_1_Start")
    }
    if (p1 != null && hero != null) {
        val p1Full = Vec3(
            p1.x + hm.borderSize * TerrainHeightfield.CELL_WORLD,
            p1.y + hm.borderSize * TerrainHeightfield.CELL_WORLD, 0f
        )
        val mid = Vec3(
            (p1Full.x + hero.worldPos.x) / 2f,
            (p1Full.y + hero.worldPos.y) / 2f, 0f
        )
        val midZ = heightfield.heightAtWorld(mid.x, mid.y)
        val target = Vec3(mid.x, mid.y, midZ + 20f)
        views += Triple(
            "wide",
            Camera.orbit(target, 1650f, azimuthDegrees = -90f, elevationDegrees = 44f, fovYDegrees = 40f),
            "wide shot: from the south at elevation 44 deg, distance 1650, aimed midway between " +
                "Player_1_Start and the placed ${hero.templateName}"
        )
    }

    for ((name, camera, desc) in views) {
        t = timed("rendering $name (1280x960, ${scene.triangles.size} tris)")
        val renderer = SoftwareRenderer(1280, 960)
        val fb = renderer.render(scene.triangles, camera, light)
        done("render $name", t)
        val img = BufferedImage(1280, 960, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, 1280, 960, fb, 0, 1280)
        val outFile = File(outDir, "scene3d-tundra-$name.png")
        ImageIO.write(img, "png", outFile)
        val covered = fb.count { it != SoftwareRenderer.DEFAULT_BACKGROUND }
        println("RENDER $name: ${outFile.name} (${outFile.length()} bytes, scene covers ${pct(covered, 1280 * 960)}% of frame)")
        println("  $desc")
    }
}

private fun fmt(v: Float): String = "%.1f".format(v)
private fun pct(n: Int, d: Int): String = if (d == 0) "0.0" else "%.1f".format(100.0 * n / d)
