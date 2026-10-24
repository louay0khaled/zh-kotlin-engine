package zhe.audio

import zhe.big.BigArchive
import zhe.ini.IniParser
import java.io.File

/**
 * The game's audio definition layer, parsed from the real INI extract set
 * (stage 4, slice 5). The retail audio engine resolves a *name* the game
 * logic asks for (a weapon's FireSound, a unit's VoiceCreate, ...) to an
 * AudioEvent block, whose `Sounds` list names loose file stems that live
 * inside the .big audio archives. This file rebuilds that chain:
 *
 *   reference (INI field) -> AudioEvent (SoundEffects.ini / Voice.ini)
 *     -> file stems -> archive entries (AudioZH / AudioEnglishZH /
 *        SpeechZH / SpeechEnglishZH)
 *
 * DialogEvents (Speech.ini) and MusicTracks (Music.ini) skip the event
 * layer and name their file directly (`Filename = x.wav` / `x.mp3`).
 *
 * The REA FieldParse sweep carries no AudioEvent table (audio events are
 * not FieldParse thing-templates), so the field vocabulary here comes from
 * the INI blocks themselves, cross-checked against ~1,400 real blocks.
 */

/** One `AudioEvent` block: the Sounds stems plus loop Attack/Decay stems. */
data class AudioEventDef(
    val name: String,
    val sounds: List<String>,
    val attack: List<String>,
    val decay: List<String>,
    val control: String?,
    val type: String?,
    val sourceFile: String
) {
    /** All file stems this event can play (Sounds, then loop Attack/Decay). */
    val allStems: List<String> get() = sounds + attack + decay
}

/** A `Behavior = FXListDie` module: which FXList plays for which death types. */
data class DieFxRule(
    val baseAll: Boolean,
    val plus: Set<String>,
    val minus: Set<String>,
    val fxName: String
) {
    /**
     * Retail DeathTypes semantics: a base of ALL or NONE, adjusted by
     * +TYPE / -TYPE tokens. [damageType] is the killing blow's damage type
     * (null when no damage preceded the death — then only ALL-base rules
     * match). One documented alias: CRUSH damage produces CRUSHED deaths.
     */
    fun accepts(damageType: String?): Boolean {
        if (damageType == null) return baseAll
        val t = damageType.uppercase()
        if (t in minus) return false
        if (t in plus) return true
        if (t == "CRUSH" && "CRUSHED" in plus) return true
        if (t == "CRUSH" && "CRUSHED" in minus) return false
        return baseAll
    }

    companion object {
        fun parse(deathTypes: String, fxName: String): DieFxRule {
            val tokens = deathTypes.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            var base = false
            val plus = HashSet<String>()
            val minus = HashSet<String>()
            for ((i, tok) in tokens.withIndex()) {
                when {
                    i == 0 && tok.equals("ALL", true) -> base = true
                    i == 0 && tok.equals("NONE", true) -> base = false
                    tok.startsWith("+") -> plus += tok.substring(1).uppercase()
                    tok.startsWith("-") -> minus += tok.substring(1).uppercase()
                    tok.equals("ALL", true) -> base = true
                    tok.equals("NONE", true) -> base = false
                }
            }
            return DieFxRule(base, plus, minus, fxName)
        }
    }
}

/** Everything audio about one Object template, from its INI block. */
data class TemplateAudio(
    /** Voice/Sound scalar fields (object scope merged with the UnitSpecificSounds child, child wins). Keys lowercase. */
    val fields: Map<String, String>,
    /** FXListDie modules in block order. */
    val dieFx: List<DieFxRule>
) {
    fun field(key: String): String? = fields[key.lowercase()]
}

