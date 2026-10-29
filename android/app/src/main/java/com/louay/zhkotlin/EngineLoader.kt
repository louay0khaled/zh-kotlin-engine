package com.louay.zhkotlin

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import zhe.big.BigArchive
import zhe.big.BigSource
import zhe.big.StreamedBigArchive
import zhe.fx.FxListDb
import zhe.fx.FxReferences
import zhe.fx.FxWorld
import zhe.fx.ParticleSystemDb
import zhe.game.GameSession
import zhe.ini.IniParser
import zhe.map.ZhMap
import zhe.render3d.Animator
import zhe.render3d.HouseColor
import zhe.render3d.ModelRenderData
import zhe.render3d.PlacedMesh
import zhe.render3d.RenderTexture
import zhe.render3d.RenderTri
import zhe.render3d.SceneBuilder
import zhe.render3d.SceneCache
import zhe.render3d.TemplateModels
import zhe.render3d.TerrainBaker
import zhe.render3d.TerrainHeightfield
import zhe.render3d.TerrainTextureSet
import zhe.render3d.Skinner
import zhe.render3d.TemplateConditionStates
import zhe.render3d.TextureLibrary
import zhe.render3d.UnitRig
import zhe.render3d.W3dAnimation
import zhe.render3d.W3dAnimationExtractor
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dModel
import zhe.render3d.buildModelRenderData
import zhe.sim.IniPatchLayer
import zhe.sim.PassabilityGrid
import zhe.sim.SimWorld
import zhe.sim.TemplateDb
import zhe.sim.TemplateStore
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
                out += RenderTri(p(i0), p(i1), p(i2), n(i0), n(i1), n(i2), uvArr, texFor(t), flatColor(mesh.fullName), meshTint, twoSided = mesh.twoSided)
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
     * Short human-readable origin of ONE archive for the status report
     * (slice 12 diagnosis rule: a pasted status must show which folder
     * every used archive came from). The default is the source's own
     * description; layered sources name the owning side.
     */
    fun originOf(basename: String): String = describe()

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
        val foundDepth = HashMap<String, Int>()
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        walk(rootId, 0, found, foundDepth)
        files = found
    }

    private fun walk(
        docId: String,
        depth: Int,
        out: MutableMap<String, Uri>,
        outDepth: MutableMap<String, Int>
    ) {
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
                    walk(childId, depth + 1, out, outDepth)
                } else {
                    // Slice 26: same deterministic collision rule as
                    // FileTree — shallowest wins, URI order breaks
                    // ties (see the FileTree walk).
                    val key = name.lowercase()
                    val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    val prev = out[key]
                    if (prev == null || depth < outDepth.getValue(key) ||
                        (depth == outDepth.getValue(key) && uri.toString() < prev.toString())
                    ) {
                        out[key] = uri
                        outDepth[key] = depth
                    }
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
 * the SAF walk, so a game folder whose archives live in a subfolder
 * resolves in one scan.
 */
class FileTree(val root: File, maxDepth: Int = 5) : ArchiveSource {
    val files: Map<String, File>

    init {
        val found = LinkedHashMap<String, File>()
        val foundDepth = HashMap<String, Int>()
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
                    // Slice 26 (old-port adoption 4, scoped): a
                    // basename collision inside one tree is resolved
                    // DETERMINISTICALLY — the shallowest file (closest
                    // to the game root, where the retail archives
                    // live) wins, path order breaks ties — instead of
                    // whichever file the filesystem walk happened to
                    // visit first. (The ZH game root also contains the
                    // classic game's subfolder, whose same-named
                    // archives must never shadow the ZH copies here;
                    // across trees, LayeredSource's ZH-first rule
                    // governs.)
                    val key = child.name.lowercase()
                    val prev = found[key]
                    if (prev == null || depth < foundDepth.getValue(key) ||
                        (depth == foundDepth.getValue(key) && child.absolutePath < prev.absolutePath)
                    ) {
                        found[key] = child
                        foundDepth[key] = depth
                    }
                }
            }
        }
        files = found
    }

    override val fileCount: Int get() = files.size
    override val bigCount: Int get() = files.keys.count { it.endsWith(".big") }
    override fun bigNames(): List<String> = files.keys.filter { it.endsWith(".big") }.sorted()
    override fun describe(): String = "Files under ${root.absolutePath}"
    override fun originOf(basename: String): String = "files: ${root.absolutePath}"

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

/**
 * Slice 12: the two game folders layered as one archive surface — the
 * owner keeps Zero Hour and the classic base game in SEPARATE folders.
 * Lookup consults the ZH side first, so when both folders hold the same
 * basename the ZH copy wins (the retail layering: ZH shadows the base
 * game), and the per-type search orders the loader already uses
 * (W3DZH.big → W3D.big → W3DEnglishZH.big, ...) simply run across the
 * union. Either side may be null (folder not picked/found).
 */
class LayeredSource(
    val zh: ArchiveSource?,
    val classic: ArchiveSource?
) : ArchiveSource {
    override val fileCount: Int get() = (zh?.fileCount ?: 0) + (classic?.fileCount ?: 0)
    override val bigCount: Int get() = (zh?.bigCount ?: 0) + (classic?.bigCount ?: 0)

    override fun bigNames(): List<String> =
        ((zh?.bigNames() ?: emptyList()) + (classic?.bigNames() ?: emptyList())).distinct().sorted()

    override fun has(basename: String): Boolean =
        zh?.has(basename) == true || classic?.has(basename) == true

    /** The side that serves [basename] under the layering rule (ZH first). */
    private fun ownerOf(basename: String): ArchiveSource? = when {
        zh?.has(basename) == true -> zh
        classic?.has(basename) == true -> classic
        else -> null
    }

    override fun read(basename: String): ByteArray? = ownerOf(basename)?.read(basename)

    override fun openArchive(basename: String): BigSource? = ownerOf(basename)?.openArchive(basename)

    override fun originOf(basename: String): String = when {
        zh?.has(basename) == true -> "ZH folder"
        classic?.has(basename) == true -> "Classic folder"
        else -> "not found in either folder"
    }

    override fun describe(): String =
        "ZH: ${zh?.describe() ?: "not set"} | Classic: ${classic?.describe() ?: "not set"}"
}

/**
 * Everything a playable match needs (slice 12): the live [GameSession],
 * the static scene triangles for the map (terrain + placed objects —
 * the same soup the Tundra viewer packet shows), the heightfield for
 * grounding/picking, and a lazy per-template model resolver for the
 * dynamic units. The W3D archives and texture libraries stay referenced
 * for the bundle's lifetime so models resolve on first use; streamed
 * archives make that cheap (indexes only).
 */
