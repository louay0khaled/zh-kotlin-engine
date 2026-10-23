package zhe.sim

import zhe.ini.IniDocument
import zhe.ini.IniParser
import java.io.File

/**
 * Stage-3 template layer: typed simulation stats resolved from the real INI
 * data through the same reference chains the retail engine uses:
 *
 *   Object --WeaponSet(Conditions=None)--> Weapon template (Weapon.ini)
 *   Object --ArmorSet(Conditions=None)---> Armor template  (Armor.ini)
 *   Object --Locomotor = SET_NORMAL------> Locomotor template (Locomotor.ini)
 *   Object --Body module-----------------> MaxHealth / InitialHealth
 *   GameData ----------------------------> DefaultStartingCash
 *
 * All quantities are integers so the simulation is bit-deterministic:
 *  - distances / health / damage are in MILLI-units (1 world unit = 1000)
 *  - armor multipliers are in TEN-THOUSANDTHS (100% = 10000, 25% = 2500)
 *  - times are in logic ticks (see [TICKS_PER_SECOND])
 *
 * Duration conversion follows the retail parser proven by REA
 * (rea-reference.md: INI::parseDurationUnsignedInt, milliseconds -> frames
 * at x0.03, ceiling): ticks = ceil(ms * 3 / 100). BuildTime is stored in the
 * INI in seconds, so it goes through milliseconds first.
 */
/**
 * The retail logic frame rate — the BASE rate. Every tick-denominated
 * template value in this file (BuildTime, DelayBetweenShots, dwell
 * delays, ...) is expressed in ticks at this rate. A [Simulation]
 * running at another rate (see its `ticksPerSecond` parameter,
 * slice 10) converts each duration with [rescaleTicks] at the point
 * it consumes it, so template data itself never changes with rate.
 */
const val TICKS_PER_SECOND = 30

/** Milliseconds -> logic ticks, retail-style (x0.03, ceiling). */
fun msecToTicks(msec: Long): Int = ((msec * 3 + 99) / 100).toInt()

/**
 * Convert a duration expressed in base ticks ([TICKS_PER_SECOND])
 * into ticks at [ticksPerSecond]:
 * ceil(baseTicks * ticksPerSecond / 30) — the same ceiling
 * philosophy as the retail millisecond conversion above. The rule
 * is the identity at the base rate for every input (so a 30-tick
 * sim is bit-identical to the pre-slice-10 kernel) and an exact
 * doubling at 60. Durations are non-negative by construction
 * (every parsed INI duration is >= 0).
 */
fun rescaleTicks(baseTicks: Int, ticksPerSecond: Int): Int {
    require(ticksPerSecond > 0) { "ticksPerSecond must be positive, got $ticksPerSecond" }
    return ((baseTicks.toLong() * ticksPerSecond + (TICKS_PER_SECOND - 1)) / TICKS_PER_SECOND).toInt()
}

/**
 * Parse an INI real ("60.0", "12.5", "480", "-15") into milli-units exactly,
 * by decimal string arithmetic — no floating point anywhere in the sim.
 * A trailing non-numeric tail (e.g. a stray unit) is ignored.
 */
fun parseMilli(text: String): Long {
    val s = text.trim()
    var i = 0
    var neg = false
    if (i < s.length && (s[i] == '-' || s[i] == '+')) { neg = s[i] == '-'; i++ }
    var whole = 0L
    while (i < s.length && s[i].isDigit()) { whole = whole * 10 + (s[i] - '0'); i++ }
    var frac = 0L
    var fracDigits = 0
    if (i < s.length && s[i] == '.') {
        i++
        while (i < s.length && s[i].isDigit() && fracDigits < 4) {
            frac = frac * 10 + (s[i] - '0'); fracDigits++; i++
        }
    }
    var fracMilli = frac
    when (fracDigits) {
        0 -> fracMilli = 0
        1 -> fracMilli = frac * 100
        2 -> fracMilli = frac * 10
        3 -> fracMilli = frac
        4 -> fracMilli = (frac + 5) / 10 // round the 4th decimal into milli
    }
    val v = whole * 1000 + fracMilli
    return if (neg) -v else v
}

/** Parse an INI percent token ("25%") into ten-thousandths (2500). */
fun parsePercentTenThousandths(text: String): Int {
    val num = text.trim().removeSuffix("%").trim()
    // percent * 100 = ten-thousandths; parseMilli gives percent * 1000.
    return (parseMilli(num) / 10).toInt()
}

