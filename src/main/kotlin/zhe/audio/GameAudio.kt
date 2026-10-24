package zhe.audio

import zhe.sim.SimEvent
import zhe.sim.TemplateDb

/**
 * Stage-4 slice 19 — the in-game audio feed: the presentation-side
 * layer between a running match and whatever plays sound. It owns an
 * [AudioDirector] for the sim-event cues (fire, damage, death, create,
 * supply, produce, construction, match end) and adds the policies the
 * director deliberately does not own:
 *
 *  - UNDER-ATTACK alerts: a Damage event on a HUMAN-owned entity
 *    emits the MiscAudio radar warning (structure vs unit variants,
 *    both the retail `RadarNotify*UnderAttack` events) — but at most
 *    one alert per 2 seconds of game time, so a battle does not
 *    machine-gun the warning. AI-owned damage never alerts the human.
 *  - POWER edges: the snapshot's low-power flag is presentation
 *    state (there is no kernel event for it, and adding one would
 *    move the match digests), so [onPowerState] watches transitions
 *    and plays the SoundEffects `BuildingDisabled` / `BuildingEnabled`
 *    events on the edges only.
 *  - UI acks: selection / move / attack orders play the ordered
 *    template's own VoiceSelect / VoiceMove / VoiceAttack fields.
 *
 * Everything here is output-only: the feed reads the kernel's
 * append-only event log through a cursor (exactly like slice 16's
 * last-fired table) and snapshot flags, and never writes back into
 * the simulation — so wiring audio cannot move any match digest.
 * Events with no definition, no resolved file, or a NoSound sentinel
 * are counted in [noSoundByKind], never synthesized.
 *
 * Threading: single-threaded by contract — the match loop thread owns
 * the feed (it calls [consume], [onPowerState], the UI ack methods
 * and [drain] in order). The player drains cues and resolves them to
 * bytes on its own side.
 */
