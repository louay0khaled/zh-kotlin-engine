package zhe.map

import zhe.io.BinReader
import zhe.io.FormatException

/**
 * One section of the .map name-keyed dictionary: a named blob. [offset] and
 * [size] address the DECOMPRESSED stream (after the EAR/RefPack unwrap).
 * [typeTag] is the section's value-type tag observed on disk
 * (HeightMapData/PolygonTriggers = 4, WorldInfo/WaypointsList = 1,
 *  SidesList/ObjectsList/GlobalLighting = 3, BlendTileData = 8).
 */
data class MapSection(val name: String, val typeTag: Int, val offset: Int, val size: Int)

/**
 * One entry of a .map property dictionary. [value] is an [Int] for value
 * types 0 (byte) and 1 (i32), a [Float] for type 2, and a [String] for
 * types 3 (ASCII) and 4 (UTF-16LE).
 */
data class MapProperty(val keyId: Int, val key: String, val value: Any)

/** One (x, y) entry of HeightMapData's area list: the playable-extent pairs. */
data class MapArea(val x: Int, val y: Int)

/**
 * The decoded HeightMapData section: a [width]x[height] grid of unsigned
 * byte height samples in row-major order, a [borderSize] (the unplayable
 * frame, in tiles) and the raw area pairs stored between the header and the
 * sample count (the first pair equals the playable extent on most maps;
 * the remaining pairs' semantics are not pinned yet).
 */
class HeightMapData(
    val width: Int,
    val height: Int,
    val borderSize: Int,
    val areas: List<MapArea>,
    val samples: ByteArray
) {
    val minSample: Int get() = samples.minOf { it.toInt() and 0xFF }
    val maxSample: Int get() = samples.maxOf { it.toInt() and 0xFF }

    /** Sample at tile (x, y), row-major, unsigned 0..255. */
    fun sampleAt(x: Int, y: Int): Int = samples[y * width + x].toInt() and 0xFF
}

/**
 * One placed object from ObjectsList: the INI template name ([typeName] —
 * editor objects such as waypoints use pseudo-templates like
 * "*Waypoints/Waypoint"), world position (x, y, z), facing [angle] in
 * radians, and the object's property dictionary.
 *
 * The three raw header fields are kept uninterpreted:
 * [declaredPropertyCount] is the record's leading u32 (it exceeds the number
 * of dictionary entries that follow the name — see README), [headerFieldA]
 * is a u16 that is 3 in every object observed, and [headerFieldB] is a
 * per-object u32 whose value clusters per map (roughly 100..190; identical
 * for same-family objects, e.g. 121 for Tundra's bamboo trees). Its meaning
 * is NOT pinned yet. [headerFieldC] is a trailing u32 drawn from a small
 * value set (0 for most objects; 66, 68, 2, 12, 4, ... also occur) — also
 * not pinned yet.
 */
class MapObject(
    val typeName: String,
    val x: Float,
    val y: Float,
    val z: Float,
    val angle: Float,
    val declaredPropertyCount: Int,
    val headerFieldA: Int,
    val headerFieldB: Long,
    val headerFieldC: Long,
    val properties: List<MapProperty>
) {
    fun property(key: String): Any? = properties.firstOrNull { it.key == key }?.value

    /** The editor instance name (scripts reference objects by it), stored under the "uniqueID" key as a string. */
    val instanceName: String? get() = property("uniqueID") as? String

    /** Editor waypoint objects live in ObjectsList with "*Waypoints/..." template names. */
    val isWaypoint: Boolean get() = typeName.startsWith("*Waypoints/")
}



/**
 * A parsed Zero Hour .map file.
 *
 * Container framing (pinned by byte iteration over all 116 retail maps in
 * MapsZH.big; every walk below ends exactly at EOF — that is the proof):
 *
 *   stored file := "EAR\0" u32le decompressedSize, then a RefPack stream
 *                  (see [RefPack]) producing the decompressed stream.
 *                  (A bare "CkMp" stream without the wrapper is also accepted.)
 *   decompressed := "CkMp" u32le nameCount,
 *                   nameCount x [u8 nameLen][ASCII name][u32le id]
 *                     (ids count DOWN nameCount..1 in real files; the table
 *                      holds every section name and property key used below)
 *                   then sections until EOF:
 *                   [u32le nameId][u16le typeTag][u32le valueSize][value bytes]
 *
 * This matches the retail loader's model (rea-reference.md §4): the file is
 * a name-keyed Dict (FUN_00572bc0) and sections are fetched by ASCII name
 * (FUN_00572d10). The reference could not decompile the Dict's own framing —
 * the layout above is that framing, recovered from the files themselves.
 */