/** The parsed audio definition layer over the whole extract set. */
class AudioData private constructor(
    val events: Map<String, AudioEventDef>,
    val dialogEvents: Map<String, String>,
    val musicTracks: Map<String, String>,
    val miscAudio: Map<String, String>,
    val weaponFireSound: Map<String, String>,
    val templateAudio: Map<String, TemplateAudio>,
    val fxSounds: Map<String, List<String>>,
    /** Distinct event names referenced by game data (weapons, templates, MiscAudio), excluding the NoSound sentinel. */
    val referencedEventNames: Set<String>,
    val noSoundReferenceCount: Int,
    val notes: List<String>
) {
    fun eventDef(name: String): AudioEventDef? = events[name.lowercase()]
    fun template(name: String): TemplateAudio? = templateAudio[name.lowercase()]

    companion object {
        private fun stemsOf(raw: String?): List<String> =
            raw?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() } ?: emptyList()

        private fun isSilent(value: String?): Boolean =
            value == null || value.equals("NoSound", true) || value.equals("None", true)

        fun load(extractDir: File): AudioData {
            val notes = ArrayList<String>()
            fun doc(fileName: String) =
                File(extractDir, fileName).takeIf { it.isFile }?.let { IniParser.parse(it.readBytes()) }

            // --- AudioEvent definitions: Default layer, then ZH SFX, then ZH voices (later wins). ---
            val events = LinkedHashMap<String, AudioEventDef>()
            var collisions = 0
            fun loadEvents(fileName: String) {
                val d = doc(fileName) ?: run { notes += "missing $fileName"; return }
                for (b in d.blocks("AudioEvent")) {
                    val name = b.name ?: continue
                    val def = AudioEventDef(
                        name = name,
                        sounds = b.fieldAll("Sounds").flatMap { stemsOf(it) },
                        attack = b.fieldAll("Attack").flatMap { stemsOf(it) },
                        decay = b.fieldAll("Decay").flatMap { stemsOf(it) },
                        control = b.field("Control"),
                        type = b.field("Type"),
                        sourceFile = fileName
                    )
                    if (events.put(name.lowercase(), def) != null) collisions++
                }
            }
            loadEvents("Data_INI_Default_SoundEffects.ini")
            loadEvents("Data_INI_SoundEffects.ini")
            loadEvents("Data_INI_Voice.ini")
            if (collisions > 0) notes += "AudioEvent name collisions across layers (later file won): $collisions"

            // --- DialogEvents: name -> explicit Filename (Default layer, then ZH). ---
            val dialogs = LinkedHashMap<String, String>()
            for (f in listOf("Data_INI_Default_Speech.ini", "Data_INI_Speech.ini")) {
                val d = doc(f)
                if (d == null) { notes += "missing $f"; continue }
                for (b in d.blocks("DialogEvent")) {
                    val fn = b.field("Filename")
                    if (b.name != null && fn != null) dialogs[b.name.lowercase()] = fn.trim()
                }
            }

            // --- MusicTracks: name -> explicit Filename. ---
            val music = LinkedHashMap<String, String>()
            for (f in listOf("Data_INI_Default_Music.ini", "Data_INI_Music.ini")) {
                val d = doc(f)
                if (d == null) { notes += "missing $f"; continue }
                for (b in d.blocks("MusicTrack")) {
                    val fn = b.field("Filename")
                    if (b.name != null && fn != null) music[b.name.lowercase()] = fn.trim()
                }
            }

            // --- MiscAudio: semantic key -> AudioEvent name. ---
            val misc = LinkedHashMap<String, String>()
            doc("Data_INI_MiscAudio.ini")?.let { d ->
                for (b in d.blocks("MiscAudio")) {
                    for ((k, vs) in b.fields) vs.firstOrNull()?.let { misc[k] = it.trim() }
                }
            }
            if (misc.isEmpty()) notes += "MiscAudio.ini produced no mappings"

            // --- Weapons: weapon name -> FireSound event name. ---
            val fireSounds = LinkedHashMap<String, String>()
            doc("Data_INI_Weapon.ini")?.let { d ->
                for (b in d.blocks("Weapon")) {
                    val fs = b.field("FireSound")
                    if (b.name != null && !isSilent(fs)) fireSounds[b.name.lowercase()] = fs!!.trim()
                }
            }

            // --- FXLists: FX name -> its Sound children event names. ---
            val fxSounds = LinkedHashMap<String, List<String>>()
            for (f in listOf("Data_INI_Default_FXList.ini", "Data_INI_FXList.ini")) {
                val d = doc(f)
                if (d == null) { notes += "missing $f"; continue }
                for (b in d.blocks("FXList")) {
                    val name = b.name ?: continue
                    val sounds = b.children("Sound").mapNotNull { it.field("Name")?.trim() }
                    fxSounds[name.lowercase()] = sounds
                }
            }

            // --- Object templates: Voice*/Sound* fields + FXListDie modules. ---
            val templates = LinkedHashMap<String, TemplateAudio>()
            val objectFiles = extractDir.listFiles { f ->
                f.isFile && (f.name.contains("_Object") || f.name.contains("_object"))
            }?.sortedBy { it.name } ?: emptyList()
            var dieModules = 0
            for (f in objectFiles) {
                val d = IniParser.parse(f.readBytes())
                for (b in d.blocks("Object")) {
                    val name = b.name ?: continue
                    val fields = LinkedHashMap<String, String>()
                    fun collect(blockFields: Map<String, List<String>>) {
                        for ((k, vs) in blockFields) {
                            if (k.startsWith("voice") || k.startsWith("sound")) {
                                vs.firstOrNull()?.trim()?.split(Regex("\\s+"))?.firstOrNull()
                                    ?.let { fields[k] = it }
                            }
                        }
                    }
                    collect(b.fields)
                    b.child("UnitSpecificSounds")?.let { collect(it.fields) }
                    val dieFx = b.children("Behavior")
                        .filter { it.moduleClass?.equals("FXListDie", true) == true }
                        .mapNotNull { m ->
                            val fx = m.field("DeathFX") ?: return@mapNotNull null
                            dieModules++
                            DieFxRule.parse(m.field("DeathTypes") ?: "ALL", fx.trim())
                        }
                    templates[name.lowercase()] = TemplateAudio(fields, dieFx)
                }
            }
            notes += "object files scanned for audio fields: ${objectFiles.size}; FXListDie modules: $dieModules"

            // --- Referenced-name census (what game data actually asks the audio engine to play). ---
            val referenced = LinkedHashSet<String>()
            var noSoundRefs = 0
            fun reference(value: String?) {
                if (value == null) return
                if (isSilent(value)) noSoundRefs++ else referenced += value
            }
            fireSounds.values.forEach { reference(it) }
            for ((_, ta) in templates) ta.fields.values.forEach { reference(it) }
            misc.values.forEach { reference(it) }

            return AudioData(
                events = events,
                dialogEvents = dialogs,
                musicTracks = music,
                miscAudio = misc,
                weaponFireSound = fireSounds,
                templateAudio = templates,
                fxSounds = fxSounds,
                referencedEventNames = referenced,
                noSoundReferenceCount = noSoundRefs,
                notes = notes
            )
        }
    }
}

