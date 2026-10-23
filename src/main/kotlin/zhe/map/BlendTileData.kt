package zhe.map

import zhe.io.BinReader
import zhe.io.FormatException

/**
 * One texture class of a BlendTileData section: a named terrain texture
 * (the name keys into Terrain.ini's `Terrain` blocks; the block's `Texture`
 * field names the .tga file) whose image is a square grid of 64x64-pixel
 * tiles. [firstTile] is the class's first tile in SOURCE-tile units (see
 * [BlendTileData.sourceTileOf]); [numTiles] tiles follow it. [tilesPerRow]
 * is the file's "width" int: the image's grid width in tiles (4 on a
 * 256x256 image -> 16 tiles, 6 on a 384x384 "Large" texture -> 36 tiles;
 * numTiles == tilesPerRow^2 in every retail class observed).
 */
data class TerrainTextureClass(
    val firstTile: Int,
    val numTiles: Int,
    val tilesPerRow: Int,
    /** Legacy field the loader reads and discards (was an isGDF flag). */
    val legacy: Int,
    val name: String
) {
    /** Source-tile indices covered by this class: [firstTile, endTile). */
    val endTile: Int get() = firstTile + numTiles
    fun contains(sourceTile: Int): Boolean = sourceTile >= firstTile && sourceTile < endTile
}

/** An edge (blend-alpha) texture class; same layout as a texture class minus the legacy int. */
data class EdgeTextureClass(
    val firstTile: Int,
    val numTiles: Int,
    val tilesPerRow: Int,
    val name: String
) {
    val endTile: Int get() = firstTile + numTiles
    fun contains(sourceTile: Int): Boolean = sourceTile >= firstTile && sourceTile < endTile
}

/**
 * One blended-tile description (element 1.. of the section's blend table;
 * index 0 is the implicit "no blend" entry and is not stored). [tileIndex]
 * is the OTHER tile this cell blends toward, in the same x4 space as
 * [BlendTileData.tileIndices]. The direction bytes say which edges of the
 * cell the blend alpha covers; [customBlendEdgeClass] indexes the edge
 * texture classes (-1 = the standard alpha tiles).
 */
data class BlendTileRecord(
    val tileIndex: Int,
    val horiz: Boolean,
    val vert: Boolean,
    val rightDiagonal: Boolean,
    val leftDiagonal: Boolean,
    val inverted: Boolean,
    val longDiagonal: Boolean,
    val customBlendEdgeClass: Int
)

/**
 * One cliff description (element 1.. of the section's cliff table; index 0
 * is the implicit default and is not stored): the tile whose texture the
 * cliff cell stretches, plus 8 UV coordinates (u0,v0 .. u3,v3) relative to
 * that tile's texture-class region in the packed terrain texture.
 */
data class CliffTileRecord(
    val tileIndex: Int,
    val uv: FloatArray,
    val flip: Boolean,
    val mutant: Boolean
) {
    override fun equals(other: Any?): Boolean = other is CliffTileRecord &&
        tileIndex == other.tileIndex && uv.contentEquals(other.uv) &&
        flip == other.flip && mutant == other.mutant

    override fun hashCode(): Int {
        var h = tileIndex
        h = 31 * h + uv.contentHashCode()
        h = 31 * h + flip.hashCode()
        h = 31 * h + mutant.hashCode()
        return h
    }
}