class ZhMap private constructor(
    /** The CkMp name table (id -> name), in file order. */
    val nameTable: Map<Int, String>,
    /** All sections, in file order. */
    val sections: List<MapSection>,
    val heightMap: HeightMapData?,
    /** WorldInfo section decoded as a property dictionary (mapName, weather, compression, ...). */
    val worldProperties: List<MapProperty>,
    val objects: List<MapObject>,
    /**
     * WaypointsList section decoded structurally: a u32 count followed by
     * that many (u32, u32) pairs. The values join the "waypointID"
     * properties of the map's waypoint objects (verified on Tournament
     * Tundra: all 159 distinct link values are live waypoint IDs 1..163;
     * MD_ShellMap has a few link values with no matching live waypoint —
     * likely stale links left by editor deletions). Reading: the waypoint
     * link/path table. The named waypoints with world positions are the
     * waypoint [objects] themselves.
     */
    val waypointLinks: List<Pair<Int, Int>>,
    /**
     * The player sides decoded from SidesList. On disk each side is a
     * player property dictionary followed by two usually-empty auxiliary
     * dictionaries; the section then continues with team dictionaries and
     * the PlayerScriptsList structures, which are NOT decoded yet (the
     * section is size-accounted via [sidesBytesConsumed]).
     */
    val sides: List<List<MapProperty>>,
    /** Bytes of the SidesList section consumed by the decoded side dictionaries. */
    val sidesBytesConsumed: Int,
    /** PolygonTriggers section's leading u32 (trigger bodies are not decoded yet). */
    val polygonTriggerCount: Int?,
    /** GlobalLighting section: (size - 4) / 4 — a leading u32 followed by that many f32 parameters. */
    val globalLightingFloatCount: Int,
    /** The fully decoded BlendTileData section (tile/blend/cliff layers + texture classes); see BlendTileData.kt. */
    val blendTile: BlendTileData?,
    private val decompressed: ByteArray
) {
    /** The map's own display name, from WorldInfo's "mapName" property. */
    val mapName: String? get() = worldProperties.firstOrNull { it.key == "mapName" }?.value as? String

    /** Placed editor waypoints (name + world position + properties). */
    val waypoints: List<MapObject> get() = objects.filter { it.isWaypoint }

    /**
     * Player start positions by player number (slice 18 census): the
     * waypoint objects whose waypointName matches the retail pattern
     * `Player_N_Start` EXACTLY (250 such waypoints exist in the whole
     * MapsZH corpus — the census in README §slice 18). Values are
     * (x, y) in world milli-units, the waypoint's own position.
     *
     * The pre-slice-18 rule ("name contains Start, digits = number")
     * invented starts on 25 campaign/challenge maps out of cinematic
     * waypoints ("BG1 Attack Waypath Start Point" and kin); on every
     * skirmish map — and on both digest-gate maps (Tournament Tundra,
     * Dust Devil) — the strict and loose rules agree position for
     * position, which is what makes tightening the rule gate-safe.
     */
    val playerStartPositions: Map<Int, Pair<Long, Long>> = run {
        val out = sortedMapOf<Int, Pair<Long, Long>>()
        for (o in waypoints) {
            val wname = o.property("waypointName") as? String ?: continue
            val m = PLAYER_START_NAME.matchEntire(wname) ?: continue
            out[m.groupValues[1].toInt()] = (o.x * 1000).toLong() to (o.y * 1000).toLong()
        }
        out
    }

    fun section(name: String): MapSection? = sections.firstOrNull { it.name == name }

    fun sectionBytes(name: String): ByteArray? = section(name)?.let {
        decompressed.copyOfRange(it.offset, it.offset + it.size)
    }

    companion object {

        /** The retail player-start waypoint naming pattern (slice 18 census; see [playerStartPositions]). */
        private val PLAYER_START_NAME = Regex("^Player_(\\d+)_Start$")

        fun parse(raw: ByteArray): ZhMap {
            val stream = unwrap(raw)
            val r = BinReader(stream)
            val magic = r.latin1(4)
            if (magic != "CkMp") throw FormatException("not a .map stream: magic='$magic' (expected CkMp)")

            // ---- name table ----
            val nameCount = r.u32le()
            if (nameCount > 100_000) throw FormatException("implausible CkMp name count: $nameCount")
            val nameTable = LinkedHashMap<Int, String>()
            repeat(nameCount.toInt()) {
                val len = r.u8()
                val name = r.latin1(len)
                val id = r.u32le().toInt()
                nameTable[id] = name
            }

            // ---- section walk (must end exactly at EOF) ----
            val sections = ArrayList<MapSection>()
            while (r.remaining > 0) {
                if (r.remaining < 10) {
                    throw FormatException("trailing ${r.remaining} byte(s) after last section — not a clean section header")
                }
                val nameId = r.u32le().toInt()
                val typeTag = r.u16le()
                val size = r.u32le()
                val name = nameTable[nameId]
                    ?: throw FormatException("section at ${r.pos} references unknown name id $nameId")
                if (size > r.remaining) {
                    throw FormatException("section '$name' declares $size bytes with only ${r.remaining} left")
                }
                sections += MapSection(name, typeTag, r.pos, size.toInt())
                r.skip(size.toInt())
            }

            fun sectionReader(name: String): BinReader? {
                val s = sections.firstOrNull { it.name == name } ?: return null
                return BinReader(stream, s.offset, s.offset + s.size)
            }

            // ---- HeightMapData ----
            val heightMap = sectionReader("HeightMapData")?.let { sr ->
                val width = sr.u32le().toInt()
                val height = sr.u32le().toInt()
                val border = sr.u32le().toInt()
                val numAreas = sr.u32le().toInt()
                if (width <= 0 || height <= 0 || width > 8192 || height > 8192) {
                    throw FormatException("implausible HeightMapData dimensions: ${width}x$height")
                }
                if (numAreas < 0 || numAreas > 4096) throw FormatException("implausible HeightMapData area count: $numAreas")
                val areas = List(numAreas) { MapArea(sr.u32le().toInt(), sr.u32le().toInt()) }
                val sampleCount = sr.u32le()
                if (sampleCount > sr.remaining) {
                    throw FormatException("HeightMapData declares $sampleCount samples with ${sr.remaining} bytes left")
                }
                val samples = sr.bytes(sampleCount.toInt())
                if (sr.remaining != 0) {
                    throw FormatException("HeightMapData has ${sr.remaining} undecoded byte(s) after the samples")
                }
                HeightMapData(width, height, border, areas, samples)
            }

            // ---- WorldInfo (property dictionary) ----
            val worldProperties = sectionReader("WorldInfo")?.let { sr ->
                val props = readDict(sr, nameTable)
                if (sr.remaining != 0) throw FormatException("WorldInfo has ${sr.remaining} undecoded byte(s)")
                props
            } ?: emptyList()

            // ---- ObjectsList ----
            val objects = sectionReader("ObjectsList")?.let { sr ->
                val list = ArrayList<MapObject>()
                while (sr.remaining > 0) list += readObject(sr, nameTable)
                list
            } ?: emptyList()

            // ---- WaypointsList ----
            val waypointLinks = sectionReader("WaypointsList")?.let { sr ->
                if (sr.remaining == 0) {
                    emptyList()
                } else {
                    val count = sr.u32le()
                    if (count > 1_000_000 || sr.remaining.toLong() != count * 8) {
                        throw FormatException(
                            "WaypointsList: count=$count but ${sr.remaining} bytes remain (expected count * 8)"
                        )
                    }
                    List(count.toInt()) { sr.u32le().toInt() to sr.u32le().toInt() }
                }
            } ?: emptyList()

            // ---- SidesList ----
            // Layout (pinned on skirmish + mission maps): u32 sideCount, then
            // per side a player dictionary followed by two auxiliary
            // dictionaries (empty in every map observed: a bare u16 zero).
            // After the sides come team dictionaries and script structures in
            // a different, not-yet-pinned grammar, so the side walk is
            // defensive: it stops cleanly at the first dictionary that does
            // not parse or is not a player dictionary, instead of failing
            // the whole map.
            var sidesBytesConsumed = 0
            val sides = sectionReader("SidesList")?.let { sr ->
                val start = sr.pos
                val count = sr.u32le()
                if (count > 10_000) throw FormatException("implausible SidesList side count: $count")
                val list = ArrayList<List<MapProperty>>()
                var stopped = false
                for (i in 0 until count.toInt()) {
                    if (stopped) break
                    val before = sr.pos
                    val dict = try {
                        readDict(sr, nameTable)
                    } catch (e: FormatException) {
                        sr.pos = before
                        stopped = true
                        break
                    }
                    if (dict.isNotEmpty() && dict.none { it.key == "playerName" }) {
                        sr.pos = before
                        stopped = true
                        break
                    }
                    list += dict
                    // Consume up to two empty auxiliary dictionaries.
                    repeat(2) {
                        if (sr.remaining >= 2) {
                            val peek = sr.pos
                            if (sr.u16le() != 0) sr.pos = peek
                        }
                    }
                }
                sidesBytesConsumed = sr.pos - start
                list
            } ?: emptyList()

            // ---- PolygonTriggers (count only; bodies not decoded yet) ----
            val polygonTriggerCount = sectionReader("PolygonTriggers")?.let { sr ->
                if (sr.remaining >= 4) sr.u32le().toInt() else null
            }

            // ---- GlobalLighting (leading u32 + f32 parameters; values not interpreted) ----
            val glSection = sections.firstOrNull { it.name == "GlobalLighting" }
            val globalLightingFloatCount =
                if (glSection != null && glSection.size >= 4 && (glSection.size - 4) % 4 == 0) {
                    (glSection.size - 4) / 4
                } else 0

            // ---- BlendTileData (full decode; layout in BlendTileData.kt) ----
            // The section's Dict type tag is the chunk version the file was
            // saved with (8 on every retail map — the GeneralsMD WorldBuilder
            // writes K_BLEND_TILE_VERSION_8).
            val blendTile = sections.firstOrNull { it.name == "BlendTileData" }?.let { sec ->
                val hm = heightMap
                    ?: throw FormatException("BlendTileData present but HeightMapData is missing")
                parseBlendTileData(stream, sec.offset, sec.size, hm.width, hm.height, sec.typeTag)
            }

            return ZhMap(
                nameTable = nameTable,
                sections = sections,
                heightMap = heightMap,
                worldProperties = worldProperties,
                objects = objects,
                waypointLinks = waypointLinks,
                sides = sides,
                sidesBytesConsumed = sidesBytesConsumed,
                polygonTriggerCount = polygonTriggerCount,
                globalLightingFloatCount = globalLightingFloatCount,
                blendTile = blendTile,
                decompressed = stream
            )
        }

        /** EAR wrapper: "EAR\0" + u32le size + RefPack stream. A bare CkMp stream passes through. */
        private fun unwrap(raw: ByteArray): ByteArray {
            if (raw.size >= 4 && raw[0] == 'E'.code.toByte() && raw[1] == 'A'.code.toByte() &&
                raw[2] == 'R'.code.toByte() && raw[3] == 0.toByte()
            ) {
                if (raw.size < 13) throw FormatException("EAR-wrapped .map is truncated (${raw.size} bytes)")
                val declared = BinReader(raw, 4).u32le()
                if (declared > Int.MAX_VALUE) throw FormatException("implausible EAR decompressed size: $declared")
                return RefPack.decompress(raw, 8, declared.toInt())
            }
            if (raw.size >= 4 && raw[0] == 'C'.code.toByte() && raw[1] == 'k'.code.toByte() &&
                raw[2] == 'M'.code.toByte() && raw[3] == 'p'.code.toByte()
            ) {
                return raw
            }
            throw FormatException("not a .map file: starts with neither the EAR wrapper nor a bare CkMp stream")
        }

        /**
         * The .map property dictionary grammar (pinned on real files):
         *   dict  := u16le entryCount, entryCount x entry
         *   entry := u8 valueType, u16le keyId, u8 reserved (0 in observed files), payload
         *   payload by valueType: 0 -> u8, 1 -> i32le, 2 -> f32le,
         *     3 -> u16le charCount + ASCII bytes,
         *     4 -> u16le charCount + UTF-16LE bytes
         */
        private fun readDict(r: BinReader, nameTable: Map<Int, String>): List<MapProperty> {
            val count = r.u16le()
            return List(count) { readProperty(r, nameTable) }
        }

        private fun readProperty(r: BinReader, nameTable: Map<Int, String>): MapProperty {
            val type = r.u8()
            val keyId = r.u16le()
            r.u8() // reserved byte (always 0 in the retail files observed)
            val value: Any = when (type) {
                0 -> r.u8()
                1 -> r.u32le().toInt()
                2 -> r.f32le()
                3 -> {
                    val n = r.u16le()
                    r.latin1(n)
                }
                4 -> {
                    val n = r.u16le()
                    String(r.bytes(n * 2), Charsets.UTF_16LE)
                }
                else -> throw FormatException("unknown map property value type $type at offset ${r.pos}")
            }
            return MapProperty(keyId, nameTable[keyId] ?: "key#$keyId", value)
        }

        /**
         * One ObjectsList record (pinned on real files):
         *   u32le declaredPropertyCount, u16le headerFieldA (3), u32le headerFieldB,
         *   f32le x, f32le y, f32le z, f32le angleRadians, u32le headerFieldC (0),
         *   u16le nameLength + ASCII template name, then a property dictionary.
         */
        private fun readObject(r: BinReader, nameTable: Map<Int, String>): MapObject {
            val declaredPropertyCount = r.u32le().toInt()
            val headerFieldA = r.u16le()
            val headerFieldB = r.u32le()
            val x = r.f32le()
            val y = r.f32le()
            val z = r.f32le()
            val angle = r.f32le()
            val headerFieldC = r.u32le()
            val nameLen = r.u16le()
            val typeName = r.latin1(nameLen)
            val properties = readDict(r, nameTable)
            return MapObject(
                typeName, x, y, z, angle,
                declaredPropertyCount, headerFieldA, headerFieldB, headerFieldC, properties
            )
        }
    }
}
