package zhe.test

import zhe.audio.ArchiveIndex
import zhe.audio.AudioData
import zhe.audio.AudioDirector
import zhe.audio.AudioResolver
import zhe.audio.WavDecoder
import zhe.ini.IniParser
import zhe.sim.SimEvent
import zhe.sim.TemplateDb
import java.io.File
import java.nio.file.Files

/**
 * Stage-4 slice-5 tests: WAV decoder (synthetic byte-exact fixtures),
 * audio-event resolver (synthetic INI set in a temp dir + synthetic
 * archive index), and the AudioDirector's deterministic cue rules.
 * Registered in runAllTests.
 */
fun testAudio() {
    testWavPcm()
    testWavIma()
    testWavMalformed()
    testAudioResolver()
    testAudioDirector()
}

// ---------------------------------------------------------------- WAV builders

private class ByteSink {
    private val out = ArrayList<Byte>()
    fun u8(v: Int) = apply { out += v.toByte() }
    fun u16le(v: Int) = apply { u8(v); u8(v shr 8) }
    fun s16le(v: Int) = u16le(v and 0xFFFF)
    fun u32le(v: Long) = apply { u16le((v and 0xFFFF).toInt()); u16le((v shr 16).toInt()) }
    fun ascii(s: String) = apply { for (c in s) u8(c.code) }
    fun raw(b: ByteArray) = apply { out.addAll(b.toList()) }
    fun bytes(): ByteArray = ByteArray(out.size) { out[it] }
}

private fun riff(chunks: List<Pair<String, ByteArray>>): ByteArray {
    val body = ByteSink()
    for ((id, payload) in chunks) {
        body.ascii(id).u32le(payload.size.toLong()).raw(payload)
        if (payload.size % 2 == 1) body.u8(0)
    }
    val bodyBytes = body.bytes()
    return ByteSink().ascii("RIFF").u32le(4L + bodyBytes.size).ascii("WAVE").raw(bodyBytes).bytes()
}

private fun fmtChunk(encoding: Int, channels: Int, rate: Int, blockAlign: Int, bits: Int, extra: ByteArray = ByteArray(0)): ByteArray {
    val byteRate = rate * blockAlign
    return ByteSink().u16le(encoding).u16le(channels).u32le(rate.toLong())
        .u32le(byteRate.toLong()).u16le(blockAlign).u16le(bits).raw(extra).bytes()
}

private fun pcm16Wav(samples: ShortArray, channels: Int, rate: Int): ByteArray {
    val data = ByteSink()
    for (s in samples) data.s16le(s.toInt())
    return riff(listOf("fmt " to fmtChunk(1, channels, rate, channels * 2, 16), "data" to data.bytes()))
}

// ---------------------------------------------------------------- WAV tests

private fun testWavPcm() {
    // PCM16 mono, hand-known samples.
    val src = shortArrayOf(0, 1000, -1000, 32767, -32768)
    val wav = WavDecoder.decode(pcm16Wav(src, 1, 22050))
    Check.eq("wav.pcm16.encoding", 1, wav.header.encoding)
    Check.eq("wav.pcm16.channels", 1, wav.header.channels)
    Check.eq("wav.pcm16.rate", 22050, wav.header.sampleRate)
    Check.eq("wav.pcm16.bits", 16, wav.header.bitsPerSample)
    Check.eq("wav.pcm16.frames", 5, wav.frames)
    Check.isTrue("wav.pcm16.samples", wav.samples.contentEquals(src))

    // PCM8 stereo: unsigned samples centred at 128.
    val data = ByteSink().u8(128).u8(0).u8(255).u8(64).bytes()
    val wav8 = WavDecoder.decode(riff(listOf("fmt " to fmtChunk(1, 2, 11025, 2, 8), "data" to data)))
    Check.eq("wav.pcm8.frames", 2, wav8.frames)
    Check.eq("wav.pcm8.s0", 0.toShort(), wav8.samples[0])
    Check.eq("wav.pcm8.s1", (-32768).toShort(), wav8.samples[1])
    Check.eq("wav.pcm8.s2", 32512.toShort(), wav8.samples[2])
    Check.eq("wav.pcm8.s3", (-16384).toShort(), wav8.samples[3])
    Check.eq("wav.pcm8.expectedFrames", 2L, wav8.header.expectedFrames())
}

private fun testWavIma() {
    // One mono IMA block, hand-computed against the spec's step/index tables:
    // predictor 1000, index 0 (step 7); nibbles 0, 7, 15, 1 ->
    //   code 0:  diff 0            -> 1000, index 0
    //   code 7:  diff 7+3+1 = 11   -> 1011, index 8 (step 16)
    //   code 15: diff 2+16+8+4=30  ->  981, index 16
    //   code 1:  step 34, diff 4+8 ->  993
    val fmt = fmtChunk(17, 1, 22050, 6, 4, ByteSink().u16le(2).u16le(5).bytes())
    val block = ByteSink().s16le(1000).u8(0).u8(0).u8(0x70).u8(0x1F).bytes()
    val wav = WavDecoder.decode(riff(listOf("fmt " to fmt, "fact" to ByteSink().u32le(5).bytes(), "data" to block)))
    Check.eq("wav.ima.encoding", 17, wav.header.encoding)
    Check.eq("wav.ima.spb", 5, wav.header.samplesPerBlock)
    Check.eq("wav.ima.frames", 5, wav.frames)
    Check.isTrue(
        "wav.ima.samples",
        wav.samples.contentEquals(shortArrayOf(1000, 1000, 1011, 981, 993))
    )
    Check.eq("wav.ima.expectedFrames", 5L, wav.header.expectedFrames())
}

