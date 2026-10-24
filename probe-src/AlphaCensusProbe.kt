package probe

import zhe.big.BigArchive
import zhe.dds.DdsImage
import zhe.map.TgaImage
import zhe.w3d.W3dChunk
import zhe.w3d.W3dFile
import zhe.w3d.W3dMeshHeader3
import java.io.File

/**
 * Slice 15 measurement probe (evidence, not a fix): census of the W3D
 * material data the engine has been ignoring — SHADERS chunk structs
 * (blend modes + alpha test), VERTEX_MATERIAL names/opacity,
 * MATERIAL_PASS shader-id shapes — across the whole layered W3D
 * corpus, plus an alpha census of every texture in the layered
 * texture archive, plus deep dives on the models behind the owner's
 * device screenshots (Chinook rotors, the USA dozer, snow trees).
 *
 * Usage: AlphaCensusProbeKt <w3d-layered.big> <tex-layered.big>
 */
object AlphaCensusProbe {

    // Chunk ids (rea-w3d-chunk-ids.json).
    private const val MESH = 0x00
    private const val MESH_HEADER3 = 0x1F
    private const val MATERIAL_INFO = 0x28
    private const val SHADERS = 0x29
    private const val VERTEX_MATERIALS = 0x2A
    private const val VERTEX_MATERIAL = 0x2B
    private const val VERTEX_MATERIAL_NAME = 0x2C
    private const val VERTEX_MATERIAL_INFO = 0x2D
    private const val TEXTURES = 0x30
    private const val TEXTURE = 0x31
    private const val TEXTURE_NAME = 0x32
    private const val MATERIAL_PASS = 0x38
    private const val VERTEX_MATERIAL_IDS = 0x39
    private const val SHADER_IDS = 0x3A
    private const val DCG = 0x3B

    data class Shader(
        val depthCompare: Int, val depthMask: Int, val colorMask: Int,
        val destBlend: Int, val fogFunc: Int, val priGradient: Int,
        val secGradient: Int, val srcBlend: Int, val texturing: Int,
        val detailColorFunc: Int, val detailAlphaFunc: Int,
        val shaderPreset: Int, val alphaTest: Int
    ) {
        fun tuple(): String =
            "src=$srcBlend dst=$destBlend aTest=$alphaTest dMask=$depthMask tex=$texturing priGrad=$priGradient secGrad=$secGradient dCmp=$depthCompare fog=$fogFunc preset=$shaderPreset"

        fun prelimClass(): String = when {
            alphaTest > 0 -> "ALPHA_TEST"
            srcBlend == 1 && destBlend == 0 -> "OPAQUE(one,zero)"
            destBlend == 1 && (srcBlend == 1 || srcBlend == 4) -> "ADDITIVE"
            srcBlend == 4 && destBlend == 5 -> "ALPHA_BLEND"
            srcBlend == 0 && destBlend == 0 -> "ZERO_ZERO(hidden?)"
            else -> "OTHER"
        }
    }

    private fun baseName(path: String): String =
        path.replace('/', '\\').substringAfterLast('\\')

