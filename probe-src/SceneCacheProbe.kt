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
 * Slice 13 proof + before/after measurement for the static-scene disk
 * cache, over the real Tournament Tundra data with every archive
 * streamed (the slice-11 route, same as the phone's):
 *
 *  BEFORE — the full static build: terrain bake + terrain mesh +
 *  SceneBuilder placement, timed per phase.
 *  WRITE  — SceneCache.save of the built scene, timed, with the file
 *  size (this is the first launch's extra cost).
 *  AFTER  — SceneCache.load with the source fingerprint, timed (this
 *  is every later launch: the bake and the scene build are skipped
 *  entirely), verified against the built scene — triangle counts and
 *  the content hash must match exactly.
 *  REJECT — a wrong fingerprint and a corrupted file must both load
 *  as null (the caller rebuilds), never throw.
 *
 * Args: <MapsZH.big> <INIZH.big> <extractDir>
 *       <W3DZH.big> <W3D.big> <TexturesZH.big> <Textures.big>
 *       <TerrainZH.big> <Terrain.big> <cacheFile>
 */
private const val REF_PLACED = 777
private const val REF_TERRAIN_TRIS = 334562
private const val REF_TOTAL_TRIS = 364714

fun main(args: Array<String>) {
    require(args.size == 10) { "usage: SceneCacheProbe <maps> <inizh> <extractDir> <w3dzh> <w3d> <textureszh> <textures> <terrainzh> <terrain> <cacheFile>" }
    val mapsArc = StreamedBigArchive(File(args[0]))
    val inizh = StreamedBigArchive(File(args[1]))
    val extractDir = File(args[2])
    val w3dZh = StreamedBigArchive(File(args[3]))
    val w3d = StreamedBigArchive(File(args[4]))
    val texZh = StreamedBigArchive(File(args[5]))
    val tex = StreamedBigArchive(File(args[6]))
    val terrainZh = StreamedBigArchive(File(args[7]))
    val terrain = StreamedBigArchive(File(args[8]))
    val cacheFile = File(args[9])

    var failures = 0
    fun verdict(label: String, ok: Boolean, detail: String) {
        println("VERDICT $label: ${if (ok) "OK" else "FAIL"} ($detail)")
        if (!ok) failures++
    }
    fun secs(t0: Long) = (System.nanoTime() - t0) / 1e9

    // The fingerprint exactly as the Android loader computes it: the
    // canonical archive names over the archives actually opened.
    val fingerprint = SceneCache.sourceFingerprint(
        listOf(
            "MapsZH.big" to mapsArc, "INIZH.big" to inizh,
            "W3DZH.big" to w3dZh, "W3D.big" to w3d,
            "TexturesZH.big" to texZh, "Textures.big" to tex,
            "TerrainZH.big" to terrainZh, "Terrain.big" to terrain
        )
    )
    println("SOURCE FINGERPRINT: $fingerprint")

    // ---------------- BEFORE: full static build ----------------
    val buildT0 = System.nanoTime()
    var t = System.nanoTime()
    val entry = mapsArc.entries.first {
        it.name.substringAfterLast('\\').substringAfterLast('/')
            .equals("Tournament Tundra.map", ignoreCase = true)
    }
    val map = ZhMap.parse(mapsArc.extract(entry))
    val hm = map.heightMap!!
    val bt = map.blendTile!!
    println("parse map: ${"%.2f".format(secs(t))}s")

    t = System.nanoTime()
    val heightfield = TerrainHeightfield.fromHeightMap(hm)
    val texSet = TerrainTextureSet(listOf(texZh, terrainZh, terrain), inizh)
    val bake = TerrainBaker.bake(bt, texSet, pixelsPerCell = 4)
    println("bake terrain: ${"%.2f".format(secs(t))}s (atlas ${bake.atlas.width}x${bake.atlas.height})")

    t = System.nanoTime()
    val terrainTris = heightfield.buildTriangles(bake.atlas)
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
    println("BUILT content hash: $builtHash")
    verdict("placed", scene.placed.size == REF_PLACED, "${scene.placed.size}")
    verdict("terrainTriangles", scene.terrainTriangleCount == REF_TERRAIN_TRIS, "${scene.terrainTriangleCount}")
    verdict("totalTriangles", scene.triangles.size == REF_TOTAL_TRIS, "${scene.triangles.size}")

    // ---------------- WRITE ----------------
    t = System.nanoTime()
    SceneCache.save(cacheFile, fingerprint, built)
    println("WRITE cache: ${"%.2f".format(secs(t))}s -> ${cacheFile.length()} bytes (${cacheFile.length() / 1_000_000} MB)")

    // ---------------- AFTER: cache load ----------------
    t = System.nanoTime()
    val loaded = SceneCache.load(cacheFile, fingerprint)
    val loadSecs = secs(t)
    println("AFTER (cache load): ${"%.2f".format(loadSecs)}s")
    verdict("cache load non-null", loaded != null, "fingerprint match")
    if (loaded != null) {
        verdict("loaded totalTriangles", loaded.triangles.size == REF_TOTAL_TRIS, "${loaded.triangles.size}")
        verdict("loaded terrainTriangles", loaded.terrainTriangleCount == REF_TERRAIN_TRIS, "${loaded.terrainTriangleCount}")
        verdict("loaded placed", loaded.placedCount == REF_PLACED, "${loaded.placedCount}")
        verdict("loaded content hash", SceneCache.contentHash(loaded) == builtHash, "round trip identical")
    }
    println("STATIC SCENE: build ${"%.2f".format(buildSecs)}s vs cache load ${"%.2f".format(loadSecs)}s " +
        "(${"%.1f".format(buildSecs / loadSecs)}x faster, bake + scene build skipped)")

    // ---------------- REJECT paths ----------------
    verdict("wrong fingerprint rejected", SceneCache.load(cacheFile, "deadbeef") == null, "null as required")
    val corruptFile = File(cacheFile.parentFile, cacheFile.name + ".corrupt")
    val bytes = cacheFile.readBytes()
    bytes[bytes.size / 2] = (bytes[bytes.size / 2] + 1).toByte()
    corruptFile.writeBytes(bytes)
    verdict("corrupted cache rejected", SceneCache.load(corruptFile, fingerprint) == null, "null as required")
    corruptFile.delete()

    if (failures > 0) {
        println("SCENE CACHE PROBE: $failures verdict(s) FAILED")
        kotlin.system.exitProcess(1)
    }
    println("SCENE CACHE PROBE: ALL VERDICTS OK")
}
