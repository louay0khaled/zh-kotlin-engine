package probe

import zhe.audio.ArchiveIndex
import zhe.audio.AudioData
import zhe.audio.AudioDirector
import zhe.audio.AudioResolver
import zhe.audio.WavDecoder
import zhe.big.BigArchive
import zhe.map.ZhMap
import zhe.sim.Entity
import zhe.sim.PassabilityGrid
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.Simulation
import zhe.sim.SkirmishAi
import zhe.sim.TemplateDb
import java.io.File
import kotlin.system.exitProcess

/**
 * Stage-4 slice-5 proof on real data:
 *
 *  1. INVENTORY of the four audio archives (each verified against its
 *     expected byte size before use; absent/mismatched ones are skipped
 *     and reported, never guessed). Entries are classified speech / SFX /
 *     music / other by path segment — the heuristic is printed with the
 *     numbers.
 *  2. WAV DECODE SWEEP over every .wav entry of every present archive:
 *     header parse + full sample decode via zhe.audio.WavDecoder; decoded
 *     count, failures itemized by cause, decoded-vs-header frame
 *     mismatches, encoding census, total duration from decoded frames.
 *  3. AUDIO-EVENT RESOLUTION coverage: the INI audio layer (AudioData)
 *     resolved against the archive index (AudioResolver) — defined vs
 *     referenced vs resolved counts, with samples of the unresolved.
 *  4. AI-vs-AI MATCH (SimProbe slice-4 scenario replicated verbatim)
 *     feeding every sim event into the AudioDirector; the match digest
 *     and tick count are gated against the slice-4 proof values, then
 *     the cue list is summarized and every cue's file is verified to
 *     exist in its archive.
 *
 * Artifacts: out/audio-inventory.txt (this report) and out/audio-cues.txt
 * (summary header + first 500 cues).
 */

private val EXPECTED_ARCHIVES = listOf(
    "AudioZH.big" to 23_965_234L,
    "AudioEnglishZH.big" to 58_325_860L,
    "SpeechZH.big" to 6_174_538L,
    "SpeechEnglishZH.big" to 254_271_053L
)

private const val EXPECTED_DIGEST = "4c1560ffcfdb39ccc691299fec26ea413a841e050a8aaa4e78ab0c233a071303"
private const val EXPECTED_TICKS = 6715

private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

private fun isqrt(v: Long): Long {
    var r = kotlin.math.sqrt(v.toDouble()).toLong()
    while ((r + 1) * (r + 1) <= v) r++
    while (r * r > v) r--
    return r
}

private fun encodingName(code: Int): String = when (code) {
    1 -> "PCM"
    17 -> "IMA-ADPCM"
    85 -> "MP3"
    else -> "fmt$code"
}

