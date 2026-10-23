package probe

import zhe.big.BigArchive
import zhe.render3d.Camera
import zhe.render3d.HouseColor
import zhe.render3d.RenderTri
import zhe.render3d.SoftwareRenderer
import zhe.render3d.TextureLibrary
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dModel
import zhe.w3d.Vec3
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.sqrt

/**
 * Slice-7 extra deliverable (user request): renders of two
 * sub-General-exclusive models — the Laser Crusader (Laser General)
 * and the Aurora Alpha (Superweapon General) — through the SAME
 * corrected pipeline as the slice-6 proof models: identical framing
 * (bounds of rendered meshes, dist = radius x 2.3, front az -38 /
 * el 18, top az 55 / el 52, fov 40, 512x512, light (0.45,-0.35,0.85)),
 * identical FX exclusion, identical house-color rules (excluded when
 * unresolved, kept flat when load-bearing), identical flat fallback.
 * Per model it prints the full accounting: meshes/verts/tris,
 * textures referenced vs resolved BY NAME, fallback parts BY NAME.
 *
 * Args: <W3DZH.big> <TexturesZH.big> <outDir>
 */
private fun flatColor(name: String): Int {
    var h = 0
    for (c in name) h = h * 31 + c.code
    val r = 90 + (h and 0x3F)
    val g = 85 + ((h shr 6) and 0x3F)
    val b = 70 + ((h shr 12) and 0x1F)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

private fun renderExtra(
    model: W3dModel, slug: String, label: String, fileSize: Int,
    library: TextureLibrary, outDir: File
) {
    val fxExcluded = model.meshes.filter { mesh ->
        val pivotName = model.pivotOfMesh[mesh.fullName]?.let { model.pivots.getOrNull(it)?.name } ?: ""
        pivotName.contains("FX") || mesh.meshName.contains("FX")
    }.map { it.fullName }.toSet()
    val houseExcluded = model.meshes.filter { mesh ->
        HouseColor.excludesFromRender(mesh) { n -> library.resolve(n) != null } &&
            !HouseColor.isLoadBearing(model, mesh)
    }.map { it.fullName }
    val houseKeptFlat = model.meshes.filter { mesh ->
        HouseColor.excludesFromRender(mesh) { n -> library.resolve(n) != null } &&
            HouseColor.isLoadBearing(model, mesh)
    }.map { it.fullName }
    val excluded = fxExcluded + houseExcluded.toSet()

    val referenced = LinkedHashSet<String>()
    val resolved = HashSet<String>()
    val missing = mutableListOf<String>()
    val flatMeshes = LinkedHashSet<String>()
    var texturedTris = 0
    var flatTris = 0
    val tris = ArrayList<RenderTri>()
    for (placed in model.placedMeshes()) {
        val mesh = placed.geometry
        if (mesh.fullName in excluded) continue
        if (!mesh.isComplete) continue
        val pos = placed.positions
        val nrm = placed.normals
        val uv = mesh.texcoords
        val meshTint = if (zhe.render3d.HouseColor.isHouseColorMesh(mesh)) zhe.render3d.HouseColor.DEFAULT_TINT else 0xFFFFFF
        val texCache = HashMap<Int, zhe.render3d.RenderTexture?>()
        fun texFor(t: Int): zhe.render3d.RenderTexture? {
            val idx = mesh.textureIndexForTriangle(t)
            if (idx < 0 || idx >= mesh.textureNames.size) return null
            return texCache.getOrPut(idx) {
                val name = mesh.textureNames[idx]
                referenced += name
                val tex = library.resolve(name)
                if (tex != null) resolved += name else if (name !in missing) missing += name
                tex
            }
        }
        for (t in 0 until mesh.triCount) {
            val i0 = mesh.triangles[t * 3]; val i1 = mesh.triangles[t * 3 + 1]; val i2 = mesh.triangles[t * 3 + 2]
            fun p(i: Int) = Vec3(pos[i * 3], pos[i * 3 + 1], pos[i * 3 + 2])
            fun n(i: Int): Vec3 =
                if (nrm != null) Vec3(nrm[i * 3], nrm[i * 3 + 1], nrm[i * 3 + 2]) else Vec3(0f, 0f, 1f)
            val tex = texFor(t)
            val uvArr = if (uv != null) floatArrayOf(
                uv[i0 * 2], uv[i0 * 2 + 1], uv[i1 * 2], uv[i1 * 2 + 1], uv[i2 * 2], uv[i2 * 2 + 1]
            ) else null
            tris += RenderTri(p(i0), p(i1), p(i2), n(i0), n(i1), n(i2), uvArr, tex, flatColor(mesh.fullName), meshTint)
            if (tex != null) texturedTris++ else { flatTris++; flatMeshes += mesh.fullName }
        }
    }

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
    val radius = maxOf(1f, sqrt(dx * dx + dy * dy + dz * dz) / 2f)
    val dist = radius * 2.3f
    val light = Vec3(0.45f, -0.35f, 0.85f)

    println("================ EXTRA MODEL $slug ================")
    println("label: $label")
    println("file: ${model.sourceName} ($fileSize bytes)")
    println(
        "meshes: ${model.meshes.size}, vertices: ${model.meshes.sumOf { it.vertexCount }}, " +
            "triangles: ${model.meshes.sumOf { it.triCount }}, pivots: ${model.pivots.size}, " +
            "linked meshes: ${model.pivotOfMesh.size}"
    )
    println("bounds (bind pose): dx=${"%.2f".format(dx)} dy=${"%.2f".format(dy)} dz=${"%.2f".format(dz)}")
    println("textures: referenced ${referenced.size} $referenced, resolved ${resolved.size} $resolved")
    if (missing.isNotEmpty()) println("MISSING textures: ${missing.joinToString(", ")}")
    println("render tris: ${tris.size} (textured $texturedTris / flat-fallback $flatTris)")
    if (flatMeshes.isNotEmpty()) println("flat-fallback meshes (texture unresolved): ${flatMeshes.joinToString(", ")}")
    if (fxExcluded.isNotEmpty()) println("FX meshes excluded: ${fxExcluded.joinToString(", ")}")
    if (houseExcluded.isNotEmpty()) println("house-color excluded (texture unresolved): ${houseExcluded.joinToString(", ")}")
    if (houseKeptFlat.isNotEmpty()) println("house-color kept FLAT (load-bearing): ${houseKeptFlat.joinToString(", ")}")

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
        println("render $angleName: ${outFile.name} (${outFile.length()} bytes, model covers ${"%.1f".format(100.0 * covered / (512 * 512))}% of frame)")
    }
}

fun main(args: Array<String>) {
    val w3dBig = File(args[0])
    val texBig = File(args[1])
    val outDir = File(args[2])
    outDir.mkdirs()
    val archive = BigArchive.parse(w3dBig.readBytes())
    val library = TextureLibrary(BigArchive.parse(texBig.readBytes()))
    val jobs = listOf(
        Triple("Art\\W3D\\AvLaserTnk.W3D", "lasercrusader", "Laser Crusader — Laser General's unique tank"),
        Triple("Art\\W3D\\AVAuroraSW.W3D", "auroraalpha", "Aurora Alpha — Superweapon General's unique bomber")
    )
    for ((path, slug, label) in jobs) {
        val bytes = archive.extract(path)
        if (bytes == null) {
            println("!! $path NOT FOUND in ${w3dBig.name}")
            continue
        }
        val model = W3dGeometryExtractor.extract(path.substringAfterLast('\\'), bytes)
        renderExtra(model, slug, label, bytes.size, library, outDir)
    }
}
