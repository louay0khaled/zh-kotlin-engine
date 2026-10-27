package zhe.gui

import zhe.ini.IniDocument
import zhe.ini.IniParser
import zhe.sim.ObjectTemplate
import zhe.sim.TemplateDb
import java.io.File

/**
 * Parity slice (Track B): the command-button system — the data half
 * of the original control bar. The chain the retail game walks when
 * you select something:
 *
 *   Object.`CommandSet = <set>` field
 *     → CommandSet block: numbered slots (`1 = Command_…`,
 *       possibly SPARSE — the generic unit sets put AttackMove /
 *       Guard / Stop on slots 11 / 13 / 14)
 *     → CommandButton block: `Command =` (UNIT_BUILD,
 *       DOZER_CONSTRUCT, PLAYER_UPGRADE, SPECIAL_POWER, STOP,
 *       SET_RALLY_POINT, SELL, GUARD, …), the target field for the
 *       command kind (`Object =` / `Upgrade =` / `SpecialPower =` /
 *       `Science =`), `TextLabel =` / `DescriptLabel =` string-table
 *       keys (CONTROLBAR:*), `ButtonImage =` MappedImage name,
 *       `ButtonBorderType =` (BUILD / ACTION / UPGRADE / SYSTEM —
 *       the colored frame the scheme paints), `Options =` flags
 *       (NEED_TARGET_POS, OK_FOR_MULTI_SELECT, …), cursor names.
 *
 * This is deliberately the FULL button definition, not the filtered
 * product/structure view [zhe.sim.ProductionGraph] and
 * [zhe.sim.ConstructionGraph] already extract for the kernel: the
 * bar shows every slot of the set (system buttons included), in
 * slot order, gaps preserved as missing slot numbers.
 *
 * Census (retail ZH corpus, measured by ControlBarProbe): 820
 * CommandButton blocks (UNIT_BUILD 259, DOZER_CONSTRUCT 192,
 * SPECIAL_POWER 83, PURCHASE_SCIENCE 82, PLAYER_UPGRADE 58, …) and
 * 472 CommandSet blocks; slots run 1..14 for all but SEVEN sets
 * (the generals-science rank sets and the stealth GLA arms
 * dealer), which use a slot 15 the .wnd bar does not draw — a
 * resolved page keeps that button with its slot number, and
 * [ControlBarModel.slotRect] returns null for it.
 */

/** One CommandButton block, typed over its raw fields (nothing the file carries is dropped). */
class CommandButtonDef internal constructor(
    val name: String,
    /** Every raw field (lowercased keys, all values), as parsed. */
    val fields: Map<String, List<String>>
) {
    private fun field(key: String): String? = fields[key]?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    /** The command kind (`Command = UNIT_BUILD`); "" when the block omits it (7 retail blocks do). */
    val command: String get() = field("command") ?: ""

    /** Target object template for UNIT_BUILD / DOZER_CONSTRUCT / FIRE_WEAPON-style buttons. */
    val objectName: String? get() = field("object")

    /** Target upgrade for PLAYER_UPGRADE / OBJECT_UPGRADE / CANCEL_UPGRADE buttons. */
    val upgradeName: String? get() = field("upgrade")

    /** Target special power for SPECIAL_POWER buttons. */
    val specialPowerName: String? get() = field("specialpower")

    /** Target science for PURCHASE_SCIENCE buttons. */
    val scienceName: String? get() = field("science")

    /** String-table key of the button's short label (CONTROLBAR:*), or null. */
    val textLabelKey: String? get() = field("textlabel")

    /** String-table key of the tooltip / description text (CONTROLBAR:*), or null. */
    val descriptLabelKey: String? get() = field("descriptlabel")

    /** MappedImage name of the button's cameo/icon, or null. */
    val buttonImage: String? get() = field("buttonimage")

    /** BUILD / ACTION / UPGRADE / SYSTEM — which scheme border color frames this button. */
    val buttonBorderType: String? get() = field("buttonbordertype")

    /** The `Options =` flags, split on whitespace (NEED_TARGET_POS, OK_FOR_MULTI_SELECT, …). */
    val options: Set<String> = run {
        val raw = field("options") ?: return@run emptySet()
        raw.split(Regex("\\s+")).map { it.uppercase() }.filter { it.isNotEmpty() }.toSet()
    }

    /** True when the button needs a ground/object target click after being pressed. */
    val needsTargetPos: Boolean get() = "NEED_TARGET_POS" in options

    /** Cursor shown while targeting (e.g. "SetRallyPoint", "AttackMove"), or null. */
    val cursorName: String? get() = field("cursorname")

    /** Cursor shown when the target is invalid, or null. */
    val invalidCursorName: String? get() = field("invalidcursorname")

    /** Radius-cursor kind for area powers (GUARD_AREA, SPYDRONE, …), or null. */
    val radiusCursorType: String? get() = field("radiuscursortype")
}