/** One resolved Weapon template (Weapon.ini). Only the primary-fire stats the kernel uses. */
data class WeaponStats(
    val name: String,
    /** PrimaryDamage, milli-units. */
    val damageMilli: Long,
    /** PrimaryDamageRadius, milli-units (0 = only the intended victim). */
    val damageRadiusMilli: Long,
    /** AttackRange, milli-units. */
    val attackRangeMilli: Long,
    /** MinimumAttackRange, milli-units. */
    val minRangeMilli: Long,
    val damageType: String,
    /** DelayBetweenShots converted from milliseconds to base ticks (at least 1); a [Simulation] rescales it to its own rate when consumed. */
    val delayTicks: Int,
    /** WeaponSpeed, milli-units per second (projectile travel). */
    val weaponSpeedMilliPerSec: Long,
    /** ClipSize (0 = infinite). */
    val clipSize: Int,
    /** ClipReloadTime converted to base ticks; rescaled by a [Simulation] when consumed. */
    val clipReloadTicks: Int,
    /** The weapon's ProjectileObject template name, if the speed was resolved through it (see below). */
    val projectileObjectName: String? = null
)

/** One resolved Armor template (Armor.ini): per-DamageType multipliers in ten-thousandths. */
data class ArmorStats(
    val name: String,
    val byType: Map<String, Int>,
    /** The DEFAULT entry if the template declares one, else 10000 (100%). */
    val defaultMult: Int
) {
    fun multiplierFor(damageType: String): Int =
        byType[damageType.uppercase()] ?: defaultMult

    companion object {
        /** Unarmored fallback: everything at 100%. */
        val NONE = ArmorStats("<none>", emptyMap(), 10_000)
    }
}

/**
 * Supply-hauling parameters from a harvester-AI module (all fields real
 * INI data): how many boxes a hauler carries per trip and how long
 * loading/unloading takes, in ticks. Three retail module classes share
 * this exact field schema and semantics — `SupplyTruckAIUpdate`
 * (China's supply truck), `ChinookAIUpdate` (America's Chinook,
 * MaxBoxes 8) and `WorkerAIUpdate` (GLA's infantry Worker, MaxBoxes 1) —
 * so the template layer accepts all three (see [SUPPLY_AI_MODULES]).
 */
data class SupplySpec(
    val maxBoxes: Int,
    /** SupplyCenterActionDelay, in base ticks (one transaction at the center); rescaled by a [Simulation] when consumed. */
    val centerDelayTicks: Int,
    /** SupplyWarehouseActionDelay, in base ticks per box (many small transactions at the source); rescaled by a [Simulation] when consumed. */
    val warehouseDelayTicksPerBox: Int
)

/** One resolved Object template with its weapon/armor chains already followed. */
data class ObjectTemplate(
    val name: String,
    val side: String?,
    val buildCost: Int,
    /** BuildTime converted from seconds to base ticks; rescaled by a [Simulation] when consumed. */
    val buildTimeTicks: Int,
    /** Body module MaxHealth, milli-units; null when the object has no Body/MaxHealth. */
    val maxHealthMilli: Long?,
    val kindOf: Set<String>,
    val weaponName: String?,
    val weapon: WeaponStats?,
    val armorName: String?,
    val armor: ArmorStats,
    val locomotorName: String?,
    /** Locomotor Speed, milli-units per second; 0 for immobile objects. */
    val speedMilliPerSec: Long,
    /** VisionRange, milli-units; falls back to the weapon's attack range when absent. */
    val visionRangeMilli: Long,
    /** GeometryMajorRadius, milli-units; null when the object declares no geometry. */
    val geometryMajorRadiusMilli: Long?,
    /** Non-null when the template is a supply hauler (a harvester-AI module is present). */
    val supplySpec: SupplySpec? = null,
    /** The object's base `CommandSet = <name>` field, if any (production graph input). */
    val commandSetName: String? = null
) {
    val isStructure: Boolean get() = "STRUCTURE" in kindOf
}

/** Harvester-AI module classes whose fields define a [SupplySpec] (shared retail schema). */
val SUPPLY_AI_MODULES: Set<String> = setOf("SupplyTruckAIUpdate", "ChinookAIUpdate", "WorkerAIUpdate")