/**
 * Slice 26 memory headroom — the per-match-load cache budget, set by
 * the owner's order: «خليه ياخذ 2 جيجا ذاكرة لكل تحميل» (let it take
 * 2 GB of memory per load). The combined ceilings:
 *  - ZhGlView's GL texture LRU: 1 GiB byte cap (was 128 MiB);
 *  - [MODEL_CACHE_CAP]: 2,048 model entries (was 256);
 *  - [PART_CACHE_CAP]: 4,096 part entries (was 512).
 * All three are CEILINGS, not reservations: every cache fills only as
 * the match actually resolves assets, and the existing LRU eviction
 * (the GL cache's eviction calls glDeleteTextures; bundles are
 * discarded whole when a match ends) stays in force, so a device
 * that grants less heap degrades instead of dying. The
 * manifest's android:largeHeap="true" requests the maximum heap the
 * device grants — the ceilings are ours, the actual grant is the
 * system's; the app may use up to ~2 GB when the device allows it.
 */
private const val MODEL_CACHE_CAP = 2048
private const val PART_CACHE_CAP = 4096
private const val SKIN_POSE_CACHE_CAP = 512

/**
 * Slice 30 (D8): the planner geometry key of one skinned pose —
 * "skin:<template>|<animation>|<frame>|<loop>". A pose is static
 * geometry (uploaded once, instanced per entity), which is what
 * takes skinned units off the per-frame triangle soup.
 */
fun skinGeometryKey(templateName: String, animName: String, frameInt: Int, loop: Boolean): String =
    "skin:$templateName|${animName.lowercase()}|$frameInt|$loop"

/**
 * Parity integration: the FX layer's data for one INI fingerprint —
 * the particle-system and FXList databases, the per-weapon FireFX /
 * detonation chains and the per-template Death/Damage FX chains
 * (resolved once through [FxReferences] over the Weapon/Object
 * blocks), and the condition-state tables the renderer swaps models
 * through. Built from the INI archive's own bytes alongside the
 * template load and retained per fingerprint like it; everything
 * here is presentation data — the kernel never sees it.
 */
class FxAssets(
    val particleDb: ParticleSystemDb,
    val fxListDb: FxListDb,
    /** Weapon name (lowercase) -> its FireFX list names, in authored order. */
    val weaponFireFx: Map<String, List<String>>,
    /** Weapon name (lowercase) -> its ProjectileDetonationFX list names. */
    val weaponDetonationFx: Map<String, List<String>>,
    /** Template name (lowercase) -> its DeathFX list names. */
    val templateDeathFx: Map<String, List<String>>,
    /** Template name (lowercase) -> its DamageFX list names. */
    val templateDamageFx: Map<String, List<String>>,
    val conditionStates: TemplateConditionStates
) {
    /** A fresh, empty FX world for one match (emitters are match state, never shared). */
    fun newWorld(seed: Long): FxWorld = FxWorld(particleDb, fxListDb, seed)
}

/**
 * Slice 28: one template's skinning assets — the skin model joined
 * with its skeleton (see [Skinner.withSkeleton]) and every
 * animation the template's condition states reference, resolved to
 * its own W3D file (the census convention: one animation per file,
 * the file named after the animation). Animation lookup is by
 * lowercase animation name.
 */
class SkinAssets(
    /** The skin model with the skeleton's hierarchy + fixups joined in. */
    val model: W3dModel,
    /** The texture libraries the model's render data builds through (the bundle's own chain). */
    val libraries: List<TextureLibrary>,
    /** The base model's tree-texture override, if any (mirrors the rigid path). */
    val treeTextureName: String?,
    /** Lowercase animation name -> decoded animation for this template's skeleton. */
    val animations: Map<String, W3dAnimation>
) {
    fun animation(name: String?): W3dAnimation? =
        name?.substringAfterLast('.')?.lowercase()?.let { animations[it] }
}