fun main(args: Array<String>) {
    val extractDir = File(args[0])
    val mapsBigPath = args[1]
    val dataDir = File(args[2])

    val report = StringBuilder()
    fun line(s: String = "") {
        println(s)
        report.appendLine(s)
    }

    // ---------------------------------------------------------------- 1. inventory
    line("== AUDIO ARCHIVE INVENTORY ==")
    line("classification heuristic: entry path segment — contains \\Speech\\ -> speech, \\Music\\ -> music, \\Sounds\\ -> sfx, else other")
    val archives = LinkedHashMap<String, BigArchive>()
    var grandEntries = 0
    var grandBytes = 0L
    for ((name, expected) in EXPECTED_ARCHIVES) {
        val f = File(dataDir, name)
        if (!f.isFile) {
            line("$name: ABSENT — skipped")
            continue
        }
        if (f.length() != expected) {
            line("$name: SIZE MISMATCH (got ${f.length()}, expected $expected) — skipped")
            continue
        }
        val arc = BigArchive.parse(f.readBytes())
        archives[name] = arc
        val totalBytes = arc.entries.sumOf { it.size }
        grandEntries += arc.entries.size
        grandBytes += totalBytes
        val ext = arc.entries.groupingBy { it.name.substringAfterLast('.', "").lowercase() }.eachCount()
        fun classify(entryName: String): String {
            val p = entryName.replace('/', '\\').lowercase()
            return when {
                p.contains("\\speech\\") -> "speech"
                p.contains("\\music\\") -> "music"
                p.contains("\\sounds\\") -> "sfx"
                else -> "other"
            }
        }
        val classes = arc.entries.groupingBy { classify(it.name) }.eachCount()
        line("$name: ${arc.entries.size} entries, $totalBytes payload bytes (file ${f.length()})")
        line("  extensions: " + ext.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key}=${it.value}" })
        line("  classes: " + listOf("speech", "sfx", "music", "other").mapNotNull { c -> classes[c]?.let { "$c=$it" } }.joinToString(", "))
        for (c in listOf("speech", "sfx", "music", "other")) {
            val examples = arc.entries.filter { classify(it.name) == c }.take(3)
            for (e in examples) line("    [$c] ${e.name} (${e.size} B)")
        }
    }
    line("TOTAL: ${archives.size} archives, $grandEntries entries, $grandBytes payload bytes")

    // ---------------------------------------------------------------- 2. WAV sweep
    line()
    line("== WAV DECODE SWEEP (every .wav entry, full sample decode) ==")
    var wavEntries = 0
    var decoded = 0
    var totalFrames = 0L
    var totalMillis = 0L
    var frameMismatches = 0
    val failures = sortedMapOf<String, Int>()
    val census = sortedMapOf<String, Int>()
    for ((archiveName, arc) in archives) {
        for (e in arc.entries) {
            if (!e.name.endsWith(".wav", ignoreCase = true)) continue
            wavEntries++
            try {
                val bytes = arc.extract(e) ?: error("extract returned null")
                val h = WavDecoder.parseHeader(bytes)
                val key = "${encodingName(h.encoding)} ${h.channels}ch ${h.bitsPerSample}bit"
                census[key] = (census[key] ?: 0) + 1
                val audio = WavDecoder.decode(bytes)
                if (audio.frames.toLong() != h.expectedFrames()) frameMismatches++
                decoded++
                totalFrames += audio.frames
                totalMillis += audio.durationMillis
            } catch (ex: Exception) {
                val cause = "$archiveName: ${ex.message ?: ex.javaClass.simpleName}"
                failures[cause] = (failures[cause] ?: 0) + 1
            }
        }
    }
    line("wav entries: $wavEntries; decoded OK: $decoded; failed: ${failures.values.sum()}")
    line("decoded-vs-header frame-count mismatches: $frameMismatches")
    line("encoding census (from headers): " + census.entries.joinToString(", ") { "${it.key}=${it.value}" })
    line("total decoded frames: $totalFrames")
    line("total duration: ${totalMillis / 60000}:${"%02d".format((totalMillis / 1000) % 60)}.${(totalMillis % 1000) / 100} (${totalMillis} ms)")
    if (failures.isEmpty()) line("failures: none") else {
        line("failures by cause:")
        failures.entries.sortedByDescending { it.value }.forEach { line("  ${it.value}x ${it.key}") }
    }

    // ---------------------------------------------------------------- 3. resolution coverage
    line()
    line("== AUDIO-EVENT RESOLUTION COVERAGE ==")
    val data = AudioData.load(extractDir)
    data.notes.forEach { line("  loader note: $it") }
    val resolver = AudioResolver(data, ArchiveIndex.of(archives.map { (n, a) -> n to a }))
    val cov = resolver.coverage()
    line("AudioEvent definitions: ${cov.definedEvents} (${cov.definedResolved} resolve to >=1 file in the archives)")
    line("distinct event names referenced by Weapon/Object/MiscAudio data: ${cov.referencedNames}")
    line("  of those defined: ${cov.referencedDefined}; resolved to a real file: ${cov.referencedResolved}")
    line("  referenced but DEFINED-NOWHERE: ${cov.undefinedReferenced.size} (sample below)")
    cov.undefinedReferenced.take(15).forEach { line("    undefined: $it") }
    line("  referenced+defined but NO FILE in the four archives: ${cov.unresolvedReferenced.size} (sample below)")
    cov.unresolvedReferenced.take(15).forEach { line("    unresolved: $it") }
    line("DialogEvents (Speech.ini): ${cov.dialogDefined} defined, ${cov.dialogResolved} resolve to a file")
    line("MusicTracks (Music.ini): ${cov.musicDefined} defined, ${cov.musicResolved} resolve to a file (MP3s are not in these four archives)")

    // ---------------------------------------------------------------- 4. match + director
    line()
    line("== AI MATCH + AUDIO DIRECTOR (SimProbe slice-4 scenario) ==")
    val db = TemplateDb.load(extractDir)
    val mapsArc = BigArchive.parse(File(mapsBigPath).readBytes())
    val mapEntry = mapsArc.entries.firstOrNull { baseName(it.name).equals("Tournament Tundra.map", ignoreCase = true) }
    check(mapEntry != null) { "Tournament Tundra.map not in archive" }
    val world = SimWorld(ZhMap.parse(mapsArc.extract(mapEntry)))
    val grid = PassabilityGrid.fromMap(world, db)
    val sim = Simulation(world, grid, db.valuePerSupplyBox, db.productions.resolve(db))
    val startNums = world.playerStarts.keys.sorted()
    val (ax, ay) = world.playerStarts[startNums[0]]!!
    val (bx, by) = world.playerStarts[startNums[1]]!!
    val america = sim.addPlayer("America", "America", db.defaultStartingCash, ax, ay)
    val gla = sim.addPlayer("GLA", "GLA", db.defaultStartingCash, bx, by)
    for (s in world.staticSpawns(db)) {
        sim.spawnStatic(db.objectTemplate(s.templateName)!!, s.xMilli, s.yMilli)
    }
    fun template(name: String) = db.objectTemplate(name) ?: error("$name missing from the real data")
    fun setupSide(
        player: zhe.sim.SimPlayer,
        hx: Long, hy: Long, ex: Long, ey: Long, sideDy: Long,
        commandCenter: String, factory: String, supply: String, hauler: String
    ): Pair<List<Int>, Entity> {
        val cc = sim.spawnStatic(template(commandCenter), hx, hy, player.id)
        val dirX = if (ex > hx) 1L else -1L
        val fac = sim.spawnStatic(template(factory), hx + dirX * 90_000, hy, player.id)
        val sup = sim.spawnStatic(template(supply), hx, hy + sideDy, player.id)
        sim.spawnSupplyTruck(template(hauler), player, sup)
        val dx = ex - fac.xMilli
        val dy = ey - fac.yMilli
        val len = isqrt(dx * dx + dy * dy).coerceAtLeast(1)
        val standoff = (fac.template.geometryMajorRadiusMilli ?: 10_000L) + 80_000
        sim.setFactoryRallyPoint(fac, fac.xMilli + dx * standoff / len, fac.yMilli + dy * standoff / len)
        return listOf(cc.id, fac.id, sup.id) to sup
    }
    val (americaFactories, americaSupply) = setupSide(
        america, ax, ay, bx, by, 90_000,
        "AmericaCommandCenter", "AmericaWarFactory", "AmericaSupplyCenter", "AmericaVehicleChinook"
    )
    val (glaFactories, glaSupply) = setupSide(
        gla, bx, by, ax, ay, -90_000,
        "GLACommandCenter", "GLAArmsDealer", "GLASupplyStash", "GLAInfantryWorker"
    )
    val ai = SkirmishAi(sim)
    ai.register(america.id, americaFactories, americaSupply.id)
    ai.register(gla.id, glaFactories, glaSupply.id)

    val director = AudioDirector(
        resolver, db,
        entityTemplateName = { id -> sim.entity(id)?.template?.name },
        playerFaction = { id -> sim.players[id]?.faction }
    )
    var consumed = 0
    fun drain() {
        while (consumed < sim.events.size) {
            director.onEvent(sim.events[consumed])
            consumed++
        }
    }
    var ticks = 0
    var winnerId: Int? = null
    while (ticks < 60_000) {
        sim.step()
        ticks++
        ai.act()
        drain()
        val w = ai.winner()
        if (w != null) {
            winnerId = w
            break
        }
    }
    drain()
    val loserId = sim.events.filterIsInstance<SimEvent.Eliminated>().firstOrNull()?.playerId
    if (winnerId != null && loserId != null) director.onMatchEnd(ticks, winnerId, loserId)

    val digest = sim.digest()
    line("match: digest=$digest ticks=$ticks winner=${winnerId?.let { sim.players[it]?.name }} loser=${loserId?.let { sim.players[it]?.name }}")
    val gateOk = digest == EXPECTED_DIGEST && ticks == EXPECTED_TICKS
    line(if (gateOk) "GATE PASS: digest and ticks reproduce the slice-4 proof exactly" else "GATE FAIL: expected digest $EXPECTED_DIGEST ticks $EXPECTED_TICKS")

    line("cues total: ${director.cues.size}")
    line("cues by category: " + director.cuesByCategory.entries.joinToString(", ") { "${it.key}=${it.value}" })
    line("events with no sound (by kind): " + if (director.noSoundByKind.isEmpty()) "none"
        else director.noSoundByKind.entries.joinToString(", ") { "${it.key}=${it.value}" })
    line("sim event kinds deliberately unmapped (Intercept/PathFailed/ProduceRejected/Eliminated): ${director.unmappedEvents}")
    line("first 20 cues:")
    director.cues.take(20).forEach { line("  " + it.serialize()) }
    var verified = 0
    for (cue in director.cues) {
        if (archives[cue.archive]?.find(cue.entry) != null) verified++
    }
    line("cue file existence: $verified/${director.cues.size} cues point at a real archive entry")

    // ---------------------------------------------------------------- artifacts
    File("out/audio-inventory.txt").writeText(report.toString())
    val cuesText = StringBuilder()
    cuesText.appendLine("AI-vs-AI match audio cues — digest=$digest ticks=$ticks winner=${winnerId?.let { sim.players[it]?.name }}")
    cuesText.appendLine("total cues: ${director.cues.size}; by category: " +
        director.cuesByCategory.entries.joinToString(", ") { "${it.key}=${it.value}" })
    cuesText.appendLine("no-sound counts: " + director.noSoundByKind.entries.joinToString(", ") { "${it.key}=${it.value}" })
    cuesText.appendLine("unmapped sim events: ${director.unmappedEvents}")
    cuesText.appendLine("--- first ${minOf(500, director.cues.size)} cues ---")
    director.cues.take(500).forEach { cuesText.appendLine(it.serialize()) }
    File("out/audio-cues.txt").writeText(cuesText.toString())
    line("artifacts written: out/audio-inventory.txt, out/audio-cues.txt")

    if (!gateOk) exitProcess(1)
}
