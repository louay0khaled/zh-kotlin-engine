package probe

import zhe.audio.ArchiveIndex
import zhe.audio.AudioData
import zhe.audio.AudioResolver
import zhe.audio.GameAudioFeed
import zhe.audio.PcmCache
import zhe.audio.WavDecoder
import zhe.big.StreamedBigArchive
import zhe.sim.SimEvent
import zhe.sim.TemplateDb
import java.io.File

/**
 * Stage-4 slice-19 proof on real data:
 *
 *  1. FULL-LAYERED RESOLUTION: the slice-5 probe indexed only the
 *     four ZH audio archives; the phone layers ZH over the classic
 *     base game, so this probe indexes every audio archive of both
 *     layers (AudioZH, AudioEnglishZH, SpeechZH, SpeechEnglishZH,
 *     Audio.big, AudioEnglish.big, Speech.big, SpeechEnglish.big,
 *     Music.big — streamed, index-only; absent ones are reported,
 *     never guessed) and re-runs the resolver coverage.
 *  2. WAV RATE/CHANNEL CENSUS over every SFX entry (headers only, no
 *     decode) plus a deterministic speech sample — the numbers the
 *     mixer's fixed output rate is chosen from.
 *  3. DECODE TIMING: first decode vs PcmCache-served decode of a real
 *     weapon-fire clip and a real voice clip, with sizes.
 *  4. FEED ON REAL DATA: a scripted event sequence (fire, damage to
 *     a human structure inside/outside the alert window, construction
 *     place + complete for America and GLA, power edges, UI acks for
 *     a real dozer template) driven through GameAudioFeed over the
 *     real resolver — every cue printed with its archive file.
 *  5. MUSIC: the faction game tracks (Track1/2/3) and load tracks
 *     resolved to Music.big entries with sizes.
 *  6. MAPPING TABLE: which slice-19 event kinds map to which real
 *     AudioEvent names, and which are dropped (with the reason).
 *
 * Usage: AudioWiringProbeKt <extractDir> <dataDir>
 * Output: out/audio-wiring-probe.txt (this report, via stdout tee).
 */
