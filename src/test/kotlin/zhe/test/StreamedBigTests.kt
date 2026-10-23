package zhe.test

import zhe.big.BigArchive
import zhe.big.BigSource
import zhe.big.StreamedBigArchive
import zhe.render3d.TextureLibrary
import java.io.File

/**
 * Slice 11: the streaming BIG reader must be a drop-in twin of the
 * in-memory one — identical header fields, identical index (names,
 * offsets, sizes, order), identical lookup semantics, byte-identical
 * extraction. Proven on the synthetic fixture and, guarded like the
 * other real-asset tests, on the retail archives on this machine.
 */
fun testStreamedBig() {
    testStreamedBigFixture()
    testStreamedBigReal()
}

private fun testStreamedBigFixture() {
    val bytes = Fixtures.bigArchive()
    val tmp = File.createTempFile("zhe-streamed-fixture", ".big")
    try {
        tmp.writeBytes(bytes)
        val mem = BigArchive.parse(bytes)
        StreamedBigArchive(tmp).use { streamed ->
            compareSources("streamed.fixture", mem, streamed)
            Check.bytesEq(
                "streamed.fixture.extractPath",
                "Hello BIG world".toByteArray(Charsets.US_ASCII),
                streamed.extract("Data\\INI\\Test.ini")
            )
            Check.bytesEq(
                "streamed.fixture.extractEntry",
                byteArrayOf(1, 2, 3, 4),
                streamed.extract(mem.entries[1])
            )
        }
    } finally {
        tmp.delete()
    }

    val bad = File.createTempFile("zhe-streamed-bad", ".big")
    try {
        bad.writeBytes("XXXX".toByteArray() + ByteArray(32))
        Check.throwsFormat("streamed.badMagic") { StreamedBigArchive(bad) }
    } finally {
        bad.delete()
    }
}

/** Full index equality + sampled byte-exact extraction between two sources. */
private fun compareSources(tag: String, mem: BigArchive, streamed: BigSource) {
    Check.eq("$tag.magic", mem.magic, streamed.magic)
    Check.eq("$tag.declaredSize", mem.declaredSize, streamed.declaredSize)
    Check.eq("$tag.firstFileOffset", mem.firstFileOffset, streamed.firstFileOffset)
    Check.eq("$tag.entries", mem.entries, streamed.entries)
    // Lookup semantics: case-insensitive, '/' as separator, missing -> null.
    val probe = mem.entries.firstOrNull() ?: return
    Check.eq("$tag.findCase", mem.find(probe.name.uppercase()), streamed.find(probe.name.uppercase()))
    Check.eq(
        "$tag.findSlash",
        mem.find(probe.name.replace('\\', '/')),
        streamed.find(probe.name.replace('\\', '/'))
    )
    Check.eq("$tag.extractMissing", null, streamed.extract("no/such/entry.bin"))
    // Sampled extraction: first, last, and a stride through the index.
    val n = mem.entries.size
    val sampleIdx = sortedSetOf(0, n - 1, n / 2)
    var i = 0
    while (i < n) {
        sampleIdx += i
        i += maxOf(1, n / 7)
    }
    for (idx in sampleIdx) {
        val e = mem.entries[idx]
        Check.bytesEq("$tag.extract[$idx]", mem.extract(e), streamed.extract(e))
        Check.bytesEq("$tag.extractByName[$idx]", mem.extract(e), streamed.extract(e.name))
    }
}

private fun testStreamedBigReal() {
    val home = System.getenv("HOME") ?: return
    val candidates = listOf(
        File(home, "workspace/user/files/W3DZH.big"),
        File(home, "workspace/user/files/INIZH_0_awf8.big"),
        File(home, "workspace/user/files/MapsZH_2_7444.big"),
        File("data/TexturesZH.big"),
        File("data/TerrainZH.big"),
        File("data/Terrain.big"),
        File("data/W3D.big"),
        File("data/Textures.big")
    )
    for (file in candidates) {
        if (!file.exists()) continue
        val tag = "streamed.real.${file.name.lowercase().replace('.', '_')}"
        val mem = BigArchive.parse(file.readBytes())
        StreamedBigArchive(file).use { streamed ->
            compareSources(tag, mem, streamed)
        }
    }

    // Integration: a TextureLibrary over a streamed archive resolves the
    // same texture as the in-memory library (the slice-6 proof page).
    val texFile = File("data/TexturesZH.big")
    if (texFile.exists()) {
        val memLib = TextureLibrary(BigArchive.parse(texFile.readBytes()))
        StreamedBigArchive(texFile).use { streamed ->
            val streamLib = TextureLibrary(streamed)
            val a = memLib.resolve("avcrusader.tga")
            val b = streamLib.resolve("avcrusader.tga")
            Check.isTrue("streamed.library.resolves", b != null)
            if (a != null && b != null) {
                Check.eq("streamed.library.width", a.width, b.width)
                Check.eq("streamed.library.height", a.height, b.height)
                Check.isTrue("streamed.library.pixels", a.argb.contentEquals(b.argb))
            }
        }
    }
}
