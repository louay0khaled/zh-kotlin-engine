package probe

import zhe.big.BigArchive
import zhe.render3d.W3dAnimationExtractor
import zhe.render3d.W3dGeometryExtractor
import zhe.w3d.W3dChunkTypes
import zhe.w3d.W3dFile
import java.io.File

/**
 * Slice 28 (Track A) census — the measurements the completeness round
 * rests on, taken over the merged W3D corpus (W3DZH layered over
 * vanilla W3D, first-mounted wins, the retail VFS order):
 *
 *  1. TREAD identity: which meshes carry track/tread identity — by
 *     mesh name, by texture name, by owning pivot name — and on which
 *     models (with/without wheel joints, i.e. tracked vs wheeled).
 *  2. SKIN: files with SKIN_NODE meshes, their VERTEX_INFLUENCES
 *     chunk sizes against the mesh vertex counts (the record stride
 *     is READ OFF the data, not assumed), bone-index ranges against
 *     the hierarchy pivot counts.
 *  3. ANIMATION FILES: every file carrying animation chunks, its
 *     animation names + hierarchies + frame rates — the pool from
 *     which condition-state Animation references resolve.
 *
 * Args: <W3DZH.big> <W3D.big>
 */
fun main(args: Array<String>) {
    val zh = BigArchive.parse(File(args[0]).readBytes())
    val vanilla = BigArchive.parse(File(args[1]).readBytes())
    // Merged view: ZH shadows vanilla on equal entry names.
    val byName = LinkedHashMap<String, Pair<BigArchive, String>>()
    for (e in vanilla.entries) byName[e.name.lowercase()] = vanilla to e.name
    for (e in zh.entries) byName[e.name.lowercase()] = zh to e.name
    val w3dNames = byName.keys.filter { it.endsWith(".w3d") }.sorted()
    println("MERGED W3D FILES: ${w3dNames.size} (zh=${zh.entries.size} vanilla=${vanilla.entries.size})")

    var extractFailures = 0
    // ---- tread census ----
    var modelsWithTreadMeshName = 0
    var modelsWithTreadTexture = 0
    var modelsWithTreadPivot = 0
    val treadMeshNames = sortedMapOf<String, Int>()
    val treadTextureNames = sortedMapOf<String, Int>()
    val treadModels = mutableListOf<String>()
    // ---- skin census ----
    var skinFiles = 0
    var influenceMeshes = 0
    val strideHistogram = sortedMapOf<Int, Int>()
    var influenceBadSize = 0
    var boneIndexViolations = 0
    var maxBoneIndex = -1
    val weightSums = sortedMapOf<Int, Int>()
    val treadUvRanges = mutableListOf<String>()
    val skinFileList = mutableListOf<String>()
    // ---- animation census ----
    val animFiles = mutableListOf<Triple<String, String, String>>() // file, animName, hierarchy
    var compressedFiles = 0
    val hierarchiesWithAnims = HashMap<String, MutableList<String>>()

    for (key in w3dNames) {
        val (archive, entryName) = byName.getValue(key)
        val bytes = archive.extract(entryName) ?: continue
        val model = try {
            W3dGeometryExtractor.extract(entryName, bytes)
        } catch (e: Exception) {
            extractFailures++
            null
        }
        if (model != null) {
            var hasTreadMesh = false
            var hasTreadTex = false
            for (mesh in model.meshes) {
                val mn = mesh.meshName.uppercase()
                if (mn.contains("TRACK") || mn.contains("TREAD")) {
                    hasTreadMesh = true
                    treadMeshNames[mn] = (treadMeshNames[mn] ?: 0) + 1
                    val uv = mesh.texcoords
                    if (uv != null && uv.isNotEmpty() && treadUvRanges.size < 12) {
                        var uMin = Float.MAX_VALUE; var uMax = -Float.MAX_VALUE
                        var vMin = Float.MAX_VALUE; var vMax = -Float.MAX_VALUE
                        for (i in uv.indices step 2) {
                            uMin = minOf(uMin, uv[i]); uMax = maxOf(uMax, uv[i])
                            vMin = minOf(vMin, uv[i + 1]); vMax = maxOf(vMax, uv[i + 1])
                        }
                        treadUvRanges += "${entryName.substringAfterLast('\\')}/$mn u=[$uMin..$uMax] v=[$vMin..$vMax] tex=${mesh.textureNames}"
                    }
                }
                for (tex in mesh.textureNames) {
                    val base = tex.substringAfterLast('\\').substringAfterLast('/').uppercase()
                    if (base.contains("TRACK") || base.contains("TREAD")) {
                        hasTreadTex = true
                        treadTextureNames[base] = (treadTextureNames[base] ?: 0) + 1
                    }
                }
            }
            val hasTreadPivot = model.pivots.any {
                val n = it.name.uppercase()
                n.contains("TRACK") || n.contains("TREAD")
            }
            if (hasTreadMesh) modelsWithTreadMeshName++
            if (hasTreadTex) modelsWithTreadTexture++
            if (hasTreadPivot) modelsWithTreadPivot++
            if (hasTreadMesh || hasTreadTex || hasTreadPivot) {
                treadModels += "${entryName.substringAfterLast('\\')} mesh=$hasTreadMesh tex=$hasTreadTex pivot=$hasTreadPivot wheels=${model.pivots.count { p -> p.name.uppercase().startsWith("TIRE") || p.name.uppercase().startsWith("WHEEL") }}"
            }
            // Skin + influences, read off the raw chunks.
            if (model.skinMeshes.isNotEmpty() || model.meshes.any { it.hasInfluences }) {
                skinFiles++
                skinFileList += "${entryName.substringAfterLast('\\')} hier=${model.hierarchyName} skins=${model.skinMeshes.size} pivots=${model.pivots.size}"
                val file = try { W3dFile.parse(bytes) } catch (e: Exception) { null }
                if (file != null) {
                    val meshChunks = file.chunks.flatMap { listOf(it) + it.findAll(W3dChunkTypes.MESH) }
                        .filter { it.type == W3dChunkTypes.MESH }
                    // Mesh chunks in file order pair with extracted meshes in file order.
                    val extracted = model.meshes.filter { it.hasInfluences }
                    for ((i, mesh) in extracted.withIndex()) {
                        influenceMeshes++
                        val chunk = meshChunks.getOrNull(model.meshes.indexOf(mesh)) ?: continue
                        val inf = chunk.child(W3dChunkTypes.VERTEX_INFLUENCES) ?: continue
                        val vc = mesh.vertexCount
                        if (vc > 0) {
                            val stride = inf.dataSize / vc
                            strideHistogram[stride] = (strideHistogram[stride] ?: 0) + 1
                            if (inf.dataSize % vc != 0) influenceBadSize++
                            // Bone indices: first u16 of each record (stride 8 layout probe).
                            if (stride == 8) {
                                val r = inf.payloadReader()
                                val raw = r.bytes(inf.dataSize)
                                for (v in 0 until vc) {
                                    val b0 = (raw[v * 8].toInt() and 0xFF) or ((raw[v * 8 + 1].toInt() and 0xFF) shl 8)
                                    val b1 = (raw[v * 8 + 2].toInt() and 0xFF) or ((raw[v * 8 + 3].toInt() and 0xFF) shl 8)
                                    val w0 = (raw[v * 8 + 4].toInt() and 0xFF) or ((raw[v * 8 + 5].toInt() and 0xFF) shl 8)
                                    val w1 = (raw[v * 8 + 6].toInt() and 0xFF) or ((raw[v * 8 + 7].toInt() and 0xFF) shl 8)
                                    weightSums[w0 + w1] = (weightSums[w0 + w1] ?: 0) + 1
                                    if (b0 > maxBoneIndex) maxBoneIndex = b0
                                    if (b1 > maxBoneIndex) maxBoneIndex = b1
                                    if (b0 >= model.pivots.size || b1 >= model.pivots.size) boneIndexViolations++
                                }
                            }
                        }
                    }
                }
            }
        }
        // Animations (independent of geometry extraction success).
        val anims = try {
            W3dAnimationExtractor.extract(entryName, bytes)
        } catch (e: Exception) {
            emptyList()
        }
        if (anims.isNotEmpty()) {
            var hasCompressed = false
            for (a in anims) {
                if (a.compressed) hasCompressed = true
                animFiles += Triple(entryName.substringAfterLast('\\'), a.name, a.hierarchyName)
                hierarchiesWithAnims.getOrPut(a.hierarchyName.uppercase()) { mutableListOf() } += a.name
            }
            if (hasCompressed) compressedFiles++
        }
    }

    println("EXTRACT FAILURES: $extractFailures")
    println()
    println("== TREAD ==")
    println("models with TRACK/TREAD mesh name: $modelsWithTreadMeshName")
    println("models with TRACK/TREAD texture name: $modelsWithTreadTexture")
    println("models with TRACK/TREAD pivot name: $modelsWithTreadPivot")
    println("mesh names: $treadMeshNames")
    println("texture names: $treadTextureNames")
    for (m in treadModels) println("  $m")
    println()
    println("== SKIN ==")
    println("skin/influence files: $skinFiles")
    println("influence meshes: $influenceMeshes, stride histogram (bytes/vertex): $strideHistogram, non-divisible: $influenceBadSize")
    println("bone index max: $maxBoneIndex, violations (>= pivot count): $boneIndexViolations")
    println("weight sums (w0+w1 as u16s at record offsets 4,6): ${weightSums.entries.take(8)}")
    println("tread UV ranges (sample):")
    for (s in treadUvRanges) println("  $s")
    for (s in skinFileList) println("  $s")
    println()
    println("== ANIMATIONS ==")
    println("files with animations: ${animFiles.map { it.first }.distinct().size}, compressed files: $compressedFiles")
    println("distinct hierarchies with animations: ${hierarchiesWithAnims.size}")
    for ((f, a, h) in animFiles) println("  $f anim=$a hier=$h")
}
