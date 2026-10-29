package zhe.audio

import zhe.sim.SimEvent
import zhe.sim.TemplateDb

/**
 * Stage-4 slice-5 sim hook: consumes the simulation's event stream and
 * emits the deterministic, timed cue list the retail audio engine would
 * have produced — (tick, event name, resolved archive file). No playback
 * or mixing here; that is a front-end concern.
 *
 * Every mapping is grounded in the game's own data:
 *  - FIRE     <- Weapon block's `FireSound` field (Weapon.ini)
 *  - DAMAGE   <- template's `SoundOnDamaged` / `SoundOnReallyDamaged`,
 *                fired once when the entity's health first crosses the
 *                1/2 / 1/4 state boundary (the two named retail damage
 *                states; the boundary values are this director's
 *                documented convention — Body modules define no numbers)
 *  - DEATH    <- template's `FXListDie` modules: first module whose
 *                `DeathTypes` accepts the killing blow's damage type,
 *                its `DeathFX` FXList's `Sound` name
 *  - CREATE   <- produced template's `VoiceCreate` (UnitSpecificSounds)
 *  - SUPPLY   <- MiscAudio `MoneyDepositSound` semantic mapping
 *  - PRODUCE  <- MiscAudio `MoneyWithdrawSound` semantic mapping
 *  - CONSTRUCT<- ConstructionPlaced -> SoundEffects `PlaceBuilding`;
 *                ConstructionCompleted -> the owner's builder voice
 *                (DozerUSA / DozerChina / Worker `VoiceBuildComplete`)
 *  - MATCH_END<- Speech.ini DialogEvents `Eva<faction>_Victory/_Defeat`
 *                (faction token: America -> USA, per the EvaUSA_* names)
 *
 * Variant choice among an event's resolved stems is a stable integer
 * rule — index = (tick * 31 + entityOrPlayerId) mod count — never random,
 * so the same event stream always yields the identical cue list.
 * Events whose data defines no sound are counted, never faked.
 */
data class AudioCue(
    val tick: Int,
    val category: String,
    val eventName: String,
    val stem: String,
    val archive: String,
    val entry: String
) {
    fun serialize(): String = "t=$tick $category event=$eventName stem=$stem file=$archive:$entry"
}

