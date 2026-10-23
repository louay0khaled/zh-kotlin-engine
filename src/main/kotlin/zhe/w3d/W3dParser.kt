package zhe.w3d

import zhe.io.BinReader
import zhe.io.FormatException

/**
 * Chunk type constants from the W3D (Westwood 3D) format used by SAGE games.
 *
 * Values are taken from the RUNTIME header
 * (GeneralsMD/Code/Libraries/Source/WWVegas/WW3D2/w3d_file.h, enum at the
 * fetched GeneralsZH head), NOT from the tools/pluglib header — the two
 * numberings conflict (see README "W3D" section).
 */
object W3dChunkTypes {
    const val MESH = 0x00000000
    const val VERTICES = 0x00000002
    const val VERTEX_NORMALS = 0x00000003
    const val MESH_USER_TEXT = 0x0000000C
    const val VERTEX_INFLUENCES = 0x0000000E
    const val MESH_HEADER3 = 0x0000001F
    const val TRIANGLES = 0x00000020
    const val VERTEX_SHADE_INDICES = 0x00000022
    const val HIERARCHY = 0x00000100
    const val HIERARCHY_HEADER = 0x00000101
    const val PIVOTS = 0x00000102
    const val PIVOT_FIXUPS = 0x00000103
    const val ANIMATION = 0x00000200
    const val ANIMATION_HEADER = 0x00000201
    const val ANIMATION_CHANNEL = 0x00000202
    const val BIT_CHANNEL = 0x00000203
    const val HMODEL = 0x00000300
    const val HMODEL_HEADER = 0x00000301
    const val NODE = 0x00000302
    const val COLLISION_NODE = 0x00000303
    const val SKIN_NODE = 0x00000304

