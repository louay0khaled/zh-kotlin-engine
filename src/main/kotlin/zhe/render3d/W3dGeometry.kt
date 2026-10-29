package zhe.render3d

import zhe.io.FormatException
import zhe.w3d.Vec3
import zhe.w3d.W3dChunk
import zhe.w3d.W3dChunkTypes
import zhe.w3d.W3dFile
import zhe.w3d.W3dMeshHeader3

/**
 * Chunk IDs the stage-1 [W3dChunkTypes] object does not name as constants.
 * Values are from rea-w3d-chunk-ids.json (the runtime w3d_file.h table,
 * identical to the NAMES map inside W3dParser.kt).
 */
object W3dRenderChunks {
    const val MATERIAL_INFO = 0x0028
    const val SHADERS = 0x0029
    const val TEXTURES = 0x0030
    const val TEXTURE = 0x0031
    const val TEXTURE_NAME = 0x0032
    const val MATERIAL_PASS = 0x0038
    const val SHADER_IDS = 0x003A
    const val TEXTURE_STAGE = 0x0048
    const val TEXTURE_IDS = 0x0049
    const val STAGE_TEXCOORDS = 0x004A
    const val PER_FACE_TEXCOORD_IDS = 0x004B
    const val COMPRESSED_ANIMATION = 0x0280
    const val COMPRESSED_ANIMATION_CHANNEL = 0x0282
    const val MORPH_ANIMATION = 0x02C0
    const val HLOD = 0x0700
    const val HLOD_HEADER = 0x0701
    const val HLOD_LOD_ARRAY = 0x0702
    const val HLOD_SUB_OBJECT_ARRAY_HEADER = 0x0703
    const val HLOD_SUB_OBJECT = 0x0704
}

/**
 * One vertex's skin influence, decoded from VERTEX_INFLUENCES
 * (slice 28). The record is 8 bytes: u16 boneIdx[0], u16 boneIdx[1],
 * u16 boneInf[0], u16 boneInf[1]. The slice-28 census over every
 * influence mesh in the merged corpus (167 meshes, 22,298 vertices)
 * proves the retail exports are RIGID: the second bone index is
 * never non-zero and both influence values are always 0 — each
 * vertex belongs wholly to [boneIndex]. No weight is invented here:
 * the raw second index is kept for the record, and the skinning
 * layer ([Skinner]) treats a vertex as rigid to [boneIndex], which
 * is exactly what the data encodes.
 */
class VertexInfluence(
    val boneIndex: Int,
    /** Always 0 in the retail corpus (census-proven); kept so a future file that uses it is visible, not silently misread. */
    val secondBoneIndex: Int
)

/** One hierarchy pivot from a HIERARCHY chunk (60-byte W3dPivotStruct). */
data class W3dPivot(
    val name: String,
    val parent: Int, // -1 = root
    val translation: Vec3,
    val euler: Vec3,
    val rotation: Quat
) {
    fun localMatrix(): Mat4 = Mat4.pivotLocal(translation, rotation)
}

/**
 * Geometry of one MESH chunk, decoded from its payloads (stage 1 only
 * counted these). Positions/normals/texcoords are in PIVOT-LOCAL space;
 * use [W3dModel.placedMeshes] for bind-pose world space.
 *
 * Texture assignment follows material pass 0 / texture stage 0:
 * TEXTURE_IDS either holds ONE index for the whole mesh
 * ([singleTextureIndex] >= 0) or one index per TRIANGLE
 * ([triangleTextureIds]) — it is a per-face assignment: a full-archive
 * census (1,519 multi-texture meshes) found the chunk's length equal
 * to the triangle count in every case, never the vertex count. (This
 * was originally misread as per-vertex, which stripped the skin from
 * 252 of the War Factory's 582 main-mesh triangles.)
 *
 * Material assignment (slice 15) mirrors it: the SHADERS chunk decodes
 * into [shaders], and pass 0's SHADER_IDS resolve to a per-triangle
 * shader index ([triangleShaderIds], or [singleShaderIndex] when the
 * whole mesh shares one). SHADER_IDS is authored per-VERTEX in the
 * W3D format; the extractor resolves a per-vertex array to triangles
 * by each triangle's FIRST vertex (a triangle whose three vertices
 * disagree is the only approximation — the slice-15 census counts
 * them: 1,304 of 70,557 meshes name more than one shader in pass 0).
 * A chunk length matching neither the vertex nor the triangle count
 * falls back to its first entry. Meshes without a SHADERS chunk (or
 * hand-built fixtures) report [BlendSpec.OPAQUE] for every triangle.
 */
