package probe

import zhe.big.BigArchive
import zhe.render3d.Camera
import zhe.render3d.RenderTri
import zhe.render3d.SoftwareRenderer
import zhe.render3d.TextureLibrary
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dModel
import zhe.w3d.Vec3
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Stage 4 slice 6 proof: (1) sweep W3DZH.big and report what fraction of
 * its meshes extract with full position+UV+index data; (2) extract four
 * iconic models, resolve their textures against TexturesZH.big, place
 * them in bind pose, and software-render each from two camera angles.
 *
 * Args: <W3DZH.big> <TexturesZH.big> <outDir>
 */
fun main(args: Array<String>) {
    val w3dPath = args[0]
    val texPath = args[1]
    val outDir = File(args[2]).apply { mkdirs() }

    val w3dArchive = BigArchive.parse(File(w3dPath).readBytes())
    val texArchive = BigArchive.parse(File(texPath).readBytes())
    val library = TextureLibrary(texArchive)

    sweep(w3dArchive)

    // Model picks, by archive + INI evidence:
    // - Crusader: INI Model = AVCrusader -> avcrusader.W3D present, main texture present.
    // - War Factory: INI Model = ABWarFact, but W3DZH.big holds only ABWarFact_A2E/_A9
    //   (animation files) and _E (the REALLYDAMAGED RUBBLE state) — the intact base
    //   model ships in the vanilla W3D.big, which is not on this machine. Substitute:
    //   ABDetCamp.W3D, the USA Detention Camp (a real ZH USA structure) whose main
    //   texture IS in TexturesZH.big. (ABFIREBASE was rejected by the same evidence:
    //   all 6 of its textures live in the vanilla Textures.big.)
    // - Scorpion: UVScorpion.W3D present, main hull texture present.
    val models = listOf(
        Triple("Art\\W3D\\avcrusader.W3D", "crusader", "USA Crusader tank (INI Model = AVCrusader)"),
        Triple("Art\\W3D\\ABDetCamp.W3D", "detcamp", "USA Detention Camp structure (substitute for ABWarFact — see notes)"),
        Triple("Art\\W3D\\UVScorpion.W3D", "scorpion", "GLA Scorpion tank")
    )
    for ((entry, slug, label) in models) {
        val bytes = w3dArchive.extract(entry)
        if (bytes == null) {
            println("MODEL $slug: ENTRY NOT FOUND ($entry)")
            continue
        }
        val model = W3dGeometryExtractor.extract(entry, bytes)
        renderModel(model, slug, label, bytes.size, library, outDir)
    }
}

private fun sweep(archive: BigArchive) {
    var files = 0; var parseFailures = 0
    var totalMeshes = 0; var complete = 0; var withNormals = 0
    var missingUv = 0; var missingTris = 0; var badIndices = 0; var headerMismatch = 0
    var totalVerts = 0L; var totalTris = 0L
    var filesHierarchy = 0; var filesHlod = 0; var filesHModel = 0
    var animFiles = 0; var animChannels = 0; var skinMeshes = 0; var influenced = 0
    for (entry in archive.entries) {
        if (!entry.name.lowercase().endsWith(".w3d")) continue
        files++
        val bytes = archive.extract(entry) ?: continue
        val model = try {
            W3dGeometryExtractor.extract(entry.name, bytes)
        } catch (e: Exception) {
            parseFailures++
            continue
        }
        if (model.pivots.isNotEmpty()) filesHierarchy++
        if (model.hasHlod) filesHlod++
        if (model.hasHModel) filesHModel++
        if (model.animationChunks + model.compressedAnimationChunks + model.morphAnimationChunks > 0) animFiles++
        animChannels += model.animationChannels
        skinMeshes += model.skinMeshes.size
        for (mesh in model.meshes) {
            totalMeshes++
            totalVerts += mesh.vertexCount
            totalTris += mesh.triCount
            if (mesh.normals != null) withNormals++
            if (mesh.texcoords == null) missingUv++
            if (mesh.triangles.isEmpty()) missingTris++
            if (!mesh.indicesInRange) badIndices++
            val headerOk = (mesh.headerNumVertices == null || mesh.headerNumVertices == mesh.vertexCount.toLong()) &&
                (mesh.headerNumTris == null || mesh.headerNumTris == mesh.triCount.toLong())
            if (!headerOk) headerMismatch++
            if (mesh.hasInfluences) influenced++
            if (mesh.isComplete) complete++
        }
    }
    println("================ RENDER3D SWEEP (W3DZH.big) ================")
    println("w3d files: $files, extraction failures: $parseFailures")
    println("meshes: $totalMeshes, vertices: $totalVerts, triangles: $totalTris")
    println("complete (positions+indices+UV, header agrees): $complete (${pct(complete, totalMeshes)}%)")
    println("with normals: $withNormals; missing UV: $missingUv; missing triangles: $missingTris; out-of-range indices: $badIndices; header/chunk mismatch: $headerMismatch")
    println("files with HIERARCHY: $filesHierarchy; with HLOD: $filesHlod; with HMODEL: $filesHModel")
    println("files with animation chunks: $animFiles (animation channels censused: $animChannels — playback is a later slice)")
    println("skin-attached meshes: $skinMeshes; meshes with vertex influences: $influenced")
}