class GameBundle(
    val session: GameSession,
    val staticTris: List<RenderTri>,
    val heightfield: TerrainHeightfield,
    /** Full-grid world offset of the sim's playable origin (the map border, in world units). */
    val borderWorld: Float,
    val focusCenter: Vec3,
    val focusRadius: Float,
    /** The human base anchor in full-grid world coordinates — the camera starts here. */
    val humanStartWorld: Vec3,
    private val models: TemplateModels,
    private val w3dArchives: List<BigSource>,
    private val libraries: List<TextureLibrary>,
    /** Slice 18: the match title the game screen shows (e.g. "Skirmish — Alpine Assault"). */
    val matchTitle: String = "Skirmish — Tournament Tundra",
    /** Slice 18: the match subtitle the game screen shows (e.g. "China (you) vs GLA (AI) — from scratch"). */
    val matchDetail: String = "America (you) vs GLA (AI)",
    /** Parity integration: FX data + condition states for this match's INI layer (null = FX off). */
    val fxAssets: FxAssets? = null,
    /** Parity integration: the original ControlBar's assets (null = bar not built). */
    val controlBar: ControlBarAssets? = null
) {
    /**
     * Phase 1: LRU bounds for the two re-resolvable caches below.
     * A match fields at most a few hundred distinct templates (the
     * full template census is ~1,870), so these caps
     * sit far above any real working set — they are runaway bounds,
     * not working-set limits. [extractedCache] and [rigCache] are
     * deliberately NOT capped: the pose composer reads them for
     * every articulated entity on every frame (GameActivity's
     * rigFor/model3dFor calls), so evicting them would re-decode W3D
     * files on the per-frame path; they are bounded by the distinct
     * templates one match actually fields, and the whole bundle is
     * discarded when the match ends.
     *
     * Slice 26 (owner's headroom order: «خليه ياخذ 2 جيجا ذاكرة لكل
     * تحميل» — let it take 2 GB per load): both caps raised to the
     * combined-budget values declared above ([MODEL_CACHE_CAP] /
     * [PART_CACHE_CAP]). The manifest already requests
     * android:largeHeap="true", so the heap was never the binding
     * limit — these conservative caps were. The raised ceilings let
     * a big match hold its whole working set resident instead of
     * re-resolving evicted models, while eviction still bounds a
     * runaway.
     */
    private val modelCacheCap = MODEL_CACHE_CAP
    private val partCacheCap = PART_CACHE_CAP

    /** Drop least-recently-used entries until [map] fits [cap] (the map must be access-ordered). */
    private fun <K, V> evictDownTo(map: LinkedHashMap<K, V>, cap: Int) {
        val it = map.entries.iterator()
        while (map.size > cap && it.hasNext()) {
            it.next()
            it.remove()
        }
    }

    /**
     * Phase 1: access-ordered + capped (see [modelCacheCap]).
     * Eviction is provably safe here: [resolveModel] is a pure
     * rebuild from the archives and texture libraries, which the
     * bundle retains for its whole lifetime; callers treat the data
     * as read-only (bounds reads + GL uploads), and the rebuild
     * resolves the SAME RenderTexture instances through
     * TextureLibrary's name cache, so the GL texture cache stays
     * coherent across a rebuild.
     */
    private val modelCache = LinkedHashMap<String, ModelRenderData?>(32, 0.75f, true)

    /** Model-space render data for a template, resolved once and cached (null when it has no renderable model). */
    fun modelFor(templateName: String): ModelRenderData? = synchronized(modelCache) {
        if (modelCache.containsKey(templateName)) return modelCache[templateName]
        val data = resolveModel(templateName)
        modelCache[templateName] = data
        evictDownTo(modelCache, modelCacheCap)
        data
    }

    private fun resolveModel(templateName: String): ModelRenderData? {
        val ex = extractedModel(templateName) ?: return null
        val ref = models.baseModelOf(templateName) ?: return null
        val data = buildModelRenderData(ex.model, libraries, ref.treeTextureName)
        return if (data.completeMeshCount == 0) null else data
    }

    /** The template's base (default-state) W3D model name, for condition-state comparison. */
    fun baseModelNameOf(templateName: String): String? = models.baseModelOf(templateName)?.modelName

    private val stateModelCache = HashMap<String, ModelRenderData?>()

    /**
     * Parity integration: render data for an arbitrary W3D model NAME
     * (a condition-state variant like AVHUMMER_D), resolved through
     * the same archive + texture-library chain as template models.
     * Null when the model file is absent or has no complete mesh —
     * callers fall back to the base model.
     */
    fun modelForModelName(modelName: String): ModelRenderData? = synchronized(stateModelCache) {
        if (stateModelCache.containsKey(modelName)) return stateModelCache[modelName]
        val found = w3dArchives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, modelName) }
        val data = if (found == null) {
            null
        } else {
            try {
                val model = W3dGeometryExtractor.extract(found.first, found.second)
                buildModelRenderData(model, libraries, null)
                    .takeIf { it.completeMeshCount > 0 }
            } catch (e: Exception) {
                null
            }
        }
        stateModelCache[modelName] = data
        data
    }

    private val particleTextureCache = HashMap<String, RenderTexture?>()

    /** A particle template's texture by authored file name (e.g. "EXSmoke.tga"), via the model texture libraries. */
    fun particleTexture(textureName: String): RenderTexture? = synchronized(particleTextureCache) {
        if (particleTextureCache.containsKey(textureName)) return particleTextureCache[textureName]
        val tex = libraries.firstNotNullOfOrNull { it.resolve(textureName) }
        particleTextureCache[textureName] = tex
        tex
    }

    // ------------------------------------------------------------ slice 16: rigs + part geometry

    /** One extracted model file: its archive entry name, raw bytes (for the animation extractor) and decoded model. */
    private class ExtractedModel(val entryName: String, val bytes: ByteArray, val model: W3dModel)

    /**
     * Phase 1: deliberately uncapped (see [modelCacheCap] for the
     * reasoning) — read on the per-frame pose path via [model3dFor],
     * so eviction would re-decode W3D mid-match; bounded by the
     * distinct templates the match fields and dropped with the bundle.
     */
    private val extractedCache = HashMap<String, ExtractedModel?>()

    /**
     * The template's extracted W3D model, decoded once and retained
     * for the bundle's lifetime: slice 16's pose composition reads
     * the pivot hierarchy every frame, so (unlike slice 12-15, which
     * could drop the model after building triangles) the model is
     * part of the working set now. Models are metadata-small (pivots
     * + mesh arrays); the archives behind them stay streamed.
     */
    private fun extractedModel(templateName: String): ExtractedModel? = synchronized(extractedCache) {
        if (extractedCache.containsKey(templateName)) return extractedCache[templateName]
        val ref = models.baseModelOf(templateName)
        val found = ref?.let { r ->
            w3dArchives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, r.modelName) }
        }
        val ex = if (found == null) {
            null
        } else {
            try {
                ExtractedModel(found.first, found.second, W3dGeometryExtractor.extract(found.first, found.second))
            } catch (e: Exception) {
                null
            }
        }
        extractedCache[templateName] = ex
        ex
    }

    /** The extracted W3D model behind a template (slice-16 pose composition), or null. */
    fun model3dFor(templateName: String): W3dModel? = extractedModel(templateName)?.model

    /** Phase 1: deliberately uncapped, same reasoning as [extractedCache] — read per frame via [rigFor]. */
    private val rigCache = HashMap<String, UnitRig?>()

    /** The template's animation rig (slice 16), built once and cached; null when it has no model. */
    fun rigFor(templateName: String): UnitRig? = synchronized(rigCache) {
        if (rigCache.containsKey(templateName)) return rigCache[templateName]
        val rig = buildRig(templateName)
        rigCache[templateName] = rig
        rig
    }

    private fun buildRig(templateName: String): UnitRig? {
        val ex = extractedModel(templateName) ?: return null
        val anims = try {
            W3dAnimationExtractor.extract(ex.entryName, ex.bytes)
        } catch (e: Exception) {
            emptyList()
        }
        // The rig's clip is the model file's OWN animation for this
        // hierarchy (measured: at most one exists per vehicle
        // hierarchy); an exact name match wins when several qualify.
        val clip = anims
            .filter { it.hierarchyName.equals(ex.model.hierarchyName, ignoreCase = true) && it.channels.isNotEmpty() }
            .sortedByDescending { it.name.equals(ex.model.hierarchyName, ignoreCase = true) }
            .firstOrNull()
        return UnitRig.build(ex.model, clip)
    }

    /**
     * Phase 1: access-ordered + capped (see [partCacheCap]) on the
     * same proof as [modelCache]: [buildPartData] is a pure rebuild
     * from the retained rig + extracted model + libraries, and the
     * GL side re-uploads from the rebuilt data exactly as it did on
     * first resolve.
     */
    private val partCache = LinkedHashMap<String, ModelRenderData?>(32, 0.75f, true)

    /**
     * Geometry for one planner key: a plain template name resolves
     * the whole bind-pose model (the slice-14 path); a slice-16 part
     * key ("template#body" / "template#part<pivot>") resolves that
     * rig part's static geometry — its meshes only, still in bind
     * model space; the composer's delta matrix moves them per frame.
     */
    /** Slice 30 (D8): posed skinned geometry, access-ordered + capped like [partCache]. */
    private val skinPoseCache = LinkedHashMap<String, ModelRenderData?>(32, 0.75f, true)

    fun geometryFor(key: String): ModelRenderData? {
        // Slice 30 (D8): a skinned pose key resolves the posed
        // model-space render data for (template, animation, frame) —
        // the same construction the old overlay path rebuilt per
        // snapshot, now produced once per pose and instanced.
        if (key.startsWith("skin:")) return synchronized(skinPoseCache) {
            if (skinPoseCache.containsKey(key)) return skinPoseCache[key]
            val data = buildSkinPoseData(key)
            skinPoseCache[key] = data
            evictDownTo(skinPoseCache, SKIN_POSE_CACHE_CAP)
            data
        }
        // Parity integration: a condition-state model ("cs:<W3D model
        // name>") resolves by model name, not by template.
        if (key.startsWith("cs:")) return modelForModelName(key.substring(3))
        val hash = key.indexOf('#')
        if (hash < 0) return modelFor(key)
        return synchronized(partCache) {
            if (partCache.containsKey(key)) return partCache[key]
            val data = buildPartData(key.substring(0, hash), key.substring(hash + 1))
            partCache[key] = data
            evictDownTo(partCache, partCacheCap)
            data
        }
    }

    /** Slice 30 (D8): parse a "skin:" key and build its posed render data. */
    private fun buildSkinPoseData(key: String): ModelRenderData? {
        val parts = key.substring(5).split('|')
        if (parts.size != 4) return null
        val assets = skinAssetsFor(parts[0]) ?: return null
        val anim = assets.animation(parts[1]) ?: return null
        val frame = parts[2].toIntOrNull() ?: return null
        val loop = parts[3] == "true"
        val placed = Skinner.placedMeshesSkinned(assets.model, anim, frame.toFloat(), loop)
        val data = buildModelRenderData(
            assets.model, assets.libraries, assets.treeTextureName,
            placedOverride = placed
        )
        return if (data.completeMeshCount == 0) null else data
    }

    private fun buildPartData(templateName: String, selector: String): ModelRenderData? {
        val rig = rigFor(templateName) ?: return null
        val part = when {
            selector == "body" -> rig.bodyPart
            selector.startsWith("part") ->
                rig.movingParts.firstOrNull { it.pivotIndex == selector.drop(4).toIntOrNull() }
            else -> null
        } ?: return null
        val ex = extractedModel(templateName) ?: return null
        val ref = models.baseModelOf(templateName) ?: return null
        val data = buildModelRenderData(
            ex.model, libraries, ref.treeTextureName,
            onlyMeshes = part.meshNames
        )
        return if (data.completeMeshCount == 0) null else data
    }

    // ------------------------------------------------------------ slice 28: skinning assets

    private val skinCache = HashMap<String, SkinAssets?>()

    /**
     * The template's skinning assets, or null when the template is
     * not a skinned model (the overwhelming majority — vehicles and
     * structures take the rigid instanced path). A template
     * qualifies when its base model carries decodable vertex
     * influences AND a skeleton resolves: the skeleton's name comes
     * from the template's own condition-state animation references
     * (the part before the dot — the INI names it explicitly), with
     * the measured *_SKN -> *_SKL sibling convention as fallback
     * (62 of 75 skin files have the sibling; the rest are named by
     * their states). Animations resolve one file per animation
     * name, filtered to this skeleton's hierarchy.
     */
    fun skinAssetsFor(templateName: String): SkinAssets? = synchronized(skinCache) {
        if (skinCache.containsKey(templateName)) return skinCache[templateName]
        val built = buildSkinAssets(templateName)
        skinCache[templateName] = built
        built
    }

    private fun buildSkinAssets(templateName: String): SkinAssets? {
        val states = fxAssets?.conditionStates ?: return null
        val ex = extractedModel(templateName) ?: return null
        if (!Skinner.hasSkinnedMeshes(ex.model)) return null
        val templateStates = states.statesOf(templateName)
        // Every animation reference this template declares, in
        // authored order (state animations + idle animations).
        val refs = LinkedHashSet<String>()
        for (s in templateStates) {
            s.animationName?.let { refs += it }
            for (idle in s.idleAnimations) refs += idle.animationName
        }
        val skeletonName = refs.firstOrNull()?.substringBeforeLast('.')
            ?: models.baseModelOf(templateName)?.modelName?.replace(
                Regex("(?i)_SKN$"), "_SKL"
            )
            ?: return null
        val skelFound = w3dArchives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, skeletonName) }
            ?: return null
        val skeleton = try {
            W3dGeometryExtractor.extract(skelFound.first, skelFound.second)
        } catch (e: Exception) {
            null
        } ?: return null
        if (skeleton.pivots.isEmpty()) return null
        val joined = Skinner.withSkeleton(ex.model, skeleton)
        val animations = HashMap<String, W3dAnimation>()
        for (ref in refs) {
            val animName = ref.substringAfterLast('.')
            val found = w3dArchives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, animName) }
                ?: continue
            val decoded = try {
                W3dAnimationExtractor.extract(found.first, found.second)
            } catch (e: Exception) {
                emptyList()
            }
            for (a in decoded) {
                if (a.hierarchyName.equals(skeleton.hierarchyName, ignoreCase = true) &&
                    a.name.equals(animName, ignoreCase = true)
                ) {
                    animations[a.name.lowercase()] = a
                }
            }
        }
        if (animations.isEmpty()) return null
        val ref2 = models.baseModelOf(templateName)
        return SkinAssets(joined, libraries, ref2?.treeTextureName, animations)
    }
}

