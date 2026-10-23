package zhe.test

import zhe.dds.DdsImage

/**
 * DDS pixel-decoder tests: synthetic DDS files assembled byte-by-byte
 * (128-byte header + hand-built DXT blocks) whose decoded pixels are known
 * exactly. Registered in runAllTests.
 */
fun testDdsImage() {
    // ---- DXT1, four-color mode (c0 > c1) ----
    // c0 = pure red 0xF800 -> (255,0,0); c1 = pure blue 0x001F -> (0,0,255).
    // palette2 = (2*c0+c1)/3 = (170,0,85); palette3 = (c0+2*c1)/3 = (85,0,170).
    val idx1 = intArrayOf(
        0, 1, 2, 3,
        3, 2, 1, 0,
        0, 0, 1, 1,
        2, 2, 3, 3
    )
    val dxt1 = ddsBytes(4, 4, "DXT1", dxtColorBlock(0xF800, 0x001F, idx1))
    val img1 = DdsImage.decode(dxt1)
    Check.eq("ddsimg.dxt1.width", 4, img1.width)
    Check.eq("ddsimg.dxt1.p00", 0xFFFF0000.toInt(), img1.pixelAt(0, 0))
    Check.eq("ddsimg.dxt1.p10", 0xFF0000FF.toInt(), img1.pixelAt(1, 0))
    Check.eq("ddsimg.dxt1.p20", (0xFF shl 24) or (170 shl 16) or 85, img1.pixelAt(2, 0))
    Check.eq("ddsimg.dxt1.p30", (0xFF shl 24) or (85 shl 16) or 170, img1.pixelAt(3, 0))
    Check.eq("ddsimg.dxt1.p01", (0xFF shl 24) or (85 shl 16) or 170, img1.pixelAt(0, 1))
    Check.eq("ddsimg.dxt1.p21", 0xFF0000FF.toInt(), img1.pixelAt(2, 1))
    Check.eq("ddsimg.dxt1.p03", (0xFF shl 24) or (170 shl 16) or 85, img1.pixelAt(0, 3))
    Check.eq("ddsimg.dxt1.p33", (0xFF shl 24) or (85 shl 16) or 170, img1.pixelAt(3, 3))

    // ---- DXT1, three-color + transparent mode (c0 <= c1) ----
    // c0 = black 0x0000, c1 = white 0xFFFF -> palette2 = (127,127,127); index 3 = transparent.
    val idxT = IntArray(16) { it % 4 }
    val dxt1t = ddsBytes(4, 4, "DXT1", dxtColorBlock(0x0000, 0xFFFF, idxT))
    val imgT = DdsImage.decode(dxt1t)
    Check.eq("ddsimg.dxt1t.p0", 0xFF000000.toInt(), imgT.pixelAt(0, 0))
    Check.eq("ddsimg.dxt1t.p1", 0xFFFFFFFF.toInt(), imgT.pixelAt(1, 0))
    Check.eq("ddsimg.dxt1t.p2", (0xFF shl 24) or (127 shl 16) or (127 shl 8) or 127, imgT.pixelAt(2, 0))
    Check.eq("ddsimg.dxt1t.p3transparent", 0, imgT.pixelAt(3, 0))

    // ---- DXT5: interpolated alpha (a0 > a1) + four-color block ----
    // a0=255, a1=0 -> table: 255, 0, 218, 182, 145, 109, 72, 36 (indices 0..7).
    val alphaIdx = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 7, 6, 5, 4, 3, 2, 1, 0)
    val alphaBlock = ByteArray(8)
    alphaBlock[0] = 255.toByte(); alphaBlock[1] = 0
    var bits = 0L
    for (i in 0 until 16) bits = bits or (alphaIdx[i].toLong() shl (3 * i))
    for (k in 0 until 6) alphaBlock[2 + k] = ((bits shr (8 * k)) and 0xFF).toByte()
    val dxt5 = ddsBytes(4, 4, "DXT5", alphaBlock + dxtColorBlock(0xF800, 0x001F, IntArray(16) { 0 }))
    val img5 = DdsImage.decode(dxt5)
    Check.eq("ddsimg.dxt5.alpha0", 255, (img5.pixelAt(0, 0) shr 24) and 0xFF)
    Check.eq("ddsimg.dxt5.alpha1", 0, (img5.pixelAt(1, 0) shr 24) and 0xFF)
    Check.eq("ddsimg.dxt5.alpha2", 218, (img5.pixelAt(2, 0) shr 24) and 0xFF)
    Check.eq("ddsimg.dxt5.alpha3", 182, (img5.pixelAt(3, 0) shr 24) and 0xFF)
    Check.eq("ddsimg.dxt5.alpha4", 145, (img5.pixelAt(0, 1) shr 24) and 0xFF)
    Check.eq("ddsimg.dxt5.alpha7", 36, (img5.pixelAt(3, 1) shr 24) and 0xFF)
    Check.eq("ddsimg.dxt5.rgbKept", 0xFF0000, img5.pixelAt(0, 0) and 0xFFFFFF)

    // ---- DXT3: explicit 4-bit alphas (x17), color block still four-color ----
    val a3 = ByteArray(8)
    for (i in 0 until 16) {
        val nib = i % 16
        if (i % 2 == 0) a3[i / 2] = (a3[i / 2].toInt() or nib).toByte()
        else a3[i / 2] = (a3[i / 2].toInt() or (nib shl 4)).toByte()
    }
    val dxt3 = ddsBytes(4, 4, "DXT3", a3 + dxtColorBlock(0x07E0, 0x0000, IntArray(16) { 2 }))
    val img3 = DdsImage.decode(dxt3)
    Check.eq("ddsimg.dxt3.alpha.p1", 17, (img3.pixelAt(1, 0) shr 24) and 0xFF)
    Check.eq("ddsimg.dxt3.alpha.p15", 255, (img3.pixelAt(3, 3) shr 24) and 0xFF)
    // index 2 with c0=green(0,255,0) > c1=black: (2*green)/3 -> g=170
    Check.eq("ddsimg.dxt3.color", (170 shl 8), img3.pixelAt(0, 0) and 0xFFFFFF)

    // ---- uncompressed ARGB32 via masks ----
    val px = ByteArray(4 * 2 * 4)
    fun putPx(i: Int, a: Int, r: Int, g: Int, b: Int) {
        px[i * 4] = b.toByte(); px[i * 4 + 1] = g.toByte(); px[i * 4 + 2] = r.toByte(); px[i * 4 + 3] = a.toByte()
    }
    putPx(0, 255, 10, 20, 30); putPx(1, 128, 200, 100, 50)
    val argbBytes = ddsBytes(2, 1, null, px,
        rgbBitCount = 32, rMask = 0x00FF0000, gMask = 0x0000FF00, bMask = 0x000000FF, aMask = 0xFF000000.toInt())
    val imgA = DdsImage.decode(argbBytes)
    Check.eq("ddsimg.argb.p0", (0xFF shl 24) or (10 shl 16) or (20 shl 8) or 30, imgA.pixelAt(0, 0))
    Check.eq("ddsimg.argb.p1", (128 shl 24) or (200 shl 16) or (100 shl 8) or 50, imgA.pixelAt(1, 0))

    // ---- non-multiple-of-4 dimensions clip cleanly (6x2 DXT1 = 2x1 blocks) ----
    val wide = ddsBytes(6, 2, "DXT1", dxtColorBlock(0xFFFF, 0x0000, IntArray(16) { 0 }) +
        dxtColorBlock(0xFFFF, 0x0000, IntArray(16) { 0 }))
    val imgW = DdsImage.decode(wide)
    Check.eq("ddsimg.clip.width", 6, imgW.width)
    Check.eq("ddsimg.clip.last", 0xFFFFFFFF.toInt(), imgW.pixelAt(5, 1))

    // ---- truncated data is rejected ----
    Check.throwsFormat("ddsimg.truncated") { DdsImage.decode(dxt1.copyOf(dxt1.size - 4)) }
}

