package com.louay.zhkotlin

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Slice 9 self-test content: a complete miniature game archive built
 * entirely from code — a BIG holding one W3D model (a little radar
 * truck: hull + mast on the ROOT pivot, a spinning dish on the DISH
 * pivot) and one DDS checkerboard texture, plus an 80-frame animation
 * (dish spin + hull bob).
 *
 * The point is verification, not looks: the bytes are fed through the
 * engine's own BigArchive / W3dGeometryExtractor / W3dAnimationExtractor
 * / Animator / TextureLibrary, so a phone with NO game data still
 * exercises the whole pipeline end to end. If the dish spins in the
 * app, every decoder in the chain works.
 *
 * All layouts follow the parsers in zhe.* byte for byte (they are the
 * spec): BIG index is big-endian over a little-endian header size,
 * W3D chunks are (u32 type, u32 size with the 0x80000000 container
 * bit), animation channel keys are exactly lastFrame-firstFrame+1
 * values (no exporter padding — the decoder ignores padding anyway).
 */
object SelfTestArchive {
    const val W3D_ENTRY = "SELFTEST.W3D"
    const val DDS_ENTRY = "SELFTEST.DDS"
    const val NUM_FRAMES = 80
    const val FRAME_RATE = 30

    fun buildArchiveBytes(): ByteArray {
        val w3d = buildW3d()
        val dds = buildCheckerDds()
        return buildBig(listOf(W3D_ENTRY to w3d, DDS_ENTRY to dds))
    }

    // ------------------------------------------------------------ BIG

    private fun buildBig(files: List<Pair<String, ByteArray>>): ByteArray {
        val indexSize = files.sumOf { 8 + it.first.length + 1 }
        val firstData = 16 + indexSize
        var total = firstData
        for ((_, data) in files) total += data.size
        val out = ByteArrayOutputStream(total)
        val head = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        head.put("BIGF".toByteArray(Charsets.US_ASCII))
        head.putInt(total) // archive size: little-endian (the format's quirk)
        out.write(head.array(), 0, 8)
        val be = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        be.putInt(files.size)
        be.putInt(firstData)
        out.write(be.array())
        var offset = firstData
        val idx = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        for ((name, data) in files) {
            idx.clear()
            idx.putInt(offset)
            idx.putInt(data.size)
            out.write(idx.array())
            out.write(name.toByteArray(Charsets.US_ASCII))
            out.write(0)
            offset += data.size
        }
        for ((_, data) in files) out.write(data)
        return out.toByteArray()
    }

    // ------------------------------------------------------------ DDS

    /** 64x64 uncompressed ARGB32 checkerboard (8px checks). */
    private fun buildCheckerDds(): ByteArray {
        val w = 64
        val h = 64
        val out = ByteArrayOutputStream(128 + w * h * 4)
        val b = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        b.put("DDS ".toByteArray(Charsets.US_ASCII))
        b.putInt(124) // header size
        b.putInt(0x1007) // flags: CAPS | HEIGHT | WIDTH | PIXELFORMAT
        b.putInt(h)
        b.putInt(w)
        b.putInt(w * 4) // pitch
        b.putInt(0) // depth
        b.putInt(0) // mip count
        repeat(11) { b.putInt(0) } // reserved
        b.putInt(32) // pixel format size
        b.putInt(0x41) // pf flags: RGB | ALPHAPIXELS
        b.putInt(0) // fourCC (none)
        b.putInt(32) // rgb bit count
        b.putInt(0x00FF0000) // R mask
        b.putInt(0x0000FF00) // G mask
        b.putInt(0x000000FF) // B mask
        b.putInt(0xFF000000.toInt()) // A mask
        b.putInt(0x1000) // caps: TEXTURE
        b.putInt(0) // caps2
        b.putInt(0) // caps3
        b.putInt(0) // caps4
        b.putInt(0) // reserved2
        out.write(b.array())
        val px = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val check = ((x / 8) + (y / 8)) % 2 == 0
                val r: Int; val g: Int; val bl: Int
                if (check) { r = 255; g = 140; bl = 0 } else { r = 40; g = 44; bl = 52 }
                px.clear()
                px.putInt(bl or (g shl 8) or (r shl 16) or (0xFF shl 24))
                out.write(px.array())
            }
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------ W3D