class W3dMeshGeometry(
    val meshName: String,
    val containerName: String,
    val positions: FloatArray,
    val normals: FloatArray?,
    val texcoords: FloatArray?,
    val triangleTextureIds: IntArray?,
    val singleTextureIndex: Int,
    val triangles: IntArray,
    val textureNames: List<String>,
    val hasInfluences: Boolean,
    val headerNumTris: Long?,
    val headerNumVertices: Long?,
    val triangleShaderIds: IntArray? = null,
    val singleShaderIndex: Int = 0,
    val shaders: List<W3dShader> = emptyList(),
    /** Slice 28: per-vertex skin influences (VERTEX_INFLUENCES), or null when the mesh carries none. */
    val influences: List<VertexInfluence>? = null,
    /**
     * Slice 30 (D1): the mesh's MESH_HEADER3 attributes carry
     * W3D_MESH_FLAG_TWO_SIDED (0x2000). Retail culls back faces per
     * mesh unless this flag is set (Thyme meshgeometry.cpp); meshes
     * without a header (hand-built fixtures) default to two-sided so
     * synthetic geometry renders exactly as before.
     */
    val twoSided: Boolean = true
) {
    /** Canonical "CONTAINER.MESH" name, upper-cased (W3D names are case-insensitive). */
    val fullName: String get() = "$containerName.$meshName".uppercase()

    val vertexCount: Int get() = positions.size / 3
    val triCount: Int get() = triangles.size / 3

    fun textureIndexForTriangle(t: Int): Int =
        triangleTextureIds?.getOrNull(t) ?: singleTextureIndex

    fun shaderIndexForTriangle(t: Int): Int =
        triangleShaderIds?.getOrNull(t) ?: singleShaderIndex

    /** The decoded shader for triangle [t], or null when the mesh carries none. */
    fun shaderForTriangle(t: Int): W3dShader? =
        shaders.getOrNull(shaderIndexForTriangle(t))

    /** The render classification for triangle [t] (OPAQUE when unauthored). */
    fun blendForTriangle(t: Int): BlendSpec =
        shaderForTriangle(t)?.blendSpec() ?: BlendSpec.OPAQUE

    /** All triangle indices address real vertices. */
    val indicesInRange: Boolean get() = triangles.all { it in 0 until vertexCount }

    /** Fraction of texcoord components inside [0, 1] (1.0 when no UVs). */
    val uvInRangeFraction: Float
        get() {
            val uv = texcoords ?: return 1f
            if (uv.isEmpty()) return 1f
            var inside = 0
            for (f in uv) if (f >= 0f && f <= 1f) inside++
            return inside.toFloat() / uv.size
        }

    /**
     * "Complete" per the slice-6 definition: positions + triangle indices
     * + per-vertex UVs, indices in range, and the header (when present)
     * agrees with the chunk payloads.
     */
    val isComplete: Boolean
        get() = positions.isNotEmpty() && triangles.isNotEmpty() &&
            texcoords != null && texcoords.size == vertexCount * 2 &&
            indicesInRange &&
            (headerNumVertices == null || headerNumVertices == vertexCount.toLong()) &&
            (headerNumTris == null || headerNumTris == triCount.toLong())
}

/** A mesh with bind-pose world-space positions/normals applied. */
class PlacedMesh(
    val geometry: W3dMeshGeometry,
    val positions: FloatArray,
    val normals: FloatArray?,
    val pivotIndex: Int // -1 when the mesh sits at the origin (unlinked or skin)
)

/**
 * A fully extracted .w3d file: mesh geometry + the hierarchy pivots +
 * the mesh->pivot links from HLOD sub-objects (LOD array 0, the highest
 * detail) or HMODEL nodes, ready for bind-pose placement.
 *
 * Animation chunks are CENSUSED here (counts only); decoding and
 * playback live in W3dAnimation.kt ([W3dAnimationExtractor], [Animator]).
 */