object EngineLoader {

    private fun basename(path: String): String =
        path.replace('/', '\\').substringAfterLast('\\')

    /**
     * Run [block], logging its start and its elapsed seconds. On a phone
     * these per-phase timings ARE the diagnosis when a load feels stuck:
     * the last "…" line without a "✓" is the step that is still running.
     */
    private fun <T> timed(log: (String) -> Unit, step: String, block: () -> T): T {
        log("… $step")
        val t0 = System.currentTimeMillis()
        val result = block()
        val secs = (System.currentTimeMillis() - t0) / 1000.0
        log("✓ $step — ${String.format(java.util.Locale.US, "%.1f", secs)}s")
        return result
    }

    private var templatesCacheKey: String? = null
    private var templatesCache: TemplateStore.Loaded? = null

    /**
     * Slice 26: the parsed template layer ([TemplateDb] +
     * [TemplateModels] + the patch census counts) for one source
     * fingerprint — the load audit's dominant cost, attacked three
     * ways: parsed at most once per process (retained across
     * matches), restored from the [TemplateStore] binary cache on a
     * cold process instead of re-parsing ~550k lines of INI text,
     * and the Community Patch layer itself parsed only on a store
     * miss (its 2,269 documents were re-parsed on every match even
     * though the resolution cannot change within a fingerprint).
     * Any failure of the binary path degrades to the full parse,
     * and a successful parse re-writes the binary entry.
     */
    private fun templates(
        fingerprint: String,
        inizhArc: BigSource,
        patchArc: BigSource?,
        cacheDir: File,
        log: (String) -> Unit
    ): TemplateStore.Loaded {
        val cached = templatesCache
        if (cached != null && templatesCacheKey == fingerprint) return cached
        val cacheFile = File(cacheDir, "templates.bin")
        TemplateStore.load(cacheFile, fingerprint)?.let { restored ->
            log("Template data: binary cache hit — INI text parse skipped")
            templatesCache = restored
            templatesCacheKey = fingerprint
            return restored
        }
        val patchLayer = patchArc?.let { arc ->
            timed(log, "parse Community Patch INI layer") { IniPatchLayer.fromArchive(arc) }
        }
        // Slice 26 (old-port adoption 3): on a store miss the INI
        // corpus parses directly from the INI archive's bytes — no
        // extract-to-disk roundabout in the load path.
        val db = timed(log, "load INI data (TemplateDb)") {
            TemplateDb.loadFromArchive(inizhArc, patchLayer)
        }
        val models = timed(log, "resolve template models (TemplateModels)") {
            TemplateModels.loadFromArchive(inizhArc, patchLayer?.patchObjectDocs ?: emptyList())
        }
        val loaded = TemplateStore.Loaded(
            db, models,
            patchLayer?.totalIniEntries ?: 0,
            patchLayer?.consumedIniEntries ?: 0
        )
        try {
            TemplateStore.save(cacheFile, fingerprint, loaded)
        } catch (e: Exception) {
            log("Template data: binary cache write failed (${e.message})")
        }
        templatesCache = loaded
        templatesCacheKey = fingerprint
        return loaded
    }