class GameAudioFeed(
    private val resolver: AudioResolver,
    db: TemplateDb,
    /** entityId -> template name (live lookup into the running sim). */
    private val entityTemplateName: (Int) -> String?,
    /** entityId -> owning player id, or null for dead/unknown entities. */
    private val entityOwner: (Int) -> Int?,
    /** entityId -> true for structures (statics), false for mobiles. */
    private val entityIsStructure: (Int) -> Boolean,
    /** playerId -> faction string as the sim knows it. */
    playerFaction: (Int) -> String?,
    /** The human player's id: alerts and power sounds are theirs only. */
    private val humanPlayerId: Int,
    /** Sim ticks per second of the match (the 2-second alert throttle is measured in ticks). */
    private val ticksPerSecond: Int = 30
) {
    private val director = AudioDirector(resolver, db, entityTemplateName, playerFaction)

    /** Cues the director has emitted that [drain] has not handed out yet. */
    private var directorCursor = 0

    /** Presentation-policy cues (alerts, power edges, UI acks) awaiting [drain]. */
    private val pending = ArrayList<AudioCue>()

    /** Why cues were dropped (undefined / unresolved / NoSound / throttled). */
    val noSoundByKind = sortedMapOf<String, Int>()

    /** Last sim tick an under-attack alert fired, or -1 when none has. */
    private var lastAlertTick = -1

    /** The human's low-power state as of the last [onPowerState] call. */
    private var humanLowPower = false

    /** When true, [drain] returns nothing and queued cues are dropped. */
    var muted: Boolean = false
        set(value) {
            field = value
            if (value) {
                pending.clear()
                directorCursor = director.cues.size
            }
        }

    private fun noSound(kind: String) {
        noSoundByKind[kind] = (noSoundByKind[kind] ?: 0) + 1
    }

    /**
     * Emit one cue for [eventName] with the director's stable variant
     * rule — index = (tick * 31 + seed) mod resolved stems — so the
     * same event stream always yields the identical cue list.
     */
    private fun emit(tick: Int, category: String, eventName: String, seed: Int, noSoundPrefix: String) {
        val r = resolver.resolveEvent(eventName)
        if (!r.defined) {
            noSound("${noSoundPrefix}_UNDEFINED")
            return
        }
        val resolved = r.resolvedStems()
        if (resolved.isEmpty()) {
            noSound("${noSoundPrefix}_UNRESOLVED")
            return
        }
        val pick = resolved[(tick * 31 + seed).mod(resolved.size)]
        val hit = pick.hit!!
        pending += AudioCue(tick, category, r.def!!.name, pick.stem, hit.archive, hit.entry)
    }

    /** Emit for a template Voice/Sound field, honouring missing fields and the NoSound sentinel. */
    private fun emitTemplateField(
        tick: Int, category: String, templateName: String,
        fieldKey: String, seed: Int, noSoundPrefix: String
    ) {
        val ta = resolver.data.template(templateName)
        val value = ta?.field(fieldKey)
        if (value == null) {
            noSound("${noSoundPrefix}_NO_FIELD")
            return
        }
        if (value.equals("NoSound", true) || value.equals("None", true)) {
            noSound("${noSoundPrefix}_SILENT")
            return
        }
        emit(tick, category, value, seed, noSoundPrefix)
    }

    /**
     * Consume new kernel events (the caller passes the sim's full
     * append-only log; the cursor visits each event once). Damage to
     * a human-owned entity additionally runs the under-attack alert
     * policy before the director sees the event.
     */
    fun consume(events: List<SimEvent>) {
        var i = eventCursor
        eventCursor = events.size
        while (i < events.size) {
            val ev = events[i++]
            if (ev is SimEvent.Damage) onDamageAlert(ev)
            director.onEvent(ev)
        }
    }

    private var eventCursor = 0

    private fun onDamageAlert(ev: SimEvent.Damage) {
        if (entityOwner(ev.targetId) != humanPlayerId) return
        if (lastAlertTick >= 0 && ev.tick - lastAlertTick < 2 * ticksPerSecond) {
            noSound("ALERT_THROTTLED")
            return
        }
        val miscKey = if (entityIsStructure(ev.targetId)) {
            "radarnotifystructureunderattacksound"
        } else {
            "radarnotifyunitunderattacksound"
        }
        val eventName = resolver.data.miscAudio[miscKey]
        if (eventName == null) {
            noSound("ALERT_NO_MAPPING")
            return
        }
        lastAlertTick = ev.tick
        emit(ev.tick, "ALERT", eventName, ev.targetId, "ALERT")
    }

    /**
     * The human's low-power flag from the latest snapshot. Only
     * transitions play a sound: entering low power plays
     * `BuildingDisabled`, leaving it plays `BuildingEnabled`.
     */
    fun onPowerState(tick: Int, lowPower: Boolean) {
        if (lowPower == humanLowPower) return
        humanLowPower = lowPower
        emit(tick, "POWER", if (lowPower) "BuildingDisabled" else "BuildingEnabled", humanPlayerId, "POWER")
    }

    /** The human selected a unit/structure of [templateName]: its VoiceSelect line. */
    fun select(tick: Int, templateName: String) =
        emitTemplateField(tick, "UI", templateName, "voiceselect", templateName.hashCode(), "UI_SELECT")

    /** The human ordered a move: the ordered template's VoiceMove ack. */
    fun moveAck(tick: Int, templateName: String) =
        emitTemplateField(tick, "UI", templateName, "voicemove", templateName.hashCode(), "UI_MOVE")

    /** The human ordered an attack: the ordered template's VoiceAttack ack. */
    fun attackAck(tick: Int, templateName: String) =
        emitTemplateField(tick, "UI", templateName, "voiceattack", templateName.hashCode(), "UI_ATTACK")

    /** Match-end dialogs (victory for the winner, defeat for the loser); skipped for draws/timeouts by the caller. */
    fun onMatchEnd(tick: Int, winnerPlayerId: Int?, loserPlayerId: Int) =
        director.onMatchEnd(tick, winnerPlayerId, loserPlayerId)

    /** All cues emitted since the last drain, in emission order; empty when muted. */
    fun drain(): List<AudioCue> {
        if (muted) {
            pending.clear()
            directorCursor = director.cues.size
            return emptyList()
        }
        val out = ArrayList<AudioCue>(pending.size + director.cues.size - directorCursor)
        // Director cues and policy cues interleave by tick in the
        // real stream only loosely; the player plays them in drain
        // order, and every cue carries its tick for diagnosis.
        // Director cues first (they were emitted by consume()), then
        // policy cues queued since — both lists are tick-ordered.
        while (directorCursor < director.cues.size) out += director.cues[directorCursor++]
        out += pending
        pending.clear()
        return out
    }

    /** Director-side drop counts (fire/damage/death/create/supply/produce/construction). */
    val directorNoSound: Map<String, Int> get() = director.noSoundByKind
}

/**
 * A capped, least-recently-used cache of decoded WAV clips. Clips are
 * keyed by "archive:entry" (the [AudioCue]'s identity); a single clip
 * larger than the cap is never cached (it still plays — the caller
 * decodes it fresh). Sizes are decoded PCM bytes (samples × 2).
 */
