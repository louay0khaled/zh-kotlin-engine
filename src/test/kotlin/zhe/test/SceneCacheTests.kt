package zhe.test

import zhe.big.BigArchive
import zhe.render3d.RenderTexture
import zhe.render3d.RenderTri
import zhe.render3d.SceneCache
import zhe.w3d.Vec3
import java.io.File
import java.nio.file.Files

/**
 * Slice 13: the static-scene disk cache — full round trip (build →
 * serialize → load → identical counts + content hash), rejection of
 * corrupt / foreign / mismatched entries, atomic-write hygiene, and
 * source-fingerprint stability.
 */
fun testSceneCache() {
    val dir = Files.createTempDirectory("scene-cache-test").toFile()
    try {
        // A representative soup: shared texture instances, a second
        // texture, untextured triangles, UV-less triangles, custom
        // colors and tints — every field variant the format carries.
        val texA = RenderTexture(2, 2, intArrayOf(0xFF112233.toInt(), 0xFF445566.toInt(), 0xFF778899.toInt(), 0xFFAABBCC.toInt()))
        val texB = RenderTexture(3, 1, intArrayOf(1, 2, 3))
        fun tri(tex: RenderTexture?, uv: FloatArray?, color: Int, tint: Int, seed: Float) = RenderTri(
            Vec3(seed, 0f, 0f), Vec3(seed + 1f, 0f, 0f), Vec3(seed, 1f, 0f),
            Vec3(0f, 0f, 1f), Vec3(0f, 0f, 1f), Vec3(0f, 0f, 1f),
            uv, tex, color, tint
        )
        val uv = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
        val tris = listOf(
            tri(texA, uv, 0xFF101010.toInt(), 0xFFFFFF, 0f),
            tri(texA, uv, 0xFF202020.toInt(), 0x3D6DB5, 10f),   // same texture instance as above
            tri(texB, uv, 0xFF303030.toInt(), 0xFFFFFF, 20f),
            tri(null, uv, 0xFF404040.toInt(), 0xFFFFFF, 30f),  // untextured
            tri(texB, null, 0xFF505050.toInt(), 0x808080, 40f), // UV-less
            tri(null, null, 0xFF606060.toInt(), 0xFFFFFF, 50f)
        )
        val data = SceneCache.Data(tris, terrainTriangleCount = 2, placedCount = 7)
        val fp = "fingerprint-under-test"
        val file = File(dir, "scene.bin")

        // ---- round trip ----
        SceneCache.save(file, fp, data)
        Check.isTrue("cache.file written", file.isFile)
        Check.isTrue("cache.no temp left", !File(dir, "scene.bin.tmp").exists())

        val loaded = SceneCache.load(file, fp)
        Check.isTrue("cache.load non-null", loaded != null)
        if (loaded != null) {
            Check.eq("cache.tri count", tris.size, loaded.triangles.size)
            Check.eq("cache.terrain count", 2, loaded.terrainTriangleCount)
            Check.eq("cache.placed count", 7, loaded.placedCount)
            Check.eq("cache.content hash", SceneCache.contentHash(data), SceneCache.contentHash(loaded))
            // Field-level spot checks beyond the hash.
            Check.eq("cache.tri0 flatColor", tris[0].flatColor, loaded.triangles[0].flatColor)
            Check.eq("cache.tri1 tint", tris[1].tint, loaded.triangles[1].tint)
            Check.eq("cache.tri2 p0", tris[2].p0, loaded.triangles[2].p0)
            Check.isTrue("cache.tri3 untextured", loaded.triangles[3].texture == null)
            Check.isTrue("cache.tri4 uv-less", loaded.triangles[4].uv == null)
            Check.isTrue("cache.tri5 uv-less + untextured", loaded.triangles[5].uv == null && loaded.triangles[5].texture == null)
            // Texture sharing survives: tris 0 and 1 referenced ONE
            // instance before, and must share one instance after.
            Check.isTrue(
                "cache.texture sharing preserved",
                loaded.triangles[0].texture != null &&
                    loaded.triangles[0].texture === loaded.triangles[1].texture
            )
            Check.isTrue(
                "cache.texture pixels",
                loaded.triangles[0].texture!!.argb.contentEquals(texA.argb) &&
                    loaded.triangles[2].texture!!.argb.contentEquals(texB.argb)
            )
            // Re-serializing the loaded data reproduces the file bytes
            // exactly — the strongest round-trip statement available.
            val file2 = File(dir, "scene2.bin")
            SceneCache.save(file2, fp, loaded)
            Check.bytesEq("cache.re-serialized bytes identical", file.readBytes(), file2.readBytes())
        }

        // ---- rejection paths: every one must yield null, never throw ----
        Check.isTrue("cache.wrong fingerprint rejected", SceneCache.load(file, "some-other-fingerprint") == null)
        Check.isTrue("cache.missing file rejected", SceneCache.load(File(dir, "absent.bin"), fp) == null)

        val garbage = File(dir, "garbage.bin")
        garbage.writeBytes(ByteArray(512) { (it * 37 + 11).toByte() })
        Check.isTrue("cache.garbage rejected", SceneCache.load(garbage, fp) == null)

        val valid = file.readBytes()
        val truncated = File(dir, "truncated.bin")
        truncated.writeBytes(valid.copyOf(valid.size / 2))
        Check.isTrue("cache.truncated rejected", SceneCache.load(truncated, fp) == null)

        // Flip one payload byte (past the header): the content hash
        // must catch it even though the structure still parses.
        val flipped = valid.copyOf()
        flipped[flipped.size - 8] = (flipped[flipped.size - 8] + 1).toByte()
        val corrupt = File(dir, "corrupt.bin")
        corrupt.writeBytes(flipped)
        Check.isTrue("cache.corrupted payload rejected", SceneCache.load(corrupt, fp) == null)

        // An empty triangle set is a legal cache entry too.
        val emptyFile = File(dir, "empty.bin")
        val emptyData = SceneCache.Data(emptyList(), 0, 0)
        SceneCache.save(emptyFile, fp, emptyData)
        val emptyLoaded = SceneCache.load(emptyFile, fp)
        Check.isTrue("cache.empty round trip", emptyLoaded != null && emptyLoaded.triangles.isEmpty())

        // ---- source fingerprint ----
        val arcBytes = Fixtures.bigArchive()
        val arc1 = BigArchive.parse(arcBytes)
        val arc2 = BigArchive.parse(arcBytes)
        val fp1 = SceneCache.sourceFingerprint(listOf("inizh.big" to arc1))
        val fp2 = SceneCache.sourceFingerprint(listOf("inizh.big" to arc2))
        Check.eq("cache.fingerprint stable for identical content", fp1, fp2)

        // A different archive (one entry renamed) must change it.
        val otherBytes = ByteBuilder()
            .ascii("BIGF").u32le(52).u32be(1).u32be(48)
            .u32be(48).u32be(4).cString("Art\\Textures\\other.dds")
            .raw(byteArrayOf(9, 9, 9, 9))
            .build()
        val arcOther = BigArchive.parse(otherBytes)
        val fpOther = SceneCache.sourceFingerprint(listOf("inizh.big" to arcOther))
        Check.isTrue("cache.fingerprint changes with content", fp1 != fpOther)

        // Adding an archive to the feeding set changes it; order doesn't.
        val fpBoth = SceneCache.sourceFingerprint(listOf("inizh.big" to arc1, "w3d.big" to arcOther))
        val fpBothReordered = SceneCache.sourceFingerprint(listOf("w3d.big" to arcOther, "inizh.big" to arc1))
        Check.isTrue("cache.fingerprint changes with archive set", fp1 != fpBoth)
        Check.eq("cache.fingerprint order-independent", fpBoth, fpBothReordered)
    } finally {
        dir.deleteRecursively()
    }
}