    private var fxAssetsCacheKey: String? = null
    private var fxAssetsCache: FxAssets? = null

    /**
     * Parity integration: the FX layer for one INI fingerprint,
     * retained per process like the template layer (its Object-doc
     * parse happens once, not per match). Parsed straight from the
     * INI archive's bytes, mirroring [TemplateDb.loadFromArchive]'s
     * entry selection; the Community Patch layer is NOT applied to
     * these presentation tables (retail route) — a declared limit.
     * Any failure degrades to null (FX off), never a failed match.
     */
    private fun fxAssets(
        fingerprint: String,
        inizhArc: BigSource,
        log: (String) -> Unit
    ): FxAssets? {
        if (fxAssetsCacheKey == fingerprint) return fxAssetsCache
        val built = try {
            timed(log, "load FX data (particles + FXList + condition states)") {
                fun flat(name: String): String = name.replace('\\', '_').replace('/', '_')
                val iniEntries = inizhArc.entries
                    .filter { it.name.endsWith(".ini", ignoreCase = true) }
                    .sortedBy { flat(it.name) }
                fun docOf(name: String) =
                    iniEntries.firstOrNull { flat(it.name).equals(name, ignoreCase = true) }
                        ?.let { IniParser.parse(inizhArc.extract(it)) }
                val particleDb = ParticleSystemDb.fromDocuments(
                    listOfNotNull(docOf("Data_INI_ParticleSystem.ini"))
                )
                val fxListDb = FxListDb.fromDocuments(
                    listOfNotNull(docOf("Data_INI_FXList.ini"))
                )
                val objectDocs = ArrayList<zhe.ini.IniDocument>()
                docOf("Data_INI_Default_Object.ini")?.let { objectDocs += it }
                iniEntries.filter { flat(it.name).startsWith("Data_INI_Object", ignoreCase = true) }
                    .forEach { e -> try { objectDocs += IniParser.parse(inizhArc.extract(e)) } catch (x: Exception) { } }
                // Weapon chains: FireFX (muzzle) + ProjectileDetonationFX.
                val weaponFire = HashMap<String, List<String>>()
                val weaponDetonation = HashMap<String, List<String>>()
                docOf("Data_INI_Weapon.ini")?.let { weaponDoc ->
                    for (b in weaponDoc.blocks("Weapon")) {
                        val name = b.name?.trim()?.lowercase() ?: continue
                        val scan = FxReferences.scan(b, fxListDb)
                        weaponFire[name] = scan.filter { it.first.contains("FIRE", ignoreCase = true) }.map { it.second }
                        weaponDetonation[name] =
                            scan.filter { it.first.contains("DETONATION", ignoreCase = true) }.map { it.second }
                    }
                }
                // Template chains: DeathFX + DamageFX from the Object blocks.
                val death = HashMap<String, List<String>>()
                val damage = HashMap<String, List<String>>()
                for (doc in objectDocs) {
                    for (b in doc.blocks("Object")) {
                        val name = b.name?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.lowercase() ?: continue
                        val scan = FxReferences.scan(b, fxListDb)
                        val d = scan.filter { it.first.contains("DEATH", ignoreCase = true) }.map { it.second }
                        val g = scan.filter { it.first.contains("DAMAGE", ignoreCase = true) }.map { it.second }
                        if (d.isNotEmpty()) death[name] = d
                        if (g.isNotEmpty()) damage[name] = g
                    }
                }
                val states = TemplateConditionStates.fromDocuments(objectDocs)
                log(
                    "FX data: ${particleDb.names.size} particle systems, " +
                        "${weaponFire.size} weapon chains, ${death.size} death chains, " +
                        "${states.templateCount} condition-state templates"
                )
                FxAssets(particleDb, fxListDb, weaponFire, weaponDetonation, death, damage, states)
            }
        } catch (e: Exception) {
            log("FX data: UNAVAILABLE (${e.message}) — match plays without particle FX")
            null
        }
        fxAssetsCache = built
        fxAssetsCacheKey = fingerprint
        return built
    }

    /**
     * Slice 26 (old-port adoptions 1+2): the process-lifetime archive
     * session. The old port mounts every archive once — index only —
     * keeps every handle open for the process lifetime, and serves
     * every later lookup from memory; the pre-26 loader instead built
     * a fresh [LoadContext] per match load, re-opened and re-indexed
     * every archive, and closed streamed archives mid-load on evict.
     * Now: archives open at most once per [ArchiveSource] instance
     * and stay open; a different source instance (folder re-picked)
     * closes the retained streamed handles and starts a new session.
     * In-memory (SAF) archives are the one exception — they are whole
     * byte arrays, so [LoadContext.evictArc] still drops them.
     */
    private var sessionSource: ArchiveSource? = null
    private val sessionArchives = HashMap<String, BigSource?>()

    private fun sessionArc(
        source: ArchiveSource,
        basename: String,
        log: (String) -> Unit
    ): BigSource? {
        if (sessionSource !== source) {
            closeSessionArchives()
            sessionSource = source
        }
        val key = basename.lowercase()
        if (sessionArchives.containsKey(key)) return sessionArchives[key]
        val parsed = try {
            source.openArchive(basename)
        } catch (e: Exception) {
            log("archive $basename: parse failed (${e.message})")
            null
        }
        if (parsed != null) log("archive $basename ← ${source.originOf(basename)}")
        sessionArchives[key] = parsed
        return parsed
    }

    private fun closeSessionArchives() {
        for ((_, arc) in sessionArchives) {
            if (arc is StreamedBigArchive) {
                try {
                    arc.close()
                } catch (_: Exception) {
                    // Already closed / never opened cleanly — nothing to do.
                }
            }
        }
        sessionArchives.clear()
    }