/** One archive entry that a stem or filename resolved to. */
data class FileHit(val archive: String, val entry: String, val size: Long)

/**
 * Case-insensitive index over the audio archives: file stems (for
 * AudioEvent `Sounds` lists) and full file names (for DialogEvent /
 * MusicTrack `Filename` fields).
 */
class ArchiveIndex private constructor(
    val archiveNames: List<String>,
    private val byStem: Map<String, List<FileHit>>,
    private val byFileName: Map<String, List<FileHit>>
) {
    fun stem(stem: String): List<FileHit> = byStem[stem.lowercase()] ?: emptyList()
    fun fileName(name: String): List<FileHit> = byFileName[name.lowercase()] ?: emptyList()
    val stemCount: Int get() = byStem.size

    companion object {
        /**
         * Slice 19: the same index over any [BigSource] (streamed
         * archives included) — the Android audio path opens its audio
         * archives streamed, so it cannot build [BigArchive] pairs.
         * Entry names alone build the index; no bytes are read here.
         */
        fun ofSources(archives: List<Pair<String, zhe.big.BigSource>>): ArchiveIndex {
            val byStem = LinkedHashMap<String, MutableList<FileHit>>()
            val byName = LinkedHashMap<String, MutableList<FileHit>>()
            for ((archiveName, arc) in archives) {
                for (e in arc.entries) {
                    val hit = FileHit(archiveName, e.name, e.size)
                    val base = e.name.substringAfterLast('\\').substringAfterLast('/')
                    byName.getOrPut(base.lowercase()) { ArrayList() } += hit
                    val stem = base.substringBeforeLast('.', base)
                    byStem.getOrPut(stem.lowercase()) { ArrayList() } += hit
                }
            }
            return ArchiveIndex(archives.map { it.first }, byStem, byName)
        }

        fun of(archives: List<Pair<String, BigArchive>>): ArchiveIndex {
            val byStem = LinkedHashMap<String, MutableList<FileHit>>()
            val byName = LinkedHashMap<String, MutableList<FileHit>>()
            for ((archiveName, arc) in archives) {
                for (e in arc.entries) {
                    val hit = FileHit(archiveName, e.name, e.size)
                    val base = e.name.substringAfterLast('\\').substringAfterLast('/')
                    byName.getOrPut(base.lowercase()) { ArrayList() } += hit
                    val stem = base.substringBeforeLast('.', base)
                    byStem.getOrPut(stem.lowercase()) { ArrayList() } += hit
                }
            }
            return ArchiveIndex(archives.map { it.first }, byStem, byName)
        }

        /** Test factory: stem -> (archive, entry) pairs, plus explicit filenames. */
        fun synthetic(
            stems: Map<String, List<Pair<String, String>>>,
            files: Map<String, List<Pair<String, String>>> = emptyMap()
        ): ArchiveIndex {
            val byStem = stems.mapKeys { it.key.lowercase() }
                .mapValues { (_, v) -> v.map { (a, e) -> FileHit(a, e, 0) } }
            val byName = files.mapKeys { it.key.lowercase() }
                .mapValues { (_, v) -> v.map { (a, e) -> FileHit(a, e, 0) } }
            return ArchiveIndex(
                (stems.values + files.values).flatten().map { it.first }.distinct(),
                byStem, byName
            )
        }
    }
}