private fun testWavMalformed() {
    Check.throwsFormat("wav.badMagic") {
        WavDecoder.parseHeader(ByteSink().ascii("RIFX").u32le(4).ascii("WAVE").bytes())
    }
    Check.throwsFormat("wav.shortFmt") {
        WavDecoder.decode(riff(listOf("fmt " to ByteArray(8), "data" to ByteArray(0))))
    }
    Check.throwsFormat("wav.noData") {
        WavDecoder.decode(riff(listOf("fmt " to fmtChunk(1, 1, 8000, 2, 16))))
    }
    // Header parses, decode rejects an unsupported encoding (85 = MP3).
    val mp3ish = riff(listOf("fmt " to fmtChunk(85, 1, 22050, 1, 0), "data" to ByteArray(16)))
    Check.eq("wav.unsupported.headerOk", 85, WavDecoder.parseHeader(mp3ish).encoding)
    Check.throwsFormat("wav.unsupported.decode") { WavDecoder.decode(mp3ish) }
}

// ---------------------------------------------------------------- Resolver fixtures

private fun audioFixtureDir(): File {
    val dir = Files.createTempDirectory("zhe-audio-test").toFile()
    File(dir, "Data_INI_SoundEffects.ini").writeText(
        """
        AudioEvent TestBlast
          Sounds = blast_a blast_b
          Control = random
          Volume = 90
        End
        AudioEvent TestMove
          Sounds = move_a
        End
        """.trimIndent()
    )
    File(dir, "Data_INI_Voice.ini").writeText(
        """
        AudioEvent TestVoiceCreate
          Sounds = vtesta
          Control = random
        End
        """.trimIndent()
    )
    File(dir, "Data_INI_Weapon.ini").writeText(
        """
        Weapon TestGun
          FireSound = TestBlast
        End
        """.trimIndent()
    )
    File(dir, "Data_INI_Object_Test.ini").writeText(
        """
        Object TestTank
          VoiceSelect = TestVoiceSelectMissing
          SoundOnDamaged = TestBlast
          SoundOnReallyDamaged = NoSound
          Behavior = FXListDie ModuleTag_09
            DeathTypes = ALL -CRUSHED
            DeathFX = FX_TestDie
          End
          UnitSpecificSounds
            VoiceCreate = TestVoiceCreate
          End
        End
        """.trimIndent()
    )
    File(dir, "Data_INI_FXList.ini").writeText(
        """
        FXList FX_TestDie
          Sound
            Name = TestBlast
          End
        End
        """.trimIndent()
    )
    File(dir, "Data_INI_MiscAudio.ini").writeText(
        """
        MiscAudio
          MoneyDepositSound = TestBlast
          MoneyWithdrawSound = TestMove
        End
        """.trimIndent()
    )
    File(dir, "Data_INI_Speech.ini").writeText(
        """
        DialogEvent EvaUSA_Victory
          Filename = evavic.wav
        End
        DialogEvent EvaGLA_Defeat
          Filename = egdef.wav
        End
        """.trimIndent()
    )
    return dir
}

private fun audioFixtureResolver(): AudioResolver {
    val data = AudioData.load(audioFixtureDir())
    val index = ArchiveIndex.synthetic(
        stems = mapOf(
            "blast_a" to listOf("TestArch" to "Data\\Audio\\Sounds\\blast_a.wav"),
            "blast_b" to listOf("TestArch" to "Data\\Audio\\Sounds\\blast_b.wav"),
            "move_a" to listOf("TestArch" to "Data\\Audio\\Sounds\\move_a.wav"),
            "vtesta" to listOf("SpeechArch" to "Data\\Audio\\Speech\\vtesta.wav")
        ),
        files = mapOf(
            "evavic.wav" to listOf("SpeechArch" to "Data\\Audio\\Speech\\evavic.wav"),
            "egdef.wav" to listOf("SpeechArch" to "Data\\Audio\\Speech\\egdef.wav")
        )
    )
    return AudioResolver(data, index)
}

