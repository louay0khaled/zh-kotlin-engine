package probe

import zhe.big.BigArchive
import zhe.big.BigSource
import zhe.render3d.Mat4
import zhe.render3d.SceneBuilder
import zhe.render3d.Skinner
import zhe.render3d.TemplateConditionStates
import zhe.render3d.TemplateModels
import zhe.render3d.TextureLibrary
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dModel
import zhe.w3d.Vec3
import zhe.w3d.W3dChunk
import zhe.w3d.W3dFile
import java.io.File
import kotlin.math.sqrt

/**
 * Slice 30 identification probe #2 — the three follow-ups the first
 * probe left open:
 *
 *  D1: byte-scan both W3D archives for the beam textures
 *      (Lightbeam / spotlight / Floodlight / Searchlight) and dump
 *      every mesh of every model that references them, with bounds
 *      and authored blends; plus alpha stats of the beam textures.
 *  D9: the CBTownHs01 mesh's raw chunk structure — every material
 *      pass, every texture stage, each stage's TEXTURE_IDS histogram
 *      — against the texture assignment the extractor produces.
 *  D2: per-bone vertex centroids of the joined Ranger at bind pose
 *      under four transform variants; the variant that puts BONE-GUN's
 *      vertices at the hands is the correct composition.
 *
 * Args: <extractDir> <W3DZH.big> <W3D.big> <TexturesZH.big> <Textures.big>
 */