/**
 * The producer→product graph, resolved from the real INI data through
 * the retail chain:
 *
 *   Object.`CommandSet` field → CommandSet block (numbered slots, in
 *   slot order) → CommandButton block → its `Object` field, keeping
 *   only buttons whose `Command` is `UNIT_BUILD`.
 *
 * (The `ProductionUpdate` modules on factory objects carry only
 * door-animation timings — no product lists — so the CommandSet chain
 * is the data source for who builds what; `CommandSetUpgrade` module
 * swaps are NOT followed: the base command set is used, labeled here.)
 * Products that do not resolve to a known Object template are dropped,
 * and duplicates within one factory keep their first slot position.
 */
class ProductionGraph(
    /** Factory template name (original case) → product template names in CommandSet slot order. */
    val productsByFactory: Map<String, List<String>>,
    /** Product template name (original case) → factory template names that can build it. */
    val factoriesByProduct: Map<String, List<String>>
) {
    /** Products of a factory template (case-insensitive), slot order; empty when not a producer. */
    fun productsOf(factoryTemplateName: String): List<String> =
        productsByFactory.entries
            .firstOrNull { it.key.equals(factoryTemplateName, ignoreCase = true) }?.value
            ?: emptyList()

    /** The graph resolved against a loaded DB: factory template name (lowercase) → product templates. */
    fun resolve(db: TemplateDb): Map<String, List<ObjectTemplate>> {
        val out = LinkedHashMap<String, List<ObjectTemplate>>()
        for ((factory, products) in productsByFactory) {
            val resolved = products.mapNotNull { db.objectTemplate(it) }
            if (resolved.isNotEmpty()) out[factory.lowercase()] = resolved
        }
        return out
    }

    companion object {
        val EMPTY = ProductionGraph(emptyMap(), emptyMap())
    }
}

/**
 * The template database: every Object/Weapon/Armor/Locomotor template of the
 * extract set, keyed case-insensitively by template name.
 */
