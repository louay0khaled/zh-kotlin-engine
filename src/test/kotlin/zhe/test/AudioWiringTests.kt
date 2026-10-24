package zhe.test

import zhe.audio.ArchiveIndex
import zhe.audio.AudioData
import zhe.audio.AudioResolver
import zhe.audio.GameAudioFeed
import zhe.audio.PcmCache
import zhe.audio.PcmMixer
import zhe.audio.WavAudio
import zhe.audio.WavDecoder
import zhe.big.BigEntry
import zhe.big.BigSource
import zhe.ini.IniParser
import zhe.sim.SimEvent
import zhe.sim.TemplateDb
import java.io.File
import java.nio.file.Files

/**
 * Stage-4 slice-19 tests: the in-game audio feed (construction cues,
 * under-attack throttle, power edges, UI acks, mute), the capped PCM
 * cache, the software mixer, and ArchiveIndex over streamed sources.
 * Registered in runAllTests after testAudio().
 */
fun testAudioWiring() {
    testFeedConstruction()
    testFeedAlerts()
    testFeedPowerEdges()
    testFeedUiAcks()
    testFeedMute()
    testPcmCache()
    testPcmMixer()
    testArchiveIndexOfSources()
}

// ---------------------------------------------------------------- fixtures

private fun wiringFixtureDir(): File {
    val dir = Files.createTempDirectory("zhe-audio-wiring-test").toFile()
    File(dir, "Data_INI_SoundEffects.ini").writeText(
        """
        AudioEvent PlaceBuilding
          Sounds = place_a
        End
        AudioEvent BuildingDisabled
          Sounds = powerdn
        End
        AudioEvent BuildingEnabled
          Sounds = powerup
        End
        AudioEvent RadarNotifyStructureUnderAttack
          Sounds = uwarn_s
        End
        AudioEvent RadarNotifyUnitUnderAttack
          Sounds = uwarn_u
        End
        """.trimIndent()
    )
    File(dir, "Data_INI_Voice.ini").writeText(
        """
        AudioEvent DozerUSAVoiceBuildComplete
          Sounds = vdoucoa
        End
        AudioEvent DozerChinaVoiceBuildComplete
          Sounds = vdoccoa
        End
        AudioEvent WorkerVoiceBuildComplete
          Sounds = iworcoa
        End
        AudioEvent TankVoiceSelect
          Sounds = vsel_a
        End
        AudioEvent TankVoiceMove
          Sounds = vmove_a
        End
        AudioEvent TankVoiceAttack
          Sounds = vatk_a
        End
        """.trimIndent()
    )
    File(dir, "Data_INI_Object_Test.ini").writeText(
        """
        Object TestTank
          Body = ActiveBody ModuleTag_02
            MaxHealth = 480
            InitialHealth = 480
          End
          VoiceSelect = TankVoiceSelect
          VoiceMove = TankVoiceMove
          VoiceAttack = TankVoiceAttack
        End
        Object TestSilent
          VoiceMove = NoSound
        End
        """.trimIndent()
    )
    File(dir, "Data_INI_MiscAudio.ini").writeText(
        """
        MiscAudio
          RadarNotifyStructureUnderAttackSound = RadarNotifyStructureUnderAttack
          RadarNotifyUnitUnderAttackSound = RadarNotifyUnitUnderAttack
        End
        """.trimIndent()
    )
    return dir
}

private fun wiringFixtureResolver(): AudioResolver {
    val data = AudioData.load(wiringFixtureDir())
    val index = ArchiveIndex.synthetic(
        stems = mapOf(
            "place_a" to listOf("A" to "Data\\Audio\\Sounds\\place_a.wav"),
            "powerdn" to listOf("A" to "Data\\Audio\\Sounds\\powerdn.wav"),
            "powerup" to listOf("A" to "Data\\Audio\\Sounds\\powerup.wav"),
            "uwarn_s" to listOf("A" to "Data\\Audio\\Sounds\\uwarn_s.wav"),
            "uwarn_u" to listOf("A" to "Data\\Audio\\Sounds\\uwarn_u.wav"),
            "vdoucoa" to listOf("S" to "Data\\Audio\\Speech\\vdoucoa.wav"),
            "vdoccoa" to listOf("S" to "Data\\Audio\\Speech\\vdoccoa.wav"),
            "iworcoa" to listOf("S" to "Data\\Audio\\Speech\\iworcoa.wav"),
            "vsel_a" to listOf("S" to "Data\\Audio\\Speech\\vsel_a.wav"),
            "vmove_a" to listOf("S" to "Data\\Audio\\Speech\\vmove_a.wav"),
            "vatk_a" to listOf("S" to "Data\\Audio\\Speech\\vatk_a.wav")
        )
    )
    return AudioResolver(data, index)
}

