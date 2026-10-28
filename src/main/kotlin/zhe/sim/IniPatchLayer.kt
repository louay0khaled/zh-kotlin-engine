package zhe.sim

import zhe.big.BigSource
import zhe.ini.IniDocument
import zhe.ini.IniParser

/**
 * Stage-4 slice 21: the Community Patch INI layer
 * (`500_900_CommunityPatch_CoreINI.big`, the Generals Online community
 * patch's core INI set: 2,269 entries, ALL .ini, MD5
 * 037de7b3b22cd2236205cb09c48301bd).
 *
 * The archive is a full INI override layer that shadows retail INI in
 * load order — the same relationship INIZH.big has to the base game's
 * Ini.big. It does NOT shadow by matching retail file paths: the patch
 * reorganized the tree (retail's flat `Data\INI\Object\AmericaVehicle.ini`
 * family became a per-unit tree under `Data\INI\Object\Faction\...`,
 * `Shared\...`, `Campaign\...`; CommandSet/CommandButton split from
 * monoliths into per-faction folders; the old monolith paths survive
 * as ZERO-BYTE placeholders). Shadowing therefore happens where the
 * engine actually consumes the data — at the parsed-document level,
 * by ROLE, through [TemplateDb.fromDocuments]' existing
 * "last definition wins" rule:
 *
 *  - object documents: retail docs first, then the patch's
 *    `Data\INI\Default\Object.ini`, then every `Data\INI\Object\**`
 *    document, all in ARCHIVE INDEX ORDER (the order the patched game
 *    itself parses them);
 *  - command buttons: retail docs, then the patch's CommandButton
 *    documents (monolith placeholder + per-faction folder);
 *  - command sets: retail doc's blocks, then the patch's CommandSet
 *    documents' blocks, merged into one document (later blocks win
 *    per set name inside [TemplateDb.fromDocuments]);
 *  - the single-document roles (Weapon / Armor / Locomotor / GameData
 *    / SpecialPower / ObjectCreationList / Upgrade): the patch's
 *    top-level file REPLACES the retail document — but only when it
 *    actually defines blocks. A zero-byte placeholder shadows
 *    NOTHING: an empty patch document can never blank out a retail
 *    database. (In the shipped archive all seven role files carry
 *    content; the rule exists so a repacked/partial patch degrades
 *    to retail instead of to an empty game.)
 *
 * Everything the layer does NOT consume is counted and named in
 * [unconsumedEntries]: AIData.ini (our AI is the deterministic
 * slice-4/17 policy — it never read AIData, retail or patched),
 * Campaign/ChallengeMode data (campaign is out of scope), and the
 * presentation/UI INI family (FXList, Voice, Music, ControlBar…),
 * which [TemplateDb] never modeled. Those files still exist in the
 * archive for the real game; they are inert HERE, by declaration.
 *
 * Absence of the archive is a first-class state: every consumer takes
 * a nullable layer, and null reproduces today's retail behavior
 * bit-for-bit (the six standing digest gates run unpatched).
 */
