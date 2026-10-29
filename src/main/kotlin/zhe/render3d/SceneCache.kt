package zhe.render3d

import zhe.big.BigSource
import zhe.w3d.Vec3
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.IdentityHashMap

/**
 * On-disk cache for a built static scene (slice 13, "fast start"): the
 * baked terrain triangles plus the placed-object triangles of one map,
 * serialized once and reloaded on later launches so the expensive
 * phases — terrain bake, W3D extraction, texture decode — are skipped
 * entirely.
 *
 * This is DERIVED RENDER DATA ONLY. It never contains simulation state,
 * and the simulation is always rebuilt from the real archives, so the
 * cache cannot affect determinism. A cache entry is trusted only when
 * ALL of these hold:
 *  - the magic + [FORMAT_VERSION] match (bump the version whenever a
 *    build parameter that shapes the soup changes — pixelsPerCell, the
 *    scene builder rules, this format),
 *  - the source fingerprint matches the archives actually opened for
 *    the scene (see [sourceFingerprint]: any changed/added/removed
 *    game file invalidates),
 *  - the payload's streaming SHA-256 (v3; v2 used a field-by-field
 *    content hash) matches the header (any corruption, truncation,
 *    or absurd count rejects the whole entry).
 *
 * Any failure returns null from [load] and the caller rebuilds —
 * silently and safely. Writes are atomic: a temp file in the same
 * directory, then a rename over the target.
 */
object SceneCache {

    /**
     * v2 (slice 15): triangles also serialize their [BlendSpec]
     * (src/dst factors, alpha-test flag, depth-write flag) and the
     * content hash covers it — a v1 entry is rejected by the version
     * check and rebuilt, which also flushes pre-slice-15 scenes whose
     * terrain UVs predate the atlas gutter.
     *
     * v3 (slice 26): the payload is written and read in bulk chunks
     * instead of one DataOutputStream primitive per value (~17M calls
     * for a full scene), and integrity is a SHA-256 of the payload
     * BYTES, digested while streaming — v2 re-hashed the reconstructed
     * object graph field by field on every load (measured: of a 2.5 s
     * JVM cache load, ~1.9 s was per-primitive stream reads and
     * ~0.6 s the content hash). The field order is unchanged; only
     * the hash's meaning narrowed from "hash of the content" to "hash
     * of the bytes the content was read from", which is the integrity
     * property the loader actually needs. [contentHash] remains for
     * logical comparisons (probes/tests). v2 entries are rejected by
     * the version check and rebuilt once.
     */
    const val FORMAT_VERSION = 4

    private val MAGIC = byteArrayOf(0x5A, 0x48, 0x53, 0x43) // "ZHSC"

    // Load-side sanity caps: a corrupt header must be rejected BEFORE
    // it can drive a huge allocation.
    private const val MAX_TEXTURES = 8192
    private const val MAX_TEXTURE_DIM = 16384
    private const val MAX_TEXTURE_PIXELS = 1 shl 26 // 67M px per texture
    private const val MAX_TOTAL_PIXELS = 300_000_000L
    private const val MAX_TRIANGLES = 8_000_000

    /**
     * Slice 18: the per-map cache file name for a map entry — the
     * ONLY naming rule both the JVM probes and the Android loader
     * use, so a cache written by one is readable by the other and a
     * different map can never collide with (or poison) another's
     * entry. The source fingerprint already covers the feeding
     * archives; the file name carries the map identity. The legacy
     * "tundra-static-scene.bin" name is retired by this rule (a
     * first launch after the rename simply rebuilds that one scene).
     */
    fun fileNameForMap(mapEntryName: String): String {
        val base = mapEntryName.replace('/', '\\').substringAfterLast('\\')
            .removeSuffix(".map").removeSuffix(".MAP")
        val slug = StringBuilder()
        var lastDash = true
        for (c in base.lowercase()) {
            val ok = c in 'a'..'z' || c in '0'..'9'
            if (ok) {
                slug.append(c)
                lastDash = false
            } else if (!lastDash) {
                slug.append('-')
                lastDash = true
            }
        }
        var s = slug.toString().trim('-')
        if (s.isEmpty()) s = "map"
        return "scene-$s.bin"
    }

    /** A cacheable static scene: the triangle soup plus the two census
     *  numbers the status report shows (placed objects, terrain share). */
    class Data(
        val triangles: List<RenderTri>,
        val terrainTriangleCount: Int,
        val placedCount: Int
    )

