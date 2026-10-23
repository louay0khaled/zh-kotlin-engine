package com.louay.zhkotlin

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import zhe.big.BigArchive
import zhe.big.BigSource
import zhe.big.StreamedBigArchive
import zhe.map.ZhMap
import zhe.render3d.Animator
import zhe.render3d.HouseColor
import zhe.render3d.PlacedMesh
import zhe.render3d.RenderTexture
import zhe.render3d.RenderTri
import zhe.render3d.SceneBuilder
import zhe.render3d.TemplateModels
import zhe.render3d.TerrainBaker
import zhe.render3d.TerrainHeightfield
import zhe.render3d.TerrainTextureSet
import zhe.render3d.TextureLibrary
import zhe.render3d.W3dAnimation
import zhe.render3d.W3dAnimationExtractor
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dModel
import zhe.w3d.Vec3
import java.io.File
import kotlin.math.max
import kotlin.math.sqrt

/**
 * One displayable thing for the GL view: either a static triangle soup
 * (the Tundra scene) or an animated model (posed per frame through the
 * slice-8 [Animator]), plus the camera framing the probes used.
 */
class RenderPacket(
    val id: String,
    val label: String,
    val detail: String,
    val staticTris: List<RenderTri>,
    val model: W3dModel?,
    val anim: W3dAnimation?,
    val libraries: List<TextureLibrary>,
    val focusCenter: Vec3,
    val focusRadius: Float,
    val suggestedDistance: Float,
    val suggestedElevation: Float = 30f
) {
    val isAnimated: Boolean get() = model != null && anim != null

    @Volatile
    private var exclusions: Set<String>? = null

    fun modelTrianglesAt(frame: Float): List<RenderTri> {
        val m = model ?: return emptyList()
        val a = anim ?: return emptyList()
        val ex = exclusions ?: ModelTriangles.exclusions(m, libraries).also { exclusions = it }
        val placed = Animator.placedMeshesAt(m, a, frame)
        return ModelTriangles.fromPlaced(m, placed, libraries, ex)
    }
}

/**
 * Placed-mesh -> RenderTri conversion for models, mirroring the JVM
 * render probes (slice 6/8 rules): FX placeholder meshes are skipped,
 * house-color overlays render only when their texture resolves (or
 * when they are load-bearing surface), textures resolve through the
 * layered libraries in order, missing textures fall back to the
 * deterministic per-mesh flat color.
 */
object ModelTriangles {