    private class LoadContext(
        private val source: ArchiveSource,
        private val log: (String) -> Unit
    ) {
        fun arc(basename: String): BigSource? = sessionArc(source, basename, log)

        fun evictArc(basename: String) {
            // Slice 26: streamed archives are no longer evicted — the
            // session keeps their handles open for the process (the
            // old port's attachFile pattern; a streamed archive costs
            // only its index + one file descriptor). In-memory (SAF)
            // archives still evict: dropping the reference is what
            // frees their byte arrays.
            val key = basename.lowercase()
            val arc = sessionArchives[key] ?: return
            if (arc !is StreamedBigArchive) sessionArchives.remove(key)
        }

        /**
         * The model-texture libraries (TexturesZH over Textures), built
         * ONCE per load and shared by every packet/bundle of that load.
         * (Before slice 12 the Radar Van and Tundra blocks each built
         * their own pair; TextureLibrary caches decoded textures per
         * instance, so every shared texture was decoded twice and both
         * copies stayed alive through the scene build's memory peak.)
         */
        fun textureLibraries(): List<TextureLibrary> {
            val libraries = mutableListOf<TextureLibrary>()
            arc("TexturesZH.big")?.let { libraries += TextureLibrary(it) }
            arc("Textures.big")?.let { libraries += TextureLibrary(it) }
            return libraries
        }
    }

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
     * The outcome of the unified match-first load (slice 13): the
     * playable bundle and the map viewer packet are DERIVED from a
     * single pass over the archives — one archive-open pass, one map
     * parse, one INI load, one static scene — instead of the slice-12
     * sequence (viewer load, then a whole second load for the match)
     * which opened every archive twice and parsed the map twice.
     * The Radar Van packet is not part of this result: it is
     * viewer-only decoration and is built afterwards, off the critical
     * path, by [loadRadarVan].
     */
    class LoadResult(
        val bundle: GameBundle?,
        val scenePacket: RenderPacket?,
        /** True when the static scene came from the on-disk scene cache. */
        val cacheHit: Boolean
    )

    private fun secsSince(t0: Long): String =
        String.format(java.util.Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0)

    /**
     * The one-pass match load (slice 13). Each product reports as a
     * first-class status line — READY, UNAVAILABLE with the missing
     * archives NAMED, or FAILED with the step that threw — so a pasted
     * status is enough to diagnose a device. The static scene (terrain
     * bake + placed objects) is served from the [SceneCache] in
     * [cacheDir] whenever the source fingerprint still matches, and
     * rebuilt + re-cached otherwise; the match itself (session,
     * heightfield, template data) is always built fresh from the real
     * archives, so the cache can never affect determinism.
     * Memory profile (slice 11): direct-file sources stream every
     * archive from disk; the SAF fallback still parses whole byte
     * arrays, the only route content streams allow.
     *
     * Slice 18: this is the QUICK path — the pre-built Tournament
     * Tundra match (America vs GLA, legacy setup). The generalized
     * path is [loadSkirmish]; both share [loadMatchInternal], which
     * is the only code that opens archives, parses the map, bakes the
     * terrain, or builds the scene.
     */
    fun loadMatch(
        source: ArchiveSource,
        cacheDir: File,
        log: (String) -> Unit
    ): LoadResult = loadMatchInternal(
        source, cacheDir, log,
        mapEntryName = "Tournament Tundra.map",
        cacheFileName = SceneCache.fileNameForMap("Tournament Tundra.map"),
        sceneLabel = "Tournament Tundra",
        packetId = "tundra",
        matchTitle = "Skirmish — Tournament Tundra",
        matchDetail = "America (you) vs GLA (AI)",
        readyLine = "Play match: READY — America (you) vs GLA (AI), Tournament Tundra",
        sessionBuilder = { db, world, grid ->
            // Slice 26: app matches run at the app default rate
            // (60 tps — see GameSession.APP_DEFAULT_TICKS_PER_SECOND).
            GameSession(
                db, world, grid, powerEnabled = true,
                ticksPerSecond = GameSession.APP_DEFAULT_TICKS_PER_SECOND
            )
        }
    )

    /**
     * Slice 18: the skirmish path — a from-scratch match on ANY
     * census map, with the chosen factions. The map's static scene
     * caches under its own per-map file
     * ([SceneCache.fileNameForMap]); the session starts from the
     * factions' kits only (command center + builder + starting cash
     * at the map's real starts), the retail skirmish opening.
     */
    fun loadSkirmish(
        source: ArchiveSource,
        cacheDir: File,
        mapEntryName: String,
        humanKit: zhe.game.FactionKit,
        aiKit: zhe.game.FactionKit,
        log: (String) -> Unit
    ): LoadResult {
        // The caller passes the census entry name, a full archive path
        // ("Maps\Alpine Assault\Alpine Assault.map"); the display name
        // is its basename without the suffix ("Alpine Assault").
        val display = basename(mapEntryName).removeSuffix(".map").removeSuffix(".MAP")
        return loadMatchInternal(
            source, cacheDir, log,
            mapEntryName = mapEntryName,
            cacheFileName = SceneCache.fileNameForMap(mapEntryName),
            sceneLabel = display,
            packetId = "skirmish",
            matchTitle = "Skirmish — $display",
            matchDetail = "${humanKit.label} (you) vs ${aiKit.label} (AI) — from scratch",
            readyLine = "Play match: READY — ${humanKit.label} (you) vs ${aiKit.label} (AI), $display (from scratch)",
            sessionBuilder = { db, world, grid ->
                // Slice 20: on-device matches opt the AI into its
                // kit's superweapon (final build goal) and research
                // list; scripted probes keep both off (digest safety).
                // Slice 26: app matches run at the app default rate
                // (60 tps — see GameSession.APP_DEFAULT_TICKS_PER_SECOND).
                GameSession(
                    db, world, grid, humanKit = humanKit, aiKit = aiKit, powerEnabled = true,
                    aiSuperweapon = true, aiResearchList = aiKit.researchList,
                    ticksPerSecond = GameSession.APP_DEFAULT_TICKS_PER_SECOND
                )
            }
        )
    }

