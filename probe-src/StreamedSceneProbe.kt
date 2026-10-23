package probe

import zhe.big.StreamedBigArchive
import zhe.map.ZhMap
import zhe.render3d.SceneBuilder
import zhe.render3d.TemplateModels
import zhe.render3d.TerrainBaker
import zhe.render3d.TerrainHeightfield
import zhe.render3d.TerrainTextureSet
import zhe.render3d.TextureLibrary
import java.io.File

/**
 * Slice 11 proof: build Tournament Tundra's full 3D scene exactly as
 * slice 7 did — but with EVERY archive opened through
 * [StreamedBigArchive], so no archive's bytes are ever held in the heap.
 * Run under a hard -Xmx192m ceiling (the in-memory build needs the
 * archives' ~1.1 GB of bytes plus the scene on top of that).
 *
 * The census must reproduce the slice-7 layered reference numbers
 * (out/layered-scene-log.txt): 777 of 1000 non-waypoint objects placed,
 * 334,562 terrain triangles, 364,714 scene triangles total, atlas at
 * 100.0% real texels. Any divergence is printed as a verdict FAIL line
 * with both numbers, never silently.
 *
 * Args: <MapsZH.big> <INIZH.big> <extractDir>
 *       <W3DZH.big> <W3D.big> <TexturesZH.big> <Textures.big>
 *       <TerrainZH.big> <Terrain.big>
 */
private const val REF_PLACED = 777
private const val REF_OBJECTS = 1000
private const val REF_TERRAIN_TRIS = 334562
private const val REF_TOTAL_TRIS = 364714
private const val REF_TEXEL_CELLS = 168100

fun main(args: Array<String>) {
    require(args.size == 9) { "usage: StreamedSceneProbe <maps> <inizh> <extractDir> <w3dzh> <w3d> <textureszh> <textures> <terrainzh> <terrain>" }
    val mapsPath = args[0]
    val inizhPath = args[1]
    val extractDir = File(args[2])
    val w3dZhPath = args[3]
    val w3dPath = args[4]
    val texZhPath = args[5]
    val texPath = args[6]
    val terrainZhPath = args[7]
    val terrainPath = args[8]

    fun timed(label: String): Long {
        println("... $label")
        return System.nanoTime()
    }
    fun done(label: String, t0: Long) {
        println("    [$label: ${"%.1f".format((System.nanoTime() - t0) / 1e9)} s]")
    }
    fun usedMb(): Long {
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / 1_048_576
    }

    var t = timed("opening streamed archives + parsing map")
    val mapsArc = StreamedBigArchive(File(mapsPath))
    val inizh = StreamedBigArchive(File(inizhPath))
    val entry = mapsArc.entries.first {
        it.name.substringAfterLast('\\').substringAfterLast('/')
            .equals("Tournament Tundra.map", ignoreCase = true)
    }
    val map = ZhMap.parse(mapsArc.extract(entry))
    val hm = map.heightMap!!
    val bt = map.blendTile!!
    done("open+map", t)
    println("MAP: Tournament Tundra ${hm.width}x${hm.height} border=${hm.borderSize} " +
        "heights ${hm.minSample}..${hm.maxSample} objects=${map.objects.size} waypoints=${map.waypoints.size}")
    println("MEM after map parse: ${usedMb()} MB (max ${Runtime.getRuntime().maxMemory() / 1_048_576} MB)")

    t = timed("baking terrain atlas (streamed terrain archives)")
    val heightfield = TerrainHeightfield.fromHeightMap(hm)
    val texSet = TerrainTextureSet(
        listOf(
            StreamedBigArchive(File(texZhPath)),
            StreamedBigArchive(File(terrainZhPath)),
            StreamedBigArchive(File(terrainPath))
        ),
        inizh
    )
    val bake = TerrainBaker.bake(bt, texSet, pixelsPerCell = 4)
    done("bake", t)
    val totalCells = bt.width * bt.height
    println("ATLAS: ${bake.atlas.width}x${bake.atlas.height} (4 px/cell); texel cells ${bake.texelCells}/$totalCells " +
        "(${pct(bake.texelCells, totalCells)}%), palette fallback cells ${bake.paletteCells}; " +
        "blend mixes=${bake.blendMixes}, extra-blend mixes=${bake.extraBlendMixes}; " +
        "cliff record cells=${bake.cliffRecordCells} (texel-resolved ${bake.cliffTexelCells}); overflow cells=${bake.overflowCells}")
    println("MEM after bake: ${usedMb()} MB")

    t = timed("building terrain mesh")
    val terrainTris = heightfield.buildTriangles(bake.atlas)
    done("terrain mesh", t)
    println("TERRAIN MESH: vertices(lattice)=${heightfield.vertexCount}, triangles=${terrainTris.size}")
    println("MEM after terrain mesh: ${usedMb()} MB")

    t = timed("resolving templates + placing objects (streamed W3D + textures)")
    val models = TemplateModels.load(extractDir)
    val libraries = listOf(
        TextureLibrary(StreamedBigArchive(File(texZhPath))),
        TextureLibrary(StreamedBigArchive(File(texPath)))
    )
    val w3dArchives = listOf(
        StreamedBigArchive(File(w3dZhPath)),
        StreamedBigArchive(File(w3dPath))
    )
    val scene = SceneBuilder.build(map, heightfield, terrainTris, models, w3dArchives, libraries)
    done("placement", t)
    val nonWaypoint = map.objects.count { !it.isWaypoint }
    println("PLACEMENT CENSUS: objects=$nonWaypoint (waypoints excluded: ${scene.waypointCount}), placed=${scene.placed.size}")
    for ((cause, count) in scene.skipCauses.entries.sortedByDescending { it.value }) {
        println("  SKIP x$count — $cause")
    }
    println("SCENE: total triangles=${scene.triangles.size} (terrain ${scene.terrainTriangleCount}, " +
        "objects ${scene.triangles.size - scene.terrainTriangleCount})")
    System.gc()
    println("MEM after scene build (post-GC live set): ${usedMb()} MB")

    var failures = 0
    fun verdict(label: String, expected: Int, actual: Int) {
        if (expected == actual) {
            println("VERDICT $label: OK ($actual)")
        } else {
            failures++
            println("VERDICT $label: FAIL (expected $expected, got $actual)")
        }
    }
    verdict("objects", REF_OBJECTS, nonWaypoint)
    verdict("placed", REF_PLACED, scene.placed.size)
    verdict("terrainTriangles", REF_TERRAIN_TRIS, scene.terrainTriangleCount)
    verdict("totalTriangles", REF_TOTAL_TRIS, scene.triangles.size)
    verdict("texelCells", REF_TEXEL_CELLS, bake.texelCells)
    if (failures > 0) {
        println("STREAMED SCENE: $failures verdict(s) FAILED")
        kotlin.system.exitProcess(1)
    }
    println("STREAMED SCENE: ALL VERDICTS OK under -Xmx${Runtime.getRuntime().maxMemory() / 1_048_576}m")
}

private fun pct(n: Int, d: Int): String = if (d == 0) "0.0" else "%.1f".format(100.0 * n / d)