class PcmCache(val capBytes: Long = 8L * 1024 * 1024) {
    private val map = LinkedHashMap<String, WavAudio>(16, 0.75f, true)

    /** Decoded bytes currently held. */
    var bytesUsed: Long = 0L
        private set

    /** Clips evicted to make room. */
    var evictions: Int = 0
        private set

    fun get(key: String): WavAudio? = map[key]

    /** Returns true when the clip is cached (false when it exceeds the cap alone). */
    fun put(key: String, audio: WavAudio): Boolean {
        val size = audio.samples.size.toLong() * 2L
        if (size > capBytes) return false
        val old = map.remove(key)
        if (old != null) bytesUsed -= old.samples.size.toLong() * 2L
        while (bytesUsed + size > capBytes && map.isNotEmpty()) {
            val eldest = map.entries.iterator().next()
            map.remove(eldest.key)
            bytesUsed -= eldest.value.samples.size.toLong() * 2L
            evictions++
        }
        map[key] = audio
        bytesUsed += size
        return true
    }

    fun clear() {
        map.clear()
        bytesUsed = 0L
    }

    val size: Int get() = map.size
}

/**
 * A tiny software mixer: up to [maxVoices] decoded clips, each
 * resampled to [outputRate] mono by linear interpolation (stereo
 * folds to mono by channel average), summed with saturation clamping.
 * Rendered output is what an AudioTrack consumes; the mixer itself is
 * pure Kotlin and unit-tested without Android.
 */
class PcmMixer(val outputRate: Int = 22050, val maxVoices: Int = 8) {
    private class Voice(val samples: ShortArray, var pos: Int) {
        /** Frames remaining in this voice. */
        val remaining: Int get() = samples.size - pos
    }

    private val voices = ArrayList<Voice>()

    /** Voices currently mixing. */
    val activeVoices: Int get() = voices.size

    /**
     * Enqueue a decoded clip. When the voice cap is reached the
     * OLDEST voice is dropped (a new gunshot matters more than a
     * dying tail). Returns false when the clip cannot play at all
     * (empty, or a header with no rate/channels).
     */
    fun play(audio: WavAudio): Boolean {
        val h = audio.header
        if (h.sampleRate <= 0 || h.channels <= 0 || audio.samples.isEmpty()) return false
        val mono = toMono(audio)
        val resampled = if (h.sampleRate == outputRate) mono else resample(mono, h.sampleRate, outputRate)
        if (resampled.isEmpty()) return false
        if (voices.size >= maxVoices) voices.removeAt(0)
        voices += Voice(resampled, 0)
        return true
    }

    fun clear() {
        voices.clear()
    }

    /**
     * Render [frames] output frames, advancing every voice and
     * dropping finished ones. Silent when no voice is active.
     */
    fun render(frames: Int): ShortArray {
        val out = ShortArray(frames)
        if (voices.isEmpty()) return out
        val it = voices.iterator()
        while (it.hasNext()) {
            val v = it.next()
            val n = minOf(frames, v.remaining)
            for (i in 0 until n) {
                val sum = out[i].toInt() + v.samples[v.pos + i].toInt()
                out[i] = sum.coerceIn(-32768, 32767).toShort()
            }
            v.pos += n
            if (v.remaining <= 0) it.remove()
        }
        return out
    }

    private fun toMono(audio: WavAudio): ShortArray {
        val h = audio.header
        if (h.channels == 1) return audio.samples
        val frames = audio.samples.size / h.channels
        val out = ShortArray(frames)
        for (f in 0 until frames) {
            var sum = 0
            for (ch in 0 until h.channels) sum += audio.samples[f * h.channels + ch].toInt()
            out[f] = (sum / h.channels).toShort()
        }
        return out
    }

    private fun resample(mono: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (mono.isEmpty() || srcRate <= 0 || dstRate <= 0) return ShortArray(0)
        val outFrames = (mono.size.toLong() * dstRate / srcRate).toInt()
        if (outFrames <= 0) return ShortArray(0)
        val out = ShortArray(outFrames)
        for (i in 0 until outFrames) {
            val pos = i.toDouble() * srcRate / dstRate
            val lo = pos.toInt().coerceIn(0, mono.size - 1)
            val hi = (lo + 1).coerceIn(0, mono.size - 1)
            val frac = (pos - lo).toFloat()
            out[i] = (mono[lo] * (1f - frac) + mono[hi] * frac).toInt().toShort()
        }
        return out
    }
}