private fun testAudioResolver() {
    val resolver = audioFixtureResolver()
    val data = resolver.data
    Check.eq("audio.events.count", 3, data.events.size)
    Check.eq("audio.weaponFireSound", "TestBlast", data.weaponFireSound["testgun"])

    val blast = resolver.resolveEvent("TestBlast")
    Check.isTrue("audio.resolve.defined", blast.defined)
    Check.isTrue("audio.resolve.resolved", blast.resolved)
    Check.eq("audio.resolve.stems", 2, blast.stems.size)
    Check.eq("audio.resolve.firstHit", "blast_a.wav", blast.firstHit()?.entry?.substringAfterLast('\\'))

    val missing = resolver.resolveEvent("NoSuchEvent")
    Check.isTrue("audio.resolve.missingUndefined", !missing.defined && !missing.resolved)

    val ta = data.template("TestTank")
    Check.isTrue("audio.template.found", ta != null)
    Check.eq("audio.template.voiceCreate", "TestVoiceCreate", ta?.field("voicecreate"))
    Check.eq("audio.template.onDamaged", "TestBlast", ta?.field("soundondamaged"))
    Check.eq("audio.template.dieFxCount", 1, ta?.dieFx?.size)
    val rule = ta!!.dieFx[0]
    Check.eq("audio.template.dieFxName", "FX_TestDie", rule.fxName)
    Check.isTrue("audio.dieRule.acceptsExplosion", rule.accepts("EXPLOSION"))
    Check.isTrue("audio.dieRule.rejectsCrushed", !rule.accepts("CRUSHED"))
    Check.isTrue("audio.dieRule.acceptsUnknown", rule.accepts(null))

    val cov = resolver.coverage()
    Check.eq("audio.cov.defined", 3, cov.definedEvents)
    Check.eq("audio.cov.definedResolved", 3, cov.definedResolved)
    Check.eq("audio.cov.referenced", 4, cov.referencedNames)
    Check.eq("audio.cov.refDefined", 3, cov.referencedDefined)
    Check.eq("audio.cov.refResolved", 3, cov.referencedResolved)
    Check.eq("audio.cov.undefined", listOf("TestVoiceSelectMissing"), cov.undefinedReferenced)
    Check.eq("audio.cov.dialogDefined", 2, cov.dialogDefined)
    Check.eq("audio.cov.dialogResolved", 2, cov.dialogResolved)
}

// ---------------------------------------------------------------- Director tests

private fun directorFixtureDb(): TemplateDb {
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

private fun testAudioDirector() {
    val resolver = audioFixtureResolver()
    val events: List<SimEvent> = listOf(
        SimEvent.Fire(10, shooterId = 5, targetId = 6, weaponName = "TestGun"),
        SimEvent.Fire(11, shooterId = 5, targetId = 6, weaponName = "UnknownGun"),
        SimEvent.Damage(12, targetId = 5, amountMilli = 280_000, multiplierTenThousandths = 10_000, damageType = "EXPLOSION", healthAfterMilli = 200_000),
        SimEvent.Damage(13, targetId = 5, amountMilli = 100_000, multiplierTenThousandths = 10_000, damageType = "EXPLOSION", healthAfterMilli = 100_000),
        SimEvent.Death(20, entityId = 5, templateName = "TestTank", ownerId = 1),
        SimEvent.Spawn(21, entityId = 7, templateName = "TestTank", ownerId = 1, produced = true),
        SimEvent.Spawn(22, entityId = 8, templateName = "TestTank", ownerId = 1, produced = false),
        SimEvent.SupplyDelivered(23, playerId = 1, truckId = 7, boxes = 4, cash = 300),
        SimEvent.FactoryProduceStart(24, factoryId = 3, playerId = 1, templateName = "TestTank", cost = 900)
    )

    fun runOnce(): AudioDirector {
        val director = AudioDirector(
            resolver, directorFixtureDb(),
            entityTemplateName = { "TestTank" },
            playerFaction = { id -> if (id == 1) "America" else "GLA" }
        )
        events.forEach { director.onEvent(it) }
        director.onMatchEnd(30, winnerPlayerId = 1, loserPlayerId = 2)
        return director
    }

    val d = runOnce()
    val cats = d.cues.map { it.category }
    Check.eq(
        "audio.dir.categories",
        listOf("FIRE", "DAMAGE", "DEATH", "CREATE", "SUPPLY", "PRODUCE", "MATCH_END", "MATCH_END"),
        cats
    )
    // Variant rule pinned: (tick*31 + seed) % resolvedCount; TestBlast has 2 resolved stems.
    Check.eq("audio.dir.fireCueStem", "blast_b", d.cues[0].stem) // (10*31+5) % 2 == 1
    Check.eq("audio.dir.fireCueEvent", "TestBlast", d.cues[0].eventName)
    Check.eq("audio.dir.createCueStem", "vtesta", d.cues[3].stem)
    Check.eq("audio.dir.createCueArchive", "SpeechArch", d.cues[3].archive)
    Check.eq("audio.dir.endCueLoser", "EvaGLA_Defeat", d.cues[6].eventName)
    Check.eq("audio.dir.endCueWinner", "EvaUSA_Victory", d.cues[7].eventName)
    Check.eq("audio.dir.noSoundFire", 1, d.noSoundByKind["FIRE_NO_FIELD"])
    Check.eq("audio.dir.noSoundDamageSilent", 1, d.noSoundByKind["DAMAGE_SILENT"])
    Check.eq("audio.dir.byCategoryFire", 1, d.cuesByCategory["FIRE"])

    // Determinism: identical event stream -> identical cue list.
    val d2 = runOnce()
    Check.eq("audio.dir.deterministic", d.cues, d2.cues)
}