class IniPatchLayer private constructor(
    /** Object documents in application order (patch Default object first). */
    val objectDocs: List<IniDocument>,
    val weaponDoc: IniDocument?,
    val armorDoc: IniDocument?,
    val locomotorDoc: IniDocument?,
    val gameDataDoc: IniDocument?,
    /** CommandSet documents in application order (merged over the retail doc by the loader). */
    val commandSetDocs: List<IniDocument>,
    val commandButtonDocs: List<IniDocument>,
    val specialPowerDoc: IniDocument?,
    val objectCreationListDoc: IniDocument?,
    val upgradeDoc: IniDocument?,
    /** Slice 28: the patch's Science.ini, same single-document rule as the other roles. */
    val scienceDoc: IniDocument? = null,
    /** Total .ini entries seen in the source archive. */
    val totalIniEntries: Int,
    /** Entries routed into one of the simulation roles above. */
    val consumedIniEntries: Int,
    /** Normalized paths routed into the simulation roles, in source order. */
    val consumedEntries: List<String>,
    /** Normalized .ini paths NOT routed anywhere (presentation/campaign/AI-script data). */
    val unconsumedEntries: List<String>
) {
    /** Object documents the layer contributes (for TemplateModels layering). */
    val patchObjectDocs: List<IniDocument> get() = objectDocs

    companion object {
        /** The only detection rule: the archive's base name, in either game folder. */
        const val ARCHIVE_BASENAME = "500_900_CommunityPatch_CoreINI.big"

        /** Build the layer from an opened patch archive (entries consumed in index order). */
        fun fromArchive(arc: BigSource): IniPatchLayer =
            fromEntries(
                arc.entries
                    .filter { it.name.endsWith(".ini", ignoreCase = true) }
                    .map { it.name to arc.extract(it) }
            )

        /**
         * Build the layer from (entry name, bytes) pairs in ARCHIVE
         * INDEX ORDER. Classification is by normalized path
         * (case-insensitive, '\' separators) — see the class doc.
         */
        fun fromEntries(entries: List<Pair<String, ByteArray>>): IniPatchLayer {
            val objectDocs = mutableListOf<IniDocument>()
            var defaultObjectDoc: IniDocument? = null
            val commandSetDocs = mutableListOf<IniDocument>()
            val commandButtonDocs = mutableListOf<IniDocument>()
            var weaponDoc: IniDocument? = null
            var armorDoc: IniDocument? = null
            var locomotorDoc: IniDocument? = null
            var gameDataDoc: IniDocument? = null
            var specialPowerDoc: IniDocument? = null
            var objectCreationListDoc: IniDocument? = null
            var upgradeDoc: IniDocument? = null
            var scienceDoc: IniDocument? = null
            val consumed = mutableListOf<String>()
            val unconsumed = mutableListOf<String>()

            fun single(doc: IniDocument): IniDocument? =
                if (doc.blocks.isEmpty()) null else doc

            for ((rawName, bytes) in entries) {
                val path = rawName.replace('/', '\\').lowercase()
                val doc by lazy { IniParser.parse(bytes) }
                when {
                    path == "data\\ini\\default\\object.ini" -> {
                        consumed += path
                        defaultObjectDoc = single(doc) ?: defaultObjectDoc
                    }
                    path.startsWith("data\\ini\\object\\") && path.endsWith(".ini") -> {
                        consumed += path
                        objectDocs += doc
                    }
                    path == "data\\ini\\commandbutton.ini" ||
                        (path.startsWith("data\\ini\\commandbutton\\") && path.endsWith(".ini")) -> {
                        consumed += path
                        commandButtonDocs += doc
                    }
                    path == "data\\ini\\commandset.ini" ||
                        (path.startsWith("data\\ini\\commandset\\") && path.endsWith(".ini")) -> {
                        consumed += path
                        commandSetDocs += doc
                    }
                    path == "data\\ini\\weapon.ini" -> { consumed += path; weaponDoc = single(doc) ?: weaponDoc }
                    path == "data\\ini\\armor.ini" -> { consumed += path; armorDoc = single(doc) ?: armorDoc }
                    path == "data\\ini\\locomotor.ini" -> { consumed += path; locomotorDoc = single(doc) ?: locomotorDoc }
                    path == "data\\ini\\gamedata.ini" -> { consumed += path; gameDataDoc = single(doc) ?: gameDataDoc }
                    path == "data\\ini\\specialpower.ini" -> { consumed += path; specialPowerDoc = single(doc) ?: specialPowerDoc }
                    path == "data\\ini\\objectcreationlist.ini" -> { consumed += path; objectCreationListDoc = single(doc) ?: objectCreationListDoc }
                    path == "data\\ini\\upgrade.ini" -> { consumed += path; upgradeDoc = single(doc) ?: upgradeDoc }
                    path == "data\\ini\\science.ini" -> { consumed += path; scienceDoc = single(doc) ?: scienceDoc }
                    else -> unconsumed += path
                }
            }
            return IniPatchLayer(
                objectDocs = listOfNotNull(defaultObjectDoc) + objectDocs,
                weaponDoc = weaponDoc,
                armorDoc = armorDoc,
                locomotorDoc = locomotorDoc,
                gameDataDoc = gameDataDoc,
                commandSetDocs = commandSetDocs,
                commandButtonDocs = commandButtonDocs,
                specialPowerDoc = specialPowerDoc,
                objectCreationListDoc = objectCreationListDoc,
                upgradeDoc = upgradeDoc,
                scienceDoc = scienceDoc,
                totalIniEntries = entries.size,
                consumedIniEntries = consumed.size,
                consumedEntries = consumed,
                unconsumedEntries = unconsumed
            )
        }

        /** Concatenate documents (blocks in order; globals merged, later values appended). */
        fun merged(docs: List<IniDocument>): IniDocument {
            val blocks = mutableListOf<zhe.ini.IniBlock>()
            val globals = LinkedHashMap<String, MutableList<String>>()
            for (d in docs) {
                blocks += d.blocks
                for ((k, v) in d.globals) globals.getOrPut(k) { mutableListOf() } += v
            }
            return IniDocument(blocks, globals.mapValues { it.value.toList() })
        }
    }
}
