package zhe.dds

import zhe.io.FormatException

/**
 * A decoded DDS texture: [argb] pixels of mip level 0 in row-major order,
 * TOP row first (the DDS storage order), each pixel 0xAARRGGBB.
 *
 * The stage-1 [DdsParser] reads only the header; this decoder produces the
 * pixels. Supported: DXT1, DXT3, DXT5 block compression (the formats the
 * game's texture archives actually use — in TexturesZH.big: 3,462 DXT1/DXT5
 * files plus 4 DXT3), and uncompressed formats whose pixel format carries
 * RGB bit count + channel masks (ARGB32/XRGB32/RGB24/RGB565-style).
 * Mip levels beyond 0 are ignored; a DX10 header extension is rejected
 * (none occurs in the provided archives).
 */
class DdsImage(val width: Int, val height: Int, val argb: IntArray) {
    fun pixelAt(x: Int, y: Int): Int = argb[y * width + x]

    /** Mean RGB over the whole image, for sanity checks and reports. */
    fun averageColor(): Triple<Int, Int, Int> {
        var r = 0L; var g = 0L; var b = 0L
        for (p in argb) {
            r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF
        }
        val n = argb.size.coerceAtLeast(1)
        return Triple((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
    }

    companion object {
        /** Offset of mip level 0: 4-byte magic + 124-byte header. */
        private const val DATA_OFFSET = 128

        fun decode(bytes: ByteArray): DdsImage {
            val info = DdsParser.parse(bytes)
            if (info.isDx10) throw FormatException("DDS DX10 extended header not supported")
            val w = info.width; val h = info.height
            if (w <= 0 || h <= 0) throw FormatException("DDS has zero size: ${w}x$h")
            return when (info.fourCC) {
                "DXT1" -> decodeBlocks(bytes, w, h, blockBytes = 8, mode = AlphaMode.DXT1)
                "DXT3" -> decodeBlocks(bytes, w, h, blockBytes = 16, mode = AlphaMode.DXT3)
                "DXT5" -> decodeBlocks(bytes, w, h, blockBytes = 16, mode = AlphaMode.DXT5)
                null -> decodeUncompressed(bytes, info)
                else -> throw FormatException("unsupported DDS FourCC: ${info.fourCC}")
            }
        }

        private enum class AlphaMode { DXT1, DXT3, DXT5 }

        private fun u16le(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

        /** RGB565 -> 8-bit channels (bit replication). */
        private fun expand565(v: Int): Triple<Int, Int, Int> {
            val r = (v shr 11) and 0x1F; val g = (v shr 5) and 0x3F; val bl = v and 0x1F
            return Triple((r shl 3) or (r shr 2), (g shl 2) or (g shr 4), (bl shl 3) or (bl shr 2))
        }

        private fun pack(a: Int, r: Int, g: Int, b: Int): Int =
            (a shl 24) or (r shl 16) or (g shl 8) or b

        private fun decodeBlocks(
            bytes: ByteArray, w: Int, h: Int, blockBytes: Int, mode: AlphaMode
        ): DdsImage {
            val blocksX = (w + 3) / 4
            val blocksY = (h + 3) / 4
            val needed = DATA_OFFSET + blocksX * blocksY * blockBytes
            if (bytes.size < needed) {
                throw FormatException("DDS truncated: need $needed bytes for ${w}x$h level 0, have ${bytes.size}")
            }
            val out = IntArray(w * h)
            val palette = IntArray(4)
            val alphas = IntArray(16)
            for (by in 0 until blocksY) {
                for (bx in 0 until blocksX) {
                    val base = DATA_OFFSET + (by * blocksX + bx) * blockBytes
                    var colorOff = base
                    when (mode) {
                        AlphaMode.DXT1 -> for (i in 0 until 16) alphas[i] = 0xFF
                        AlphaMode.DXT3 -> {
                            // 8 bytes of explicit 4-bit alphas, low nibble = earlier pixel.
                            for (i in 0 until 16) {
                                val byte = bytes[base + i / 2].toInt() and 0xFF
                                val nib = if (i % 2 == 0) byte and 0x0F else byte shr 4
                                alphas[i] = nib * 17
                            }
                            colorOff = base + 8
                        }
                        AlphaMode.DXT5 -> {
                            // 2 endpoint alphas + 6 bytes of 3-bit indices (little-endian bit stream).
                            val a0 = bytes[base].toInt() and 0xFF
                            val a1 = bytes[base + 1].toInt() and 0xFF
                            val table = IntArray(8)
                            table[0] = a0; table[1] = a1
                            if (a0 > a1) {
                                for (i in 2..7) table[i] = ((8 - i) * a0 + (i - 1) * a1) / 7
                            } else {
                                for (i in 2..5) table[i] = ((6 - i) * a0 + (i - 1) * a1) / 5
                                table[6] = 0; table[7] = 255
                            }
                            var bits = 0L
                            for (k in 0 until 6) bits = bits or ((bytes[base + 2 + k].toLong() and 0xFF) shl (8 * k))
                            for (i in 0 until 16) alphas[i] = table[((bits shr (3 * i)) and 0x7).toInt()]
                            colorOff = base + 8
                        }
                    }
                    // Color block: two RGB565 endpoints + 4 bytes of 2-bit indices.
                    val c0 = u16le(bytes, colorOff)
                    val c1 = u16le(bytes, colorOff + 2)
                    val (r0, g0, b0) = expand565(c0)
                    val (r1, g1, b1) = expand565(c1)
                    val fourColor = mode != AlphaMode.DXT1 || c0 > c1
                    palette[0] = pack(0xFF, r0, g0, b0)
                    palette[1] = pack(0xFF, r1, g1, b1)
                    if (fourColor) {
                        palette[2] = pack(0xFF, (2 * r0 + r1) / 3, (2 * g0 + g1) / 3, (2 * b0 + b1) / 3)
                        palette[3] = pack(0xFF, (r0 + 2 * r1) / 3, (g0 + 2 * g1) / 3, (b0 + 2 * b1) / 3)
                    } else {
                        palette[2] = pack(0xFF, (r0 + r1) / 2, (g0 + g1) / 2, (b0 + b1) / 2)
                        palette[3] = 0 // transparent
                    }
                    val idxBits = bytes[colorOff + 4].toInt() and 0xFF or
                        ((bytes[colorOff + 5].toInt() and 0xFF) shl 8) or
                        ((bytes[colorOff + 6].toInt() and 0xFF) shl 16) or
                        ((bytes[colorOff + 7].toInt() and 0xFF) shl 24)
                    for (py in 0 until 4) {
                        val y = by * 4 + py
                        if (y >= h) break
                        for (px in 0 until 4) {
                            val x = bx * 4 + px
                            if (x >= w) break
                            val i = py * 4 + px
                            val ci = (idxBits shr (2 * i)) and 0x3
                            val col = palette[ci]
                            out[y * w + x] = if (mode == AlphaMode.DXT1) col
                                else pack(alphas[i], col shr 16 and 0xFF, col shr 8 and 0xFF, col and 0xFF)
                        }
                    }
                }
            }
            return DdsImage(w, h, out)
        }

        private fun decodeUncompressed(bytes: ByteArray, info: DdsInfo): DdsImage {
            val w = info.width; val h = info.height
            val bpp = info.rgbBitCount
            if (bpp != 16 && bpp != 24 && bpp != 32) {
                throw FormatException("unsupported DDS uncompressed depth: $bpp")
            }
            val bytesPerPixel = bpp / 8
            val needed = DATA_OFFSET + w * h * bytesPerPixel
            if (bytes.size < needed) {
                throw FormatException("DDS truncated: need $needed bytes for ${w}x$h uncompressed, have ${bytes.size}")
            }
            fun channel(value: Long, mask: Long): Int {
                if (mask == 0L) return 0
                val shift = mask.countTrailingZeroBits()
                val bits = mask.countOneBits()
                val raw = (value and mask) ushr shift
                val max = (1L shl bits) - 1
                return (raw * 255 / max).toInt()
            }
            val out = IntArray(w * h)
            var off = DATA_OFFSET
            for (i in out.indices) {
                var v = 0L
                for (k in 0 until bytesPerPixel) v = v or ((bytes[off + k].toLong() and 0xFF) shl (8 * k))
                off += bytesPerPixel
                val a = if (info.aMask != 0L) channel(v, info.aMask) else 0xFF
                out[i] = pack(a, channel(v, info.rMask), channel(v, info.gMask), channel(v, info.bMask))
            }
            return DdsImage(w, h, out)
        }
    }
}
