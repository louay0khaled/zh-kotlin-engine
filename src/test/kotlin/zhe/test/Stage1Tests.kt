package zhe.test

import zhe.big.BigArchive
import zhe.dds.DdsParser
import zhe.ini.IniParser
import zhe.io.FormatException
import zhe.map.BlendTileData
import zhe.map.MapArea
import zhe.map.RefPack
import zhe.map.TgaImage
import zhe.map.ZhMap
import zhe.w3d.W3dChunkTypes
import zhe.w3d.W3dFile
import kotlin.system.exitProcess

/** Minimal assertion harness: counts checks, prints failures, drives the exit code. */
object Check {
    var passed = 0
        private set
    var failed = 0
        private set
    private val failures = mutableListOf<String>()

    fun eq(name: String, expected: Any?, actual: Any?) {
        if (expected == actual) passed++
        else record(name, "expected <$expected> but was <$actual>")
    }

    fun isTrue(name: String, cond: Boolean) {
        if (cond) passed++ else record(name, "expected true")
    }

    fun bytesEq(name: String, expected: ByteArray, actual: ByteArray?) {
        if (actual != null && expected.contentEquals(actual)) passed++
        else record(name, "byte arrays differ (expected ${expected.size} bytes, got ${actual?.size})")
    }

    fun throwsFormat(name: String, block: () -> Unit) {
        try {
            block()
            record(name, "expected FormatException, nothing was thrown")
        } catch (e: FormatException) {
            passed++
        } catch (e: Exception) {
            record(name, "expected FormatException, got ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun record(name: String, why: String) {
        failed++
        failures += "$name: $why"
        println("  FAIL $name: $why")
    }

    fun summary(): Boolean {
        println("------------------------------------------------------------")
        if (failures.isEmpty()) {
            println("ALL TESTS PASSED: $passed/$passed checks")
        } else {
            println("TEST FAILURES: $failed of ${passed + failed} checks failed")
            failures.forEach { println("  - $it") }
        }
        return failures.isEmpty()
    }
}

fun runAllTests() {
    println("== BIG archive reader ==")
    testBig()
    println("== BIG streaming reader (slice 11) ==")
    testStreamedBig()
    println("== BIG writer (stage 4 slice 24: UI override mod groundwork) ==")
    testBigWriter()
    println("== INI parser ==")
    testIni()
    println("== W3D parser ==")
    testW3d()
    println("== DDS header parser ==")
    testDds()
    println("== DDS pixel decoder (DXT1/3/5 + uncompressed) ==")
    testDdsImage()
    println("== MAP parser (EAR/RefPack + CkMp dict) ==")
    testMap()
    println("== TGA image reader ==")
    testTga()
    println("== SIM kernel (stage 3) ==")
    testSim()
    println("== SIM tick rate 30/60 (stage 4 slice 10) ==")
    testTickRate()
    println("== AUDIO core (stage 4) ==")
    testAudio()
    println("== AUDIO WIRING (stage 4 slice 19) ==")
    testAudioWiring()
    println("== RENDER3D core (stage 4 slice 6) ==")
    testRender3d()
    println("== MATERIALS / ALPHA / BLEND (stage 4 slice 15) ==")
    testMaterials()
    println("== SCENE 3D (stage 4 slice 7) ==")
    testScene()
    println("== ANIMATION (stage 4 slice 8) ==")
    testAnim()
    println("== GAME SESSION (stage 4 slice 12) ==")
    testGame()
    println("== SCENE CACHE (stage 4 slice 13) ==")
    testSceneCache()
    println("== INSTANCED UNIT BATCHING + FRAME STATS (stage 4 slice 14) ==")
    testInstanceBatching()
    println("== UNIT ANIMATION: RIGS + CLIPS + POSE COMPOSER (stage 4 slice 16) ==")
    testUnitAnimation()
    println("== CONSTRUCTION + POWER (stage 4 slice 17) ==")
    testConstruction()
    println("== FACTION + MAP CHOICE (stage 4 slice 18) ==")
    testSkirmish()
    println("== SUPERWEAPONS + UPGRADES (stage 4 slice 20) ==")
    testSlice20()
    println("== COMMUNITY PATCH LAYER (stage 4 slice 21) ==")
    testPatchLayer()
    println("== GUI .wnd PARSER (stage 4 slice 22: original GUI foundation) ==")
    testGui()
    println("== CONTROL BAR + COMMAND SETS + SELECTION (parity slice, Track B) ==")
    testControlBar()
    println("== GENERAL'S POWERS: OCL CHAINS (stage 4 slice 29) ==")
    testGeneralPowers()
    println("== SHELL-FIRST STARTUP CONTRACT (stage 4 slice 25) ==")
    testShellFlow()
    println("== TEMPLATE STORE BINARY CACHE (stage 4 slice 26) ==")
    testTemplateStore()
    println("== APP DEFAULTS (stage 4 slice 26: 60 tps app rate) ==")
    testAppDefaults()
    println("== FX: PARTICLES + FXLISTS + CONDITION STATES + WHEELS (stage 4 slice 27) ==")
    testFx()
    println("== FX2: TREADS + ONE-SHOTS + SKINNING + FX PRIMITIVES (stage 4 slice 28) ==")
    testFx2()
    if (!Check.summary()) exitProcess(1)
}

private fun testBig() {
    val bytes = Fixtures.bigArchive()
    val big = BigArchive.parse(bytes)
    Check.eq("big.magic", "BIGF", big.magic)
    Check.eq("big.declaredSize", 90L, big.declaredSize)
    Check.eq("big.actualSize", 90, bytes.size)
    Check.eq("big.entryCount", 2, big.entries.size)
    Check.eq("big.entry1.name", "Data\\INI\\Test.ini", big.entries[0].name)
    Check.eq("big.entry1.offset", 71L, big.entries[0].offset)
    Check.eq("big.entry1.size", 15L, big.entries[0].size)
    Check.eq("big.entry2.name", "Art\\Textures\\dot.dds", big.entries[1].name)
    Check.eq("big.entry2.offset", 86L, big.entries[1].offset)
    Check.eq("big.entry2.size", 4L, big.entries[1].size)
    Check.bytesEq(
        "big.extract1",
        "Hello BIG world".toByteArray(Charsets.US_ASCII),
        big.extract("Data\\INI\\Test.ini")
    )
    Check.bytesEq("big.extract2", byteArrayOf(1, 2, 3, 4), big.extract("Art\\Textures\\dot.dds"))
    // Case-insensitive lookup, and '/' accepted as separator.
    Check.isTrue("big.find.caseInsensitive", big.find("data\\ini\\test.INI") != null)
    Check.isTrue("big.find.slashSeparator", big.find("Data/INI/Test.ini") != null)
    Check.eq("big.extract.missing", null, big.extract("nope.txt"))
    Check.throwsFormat("big.badMagic") { BigArchive.parse("XXXX".toByteArray() + ByteArray(32)) }
}

private fun testIni() {
    val doc = IniParser.parse(Fixtures.iniText)
    Check.eq("ini.topLevelCount", 3, doc.blocks.size)

    val gun = doc.find("Weapon", "TestGun")
    Check.isTrue("ini.weapon.found", gun != null)
    Check.eq("ini.weapon.damage", "30.0", gun?.field("PrimaryDamage"))
    Check.eq("ini.weapon.range.inlineCommentStripped", "120", gun?.field("Range"))
    Check.eq("ini.weapon.noChildren", 0, gun?.children?.size)

    val tank = doc.find("Object", "TestTank")
    Check.isTrue("ini.object.found", tank != null)
    Check.eq("ini.find.caseInsensitive", tank, doc.find("object", "testtank"))
    Check.eq("ini.object.scalarField", "Box", tank?.field("Geometry"))
    Check.eq(
        "ini.object.childKinds",
        listOf("Body", "Behavior", "Draw"),
        tank?.children?.map { it.kind }
    )

    val body = tank?.child("Body")
    Check.eq("ini.body.moduleClass", "ActiveBody", body?.moduleClass)
    Check.eq("ini.body.tag", "ModuleTag_01", body?.name)
    Check.eq("ini.body.maxHealth", "400", body?.field("MaxHealth"))
    Check.eq("ini.body.initialHealth", "400", body?.field("initialhealth"))

    val behavior = tank?.child("Behavior")
    val turret = behavior?.child("Turret")
    Check.isTrue("ini.behavior.turret.found", turret != null)
    Check.eq("ini.turret.turnsPhysical", "Yes", turret?.field("TurnsPhysical"))

    val draw = tank?.child("Draw")
    Check.eq("ini.draw.moduleClass", "W3DModelDraw", draw?.moduleClass)
    Check.eq(
        "ini.draw.childKinds",
        listOf("DefaultConditionState", "ConditionState"),
        draw?.children?.map { it.kind }
    )
    val firing = draw?.children?.getOrNull(1)
    Check.eq("ini.conditionState.name", "FIRING_A", firing?.name)
    Check.eq("ini.conditionState.model", "TestTankModelFire", firing?.field("Model"))
    Check.eq(
        "ini.defaultState.model", "TestTankModel",
        draw?.child("DefaultConditionState")?.field("Model")
    )

    // The UI dialect: bare `Key Value` fields with no '='.
    val scheme = doc.find("ControlBarScheme", "TestScheme")
    Check.isTrue("ini.scheme.found", scheme != null)
    Check.eq("ini.scheme.side.bareField", "America", scheme?.field("Side"))
    Check.eq("ini.scheme.res.bareField", "X:1640 Y:720", scheme?.field("ScreenCreationRes"))
    Check.eq("ini.scheme.childKinds", listOf("ImagePart"), scheme?.children?.map { it.kind })
    val part = scheme?.child("ImagePart")
    Check.eq("ini.imagePart.position", "X:1 Y:2", part?.field("Position"))
    Check.eq("ini.imagePart.imageName", "TestImage", part?.field("ImageName"))
}

private fun testW3d() {
    val bytes = Fixtures.w3dMesh()
    val w3d = W3dFile.parse(bytes)
    Check.eq("w3d.topLevelCount", 1, w3d.chunks.size)
    val mesh = w3d.chunks[0]
    Check.eq("w3d.mesh.type", W3dChunkTypes.MESH, mesh.type)
    Check.isTrue("w3d.mesh.isContainer", mesh.containsSubChunks)
    Check.eq(
        "w3d.mesh.childTypes",
        listOf(W3dChunkTypes.MESH_HEADER3, W3dChunkTypes.VERTICES, W3dChunkTypes.TRIANGLES),
        mesh.children.map { it.type }
    )
    Check.eq("w3d.mesh.childTypeNames",
        listOf("MESH_HEADER3", "VERTICES", "TRIANGLES"),
        mesh.children.map { it.typeName })

    val infos = w3d.meshes()
    Check.eq("w3d.meshInfo.count", 1, infos.size)
    val info = infos[0]
    Check.eq("w3d.mesh.name", "TESTMESH", info.name)
    Check.eq("w3d.mesh.containerName", "TANKBOX", info.header?.containerName)
    Check.eq("w3d.mesh.version", 0x00040002L, info.header?.version)
    Check.eq("w3d.mesh.vertexCount.header", 4L, info.header?.numVertices)
    Check.eq("w3d.mesh.vertexCount.chunk", 4, info.vertexCountFromChunk)
    Check.eq("w3d.mesh.vertexCount.merged", 4L, info.vertexCount)
    // Real W3dMeshHeader3Struct layout (runtime w3d_file.h): faces are
    // NumTris only — W3D has no quads, and there are no NumPolys/NumNormals
    // fields. Cross-checked against the TRIANGLES chunk (2 x 32-byte
    // W3dTriStruct) so header and chunk sizes must agree.
    Check.eq("w3d.mesh.faceCount", 2L, info.faceCount)
    Check.eq("w3d.mesh.triangleCount.chunk", 2, info.triangleCountFromChunk)
    Check.eq("w3d.mesh.header3Size", 116, mesh.child(W3dChunkTypes.MESH_HEADER3)?.dataSize)
    Check.eq("w3d.mesh.attributes", 2L, info.header?.attributes)
    Check.eq("w3d.mesh.numMaterials", 1L, info.header?.numMaterials)
    Check.eq("w3d.mesh.numDamageStages", 0L, info.header?.numDamageStages)
    Check.eq("w3d.mesh.vertexChannels", 3L, info.header?.vertexChannels)
    Check.eq("w3d.mesh.faceChannels", 1L, info.header?.faceChannels)
    Check.eq("w3d.mesh.boundsMaxZ", 2.0f, info.header?.max?.z)
    Check.eq("w3d.mesh.sphereRadius", 1.5f, info.header?.sphereRadius)
    Check.throwsFormat("w3d.truncated") { W3dFile.parse(bytes.copyOf(10)) }
}

private fun testDds() {
    val dxt5 = DdsParser.parse(Fixtures.ddsDxt5())
    Check.eq("dds.dxt5.width", 256, dxt5.width)
    Check.eq("dds.dxt5.height", 128, dxt5.height)
    Check.eq("dds.dxt5.mips", 5, dxt5.mipMapCount)
    Check.eq("dds.dxt5.fourCC", "DXT5", dxt5.fourCC)
    Check.eq("dds.dxt5.formatName", "DXT5", dxt5.formatName)
    Check.eq("dds.dxt5.linearSize", 32768L, dxt5.pitchOrLinearSize)
    Check.isTrue("dds.dxt5.notDx10", !dxt5.isDx10)

    val argb = DdsParser.parse(Fixtures.ddsArgb32())
    Check.eq("dds.argb.width", 64, argb.width)
    Check.eq("dds.argb.height", 64, argb.height)
    Check.eq("dds.argb.mips", 1, argb.mipMapCount)
    Check.eq("dds.argb.fourCC", null, argb.fourCC)
    Check.eq("dds.argb.formatName", "ARGB32", argb.formatName)
    Check.eq("dds.argb.bitCount", 32, argb.rgbBitCount)
    Check.eq("dds.argb.aMask", 0xFF000000L, argb.aMask)

    Check.throwsFormat("dds.badMagic") { DdsParser.parse(ByteArray(128)) }
}

private fun testMap() {
    // RefPack: literal runs + 2-byte back-reference command.
    val vec = Fixtures.refPackCopyVector()
    Check.bytesEq(
        "map.refpack.copyVector",
        "ABCDABCDABCD".toByteArray(Charsets.US_ASCII),
        RefPack.decompress(vec, 0, 12)
    )
    Check.throwsFormat("map.refpack.badHeader") { RefPack.decompress(ByteArray(16), 0, 0) }

    // Full synthetic map, EAR-wrapped and RefPack-compressed.
    val map = ZhMap.parse(Fixtures.mapFile())
    Check.eq("map.sectionCount", 5, map.sections.size)
    Check.eq(
        "map.sectionNames",
        listOf("HeightMapData", "WorldInfo", "ObjectsList", "WaypointsList", "BlendTileData"),
        map.sections.map { it.name }
    )
    Check.eq("map.sectionTypes", listOf(4, 1, 3, 1, 8), map.sections.map { it.typeTag })

    val hm = map.heightMap
    Check.isTrue("map.heightMap.present", hm != null)
    if (hm != null) {
        Check.eq("map.heightMap.width", 4, hm.width)
        Check.eq("map.heightMap.height", 3, hm.height)
        Check.eq("map.heightMap.border", 1, hm.borderSize)
        Check.eq("map.heightMap.areas", listOf(MapArea(2, 1)), hm.areas)
        Check.eq("map.heightMap.samples", 12, hm.samples.size)
        Check.eq("map.heightMap.min", 10, hm.minSample)
        Check.eq("map.heightMap.max", 120, hm.maxSample)
        Check.eq("map.heightMap.sampleAt", 120, hm.sampleAt(3, 2))
    }

    Check.eq("map.world.size", 2, map.worldProperties.size)
    Check.eq("map.world.weather", 7, map.worldProperties.firstOrNull { it.key == "weather" }?.value)
    Check.eq("map.name", "MAP:Test", map.mapName)

    Check.eq("map.objects.count", 2, map.objects.size)
    val tank = map.objects[0]
    Check.eq("map.obj0.type", "AmericaTankCrusader", tank.typeName)
    Check.eq("map.obj0.x", 10.5f, tank.x)
    Check.eq("map.obj0.y", 20.25f, tank.y)
    Check.eq("map.obj0.z", 3f, tank.z)
    Check.eq("map.obj0.angle", 0.5f, tank.angle)
    Check.eq("map.obj0.declaredProps", 12, tank.declaredPropertyCount)
    Check.eq("map.obj0.fieldA", 3, tank.headerFieldA)
    Check.eq("map.obj0.fieldB", 121L, tank.headerFieldB)
    Check.eq("map.obj0.fieldC", 0L, tank.headerFieldC)
    Check.eq("map.obj0.propCount", 2, tank.properties.size)
    Check.eq("map.obj0.health", 900, tank.property("objectInitialHealth"))
    Check.eq("map.obj0.owner", "team", tank.property("originalOwner"))
    Check.isTrue("map.obj0.notWaypoint", !tank.isWaypoint)

    Check.eq("map.waypoints.count", 1, map.waypoints.size)
    Check.eq("map.waypoints.type", "*Waypoints/Waypoint", map.waypoints[0].typeName)
    Check.eq("map.waypointLinks", listOf(1 to 2, 2 to 3), map.waypointLinks)

    // BlendTileData v8: full decode of the synthetic 4x3 section.
    val bt = map.blendTile
    Check.isTrue("map.blend.present", bt != null)
    if (bt != null) {
        Check.eq("map.blend.version", 8, bt.version)
        Check.eq("map.blend.count", 12, bt.tileCount)
        Check.eq("map.blend.tile0", 0, bt.tileIndexAt(0))
        Check.eq("map.blend.tile5", 21, bt.tileIndexAt(5)) // source tile 5, quadrant 1
        Check.eq("map.blend.tile11", 47, bt.tileIndexAt(11))
        Check.eq("map.blend.srcTile", 5, BlendTileData.sourceTileOf(bt.tileIndexAt(5)))
        Check.eq("map.blend.quadrant", 1, BlendTileData.quadrantOf(bt.tileIndexAt(5)))
        Check.eq("map.blend.blendAt5", 1, bt.blendIndexAt(5))
        Check.eq("map.blend.blendAt0", 0, bt.blendIndexAt(0))
        Check.eq("map.blend.extraAt6", 1, bt.extraBlendIndexAt(6))
        Check.eq("map.blend.cliffAt7", 1, bt.cliffIndexAt(7))
        Check.isTrue("map.blend.state00", bt.cliffStateAt(0, 0))
        Check.isTrue("map.blend.state10", !bt.cliffStateAt(1, 0))
        Check.isTrue("map.blend.state20", bt.cliffStateAt(2, 0))
        Check.isTrue("map.blend.state32", bt.cliffStateAt(3, 2))
        Check.isTrue("map.blend.state02", !bt.cliffStateAt(0, 2))
        Check.eq("map.blend.bitmapTiles", 3, bt.numBitmapTiles)
        Check.eq("map.blend.classes", 1, bt.textureClasses.size)
        Check.eq("map.blend.className", "SnowType4", bt.textureClasses[0].name)
        Check.eq("map.blend.classFirst", 0, bt.textureClasses[0].firstTile)
        Check.eq("map.blend.classTiles", 3, bt.textureClasses[0].numTiles)
        Check.eq("map.blend.classGrid", 2, bt.textureClasses[0].tilesPerRow)
        Check.eq("map.blend.sourceTiles", 3, bt.numSourceTiles)
        Check.eq("map.blend.edgeTiles", 0, bt.numEdgeTiles)
        Check.eq("map.blend.records", 2, bt.blendedTiles.size) // + implicit index 0
        Check.eq("map.blend.rec1.tile", 9, bt.blendedTiles[1].tileIndex)
        Check.isTrue("map.blend.rec1.horiz", bt.blendedTiles[1].horiz)
        Check.isTrue("map.blend.rec1.notVert", !bt.blendedTiles[1].vert)
        Check.isTrue("map.blend.rec1.rightDiag", bt.blendedTiles[1].rightDiagonal)
        Check.isTrue("map.blend.rec1.longDiag", bt.blendedTiles[1].longDiagonal)
        Check.eq("map.blend.rec1.edgeClass", -1, bt.blendedTiles[1].customBlendEdgeClass)
        Check.eq("map.blend.cliffRecords", 2, bt.cliffTiles.size)
        Check.eq("map.blend.cliff1.tile", 5, bt.cliffTiles[1].tileIndex)
        Check.eq("map.blend.cliff1.uv2", 0.5f, bt.cliffTiles[1].uv[2])
        Check.isTrue("map.blend.cliff1.flip", bt.cliffTiles[1].flip)
        Check.isTrue("map.blend.cliff1.notMutant", !bt.cliffTiles[1].mutant)
        // A corrupted sentinel must be rejected.
        val bad = Fixtures.mapStream()
        val flagBytes = byteArrayOf(0x00, 0x00, 0xDA.toByte(), 0x7A)
        var flagPos = -1
        for (i in 0..bad.size - 4) {
            if (bad[i] == flagBytes[0] && bad[i + 1] == flagBytes[1] &&
                bad[i + 2] == flagBytes[2] && bad[i + 3] == flagBytes[3]
            ) { flagPos = i; break }
        }
        Check.isTrue("map.blend.flagFound", flagPos > 0)
        bad[flagPos] = 0x11
        Check.throwsFormat("map.blend.badSentinel") { ZhMap.parse(bad) }
    }

    // The same stream without the EAR wrapper parses identically.
    val bare = ZhMap.parse(Fixtures.mapStream())
    Check.eq("map.bareStream.sections", 5, bare.sections.size)
    Check.eq("map.bareStream.objects", 2, bare.objects.size)

    Check.throwsFormat("map.badMagic") { ZhMap.parse(ByteArray(32)) }
}

/** TGA reader: raw true-color (bottom-up origin), RLE true-color, grayscale. */
private fun testTga() {
    // 2x2, 24bpp, descriptor 0 (bottom-left origin): file order is
    // bottom row first: blue, white / red, green (BGR triplets).
    val raw = ByteBuilder()
        .u8(0).u8(0).u8(2)                       // no id, no cmap, type 2
        .u16le(0).u16le(0).u8(0)                 // cmap spec
        .u16le(0).u16le(0)                       // origins
        .u16le(2).u16le(2).u8(24).u8(0)          // 2x2, 24bpp, bottom origin
        .u8(255).u8(0).u8(0)                     // bottom-left: blue
        .u8(255).u8(255).u8(255)                 // bottom-right: white
        .u8(0).u8(0).u8(255)                     // top-left: red
        .u8(0).u8(255).u8(0)                     // top-right: green
        .build()
    val img = TgaImage.parse(raw)
    Check.eq("tga.width", 2, img.width)
    Check.eq("tga.height", 2, img.height)
    Check.eq("tga.topLeft", 0xFFFF0000.toInt(), img.pixelAt(0, 0))
    Check.eq("tga.topRight", 0xFF00FF00.toInt(), img.pixelAt(1, 0))
    Check.eq("tga.bottomLeft", 0xFF0000FF.toInt(), img.pixelAt(0, 1))
    Check.eq("tga.bottomRight", 0xFFFFFFFF.toInt(), img.pixelAt(1, 1))

    // 4x1, 32bpp RLE (type 10): one run packet of 4 identical pixels.
    val rle = ByteBuilder()
        .u8(0).u8(0).u8(10)
        .u16le(0).u16le(0).u8(0)
        .u16le(0).u16le(0)
        .u16le(4).u16le(1).u8(32).u8(0x20)       // top origin
        .u8(0x83)                                // RLE packet: 4 repeats
        .u8(10).u8(20).u8(30).u8(40)             // B, G, R, A
        .build()
    val img2 = TgaImage.parse(rle)
    Check.eq("tga.rle.count", 4, img2.argb.size)
    Check.eq("tga.rle.pixel", 0x281E140A, img2.pixelAt(2, 0))

    // 2x1 grayscale (type 3), top origin.
    val gray = ByteBuilder()
        .u8(0).u8(0).u8(3)
        .u16le(0).u16le(0).u8(0)
        .u16le(0).u16le(0)
        .u16le(2).u16le(1).u8(8).u8(0x20)
        .u8(17).u8(240)
        .build()
    val img3 = TgaImage.parse(gray)
    Check.eq("tga.gray.a", 0xFF111111.toInt(), img3.pixelAt(0, 0))
    Check.eq("tga.gray.b", 0xFFF0F0F0.toInt(), img3.pixelAt(1, 0))

    Check.throwsFormat("tga.badType") {
        TgaImage.parse(ByteBuilder().u8(0).u8(0).u8(7).zeros(15).build())
    }
}