private fun wiringFixtureDb(): TemplateDb {
    val objects = IniParser.parse(
        """
        Object TestTank
          Body = ActiveBody ModuleTag_02
            MaxHealth = 480
            InitialHealth = 480
          End
        End
        """.trimIndent()
    )
    return TemplateDb.fromDocuments(listOf(objects), null, null, null, null)
}

/** Feed over the fixture, with a fixed entity table: 10 = human structure, 11 = human mobile, 12 = AI structure. */
private fun wiringFeed(resolver: AudioResolver = wiringFixtureResolver()): GameAudioFeed {
    val owners = mapOf(10 to 1, 11 to 1, 12 to 2)
    val structures = setOf(10, 12)
    return GameAudioFeed(
        resolver, wiringFixtureDb(),
        entityTemplateName = { "TestTank" },
        entityOwner = { owners[it] },
        entityIsStructure = { it in structures },
        playerFaction = { id -> if (id == 1) "America" else if (id == 2) "GLA" else null },
        humanPlayerId = 1,
        ticksPerSecond = 30
    )
}

private fun damage(tick: Int, targetId: Int) = SimEvent.Damage(
    tick, targetId = targetId, amountMilli = 10_000,
    multiplierTenThousandths = 10_000, damageType = "BULLET", healthAfterMilli = 400_000
)

// ---------------------------------------------------------------- feed tests

private fun testFeedConstruction() {
    val feed = wiringFeed()
    feed.consume(
        listOf(
            SimEvent.ConstructionPlaced(10, siteId = 20, playerId = 1, templateName = "TestTank", cost = 100),
            SimEvent.ConstructionCompleted(50, siteId = 20, playerId = 1, templateName = "TestTank"),
            SimEvent.ConstructionCompleted(60, siteId = 21, playerId = 2, templateName = "TestTank"),
            SimEvent.ConstructionCompleted(70, siteId = 22, playerId = 9, templateName = "TestTank"),
            SimEvent.ConstructionCancelled(80, siteId = 23, playerId = 1, templateName = "TestTank", refund = 50)
        )
    )
    val cues = feed.drain()
    Check.eq("wiring.construct.count", 3, cues.size)
    Check.eq("wiring.construct.place", "PlaceBuilding", cues[0].eventName)
    Check.eq("wiring.construct.usa", "DozerUSAVoiceBuildComplete", cues[1].eventName)
    Check.eq("wiring.construct.gla", "WorkerVoiceBuildComplete", cues[2].eventName)
    Check.eq("wiring.construct.noFaction", 1, feed.directorNoSound["CONSTRUCT_COMPLETE_NO_FACTION"])
    // Cancellation has no event in the data: counted as unmapped, never faked.
    Check.isTrue("wiring.construct.cancelUnmapped", feed.drain().isEmpty())
}

private fun testFeedAlerts() {
    val feed = wiringFeed()
    // The feed's contract: consume() always receives the FULL
    // append-only log (as GameActivity passes session.sim.events);
    // its cursor visits each event once. The log below accumulates
    // exactly like the kernel's.
    val log = ArrayList<SimEvent>()
    fun send(ev: SimEvent) = run { log += ev; feed.consume(log); feed.drain() }
    var cues = send(damage(100, 10))
    Check.eq("wiring.alert.first", 1, cues.size)
    Check.eq("wiring.alert.structureEvent", "RadarNotifyStructureUnderAttack", cues[0].eventName)
    // Inside the 2-second (60-tick) window: throttled, no second cue.
    Check.eq("wiring.alert.throttled", 0, send(damage(110, 10)).size)
    Check.eq("wiring.alert.throttledCount", 1, feed.noSoundByKind["ALERT_THROTTLED"])
    // Past the window: fires again.
    Check.eq("wiring.alert.afterWindow", 1, send(damage(200, 10)).size)
    // AI-owned damage never alerts the human.
    Check.eq("wiring.alert.aiSilent", 0, send(damage(300, 12)).size)
    // Human mobile damage uses the unit variant.
    cues = send(damage(400, 11))
    Check.eq("wiring.alert.unit", 1, cues.size)
    Check.eq("wiring.alert.unitEvent", "RadarNotifyUnitUnderAttack", cues[0].eventName)
}