    /** Every chunk ID in the runtime header's chunk enum (148 entries). */
    private val NAMES = mapOf(
        0x0000 to "MESH",
        0x0002 to "VERTICES",
        0x0003 to "VERTEX_NORMALS",
        0x000C to "MESH_USER_TEXT",
        0x000E to "VERTEX_INFLUENCES",
        0x001F to "MESH_HEADER3",
        0x0020 to "TRIANGLES",
        0x0022 to "VERTEX_SHADE_INDICES",
        0x0023 to "PRELIT_UNLIT",
        0x0024 to "PRELIT_VERTEX",
        0x0025 to "PRELIT_LIGHTMAP_MULTI_PASS",
        0x0026 to "PRELIT_LIGHTMAP_MULTI_TEXTURE",
        0x0028 to "MATERIAL_INFO",
        0x0029 to "SHADERS",
        0x002A to "VERTEX_MATERIALS",
        0x002B to "VERTEX_MATERIAL",
        0x002C to "VERTEX_MATERIAL_NAME",
        0x002D to "VERTEX_MATERIAL_INFO",
        0x002E to "VERTEX_MAPPER_ARGS0",
        0x002F to "VERTEX_MAPPER_ARGS1",
        0x0030 to "TEXTURES",
        0x0031 to "TEXTURE",
        0x0032 to "TEXTURE_NAME",
        0x0033 to "TEXTURE_INFO",
        0x0038 to "MATERIAL_PASS",
        0x0039 to "VERTEX_MATERIAL_IDS",
        0x003A to "SHADER_IDS",
        0x003B to "DCG",
        0x003C to "DIG",
        0x003E to "SCG",
        0x003F to "FXSHADER_IDS",
        0x0048 to "TEXTURE_STAGE",
        0x0049 to "TEXTURE_IDS",
        0x004A to "STAGE_TEXCOORDS",
        0x004B to "PER_FACE_TEXCOORD_IDS",
        0x0050 to "FX_SHADERS",
        0x0051 to "FX_SHADER",
        0x0052 to "FX_SHADER_INFO",
        0x0053 to "FX_SHADER_CONSTANT",
        0x0058 to "DEFORM",
        0x0059 to "DEFORM_SET",
        0x005A to "DEFORM_KEYFRAME",
        0x005B to "DEFORM_DATA",
        0x0060 to "VERTEX_TANGENTS",
        0x0061 to "VERTEX_BINORMALS",
        0x0080 to "PS2_SHADERS",
        0x0090 to "AABTREE",
        0x0091 to "AABTREE_HEADER",
        0x0092 to "AABTREE_POLYINDICES",
        0x0093 to "AABTREE_NODES",
        0x0100 to "HIERARCHY",
        0x0101 to "HIERARCHY_HEADER",
        0x0102 to "PIVOTS",
        0x0103 to "PIVOT_FIXUPS",
        0x0200 to "ANIMATION",
        0x0201 to "ANIMATION_HEADER",
        0x0202 to "ANIMATION_CHANNEL",
        0x0203 to "BIT_CHANNEL",
        0x0280 to "COMPRESSED_ANIMATION",
        0x0281 to "COMPRESSED_ANIMATION_HEADER",
        0x0282 to "COMPRESSED_ANIMATION_CHANNEL",
        0x0283 to "COMPRESSED_BIT_CHANNEL",
        0x02C0 to "MORPH_ANIMATION",
        0x02C1 to "MORPHANIM_HEADER",
        0x02C2 to "MORPHANIM_CHANNEL",
        0x02C3 to "MORPHANIM_POSENAME",
        0x02C4 to "MORPHANIM_KEYDATA",
        0x02C5 to "MORPHANIM_PIVOTCHANNELDATA",
        0x0300 to "HMODEL",
        0x0301 to "HMODEL_HEADER",
        0x0302 to "NODE",
        0x0303 to "COLLISION_NODE",
        0x0304 to "SKIN_NODE",
        0x0305 to "OBSOLETE_HMODEL_AUX_DATA",
        0x0306 to "OBSOLETE_SHADOW_NODE",
        0x0400 to "LODMODEL",
        0x0401 to "LODMODEL_HEADER",
        0x0402 to "LOD",
        0x0420 to "COLLECTION",
        0x0421 to "COLLECTION_HEADER",
        0x0422 to "COLLECTION_OBJ_NAME",
        0x0423 to "PLACEHOLDER",
        0x0424 to "TRANSFORM_NODE",
        0x0440 to "POINTS",
        0x0460 to "LIGHT",
        0x0461 to "LIGHT_INFO",
        0x0462 to "SPOT_LIGHT_INFO",
        0x0463 to "NEAR_ATTENUATION",
        0x0464 to "FAR_ATTENUATION",
        0x0500 to "EMITTER",
        0x0501 to "EMITTER_HEADER",
        0x0502 to "EMITTER_USER_DATA",
        0x0503 to "EMITTER_INFO",
        0x0504 to "EMITTER_INFOV2",
        0x0505 to "EMITTER_PROPS",
        0x0506 to "OBSOLETE_EMITTER_COLOR_KEYFRAME",
        0x0507 to "OBSOLETE_EMITTER_OPACITY_KEYFRAME",
        0x0508 to "OBSOLETE_EMITTER_SIZE_KEYFRAME",
        0x0509 to "EMITTER_LINE_PROPERTIES",
        0x050A to "EMITTER_ROTATION_KEYFRAMES",
        0x050B to "EMITTER_FRAME_KEYFRAMES",
        0x050C to "EMITTER_BLUR_TIME_KEYFRAMES",
        0x050D to "EMITTER_EXTRA_INFO",
        0x0600 to "AGGREGATE",
        0x0601 to "AGGREGATE_HEADER",
        0x0602 to "AGGREGATE_INFO",
        0x0603 to "TEXTURE_REPLACER_INFO",
        0x0604 to "AGGREGATE_CLASS_INFO",
        0x0700 to "HLOD",
        0x0701 to "HLOD_HEADER",
        0x0702 to "HLOD_LOD_ARRAY",
        0x0703 to "HLOD_SUB_OBJECT_ARRAY_HEADER",
        0x0704 to "HLOD_SUB_OBJECT",
        0x0705 to "HLOD_AGGREGATE_ARRAY",
        0x0706 to "HLOD_PROXY_ARRAY",
        0x0740 to "BOX",
        0x0741 to "SPHERE",
        0x0742 to "RING",
        0x0750 to "NULL_OBJECT",
        0x0800 to "LIGHTSCAPE",
        0x0801 to "LIGHTSCAPE_LIGHT",
        0x0802 to "LIGHT_TRANSFORM",
        0x0900 to "DAZZLE",
        0x0901 to "DAZZLE_NAME",
        0x0902 to "DAZZLE_TYPENAME",
        0x0A00 to "SOUNDROBJ",
        0x0A01 to "SOUNDROBJ_HEADER",
        0x0A02 to "SOUNDROBJ_DEFINITION",
        0x0B00 to "SHDMESH",
        0x0B01 to "SHDMESH_NAME",
        0x0B02 to "SHDMESH_HEADER",
        0x0B03 to "SHDMESH_USER_TEXT",
        0x0B20 to "SHDSUBMESH",
        0x0B21 to "SHDSUBMESH_HEADER",
        0x0B40 to "SHDSUBMESH_SHADER",
        0x0B41 to "SHDSUBMESH_SHADER_CLASSID",
        0x0B42 to "SHDSUBMESH_SHADER_DEF",
        0x0B43 to "SHDSUBMESH_VERTICES",
        0x0B44 to "SHDSUBMESH_VERTEX_NORMALS",
        0x0B45 to "SHDSUBMESH_TRIANGLES",
        0x0B46 to "SHDSUBMESH_VERTEX_SHADE_INDICES",
        0x0B47 to "SHDSUBMESH_UV0",
        0x0B48 to "SHDSUBMESH_UV1",
        0x0B49 to "SHDSUBMESH_TANGENT_BASIS_S",
        0x0B4A to "SHDSUBMESH_TANGENT_BASIS_T",
        0x0B4B to "SHDSUBMESH_TANGENT_BASIS_SxT",
        0x0B4C to "SHDSUBMESH_VERTEX_COLOR",
        0x0B4D to "SHDSUBMESH_VERTEX_INFLUENCES",
    )