    fun flatColor(name: String): Int {
        var h = 0
        for (c in name) h = h * 31 + c.code
        val r = 90 + (h and 0x3F)
        val g = 85 + ((h shr 6) and 0x3F)
        val b = 70 + ((h shr 12) and 0x1F)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun exclusions(model: W3dModel, libraries: List<TextureLibrary>): Set<String> {
        fun resolves(name: String): Boolean = libraries.any { it.resolve(name) != null }
        val fx = model.meshes.filter { mesh ->
            val pivotIdx = model.pivotOfMesh[mesh.fullName]
            val pivotName = pivotIdx?.let { model.pivots.getOrNull(it)?.name } ?: ""
            pivotName.contains("FX") || mesh.meshName.contains("FX")
        }.map { it.fullName }.toSet()
        val house = model.meshes.filter { mesh ->
            HouseColor.excludesFromRender(mesh) { name -> resolves(name) } &&
                !HouseColor.isLoadBearing(model, mesh)
        }.map { it.fullName }.toSet()
        return fx + house
    }

    fun fromPlaced(
        model: W3dModel,
        placed: List<PlacedMesh>,
        libraries: List<TextureLibrary>,
        exclude: Set<String>
    ): List<RenderTri> {
        val out = ArrayList<RenderTri>()
        for (pm in placed) {
            val mesh = pm.geometry
            if (mesh.fullName in exclude) continue
            val pos = pm.positions
            val nrm = pm.normals
            val uv = mesh.texcoords
            val meshTint = if (HouseColor.isHouseColorMesh(mesh)) HouseColor.DEFAULT_TINT else 0xFFFFFF
            val texCache = HashMap<Int, RenderTexture?>()
            fun texFor(t: Int): RenderTexture? {
                val idx = mesh.textureIndexForTriangle(t)
                if (idx < 0 || idx >= mesh.textureNames.size) return null
                return texCache.getOrPut(idx) {
                    val name = mesh.textureNames[idx]
                    libraries.firstNotNullOfOrNull { it.resolve(name) }
                }
            }
            for (t in 0 until mesh.triCount) {
                val i0 = mesh.triangles[t * 3]
                val i1 = mesh.triangles[t * 3 + 1]
                val i2 = mesh.triangles[t * 3 + 2]
                fun p(i: Int) = Vec3(pos[i * 3], pos[i * 3 + 1], pos[i * 3 + 2])
                fun n(i: Int): Vec3 {
                    if (nrm != null) return Vec3(nrm[i * 3], nrm[i * 3 + 1], nrm[i * 3 + 2])
                    return Vec3(0f, 0f, 1f)
                }
                val uvArr = if (uv != null) floatArrayOf(
                    uv[i0 * 2], uv[i0 * 2 + 1], uv[i1 * 2], uv[i1 * 2 + 1], uv[i2 * 2], uv[i2 * 2 + 1]
                ) else null
                out += RenderTri(p(i0), p(i1), p(i2), n(i0), n(i1), n(i2), uvArr, texFor(t), flatColor(mesh.fullName), meshTint)
            }
        }
        return out
    }
}

/**
 * Read access to the game's archives by lowercase basename, however they
 * are reached — a user-picked SAF tree or direct files (the owner's
 * all-files-access mode). The packets below consume only this surface.
 */
interface ArchiveSource {
    val fileCount: Int
    val bigCount: Int
    fun bigNames(): List<String>
    fun has(basename: String): Boolean
    fun read(basename: String): ByteArray?
    fun describe(): String

    /**
     * Open the named archive through the engine's unified [BigSource]
     * surface (slice 11). The default reads the whole file and parses it
     * in memory — the only route SAF allows, since content streams
     * cannot seek. Direct-file sources override this to stream the
     * archive from disk, so a 300 MB Textures.big costs only its index.
     * Returns null when the file is absent; throws on a malformed one.
     */
    fun openArchive(basename: String): BigSource? {
        val bytes = read(basename) ?: return null
        return BigArchive.parse(bytes)
    }
}

/** Read access to the user-picked SAF tree, indexed by lowercase basename. */
class SafTree(private val resolver: ContentResolver, private val treeUri: Uri) : ArchiveSource {
    val files: Map<String, Uri>

    init {
        val found = LinkedHashMap<String, Uri>()
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        walk(rootId, 0, found)
        files = found
    }

    private fun walk(docId: String, depth: Int, out: MutableMap<String, Uri>) {
        if (depth > 3 || out.size > 4000) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val childId = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                val mime = cursor.getString(2)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    walk(childId, depth + 1, out)
                } else {
                    out.putIfAbsent(
                        name.lowercase(),
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    )
                }
            }
        }
    }

    override val fileCount: Int get() = files.size
    override val bigCount: Int get() = files.keys.count { it.endsWith(".big") }
    override fun bigNames(): List<String> = files.keys.filter { it.endsWith(".big") }.sorted()
    override fun describe(): String = "SAF folder"

    override fun has(basename: String): Boolean = files.containsKey(basename.lowercase())

    override fun read(basename: String): ByteArray? {
        val uri = files[basename.lowercase()] ?: return null
        return resolver.openInputStream(uri)?.use { it.readBytes() }
    }
}

/**
 * Direct-file access (all-files permission): walks [root] recursively and
 * indexes every file by lowercase basename — the same merge semantics as
 * the SAF walk, so a game folder whose base-game archives live in a
 * subfolder (e.g. "zero hour/ZH_Generals") resolves in one scan.
 */