    /**
     * The shared one-pass match load behind [loadMatch] and
     * [loadSkirmish]: one archive-open pass, one map parse, one INI
     * load, one static scene (from the per-map [SceneCache] file when
     * the source fingerprint still matches), and one session built
     * fresh from the real archives by [sessionBuilder].
     */
    private fun loadMatchInternal(
        source: ArchiveSource,
        cacheDir: File,
        log: (String) -> Unit,
        mapEntryName: String,
        cacheFileName: String,
        sceneLabel: String,
        packetId: String,
        matchTitle: String,
        matchDetail: String,
        readyLine: String,
        sessionBuilder: (TemplateDb, SimWorld, PassabilityGrid) -> GameSession
    ): LoadResult {
        log("Sources: ${source.describe()} — ${source.fileCount} files, ${source.bigCount} .big: ${source.bigNames().joinToString(", ")}")
        val ctx = LoadContext(source, log)
        val libraries = ctx.textureLibraries()
        var step = "open archives"
        var cacheHit = false
        try {
            var maps = ctx.arc("MapsZH.big")
            var inizh = ctx.arc("INIZH.big")
            val w3dList = mutableListOf<BigSource>()
            ctx.arc("W3DZH.big")?.let { w3dList += it }
            ctx.arc("W3D.big")?.let { w3dList += it }
            val texArcs = mutableListOf<BigSource>()
            for (n in listOf("TexturesZH.big", "TerrainZH.big", "Terrain.big")) ctx.arc(n)?.let { texArcs += it }
            val missing = mutableListOf<String>()
            if (maps == null) missing += "MapsZH.big"
            if (inizh == null) missing += "INIZH.big"
            if (w3dList.isEmpty()) missing += "W3DZH.big or W3D.big"
            if (texArcs.isEmpty()) missing += "a terrain texture archive (TexturesZH.big / TerrainZH.big / Terrain.big)"
            if (libraries.isEmpty()) missing += "a model texture archive (TexturesZH.big / Textures.big)"
            if (missing.isNotEmpty()) {
                log("$sceneLabel scene: UNAVAILABLE — missing ${missing.joinToString(", ")}")
                log("Play match: UNAVAILABLE — missing ${missing.joinToString(", ")}")
                return LoadResult(null, null, false)
            }
            val inizhArc = inizh!!

            // Slice 21: the Community Patch INI layer — detected by
            // base name in either game folder (the layered source
            // resolves it like every other archive) and layered over
            // the retail INI by TemplateDb / TemplateModels below.
            // Slice 26: the layer is no longer parsed here — parsing
            // is part of the template load further down, which runs
            // only on a TemplateStore miss (session-retained and
            // binary-cached across processes); only the archive's
            // presence is needed at this point, for the fingerprints.
            val patchArc = ctx.arc(IniPatchLayer.ARCHIVE_BASENAME)

            // Fingerprint of everything the static scene derives from,
            // computed from the archives actually opened (the layered
            // source already resolved which folder serves each one, and
            // streamed archives contribute their index only). Any
            // changed game file invalidates the scene cache below.
            // Slice 21: the patch archive joins the fingerprint when
            // present — the layer is INI-only, but the census proved
            // it changes at least one placed prop's resolved model
            // (chainlinkfence01), so a scene baked under one data
            // layer must not be served under the other.
            val fingerprint = SceneCache.sourceFingerprint(
                listOf(
                    "MapsZH.big", "INIZH.big", "W3DZH.big", "W3D.big",
                    "TexturesZH.big", "Textures.big", "TerrainZH.big", "Terrain.big"
                ).mapNotNull { name -> ctx.arc(name)?.let { arc -> name to arc } } +
                    listOfNotNull(patchArc?.let { arc -> IniPatchLayer.ARCHIVE_BASENAME to arc })
            )

            step = "parse map"
            // Callers pass the map in two forms: loadMatch passes a bare
            // basename ("Tournament Tundra.map"), loadSkirmish passes the
            // census entry name, a full archive path
            // ("Maps\Alpine Assault\Alpine Assault.map"). Match the full
            // entry name first (exact, unambiguous), then fall back to a
            // basename comparison — comparing a basename against a full
            // path can never be equal, which is exactly how every
            // skirmish load used to fail here (device report, build 61).
            val mapEntry = maps!!.entries.firstOrNull {
                it.name.equals(mapEntryName, ignoreCase = true)
            } ?: maps.entries.firstOrNull {
                basename(it.name).equals(basename(mapEntryName), ignoreCase = true)
            } ?: throw IllegalStateException("'$mapEntryName' entry not found in MapsZH.big")
            val map = timed(log, "parse map") { ZhMap.parse(maps!!.extract(mapEntry)) }
            // The map is parsed; the 40 MB archive index can go
            // before the heavy phases start.
            ctx.evictArc("MapsZH.big"); maps = null
            val hm = map.heightMap!!
            val heightfield = TerrainHeightfield.fromHeightMap(hm)

            step = "load INI data"
            // Slice 26: one fingerprint over the INI-bearing archives'
            // entry tables keys both the in-process template retention
            // and the on-disk binary cache; on a miss the corpus parses
            // directly from the archive bytes (no disk extraction).
            val templateFingerprint = TemplateStore.fingerprint(inizhArc, patchArc)
            val loadedTemplates = templates(templateFingerprint, inizhArc, patchArc, cacheDir, log)
            val db = loadedTemplates.db
            val models = loadedTemplates.models
            // Parity integration: FX data + the original ControlBar's
            // assets ride the same fingerprint-retained load; either
            // may be absent (degraded), never fatal to the match.
            val fx = fxAssets(templateFingerprint, inizhArc, log)
            val controlBarAssets = try {
                timed(log, "load ControlBar assets") {
                    ControlBarAssets.build(source, inizhArc, db, log)
                }
            } catch (e: Exception) {
                log("ControlBar: UNAVAILABLE (${e.message}) — match plays without the original bar")
                null
            }
            if (patchArc != null) {
                log(
                    "Community Patch: active — ${loadedTemplates.patchTotalIniEntries} INI entries " +
                        "layered over retail (${loadedTemplates.patchConsumedIniEntries} feed the simulation)"
                )
            } else {
                log("Community Patch: absent — retail data")
            }
            ctx.evictArc(IniPatchLayer.ARCHIVE_BASENAME)

            // ---- static scene: disk cache first, full build on a miss ----
            step = "build scene"
            val cacheFile = File(cacheDir, cacheFileName)
            var staticTris: List<RenderTri>? = null
            var terrainTriCount = 0
            var placedCount = 0
            val cacheT0 = System.currentTimeMillis()
            val cached = SceneCache.load(cacheFile, fingerprint)
            if (cached != null) {
                cacheHit = true
                staticTris = cached.triangles
                terrainTriCount = cached.terrainTriangleCount
                placedCount = cached.placedCount
                log("Static scene: cache hit — ${cached.triangles.size} triangles in ${secsSince(cacheT0)}s (bake + scene build skipped)")
                // The terrain archives fed only the fingerprint.
                ctx.evictArc("TerrainZH.big"); ctx.evictArc("Terrain.big")
                ctx.evictArc("INIZH.big"); inizh = null
            } else {
                var texSet: TerrainTextureSet? = TerrainTextureSet(texArcs, inizhArc)
                // Slice 15: guttered atlas (each cell ringed by its own
                // edge texels) against the diamond-seam bleed; the mesh
                // UVs are built with the matching layout.
                val bake = timed(log, "bake terrain") {
                    TerrainBaker.bake(map.blendTile!!, texSet!!, pixelsPerCell = 4, gutter = 1)
                }
                val terrainTris = heightfield.buildTriangles(bake.atlas, bake.pixelsPerCell, bake.gutter)
                // The bake consumed the terrain archives (the largest
                // files in the game) and the INI archive. Release them
                // before model extraction peaks.
                texSet = null
                ctx.evictArc("TerrainZH.big"); ctx.evictArc("Terrain.big")
                ctx.evictArc("INIZH.big"); inizh = null
                val scene = timed(log, "build scene") { SceneBuilder.build(map, heightfield, terrainTris, models, w3dList, libraries) }
                staticTris = scene.triangles
                terrainTriCount = scene.terrainTriangleCount
                placedCount = scene.placed.size
                try {
                    val saveT0 = System.currentTimeMillis()
                    SceneCache.save(cacheFile, fingerprint, SceneCache.Data(staticTris, terrainTriCount, placedCount))
                    log("Static scene: cache miss — scene built; cache written (${cacheFile.length() / 1_000_000} MB in ${secsSince(saveT0)}s)")
                } catch (e: Exception) {
                    log("Static scene: cache miss — scene built; cache write failed (${e.message})")
                }
            }
            val tris = staticTris!!

            val w = hm.width * TerrainHeightfield.CELL_WORLD
            val h = hm.height * TerrainHeightfield.CELL_WORLD
            val center = Vec3(w / 2f, h / 2f, 110f)
            val radius = sqrt(w * w + h * h) / 2f
            val packet = RenderPacket(
                id = packetId,
                label = "$sceneLabel (3D scene)",
                detail = "$placedCount objects placed, ${tris.size} triangles (terrain $terrainTriCount)",
                staticTris = tris,
                model = null, anim = null,
                // Static packet: its triangles are already textured,
                // so it must not pin the texture archives for its
                // lifetime (the animated packet keeps its own refs).
                libraries = emptyList(),
                focusCenter = center, focusRadius = radius,
                suggestedDistance = radius * 1.05f,
                suggestedElevation = 44f
            )
            log("$sceneLabel scene: READY — $placedCount objects placed")

            // ---- the match itself, over the same parsed data ----
            step = "build match"
            var bundle: GameBundle? = null
            try {
                val world = SimWorld(map)
                val grid = PassabilityGrid.fromMap(world, db)
                val session = timed(log, "build match (GameSession)") {
                    // Slice 17: construction + power are live in the app
                    // (the kernel capabilities stay opt-in; the probes
                    // keep them off, so their digests are untouched).
                    sessionBuilder(db, world, grid)
                }
                val borderWorld = heightfield.borderSize * TerrainHeightfield.CELL_WORLD
                val humanStart = world.playerStarts.entries.sortedBy { it.key }.first().value
                val humanStartWorld = Vec3(
                    humanStart.first / 1000f + borderWorld,
                    humanStart.second / 1000f + borderWorld,
                    0f
                )
                bundle = GameBundle(
                    session = session,
                    staticTris = tris,
                    heightfield = heightfield,
                    borderWorld = borderWorld,
                    focusCenter = center,
                    focusRadius = radius,
                    humanStartWorld = humanStartWorld.copy(
                        z = heightfield.heightAtWorld(humanStartWorld.x, humanStartWorld.y)
                    ),
                    models = models,
                    w3dArchives = w3dList,
                    libraries = libraries,
                    matchTitle = matchTitle,
                    matchDetail = matchDetail,
                    fxAssets = fx,
                    controlBar = controlBarAssets
                )
                log(readyLine)
            } catch (e: OutOfMemoryError) {
                log("Play match: FAILED at build match — out of memory")
            } catch (e: Exception) {
                log("Play match: FAILED at build match — ${e.message}")
            }
            return LoadResult(bundle, packet, cacheHit)
        } catch (e: OutOfMemoryError) {
            log("$sceneLabel scene: FAILED at $step — out of memory")
            log("Play match: FAILED at $step — out of memory")
            return LoadResult(null, null, cacheHit)
        } catch (e: Exception) {
            log("$sceneLabel scene: FAILED at $step — ${e.message}")
            log("Play match: FAILED at $step — ${e.message}")
            return LoadResult(null, null, cacheHit)
        }
    }