    fun name(type: Int): String =
        NAMES[type] ?: "UNKNOWN_0x%08X".format(type)
}

data class Vec3(val x: Float, val y: Float, val z: Float)

/**
 * One node of the W3D chunk tree. Every chunk is an 8-byte header
 * (u32 type, u32 size) followed by its payload. The size's top bit
 * (0x80000000) marks a container chunk; the remaining 31 bits are the
 * payload length in bytes (the header itself is not counted).
 */
class W3dChunk(
    val type: Int,
    val dataSize: Int,
    val containsSubChunks: Boolean,
    val dataOffset: Int,
    val children: List<W3dChunk>,
    private val source: ByteArray
) {
    val typeName: String get() = W3dChunkTypes.name(type)

    fun payloadReader(): BinReader = BinReader(source, dataOffset, dataOffset + dataSize)

    fun child(type: Int): W3dChunk? = children.firstOrNull { it.type == type }

    /** All chunks of the given type in this subtree, depth-first. */
    fun findAll(type: Int): List<W3dChunk> {
        val out = mutableListOf<W3dChunk>()
        fun walk(c: W3dChunk) {
            if (c.type == type) out += c
            c.children.forEach(::walk)
        }
        walk(this)
        return out
    }

    /** Indented human-readable rendering of the subtree, for inspection. */
    fun describe(indent: String = "", out: StringBuilder = StringBuilder()): StringBuilder {
        out.append(indent).append(typeName).append(" (").append(dataSize).append(" bytes)")
        if (containsSubChunks) out.append(" [container]")
        out.append('\n')
        children.forEach { it.describe("$indent  ", out) }
        return out
    }
}

/**
 * Parsed W3D_CHUNK_MESH_HEADER3 payload: the 116-byte W3dMeshHeader3Struct
 * from the runtime w3d_file.h. Field layout (all little-endian):
 *
 * ```
 *   0  u32      Version
 *   4  u32      Attributes          (a full u32 — NOT u16)
 *   8  char[16] MeshName
 *  24  char[16] ContainerName
 *  40  u32      NumTris
 *  44  u32      NumVertices
 *  48  u32      NumMaterials
 *  52  u32      NumDamageStages
 *  56  s32      SortLevel
 *  60  u32      PrelitVersion
 *  64  u32      FutureCounts[1]
 *  68  u32      VertexChannels
 *  72  u32      FaceChannels
 *  76  f32[3]   Min
 *  88  f32[3]   Max
 * 100  f32[3]   SphCenter
 * 112  f32      SphRadius
 * ```
 *
 * Stage-1 history (the fixture trap): the first version of this parser read
 * Attributes as u16 and invented NumQuads/NumPolys/NumNormals fields, and
 * the synthetic test fixture encoded the same wrong layout, so the suite
 * passed while every real mesh decoded with a 2-byte shift (vertex count 0,
 * garbage face counts, NUL-prefixed names). The fixture now encodes THIS
 * layout byte-by-byte; see README.
 */