class FileTree(val root: File, maxDepth: Int = 5) : ArchiveSource {
    val files: Map<String, File>

    init {
        val found = LinkedHashMap<String, File>()
        val stack = ArrayDeque<Pair<File, Int>>()
        stack.add(root to 0)
        while (stack.isNotEmpty()) {
            val (dir, depth) = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (found.size > 20000) break
                if (child.isDirectory) {
                    if (depth < maxDepth && !child.name.startsWith(".")) stack.add(child to depth + 1)
                } else {
                    found.putIfAbsent(child.name.lowercase(), child)
                }
            }
        }
        files = found
    }

    override val fileCount: Int get() = files.size
    override val bigCount: Int get() = files.keys.count { it.endsWith(".big") }
    override fun bigNames(): List<String> = files.keys.filter { it.endsWith(".big") }.sorted()
    override fun describe(): String = "Files under ${root.absolutePath}"

    override fun has(basename: String): Boolean = files.containsKey(basename.lowercase())

    override fun read(basename: String): ByteArray? {
        val file = files[basename.lowercase()] ?: return null
        return try { file.readBytes() } catch (e: Exception) { null }
    }

    /** Streamed open: only the archive's header + index enter memory. */
    override fun openArchive(basename: String): BigSource? {
        val file = files[basename.lowercase()] ?: return null
        return StreamedBigArchive(file)
    }
}

object EngineLoader {

    private fun basename(path: String): String =
        path.replace('/', '\\').substringAfterLast('\\')

    /** The code-built verification archive, parsed by the real engine. */
    fun selfTestPacket(): RenderPacket {
        val arc = BigArchive.parse(SelfTestArchive.buildArchiveBytes())
        val w3dBytes = arc.extract(SelfTestArchive.W3D_ENTRY)!!
        val model = W3dGeometryExtractor.extract(SelfTestArchive.W3D_ENTRY, w3dBytes)
        val anim = W3dAnimationExtractor.extract(SelfTestArchive.W3D_ENTRY, w3dBytes).single()
        val library = TextureLibrary(arc)
        val (min, max) = model.placedBounds()
        val center = Vec3((min.x + max.x) / 2, (min.y + max.y) / 2, (min.z + max.z) / 2)
        val dx = max.x - min.x; val dy = max.y - min.y; val dz = max.z - min.z
        val radius = max(1f, sqrt(dx * dx + dy * dy + dz * dz) / 2f)
        return RenderPacket(
            id = "selftest",
            label = "Self-test (built-in, no game data)",
            detail = "Code-built BIG/W3D/DDS: dish spins, hull bobs — ${anim.numFrames} frames @ ${anim.frameRate}",
            staticTris = emptyList(),
            model = model, anim = anim,
            libraries = listOf(library),
            focusCenter = center, focusRadius = radius,
            suggestedDistance = radius * 2.6f
        )
    }

    /**
     * Load every packet the picked folder can support. Each packet is
     * attempted independently: a missing archive or an out-of-memory
     * on a huge one skips that packet with a logged reason instead of
     * taking the app down. Memory profile (slice 11): direct-file
     * sources stream every archive from disk — only headers, indexes
     * and extracted entries are ever in memory; the SAF fallback still
     * parses whole byte arrays, the only route content streams allow.
     */
    fun loadFromTree(
        resolver: ContentResolver,
        treeUri: Uri,
        iniExtractDir: File,
        log: (String) -> Unit
    ): List<RenderPacket> = loadFrom(SafTree(resolver, treeUri), iniExtractDir, log)