    @JvmStatic
    fun main(args: Array<String>) {
        val w3dArc = BigArchive.parse(File(args[0]).readBytes())
        val texArc = BigArchive.parse(File(args[1]).readBytes())

        // ---------------- texture alpha census ----------------
        println("================ TEXTURE ALPHA CENSUS (layered texture archive) ================")
        var texTotal = 0; var texDecodeFail = 0
        var texAnyAlpha = 0; var texAnyZero = 0; var texAnyPartial = 0; var texBinary = 0
        val alphaStats = HashMap<String, IntArray>() // name -> [zero, partial, full, total]
        for (e in texArc.entries) {
            val low = e.name.lowercase()
            if (!low.endsWith(".dds") && !low.endsWith(".tga")) continue
            texTotal++
            val bytes = texArc.extract(e) ?: continue
            val img = try {
                if (low.endsWith(".tga")) TgaImage.parse(bytes).let { Triple(it.width, it.height, it.argb) }
                else DdsImage.decode(bytes).let { Triple(it.width, it.height, it.argb) }
            } catch (ex: Exception) {
                texDecodeFail++; null
            } ?: continue
            val argb = img.third
            var zero = 0; var partial = 0; var full = 0
            for (px in argb) {
                val a = (px ushr 24) and 0xFF
                when { a == 0 -> zero++; a == 255 -> full++; else -> partial++ }
            }
            alphaStats[baseName(e.name).lowercase()] = intArrayOf(zero, partial, full, argb.size)
            if (zero + partial > 0) texAnyAlpha++
            if (zero > 0) texAnyZero++
            if (partial > 0) texAnyPartial++
            if (zero > 0 && partial == 0 && full > 0) texBinary++
        }
        println("textures (.dds/.tga): $texTotal, decode failures: $texDecodeFail")
        println("with ANY alpha<255: $texAnyAlpha; with alpha==0 texels: $texAnyZero; with partial alpha: $texAnyPartial; strictly binary (0/255 only): $texBinary")

        // ---------------- material census ----------------
        println()
        println("================ W3D MATERIAL CENSUS (layered corpus) ================")
        var files = 0; var meshes = 0; var meshesNoMatInfo = 0
        val structSizes = sortedMapOf<Int, Int>()
        val shaderTuples = LinkedHashMap<String, Int>()
        val shaderExamples = LinkedHashMap<String, String>()
        val prelimClasses = LinkedHashMap<String, Int>()
        val shaderIdShapes = LinkedHashMap<String, Int>()
        var meshesWithDcg = 0; var meshesMultiShaderInPass = 0
        val vmNames = LinkedHashMap<String, Int>()
        val vmOpacity = LinkedHashMap<String, Int>()
        val vmInfoSizes = sortedMapOf<Int, Int>()
        val interesting = mutableListOf<String>() // CHINOOK / DOZER / TREE dumps

        fun meshDump(fileName: String, mesh: W3dChunk, header: W3dMeshHeader3?): String {
            val sb = StringBuilder()
            sb.append("  MESH ${header?.containerName}.${header?.meshName} (verts=${header?.numVertices}, tris=${header?.numTris})\n")
            val texNames = mutableListOf<String>()
            mesh.child(TEXTURES)?.let { txs ->
                for (t in txs.children) if (t.type == TEXTURE) {
                    val nc = t.child(TEXTURE_NAME) ?: continue
                    val r = nc.payloadReader(); val raw = r.bytes(nc.dataSize)
                    val stop = raw.indexOf(0)
                    texNames += String(raw, 0, if (stop >= 0) stop else raw.size, Charsets.ISO_8859_1).trim()
                }
            }
            for (tn in texNames) {
                // W3D names textures ".tga" while the archives often
                // store the same image as ".dds" — resolve by stem,
                // exactly like TextureLibrary does.
                val base = tn.lowercase().substringAfterLast('\\').substringAfterLast('/')
                val stem = base.substringBeforeLast('.')
                val st = alphaStats[base] ?: alphaStats["$stem.dds"] ?: alphaStats["$stem.tga"]
                sb.append("    tex $tn alpha(zero/partial/full/total)=${st?.joinToString("/") ?: "NOT IN TEX ARCHIVE"}\n")
            }
            val mi = mesh.child(MATERIAL_INFO)
            if (mi != null) {
                val r = mi.payloadReader()
                val passes = r.u32le(); val vmCount = r.u32le(); val shCount = r.u32le()
                sb.append("    MATERIAL_INFO passes=$passes vmats=$vmCount shaders=$shCount\n")
                val shaders = parseShaders(mesh, shCount.toInt())
                shaders.forEachIndexed { i, s -> sb.append("    shader[$i]: ${s.tuple()} -> ${s.prelimClass()}\n") }
            }
            mesh.child(VERTEX_MATERIALS)?.let { vms ->
                for (vm in vms.children) if (vm.type == VERTEX_MATERIAL) {
                    val name = vm.child(VERTEX_MATERIAL_NAME)?.let { nc ->
                        val r = nc.payloadReader(); val raw = r.bytes(nc.dataSize)
                        val stop = raw.indexOf(0)
                        String(raw, 0, if (stop >= 0) stop else raw.size, Charsets.ISO_8859_1).trim()
                    }
                    val info = vm.child(VERTEX_MATERIAL_INFO)
                    var opStr = ""
                    if (info != null) {
                        val r = info.payloadReader()
                        val attrs = r.u32le()
                        // attrs + 12 floats (4 colors) + shininess = 56; opacity@56, translucency@60 when present.
                        var opacity: Float? = null; var translucency: Float? = null
                        if (info.dataSize >= 60) {
                            repeat(12) { r.f32le() }; r.f32le()
                            opacity = r.f32le()
                            if (info.dataSize >= 64) translucency = r.f32le()
                        }
                        opStr = " attrs=0x${attrs.toString(16)} opacity=$opacity translucency=$translucency (infoBytes=${info.dataSize})"
                    }
                    sb.append("    vmat '$name'$opStr\n")
                }
            }
            mesh.children.firstOrNull { it.type == MATERIAL_PASS }?.let { pass ->
                pass.child(SHADER_IDS)?.let { ids ->
                    val r = ids.payloadReader(); val n = ids.dataSize / 4
                    val vals = (0 until n).map { r.u32le().toInt() }
                    sb.append("    SHADER_IDS len=$n distinct=${vals.distinct()} (verts=${header?.numVertices})\n")
                }
                pass.child(VERTEX_MATERIAL_IDS)?.let { ids ->
                    val r = ids.payloadReader(); val n = ids.dataSize / 4
                    val vals = (0 until n).map { r.u32le().toInt() }
                    sb.append("    VMAT_IDS len=$n distinct=${vals.distinct()}\n")
                }
                if (pass.child(DCG) != null) sb.append("    DCG present\n")
            }
            return sb.toString()
        }

        for (e in w3dArc.entries) {
            if (!e.name.lowercase().endsWith(".w3d")) continue
            files++
            val bytes = w3dArc.extract(e) ?: continue
            val file = try { W3dFile.parse(bytes) } catch (ex: Exception) { continue }
            val meshChunks = file.chunks.flatMap { it.findAll(MESH) }
            val fname = baseName(e.name)
            val isInteresting = fname.uppercase().let {
                it.contains("CHINOOK") || it.contains("CONSTDOZ") || it.contains("PINE") ||
                    it.contains("FIR") || it.contains("SPRUCE")
            }
            if (isInteresting) interesting += "FILE $fname (${meshChunks.size} meshes)"
            for (mesh in meshChunks) {
                meshes++
                val header = mesh.child(MESH_HEADER3)?.let { W3dMeshHeader3.parse(it) }
                val mi = mesh.child(MATERIAL_INFO)
                if (mi == null) { meshesNoMatInfo++; continue }
                val r = mi.payloadReader()
                r.u32le(); val vmCount = r.u32le(); val shCount = r.u32le(); r.u32le()
                val shadersChunk = mesh.child(SHADERS)
                if (shadersChunk != null && shCount > 0) {
                    val per = shadersChunk.dataSize / shCount.toInt()
                    if (shadersChunk.dataSize % shCount.toInt() == 0) {
                        structSizes[per] = (structSizes[per] ?: 0) + 1
                    } else {
                        structSizes[-shadersChunk.dataSize] = (structSizes[-shadersChunk.dataSize] ?: 0) + 1
                    }
                }
                val shaders = parseShaders(mesh, shCount.toInt())
                for (s in shaders) {
                    val key = s.tuple()
                    shaderTuples[key] = (shaderTuples[key] ?: 0) + 1
                    shaderExamples.putIfAbsent(key, "$fname/${header?.meshName}")
                    prelimClasses[s.prelimClass()] = (prelimClasses[s.prelimClass()] ?: 0) + 1
                }
                // shader-id shape in material pass 0
                val pass = mesh.children.firstOrNull { it.type == MATERIAL_PASS }
                val idsChunk = pass?.child(SHADER_IDS)
                if (idsChunk == null) {
                    shaderIdShapes["no SHADER_IDS"] = (shaderIdShapes["no SHADER_IDS"] ?: 0) + 1
                } else {
                    val n = idsChunk.dataSize / 4
                    val rr = idsChunk.payloadReader()
                    val vals = (0 until n).map { rr.u32le().toInt() }
                    val shape = when {
                        n == 1 -> "single"
                        n.toLong() == (header?.numVertices ?: -1L) -> "per-vertex"
                        else -> "other($n)"
                    }
                    shaderIdShapes[shape] = (shaderIdShapes[shape] ?: 0) + 1
                    if (vals.distinct().size > 1) meshesMultiShaderInPass++
                }
                if (pass?.child(DCG) != null) meshesWithDcg++
                // vertex materials
                mesh.child(VERTEX_MATERIALS)?.let { vms ->
                    for (vm in vms.children) if (vm.type == VERTEX_MATERIAL) {
                        val name = vm.child(VERTEX_MATERIAL_NAME)?.let { nc ->
                            val rr = nc.payloadReader(); val raw = rr.bytes(nc.dataSize)
                            val stop = raw.indexOf(0)
                            String(raw, 0, if (stop >= 0) stop else raw.size, Charsets.ISO_8859_1).trim()
                        } ?: "<unnamed>"
                        vmNames[name] = (vmNames[name] ?: 0) + 1
                        vm.child(VERTEX_MATERIAL_INFO)?.let { info ->
                            vmInfoSizes[info.dataSize] = (vmInfoSizes[info.dataSize] ?: 0) + 1
                            if (info.dataSize >= 60) {
                                val rr = info.payloadReader()
                                rr.u32le(); repeat(12) { rr.f32le() }; rr.f32le()
                                val opacity = rr.f32le()
                                val key = when {
                                    opacity >= 0.999f -> "opacity=1.0"
                                    opacity <= 0.001f -> "opacity=0.0"
                                    else -> "opacity=$opacity"
                                }
                                vmOpacity[key] = (vmOpacity[key] ?: 0) + 1
                            } else {
                                vmOpacity["no opacity field (${info.dataSize}B)"] =
                                    (vmOpacity["no opacity field (${info.dataSize}B)"] ?: 0) + 1
                            }
                        }
                    }
                }
                if (isInteresting) interesting += meshDump(fname, mesh, header).trimEnd()
            }
        }

        println("w3d files: $files, meshes: $meshes, meshes without MATERIAL_INFO: $meshesNoMatInfo")
        println("shader struct payload-per-shader sizes (bytes -> meshes): $structSizes")
        println("vertex material INFO payload sizes: $vmInfoSizes")
        println("SHADER_IDS shapes: $shaderIdShapes; meshes whose pass-0 ids name >1 distinct shader: $meshesMultiShaderInPass")
        println("meshes with DCG (per-vertex diffuse color): $meshesWithDcg")
        println()
        println("preliminary classes (per shader):")
        for ((k, v) in prelimClasses.entries.sortedByDescending { it.value }) println("  $v  $k")
        println()
        println("distinct shader tuples (count | tuple | example):")
        for ((k, v) in shaderTuples.entries.sortedByDescending { it.value }) {
            println("  $v | $k | e.g. ${shaderExamples[k]}")
        }
        println()
        println("vertex material opacity census:")
        for ((k, v) in vmOpacity.entries.sortedByDescending { it.value }) println("  $v  $k")
        println()
        println("top vertex material names:")
        for ((k, v) in vmNames.entries.sortedByDescending { it.value }.take(25)) println("  $v  '$k'")
        println()
        println("================ DEEP DIVES (CHINOOK / DOZER / TREE) ================")
        for (line in interesting) println(line)
    }

    /** Parse the SHADERS chunk payload as an array of 17-byte structs. */
    private fun parseShaders(mesh: W3dChunk, count: Int): List<Shader> {
        val chunk = mesh.child(SHADERS) ?: return emptyList()
        if (count <= 0) return emptyList()
        val structSize = chunk.dataSize / count
        val r = chunk.payloadReader()
        val raw = r.bytes(chunk.dataSize)
        val out = mutableListOf<Shader>()
        for (i in 0 until count) {
            val o = i * structSize
            if (o + 13 > raw.size) break
            fun u(off: Int) = raw[o + off].toInt() and 0xFF
            out += Shader(
                depthCompare = u(0), depthMask = u(1), colorMask = u(2),
                destBlend = u(3), fogFunc = u(4), priGradient = u(5),
                secGradient = u(6), srcBlend = u(7), texturing = u(8),
                detailColorFunc = u(9), detailAlphaFunc = u(10),
                shaderPreset = u(11), alphaTest = u(12)
            )
        }
        return out
    }
}

fun main(args: Array<String>) = AlphaCensusProbe.main(args)