class AudioDirector(
    private val resolver: AudioResolver,
    private val db: TemplateDb,
    /** entityId -> template name (live lookup into the running sim). */
    private val entityTemplateName: (Int) -> String?,
    /** playerId -> faction string as the sim knows it ("America", "GLA", ...). */
    private val playerFaction: (Int) -> String?
) {
    val cues = ArrayList<AudioCue>()
    val cuesByCategory = sortedMapOf<String, Int>()
    val noSoundByKind = sortedMapOf<String, Int>()

    /** Sim event kinds this director deliberately does not map (Intercept, PathFailed, ProduceRejected, Eliminated-via-onMatchEnd). */
    var unmappedEvents = 0
        private set

    private val damageState = HashMap<Int, Int>()
    private val lastDamageType = HashMap<Int, String>()

    private fun noSound(kind: String) {
        noSoundByKind[kind] = (noSoundByKind[kind] ?: 0) + 1
    }

    /** Emit one cue for [eventName] if it resolves; otherwise count why not. */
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
        cues += AudioCue(tick, category, r.def!!.name, pick.stem, hit.archive, hit.entry)
        cuesByCategory[category] = (cuesByCategory[category] ?: 0) + 1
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

    fun onEvent(ev: SimEvent) {
        when (ev) {
            is SimEvent.Fire -> {
                val eventName = resolver.data.weaponFireSound[ev.weaponName.lowercase()]
                if (eventName == null) noSound("FIRE_NO_FIELD")
                else emit(ev.tick, "FIRE", eventName, ev.shooterId, "FIRE")
            }
            is SimEvent.Damage -> {
                lastDamageType[ev.targetId] = ev.damageType
                val templateName = entityTemplateName(ev.targetId) ?: return
                val maxHealth = db.objectTemplate(templateName)?.maxHealthMilli ?: return
                if (maxHealth <= 0) return
                val newState = when {
                    ev.healthAfterMilli * 4 <= maxHealth -> 2
                    ev.healthAfterMilli * 2 <= maxHealth -> 1
                    else -> 0
                }
                val prev = damageState[ev.targetId] ?: 0
                if (newState > prev) {
                    damageState[ev.targetId] = newState
                    emitTemplateField(
                        ev.tick, "DAMAGE", templateName,
                        if (newState == 2) "soundonreallydamaged" else "soundondamaged",
                        ev.targetId, "DAMAGE"
                    )
                }
            }
            is SimEvent.Death -> {
                val ta = resolver.data.template(ev.templateName)
                val killingType = lastDamageType[ev.entityId]
                if (ta == null || ta.dieFx.isEmpty()) {
                    noSound("DEATH_NO_MODULE")
                } else {
                    val rule = ta.dieFx.firstOrNull { it.accepts(killingType) }
                    if (rule == null) {
                        noSound("DEATH_NO_MATCH")
                    } else {
                        val sounds = resolver.data.fxSounds[rule.fxName.lowercase()]
                        if (sounds.isNullOrEmpty()) noSound("DEATH_FX_SILENT")
                        else for (soundName in sounds) emit(ev.tick, "DEATH", soundName, ev.entityId, "DEATH")
                    }
                }
                damageState.remove(ev.entityId)
                lastDamageType.remove(ev.entityId)
            }
            is SimEvent.Spawn -> {
                if (ev.produced) {
                    emitTemplateField(ev.tick, "CREATE", ev.templateName, "voicecreate", ev.entityId, "CREATE")
                }
            }
            is SimEvent.SupplyDelivered -> {
                val eventName = resolver.data.miscAudio["moneydepositsound"]
                if (eventName == null) noSound("SUPPLY_NO_MAPPING")
                else emit(ev.tick, "SUPPLY", eventName, ev.playerId, "SUPPLY")
            }
            is SimEvent.FactoryProduceStart -> {
                val eventName = resolver.data.miscAudio["moneywithdrawsound"]
                if (eventName == null) noSound("PRODUCE_NO_MAPPING")
                else emit(ev.tick, "PRODUCE", eventName, ev.playerId, "PRODUCE")
            }
            is SimEvent.ProduceStart -> {
                val eventName = resolver.data.miscAudio["moneywithdrawsound"]
                if (eventName == null) noSound("PRODUCE_NO_MAPPING")
                else emit(ev.tick, "PRODUCE", eventName, ev.playerId, "PRODUCE")
            }
            is SimEvent.Eliminated -> unmappedEvents++ // paired with the winner via onMatchEnd
            is SimEvent.Intercept -> unmappedEvents++
            is SimEvent.PathFailed -> unmappedEvents++
            is SimEvent.ProduceRejected -> unmappedEvents++
            // Slice 19 construction cues, all from the real data:
            // placing a foundation plays the SoundEffects
            // `PlaceBuilding` event; a completed structure plays its
            // owner's builder voice (the Voice.ini build-complete
            // lines are per faction: DozerUSA / DozerChina /
            // Worker). Cancellation has no event anywhere in the
            // data — counted, not faked.
            is SimEvent.ConstructionPlaced -> {
                emit(ev.tick, "CONSTRUCT", "PlaceBuilding", ev.siteId, "CONSTRUCT_PLACE")
            }
            is SimEvent.ConstructionCompleted -> {
                val faction = playerFaction(ev.playerId)
                val eventName = when {
                    faction.equals("America", true) -> "DozerUSAVoiceBuildComplete"
                    faction.equals("China", true) -> "DozerChinaVoiceBuildComplete"
                    faction.equals("GLA", true) -> "WorkerVoiceBuildComplete"
                    else -> null
                }
                if (eventName == null) noSound("CONSTRUCT_COMPLETE_NO_FACTION")
                else emit(ev.tick, "CONSTRUCT", eventName, ev.siteId, "CONSTRUCT_COMPLETE")
            }
            is SimEvent.ConstructionCancelled -> unmappedEvents++
            // Slice 20 events: the launch has real per-weapon fire
            // sounds in the data (the firing weapons' FireSound) but
            // those ride the Fire-event path in retail, which the
            // kernel's scheduled impacts do not synthesize; the
            // charge/research events name no sound anywhere in the
            // loaded data either. All four are counted unmapped —
            // never substituted with an invented cue.
            is SimEvent.SuperweaponCharged -> unmappedEvents++
            is SimEvent.SuperweaponLaunched -> unmappedEvents++
            is SimEvent.ResearchStarted -> unmappedEvents++
            is SimEvent.ResearchCompleted -> unmappedEvents++
            // Slice 28 events: no cue for a sale, a queue
            // cancellation, or a science purchase/grant is named
            // anywhere in the loaded audio data this director
            // resolves — counted unmapped, never substituted.
            is SimEvent.Sold -> unmappedEvents++
            is SimEvent.QueueCancelled -> unmappedEvents++
            is SimEvent.SciencePurchased -> unmappedEvents++
            is SimEvent.ScienceGranted -> unmappedEvents++
            // Slice 29 events: a General's power's launch/charge
            // names no cue in the loaded audio data either (their
            // payload sounds ride the same Fire/impact paths as the
            // slice-20 launches) — counted unmapped, never invented.
            is SimEvent.GeneralPowerCharged -> unmappedEvents++
            is SimEvent.GeneralPowerLaunched -> unmappedEvents++
        }
    }

    /**
     * Victory/defeat DialogEvent cues, called by the driver when the match
     * ends (the Eliminated event alone does not name the winner).
     */
    fun onMatchEnd(tick: Int, winnerPlayerId: Int?, loserPlayerId: Int) {
        fun dialogCue(playerId: Int, suffix: String) {
            val faction = playerFaction(playerId) ?: run { noSound("MATCH_END_NO_FACTION"); return }
            val token = if (faction.equals("America", true)) "USA" else faction
            val dialogName = "Eva${token}_$suffix"
            val resolved = resolver.resolveDialog(dialogName)
            if (resolved == null) {
                noSound("MATCH_END_UNDEFINED")
                return
            }
            val (fileName, hit) = resolved
            if (hit == null) {
                noSound("MATCH_END_UNRESOLVED")
                return
            }
            cues += AudioCue(tick, "MATCH_END", dialogName, fileName.substringBeforeLast('.'), hit.archive, hit.entry)
            cuesByCategory["MATCH_END"] = (cuesByCategory["MATCH_END"] ?: 0) + 1
        }
        dialogCue(loserPlayerId, "Defeat")
        if (winnerPlayerId != null) dialogCue(winnerPlayerId, "Victory")
    }
}