    /**
     * Fingerprint of the archives a scene is derived from: for each
     * archive, its name, declared size, and a digest of its full entry
     * table (entry names/offsets/sizes). Computed from the indexes
     * only — streamed archives pay nothing but their index reads.
     * Order-independent (archives are sorted by name first).
     */
    fun sourceFingerprint(archives: List<Pair<String, BigSource>>): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun put(s: String) = md.update(s.toByteArray(Charsets.UTF_8))
        fun putLong(v: Long) {
            for (i in 7 downTo 0) md.update((v shr (8 * i)).toByte())
        }
        for ((name, src) in archives.sortedBy { it.first.lowercase() }) {
            put(name.lowercase()); putLong(src.declaredSize); putLong(src.entries.size.toLong())
            for (e in src.entries) {
                put(e.name); putLong(e.offset); putLong(e.size)
            }
        }
        return md.digest().toHex()
    }

    /**
     * Content hash of a [Data]: every triangle field (positions,
     * normals, UVs, colors, tint) and every texture pixel, with
     * textures identified by CONTENT (a digest of their own), so the
     * hash is comparable before and after a serialize/load round trip
     * even though the loaded textures are different instances.
     */
    fun contentHash(data: Data): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8)
        fun putInt(v: Int) {
            buf[0] = (v shr 24).toByte(); buf[1] = (v shr 16).toByte()
            buf[2] = (v shr 8).toByte(); buf[3] = v.toByte()
            md.update(buf, 0, 4)
        }
        fun putFloat(f: Float) = putInt(f.toRawBits())
        fun putVec(v: Vec3) { putFloat(v.x); putFloat(v.y); putFloat(v.z) }

        val textureDigests = IdentityHashMap<RenderTexture, ByteArray>()
        fun textureDigest(tex: RenderTexture): ByteArray = textureDigests.getOrPut(tex) {
            val tmd = MessageDigest.getInstance("SHA-256")
            val b = ByteArray(4)
            fun tInt(v: Int) {
                b[0] = (v shr 24).toByte(); b[1] = (v shr 16).toByte()
                b[2] = (v shr 8).toByte(); b[3] = v.toByte()
                tmd.update(b, 0, 4)
            }
            tInt(tex.width); tInt(tex.height)
            for (px in tex.argb) tInt(px)
            tmd.digest()
        }

        putInt(data.terrainTriangleCount); putInt(data.placedCount); putInt(data.triangles.size)
        for (tri in data.triangles) {
            putVec(tri.p0); putVec(tri.p1); putVec(tri.p2)
            putVec(tri.n0); putVec(tri.n1); putVec(tri.n2)
            val uv = tri.uv
            if (uv == null) {
                putInt(-1)
            } else {
                putInt(uv.size)
                for (f in uv) putFloat(f)
            }
            val tex = tri.texture
            if (tex == null) putInt(-1) else { putInt(1); md.update(textureDigest(tex)) }
            putInt(tri.flatColor); putInt(tri.tint)
            putInt(tri.blend.srcBlend); putInt(tri.blend.dstBlend)
            putInt(if (tri.blend.alphaTest) 1 else 0); putInt(if (tri.blend.depthWrite) 1 else 0)
            putInt(if (tri.twoSided) 1 else 0)
        }
        return md.digest().toHex()
    }

    /**
     * Serialize [data] to [file] under [fingerprint], atomically: the
     * bytes land in "<name>.tmp" first and are renamed over the target,
     * so a killed write never leaves a half-valid cache behind.
     * Throws on I/O failure or an unserializable texture — the caller
     * logs it and continues without a cache.
     *
     * Format v3: header (magic, version, fingerprint, payload hash),
     * then the payload — counts, texture table, triangles — written
     * through a digest stream in bulk chunks; the fixed-width hex
     * hash is patched into its header slot once the payload's digest
     * is known.
     *
     * Format v4 (slice 30): the per-triangle flags byte gains bit 2 —
     * the triangle's two-sided flag (D1 backface culling).
     */
    fun save(file: File, fingerprint: String, data: Data) {
        val table = textureTable(data.triangles)
        for (tex in table) {
            require(tex.argb.size == tex.width * tex.height) {
                "texture ${tex.width}x${tex.height} has ${tex.argb.size} pixels — not serializable"
            }
        }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        val md = MessageDigest.getInstance("SHA-256")
        BufferedOutputStream(FileOutputStream(tmp), BUFFER_BYTES).use { bos ->
            val head = DataOutputStream(bos)
            head.write(MAGIC)
            head.writeInt(FORMAT_VERSION)
            head.writeUTF(fingerprint)
            head.writeUTF(HASH_PLACEHOLDER)
            head.flush()
            val digest = DigestOutputStream(bos, md)
            val out = BulkWriter(digest)
            out.writeInt(data.terrainTriangleCount)
            out.writeInt(data.placedCount)
            out.writeInt(table.size)
            for (tex in table) {
                out.writeInt(tex.width)
                out.writeInt(tex.height)
                out.writeInt(tex.argb.size)
                for (px in tex.argb) out.writeInt(px)
            }
            out.writeInt(data.triangles.size)
            val index = IdentityHashMap<RenderTexture, Int>()
            table.forEachIndexed { i, tex -> index[tex] = i }
            for (tri in data.triangles) {
                writeVec(out, tri.p0); writeVec(out, tri.p1); writeVec(out, tri.p2)
                writeVec(out, tri.n0); writeVec(out, tri.n1); writeVec(out, tri.n2)
                val uv = tri.uv
                out.writeByte(
                    (if (uv != null) 1 else 0) or (if (tri.texture != null) 2 else 0) or
                        (if (tri.twoSided) 4 else 0)
                )
                if (uv != null) for (f in uv) out.writeFloat(f)
                if (tri.texture != null) out.writeInt(index[tri.texture]!!)
                out.writeInt(tri.flatColor)
                out.writeInt(tri.tint)
                out.writeByte(tri.blend.srcBlend)
                out.writeByte(tri.blend.dstBlend)
                out.writeByte(
                    (if (tri.blend.alphaTest) 1 else 0) or (if (tri.blend.depthWrite) 2 else 0)
                )
            }
            out.flush()
            digest.flush()
        }
        RandomAccessFile(tmp, "rw").use { raf ->
            raf.seek(hashOffset(fingerprint).toLong())
            raf.write(md.digest().toHex().toByteArray(Charsets.US_ASCII))
        }
        if (!tmp.renameTo(file)) {
            // POSIX rename replaces atomically; some filesystems refuse
            // to overwrite — fall back to delete + rename, and if that
            // also fails, drop the temp and say so.
            file.delete()
            if (!tmp.renameTo(file)) {
                tmp.delete()
                throw java.io.IOException("could not move cache into place: ${file.absolutePath}")
            }
        }
    }

    /**
     * Load a cache written by [save]. Returns null on ANY problem —
     * absent file, wrong magic/version, fingerprint mismatch, corrupt
     * or absurd payload, payload-hash mismatch. Never throws.
     */
    fun load(file: File, expectedFingerprint: String): Data? {
        if (!file.isFile) return null
        return try {
            FileInputStream(file).use { fis ->
                val raw = BufferedInputStream(fis, BUFFER_BYTES)
                val head = DataInputStream(raw)
                val magic = ByteArray(MAGIC.size)
                head.readFully(magic)
                if (!magic.contentEquals(MAGIC)) return null
                if (head.readInt() != FORMAT_VERSION) return null
                if (head.readUTF() != expectedFingerprint) return null
                val expectedHash = head.readUTF()
                // Everything after the header is payload: it streams
                // through the digest as the bulk reader consumes it, so
                // verification costs no extra pass over the data.
                val md = MessageDigest.getInstance("SHA-256")
                val digest = DigestInputStream(raw, md)
                val inp = BulkReader(digest)
                val terrainTriangleCount = inp.readInt()
                val placedCount = inp.readInt()
                if (terrainTriangleCount < 0 || placedCount < 0) return null

                val textureCount = inp.readInt()
                if (textureCount < 0 || textureCount > MAX_TEXTURES) return null
                val textures = ArrayList<RenderTexture>(textureCount)
                var totalPixels = 0L
                repeat(textureCount) {
                    val w = inp.readInt()
                    val h = inp.readInt()
                    val count = inp.readInt()
                    if (w < 0 || w > MAX_TEXTURE_DIM || h < 0 || h > MAX_TEXTURE_DIM) return null
                    if (count != w * h || count > MAX_TEXTURE_PIXELS) return null
                    totalPixels += count
                    if (totalPixels > MAX_TOTAL_PIXELS) return null
                    val argb = IntArray(count)
                    for (i in 0 until count) argb[i] = inp.readInt()
                    textures += RenderTexture(w, h, argb)
                }

                val triCount = inp.readInt()
                if (triCount < 0 || triCount > MAX_TRIANGLES) return null
                if (terrainTriangleCount > triCount) return null
                val tris = ArrayList<RenderTri>(triCount)
                repeat(triCount) {
                    val p0 = readVec(inp); val p1 = readVec(inp); val p2 = readVec(inp)
                    val n0 = readVec(inp); val n1 = readVec(inp); val n2 = readVec(inp)
                    val flags = inp.readByte()
                    if (flags and 0xF8 != 0) return null
                    val uv = if (flags and 1 != 0) FloatArray(6) { inp.readFloat() } else null
                    val twoSided = flags and 4 != 0
                    val texture = if (flags and 2 != 0) {
                        val idx = inp.readInt()
                        if (idx < 0 || idx >= textures.size) return null
                        textures[idx]
                    } else null
                    val flatColor = inp.readInt()
                    val tint = inp.readInt()
                    val srcBlend = inp.readByte()
                    val dstBlend = inp.readByte()
                    if (srcBlend !in 0..7 || dstBlend !in 0..7) return null
                    val blendFlags = inp.readByte()
                    if (blendFlags and 0xFC != 0) return null
                    val blend = BlendSpec(
                        srcBlend, dstBlend,
                        alphaTest = blendFlags and 1 != 0,
                        depthWrite = blendFlags and 2 != 0
                    )
                    tris += RenderTri(p0, p1, p2, n0, n1, n2, uv, texture, flatColor, tint, blend, twoSided = twoSided)
                }
                if (digest.read() != -1) return null // trailing garbage
                if (md.digest().toHex() != expectedHash) return null
                Data(tris, terrainTriangleCount, placedCount)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Distinct textures referenced by [tris], in first-appearance order. */
    private fun textureTable(tris: List<RenderTri>): List<RenderTexture> {
        val seen = IdentityHashMap<RenderTexture, Boolean>()
        val table = ArrayList<RenderTexture>()
        for (tri in tris) {
            val tex = tri.texture ?: continue
            if (seen.put(tex, true) == null) table += tex
        }
        return table
    }

    private fun writeVec(out: BulkWriter, v: Vec3) {
        out.writeFloat(v.x); out.writeFloat(v.y); out.writeFloat(v.z)
    }

    private fun readVec(inp: BulkReader): Vec3 =
        Vec3(inp.readFloat(), inp.readFloat(), inp.readFloat())

    /** Chunk size for the bulk payload streams (256 KiB). */
    private const val BUFFER_BYTES = 1 shl 18

    /** Fixed-width stand-in written in the hash slot before the payload
     *  digest exists; patched with the real hex digest after streaming. */
    private val HASH_PLACEHOLDER = "0".repeat(64)

    /** Byte offset of the hash hex inside the file: magic + version +
     *  UTF length prefix + fingerprint bytes + UTF length prefix.
     *  Fingerprints are lowercase hex (ASCII), so the modified-UTF-8
     *  length writeUTF emits equals the plain byte count. */
    private fun hashOffset(fingerprint: String): Int =
        MAGIC.size + 4 + 2 + fingerprint.toByteArray(Charsets.UTF_8).size + 2

    /**
     * Slice 26: chunk-buffered big-endian primitive writer — the same
     * byte layout DataOutputStream produces, without a virtual call
     * (and bounds work) per value.
     */
    private class BulkWriter(private val out: java.io.OutputStream) {
        private val buf = java.nio.ByteBuffer.allocate(BUFFER_BYTES)

        fun writeInt(v: Int) { ensure(4); buf.putInt(v) }
        fun writeFloat(f: Float) { ensure(4); buf.putFloat(f) }
        fun writeByte(v: Int) { ensure(1); buf.put(v.toByte()) }

        private fun ensure(n: Int) { if (buf.remaining() < n) flush() }

        fun flush() {
            buf.flip()
            out.write(buf.array(), 0, buf.limit())
            buf.clear()
        }
    }

    /**
     * Slice 26: chunk-buffered big-endian primitive reader, the mirror
     * of [BulkWriter]. Throws EOFException on a truncated payload,
     * which [load] maps to a cache miss like every other corruption.
     */
    private class BulkReader(private val inp: java.io.InputStream) {
        private val buf = ByteArray(BUFFER_BYTES)
        private var pos = 0
        private var limit = 0

        private fun ensure(n: Int) {
            if (limit - pos >= n) return
            val rem = limit - pos
            System.arraycopy(buf, pos, buf, 0, rem)
            pos = 0
            limit = rem
            while (limit < n) {
                val read = inp.read(buf, limit, buf.size - limit)
                if (read < 0) throw java.io.EOFException("scene cache payload truncated")
                limit += read
            }
        }

        fun readInt(): Int {
            ensure(4)
            val v = ((buf[pos].toInt() and 0xFF) shl 24) or
                ((buf[pos + 1].toInt() and 0xFF) shl 16) or
                ((buf[pos + 2].toInt() and 0xFF) shl 8) or
                (buf[pos + 3].toInt() and 0xFF)
            pos += 4
            return v
        }

        fun readFloat(): Float = Float.fromBits(readInt())

        /** Sign-extended byte, mirroring DataInputStream.readByte(). */
        fun readByte(): Int {
            ensure(1)
            return buf[pos++].toInt()
        }
    }

    private fun ByteArray.toHex(): String {
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            sb.append(Character.forDigit(v shr 4, 16)).append(Character.forDigit(v and 0xF, 16))
        }
        return sb.toString()
    }
}
