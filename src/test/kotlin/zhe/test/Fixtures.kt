package zhe.test

import java.io.ByteArrayOutputStream

/** Tiny byte assembler so fixtures are built field-by-field, exactly per spec. */
class ByteBuilder {
    private val out = ByteArrayOutputStream()
    fun u8(v: Int) = apply { out.write(v and 0xFF) }
    fun u16le(v: Int) = apply { u8(v); u8(v shr 8) }
    fun u32le(v: Long) = apply { for (i in 0..3) u8((v shr (8 * i)).toInt()) }
    fun u32be(v: Long) = apply { for (i in 3 downTo 0) u8((v shr (8 * i)).toInt()) }
    fun f32(v: Float) = u32le(v.toRawBits().toLong() and 0xFFFF_FFFFL)
    fun raw(b: ByteArray) = apply { out.write(b) }
    fun ascii(s: String) = raw(s.toByteArray(Charsets.US_ASCII))
    fun cString(s: String) = apply { ascii(s); u8(0) }
    /** Fixed-width name field, NUL-padded (W3D style). */
    fun fixedName(s: String, width: Int) = apply {
        val b = s.toByteArray(Charsets.US_ASCII)
        raw(b.copyOf(minOf(b.size, width)))
        repeat(width - minOf(b.size, width)) { u8(0) }
    }
    fun zeros(n: Int) = apply { repeat(n) { u8(0) } }
    fun build(): ByteArray = out.toByteArray()
    val size: Int get() = out.size()
}

object Fixtures {

    // ------------------------------------------------------------------ BIG
    /** A BIG archive with two tiny files, laid out exactly per the BIG spec. */
    fun bigArchive(): ByteArray {
        val data1 = "Hello BIG world".toByteArray(Charsets.US_ASCII)      // 15 bytes
        val data2 = byteArrayOf(1, 2, 3, 4)                                // 4 bytes
        val name1 = "Data\\INI\\Test.ini"
        val name2 = "Art\\Textures\\dot.dds"
        val indexSize = (8 + name1.length + 1) + (8 + name2.length + 1)
        val firstOffset = 16 + indexSize
        val off1 = firstOffset.toLong()
        val off2 = off1 + data1.size
        val total = off2 + data2.size
        return ByteBuilder()
            .ascii("BIGF")
            .u32le(total.toLong())       // archive size, little-endian
            .u32be(2)                    // file count, big-endian
            .u32be(firstOffset.toLong()) // first data offset, big-endian
            .u32be(off1).u32be(data1.size.toLong()).cString(name1)
            .u32be(off2).u32be(data2.size.toLong()).cString(name2)
            .raw(data1).raw(data2)
            .build()
    }

    // ------------------------------------------------------------------ INI
    /** Generals-dialect INI: two top-level objects, modules, bare nested blocks. */
    val iniText: String = """
        ; Test fixture in the Generals INI dialect
        Weapon TestGun
          PrimaryDamage = 30.0
          Range = 120 ; meters, inline comment
        End

        Object TestTank
          Body = ActiveBody ModuleTag_01
            MaxHealth = 400
            InitialHealth = 400
          End
          Behavior = AIUpdateInterface ModuleTag_02
            Turret
              TurnsPhysical = Yes
            End
          End
          Draw = W3DModelDraw ModuleTag_03
            DefaultConditionState
              Model = TestTankModel
            End
            ConditionState = FIRING_A
              Model = TestTankModelFire
            End
          End
          Geometry = Box
        End

        ControlBarScheme TestScheme
          ScreenCreationRes X:1640 Y:720
          Side America
          ImagePart
            Position X:1 Y:2
            ImageName TestImage
          End
        End
        """.trimIndent()

