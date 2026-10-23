package zhe.map

import zhe.io.BinReader
import zhe.io.FormatException

/**
 * A decoded TGA image: [argb] pixels in row-major order, TOP row first
 * (the file's origin bits are normalized away), each pixel 0xAARRGGBB.
 *
 * Supported: image types 1 (color-mapped), 2 (true-color), 3 (grayscale)
 * and their RLE variants 9/10/11; 8/16/24/32 bpp (16 bpp = RGB555, with the
 * top bit as alpha for color-map entries); color maps of 16/24/32 bpp.
 * That covers the game's terrain .tga files (uncompressed or RLE
 * true-color) and the 128x128 32bpp map-preview TGAs stored in MapsZH.big.
 */
class TgaImage(val width: Int, val height: Int, val argb: IntArray) {
    fun pixelAt(x: Int, y: Int): Int = argb[y * width + x]

    companion object {
        fun parse(bytes: ByteArray): TgaImage {
            if (bytes.size < 18) throw FormatException("TGA too small: ${bytes.size} bytes")
            val r = BinReader(bytes)
            val idLength = r.u8()
            val colorMapType = r.u8()
            val imageType = r.u8()
            val cmapStart = r.u16le()
            val cmapLength = r.u16le()
            val cmapDepth = r.u8()
            r.skip(4) // x/y origin
            val width = r.u16le()
            val height = r.u16le()
            val bpp = r.u8()
            val descriptor = r.u8()
            if (width <= 0 || height <= 0) throw FormatException("TGA has zero size: ${width}x$height")
            r.skip(idLength)

            val rle = when (imageType) {
                1, 2, 3 -> false
                9, 10, 11 -> true
                else -> throw FormatException("unsupported TGA image type: $imageType")
            }
            val baseType = if (rle) imageType - 8 else imageType

            // Color map (types 1/9): entries decoded to ARGB.
            var colorMap: IntArray? = null
            if (baseType == 1) {
                if (colorMapType != 1) throw FormatException("TGA color-mapped image without a color map")
                val entryBytes = (cmapDepth + 7) / 8
                colorMap = IntArray(cmapStart + cmapLength)
                for (i in 0 until cmapLength) {
                    colorMap[cmapStart + i] = readPixel(r, cmapDepth)
                    if (entryBytes == 0) throw FormatException("TGA color map depth 0")
                }
            } else if (colorMapType == 1) {
                r.skip(cmapLength * ((cmapDepth + 7) / 8))
            }

            val pixelCount = width * height
            val raw = IntArray(pixelCount)
            fun readOne(): Int = when (baseType) {
                3 -> {
                    val g = r.u8()
                    (0xFF shl 24) or (g shl 16) or (g shl 8) or g
                }
                1 -> {
                    val idx = when (bpp) {
                        8 -> r.u8()
                        16 -> r.u16le()
                        else -> throw FormatException("unsupported TGA index depth: $bpp")
                    }
                    val map = colorMap ?: throw FormatException("TGA color map missing")
                    if (idx !in map.indices) throw FormatException("TGA color index $idx out of range")
                    map[idx]
                }
                else -> readPixel(r, bpp)
            }

            if (!rle) {
                for (i in 0 until pixelCount) raw[i] = readOne()
            } else {
                var i = 0
                while (i < pixelCount) {
                    val packet = r.u8()
                    val count = (packet and 0x7F) + 1
                    if (packet and 0x80 != 0) {
                        val px = readOne()
                        repeat(count) { if (i < pixelCount) raw[i++] = px }
                    } else {
                        repeat(count) { if (i < pixelCount) raw[i++] = readOne() }
                    }
                }
            }

            // Normalize origin: descriptor bit 5 = top origin, bit 4 = right origin.
            val topOrigin = descriptor and 0x20 != 0
            val rightOrigin = descriptor and 0x10 != 0
            if (topOrigin && !rightOrigin) return TgaImage(width, height, raw)
            val out = IntArray(pixelCount)
            for (y in 0 until height) {
                val sy = if (topOrigin) y else height - 1 - y
                for (x in 0 until width) {
                    val sx = if (rightOrigin) width - 1 - x else x
                    out[y * width + x] = raw[sy * width + sx]
                }
            }
            return TgaImage(width, height, out)
        }

        /** One pixel in file channel order (BGR(A), or RGB555 for 16 bpp) as 0xAARRGGBB. */
        private fun readPixel(r: BinReader, bpp: Int): Int = when (bpp) {
            24 -> {
                val b = r.u8(); val g = r.u8(); val rd = r.u8()
                (0xFF shl 24) or (rd shl 16) or (g shl 8) or b
            }
            32 -> {
                val b = r.u8(); val g = r.u8(); val rd = r.u8(); val a = r.u8()
                (a shl 24) or (rd shl 16) or (g shl 8) or b
            }
            16 -> {
                val v = r.u16le()
                val rd = (v shr 10) and 0x1F; val g = (v shr 5) and 0x1F; val b = v and 0x1F
                val a = if (v and 0x8000 != 0) 0xFF else 0xFF // attribute bit; treat as opaque
                (a shl 24) or ((rd shl 3) shl 16) or ((g shl 3) shl 8) or (b shl 3)
            }
            8 -> {
                val g = r.u8()
                (0xFF shl 24) or (g shl 16) or (g shl 8) or g
            }
            else -> throw FormatException("unsupported TGA pixel depth: $bpp")
        }
    }
}