data class W3dMeshHeader3(
    val version: Long,
    val attributes: Long,
    val meshName: String,
    val containerName: String,
    val numTris: Long,
    val numVertices: Long,
    val numMaterials: Long,
    val numDamageStages: Long,
    val sortLevel: Int,
    val prelitVersion: Long,
    val futureCounts: Long,
    val vertexChannels: Long,
    val faceChannels: Long,
    val min: Vec3,
    val max: Vec3,
    val sphereCenter: Vec3,
    val sphereRadius: Float
) {
    companion object {
        /** Exact size of W3dMeshHeader3Struct in the runtime header. */
        const val SIZE_BYTES = 116

        fun parse(chunk: W3dChunk): W3dMeshHeader3 {
            val r = chunk.payloadReader()
            if (r.remaining < SIZE_BYTES) {
                throw FormatException(
                    "MESH_HEADER3 payload too small: ${r.remaining} bytes (expected $SIZE_BYTES)"
                )
            }
            val version = r.u32le()
            val attributes = r.u32le()
            val meshName = r.fixedName(16)
            val containerName = r.fixedName(16)
            val numTris = r.u32le()
            val numVertices = r.u32le()
            val numMaterials = r.u32le()
            val numDamageStages = r.u32le()
            val sortLevel = r.u32le().toInt()
            val prelitVersion = r.u32le()
            val futureCounts = r.u32le()
            val vertexChannels = r.u32le()
            val faceChannels = r.u32le()
            fun vec(): Vec3 = Vec3(r.f32le(), r.f32le(), r.f32le())
            val min = vec()
            val max = vec()
            val center = vec()
            val radius = r.f32le()
            return W3dMeshHeader3(
                version, attributes, meshName, containerName,
                numTris, numVertices, numMaterials, numDamageStages,
                sortLevel, prelitVersion, futureCounts, vertexChannels, faceChannels,
                min, max, center, radius
            )
        }
    }
}

/** Vertex/face summary for one MESH chunk, merging header data with chunk sizes. */
data class W3dMeshInfo(
    val header: W3dMeshHeader3?,
    val vertexCountFromChunk: Int?,
    val triangleCountFromChunk: Int?
) {
    val name: String? get() = header?.meshName
    val vertexCount: Long? get() = header?.numVertices ?: vertexCountFromChunk?.toLong()
    /**
     * Faces = NumTris from the mesh header. W3D meshes are triangle-only —
     * there is no quad count in W3dMeshHeader3Struct (an earlier version of
     * this code invented one by misreading the layout). Falls back to the
     * TRIANGLES chunk size (W3dTriStruct is 32 bytes) when no header exists.
     */
    val faceCount: Long? get() = header?.numTris ?: triangleCountFromChunk?.toLong()
}

/** A whole .w3d file: the forest of top-level chunks. */
class W3dFile private constructor(val chunks: List<W3dChunk>) {

    fun meshes(): List<W3dMeshInfo> {
        val out = mutableListOf<W3dMeshInfo>()
        fun walk(c: W3dChunk) {
            if (c.type == W3dChunkTypes.MESH) {
                val headerChunk = c.child(W3dChunkTypes.MESH_HEADER3)
                val vertices = c.child(W3dChunkTypes.VERTICES)
                val triangles = c.child(W3dChunkTypes.TRIANGLES)
                out += W3dMeshInfo(
                    header = headerChunk?.let { W3dMeshHeader3.parse(it) },
                    vertexCountFromChunk = vertices?.let { it.dataSize / VERTEX_BYTES },
                    triangleCountFromChunk = triangles?.let { it.dataSize / TRIANGLE_BYTES }
                )
            }
            c.children.forEach(::walk)
        }
        chunks.forEach(::walk)
        return out
    }

    fun describe(): String {
        val sb = StringBuilder()
        chunks.forEach { it.describe("", sb) }
        return sb.toString()
    }

    companion object {
        /** W3dVectorStruct: 3 x f32. */
        const val VERTEX_BYTES = 12
        /** W3dTriStruct: Vindex[3] u32 + Attributes u32 + Normal (3 x f32) + Dist f32. */
        const val TRIANGLE_BYTES = 32

        fun parse(bytes: ByteArray): W3dFile = W3dFile(parseRange(bytes, 0, bytes.size))

        private fun parseRange(bytes: ByteArray, start: Int, end: Int): List<W3dChunk> {
            val out = mutableListOf<W3dChunk>()
            var pos = start
            while (pos < end) {
                if (end - pos < 8) {
                    throw FormatException("truncated W3D chunk header at offset $pos")
                }
                val r = BinReader(bytes, pos, end)
                val type = r.u32le().toInt()
                val rawSize = r.u32le()
                val hasSub = (rawSize and 0x8000_0000L) != 0L
                val size = (rawSize and 0x7FFF_FFFFL).toInt()
                val dataStart = pos + 8
                val dataEnd = dataStart + size
                if (dataEnd > end) {
                    throw FormatException(
                        "W3D chunk ${W3dChunkTypes.name(type)} at $pos declares $size bytes, overruns range end $end"
                    )
                }
                val children = if (hasSub) parseRange(bytes, dataStart, dataEnd) else emptyList()
                out += W3dChunk(type, size, hasSub, dataStart, children, bytes)
                pos = dataEnd
            }
            return out
        }
    }
}