    // ------------------------------------------------------------------ W3D
    /**
     * W3dMeshHeader3Struct, byte-by-byte per the RUNTIME w3d_file.h — 116
     * bytes total. (The stage-1 original encoded a fictional 98-byte layout
     * with u16 Attributes and invented NumQuads/NumPolys/NumNormals fields,
     * exactly matching the parser's wrong assumption, so the tests passed
     * vacuously. Every field below is a distinct value so any offset shift
     * breaks several assertions at once.)
     */
    private fun meshHeader3Payload(): ByteArray = ByteBuilder()
        .u32le(0x00040002)              // 0:  Version 4.2
        .u32le(2)                       // 4:  Attributes (u32, NOT u16)
        .fixedName("TESTMESH", 16)      // 8:  MeshName
        .fixedName("TANKBOX", 16)       // 24: ContainerName
        .u32le(2)                       // 40: NumTris
        .u32le(4)                       // 44: NumVertices
        .u32le(1)                       // 48: NumMaterials
        .u32le(0)                       // 52: NumDamageStages
        .u32le(0)                       // 56: SortLevel (s32)
        .u32le(0)                       // 60: PrelitVersion
        .u32le(0)                       // 64: FutureCounts[1]
        .u32le(3)                       // 68: VertexChannels
        .u32le(1)                       // 72: FaceChannels
        .f32(-1f).f32(-1f).f32(0f)      // 76: bounds min
        .f32(1f).f32(1f).f32(2f)        // 88: bounds max
        .f32(0f).f32(0f).f32(1f)        // 100: sphere center
        .f32(1.5f)                      // 112: sphere radius
        .build()                        // = 116 bytes

    private fun chunk(type: Int, payload: ByteArray, container: Boolean): ByteArray {
        val sizeField = payload.size.toLong() or (if (container) 0x8000_0000L else 0L)
        return ByteBuilder().u32le(type.toLong()).u32le(sizeField).raw(payload).build()
    }

    /** One MESH container chunk holding MESH_HEADER3 + VERTICES + TRIANGLES. */
    fun w3dMesh(): ByteArray {
        val header3 = chunk(0x1F, meshHeader3Payload(), container = false)
        val verticesPayload = ByteBuilder()
            .f32(0f).f32(0f).f32(0f)
            .f32(1f).f32(0f).f32(0f)
            .f32(1f).f32(1f).f32(0f)
            .f32(0f).f32(1f).f32(0f)
            .build() // 4 vertices x 3 floats
        val vertices = chunk(0x02, verticesPayload, container = false)
        val triPayload = ByteBuilder()
            // W3dTriStruct is 32 bytes: Vindex[3] u32, Attributes u32,
            // Normal (3 x f32), Dist f32. (Stage-1 wrote 28-byte triangles,
            // dropping Attributes — another fixture/parser shared fiction.)
            .u32le(0).u32le(1).u32le(2).u32le(0).f32(0f).f32(0f).f32(1f).f32(0f)
            .u32le(1).u32le(3).u32le(2).u32le(0).f32(0f).f32(0f).f32(1f).f32(0f)
            .build() // 2 triangles x 32 bytes in the real W3dTriStruct layout
        val triangles = chunk(0x20, triPayload, container = false)
        val meshPayload = ByteBuilder().raw(header3).raw(vertices).raw(triangles).build()
        return chunk(0x00, meshPayload, container = true)
    }

    // ------------------------------------------------------------------ DDS
    /** 256x128 DXT5 texture header with 5 mip levels. */
    fun ddsDxt5(): ByteArray = ByteBuilder()
        .ascii("DDS ")
        .u32le(124)                     // header size
        .u32le(0x21007)                 // flags: CAPS|HEIGHT|WIDTH|PIXELFORMAT|MIPMAPCOUNT
        .u32le(128)                     // height
        .u32le(256)                     // width
        .u32le(32768)                   // linear size: (256/4)*(128/4)*16
        .u32le(0)                       // depth
        .u32le(5)                       // mipMapCount
        .zeros(44)                      // reserved
        .u32le(32)                      // pixel format size
        .u32le(0x4)                     // pf flags: FOURCC
        .ascii("DXT5")
        .u32le(0).zeros(16)             // rgb bit count + masks (unused for FourCC)
        .u32le(0x401008)                // caps: TEXTURE|MIPMAP|COMPLEX
        .u32le(0)                       // caps2
        .zeros(12)                      // caps3, caps4, reserved2
        .build()