/** One CommandSet block: its name and (slot, button name) pairs in slot order. */
class CommandSetDef internal constructor(
    val name: String,
    /** (slot number 1..14, button name) pairs, ascending; sparse slots stay sparse. */
    val slots: List<Pair<Int, String>>
) {
    val maxSlot: Int get() = slots.maxOfOrNull { it.first } ?: 0
}

/** The layered CommandButton + CommandSet corpus. */
class CommandButtonDb private constructor(
    private val buttonsByName: Map<String, CommandButtonDef>,
    private val setsByName: Map<String, CommandSetDef>
) {
    val buttonCount: Int get() = buttonsByName.size
    val setCount: Int get() = setsByName.size

    fun button(name: String): CommandButtonDef? = buttonsByName[name.lowercase()]

    fun commandSet(name: String): CommandSetDef? = setsByName[name.lowercase()]

    fun allSets(): List<CommandSetDef> = setsByName.values.toList()

    companion object {
        /**
         * Build from parsed documents in layer order (Default file
         * first, main file over it, patch documents last — the same
         * order [TemplateDb] applies): a later document's
         * same-named button or set replaces the earlier one.
         */
        fun fromDocuments(
            buttonDocs: List<IniDocument>,
            setDocs: List<IniDocument>
        ): CommandButtonDb {
            val buttons = LinkedHashMap<String, CommandButtonDef>()
            for (doc in buttonDocs) {
                for (b in doc.blocks("CommandButton")) {
                    val n = b.name ?: continue
                    buttons[n.lowercase()] = CommandButtonDef(n, b.fields)
                }
            }
            val sets = LinkedHashMap<String, CommandSetDef>()
            for (doc in setDocs) {
                for (b in doc.blocks("CommandSet")) {
                    val n = b.name ?: continue
                    val slots = b.fields.entries
                        .mapNotNull { (k, v) ->
                            k.toIntOrNull()?.let { slot ->
                                slot to (v.firstOrNull()?.trim() ?: "")
                            }
                        }
                        .filter { it.second.isNotEmpty() }
                        .sortedBy { it.first }
                    sets[n.lowercase()] = CommandSetDef(n, slots)
                }
            }
            return CommandButtonDb(buttons, sets)
        }

        /**
         * Load from an extracted-INI directory (the `out/extract`
         * layout), picking the same files [TemplateDb.load] picks:
         * Default CommandButton first, then the main file; the
         * single CommandSet file.
         */
        fun load(extractDir: File): CommandButtonDb {
            val files = extractDir.listFiles { f -> f.isFile }?.sortedBy { it.name } ?: emptyList()
            fun pick(name: String): IniDocument? =
                files.firstOrNull { it.name.equals(name, ignoreCase = true) }
                    ?.let { IniParser.parse(it.readBytes()) }
            val buttonDocs = listOfNotNull(
                pick("Data_INI_Default_CommandButton.ini"),
                pick("Data_INI_CommandButton.ini")
            )
            val setDocs = listOfNotNull(pick("Data_INI_CommandSet.ini"))
            return fromDocuments(buttonDocs, setDocs)
        }
    }
}

/** One bar slot, fully resolved: definition + display label + description + icon resolution. */
data class ResolvedCommandButton(
    /** Bar slot number (1..14) — the ButtonCommandNN this lands on. */
    val slot: Int,
    val def: CommandButtonDef,
    /** Display label: string-table value for [CommandButtonDef.textLabelKey], key-tail fallback. */
    val label: String,
    /** Tooltip text, resolved like [label] from the DescriptLabel key ("" when none). */
    val descript: String,
    /** Icon resolution through the game's MappedImage chain; null when no resolver was supplied. */
    val image: GuiImageResolution?
)