    private class Chunk(val type: Int, val container: Boolean, val payload: ByteArray) {
        fun toBytes(): ByteArray {
            val head = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            head.putInt(type)
            head.putInt(if (container) (payload.size or Int.MIN_VALUE) else payload.size)
            return head.array() + payload
        }
    }

    private fun container(type: Int, vararg children: Chunk): Chunk {
        val body = ByteArrayOutputStream()
        for (c in children) body.write(c.toBytes())
        return Chunk(type, true, body.toByteArray())
    }

    private fun leaf(type: Int, payload: ByteArray): Chunk = Chunk(type, false, payload)

    private fun fixedName(s: String, len: Int): ByteArray {
        val out = ByteArray(len)
        val raw = s.toByteArray(Charsets.US_ASCII)
        System.arraycopy(raw, 0, out, 0, minOf(raw.size, len))
        return out
    }

    private fun floats(vararg v: Float): ByteArray {
        val b = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (f in v) b.putFloat(f)
        return b.array()
    }

    private class MeshData(
        val positions: FloatArray,
        val normals: FloatArray,
        val uvs: FloatArray,
        val tris: IntArray
    )

    /**
     * Axis-aligned box as 24 verts (4/face, crisp normals), 12 tris,
     * full-face UVs. Indices start at 0 — [merge] applies the offsets
     * when combining boxes into one mesh.
     */
    private fun box(
        cx: Float, cy: Float, cz: Float,
        sx: Float, sy: Float, sz: Float
    ): MeshData {
        val x0 = cx - sx / 2; val x1 = cx + sx / 2
        val y0 = cy - sy / 2; val y1 = cy + sy / 2
        val z0 = cz - sz / 2; val z1 = cz + sz / 2
        // face: normal, four corners (CCW seen from outside)
        val faces = arrayOf(
            floatArrayOf(1f, 0f, 0f, x1, y0, z0, x1, y1, z0, x1, y1, z1, x1, y0, z1), // +X
            floatArrayOf(-1f, 0f, 0f, x0, y1, z0, x0, y0, z0, x0, y0, z1, x0, y1, z1), // -X
            floatArrayOf(0f, 1f, 0f, x1, y1, z0, x0, y1, z0, x0, y1, z1, x1, y1, z1), // +Y
            floatArrayOf(0f, -1f, 0f, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1), // -Y
            floatArrayOf(0f, 0f, 1f, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1), // +Z
            floatArrayOf(0f, 0f, -1f, x0, y1, z0, x1, y1, z0, x1, y0, z0, x0, y0, z0) // -Z
        )
        val pos = ArrayList<Float>()
        val nrm = ArrayList<Float>()
        val uv = ArrayList<Float>()
        val tri = ArrayList<Int>()
        var vi = 0
        val uvFace = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        for (f in faces) {
            for (k in 0 until 4) {
                pos += f[3 + k * 3]; pos += f[4 + k * 3]; pos += f[5 + k * 3]
                nrm += f[0]; nrm += f[1]; nrm += f[2]
                uv += uvFace[k * 2]; uv += uvFace[k * 2 + 1]
            }
            tri += vi; tri += vi + 1; tri += vi + 2
            tri += vi; tri += vi + 2; tri += vi + 3
            vi += 4
        }
        return MeshData(
            pos.toFloatArray(), nrm.toFloatArray(), uv.toFloatArray(), tri.toIntArray()
        )
    }

    private fun merge(vararg parts: MeshData): MeshData {
        var vOff = 0
        val pos = ArrayList<Float>(); val nrm = ArrayList<Float>()
        val uv = ArrayList<Float>(); val tri = ArrayList<Int>()
        for (p in parts) {
            pos.addAll(p.positions.toList()); nrm.addAll(p.normals.toList()); uv.addAll(p.uvs.toList())
            for (i in p.tris) tri += i + vOff
            vOff += p.positions.size / 3
        }
        return MeshData(pos.toFloatArray(), nrm.toFloatArray(), uv.toFloatArray(), tri.toIntArray())
    }