    // ------------------------------------------------------------------ MAP
    /**
     * A literal-only RefPack encoder (valid RefPack: 0xE0 literal runs plus
     * the 0xFC end opcode carrying the final 0..3 bytes). Test-side only —
     * the engine itself only decompresses.
     */
    fun refPackLiteralOnly(data: ByteArray): ByteArray {
        val b = ByteBuilder()
        b.u8(0x10).u8(0xFB)
        b.u8(data.size shr 16).u8(data.size shr 8).u8(data.size) // u24 BE size
        var i = 0
        while (data.size - i > 3) {
            var n = minOf(112, data.size - i)
            n -= n % 4
            if (n == 0) break
            b.u8(0xE0 or ((n - 4) shr 2))
            b.raw(data.copyOfRange(i, i + n))
            i += n
        }
        val rem = data.size - i
        b.u8(0xFC or rem)
        b.raw(data.copyOfRange(i, data.size))
        return b.build()
    }

    /**
     * Hand-built RefPack stream exercising a 2-byte back-reference command:
     * literal "ABCD", copy 3 from offset 4 ("ABC"), copy 5 from offset 4
     * ("DABCD") -> "ABCDABCDABCD" (12 bytes).
     */
    fun refPackCopyVector(): ByteArray = ByteBuilder()
        .u8(0x10).u8(0xFB).u8(0).u8(0).u8(12) // header, size 12
        .u8(0xE0).ascii("ABCD")               // literal run of 4
        .u8(0x00).u8(0x03)                    // 2-byte cmd: plain 0, copy 3, offset 4
        .u8(0x08).u8(0x03)                    // 2-byte cmd: plain 0, copy 5, offset 4
        .u8(0xFC)                             // end, 0 trailing literals
        .build()

    private fun mapSection(id: Int, type: Int, value: ByteArray): ByteArray =
        ByteBuilder().u32le(id.toLong()).u16le(type).u32le(value.size.toLong()).raw(value).build()