    fun loadFrom(
        source: ArchiveSource,
        iniExtractDir: File,
        log: (String) -> Unit
    ): List<RenderPacket> {
        val tree = source
        log("Scan: ${source.describe()} — ${source.fileCount} files, ${source.bigCount} .big: ${source.bigNames().joinToString(", ")}")
        val packets = mutableListOf<RenderPacket>()

        // Parsed archives are memoized for the whole load: the same file
        // (TexturesZH.big above all) is needed by several packets, and
        // re-reading + re-parsing a second copy is pure memory pressure.
        // Heavy one-shot archives are evicted as soon as their content has
        // been extracted, so the scene build does not hold them all at once.
        val arcCache = HashMap<String, BigSource?>()
        fun arc(basename: String): BigSource? {
            val key = basename.lowercase()
            if (arcCache.containsKey(key)) return arcCache[key]
            val parsed = try {
                tree.openArchive(basename)
            } catch (e: Exception) {
                log("$basename: parse failed (${e.message})")
                null
            }
            arcCache[key] = parsed
            return parsed
        }
        fun evictArc(basename: String) {
            // Call sites evict only once the archive's content has been
            // fully extracted and no other holder remains (see below).
            val removed = arcCache.remove(basename.lowercase())
            if (removed is StreamedBigArchive) {
                try {
                    removed.close()
                } catch (_: Exception) {
                    // Already closed / never opened cleanly — nothing to do.
                }
            }
        }

        // ---- Radar Van (animated model) ----
        // The Radar Van is a base-game unit: its model ships in W3D.big,
        // NOT in W3DZH.big (verified against the retail indexes). Search
        // the W3D archives in retail layering order (ZH over base).
        try {
            var modelArc: BigSource? = null
            var modelArcName = ""
            var entry: zhe.big.BigEntry? = null
            for (candidate in listOf("W3DZH.big", "W3D.big", "W3DEnglishZH.big")) {
                val a = arc(candidate) ?: continue
                val e = a.entries.firstOrNull {
                    basename(it.name).equals("UVRadarVan.w3d", ignoreCase = true)
                }
                if (e != null) {
                    modelArc = a; modelArcName = candidate; entry = e; break
                }
            }
            val libraries = mutableListOf<TextureLibrary>()
            arc("TexturesZH.big")?.let { libraries += TextureLibrary(it) }
            arc("Textures.big")?.let { libraries += TextureLibrary(it) }
            val foundArc = modelArc
            val foundEntry = entry
            if (foundArc != null && foundEntry != null && libraries.isNotEmpty()) {
                val bytes = foundArc.extract(foundEntry)
                val model = W3dGeometryExtractor.extract(foundEntry.name, bytes)
                val anim = W3dAnimationExtractor.extract(foundEntry.name, bytes).firstOrNull()
                val (min, max) = model.placedBounds()
                val center = Vec3((min.x + max.x) / 2, (min.y + max.y) / 2, (min.z + max.z) / 2)
                val dx = max.x - min.x; val dy = max.y - min.y; val dz = max.z - min.z
                val radius = max(1f, sqrt(dx * dx + dy * dy + dz * dz) / 2f)
                packets += RenderPacket(
                    id = "radarvan",
                    label = "GLA Radar Van (animated)",
                    detail = "UVRadarVan.W3D (from $modelArcName) — ${anim?.numFrames ?: 0} frames @ ${anim?.frameRate ?: 0}, ${model.meshes.size} meshes",
                    staticTris = emptyList(),
                    model = model, anim = anim,
                    libraries = libraries,
                    focusCenter = center, focusRadius = radius,
                    suggestedDistance = radius * 2.6f
                )
                log("Radar Van packet ready (model from $modelArcName)")
            } else {
                log("Radar Van: UVRadarVan.w3d not found in W3DZH.big / W3D.big / W3DEnglishZH.big, or no texture archive (found: ${tree.bigCount} .big files)")
            }
        } catch (e: OutOfMemoryError) {
            log("Radar Van skipped: out of memory loading its archives")
        } catch (e: Exception) {
            log("Radar Van failed: ${e.message}")
        }

        // ---- Tournament Tundra (3D scene) ----
        try {
            var maps = arc("MapsZH.big")
            var inizh = arc("INIZH.big")
            val w3dList = mutableListOf<BigSource>()
            arc("W3DZH.big")?.let { w3dList += it }
            arc("W3D.big")?.let { w3dList += it }
            var texArcs = mutableListOf<BigSource>()
            for (n in listOf("TexturesZH.big", "TerrainZH.big", "Terrain.big")) arc(n)?.let { texArcs += it }
            val libraries = mutableListOf<TextureLibrary>()
            arc("TexturesZH.big")?.let { libraries += TextureLibrary(it) }
            arc("Textures.big")?.let { libraries += TextureLibrary(it) }
            if (maps != null && inizh != null && w3dList.isNotEmpty() && texArcs.isNotEmpty() && libraries.isNotEmpty()) {
                val inizhArc = inizh!!
                val mapEntry = maps!!.entries.first {
                    basename(it.name).equals("Tournament Tundra.map", ignoreCase = true)
                }
                val map = ZhMap.parse(maps!!.extract(mapEntry))
                // The map is parsed; the 40 MB archive bytes can go before
                // the heavy phases start.
                evictArc("MapsZH.big"); maps = null
                val hm = map.heightMap!!
                val heightfield = TerrainHeightfield.fromHeightMap(hm)
                var texSet: TerrainTextureSet? = TerrainTextureSet(texArcs, inizhArc)
                val bake = TerrainBaker.bake(map.blendTile!!, texSet!!, pixelsPerCell = 4)
                val terrainTris = heightfield.buildTriangles(bake.atlas)
                // The bake consumed the terrain archives (the largest files
                // in the game). Release them before model extraction peaks.
                texSet = null
                texArcs = mutableListOf()
                evictArc("TerrainZH.big"); evictArc("Terrain.big")
                extractIni(inizhArc, iniExtractDir)
                evictArc("INIZH.big"); inizh = null
                val models = TemplateModels.load(iniExtractDir)
                val scene = SceneBuilder.build(map, heightfield, terrainTris, models, w3dList, libraries)
                val w = hm.width * TerrainHeightfield.CELL_WORLD
                val h = hm.height * TerrainHeightfield.CELL_WORLD
                val center = Vec3(w / 2f, h / 2f, 110f)
                val radius = sqrt(w * w + h * h) / 2f
                packets += RenderPacket(
                    id = "tundra",
                    label = "Tournament Tundra (3D scene)",
                    detail = "${scene.placed.size} objects placed, ${scene.triangles.size} triangles (terrain ${scene.terrainTriangleCount})",
                    staticTris = scene.triangles,
                    model = null, anim = null,
                    // Static packet: its triangles are already textured, so
                    // it must not pin the texture archives for its lifetime
                    // (the animated packet keeps its own library refs).
                    libraries = emptyList(),
                    focusCenter = center, focusRadius = radius,
                    suggestedDistance = radius * 1.05f,
                    suggestedElevation = 44f
                )
                log("Tundra packet ready: ${scene.placed.size} objects placed")
            } else {
                log("Tundra needs MapsZH.big + INIZH.big + W3D(ZH).big + terrain/textures archives")
            }
        } catch (e: OutOfMemoryError) {
            log("Tundra skipped: out of memory loading its archives")
        } catch (e: Exception) {
            log("Tundra failed: ${e.message}")
        }

        return packets
    }

    /** Flatten INIZH.big's .ini entries into [dir] in the out/extract layout TemplateModels expects. */
    private fun extractIni(inizh: BigSource, dir: File) {
        val existing = dir.listFiles { f -> f.name.endsWith(".ini", ignoreCase = true) }?.size ?: 0
        if (existing >= 100) return
        dir.mkdirs()
        for (entry in inizh.entries) {
            if (!entry.name.endsWith(".ini", ignoreCase = true)) continue
            val flat = entry.name.replace('\\', '_').replace('/', '_')
            val outFile = File(dir, flat)
            if (!outFile.exists()) outFile.writeBytes(inizh.extract(entry))
        }
    }
}