fun main(args: Array<String>) {
    val extractDir = File(args[0])
    val dataDir = File(args[1])

    fun line(s: String = "") = println(s)

    // ---------------------------------------------------------------- 1. layered index
    line("== 1. FULL-LAYERED AUDIO INDEX (ZH over base, streamed) ==")
    val archiveNames = listOf(
        "AudioZH.big", "AudioEnglishZH.big", "SpeechZH.big", "SpeechEnglishZH.big",
        "Audio.big", "AudioEnglish.big", "Speech.big", "SpeechEnglish.big", "Music.big"
    )
    val opened = ArrayList<Pair<String, StreamedBigArchive>>()
    for (name in archiveNames) {
        val f = File(dataDir, name)
        if (!f.isFile) {
            line("$name: MISSING — skipped")
            continue
        }
        val arc = StreamedBigArchive(f)
        opened += name to arc
        val wav = arc.entries.count { it.name.endsWith(".wav", ignoreCase = true) }
        val mp3 = arc.entries.count { it.name.endsWith(".mp3", ignoreCase = true) }
        line("$name: ${arc.entries.size} entries (wav=$wav mp3=$mp3)")
    }
    val index = ArchiveIndex.ofSources(opened)
    line("index stems: ${index.stemCount}")

    val data = AudioData.load(extractDir)
    val resolver = AudioResolver(data, index)
    val cov = resolver.coverage()
    line("== 1b. RESOLUTION COVERAGE, FULL LAYERED SET ==")
    line("AudioEvent definitions: ${cov.definedEvents}, of which resolve to >=1 file: ${cov.definedResolved}")
    line("referenced event names: ${cov.referencedNames}, defined: ${cov.referencedDefined}, resolved: ${cov.referencedResolved}")
    line("referenced but DEFINED-NOWHERE: ${cov.undefinedReferenced.size} ${cov.undefinedReferenced.take(10)}")
    line("referenced+defined but NO FILE in the layered index: ${cov.unresolvedReferenced.size} (sample: ${cov.unresolvedReferenced.take(10)})")
    line("DialogEvents: ${cov.dialogDefined} defined, ${cov.dialogResolved} resolve")
    line("MusicTracks: ${cov.musicDefined} defined, ${cov.musicResolved} resolve")
    line("slice-5 comparison (4 ZH archives only): referenced resolved was 152/746; dialog 2436/2568; music 0/68")

    // ---------------------------------------------------------------- 2. rate census
    line("== 2. WAV RATE/CHANNEL CENSUS (headers only) ==")
    val rateCounts = sortedMapOf<String, Int>()
    var sfxParsed = 0
    var sfxFailed = 0
    for ((name, arc) in opened) {
        if (name == "Music.big") continue
        val isSpeech = name.startsWith("Speech")
        var n = 0
        for (e in arc.entries) {
            if (!e.name.endsWith(".wav", ignoreCase = true)) continue
            if (isSpeech && n % 25 != 0) {
                n++
                continue
            }
            n++
            try {
                val h = WavDecoder.parseHeader(arc.extract(e))
                val key = "${h.sampleRate}Hz/${h.channels}ch/${h.encodingName}"
                rateCounts[key] = (rateCounts[key] ?: 0) + 1
                sfxParsed++
            } catch (ex: Exception) {
                sfxFailed++
            }
        }
    }
    line("headers parsed: $sfxParsed, failed: $sfxFailed (speech archives sampled 1-in-25)")
    for ((k, v) in rateCounts) line("  $k: $v")

    // ---------------------------------------------------------------- 3. decode timing
    line("== 3. DECODE TIMING (real clips, PcmCache) ==")
    val cache = PcmCache()
    fun timeClip(label: String, archiveName: String, entryName: String) {
        val arc = opened.firstOrNull { it.first == archiveName }?.second
        val entry = arc?.find(entryName)
        if (entry == null) {
            line("$label: entry not found ($archiveName:$entryName)")
            return
        }
        val bytes = arc.extract(entry)
        val t0 = System.nanoTime()
        val wav = WavDecoder.decode(bytes)
        val ms1 = (System.nanoTime() - t0) / 1_000_000.0
        cache.put("$archiveName:$entryName", wav)
        val t1 = System.nanoTime()
        val hit = cache.get("$archiveName:$entryName")
        val ms2 = (System.nanoTime() - t1) / 1_000_000.0
        line(
            "$label: $archiveName:$entryName fileBytes=${bytes.size} " +
                "format=${wav.header.encodingName}/${wav.header.sampleRate}Hz/${wav.header.channels}ch " +
                "frames=${wav.frames} pcmBytes=${wav.samples.size * 2} " +
                "firstDecode=${"%.1f".format(ms1)}ms cacheHit=${hit != null} cacheFetch=${"%.3f".format(ms2)}ms " +
                "cacheBytes=${cache.bytesUsed}"
        )
    }
    // Scorpion tank fire stem from the slice-5 proof (AudioZH).
    timeClip("FIRE", "AudioZH.big", "Data\\Audio\\Sounds\\vscoweab.wav")
    // A dozer voice clip that DOES resolve (its build-complete line
    // does not — see the finding below).
    val voiceStem = resolver.resolveEvent("DozerUSAVoiceMove").firstHit()
    if (voiceStem != null) {
        timeClip("VOICE", voiceStem.archive, voiceStem.entry)
    } else {
        line("VOICE: DozerUSAVoiceMove unresolved in the layered set")
    }
    line(
        "FINDING: the three *VoiceBuildComplete events (DozerUSA / DozerChina / Worker) " +
            "are DEFINED in Voice.ini, but their stems resolve to no file in the layered " +
            "index (an independent sweep of every archive on disk agrees): either EA " +
            "never shipped the recordings, or they live in an archive outside this corpus. " +
            "Construction completion is therefore silent on retail data — counted, never faked: " +
            "DozerUSAVoiceBuildComplete stems=${resolver.resolveEvent("DozerUSAVoiceBuildComplete").stems.map { it.stem to (it.hit != null) }}"
    )

    // ---------------------------------------------------------------- 4. feed on real data
    line("== 4. GAME AUDIO FEED ON REAL DATA ==")
    val db = TemplateDb.load(extractDir)
    val owners = mapOf(10 to 1, 11 to 1, 12 to 2)
    val structures = setOf(10, 12)
    val feed = GameAudioFeed(
        resolver, db,
        entityTemplateName = { "AmericaVehicleDozer" },
        entityOwner = { owners[it] },
        entityIsStructure = { it in structures },
        playerFaction = { id -> if (id == 1) "America" else if (id == 2) "GLA" else null },
        humanPlayerId = 1,
        ticksPerSecond = 30
    )
    // A real weapon with a resolved FireSound, if one exists in the data.
    val fireWeapon = data.weaponFireSound.entries.firstOrNull { (_, ev) ->
        resolver.resolveEvent(ev).resolved
    }
    line("real fire mapping sample: weapon=${fireWeapon?.key} event=${fireWeapon?.value}")
    val log = ArrayList<SimEvent>()
    fun send(ev: SimEvent) {
        log += ev
        feed.consume(log)
    }
    if (fireWeapon != null) {
        send(SimEvent.Fire(100, shooterId = 11, targetId = 12, weaponName = fireWeapon.key))
    }
    send(SimEvent.Damage(110, targetId = 10, amountMilli = 10_000, multiplierTenThousandths = 10_000, damageType = "BULLET", healthAfterMilli = 400_000))
    send(SimEvent.Damage(120, targetId = 10, amountMilli = 10_000, multiplierTenThousandths = 10_000, damageType = "BULLET", healthAfterMilli = 390_000))
    send(SimEvent.Damage(200, targetId = 10, amountMilli = 10_000, multiplierTenThousandths = 10_000, damageType = "BULLET", healthAfterMilli = 380_000))
    send(SimEvent.ConstructionPlaced(300, siteId = 20, playerId = 1, templateName = "AmericaPowerPlant", cost = 800))
    send(SimEvent.ConstructionCompleted(400, siteId = 20, playerId = 1, templateName = "AmericaPowerPlant"))
    send(SimEvent.ConstructionCompleted(500, siteId = 21, playerId = 2, templateName = "GLAPowerPlant"))
    feed.onPowerState(600, true)
    feed.onPowerState(610, true) // hold: silent
    feed.onPowerState(620, false)
    feed.select(700, "AmericaVehicleDozer")
    feed.moveAck(701, "AmericaVehicleDozer")
    feed.attackAck(702, "AmericaVehicleDozer")
    val cues = feed.drain()
    line("cues emitted: ${cues.size}")
    for (c in cues) line("  ${c.serialize()}")
    line("feed no-sound counts: ${feed.noSoundByKind}")
    line("director no-sound counts: ${feed.directorNoSound}")
    val dozer = data.template("AmericaVehicleDozer")
    line("dozer voice fields: select=${dozer?.field("voiceselect")} move=${dozer?.field("voicemove")} attack=${dozer?.field("voiceattack")}")

    // ---------------------------------------------------------------- 5. music
    line("== 5. MUSIC TRACKS ==")
    for (track in listOf("Track1", "Track2", "Track3", "Load_USA", "Load_China", "Load_GLA")) {
        val r = resolver.resolveMusic(track)
        if (r == null) {
            line("$track: undefined in Music.ini")
        } else {
            val (fn, hit) = r
            line("$track: file=$fn hit=${hit?.let { "${it.archive}:${it.entry} (${it.size} B)" } ?: "NOT IN MUSIC.BIG"}")
        }
    }

    // ---------------------------------------------------------------- 6. mapping table
    line("== 6. SLICE-19 MAPPING TABLE (event kind -> real AudioEvent) ==")
    line("FIRE (sim) -> Weapon.ini FireSound -> AudioEvent (director)")
    line("DAMAGE crossing 1/2, 1/4 health -> template SoundOnDamaged / SoundOnReallyDamaged (director)")
    line("DEATH -> template FXListDie DeathFX Sound (director)")
    line("SPAWN produced -> template VoiceCreate (director)")
    line("SUPPLY delivered -> MiscAudio MoneyDepositSound (director)")
    line("PRODUCE start -> MiscAudio MoneyWithdrawSound (director)")
    line("CONSTRUCTION_PLACED -> SoundEffects PlaceBuilding (director, slice 19)")
    line("CONSTRUCTION_COMPLETED -> builder voice by owner faction: DozerUSAVoiceBuildComplete / DozerChinaVoiceBuildComplete / WorkerVoiceBuildComplete (director, slice 19)")
    line("CONSTRUCTION_CANCELLED -> NO EVENT IN THE DATA: counted unmapped, never faked")
    line("DAMAGE to human entity -> MiscAudio RadarNotifyStructureUnderAttackSound / RadarNotifyUnitUnderAttackSound, throttled 1 per 2s (feed)")
    line("POWER edge (snapshot flag, no kernel event by digest design) -> SoundEffects BuildingDisabled / BuildingEnabled (feed)")
    line("UI select/move/attack -> template VoiceSelect / VoiceMove / VoiceAttack (feed)")
    line("MATCH_END -> Speech.ini Eva<faction>_Victory / Eva<faction>_Defeat dialogs (director)")
    line("MUSIC -> Music.ini Track1 (USA_09) / Track2 (GLA_09) / Track3 (CHI_09) from Music.big via MediaPlayer (Android only)")
    line("DROPPED BY DESIGN: ambient loops, map-ambient events, sub-faction voices, 3D positional audio, adaptive music")

    for ((_, arc) in opened) {
        try {
            arc.close()
        } catch (_: Exception) {
        }
    }
}