fun main(args: Array<String>) {
    val extractDir = File(args[0])
    val w3dZh = BigArchive.parse(File(args[1]).readBytes())
    val w3dBase = BigArchive.parse(File(args[2]).readBytes())
    val texZh = BigArchive.parse(File(args[3]).readBytes())
    val texBase = BigArchive.parse(File(args[4]).readBytes())
    val w3dArchives = listOf(w3dZh, w3dBase)
    val libraries = listOf(TextureLibrary(texZh), TextureLibrary(texBase))
    val models = TemplateModels.load(extractDir)
    val states = TemplateConditionStates.load(extractDir)

    fun extractModel(modelName: String): W3dModel? {
        val found = w3dArchives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, modelName) }
            ?: return null
        return try { W3dGeometryExtractor.extract(found.first, found.second) } catch (e: Exception) { null }
    }

    fun boundsOf(pos: FloatArray): FloatArray {
        var mnx = Float.MAX_VALUE; var mny = Float.MAX_VALUE; var mnz = Float.MAX_VALUE
        var mxx = -Float.MAX_VALUE; var mxy = -Float.MAX_VALUE; var mxz = -Float.MAX_VALUE
        for (i in pos.indices step 3) {
            mnx = minOf(mnx, pos[i]); mny = minOf(mny, pos[i + 1]); mnz = minOf(mnz, pos[i + 2])
            mxx = maxOf(mxx, pos[i]); mxy = maxOf(mxy, pos[i + 1]); mxz = maxOf(mxz, pos[i + 2])
        }
        return floatArrayOf(mnx, mny, mnz, mxx, mxy, mxz)
    }
    fun fmtB(b: FloatArray) = "x[${f(b[0])}..${f(b[3])}] y[${f(b[1])}..${f(b[4])}] z[${f(b[2])}..${f(b[5])}] " +
        "size=${f(b[3] - b[0])}x${f(b[4] - b[1])}x${f(b[5] - b[2])}"

    // ================================================================ D1 scan
    println("================ D1: corpus scan for beam textures ================")
    val needles = listOf("lightbeam", "spotlight", "floodlight", "searchlight")
    for ((ai, arc) in w3dArchives.withIndex()) {
        for (e in arc.entries) {
            if (!e.name.lowercase().endsWith(".w3d")) continue
            val bytes = arc.extract(e) ?: continue
            val text = String(bytes, Charsets.ISO_8859_1).lowercase()
            val hit = needles.firstOrNull { text.contains(it) } ?: continue
            println("ARCHIVE[$ai] ${e.name} references '$hit'")
            val model = try { W3dGeometryExtractor.extract(e.name, bytes) } catch (ex: Exception) { null }
            if (model == null) { println("  (extract failed)"); continue }
            for (mesh in model.meshes) {
                val beamTex = mesh.textureNames.filter { n -> needles.any { n.lowercase().contains(it) } }
                val blends = (0 until mesh.triCount).map { mesh.blendForTriangle(it) }.toSet()
                val hasBlend = blends.any { it.needsBlendPass }
                if (beamTex.isNotEmpty() || hasBlend) {
                    println("  MESH ${mesh.fullName} tris=${mesh.triCount} bounds=${fmtB(boundsOf(mesh.positions))} " +
                        "blends=$blends beamTex=$beamTex allTex=${mesh.textureNames}")
                }
            }
        }
    }
    println("---- beam texture alpha stats ----")
    for (name in listOf("Lightbeam.tga", "spotlight.tga", "PMrunwaylight.tga", "Coplight3.tga")) {
        val tex = libraries.firstNotNullOfOrNull { it.resolve(name) }
        if (tex == null) { println("  $name UNRESOLVED"); continue }
        var n = 0; var sa = 0L; var aMin = 255; var aMax = 0; var aLow = 0; var aHigh = 0
        var sr = 0L; var sg = 0L; var sb = 0L
        var i = 0
        while (i < tex.argb.size) {
            val c = tex.argb[i]
            val a = (c ushr 24) and 0xFF
            sa += a; if (a < aMin) aMin = a; if (a > aMax) aMax = a
            if (a < 128) aLow++; if (a > 250) aHigh++
            sr += (c shr 16) and 0xFF; sg += (c shr 8) and 0xFF; sb += c and 0xFF
            n++; i += 5
        }
        println("  $name size=${tex.width}x${tex.height} avgRGB=(${sr / n},${sg / n},${sb / n}) " +
            "avgA=${sa / n} alpha[$aMin..$aMax] alpha<128: ${100 * aLow / n}% alpha>250: ${100 * aHigh / n}%")
    }

    // ================================================================ D9 chunk structure
    println("================ D9: CBTownHs01 raw material structure ================")
    val houseBytes = w3dArchives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, "CBTownHs01") }
    if (houseBytes != null) {
        val root = W3dFile.parse(houseBytes.second).chunks
        fun findMeshes(c: W3dChunk): List<W3dChunk> =
            if (c.typeName.contains("MESH") && c.children.any { it.typeName.contains("HEADER") }) listOf(c)
            else c.children.flatMap { findMeshes(it) }
        val meshChunks = root.flatMap { findMeshes(it) }
        println("mesh chunks found: ${meshChunks.size}")
        for (mc in meshChunks) {
            println("MESH chunk type=${mc.typeName}")
            val passes = mc.children.filter { it.typeName.contains("MATERIAL_PASS") }
            println("  material passes: ${passes.size}")
            for ((pi, pass) in passes.withIndex()) {
                val stages = pass.children.filter { it.typeName.contains("TEXTURE_STAGE") }
                println("  PASS $pi: stages=${stages.size} directChildren=${pass.children.map { it.typeName }}")
                for ((si, stage) in stages.withIndex()) {
                    val idsChunk = stage.children.firstOrNull { it.typeName.contains("TEXTURE_IDS") }
                    val tcChunk = stage.children.firstOrNull { it.typeName.contains("TEXCOORDS") }
                    val ids = idsChunk?.let { ch ->
                        val r = ch.payloadReader(); val n = ch.dataSize / 4
                        IntArray(n) { r.u32le().toInt() }
                    }
                    println("    STAGE $si: textureIds=${ids?.size ?: -1} distinct=${ids?.toSet()} " +
                        "texcoordFloats=${tcChunk?.dataSize?.div(4) ?: -1}")
                }
                val shIds = pass.children.firstOrNull { it.typeName.contains("SHADER_IDS") }
                println("    SHADER_IDS count=${shIds?.dataSize?.div(4) ?: -1}")
            }
        }
        val house = extractModel("CBTownHs01")
        if (house != null) {
            for (mesh in house.meshes) {
                val hist = (0 until mesh.triCount).groupingBy { mesh.textureIndexForTriangle(it) }.eachCount()
                println("  EXTRACTOR ${mesh.fullName}: textureNames=${mesh.textureNames} per-tri texture index histogram=$hist")
            }
        }
    }

    // ================================================================ D2 formula test
    println("================ D2: Ranger per-bone transform variants ================")
    val ranger = "AmericaInfantryRanger"
    val skinName = models.baseModelOf(ranger)?.modelName
    if (skinName != null) {
        val skin = extractModel(skinName)
        val skeletonName = skinName.replace(Regex("(?i)_SKN$"), "_SKL")
        val skel = extractModel(skeletonName)
        if (skin != null && skel != null) {
            val joined = Skinner.withSkeleton(skin, skel)
            val bindWorld = joined.pivotWorldMatrices(joined.pivots)
            val mesh = joined.meshes.first { it.influences != null }
            val fixups = joined.pivotFixups
            fun inv(m: Mat4): Mat4 = m.inversedRigid()
            val variants: List<Pair<String, (Int) -> Mat4>> = listOf(
                "current: world x fixup" to { b: Int -> bindWorld[b] * (fixups?.getOrNull(b) ?: Mat4.identity()) },
                "world only (no fixup)" to { b: Int -> bindWorld[b] },
                "world x fixup^-1" to { b: Int -> bindWorld[b] * inv(fixups?.getOrNull(b) ?: Mat4.identity()) },
                "identity (raw stored)" to { _: Int -> Mat4.identity() }
            )
            val bonesUsed = mesh.influences!!.map { it.boneIndex }.toSet().sorted()
            for ((vname, matFor) in variants) {
                println("VARIANT $vname")
                for (b in bonesUsed) {
                    val idx = mesh.influences!!.indices.filter { mesh.influences!![it].boneIndex == b }
                    if (idx.isEmpty()) continue
                    val m = matFor(b)
                    var cx = 0.0; var cy = 0.0; var cz = 0.0
                    for (vi in idx) {
                        val p = m.transformPoint(Vec3(mesh.positions[vi * 3], mesh.positions[vi * 3 + 1], mesh.positions[vi * 3 + 2]))
                        cx += p.x; cy += p.y; cz += p.z
                    }
                    val n = idx.size
                    println("  bone $b (${joined.pivots.getOrNull(b)?.name}) verts=$n centroid=(${f((cx / n).toFloat())},${f((cy / n).toFloat())},${f((cz / n).toFloat())})")
                }
            }
            // Raw centroids for the same bones (stored frame evidence):
            println("RAW stored centroids:")
            for (b in bonesUsed) {
                val idx = mesh.influences!!.indices.filter { mesh.influences!![it].boneIndex == b }
                var cx = 0.0; var cy = 0.0; var cz = 0.0
                for (vi in idx) { cx += mesh.positions[vi * 3]; cy += mesh.positions[vi * 3 + 1]; cz += mesh.positions[vi * 3 + 2] }
                val n = idx.size
                println("  bone $b (${joined.pivots.getOrNull(b)?.name}) verts=$n centroid=(${f((cx / n).toFloat())},${f((cy / n).toFloat())},${f((cz / n).toFloat())})")
            }
        }
    }
    println("================ IDENT2 DONE ================")
}

private fun f(v: Float): String = "%.2f".format(v)