class W3dModel(
    val sourceName: String,
    val meshes: List<W3dMeshGeometry>,
    val pivots: List<W3dPivot>,
    val hierarchyName: String?,
    /** mesh fullName (uppercase) -> pivot index. */
    val pivotOfMesh: Map<String, Int>,
    /** Meshes attached through SKIN_NODEs: their vertices are already in root space. */
    val skinMeshes: Set<String>,
    /**
     * Slice 28: the hierarchy's PIVOT_FIXUPS matrices (one per
     * pivot, stored column-major 3x4, expanded to [Mat4]) — the
     * authored per-bone CORRECTIONS the skinning layer composes
     * with posed bone worlds (skin vertices are stored bone-local;
     * see Skinner). They are ~identity in the measured corpus
     * (14/16 records of AIRNGR_SKL are the identity to float
     * epsilon), NOT bind-world inverses. Present in EVERY
     * hierarchy file of the merged corpus (6,477/6,477, size
     * always pivots x 48 bytes); null only for hand-built
     * fixtures that never had the chunk, in which case [Skinner]
     * uses the identity correction.
     */
    val pivotFixups: List<Mat4>? = null,
    val hasHlod: Boolean,
    val hasHModel: Boolean,
    val animationChunks: Int,
    val compressedAnimationChunks: Int,
    val morphAnimationChunks: Int,
    val animationChannels: Int
) {
    /** World matrix per pivot (parent chain composed root-first). */
    fun pivotWorldMatrices(): Array<Mat4> = pivotWorldMatrices(pivots)

    /** World matrices for an alternate pivot set (animation poses). */
    fun pivotWorldMatrices(pivotSet: List<W3dPivot>): Array<Mat4> {
        val world = arrayOfNulls<Mat4>(pivotSet.size)
        fun compute(i: Int): Mat4 {
            world[i]?.let { return it }
            val p = pivotSet[i]
            val local = p.localMatrix()
            val m = if (p.parent in pivotSet.indices && p.parent != i) {
                compute(p.parent) * local
            } else {
                local
            }
            world[i] = m
            return m
        }
        return Array(pivotSet.size) { compute(it) }
    }

    /**
     * Bind pose: rigid meshes get their pivot's world transform.
     * Skin meshes keep identity (W3D stores skinned vertices in hierarchy
     * root space; the PIVOT_FIXUPS bind matrices only matter once vertex
     * influences are animated — a later slice). Unlinked meshes keep
     * identity as well (standalone props export them at the origin).
     */
    fun placedMeshes(): List<PlacedMesh> = placedMeshes(pivots)

    /** Placement under an alternate pivot set (e.g. [Animator.posedPivots]). */
    fun placedMeshes(pivotSet: List<W3dPivot>): List<PlacedMesh> {
        val world = pivotWorldMatrices(pivotSet)
        return meshes.map { mesh ->
            val pivotIdx = pivotOfMesh[mesh.fullName]
            if (pivotIdx == null || pivotIdx !in world.indices || mesh.fullName in skinMeshes) {
                PlacedMesh(mesh, mesh.positions, mesh.normals, -1)
            } else {
                val m = world[pivotIdx]
                val pos = FloatArray(mesh.positions.size)
                for (v in 0 until mesh.vertexCount) {
                    val p = m.transformPoint(
                        Vec3(mesh.positions[v * 3], mesh.positions[v * 3 + 1], mesh.positions[v * 3 + 2])
                    )
                    pos[v * 3] = p.x; pos[v * 3 + 1] = p.y; pos[v * 3 + 2] = p.z
                }
                val nrm = mesh.normals?.let { src ->
                    val out = FloatArray(src.size)
                    for (v in 0 until mesh.vertexCount) {
                        val n = m.transformDirection(Vec3(src[v * 3], src[v * 3 + 1], src[v * 3 + 2]))
                        out[v * 3] = n.x; out[v * 3 + 1] = n.y; out[v * 3 + 2] = n.z
                    }
                    out
                }
                PlacedMesh(mesh, pos, nrm, pivotIdx)
            }
        }
    }

    /** Axis-aligned bounds over all placed meshes (empty model -> zero box). */
    fun placedBounds(): Pair<Vec3, Vec3> {
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        var any = false
        for (pm in placedMeshes()) {
            val p = pm.positions
            for (i in p.indices step 3) {
                any = true
                if (p[i] < minX) minX = p[i]; if (p[i] > maxX) maxX = p[i]
                if (p[i + 1] < minY) minY = p[i + 1]; if (p[i + 1] > maxY) maxY = p[i + 1]
                if (p[i + 2] < minZ) minZ = p[i + 2]; if (p[i + 2] > maxZ) maxZ = p[i + 2]
            }
        }
        return if (any) {
            Vec3(minX, minY, minZ) to Vec3(maxX, maxY, maxZ)
        } else {
            Vec3(0f, 0f, 0f) to Vec3(0f, 0f, 0f)
        }
    }
}

/**
 * House-color (team panel) meshes: the overlay shells named
 * HOUSECOLOR* whose texture is the faction's Housecolor(.tga/2.tga)
 * team-tint sheet. Their placement is ordinary bind pose and their
 * transforms are exact (slice-7 step-0, both reviews): the shells
 * are COARSE authored geometry — decal quads bridged across hull
 * steps, closed box sections standing on decks and flanks — whose
 * retail visibility is gated per-pixel by the texture's ALPHA
 * channel: in-game only the painted team markings show. The texture
 * ships in the vanilla Textures.big and is absent from every
 * archive on this machine, so there is NO faithful opaque way to
 * draw these shells: any flat color (the per-mesh hash, then a team
 * tint — both tried) fabricates slabs and crates the game never
 * shows. The renders therefore EXCLUDE a house-color mesh whenever
 * none of its textures resolve; if the texture ever arrives, the
 * mesh renders textured like any other.
 */
object HouseColor {

    /**
     * Presentation tint for house-color surfaces. The retail engine
     * multiplies the grayscale Housecolor page (panel detail, stars,
     * rivets — authored gray) by the owning player's color, so the
     * panels appear in that color with their detail shaded. This is
     * the classic first-player blue; any player color is valid.
     */
    const val DEFAULT_TINT: Int = 0x3D6DB5

