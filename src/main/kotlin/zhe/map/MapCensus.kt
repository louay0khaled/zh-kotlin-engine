package zhe.map

import zhe.big.BigSource

/**
 * Slice 18 — the map census: for every `.map` entry of an archive,
 * the facts the skirmish setup needs (display name, player-start
 * count and numbers, declared side count), derived ENTIRELY from the
 * parsed map — nothing is typed by hand anywhere. The census is
 * regenerable at any time from the real archives (probe-src/
 * MapCensusProbe.kt writes `out/map-census.tsv`), and the Android
 * setup screen rebuilds it from the device's own game copy on first
 * use and caches the TSV (keyed by the MapsZH fingerprint).
 *
 * A map counts as a SKIRMISH map when it carries at least
 * [SKIRMISH_MIN_STARTS] strict `Player_N_Start` waypoints
 * ([ZhMap.playerStartPositions]). Campaign/challenge maps fail that
 * test on the real data (their starts are script-placed, not
 * waypoints), which is exactly the retail distinction.
 */
data class MapInfo(
    /** Archive entry name as stored (e.g. "Maps\\Alpine Assault\\Alpine Assault.map"). */
    val entryName: String,
    /** Display name: the entry's basename without the ".map" suffix (e.g. "Alpine Assault"). */
    val displayName: String,
    /** WorldInfo "mapName" — a localization key like "MAP:AlpineAssault" on retail maps; null when absent. */
    val mapNameKey: String?,
    /** Number of strict player starts. */
    val startCount: Int,
    /** The start player numbers, ascending (usually 1..startCount). */
    val startNumbers: List<Int>,
    /** Sides declared in the map's SidesList (skirmish maps carry the full Skirmish* roster). */
    val sideCount: Int
) {
    val isSkirmish: Boolean get() = startCount >= MapCensus.SKIRMISH_MIN_STARTS
}

object MapCensus {

    /** Minimum strict player starts for a map to be offered as a skirmish map. */
    const val SKIRMISH_MIN_STARTS = 2

    private fun baseName(path: String): String =
        path.replace('/', '\\').substringAfterLast('\\')

    /** The census row for one parsed map. */
    fun infoOf(entryName: String, map: ZhMap): MapInfo {
        val starts = map.playerStartPositions
        return MapInfo(
            entryName = entryName,
            displayName = baseName(entryName).removeSuffix(".map")
                .removeSuffix(".MAP"),
            // Some maps carry an EMPTY mapName string — normalize to
            // absent, so the TSV round trip is exact ("" and null are
            // the same fact: no localization key).
            mapNameKey = map.mapName?.ifEmpty { null },
            startCount = starts.size,
            startNumbers = starts.keys.toList(),
            sideCount = map.sides.size
        )
    }

    /** One archive's census result: the parsed rows plus the entries that failed to parse. */
    class Result(
        val infos: List<MapInfo>,
        /** Entry names that threw during parsing (kept visible, never silently dropped). */
        val failures: List<String>
    )

    /**
     * Census every `.map` entry of [archive], in entry-basename
     * order (case-insensitive) so the output is stable across runs
     * and platforms. Unparseable entries land in [Result.failures].
     */
    fun census(archive: BigSource): Result {
        val infos = ArrayList<MapInfo>()
        val failures = ArrayList<String>()
        val entries = archive.entries
            .filter { it.name.lowercase().endsWith(".map") }
            .sortedBy { baseName(it.name).lowercase() }
        for (e in entries) {
            try {
                infos += infoOf(e.name, ZhMap.parse(archive.extract(e)))
            } catch (ex: Exception) {
                failures += e.name
            }
        }
        return Result(infos, failures)
    }

    // ------------------------------------------------------------ TSV

    /**
     * Serialize the census: a header line plus one tab-separated row
     * per map. Entry names and display names are archive file names
     * (no tabs/newlines by construction); the mapName key is a
     * localization token with the same property.
     */
    fun toTsv(infos: List<MapInfo>): String {
        val sb = StringBuilder("entry\tdisplay\tmapNameKey\tstarts\tstartNums\tsides\n")
        for (i in infos) {
            sb.append(i.entryName).append('\t')
                .append(i.displayName).append('\t')
                .append(i.mapNameKey ?: "").append('\t')
                .append(i.startCount).append('\t')
                .append(i.startNumbers.joinToString(",")).append('\t')
                .append(i.sideCount).append('\n')
        }
        return sb.toString()
    }

    /** Parse a TSV written by [toTsv]; malformed lines are skipped, never fatal. */
    fun fromTsv(text: String): List<MapInfo> {
        val out = ArrayList<MapInfo>()
        for (line in text.lineSequence()) {
            if (line.isBlank() || line.startsWith("entry\t")) continue
            val f = line.split('\t')
            if (f.size < 6) continue
            val starts = f[3].toIntOrNull() ?: continue
            val nums = f[4].split(',').mapNotNull { it.trim().toIntOrNull() }
            val sides = f[5].toIntOrNull() ?: continue
            out += MapInfo(
                entryName = f[0],
                displayName = f[1],
                mapNameKey = f[2].ifEmpty { null },
                startCount = starts,
                startNumbers = nums,
                sideCount = sides
            )
        }
        return out
    }
}
