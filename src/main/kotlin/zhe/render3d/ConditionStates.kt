package zhe.render3d

import zhe.ini.IniBlock
import zhe.ini.IniDocument
import zhe.ini.IniParser
import java.io.File

/**
 * Slice 27 (Track A) — condition-state model resolution.
 *
 * [TemplateModels] resolves a template's BASE model only (the
 * Default/NONE state), by design: "Later condition states (DAMAGED /
 * NIGHT / SNOW / ...) are state variants, not the base model, and are
 * never substituted for it." This class is the missing other half: the
 * per-template condition-state tables, so a caller can ask for the
 * model + animation a template wears under a named set of conditions
 * (FIRING_A, DAMAGED, REALLYDAMAGED, the construction set
 * AWAITING_CONSTRUCTION / PARTIALLY_CONSTRUCTED /
 * ACTIVELY_BEING_CONSTRUCTED, RUBBLE, ...).
 *
 * Census grounding (out/fx-census-slice27.md): state keys are SETS of
 * conditions — {DAMAGED} on 836 draws, {REALLYDAMAGED} 740, {RUBBLE}
 * 576, {NIGHT} 923, {SNOW} 833, combined sets like {DAMAGED, NIGHT}
 * and the construction triples — with Model on 18,970 states,
 * Animation on 12,668 and ParticleSysBone on 19,770.
 *
 * Resolution (retail semantics): an exact condition-set match wins;
 * otherwise the most specific state whose conditions are ALL
 * satisfied by the request (largest subset; file order breaks ties);
 * otherwise the default state (empty condition set). A state that
 * declares `Model = None` resolves with a null model — retail hides
 * the draw under those conditions, which is information, not absence.
 *
 * AliasConditionState: authored as a Draw-level line AFTER the state
 * it aliases (`AliasConditionState = RUBBLE` makes the preceding
 * state also serve for RUBBLE). The parser keeps Draw fields and
 * child blocks in separate lists, so the exact interleave is lost;
 * the pairing used here is exact for the corpus's dominant pattern
 * (one state + any number of aliases — e.g. the Tomahawk's
 * REALLYDAMAGED state aliased to RUBBLE) and pairs aliases to states
 * in order otherwise. This is an approximation, documented as such.
 */
/** One authored `IdleAnimation` line: an animation reference plus its optional frame sub-range. */
class IdleAnimationRef(
    /** `SkeletonName.AnimName` as authored. */
    val animationName: String,
    /** First frame of the authored sub-range (`IdleAnimation = X.Y 0 35`), or null for the whole clip. */
    val startFrame: Int?,
    /** Last frame of the authored sub-range, or null. */
    val endFrame: Int?
)

class ConditionStateRef(
    /** The condition set this state answers to; empty = the default state. */
    val conditions: Set<String>,
    /** The state's Model, or null when the state declares `Model = None` / no model. */
    val modelName: String?,
    /** The state's Animation (`ModelName.AnimName` form as authored), or null. */
    val animationName: String?,
    /** LOOP / ONCE / ... as authored, or null. */
    val animationMode: String?,
    /**
     * Slice 28: the state's IdleAnimation lines (the infantry idle
     * cycles live here, NOT in Animation — the Ranger's default
     * state declares three). Empty for states that declare none.
     */
    val idleAnimations: List<IdleAnimationRef> = emptyList(),
    /** (bone, particle system) pairs from the state's ParticleSysBone lines. */
    val particleSysBones: List<Pair<String, String>>,
    val showSubObjects: List<String>,
    val hideSubObjects: List<String>,
    /** Resolution path, e.g. "Object/Draw/ConditionState(DAMAGED)" or ".../Alias(RUBBLE)". */
    val via: String
)

