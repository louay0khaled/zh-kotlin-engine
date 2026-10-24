package probe

import zhe.big.StreamedBigArchive
import zhe.map.ZhMap
import zhe.render3d.SceneBuilder
import zhe.render3d.SceneCache
import zhe.render3d.TemplateModels
import zhe.render3d.TerrainBaker
import zhe.render3d.TerrainHeightfield
import zhe.render3d.TerrainTextureSet
import zhe.render3d.TextureLibrary
import java.io.File

/**
 * Slice 18 proof for the PER-MAP scene cache: the same static-scene
 * pipeline the Android loader runs (terrain bake with the slice-15
 * guttered atlas + SceneBuilder placement), for a map that is NOT
 * Tournament Tundra, saved under [SceneCache.fileNameForMap] and
 * reloaded — the reload must be faster and byte-identical in counts
 * and content hash, and a wrong fingerprint must still reject.
 *
 * Args: <MapsZH.big> <INIZH.big> <extractDir> <W3DZH.big> <W3D.big>
 *       <TexturesZH.big> <Textures.big> <TerrainZH.big> <Terrain.big>
 *       <map entry basename> <cacheDir>
 */
fun main(args: Array<String>) {
    require(args.size == 11) {
        "usage: SceneCacheMapProbe <maps> <inizh> <extractDir> <w3dzh> <w3d> <textureszh> <textures> <terrainzh> <terrain> <mapName> <cacheDir>"
    }
    val mapsArc = StreamedBigArchive(File(args[0]))
    val inizh = StreamedBigArchive(File(args[1]))
    val extractDir = File(args[2])
    val w3dZh = StreamedBigArchive(File(args[3]))
    val w3d = StreamedBigArchive(File(args[4]))
    val texZh = StreamedBigArchive(File(args[5]))
    val tex = StreamedBigArchive(File(args[6]))
    val terrainZh = StreamedBigArchive(File(args[7]))
    val terrain = StreamedBigArchive(File(args[8]))
    val mapName = args[9]
    val cacheDir = File(args[10])

    var failures = 0
    fun verdict(label: String, ok: Boolean, detail: String) {
        println("VERDICT $label: ${if (ok) "OK" else "FAIL"} ($detail)")
        if (!ok) failures++
    }
    fun secs(t0: Long) = (System.nanoTime() - t0) / 1e9

    // The fingerprint exactly as the Android loader computes it, over
    // the same canonical archive names.
    val fingerprint = SceneCache.sourceFingerprint(
        listOf(
            "MapsZH.big" to mapsArc, "INIZH.big" to inizh,
            "W3DZH.big" to w3dZh, "W3D.big" to w3d,
            "TexturesZH.big" to texZh, "Textures.big" to tex,
            "TerrainZH.big" to terrainZh, "Terrain.big" to terrain
        )
    )
    val cacheFile = File(cacheDir, SceneCache.fileNameForMap(mapName))
    println("MAP: $mapName -> cache file ${cacheFile.name}")

    val buildT0 = System.nanoTime()
    var t = System.nanoTime()
    val entry = mapsArc.entries.first {
        it.name.substringAfterLast('\\').substringAfterLast('/')
            .equals(mapName, ignoreCase = true)
    }
    val map = ZhMap.parse(mapsArc.extract(entry))
    val hm = map.heightMap!!
    println("parse map: ${"%.2f".format(secs(t))}s")

    t = System.nanoTime()
    val heightfield = TerrainHeightfield.fromHeightMap(hm)
    val texSet = TerrainTextureSet(listOf(texZh, terrainZh, terrain), inizh)
    val bake = TerrainBaker.bake(map.blendTile!!, texSet, pixelsPerCell = 4, gutter = 1)
    println("bake terrain: ${"%.2f".format(secs(t))}s (atlas ${bake.atlas.width}x${bake.atlas.height})")

    t = System.nanoTime()
    val terrainTris = heightfield.buildTriangles(bake.atlas, bake.pixelsPerCell, bake.gutter)
    println("terrain mesh: ${"%.2f".format(secs(t))}s (${terrainTris.size} tris)")

    t = System.nanoTime()
    val models = TemplateModels.load(extractDir)
    val libraries = listOf(TextureLibrary(texZh), TextureLibrary(tex))
    val scene = SceneBuilder.build(map, heightfield, terrainTris, models, listOf(w3dZh, w3d), libraries)
    println("build scene: ${"%.2f".format(secs(t))}s (${scene.triangles.size} tris, ${scene.placed.size} placed)")
    val buildSecs = secs(buildT0)
    println("BEFORE (full static build): ${"%.2f".format(buildSecs)}s")

    val built = SceneCache.Data(scene.triangles, scene.terrainTriangleCount, scene.placed.size)
    val builtHash = SceneCache.contentHash(built)

    t = System.nanoTime()
    cacheDir.mkdirs()
    SceneCache.save(cacheFile, fingerprint, built)
    println("WRITE cache: ${"%.2f".format(secs(t))}s -> ${cacheFile.length()} bytes")

    t = System.nanoTime()
    val loaded = SceneCache.load(cacheFile, fingerprint)
    val loadSecs = secs(t)
    println("AFTER (cache load): ${"%.2f".format(loadSecs)}s")
    verdict("cache load non-null", loaded != null, "fingerprint match")
    if (loaded != null) {
        verdict("loaded totalTriangles", loaded.triangles.size == scene.triangles.size, "${loaded.triangles.size}")
        verdict("loaded terrainTriangles", loaded.terrainTriangleCount == scene.terrainTriangleCount, "${loaded.terrainTriangleCount}")
        verdict("loaded placed", loaded.placedCount == scene.placed.size, "${loaded.placedCount}")
        verdict("loaded content hash", SceneCache.contentHash(loaded) == builtHash, "round trip identical")
    }
    verdict("cache load faster than build", loadSecs < buildSecs, "${"%.2f".format(loadSecs)}s vs ${"%.2f".format(buildSecs)}s")
    verdict("wrong fingerprint rejected", SceneCache.load(cacheFile, "deadbeef") == null, "null as required")

    if (failures > 0) {
        println("SCENE CACHE MAP PROBE: $failures verdict(s) FAILED")
        kotlin.system.exitProcess(1)
    }
    println("SCENE CACHE MAP PROBE: ALL VERDICTS OK")
}
