package zhe.test

import zhe.big.BigArchive
import zhe.big.BigWriter
import zhe.big.StreamedBigArchive
import java.io.File

/**
 * Stage-4 slice 24: the BIG writer (zhe.big.BigWriter) — groundwork
 * for the Zero Hour UI override mod. An override .big only shadows
 * the retail files if it is spec-valid, so the writer is proven
 * three ways here:
 *  1. byte-for-byte equality with the hand-built fixture archive
 *     ([Fixtures.bigArchive]) that the reader tests already trust;
 *  2. round trip through BOTH readers (in-memory [BigArchive] and
 *     streamed [StreamedBigArchive]) with byte-identical payloads;
 *  3. header fields read back exactly as the format declares them.
 * The real-data round trip (skeleton mod over WindowZH.big payloads)
 * is proven by probe.GuiModProbe in build.sh. Registered in
 * runAllTests.
 */
fun testBigWriter() {
    testBigWriterMatchesFixture()
    testBigWriterRoundTrip()
    testBigWriterStreamedRoundTrip()
    testBigWriterEdgeCases()
    testBigWriterRejections()
}

private fun testBigWriterMatchesFixture() {
    val built = BigWriter.build(
        listOf(
            "Data\\INI\\Test.ini" to "Hello BIG world".toByteArray(Charsets.US_ASCII),
            "Art\\Textures\\dot.dds" to byteArrayOf(1, 2, 3, 4)
        )
    )
    Check.bytesEq("bigwriter.fixtureBytes", Fixtures.bigArchive(), built)
}

private fun testBigWriterRoundTrip() {
    val payloads = listOf(
        "Window\\Menus\\MainMenu.wnd" to "FILE_VERSION = 2;\n".toByteArray(Charsets.US_ASCII),
        "Window\\ControlBar.wnd" to ByteArray(1027) { (it * 31 + 7).toByte() },
        "Art\\Textures\\empty.dds" to ByteArray(0)
    )
    val bytes = BigWriter.build(payloads)
    val big = BigArchive.parse(bytes)
    Check.eq("bigwriter.magic", "BIGF", big.magic)
    Check.eq("bigwriter.declaredSize", bytes.size.toLong(), big.declaredSize)
    Check.eq("bigwriter.count", payloads.size, big.entries.size)
    // Index size = sum(8 + name + NUL); first payload starts right after it.
    val indexSize = payloads.sumOf { 8 + it.first.length + 1 }
    Check.eq("bigwriter.firstFileOffset", (16 + indexSize).toLong(), big.firstFileOffset)
    var expectedOffset = big.firstFileOffset
    for ((i, e) in big.entries.withIndex()) {
        Check.eq("bigwriter.entry[$i].name", payloads[i].first, e.name)
        Check.eq("bigwriter.entry[$i].offset", expectedOffset, e.offset)
        Check.eq("bigwriter.entry[$i].size", payloads[i].second.size.toLong(), e.size)
        expectedOffset += e.size
    }
    Check.eq("bigwriter.totalLayout", bytes.size.toLong(), expectedOffset)
    for ((name, payload) in payloads) {
        Check.bytesEq("bigwriter.extract[$name]", payload, big.extract(name))
    }
    // Lookup stays case-insensitive and separator-agnostic, as the game expects.
    Check.bytesEq("bigwriter.extractFolded", payloads[0].second, big.extract("window/menus/mainmenu.WND"))
}

private fun testBigWriterStreamedRoundTrip() {
    val payloads = listOf(
        "Data\\INI\\A.ini" to "alpha".toByteArray(Charsets.US_ASCII),
        "Data\\INI\\B.ini" to ByteArray(513) { (255 - it % 256).toByte() }
    )
    val tmp = File.createTempFile("zhe-bigwriter", ".big")
    try {
        tmp.writeBytes(BigWriter.build(payloads))
        StreamedBigArchive(tmp).use { big ->
            Check.eq("bigwriter.streamed.count", payloads.size, big.entries.size)
            for ((name, payload) in payloads) {
                Check.bytesEq("bigwriter.streamed.extract[$name]", payload, big.extract(name))
            }
        }
    } finally {
        tmp.delete()
    }
}

private fun testBigWriterEdgeCases() {
    val empty = BigWriter.build(emptyList())
    Check.eq("bigwriter.empty.size", 16, empty.size)
    val parsedEmpty = BigArchive.parse(empty)
    Check.eq("bigwriter.empty.count", 0, parsedEmpty.entries.size)
    Check.eq("bigwriter.empty.declaredSize", 16L, parsedEmpty.declaredSize)
    Check.eq("bigwriter.empty.firstFileOffset", 16L, parsedEmpty.firstFileOffset)

    val single = BigWriter.build(listOf("a.bin" to byteArrayOf(42)))
    val parsedSingle = BigArchive.parse(single)
    Check.eq("bigwriter.single.firstFileOffset", 16L + 8 + 5 + 1, parsedSingle.firstFileOffset)
    Check.bytesEq("bigwriter.single.payload", byteArrayOf(42), parsedSingle.extract("a.bin"))
}

private fun testBigWriterRejections() {
    fun rejects(name: String, block: () -> Unit) {
        val threw = try {
            block()
            false
        } catch (e: IllegalArgumentException) {
            true
        }
        Check.isTrue("bigwriter.rejects.$name", threw)
    }
    val p = byteArrayOf(1)
    rejects("duplicateExact") { BigWriter.build(listOf("A\\b.txt" to p, "A\\b.txt" to p)) }
    rejects("duplicateNormalized") { BigWriter.build(listOf("A\\b.txt" to p, "a/b.txt" to p)) }
    rejects("emptyName") { BigWriter.build(listOf("" to p)) }
    rejects("nulInName") { BigWriter.build(listOf("A\u0000B" to p)) }
    rejects("nonAscii") { BigWriter.build(listOf("Art\\نسيج.dds" to p)) }
}