    private fun meshChunk(meshName: String, data: MeshData): Chunk {
        val vertCount = data.positions.size / 3
        val triCount = data.tris.size / 3
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for (i in 0 until vertCount) {
            minX = minOf(minX, data.positions[i * 3]); maxX = maxOf(maxX, data.positions[i * 3])
            minY = minOf(minY, data.positions[i * 3 + 1]); maxY = maxOf(maxY, data.positions[i * 3 + 1])
            minZ = minOf(minZ, data.positions[i * 3 + 2]); maxZ = maxOf(maxZ, data.positions[i * 3 + 2])
        }
        val cx = (minX + maxX) / 2; val cy = (minY + maxY) / 2; val cz = (minZ + maxZ) / 2
        val radius = sqrt(
            ((maxX - minX) / 2).let { it * it } + ((maxY - minY) / 2).let { it * it } + ((maxZ - minZ) / 2).let { it * it }
        )
        // MESH_HEADER3: the 116-byte W3dMeshHeader3Struct layout.
        val hdr = ByteBuffer.allocate(116).order(ByteOrder.LITTLE_ENDIAN)
        hdr.putInt(0x00020000) // version 2.0
        hdr.putInt(0) // attributes
        hdr.put(fixedName(meshName, 16))
        hdr.put(fixedName("SELFTEST", 16)) // container name
        hdr.putInt(triCount)
        hdr.putInt(vertCount)
        hdr.putInt(1) // num materials
        hdr.putInt(0) // damage stages
        hdr.putInt(0) // sort level
        hdr.putInt(0) // prelit version
        hdr.putInt(0) // future counts
        hdr.putInt(0) // vertex channels
        hdr.putInt(0) // face channels
        hdr.putFloat(minX); hdr.putFloat(minY); hdr.putFloat(minZ)
        hdr.putFloat(maxX); hdr.putFloat(maxY); hdr.putFloat(maxZ)
        hdr.putFloat(cx); hdr.putFloat(cy); hdr.putFloat(cz)
        hdr.putFloat(radius)

        val triBytes = ByteBuffer.allocate(triCount * 32).order(ByteOrder.LITTLE_ENDIAN)
        for (t in 0 until triCount) {
            triBytes.putInt(data.tris[t * 3])
            triBytes.putInt(data.tris[t * 3 + 1])
            triBytes.putInt(data.tris[t * 3 + 2])
            repeat(20) { triBytes.put(0) } // attributes + face normal + distance
        }
        val texIds = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        texIds.putInt(0) // single texture for the whole mesh

        return container(
            0x00000000, // MESH
            leaf(0x0000001F, hdr.array()), // MESH_HEADER3
            leaf(0x00000002, floats(*data.positions)), // VERTICES
            leaf(0x00000003, floats(*data.normals)), // VERTEX_NORMALS
            leaf(0x00000020, triBytes.array()), // TRIANGLES
            container(
                0x00000030, // TEXTURES
                container(0x00000031, leaf(0x00000032, "SELFTEST.DDS".toByteArray(Charsets.US_ASCII))) // TEXTURE / TEXTURE_NAME
            ),
            container(
                0x00000038, // MATERIAL_PASS
                container(
                    0x00000048, // TEXTURE_STAGE
                    leaf(0x0000004A, floats(*data.uvs)), // STAGE_TEXCOORDS
                    leaf(0x00000049, texIds.array()) // TEXTURE_IDS
                )
            )
        )
    }

    private fun hierarchyChunk(): Chunk {
        val hdr = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
        hdr.putInt(0x00010000) // version
        hdr.put(fixedName("SELFTEST", 16))
        hdr.putInt(2) // pivot count
        hdr.putFloat(0f); hdr.putFloat(0f); hdr.putFloat(0f) // center
        fun pivot(name: String, parent: Int, tx: Float, ty: Float, tz: Float): ByteArray {
            val b = ByteBuffer.allocate(60).order(ByteOrder.LITTLE_ENDIAN)
            b.put(fixedName(name, 16))
            b.putInt(parent)
            b.putFloat(tx); b.putFloat(ty); b.putFloat(tz) // translation
            b.putFloat(0f); b.putFloat(0f); b.putFloat(0f) // euler
            b.putFloat(0f); b.putFloat(0f); b.putFloat(0f); b.putFloat(1f) // rotation quat xyzw
            return b.array()
        }
        return container(
            0x00000100, // HIERARCHY
            leaf(0x00000101, hdr.array()), // HIERARCHY_HEADER
            leaf(
                0x00000102, // PIVOTS
                pivot("ROOT", -1, 0f, 0f, 0f) + pivot("DISH", 0, 0f, 0f, 6.0f)
            )
        )
    }