/** One object's resolved command bar: the set it came from and its buttons in slot order. */
data class CommandBarPage(
    /** Template whose selection produced this page (null when resolved by set name). */
    val templateName: String?,
    /** The command set the page was resolved from (data case). */
    val setName: String,
    val buttons: List<ResolvedCommandButton>,
    /** Slot button names with no CommandButton definition in the corpus (data errors, kept visible). */
    val missingButtons: List<String>,
    /** Highest slot used; 15 for the seven science/stealth sets that overflow the drawn bar. */
    val maxSlot: Int
) {
    fun buttonAt(slot: Int): ResolvedCommandButton? = buttons.firstOrNull { it.slot == slot }
}

/**
 * Resolves command bars against a loaded [TemplateDb]: a template's
 * `CommandSet` field names its base set; [resolveEffective] follows
 * the CommandSetUpgrade swaps for a given researched state (the
 * [zhe.sim.ResearchGraph] the kernel already computed — e.g. a
 * drone-equipped Crusader's bar). Labels resolve through the game's
 * string table with the key-tail fallback; icons through the
 * MappedImage chain. Either may be null (labels fall back, icons
 * stay unresolved) — nothing is invented either way.
 */
class CommandSetResolver(
    val db: TemplateDb,
    val buttons: CommandButtonDb,
    val strings: GuiStringTable? = null,
    val images: GuiImageResolver? = null
) {
    /** The base command set name of a template (data case), or null when it has none. */
    fun setNameFor(templateName: String): String? =
        db.objectTemplate(templateName)?.commandSetName

    /** Resolve a template's BASE command bar (no upgrade swaps applied). */
    fun resolveTemplate(templateName: String): CommandBarPage? {
        val template = db.objectTemplate(templateName) ?: return null
        val setName = template.commandSetName ?: return null
        return resolveSet(setName, template.name)
    }

    /**
     * Resolve a template's EFFECTIVE command bar: the base set with
     * CommandSetUpgrade swaps applied for the researched state
     * ([entityUpgrades] = the entity's own OBJECT-scope upgrades,
     * [playerUpgrades] = its owner's PLAYER-scope upgrades; names
     * are matched case-insensitively).
     */
    fun resolveEffective(
        templateName: String,
        entityUpgrades: Set<String> = emptySet(),
        playerUpgrades: Set<String> = emptySet()
    ): CommandBarPage? {
        val template = db.objectTemplate(templateName) ?: return null
        val setName = db.research.effectiveSetName(
            template.name,
            entityUpgrades.map { it.lowercase() }.toSet(),
            playerUpgrades.map { it.lowercase() }.toSet()
        ) ?: template.commandSetName ?: return null
        return resolveSet(setName, template.name)
    }

    /** Resolve one named set (data case preserved on the page). */
    fun resolveSet(setName: String, templateName: String? = null): CommandBarPage? {
        val set = buttons.commandSet(setName) ?: return null
        val resolved = ArrayList<ResolvedCommandButton>()
        val missing = ArrayList<String>()
        for ((slot, buttonName) in set.slots) {
            val def = buttons.button(buttonName)
            if (def == null) {
                missing += buttonName
                continue
            }
            resolved += ResolvedCommandButton(
                slot = slot,
                def = def,
                label = GuiLabels.resolve(def.textLabelKey, strings),
                descript = GuiLabels.resolve(def.descriptLabelKey, strings),
                image = def.buttonImage?.let { images?.resolve(it) }
            )
        }
        return CommandBarPage(
            templateName = templateName,
            setName = set.name,
            buttons = resolved,
            missingButtons = missing,
            maxSlot = set.maxSlot
        )
    }

    /** Convenience for the kernel's own views: the template behind a resolved button, if any. */
    fun targetTemplate(button: ResolvedCommandButton): ObjectTemplate? =
        button.def.objectName?.let { db.objectTemplate(it) }
}