/** One 8-byte DXT color block: two u16le endpoints + 2-bit indices, row-major. */
private fun dxtColorBlock(c0: Int, c1: Int, indices: IntArray): ByteArray {
    val b = ByteArray(8)
    b[0] = (c0 and 0xFF).toByte(); b[1] = ((c0 shr 8) and 0xFF).toByte()
    b[2] = (c1 and 0xFF).toByte(); b[3] = ((c1 shr 8) and 0xFF).toByte()
    for (row in 0 until 4) {
        var v = 0
        for (col in 0 until 4) v = v or (indices[row * 4 + col] shl (2 * col))
        b[4 + row] = v.toByte()
    }
    return b
}

/** A minimal DDS file: magic + 124-byte header + [payload] (mip count 1). */
private fun ddsBytes(
    width: Int, height: Int, fourCC: String?, payload: ByteArray,
    rgbBitCount: Int = 0, rMask: Int = 0, gMask: Int = 0, bMask: Int = 0, aMask: Int = 0
): ByteArray {
    val out = ByteArray(128 + payload.size)
    fun put32(off: Int, v: Int) {
        out[off] = (v and 0xFF).toByte(); out[off + 1] = ((v shr 8) and 0xFF).toByte()
        out[off + 2] = ((v shr 16) and 0xFF).toByte(); out[off + 3] = ((v shr 24) and 0xFF).toByte()
    }
    "DDS ".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
    put32(4, 124)                    // header size
    put32(8, 0x00001007)             // flags (caps|height|width|pixelformat)
    put32(12, height)
    put32(16, width)
    put32(20, payload.size)         // linear size
    put32(24, 0)                     // depth
    put32(28, 1)                     // mip count
    // pixel format at 76: size, flags, fourCC, rgbBitCount, masks
    put32(76, 32)
    put32(80, if (fourCC != null) 0x4 else 0x41)
    if (fourCC != null) fourCC.toByteArray(Charsets.US_ASCII).copyInto(out, 84)
    put32(88, rgbBitCount)
    put32(92, rMask); put32(96, gMask); put32(100, bMask); put32(104, aMask)
    put32(108, 0x1000)               // caps: TEXTURE
    payload.copyInto(out, 128)
    return out
}