private fun testFeedPowerEdges() {
    val feed = wiringFeed()
    feed.onPowerState(10, true)
    var cues = feed.drain()
    Check.eq("wiring.power.enter", 1, cues.size)
    Check.eq("wiring.power.enterEvent", "BuildingDisabled", cues[0].eventName)
    // Holding low power repeats nothing.
    feed.onPowerState(20, true)
    Check.eq("wiring.power.hold", 0, feed.drain().size)
    // Leaving low power plays the restore event once.
    feed.onPowerState(30, false)
    cues = feed.drain()
    Check.eq("wiring.power.leave", 1, cues.size)
    Check.eq("wiring.power.leaveEvent", "BuildingEnabled", cues[0].eventName)
}

private fun testFeedUiAcks() {
    val feed = wiringFeed()
    feed.select(5, "TestTank")
    feed.moveAck(6, "TestTank")
    feed.attackAck(7, "TestTank")
    feed.moveAck(8, "TestSilent") // VoiceMove = NoSound: dropped, not faked.
    feed.select(9, "NoSuchTemplate") // No template row at all: dropped.
    val cues = feed.drain()
    Check.eq("wiring.ui.count", 3, cues.size)
    Check.eq("wiring.ui.select", "TankVoiceSelect", cues[0].eventName)
    Check.eq("wiring.ui.move", "TankVoiceMove", cues[1].eventName)
    Check.eq("wiring.ui.attack", "TankVoiceAttack", cues[2].eventName)
    Check.eq("wiring.ui.silent", 1, feed.noSoundByKind["UI_MOVE_SILENT"])
    Check.eq("wiring.ui.noField", 1, feed.noSoundByKind["UI_SELECT_NO_FIELD"])
}

private fun testFeedMute() {
    val feed = wiringFeed()
    val log = ArrayList<SimEvent>()
    log += SimEvent.ConstructionPlaced(10, siteId = 20, playerId = 1, templateName = "TestTank", cost = 100)
    feed.consume(log)
    feed.muted = true
    Check.eq("wiring.mute.drainEmpty", 0, feed.drain().size)
    feed.muted = false
    log += SimEvent.ConstructionPlaced(20, siteId = 21, playerId = 1, templateName = "TestTank", cost = 100)
    feed.consume(log)
    Check.eq("wiring.mute.afterUnmute", 1, feed.drain().size)
}

// ---------------------------------------------------------------- cache + mixer

private fun wavOf(samples: ShortArray, channels: Int = 1, rate: Int = 22050): WavAudio {
    // Build through the real decoder so the fixture is byte-honest.
    val bytes = ArrayList<Byte>()
    fun u16(v: Int) { bytes += v.toByte(); bytes += (v shr 8).toByte() }
    fun u32(v: Long) { u16((v and 0xFFFF).toInt()); u16((v shr 16).toInt()) }
    fun ascii(s: String) { for (c in s) bytes += c.code.toByte() }
    fun chunk(id: String, payload: List<Byte>) {
        ascii(id); u32(payload.size.toLong()); bytes.addAll(payload)
        if (payload.size % 2 == 1) bytes += 0
    }
    val fmt = ArrayList<Byte>()
    fun u16f(v: Int) { fmt += v.toByte(); fmt += (v shr 8).toByte() }
    fun u32f(v: Long) { u16f((v and 0xFFFF).toInt()); u16f((v shr 16).toInt()) }
    u16f(1); u16f(channels); u32f(rate.toLong()); u32f((rate * channels * 2).toLong()); u16f(channels * 2); u16f(16)
    val pcm = ArrayList<Byte>()
    for (s in samples) { pcm += s.toInt().toByte(); pcm += (s.toInt() shr 8).toByte() }
    val body = ArrayList<Byte>()
    val saved = bytes
    bytes.clear()
    chunk("fmt ", fmt)
    chunk("data", pcm)
    body.addAll(bytes)
    bytes.clear()
    bytes.addAll(saved)
    ascii("RIFF"); u32((4 + body.size).toLong()); ascii("WAVE"); bytes.addAll(body)
    return WavDecoder.decode(ByteArray(bytes.size) { bytes[it] })
}