/** Resolves audio names to archive files and computes coverage statistics. */
class AudioResolver(val data: AudioData, val index: ArchiveIndex) {

    data class StemResolution(val stem: String, val hit: FileHit?)

    data class EventResolution(
        val name: String,
        val def: AudioEventDef?,
        val stems: List<StemResolution>
    ) {
        val defined: Boolean get() = def != null
        val resolved: Boolean get() = stems.any { it.hit != null }
        fun resolvedStems(): List<StemResolution> = stems.filter { it.hit != null }
        fun firstHit(): FileHit? = stems.firstOrNull { it.hit != null }?.hit
    }

    fun resolveEvent(name: String): EventResolution {
        val def = data.eventDef(name)
            ?: return EventResolution(name, null, emptyList())
        val stems = def.allStems.map { s -> StemResolution(s, index.stem(s).firstOrNull()) }
        return EventResolution(name, def, stems)
    }

    /** DialogEvent name -> (declared filename, archive hit or null); null when the event is undefined. */
    fun resolveDialog(name: String): Pair<String, FileHit?>? {
        val fn = data.dialogEvents[name.lowercase()] ?: return null
        return fn to index.fileName(fn).firstOrNull()
    }

    fun resolveMusic(name: String): Pair<String, FileHit?>? {
        val fn = data.musicTracks[name.lowercase()] ?: return null
        return fn to index.fileName(fn).firstOrNull()
    }

    data class Coverage(
        val definedEvents: Int,
        val definedResolved: Int,
        val referencedNames: Int,
        val referencedDefined: Int,
        val referencedResolved: Int,
        val unresolvedReferenced: List<String>,
        val undefinedReferenced: List<String>,
        val dialogDefined: Int,
        val dialogResolved: Int,
        val musicDefined: Int,
        val musicResolved: Int
    )

    fun coverage(): Coverage {
        var definedResolved = 0
        for ((_, def) in data.events) {
            if (def.allStems.any { index.stem(it).isNotEmpty() }) definedResolved++
        }
        var refDefined = 0
        var refResolved = 0
        val unresolved = ArrayList<String>()
        val undefined = ArrayList<String>()
        for (name in data.referencedEventNames) {
            val r = resolveEvent(name)
            if (!r.defined) {
                undefined += name
            } else {
                refDefined++
                if (r.resolved) refResolved++ else unresolved += name
            }
        }
        var dialogResolved = 0
        for ((name, _) in data.dialogEvents) {
            if (resolveDialog(name)?.second != null) dialogResolved++
        }
        var musicResolved = 0
        for ((name, _) in data.musicTracks) {
            if (resolveMusic(name)?.second != null) musicResolved++
        }
        return Coverage(
            definedEvents = data.events.size,
            definedResolved = definedResolved,
            referencedNames = data.referencedEventNames.size,
            referencedDefined = refDefined,
            referencedResolved = refResolved,
            unresolvedReferenced = unresolved.sorted(),
            undefinedReferenced = undefined.sorted(),
            dialogDefined = data.dialogEvents.size,
            dialogResolved = dialogResolved,
            musicDefined = data.musicTracks.size,
            musicResolved = musicResolved
        )
    }
}