private fun pct(n: Int, d: Int): String =
    if (d == 0) "0.0" else "%.1f".format(100.0 * n / d)

/** Deterministic flat fallback per mesh (muted olive/gray range) when a texture is missing. */
private fun flatColor(name: String): Int {
    var h = 0
    for (c in name) h = h * 31 + c.code
    val r = 90 + (h and 0x3F)
    val g = 85 + ((h shr 6) and 0x3F)
    val b = 70 + ((h shr 12) and 0x1F)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

private class ModelRenderStats {
    var tris = 0
    var texturedTris = 0
    var flatTris = 0
    var houseExcludedMeshes = 0
    var houseExcludedTris = 0
    var texReferenced = 0
    var texResolved = 0
    val missingTextures = mutableListOf<String>()
}

/**
 * Muzzle-flash / effect placeholder meshes (linked to pivots whose name
 * contains "FX", e.g. TURRETFX01) are excluded from the still renders:
 * in-game they are additive sprites shown only at the firing instant.
 * The extractor keeps them; only this presentation layer skips them.
 */
private fun fxExcludedMeshes(model: W3dModel): Set<String> {
    val world = model.pivots
    return model.meshes.filter { mesh ->
        val pivotIdx = model.pivotOfMesh[mesh.fullName]
        val pivotName = pivotIdx?.let { world.getOrNull(it)?.name } ?: ""
        pivotName.contains("FX") || mesh.meshName.contains("FX")
    }.map { it.fullName }.toSet()
}

private fun buildTriangles(
    model: W3dModel, library: TextureLibrary, stats: ModelRenderStats, exclude: Set<String>
): List<RenderTri> {
    val out = ArrayList<RenderTri>()
    val referenced = LinkedHashSet<String>()
    val resolved = HashSet<String>()
    for (placed in model.placedMeshes()) {
        val mesh = placed.geometry
        if (mesh.fullName in exclude) continue
        val pos = placed.positions
        val nrm = placed.normals
        val uv = mesh.texcoords
        val meshTint = if (zhe.render3d.HouseColor.isHouseColorMesh(mesh)) zhe.render3d.HouseColor.DEFAULT_TINT else 0xFFFFFF
        // Resolve this mesh's textures lazily per texture index.
        val texCache = HashMap<Int, zhe.render3d.RenderTexture?>()
        fun texFor(t: Int): zhe.render3d.RenderTexture? {
            val idx = mesh.textureIndexForTriangle(t)
            if (idx < 0 || idx >= mesh.textureNames.size) return null
            return texCache.getOrPut(idx) {
                val name = mesh.textureNames[idx]
                referenced += name
                val tex = library.resolve(name)
                if (tex != null) resolved += name else if (name !in stats.missingTextures) stats.missingTextures += name
                tex
            }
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
            stats.tris++
            if (tex != null) stats.texturedTris++ else stats.flatTris++
        }
    }
    stats.texReferenced = referenced.size
    stats.texResolved = resolved.size
    return out
}

private fun renderModel(
    model: W3dModel,
    slug: String,
    label: String,
    fileSize: Int,
    library: TextureLibrary,
    outDir: File
) {
    val stats = ModelRenderStats()
    val fxExcluded = fxExcludedMeshes(model)
    // House-color shells whose texture does not resolve are excluded:
    // they are alpha-gated decal/box overlays (step-0 second review) —
    // drawn opaque, in any color, they fabricate slabs and crates the
    // retail game never shows. If the texture arrives, they render.
    val houseExcluded = model.meshes.filter { mesh ->
        zhe.render3d.HouseColor.excludesFromRender(mesh) { name -> library.resolve(name) != null } &&
            !zhe.render3d.HouseColor.isLoadBearing(model, mesh)
    }.map { it.fullName }.toSet()
    val houseKeptFlat = model.meshes.filter { mesh ->
        zhe.render3d.HouseColor.excludesFromRender(mesh) { name -> library.resolve(name) != null } &&
            zhe.render3d.HouseColor.isLoadBearing(model, mesh)
    }.map { it.fullName }
    stats.houseExcludedMeshes = houseExcluded.size
    stats.houseExcludedTris = model.meshes.filter { it.fullName in houseExcluded }.sumOf { it.triCount }
    val excluded = fxExcluded + houseExcluded
    val tris = buildTriangles(model, library, stats, excluded)
    // Framing bounds over the rendered meshes only (FX placeholders excluded).
    var min = Vec3(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
    var max = Vec3(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
    for (placed in model.placedMeshes()) {
        if (placed.geometry.fullName in excluded) continue
        val p = placed.positions
        for (i in p.indices step 3) {
            min = Vec3(minOf(min.x, p[i]), minOf(min.y, p[i + 1]), minOf(min.z, p[i + 2]))
            max = Vec3(maxOf(max.x, p[i]), maxOf(max.y, p[i + 1]), maxOf(max.z, p[i + 2]))
        }
    }
    val center = Vec3((min.x + max.x) / 2, (min.y + max.y) / 2, (min.z + max.z) / 2)
    val dx = max.x - min.x; val dy = max.y - min.y; val dz = max.z - min.z
    val radius = max(1f, sqrt(dx * dx + dy * dy + dz * dz) / 2f)
    val dist = radius * 2.3f
    val light = Vec3(0.45f, -0.35f, 0.85f)
    if (fxExcluded.isNotEmpty()) {
        println("fx placeholder meshes excluded from render: ${fxExcluded.joinToString(", ")}")
    }
    if (houseExcluded.isNotEmpty()) {
        println("house-color meshes excluded from render (texture unresolved — alpha-gated overlays): ${houseExcluded.joinToString(", ")}")
    }
    if (houseKeptFlat.isNotEmpty()) {
        println("house-color meshes rendered FLAT (load-bearing: they plug a measured gap in their parent part; texture unresolved): ${houseKeptFlat.joinToString(", ")}")
    }

    println("================ MODEL $slug ================")
    println("label: $label")
    println("file: ${model.sourceName} ($fileSize bytes)")
    println(
        "meshes: ${model.meshes.size}, vertices: ${model.meshes.sumOf { it.vertexCount }}, " +
            "triangles: ${model.meshes.sumOf { it.triCount }}, pivots: ${model.pivots.size}, " +
            "linked meshes: ${model.pivotOfMesh.size}, skin meshes: ${model.skinMeshes.size}"
    )
    println(
        "bounds (bind pose): dx=${"%.2f".format(dx)} dy=${"%.2f".format(dy)} dz=${"%.2f".format(dz)} " +
            "min=(${"%.2f".format(min.x)}, ${"%.2f".format(min.y)}, ${"%.2f".format(min.z)})"
    )
    println(
        "textures: referenced ${stats.texReferenced}, resolved ${stats.texResolved}; " +
            "render tris textured ${stats.texturedTris} / flat-fallback ${stats.flatTris}" +
            (if (stats.houseExcludedMeshes > 0) " / house-color excluded ${stats.houseExcludedMeshes} meshes (${stats.houseExcludedTris} tris)" else "")
    )
    if (stats.missingTextures.isNotEmpty()) {
        println("missing textures: ${stats.missingTextures.joinToString(", ")}")
    }

    val angles = listOf(
        "front" to Camera.orbit(center, dist, azimuthDegrees = -38f, elevationDegrees = 18f),
        "top" to Camera.orbit(center, dist, azimuthDegrees = 55f, elevationDegrees = 52f)
    )
    for ((angleName, camera) in angles) {
        val renderer = SoftwareRenderer(512, 512)
        val fb = renderer.render(tris, camera, light)
        val img = BufferedImage(512, 512, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, 512, 512, fb, 0, 512)
        val outFile = File(outDir, "render3d-$slug-$angleName.png")
        ImageIO.write(img, "png", outFile)
        val covered = fb.count { it != SoftwareRenderer.DEFAULT_BACKGROUND }
        println("render $angleName: ${outFile.name} (${outFile.length()} bytes, model covers ${pct(covered, 512 * 512)}% of frame)")
    }
}