/**
 * The fully decoded BlendTileData section of a .map file.
 *
 * On-disk layout (ground truth: the original loader,
 * `WorldHeightMap::ParseBlendTileData` in Core/GameEngineDevice, and the
 * WorldBuilder writer in GeneralsMD `WHeightMapEdit.cpp`, which saves at
 * K_BLEND_TILE_VERSION_8 — the section's Dict type tag IS the version, 8
 * on every retail map). After the leading tile count:
 *
 *   i16 tileIndices[count]          base tile per cell (see below)
 *   i16 blendIndices[count]         index into [blendedTiles]; 0 = no blend
 *   i16 extraBlendIndices[count]    (version >= 6) second blend layer; 0 = none
 *   i16 cliffIndices[count]         (version >= 5) index into [cliffTiles]; 0 = none
 *   u8  cellCliffState[height * ceil(width/8)]   (version >= 7; version 7
 *                                   itself was saved with the buggy row
 *                                   width (width+1)/8, version 8 uses
 *                                   (width+7)/8 — the loader mirrors both)
 *   i32 numBitmapTiles
 *   i32 numBlendedTiles
 *   i32 numCliffInfo                (version >= 5)
 *   i32 numTextureClasses, then per class: i32 firstTile, i32 numTiles,
 *        i32 width, i32 legacy, u16-length-prefixed ASCII name
 *   (version >= 4) i32 numEdgeTiles, i32 numEdgeTextureClasses, then per
 *        edge class: i32 firstTile, i32 numTiles, i32 width, name
 *   (numBlendedTiles - 1) blend records: i32 tileIndex, u8 horiz, u8 vert,
 *        u8 rightDiagonal, u8 leftDiagonal, u8 inverted,
 *        u8 longDiagonal (version >= 3), i32 customBlendEdgeClass
 *        (version >= 4), i32 sentinel == 0x7ADA0000
 *   (version >= 5) (numCliffInfo - 1) cliff records: i32 tileIndex,
 *        8 x f32 UV, u8 flip, u8 mutant
 *
 * The walk must end exactly at the section end; every blend record's
 * sentinel is verified — together these pin the layout on real data.
 *
 * Tile indices are in "x4 space": the terrain texture of a cell is a
 * 32x32 quadrant of a 64x64 source tile — `tileIndex ushr 2` is the
 * source tile and `tileIndex and 3` the quadrant (bit 0 = right half in
 * U, bit 1 = lower half in V; loader `getUVForNdx`). Texture classes are
 * ranged in source-tile units.
 *
 * Cross-check against rea-reference.md section 4.3: the reference's
 * "three parallel int16 tile-index arrays" are three of the four arrays
 * above (tile/blend/cliff, validated by the retail loader at +0x48/+0x4C/
 * +0x50 with two clamp bounds — texture-tile count and blend/cliff table
 * sizes); the fourth (extraBlend, the 3-way blend layer) is the one the
 * REA pass did not list separately.
 */
class BlendTileData(
    /** The section version (the Dict type tag; 8 on every retail map). */
    val version: Int,
    val width: Int,
    val height: Int,
    /** Cell count, == width * height; the section's leading i32, checked against the heightmap grid. */
    val tileCount: Int,
    val tileIndices: ShortArray,
    val blendIndices: ShortArray,
    val extraBlendIndices: ShortArray,
    val cliffIndices: ShortArray,
    /** Packed cliff-state bits: byte (y * rowBytes + x/8), bit (x % 8), LSB-first. Empty before version 7. */
    val cellCliffState: ByteArray,
    /** Row width in bytes of [cellCliffState]: (width+7)/8, or (width+1)/8 for version 7 files. */
    val cliffStateRowBytes: Int,
    val numBitmapTiles: Int,
    val textureClasses: List<TerrainTextureClass>,
    val numEdgeTiles: Int,
    val edgeTextureClasses: List<EdgeTextureClass>,
    /** Blend descriptions INCLUDING the implicit index-0 "none" record, so list index == file index. */
    val blendedTiles: List<BlendTileRecord>,
    /** Cliff descriptions INCLUDING the implicit index-0 default record. */
    val cliffTiles: List<CliffTileRecord>
) {
    /** Total source tiles covered by the texture classes (loader clamps indices against this family of bounds). */
    val numSourceTiles: Int get() = textureClasses.maxOfOrNull { it.endTile } ?: 0

    fun tileIndexAt(cell: Int): Int = tileIndices[cell].toInt()
    fun blendIndexAt(cell: Int): Int = blendIndices[cell].toInt()
    fun extraBlendIndexAt(cell: Int): Int = extraBlendIndices[cell].toInt()
    fun cliffIndexAt(cell: Int): Int = cliffIndices[cell].toInt()

    fun blendAt(cell: Int): BlendTileRecord? = blendedTiles.getOrNull(blendIndexAt(cell))
    fun extraBlendAt(cell: Int): BlendTileRecord? = blendedTiles.getOrNull(extraBlendIndexAt(cell))
    fun cliffAt(cell: Int): CliffTileRecord? = cliffTiles.getOrNull(cliffIndexAt(cell))

    /** The painted cliff-state bit of cell (x, y). */
    fun cliffStateAt(x: Int, y: Int): Boolean {
        if (cellCliffState.isEmpty()) return false
        val byte = cellCliffState[y * cliffStateRowBytes + (x shr 3)].toInt()
        return byte and (1 shl (x and 7)) != 0
    }

    companion object {
        /** Sentinel int that must terminate every stored blend record (FLAG_VAL in the loader). */
        const val BLEND_RECORD_FLAG: Int = 0x7ADA0000

        /** The texture class covering [sourceTile], or null if no class covers it (a broken/clamped index). */
        fun classFor(classes: List<TerrainTextureClass>, sourceTile: Int): TerrainTextureClass? =
            classes.firstOrNull { it.contains(sourceTile) }

        /** Source-tile half of a stored tile index (the x4 space: index = sourceTile*4 + quadrant). */
        fun sourceTileOf(tileIndex: Int): Int = tileIndex shr 2

        /** Quadrant of a stored tile index: bit 0 = right half (U), bit 1 = lower half (V). */
        fun quadrantOf(tileIndex: Int): Int = tileIndex and 3
    }
}