class TemplateDb private constructor(
    val objects: Map<String, ObjectTemplate>,
    val weapons: Map<String, WeaponStats>,
    val armors: Map<String, ArmorStats>,
    val locomotors: Map<String, Long>,
    /** GameData.ini `DefaultStartingCash`. */
    val defaultStartingCash: Int,
    /** GameData.ini `ValuePerSupplyBox`: cash granted per delivered supply box. */
    val valuePerSupplyBox: Int,
    /** Provenance notes for the loader's decisions (definition order, overrides). */
    val notes: List<String>,
    /** Producer→product graph (CommandSet → UNIT_BUILD CommandButton chain); empty when no CommandSet data was loaded. */
    val productions: ProductionGraph = ProductionGraph.EMPTY
) {
    fun objectTemplate(name: String): ObjectTemplate? = objects[name.lowercase()]

    companion object {
        /**
         * Load from already-parsed documents. [objectDocs] are applied in
         * order; a later document's block replaces an earlier same-named one
         * (the retail "last definition wins" rule — in the extract set the
         * Object file family has no duplicate names, verified by census).
         */
        fun fromDocuments(
            objectDocs: List<IniDocument>,
            weaponDoc: IniDocument?,
            armorDoc: IniDocument?,
            locomotorDoc: IniDocument?,
            gameDataDoc: IniDocument?,
            commandSetDoc: IniDocument? = null,
            commandButtonDocs: List<IniDocument> = emptyList()
        ): TemplateDb {
            val notes = mutableListOf<String>()

            // ---- Armor.ini: `Armor = TYPE NN%` lines inside Armor blocks ----
            val armors = LinkedHashMap<String, ArmorStats>()
            armorDoc?.blocks("Armor")?.forEach { b ->
                val name = b.name ?: return@forEach
                val byType = LinkedHashMap<String, Int>()
                var defaultMult = 10_000
                for (v in b.fieldAll("armor")) {
                    val tok = v.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                    if (tok.size < 2) continue
                    val mult = parsePercentTenThousandths(tok[1])
                    if (tok[0].equals("DEFAULT", ignoreCase = true)) defaultMult = mult
                    else byType[tok[0].uppercase()] = mult
                }
                armors[name.lowercase()] = ArmorStats(name, byType, defaultMult)
            }

            // ---- Locomotor.ini: template name -> Speed (milli-units/sec) ----
            val locomotors = LinkedHashMap<String, Long>()
            locomotorDoc?.blocks("Locomotor")?.forEach { b ->
                val name = b.name ?: return@forEach
                locomotors[name.lowercase()] =
                    b.field("speed")?.let { parseMilli(it) } ?: 0L
            }

            // Pre-pass: Object name -> its SET_NORMAL locomotor name, for
            // projectile-speed resolution below (needs only the raw chain,
            // not the resolved ObjectTemplates).
            val objectLocomotors = LinkedHashMap<String, String>()
            for (doc in objectDocs) {
                for (b in doc.blocks("Object")) {
                    val name = b.name ?: continue
                    for (v in b.fieldAll("locomotor")) {
                        val tok = v.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                        if (tok.size >= 2 && tok[0].equals("SET_NORMAL", ignoreCase = true)) {
                            objectLocomotors.putIfAbsent(name.lowercase(), tok[1])
                        }
                    }
                }
            }

            // ---- Weapon.ini ----
            val weapons = LinkedHashMap<String, WeaponStats>()
            var projectileSpeedResolutions = 0
            weaponDoc?.blocks("Weapon")?.forEach { b ->
                val name = b.name ?: return@forEach
                val delayMs = b.field("delaybetweenshots")?.let { parseLeadingLong(it) } ?: 0L
                val clipMs = b.field("clipreloadtime")?.let { parseLeadingLong(it) } ?: 0L
                val rawSpeed = b.field("weaponspeed")?.let { parseMilli(it) } ?: 0L
                // Retail convention (proven in the data, e.g.
                // PatriotMissileWeapon: "WeaponSpeed = 1 ; locomotor
                // specifies speed."): a trivial WeaponSpeed means the
                // projectile is a real Object (ProjectileObject) whose own
                // Locomotor sets the speed. Resolve that chain instead of
                // letting the missile crawl at 1 unit/sec.
                var speed = rawSpeed
                var projectileObjectName: String? = null
                if (rawSpeed <= 1000L) {
                    val projObj = b.field("projectileobject")?.trim()
                        ?.takeIf { it.isNotEmpty() && !it.equals("None", ignoreCase = true) }
                    val locoSpeed = projObj
                        ?.let { objectLocomotors[it.lowercase()] }
                        ?.let { locomotors[it.lowercase()] }
                    if (locoSpeed != null && locoSpeed > 0) {
                        speed = locoSpeed
                        projectileObjectName = projObj
                        projectileSpeedResolutions++
                    }
                }
                weapons[name.lowercase()] = WeaponStats(
                    name = name,
                    damageMilli = b.field("primarydamage")?.let { parseMilli(it) } ?: 0L,
                    damageRadiusMilli = b.field("primarydamageradius")?.let { parseMilli(it) } ?: 0L,
                    attackRangeMilli = b.field("attackrange")?.let { parseMilli(it) } ?: 0L,
                    minRangeMilli = b.field("minimumattackrange")?.let { parseMilli(it) } ?: 0L,
                    damageType = b.field("damagetype")?.trim()?.uppercase() ?: "DEFAULT",
                    delayTicks = maxOf(1, msecToTicks(delayMs)),
                    weaponSpeedMilliPerSec = speed,
                    clipSize = b.field("clipsize")?.let { parseLeadingLong(it).toInt() } ?: 0,
                    clipReloadTicks = msecToTicks(clipMs),
                    projectileObjectName = projectileObjectName
                )
            }
            if (projectileSpeedResolutions > 0) {
                notes += "weapon projectile speeds resolved via ProjectileObject locomotor: $projectileSpeedResolutions"
            }

            // ---- Object files ----
            val objects = LinkedHashMap<String, ObjectTemplate>()
            var objectBlocks = 0
            for (doc in objectDocs) {
                for (b in doc.blocks("Object")) {
                    val name = b.name ?: continue
                    objectBlocks++

                    // Body module: MaxHealth / InitialHealth.
                    val body = b.children("Body").firstOrNull()
                    val maxHealth = body?.field("maxhealth")?.let { parseMilli(it) }

                    // WeaponSet with Conditions = None (the base set): PRIMARY slot.
                    var weaponName: String? = null
                    for (ws in b.children("WeaponSet")) {
                        val cond = ws.field("conditions")?.trim()
                        if (cond != null && !cond.equals("None", ignoreCase = true)) continue
                        for (v in ws.fieldAll("weapon")) {
                            val tok = v.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                            if (tok.size >= 2 && tok[0].equals("PRIMARY", ignoreCase = true) &&
                                !tok[1].equals("None", ignoreCase = true)
                            ) { weaponName = tok[1]; break }
                        }
                        if (weaponName != null) break
                    }

                    // ArmorSet with Conditions = None: `Armor = <template>`.
                    var armorName: String? = null
                    for (aset in b.children("ArmorSet")) {
                        val cond = aset.field("conditions")?.trim()
                        if (cond != null && !cond.equals("None", ignoreCase = true)) continue
                        armorName = aset.field("armor")?.trim()
                            ?.split(Regex("\\s+"))?.firstOrNull()
                        if (armorName != null) break
                    }

                    // Locomotor = SET_NORMAL <template>.
                    var locoName: String? = null
                    for (v in b.fieldAll("locomotor")) {
                        val tok = v.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                        if (tok.size >= 2 && tok[0].equals("SET_NORMAL", ignoreCase = true)) {
                            locoName = tok[1]; break
                        }
                    }

                    val weapon = weaponName?.let { weapons[it.lowercase()] }
                    val vision = b.field("visionrange")?.let { parseMilli(it) }
                        ?: weapon?.attackRangeMilli ?: 0L
                    val buildTimeMs = b.field("buildtime")?.let { parseMilli(it) } ?: 0L

                    // Supply hauler: a harvester-AI module
                    // (SupplyTruckAIUpdate / ChinookAIUpdate / WorkerAIUpdate —
                    // one shared field schema: MaxBoxes,
                    // SupplyCenterActionDelay, SupplyWarehouseActionDelay).
                    var supplySpec: SupplySpec? = null
                    for (beh in b.children("Behavior")) {
                        if (beh.moduleClass == null ||
                            SUPPLY_AI_MODULES.none { it.equals(beh.moduleClass, ignoreCase = true) }
                        ) continue
                        val maxBoxes = beh.field("maxboxes")?.let { parseLeadingLong(it).toInt() } ?: 0
                        if (maxBoxes <= 0) continue
                        supplySpec = SupplySpec(
                            maxBoxes = maxBoxes,
                            centerDelayTicks = msecToTicks(
                                beh.field("supplycenteractiondelay")?.let { parseLeadingLong(it) } ?: 0L
                            ),
                            warehouseDelayTicksPerBox = msecToTicks(
                                beh.field("supplywarehouseactiondelay")?.let { parseLeadingLong(it) } ?: 0L
                            )
                        )
                    }

                    objects[name.lowercase()] = ObjectTemplate(
                        name = name,
                        side = b.field("side")?.trim(),
                        buildCost = b.field("buildcost")?.let { parseLeadingLong(it).toInt() } ?: 0,
                        buildTimeTicks = msecToTicks(buildTimeMs),
                        maxHealthMilli = maxHealth,
                        kindOf = b.field("kindof")
                            ?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }
                            ?.map { it.uppercase() }?.toSet() ?: emptySet(),
                        weaponName = weaponName,
                        weapon = weapon,
                        armorName = armorName,
                        armor = armorName?.let { armors[it.lowercase()] } ?: ArmorStats.NONE,
                        locomotorName = locoName,
                        speedMilliPerSec = locoName?.let { locomotors[it.lowercase()] } ?: 0L,
                        visionRangeMilli = vision,
                        geometryMajorRadiusMilli =
                            b.field("geometrymajorradius")?.let { parseMilli(it) },
                        supplySpec = supplySpec,
                        commandSetName = b.field("commandset")?.trim()
                            ?.takeIf { it.isNotEmpty() }
                    )
                }
            }
            notes += "object blocks parsed: $objectBlocks; distinct templates: ${objects.size}"

            // ---- GameData.ini: DefaultStartingCash, ValuePerSupplyBox (searched across blocks) ----
            var cash = 0
            var perBox = 0
            gameDataDoc?.blocks?.forEach { b ->
                b.field("defaultstartingcash")?.let { cash = parseLeadingLong(it).toInt() }
                b.field("valuepersupplybox")?.let { perBox = parseLeadingLong(it).toInt() }
            }

            // ---- Production graph: Object.CommandSet -> CommandSet slots
            // (numeric field keys, ascending) -> CommandButton blocks,
            // keeping only Command = UNIT_BUILD buttons and resolving
            // their Object field against the loaded templates. Later
            // button documents override earlier ones by name ("last
            // definition wins", as with objects). ----
            val productions = run {
                val buttons = LinkedHashMap<String, Pair<String, String?>>()
                for (doc in commandButtonDocs) {
                    for (b in doc.blocks("CommandButton")) {
                        val n = b.name ?: continue
                        buttons[n.lowercase()] =
                            (b.field("command")?.trim() ?: "") to b.field("object")?.trim()
                    }
                }
                val sets = LinkedHashMap<String, List<String>>()
                commandSetDoc?.blocks("CommandSet")?.forEach { b ->
                    val n = b.name ?: return@forEach
                    sets[n.lowercase()] = b.fields.entries
                        .mapNotNull { (k, v) -> k.toIntOrNull()?.let { slot -> slot to v.firstOrNull() } }
                        .sortedBy { it.first }
                        .mapNotNull { it.second?.trim()?.takeIf { s -> s.isNotEmpty() } }
                }
                val byFactory = LinkedHashMap<String, List<String>>()
                val byProduct = LinkedHashMap<String, MutableList<String>>()
                for ((_, t) in objects) {
                    val csName = t.commandSetName ?: continue
                    val slotButtons = sets[csName.lowercase()] ?: continue
                    val products = ArrayList<String>()
                    for (btnName in slotButtons) {
                        val (cmd, objName) = buttons[btnName.lowercase()] ?: continue
                        if (!cmd.equals("UNIT_BUILD", ignoreCase = true)) continue
                        val prod = objName?.let { objects[it.lowercase()] } ?: continue
                        if (prod.name !in products) products += prod.name
                    }
                    if (products.isNotEmpty()) {
                        byFactory[t.name] = products
                        for (p in products) byProduct.getOrPut(p) { ArrayList() } += t.name
                    }
                }
                if (byFactory.isNotEmpty()) {
                    notes += "production graph: ${byFactory.size} producer templates, " +
                        "${byProduct.size} distinct products (CommandSet -> UNIT_BUILD button chain)"
                }
                ProductionGraph(byFactory, byProduct)
            }

            return TemplateDb(objects, weapons, armors, locomotors, cash, perBox, notes, productions)
        }

        /**
         * Load the whole database from an extracted-INI directory (the
         * `out/extract` layout: files named `Data_INI_*.ini`). The Default
         * object file is applied first, then the Object family in file-name
         * order, mirroring the base-then-faction layering of the archives.
         */
        fun load(extractDir: File): TemplateDb {
            fun parseFile(f: File): IniDocument = IniParser.parse(f.readBytes())
            val files = extractDir.listFiles { f -> f.isFile }?.sortedBy { it.name } ?: emptyList()
            fun pick(pred: (String) -> Boolean): File? = files.firstOrNull { pred(it.name) }

            val objectDocs = mutableListOf<IniDocument>()
            pick { it.equals("Data_INI_Default_Object.ini", ignoreCase = true) }
                ?.let { objectDocs += parseFile(it) }
            files.filter { it.name.startsWith("Data_INI_Object", ignoreCase = true) }
                .forEach { objectDocs += parseFile(it) }

            // CommandButton layering mirrors the objects': the Default
            // file first, the main file overriding by name. (In the
            // extract set the Default button file is a comment-only
            // stub; all 817 buttons live in the main file.)
            val buttonDocs = mutableListOf<IniDocument>()
            pick { it.equals("Data_INI_Default_CommandButton.ini", ignoreCase = true) }
                ?.let { buttonDocs += parseFile(it) }
            pick { it.equals("Data_INI_CommandButton.ini", ignoreCase = true) }
                ?.let { buttonDocs += parseFile(it) }

            return fromDocuments(
                objectDocs = objectDocs,
                weaponDoc = pick { it.equals("Data_INI_Weapon.ini", ignoreCase = true) }?.let { parseFile(it) },
                armorDoc = pick { it.equals("Data_INI_Armor.ini", ignoreCase = true) }?.let { parseFile(it) },
                locomotorDoc = pick { it.equals("Data_INI_Locomotor.ini", ignoreCase = true) }?.let { parseFile(it) },
                gameDataDoc = pick { it.equals("Data_INI_GameData.ini", ignoreCase = true) }?.let { parseFile(it) },
                commandSetDoc = pick { it.equals("Data_INI_CommandSet.ini", ignoreCase = true) }?.let { parseFile(it) },
                commandButtonDocs = buttonDocs
            )
        }

        /** Leading signed integer of a value string ("900", "0 ;old" — comments are already stripped). */
        private fun parseLeadingLong(text: String): Long {
            val s = text.trim()
            var i = 0
            var neg = false
            if (i < s.length && (s[i] == '-' || s[i] == '+')) { neg = s[i] == '-'; i++ }
            var v = 0L
            var any = false
            while (i < s.length && s[i].isDigit()) { v = v * 10 + (s[i] - '0'); i++; any = true }
            return if (any) (if (neg) -v else v) else 0L
        }
    }
}