    private fun hlodChunk(): Chunk {
        val hdr = ByteBuffer.allocate(68).order(ByteOrder.LITTLE_ENDIAN)
        hdr.putInt(0x00010000) // version
        hdr.put(fixedName("SELFTEST", 32)) // model name
        hdr.put(fixedName("SELFTEST", 32)) // hierarchy name
        fun sub(pivot: Int, name: String): Chunk {
            val b = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(pivot)
            b.put(fixedName(name, 32))
            return leaf(0x00000704, b.array()) // HLOD_SUB_OBJECT
        }
        val arrayHdr = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        arrayHdr.putInt(0) // version (the extractor does not read this chunk)
        arrayHdr.putInt(2) // sub-object count
        return container(
            0x00000700, // HLOD
            leaf(0x00000701, hdr.array()), // HLOD_HEADER
            container(
                0x00000702, // HLOD_LOD_ARRAY
                leaf(0x00000703, arrayHdr.array()), // HLOD_SUB_OBJECT_ARRAY_HEADER
                sub(0, "SELFTEST.BODY"),
                sub(1, "SELFTEST.DISH")
            )
        )
    }

    private fun animationChunk(): Chunk {
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.putInt(0x00010000) // version
        hdr.put(fixedName("SELFTEST", 16)) // animation name
        hdr.put(fixedName("SELFTEST", 16)) // hierarchy name
        hdr.putInt(NUM_FRAMES)
        hdr.putInt(FRAME_RATE)
        fun channel(pivot: Int, type: Int, vecLen: Int, values: FloatArray): Chunk {
            val head = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            head.putShort(0) // first frame
            head.putShort((NUM_FRAMES - 1).toShort()) // last frame
            head.putShort(vecLen.toShort())
            head.putShort(type.toShort())
            head.putShort(pivot.toShort())
            head.putShort(0) // pad
            return leaf(0x00000202, head.array() + floats(*values)) // ANIMATION_CHANNEL
        }
        // Dish spin: quaternion about +Z, one full turn over the loop.
        val quat = FloatArray(NUM_FRAMES * 4)
        for (f in 0 until NUM_FRAMES) {
            val half = PI * f / NUM_FRAMES // theta/2, theta = 2*pi*f/NUM_FRAMES
            quat[f * 4] = 0f
            quat[f * 4 + 1] = 0f
            quat[f * 4 + 2] = sin(half).toFloat()
            quat[f * 4 + 3] = cos(half).toFloat()
        }
        // Hull bob: Z translation delta, a gentle sine (0 at frame 0).
        val bob = FloatArray(NUM_FRAMES)
        for (f in 0 until NUM_FRAMES) {
            bob[f] = (0.5 * sin(2.0 * PI * f / NUM_FRAMES)).toFloat()
        }
        return container(
            0x00000200, // ANIMATION
            leaf(0x00000201, hdr.array()), // ANIMATION_HEADER
            channel(1, 6, 4, quat), // DISH pivot, quaternion
            channel(0, 2, 1, bob) // ROOT pivot, Z translation
        )
    }

    private fun buildW3d(): ByteArray {
        // Hull + mast ride the ROOT pivot; the dish rides the DISH pivot.
        val body = merge(
            box(0f, 0f, 1.3f, 10f, 5f, 2.6f), // hull
            box(0f, 0f, 4.3f, 1f, 1f, 3.4f) // mast (top reaches z=6.0)
        )
        val dish = merge(
            box(0f, 0f, 0f, 6f, 6f, 0.5f), // plate
            box(2.1f, 0f, 0.85f, 0.6f, 0.6f, 1.2f) // feed arm, off-center: rotation is visible
        )
        val out = ByteArrayOutputStream()
        out.write(meshChunk("BODY", body).toBytes())
        out.write(meshChunk("DISH", dish).toBytes())
        out.write(hierarchyChunk().toBytes())
        out.write(hlodChunk().toBytes())
        out.write(animationChunk().toBytes())
        return out.toByteArray()
    }
}