    fun isHouseColorMesh(mesh: W3dMeshGeometry): Boolean =
        mesh.meshName.contains("HOUSECOLOR", ignoreCase = true) ||
            mesh.textureNames.any {
                it.substringAfterLast('\\').substringAfterLast('/')
                    .substringBeforeLast('.').startsWith("housecolor", ignoreCase = true)
            }

    /** True when [mesh] is a house-color overlay with no resolvable texture. */
    fun excludesFromRender(mesh: W3dMeshGeometry, textureResolves: (String) -> Boolean): Boolean =
        isHouseColorMesh(mesh) && mesh.textureNames.none(textureResolves)

    /**
     * The one exception to the exclusion above: a house-color mesh
     * that is LOAD-BEARING surface — it plugs a hole in its own
     * parent part, so removing it tears the model open. Proven case:
     * the Crusader's HOUSECOLOR03 is the barrel's mid-tube segment:
     * BARREL01's triangles span local x [-9.44..3.54] and
     * [5.55..9.42] with a 2.01-unit gap between, and HOUSECOLOR03
     * spans exactly that gap sharing the barrel's seam vertices.
     * A mesh counts as load-bearing when ALL THREE measured signals
     * hold (verified on every house mesh of the proof models):
     *  1. GAP-BRIDGE: the sibling part (meshes linked to this mesh's
     *     parent pivot) has a coverage gap > 0.5 along its longest
     *     axis, and this mesh's span covers >= 80% of that gap.
     *  2. CONTAINMENT: this mesh's extents on the other two axes lie
     *     inside the part's extents (it is a segment OF the part,
     *     not a cage around it — the Scorpion's hull shell fails
     *     this, standing proud of the hull on two axes).
     *  3. PROXIMITY: its triangles' centroids sit on average <= 1.0
     *     from the part's surface (the Detention Camp's loose cage
     *     fails this at 2.10).
     * Load-bearing meshes render with the flat fallback (their
     * texture is still missing — a stated coverage limit), because a
     * flat real surface beats a hole.
     */
    fun isLoadBearing(model: W3dModel, mesh: W3dMeshGeometry): Boolean {
        val placedByName = model.placedMeshes().associateBy { it.geometry.fullName }
        val self = placedByName[mesh.fullName] ?: return false
        val pivotIdx = model.pivotOfMesh[mesh.fullName] ?: return false
        val parentIdx = model.pivots.getOrNull(pivotIdx)?.parent ?: return false
        if (parentIdx < 0) return false
        val parts = model.pivotOfMesh.filterValues { it == parentIdx }.keys
            .mapNotNull { placedByName[it] }
        if (parts.isEmpty()) return false

        fun boundsOf(pm: PlacedMesh): Pair<Vec3, Vec3> {
            val p = pm.positions
            var mn = Vec3(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
            var mx = Vec3(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
            for (i in p.indices step 3) {
                mn = Vec3(minOf(mn.x, p[i]), minOf(mn.y, p[i + 1]), minOf(mn.z, p[i + 2]))
                mx = Vec3(maxOf(mx.x, p[i]), maxOf(mx.y, p[i + 1]), maxOf(mx.z, p[i + 2]))
            }
            return mn to mx
        }
        fun axisVal(v: Vec3, axis: Int) = when (axis) { 0 -> v.x; 1 -> v.y; else -> v.z }

        var pmn = Vec3(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        var pmx = Vec3(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (pm in parts) {
            val (a, b) = boundsOf(pm)
            pmn = Vec3(minOf(pmn.x, a.x), minOf(pmn.y, a.y), minOf(pmn.z, a.z))
            pmx = Vec3(maxOf(pmx.x, b.x), maxOf(pmx.y, b.y), maxOf(pmx.z, b.z))
        }
        val ext = floatArrayOf(pmx.x - pmn.x, pmx.y - pmn.y, pmx.z - pmn.z)
        val axis = ext.indices.maxByOrNull { ext[it] } ?: return false

        val intervals = mutableListOf<Pair<Float, Float>>()
        for (pm in parts) {
            val pos = pm.positions; val tris = pm.geometry.triangles
            for (t in 0 until pm.geometry.triCount) {
                val xs = listOf(pos[tris[t * 3] * 3 + axis], pos[tris[t * 3 + 1] * 3 + axis], pos[tris[t * 3 + 2] * 3 + axis])
                intervals += xs.min() to xs.max()
            }
        }
        val (smn, smx) = boundsOf(self)
        val hSpan = axisVal(smn, axis) to axisVal(smx, axis)
        val bridges = gapsInCoverage(intervals, 0.5f).any { g -> spanCoverage(hSpan, g) >= 0.8f }
        if (!bridges) return false
        for (a in 0..2) {
            if (a == axis) continue
            if (axisVal(smn, a) < axisVal(pmn, a) - 0.05f || axisVal(smx, a) > axisVal(pmx, a) + 0.05f) return false
        }
        // Proximity: mean centroid distance to the part's triangles.
        val partTris = mutableListOf<Triple<Vec3, Vec3, Vec3>>()
        for (pm in parts) {
            val pos = pm.positions; val tris = pm.geometry.triangles
            for (t in 0 until pm.geometry.triCount) {
                fun v(i: Int) = Vec3(pos[i * 3], pos[i * 3 + 1], pos[i * 3 + 2])
                partTris += Triple(v(tris[t * 3]), v(tris[t * 3 + 1]), v(tris[t * 3 + 2]))
            }
        }
        val pos = self.positions; val tris = mesh.triangles
        var dSum = 0.0
        for (t in 0 until mesh.triCount) {
            fun v(i: Int) = Vec3(pos[i * 3], pos[i * 3 + 1], pos[i * 3 + 2])
            val a = v(tris[t * 3]); val b = v(tris[t * 3 + 1]); val c = v(tris[t * 3 + 2])
            val cen = Vec3((a.x + b.x + c.x) / 3f, (a.y + b.y + c.y) / 3f, (a.z + b.z + c.z) / 3f)
            var best = Float.MAX_VALUE
            for ((ta, tb, tc) in partTris) best = minOf(best, pointTriangleDistance(cen, ta, tb, tc))
            dSum += best
        }
        return (dSum / mesh.triCount) <= 1.0
    }

    /** Gaps strictly inside the merged coverage of [intervals], wider than [minGap]. */
    fun gapsInCoverage(intervals: List<Pair<Float, Float>>, minGap: Float): List<Pair<Float, Float>> {
        if (intervals.isEmpty()) return emptyList()
        val sorted = intervals.sortedBy { it.first }
        val gaps = mutableListOf<Pair<Float, Float>>()
        var coveredTo = sorted[0].second
        for (iv in sorted.drop(1)) {
            if (iv.first > coveredTo + minGap) gaps += coveredTo to iv.first
            coveredTo = maxOf(coveredTo, iv.second)
        }
        return gaps
    }

    /** Fraction of [gap] covered by [span] (0..1). */
    fun spanCoverage(span: Pair<Float, Float>, gap: Pair<Float, Float>): Float {
        val len = gap.second - gap.first
        if (len <= 0f) return 0f
        return ((minOf(span.second, gap.second) - maxOf(span.first, gap.first)).coerceAtLeast(0f) / len)
            .coerceIn(0f, 1f)
    }

    /** Exact point-to-triangle distance (standard closest-point regions). */
    private fun pointTriangleDistance(p: Vec3, a: Vec3, b: Vec3, c: Vec3): Float {
        fun sub(u: Vec3, v: Vec3) = Vec3(u.x - v.x, u.y - v.y, u.z - v.z)
        fun dot(u: Vec3, v: Vec3) = u.x * v.x + u.y * v.y + u.z * v.z
        fun len(u: Vec3) = kotlin.math.sqrt(dot(u, u))
        fun closestSeg(p: Vec3, a: Vec3, b: Vec3): Vec3 {
            val ab = sub(b, a)
            val t = (dot(sub(p, a), ab) / dot(ab, ab).coerceAtLeast(1e-9f)).coerceIn(0f, 1f)
            return Vec3(a.x + ab.x * t, a.y + ab.y * t, a.z + ab.z * t)
        }
        val ab = sub(b, a); val ac = sub(c, a); val ap = sub(p, a)
        val d1 = dot(ab, ap); val d2 = dot(ac, ap)
        if (d1 <= 0f && d2 <= 0f) return len(ap)
        val bp = sub(p, b); val d3 = dot(ab, bp); val d4 = dot(ac, bp)
        if (d3 >= 0f && d4 <= d3) return len(bp)
        val vc = d1 * d4 - d3 * d2
        if (vc <= 0f && d1 >= 0f && d3 <= 0f) return len(sub(p, closestSeg(p, a, b)))
        val cp = sub(p, c); val d5 = dot(ab, cp); val d6 = dot(ac, cp)
        if (d6 >= 0f && d5 <= d6) return len(cp)
        val vb = d5 * d2 - d1 * d6
        if (vb <= 0f && d2 >= 0f && d6 <= 0f) return len(sub(p, closestSeg(p, a, c)))
        val va = d3 * d6 - d5 * d4
        if (va <= 0f && (d4 - d3) >= 0f && (d5 - d6) >= 0f) return len(sub(p, closestSeg(p, b, c)))
        val denom = 1f / (va + vb + vc)
        val v = vb * denom; val w = vc * denom
        val cl = Vec3(a.x + ab.x * v + ac.x * w, a.y + ab.y * v + ac.y * w, a.z + ab.z * v + ac.z * w)
        return len(sub(p, cl))
    }
}

object W3dGeometryExtractor {

    /** MESH_HEADER3 attributes bit: the mesh renders two-sided (no backface culling). */
    const val W3D_MESH_FLAG_TWO_SIDED: Long = 0x2000L

    fun extract(fileName: String, bytes: ByteArray): W3dModel {
        val file = W3dFile.parse(bytes)
        val meshes = mutableListOf<W3dMeshGeometry>()
        var pivots: List<W3dPivot> = emptyList()
        var pivotFixups: List<Mat4>? = null
        var hierarchyName: String? = null
        val pivotOfMesh = mutableMapOf<String, Int>()
        val skinMeshes = mutableSetOf<String>()
        var hasHlod = false
        var hasHModel = false
        var anim = 0; var compAnim = 0; var morphAnim = 0; var channels = 0

        for (top in file.chunks) {
            when (top.type) {
                W3dChunkTypes.MESH -> meshes += extractMesh(top)
                W3dChunkTypes.HIERARCHY -> {
                    val (name, ps, fixups) = extractHierarchy(top)
                    hierarchyName = name
                    pivots = ps
                    pivotFixups = fixups
                }
                W3dRenderChunks.HLOD -> {
                    hasHlod = true
                    extractHlodLinks(top, pivotOfMesh)
                }
                W3dChunkTypes.HMODEL -> {
                    hasHModel = true
                    extractHModelLinks(top, pivotOfMesh, skinMeshes)
                }
                W3dChunkTypes.ANIMATION -> anim++
                W3dRenderChunks.COMPRESSED_ANIMATION -> compAnim++
                W3dRenderChunks.MORPH_ANIMATION -> morphAnim++
            }
            channels += top.findAll(W3dChunkTypes.ANIMATION_CHANNEL).size
            channels += top.findAll(W3dRenderChunks.COMPRESSED_ANIMATION_CHANNEL).size
        }

        // MESH chunks can also live inside LODMODEL/COLLECTION wrappers.
        if (meshes.isEmpty()) {
            for (meshChunk in file.chunks.flatMap { it.findAll(W3dChunkTypes.MESH) }) {
                meshes += extractMesh(meshChunk)
            }
        }

        return W3dModel(
            sourceName = fileName,
            meshes = meshes,
            pivots = pivots,
            hierarchyName = hierarchyName,
            pivotOfMesh = pivotOfMesh,
            skinMeshes = skinMeshes,
            pivotFixups = pivotFixups,
            hasHlod = hasHlod,
            hasHModel = hasHModel,
            animationChunks = anim,
            compressedAnimationChunks = compAnim,
            morphAnimationChunks = morphAnim,
            animationChannels = channels
        )
    }

    private fun extractMesh(mesh: W3dChunk): W3dMeshGeometry {
        val header = mesh.child(W3dChunkTypes.MESH_HEADER3)?.let { W3dMeshHeader3.parse(it) }

        val positions = mesh.child(W3dChunkTypes.VERTICES)?.let { readVec3Array(it) }
            ?: FloatArray(0)
        val normals = mesh.child(W3dChunkTypes.VERTEX_NORMALS)?.let { readVec3Array(it) }

        val triangles = mesh.child(W3dChunkTypes.TRIANGLES)?.let { chunk ->
            val count = chunk.dataSize / W3dFile.TRIANGLE_BYTES
            val r = chunk.payloadReader()
            val out = IntArray(count * 3)
            for (i in 0 until count) {
                out[i * 3] = r.u32le().toInt()
                out[i * 3 + 1] = r.u32le().toInt()
                out[i * 3 + 2] = r.u32le().toInt()
                r.skip(20) // attributes + face normal + distance
            }
            out
        } ?: IntArray(0)

        val textureNames = mutableListOf<String>()
        mesh.child(W3dRenderChunks.TEXTURES)?.let { textures ->
            for (tex in textures.children) {
                if (tex.type != W3dRenderChunks.TEXTURE) continue
                val nameChunk = tex.child(W3dRenderChunks.TEXTURE_NAME)
                val name = nameChunk?.let {
                    val r = it.payloadReader()
                    val raw = r.bytes(it.dataSize)
                    val stop = raw.indexOf(0)
                    String(raw, 0, if (stop >= 0) stop else raw.size, Charsets.ISO_8859_1).trim()
                } ?: ""
                textureNames += name
            }
        }

        var texcoords: FloatArray? = null
        var triangleTextureIds: IntArray? = null
        var singleTextureIndex = -1
        val pass = mesh.children.firstOrNull { it.type == W3dRenderChunks.MATERIAL_PASS }
        val stage = pass?.children?.firstOrNull { it.type == W3dRenderChunks.TEXTURE_STAGE }
        if (stage != null) {
            stage.child(W3dRenderChunks.STAGE_TEXCOORDS)?.let { tc ->
                val r = tc.payloadReader()
                val n = tc.dataSize / 8
                val out = FloatArray(n * 2)
                for (i in 0 until n * 2) out[i] = r.f32le()
                texcoords = out
            }
            stage.child(W3dRenderChunks.TEXTURE_IDS)?.let { ids ->
                val r = ids.payloadReader()
                val n = ids.dataSize / 4
                val arr = IntArray(n) { r.u32le().toInt() }
                if (n == 1) singleTextureIndex = arr[0]
                else if (n > 1) triangleTextureIds = arr
            }
        }

        // ---- materials (slice 15): SHADERS structs + pass-0 SHADER_IDS ----
        val shaders = mesh.child(W3dRenderChunks.SHADERS)?.let { chunk ->
            val raw = chunk.payloadReader().bytes(chunk.dataSize)
            val count = chunk.dataSize / SHADER_BYTES
            (0 until count).map { i ->
                val o = i * SHADER_BYTES
                fun u(off: Int) = raw[o + off].toInt() and 0xFF
                W3dShader(
                    depthCompare = u(0),
                    depthMask = u(1) != 0,
                    colorMask = u(2),
                    destBlend = u(3),
                    fogFunc = u(4),
                    priGradient = u(5),
                    secGradient = u(6),
                    srcBlend = u(7),
                    texturing = u(8) != 0,
                    detailColorFunc = u(9),
                    detailAlphaFunc = u(10),
                    shaderPreset = u(11),
                    alphaTest = u(12) != 0
                )
            }
        } ?: emptyList()

        var triangleShaderIds: IntArray? = null
        var singleShaderIndex = 0
        pass?.child(W3dRenderChunks.SHADER_IDS)?.let { ids ->
            val r = ids.payloadReader()
            val n = ids.dataSize / 4
            if (n > 0) {
                val arr = IntArray(n) { r.u32le().toInt() }
                val triCount = triangles.size / 3
                val vertexCount = positions.size / 3
                when {
                    n == 1 -> singleShaderIndex = arr[0]
                    n == vertexCount -> {
                        // Authored per-vertex: a triangle takes its first
                        // vertex's shader (see the class doc).
                        triangleShaderIds = IntArray(triCount) { t ->
                            arr.getOrElse(triangles[t * 3]) { arr[0] }
                        }
                    }
                    n == triCount -> triangleShaderIds = arr
                    else -> singleShaderIndex = arr[0]
                }
            }
        }

        // ---- skin influences (slice 28): 8-byte records, one per
        // vertex — u16 boneIdx[0], u16 boneIdx[1], u16 boneInf[0],
        // u16 boneInf[1]. The census (167 meshes, 22,298 vertices)
        // found the stride is ALWAYS 8 and the second index + both
        // influence values are always 0 in retail exports; a chunk
        // whose size is not exactly vertexCount x 8 is not guessed
        // at — the mesh reports no influences and stays rigid.
        val influences = mesh.child(W3dChunkTypes.VERTEX_INFLUENCES)?.let { chunk ->
            val vc = positions.size / 3
            if (vc == 0 || chunk.dataSize != vc * INFLUENCE_BYTES) {
                null
            } else {
                val r = chunk.payloadReader()
                val raw = r.bytes(chunk.dataSize)
                fun u16(off: Int) = (raw[off].toInt() and 0xFF) or ((raw[off + 1].toInt() and 0xFF) shl 8)
                (0 until vc).map { v ->
                    val o = v * INFLUENCE_BYTES
                    VertexInfluence(boneIndex = u16(o), secondBoneIndex = u16(o + 2))
                }
            }
        }

        return W3dMeshGeometry(
            meshName = header?.meshName ?: "",
            containerName = header?.containerName ?: "",
            positions = positions,
            normals = normals,
            texcoords = texcoords,
            triangleTextureIds = triangleTextureIds,
            singleTextureIndex = singleTextureIndex,
            triangles = triangles,
            textureNames = textureNames,
            hasInfluences = mesh.child(W3dChunkTypes.VERTEX_INFLUENCES) != null,
            headerNumTris = header?.numTris,
            headerNumVertices = header?.numVertices,
            triangleShaderIds = triangleShaderIds,
            singleShaderIndex = singleShaderIndex,
            shaders = shaders,
            influences = influences,
            twoSided = header == null || (header.attributes and W3D_MESH_FLAG_TWO_SIDED) != 0L
        )
    }

    private fun readVec3Array(chunk: W3dChunk): FloatArray {
        val r = chunk.payloadReader()
        val n = chunk.dataSize / 4
        val out = FloatArray(n)
        for (i in 0 until n) out[i] = r.f32le()
        return out
    }

    /** HIERARCHY_HEADER is 36 bytes: u32 version, char[16] name, u32 pivot count, vec3 center. */
    private fun extractHierarchy(hier: W3dChunk): Triple<String?, List<W3dPivot>, List<Mat4>?> {
        var name: String? = null
        var declaredCount = -1
        hier.child(W3dChunkTypes.HIERARCHY_HEADER)?.let {
            val r = it.payloadReader()
            r.u32le() // version
            name = r.fixedName(16)
            declaredCount = r.u32le().toInt()
        }
        val pivotsChunk = hier.child(W3dChunkTypes.PIVOTS) ?: return Triple(name, emptyList(), null)
        val count = if (declaredCount > 0) declaredCount else pivotsChunk.dataSize / PIVOT_BYTES
        if (count * PIVOT_BYTES > pivotsChunk.dataSize) {
            throw FormatException(
                "PIVOTS chunk too small: $count pivots x $PIVOT_BYTES > ${pivotsChunk.dataSize} bytes"
            )
        }
        val r = pivotsChunk.payloadReader()
        val out = ArrayList<W3dPivot>(count)
        repeat(count) {
            val pivotName = r.fixedName(16)
            val parentRaw = r.u32le()
            val parent = if (parentRaw == 0xFFFF_FFFFL) -1 else parentRaw.toInt()
            val t = Vec3(r.f32le(), r.f32le(), r.f32le())
            val e = Vec3(r.f32le(), r.f32le(), r.f32le())
            val q = Quat(r.f32le(), r.f32le(), r.f32le(), r.f32le())
            out += W3dPivot(pivotName, parent, t, e, q)
        }
        // PIVOT_FIXUPS: one 3x4 matrix per pivot (48 bytes each; the
        // census found the chunk in every hierarchy file, always
        // exactly pivots x 48 bytes). The floats are stored
        // COLUMN-major (three basis columns, then the translation
        // column) — proven on AIRNGR_SKL, whose root fixup must be
        // the identity: read row-major it comes out as three
        // [1 0 0 0] rows, read column-major it is exactly I.
        // Expanded here to Mat4's row-major layout with a
        // [0 0 0 1] bottom row.
        val fixups = hier.child(W3dChunkTypes.PIVOT_FIXUPS)?.let { chunk ->
            if (chunk.dataSize < count * FIXUP_BYTES) {
                null
            } else {
                val fr = chunk.payloadReader()
                (0 until count).map {
                    val v = FloatArray(12) { fr.f32le() }
                    Mat4(
                        floatArrayOf(
                            v[0], v[3], v[6], v[9],
                            v[1], v[4], v[7], v[10],
                            v[2], v[5], v[8], v[11],
                            0f, 0f, 0f, 1f
                        )
                    )
                }
            }
        }
        return Triple(name, out, fixups)
    }

    /**
     * HLOD links, LOD array 0 only (highest detail): each SUB_OBJECT is
     * 36 bytes — u32 pivot index + char[32] render-object name.
     */
    private fun extractHlodLinks(hlod: W3dChunk, into: MutableMap<String, Int>) {
        val lodArray = hlod.children.firstOrNull { it.type == W3dRenderChunks.HLOD_LOD_ARRAY } ?: return
        for (sub in lodArray.children) {
            if (sub.type != W3dRenderChunks.HLOD_SUB_OBJECT) continue
            val r = sub.payloadReader()
            if (r.remaining < 36) continue
            val pivotIdx = r.u32le().toInt()
            val name = r.fixedName(32).uppercase()
            if (name.isNotEmpty() && !into.containsKey(name)) into[name] = pivotIdx
        }
    }

    /** HMODEL links: NODE / SKIN_NODE payloads are 36 bytes — char[16] name, char[16] render object, u16 pivot, u16 pad. */
    private fun extractHModelLinks(
        hmodel: W3dChunk,
        into: MutableMap<String, Int>,
        skins: MutableSet<String>
    ) {
        for (node in hmodel.children) {
            val isNode = node.type == W3dChunkTypes.NODE
            val isSkin = node.type == W3dChunkTypes.SKIN_NODE
            if (!isNode && !isSkin) continue
            val r = node.payloadReader()
            if (r.remaining < 36) continue
            r.fixedName(16) // node name (pivot name)
            val renderObj = r.fixedName(16).uppercase()
            val pivotIdx = r.u16le()
            if (renderObj.isEmpty()) continue
            if (!into.containsKey(renderObj)) into[renderObj] = pivotIdx
            if (isSkin) skins += renderObj
        }
    }

    /** W3dPivotStruct: char[16] + u32 + vec3 + vec3 + quat(4 x f32) = 60 bytes. */
    private const val PIVOT_BYTES = 60

    /** One PIVOT_FIXUPS entry: a row-major 3x4 matrix = 48 bytes. */
    private const val FIXUP_BYTES = 48

    /** One VERTEX_INFLUENCES record: 2 x u16 bone indices + 2 x u16 influence values = 8 bytes. */
    private const val INFLUENCE_BYTES = 8

    /** W3dShaderStruct size in the SHADERS chunk (16 bytes, census-verified). */
    private const val SHADER_BYTES = 16
}