/** Parses a BlendTileData section value. [version] is the section's Dict type tag. */
fun parseBlendTileData(
    stream: ByteArray,
    offset: Int,
    size: Int,
    width: Int,
    height: Int,
    version: Int
): BlendTileData {
    val r = BinReader(stream, offset, offset + size)
    if (version !in 1..8) throw FormatException("unsupported BlendTileData version $version")
    val count = r.u32le().toInt()
    val expected = width * height
    if (count != expected) {
        throw FormatException("BlendTileData tile count $count != heightmap grid $width x $height ($expected)")
    }

    fun i16Array(n: Int): ShortArray {
        val a = ShortArray(n)
        for (i in 0 until n) a[i] = r.u16le().toShort()
        return a
    }

    val tileIndices = i16Array(count)
    val blendIndices = i16Array(count)
    val extraBlendIndices = if (version >= 6) i16Array(count) else ShortArray(count)
    val cliffIndices = if (version >= 5) i16Array(count) else ShortArray(count)

    var cliffStateRowBytes = 0
    var cellCliffState = ByteArray(0)
    if (version >= 7) {
        cliffStateRowBytes = if (version == 7) (width + 1) / 8 else (width + 7) / 8
        cellCliffState = r.bytes(height * cliffStateRowBytes)
    }

    val numBitmapTiles = r.u32le().toInt()
    val numBlendedTiles = r.u32le().toInt()
    val numCliffInfo = if (version >= 5) r.u32le().toInt() else 1
    if (numBitmapTiles <= 0 || numBitmapTiles >= 2048) {
        throw FormatException("implausible BlendTileData numBitmapTiles: $numBitmapTiles")
    }
    if (numBlendedTiles <= 0 || numBlendedTiles > 16192 + 1) {
        throw FormatException("implausible BlendTileData numBlendedTiles: $numBlendedTiles")
    }
    // numCliffInfo == 0 occurs on real retail maps (7 of 116): the loader's
    // "> 0" check is a DEBUG_ASSERTCRASH only, and with no cliff records the
    // table is just the implicit default entry. Anything larger than the
    // loader's table size is still corrupt.
    if (numCliffInfo < 0 || numCliffInfo > 32384 + 1) {
        throw FormatException("implausible BlendTileData numCliffInfo: $numCliffInfo")
    }

    fun asciiString(): String {
        val len = r.u16le()
        if (len > 512) throw FormatException("implausible BlendTileData string length: $len")
        val s = r.latin1(len)
        if (s.any { it.code < 32 || it.code > 126 }) {
            throw FormatException("non-printable BlendTileData class name: '$s'")
        }
        return s
    }

    val numTextureClasses = r.u32le().toInt()
    if (numTextureClasses <= 0 || numTextureClasses >= 200) {
        throw FormatException("implausible BlendTileData texture class count: $numTextureClasses")
    }
    val textureClasses = List(numTextureClasses) {
        TerrainTextureClass(
            firstTile = r.u32le().toInt(),
            numTiles = r.u32le().toInt(),
            tilesPerRow = r.u32le().toInt(),
            legacy = r.u32le().toInt(),
            name = asciiString()
        )
    }

    var numEdgeTiles = 0
    var edgeTextureClasses: List<EdgeTextureClass> = emptyList()
    if (version >= 4) {
        numEdgeTiles = r.u32le().toInt()
        val numEdgeClasses = r.u32le().toInt()
        if (numEdgeClasses < 0 || numEdgeClasses >= 200) {
            throw FormatException("implausible BlendTileData edge class count: $numEdgeClasses")
        }
        edgeTextureClasses = List(numEdgeClasses) {
            EdgeTextureClass(
                firstTile = r.u32le().toInt(),
                numTiles = r.u32le().toInt(),
                tilesPerRow = r.u32le().toInt(),
                name = asciiString()
            )
        }
    }

    val noneBlend = BlendTileRecord(0, false, false, false, false, false, false, -1)
    val blendedTiles = ArrayList<BlendTileRecord>(numBlendedTiles)
    blendedTiles += noneBlend
    for (i in 1 until numBlendedTiles) {
        val tileIndex = r.u32le().toInt()
        val horiz = r.u8() != 0
        val vert = r.u8() != 0
        val rightDiagonal = r.u8() != 0
        val leftDiagonal = r.u8() != 0
        val inverted = r.u8() != 0
        val longDiagonal = if (version >= 3) r.u8() != 0 else false
        val customEdge = if (version >= 4) r.u32le().toInt() else -1
        val flag = r.u32le().toInt()
        if (flag != BlendTileData.BLEND_RECORD_FLAG) {
            throw FormatException(
                "BlendTileData blend record $i: bad sentinel 0x${Integer.toHexString(flag)} (expected 0x7ada0000)"
            )
        }
        blendedTiles += BlendTileRecord(
            tileIndex, horiz, vert, rightDiagonal, leftDiagonal, inverted, longDiagonal, customEdge
        )
    }

    val defaultCliff = CliffTileRecord(0, FloatArray(8), false, false)
    val cliffTiles = ArrayList<CliffTileRecord>(numCliffInfo)
    cliffTiles += defaultCliff
    if (version >= 5) {
        for (i in 1 until numCliffInfo) {
            val tileIndex = r.u32le().toInt()
            val uv = FloatArray(8) { r.f32le() }
            val flip = r.u8() != 0
            val mutant = r.u8() != 0
            cliffTiles += CliffTileRecord(tileIndex, uv, flip, mutant)
        }
    }

    if (r.remaining != 0) {
        throw FormatException("BlendTileData has ${r.remaining} undecoded byte(s) at section end")
    }

    return BlendTileData(
        version = version,
        width = width,
        height = height,
        tileCount = count,
        tileIndices = tileIndices,
        blendIndices = blendIndices,
        extraBlendIndices = extraBlendIndices,
        cliffIndices = cliffIndices,
        cellCliffState = cellCliffState,
        cliffStateRowBytes = cliffStateRowBytes,
        numBitmapTiles = numBitmapTiles,
        textureClasses = textureClasses,
        numEdgeTiles = numEdgeTiles,
        edgeTextureClasses = edgeTextureClasses,
        blendedTiles = blendedTiles,
        cliffTiles = cliffTiles
    )
}