class TemplateConditionStates private constructor(
    private val ownStates: Map<String, List<ConditionStateRef>>,
    private val reskinBase: Map<String, String>
) {
    /** Templates that declare at least one condition state (own draws only). */
    val templateCount: Int get() = ownStates.size

    /** Total states recorded, aliases included. */
    val stateCount: Int get() = ownStates.values.sumOf { it.size }

    /** Every state of [templateName], following reskin inheritance; empty when none are declared. */
    fun statesOf(templateName: String): List<ConditionStateRef> {
        var current = templateName.lowercase()
        val seen = HashSet<String>()
        while (seen.add(current)) {
            ownStates[current]?.let { return it }
            current = reskinBase[current] ?: return emptyList()
        }
        return emptyList()
    }

    /** The distinct condition sets [templateName] declares (empty set = its default state). */
    fun conditionSetsOf(templateName: String): Set<Set<String>> =
        statesOf(templateName).map { it.conditions }.toSet()

    /** Census helper: how many templates declare a state whose conditions include [condition]. */
    fun countTemplatesWith(condition: String): Int {
        val c = condition.uppercase()
        return ownStates.values.count { list -> list.any { c in it.conditions } }
    }

    /**
     * The state [templateName] wears under [conditions] (condition
     * names are case-insensitive; authored sets are uppercase). Exact
     * match, else best satisfied subset, else the default state; null
     * when the template declares no states at all.
     */
    fun stateFor(templateName: String, conditions: Set<String>): ConditionStateRef? {
        val states = statesOf(templateName)
        if (states.isEmpty()) return null
        val want = conditions.map { it.uppercase() }.toSet()
        states.firstOrNull { it.conditions == want }?.let { return it }
        var best: ConditionStateRef? = null
        for (s in states) {
            if (s.conditions.isEmpty()) continue
            if (want.containsAll(s.conditions) && (best == null || s.conditions.size > best.conditions.size)) {
                best = s
            }
        }
        if (best != null) return best
        return states.firstOrNull { it.conditions.isEmpty() }
    }

    companion object {
        private val WS = Regex("\\s+")

        private fun splitWs(raw: String): List<String> =
            raw.trim().split(WS).filter { it.isNotEmpty() }

        private fun stateRef(conditions: Set<String>, block: IniBlock, via: String): ConditionStateRef {
            val model = block.field("Model")?.trim()?.takeIf { it.isNotEmpty() && !it.equals("None", ignoreCase = true) }
            val bones = block.fieldAll("ParticleSysBone").mapNotNull { raw ->
                val parts = splitWs(raw)
                if (parts.size >= 2) parts[0] to parts[1] else null
            }
            val idles = block.fieldAll("IdleAnimation").mapNotNull { raw ->
                val parts = splitWs(raw)
                if (parts.isEmpty()) {
                    null
                } else {
                    IdleAnimationRef(
                        animationName = parts[0],
                        startFrame = parts.getOrNull(1)?.toIntOrNull(),
                        endFrame = parts.getOrNull(2)?.toIntOrNull()
                    )
                }
            }
            return ConditionStateRef(
                conditions = conditions,
                modelName = model,
                animationName = block.field("Animation")?.trim()?.takeIf { it.isNotEmpty() },
                animationMode = block.field("AnimationMode")?.trim()?.takeIf { it.isNotEmpty() },
                idleAnimations = idles,
                particleSysBones = bones,
                showSubObjects = block.fieldAll("ShowSubObject").flatMap { splitWs(it) },
                hideSubObjects = block.fieldAll("HideSubObject").flatMap { splitWs(it) },
                via = via
            )
        }

        /** All states declared by ONE Draw module, aliases registered. */
        private fun drawStates(d: IniBlock, source: String): List<ConditionStateRef> {
            val out = ArrayList<ConditionStateRef>()
            val named = ArrayList<ConditionStateRef>()
            d.child("DefaultConditionState")?.let {
                out += stateRef(emptySet(), it, "$source/DefaultConditionState")
            }
            for (c in d.children("ConditionState")) {
                val conds = splitWs(c.name ?: "").map { it.uppercase() }.toSet()
                val ref = stateRef(conds, c, "$source/ConditionState(${conds.joinToString(" ")})")
                out += ref
                named += ref
            }
            // AliasConditionState lines alias the state they follow;
            // see the class doc for the pairing rule and its limits.
            val aliases = d.fieldAll("AliasConditionState")
            if (named.isNotEmpty()) {
                for ((i, raw) in aliases.withIndex()) {
                    val conds = splitWs(raw).map { it.uppercase() }.toSet()
                    if (conds.isEmpty()) continue
                    val target = if (named.size == 1) named[0] else named[minOf(i, named.lastIndex)]
                    out += ConditionStateRef(
                        conditions = conds,
                        modelName = target.modelName,
                        animationName = target.animationName,
                        animationMode = target.animationMode,
                        idleAnimations = target.idleAnimations,
                        particleSysBones = target.particleSysBones,
                        showSubObjects = target.showSubObjects,
                        hideSubObjects = target.hideSubObjects,
                        via = "$source/Alias(${conds.joinToString(" ")})"
                    )
                }
            }
            return out
        }

        private fun blockStates(b: IniBlock, source: String): List<ConditionStateRef> {
            val out = ArrayList<ConditionStateRef>()
            for (d in b.children("Draw")) out += drawStates(d, "$source/Draw")
            return out
        }

        /** Build from Object documents in TemplateModels' layering order (Default first, Object family, patch last). */
        fun fromDocuments(objectDocs: List<IniDocument>): TemplateConditionStates {
            val own = HashMap<String, List<ConditionStateRef>>()
            val reskinBase = HashMap<String, String>()
            for (doc in objectDocs) {
                for (b in doc.blocks("Object")) {
                    val n = b.name ?: continue
                    val key = splitWs(n).firstOrNull()?.lowercase() ?: continue
                    val states = blockStates(b, "Object")
                    if (states.isNotEmpty()) own[key] = states
                }
            }
            for (doc in objectDocs) {
                for (b in doc.blocks("ObjectReskin")) {
                    val raw = b.name ?: continue
                    val parts = splitWs(raw)
                    if (parts.isEmpty()) continue
                    val key = parts[0].lowercase()
                    if (parts.size >= 2) reskinBase[key] = parts[1].lowercase()
                    val states = blockStates(b, "ObjectReskin-own")
                    if (states.isNotEmpty()) own.putIfAbsent(key, states)
                }
            }
            return TemplateConditionStates(own, reskinBase)
        }

        /** Load from an extracted-INI directory, mirroring [TemplateModels.load]'s file selection. */
        fun load(extractDir: File): TemplateConditionStates {
            val files = extractDir.listFiles { f -> f.isFile && f.name.endsWith(".ini", ignoreCase = true) }
                ?.sortedBy { it.name } ?: emptyList()
            val docs = ArrayList<IniDocument>()
            files.firstOrNull { it.name.equals("Data_INI_Default_Object.ini", ignoreCase = true) }
                ?.let { f -> try { docs += IniParser.parse(f.readBytes()) } catch (e: Exception) { } }
            files.filter { it.name.startsWith("Data_INI_Object", ignoreCase = true) }
                .forEach { f -> try { docs += IniParser.parse(f.readBytes()) } catch (e: Exception) { } }
            return fromDocuments(docs)
        }
    }
}