    /** The decompressed CkMp stream of the synthetic map (see mapFile). */
    fun mapStream(): ByteArray {
        // Name table: ids count down 8..1, as in real files.
        val names = listOf(
            "HeightMapData", "WorldInfo", "ObjectsList", "WaypointsList", "BlendTileData",
            "mapName", "weather", "objectInitialHealth", "originalOwner"
        )
        val table = ByteBuilder().u32le(names.size.toLong())
        names.forEachIndexed { i, n ->
            table.u8(n.length).ascii(n).u32le((names.size - i).toLong())
        }
        val id = { n: String -> (names.size - names.indexOf(n)).toLong() }

        val heightMap = ByteBuilder()
            .u32le(4).u32le(3).u32le(1)          // width, height, border
            .u32le(1)                            // area count
            .u32le(2).u32le(1)                   // area pair (2, 1)
            .u32le(12)                           // sample count == 4*3
            .raw(byteArrayOf(10, 20, 30, 40, 50, 60, 70, 80, 90, 100, 110, 120))
            .build()

        val worldInfo = ByteBuilder()
            .u16le(2)                            // dict entries
            .u8(1).u16le(id("weather").toInt()).u8(0).u32le(7)              // weather = 7 (i32)
            .u8(3).u16le(id("mapName").toInt()).u8(0).u16le(8).ascii("MAP:Test") // mapName (ASCII)
            .build()

        val tank = "AmericaTankCrusader"
        val wp = "*Waypoints/Waypoint"
        val objects = ByteBuilder()
            // object 1: a tank with two properties
            .u32le(12).u16le(3).u32le(121)       // declared props, fieldA, fieldB
            .f32(10.5f).f32(20.25f).f32(3f).f32(0.5f) // x, y, z, angle
            .u32le(0)                            // fieldC
            .u16le(tank.length).ascii(tank)
            .u16le(2)                            // dict entries
            .u8(1).u16le(id("objectInitialHealth").toInt()).u8(0).u32le(900)
            .u8(3).u16le(id("originalOwner").toInt()).u8(0).u16le(4).ascii("team")
            // object 2: a waypoint with an empty property dictionary
            .u32le(10).u16le(3).u32le(122)
            .f32(100f).f32(200f).f32(0f).f32(0f)
            .u32le(0)
            .u16le(wp.length).ascii(wp)
            .u16le(0)
            .build()

        val waypoints = ByteBuilder()
            .u32le(2)                            // link count
            .u32le(1).u32le(2).u32le(2).u32le(3) // pairs (1,2), (2,3)
            .build()

        // BlendTileData v8 for the same 4x3 grid (12 cells): cell i gets
        // tile index i*4 + (i % 4) (source tile i, quadrant cycles); cell 5
        // blends, cell 6 extra-blends, cell 7 is a cliff cell; cliff-state
        // bits set at (0,0), (2,0) and (3,2).
        val blendTiles = ByteBuilder().u32le(12)
        for (i in 0 until 12) blendTiles.u16le(i * 4 + (i % 4))
        val blendIdx = ByteBuilder(); for (i in 0 until 12) blendIdx.u16le(if (i == 5) 1 else 0)
        val extraIdx = ByteBuilder(); for (i in 0 until 12) extraIdx.u16le(if (i == 6) 1 else 0)
        val cliffIdx = ByteBuilder(); for (i in 0 until 12) cliffIdx.u16le(if (i == 7) 1 else 0)
        val blend = ByteBuilder()
            .raw(blendTiles.build())
            .raw(blendIdx.build())
            .raw(extraIdx.build())
            .raw(cliffIdx.build())
            .u8(0x05).u8(0x00).u8(0x08)      // cliff-state: 3 rows x ceil(4/8)=1 byte
            .u32le(3)                        // numBitmapTiles
            .u32le(2)                        // numBlendedTiles (index 0 = implicit none)
            .u32le(2)                        // numCliffInfo (index 0 = implicit default)
            .u32le(1)                        // texture classes
            .u32le(0).u32le(3).u32le(2).u32le(0) // firstTile, numTiles, tilesPerRow, legacy
            .u16le(9).ascii("SnowType4")
            .u32le(0).u32le(0)               // numEdgeTiles, numEdgeTextureClasses
            // blend record 1: toward tile 9, horiz + right-diagonal + long-diagonal
            .u32le(9).u8(1).u8(0).u8(1).u8(0).u8(0).u8(1).u32le(-1).u32le(0x7ADA0000)
            // cliff record 1: tile 5, UV quad (0,0)-(0.5,0)-(0.5,0.5)-(0,0.5), flipped
            .u32le(5)
            .f32(0f).f32(0f).f32(0.5f).f32(0f).f32(0.5f).f32(0.5f).f32(0f).f32(0.5f)
            .u8(1).u8(0)
            .build()

        return ByteBuilder()
            .ascii("CkMp")
            .raw(table.build())
            .raw(mapSection(id("HeightMapData").toInt(), 4, heightMap))
            .raw(mapSection(id("WorldInfo").toInt(), 1, worldInfo))
            .raw(mapSection(id("ObjectsList").toInt(), 3, objects))
            .raw(mapSection(id("WaypointsList").toInt(), 1, waypoints))
            .raw(mapSection(id("BlendTileData").toInt(), 8, blend))
            .build()
    }

    /** A complete synthetic .map: EAR wrapper + RefPack-compressed CkMp stream. */
    fun mapFile(): ByteArray {
        val stream = mapStream()
        return ByteBuilder()
            .ascii("EAR").u8(0)
            .u32le(stream.size.toLong())
            .raw(refPackLiteralOnly(stream))
            .build()
    }

    /** 64x64 uncompressed 32-bit ARGB header, 1 mip level. */
    fun ddsArgb32(): ByteArray = ByteBuilder()
        .ascii("DDS ")
        .u32le(124)
        .u32le(0x1007)                  // flags: CAPS|HEIGHT|WIDTH|PIXELFORMAT
        .u32le(64)                      // height
        .u32le(64)                      // width
        .u32le(64 * 4)                  // pitch
        .u32le(0)
        .u32le(1)                       // mipMapCount
        .zeros(44)
        .u32le(32)
        .u32le(0x41)                    // pf flags: RGB | ALPHAPIXELS
        .ascii("    ")                  // no FourCC
        .u32le(32)                      // rgb bit count
        .u32le(0x00FF0000).u32le(0x0000FF00).u32le(0x000000FF).u32le(0xFF000000)
        .u32le(0x1000)                  // caps: TEXTURE
        .u32le(0)
        .zeros(12)
        .build()
}