    /**
     * The Radar Van viewer packet, built OFF the match's critical path
     * (slice 13): MainActivity starts this in the background once PLAY
     * is live. It runs its own [LoadContext] — the texture libraries
     * are rebuilt rather than shared with the match load, which on the
     * streamed route costs only the archives' indexes.
     * The Radar Van is a base-game unit: its model ships in W3D.big,
     * NOT in W3DZH.big (verified against the retail indexes), so the
     * W3D archives are searched in retail layering order (ZH over base).
     */
    fun loadRadarVan(
        source: ArchiveSource,
        log: (String) -> Unit
    ): RenderPacket? {
        val ctx = LoadContext(source, log)
        val libraries = ctx.textureLibraries()
        try {
            var modelArc: BigSource? = null
            var modelArcName = ""
            var entry: zhe.big.BigEntry? = null
            for (candidate in listOf("W3DZH.big", "W3D.big", "W3DEnglishZH.big")) {
                val a = ctx.arc(candidate) ?: continue
                val e = a.entries.firstOrNull {
                    basename(it.name).equals("UVRadarVan.w3d", ignoreCase = true)
                }
                if (e != null) {
                    modelArc = a; modelArcName = candidate; entry = e; break
                }
            }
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
                val packet = RenderPacket(
                    id = "radarvan",
                    label = "GLA Radar Van (animated)",
                    detail = "UVRadarVan.W3D (from $modelArcName) — ${anim?.numFrames ?: 0} frames @ ${anim?.frameRate ?: 0}, ${model.meshes.size} meshes",
                    staticTris = emptyList(),
                    model = model, anim = anim,
                    libraries = libraries,
                    focusCenter = center, focusRadius = radius,
                    suggestedDistance = radius * 2.6f
                )
                log("Radar Van: READY (model from $modelArcName)")
                return packet
            }
            val reasons = mutableListOf<String>()
            if (foundArc == null) reasons += "UVRadarVan.w3d not found in W3DZH.big / W3D.big / W3DEnglishZH.big"
            if (libraries.isEmpty()) reasons += "no texture archive (TexturesZH.big / Textures.big)"
            log("Radar Van: UNAVAILABLE — ${reasons.joinToString("; ")}")
            return null
        } catch (e: OutOfMemoryError) {
            log("Radar Van: FAILED — out of memory loading its archives")
            return null
        } catch (e: Exception) {
            log("Radar Van: FAILED — ${e.message}")
            return null
        }
    }


    /**
     * Flatten INIZH.big's .ini entries into [dir] (extract-flattened
     * names). Slice 26: the match load path no longer calls this —
     * templates parse directly from the archive's bytes
     * ([TemplateDb.loadFromArchive]). The one remaining consumer of
     * an on-disk INI directory is the audio layer
     * ([zhe.audio.AudioData.load] reads files), so MainActivity's
     * audio thread populates the directory through here, off the
     * match critical path. No-op once the directory is populated.
     */
    fun populateIniExtract(source: ArchiveSource, dir: File) {
        val existing = dir.listFiles { f -> f.name.endsWith(".ini", ignoreCase = true) }?.size ?: 0
        if (existing >= 100) return
        val inizh = try {
            source.openArchive("INIZH.big")
        } catch (e: Exception) {
            null
        } ?: return
        dir.mkdirs()
        for (entry in inizh.entries) {
            if (!entry.name.endsWith(".ini", ignoreCase = true)) continue
            val flat = entry.name.replace('\\', '_').replace('/', '_')
            val outFile = File(dir, flat)
            if (!outFile.exists()) outFile.writeBytes(inizh.extract(entry))
        }
    }
}
