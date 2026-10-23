package zhe.dds

import zhe.io.BinReader
import zhe.io.FormatException

/**
 * The header of a DirectDraw Surface (.dds) texture — the texture format used
 * for nearly all Generals artwork. The file is the 4-byte magic "DDS "
 * followed by the 124-byte DDS_HEADER; DXT1/3/5-compressed textures (the
 * common case) carry their block format as a FourCC in the pixel format.
 */
data class DdsInfo(
    val width: Int,
    val height: Int,
    val mipMapCount: Int,
    val flags: Long,
    val pitchOrLinearSize: Long,
    val depth: Int,
    val pixelFormatFlags: Long,
    /** FourCC such as "DXT1"/"DXT5", or null for uncompressed RGB formats. */
    val fourCC: String?,
    val rgbBitCount: Int,
    val rMask: Long,
    val gMask: Long,
    val bMask: Long,
    val aMask: Long,
    val caps: Long,
    val caps2: Long
) {
    /** True when the FourCC is "DX10" and a DDS_HEADER_DXT10 extension follows. */
    val isDx10: Boolean get() = fourCC == "DX10"

    val formatName: String
        get() = fourCC ?: when {
            rgbBitCount == 32 && aMask != 0L -> "ARGB32"
            rgbBitCount == 32 -> "XRGB32"
            rgbBitCount == 24 -> "RGB24"
            rgbBitCount == 16 -> "RGB16"
            else -> "UNKNOWN"
        }
}

object DdsParser {
    private const val DDPF_FOURCC = 0x00000004L

    fun parse(bytes: ByteArray): DdsInfo {
        val r = BinReader(bytes)
        val magic = r.latin1(4)
        if (magic != "DDS ") throw FormatException("not a DDS file: magic='$magic'")
        val headerSize = r.u32le()
        if (headerSize != 124L) throw FormatException("DDS header size is $headerSize, expected 124")
        val flags = r.u32le()
        val height = r.u32le().toInt()
        val width = r.u32le().toInt()
        val pitchOrLinearSize = r.u32le()
        val depth = r.u32le().toInt()
        val mipMapCount = r.u32le().toInt()
        r.skip(44) // dwReserved1[11]
        val pfSize = r.u32le()
        if (pfSize != 32L) throw FormatException("DDS pixel-format size is $pfSize, expected 32")
        val pfFlags = r.u32le()
        val fourCCRaw = r.latin1(4)
        val rgbBitCount = r.u32le().toInt()
        val rMask = r.u32le()
        val gMask = r.u32le()
        val bMask = r.u32le()
        val aMask = r.u32le()
        val caps = r.u32le()
        val caps2 = r.u32le()
        val fourCC = if ((pfFlags and DDPF_FOURCC) != 0L) fourCCRaw.trim() else null
        return DdsInfo(
            width, height, mipMapCount, flags, pitchOrLinearSize, depth,
            pfFlags, fourCC, rgbBitCount, rMask, gMask, bMask, aMask, caps, caps2
        )
    }
}