private fun testPcmCache() {
    val cache = PcmCache(capBytes = 100)
    val a = wavOf(ShortArray(10) { 100 }) // 20 bytes
    val b = wavOf(ShortArray(20) { 200 }) // 40 bytes
    val c = wavOf(ShortArray(30) { 300 }) // 60 bytes
    Check.isTrue("wiring.cache.putA", cache.put("a", a))
    Check.isTrue("wiring.cache.putB", cache.put("b", b))
    Check.eq("wiring.cache.bytes", 60L, cache.bytesUsed)
    Check.isTrue("wiring.cache.putC", cache.put("c", c)) // evicts a (LRU) to fit 40+60=100
    Check.eq("wiring.cache.evictions", 1, cache.evictions)
    Check.isTrue("wiring.cache.aGone", cache.get("a") == null)
    Check.isTrue("wiring.cache.bKept", cache.get("b") != null)
    // A single clip larger than the cap is never cached.
    val huge = wavOf(ShortArray(100) { 1 })
    Check.isTrue("wiring.cache.oversizeRejected", !cache.put("huge", huge))
    Check.isTrue("wiring.cache.oversizeAbsent", cache.get("huge") == null)
    // Touching b makes c the eviction victim next.
    cache.get("b")
    Check.isTrue("wiring.cache.putA2", cache.put("a", a))
    Check.isTrue("wiring.cache.cGone", cache.get("c") == null)
}

private fun testPcmMixer() {
    val mixer = PcmMixer(outputRate = 22050, maxVoices = 2)
    Check.isTrue("wiring.mix.emptyRejected", !mixer.play(wavOf(ShortArray(0))))
    Check.isTrue("wiring.mix.playA", mixer.play(wavOf(shortArrayOf(1000, 2000, 3000))))
    var out = mixer.render(3)
    Check.isTrue("wiring.mix.passthrough", out.contentEquals(shortArrayOf(1000, 2000, 3000)))
    Check.eq("wiring.mix.drained", 0, mixer.activeVoices)
    // Stereo folds to mono by channel average.
    Check.isTrue("wiring.mix.playStereo", mixer.play(wavOf(shortArrayOf(100, 300, 200, 400), channels = 2)))
    out = mixer.render(2)
    Check.isTrue("wiring.mix.stereoMono", out.contentEquals(shortArrayOf(200, 300)))
    // Clipping clamps, never wraps.
    val loud = PcmMixer(outputRate = 22050, maxVoices = 8)
    loud.play(wavOf(shortArrayOf(30000)))
    loud.play(wavOf(shortArrayOf(30000)))
    Check.eq("wiring.mix.clamp", 32767.toShort(), loud.render(1)[0])
    // Voice cap drops the oldest voice.
    val cap = PcmMixer(outputRate = 22050, maxVoices = 2)
    cap.play(wavOf(shortArrayOf(111, 111)))
    cap.play(wavOf(shortArrayOf(222, 222)))
    cap.play(wavOf(shortArrayOf(333, 333)))
    Check.eq("wiring.mix.capVoices", 2, cap.activeVoices)
    out = cap.render(1)
    Check.eq("wiring.mix.capOldestDropped", (222 + 333).toShort(), out[0])
    // Resampling a constant signal stays constant at any rate.
    val res = PcmMixer(outputRate = 22050, maxVoices = 4)
    res.play(wavOf(ShortArray(100) { 500 }, rate = 11025))
    out = res.render(200)
    Check.isTrue("wiring.mix.resampleConst", out.all { it == 500.toShort() })
    Check.eq("wiring.mix.resampleFrames", 200, out.size)
}

// ---------------------------------------------------------------- ofSources

private class FakeBigSource(
    override val magic: String = "BIGF",
    override val declaredSize: Long = 0,
    override val firstFileOffset: Long = 0,
    override val entries: List<BigEntry>
) : BigSource {
    override fun find(name: String): BigEntry? =
        entries.firstOrNull { it.name.replace('/', '\\').lowercase() == name.replace('/', '\\').lowercase() }

    override fun contains(name: String): Boolean = find(name) != null
    override fun extract(entry: BigEntry): ByteArray = ByteArray(0)
    override fun extract(name: String): ByteArray? = find(name)?.let { ByteArray(0) }
}

private fun testArchiveIndexOfSources() {
    val src = FakeBigSource(
        entries = listOf(
            BigEntry("Data\\Audio\\Sounds\\blast_a.wav", 0, 1234),
            BigEntry("Data/Audio/Speech/vtesta.wav", 100, 5678)
        )
    )
    val index = ArchiveIndex.ofSources(listOf("TestArch" to src))
    Check.eq("wiring.index.stem", 1, index.stem("blast_a").size)
    Check.eq("wiring.index.stemEntry", "blast_a.wav", index.stem("blast_a")[0].entry.substringAfterLast('\\'))
    Check.eq("wiring.index.file", 1, index.fileName("vtesta.wav").size)
    Check.eq("wiring.index.fileSize", 5678L, index.fileName("vtesta.wav")[0].size)
    Check.eq("wiring.index.missing", 0, index.stem("nope").size)
}
