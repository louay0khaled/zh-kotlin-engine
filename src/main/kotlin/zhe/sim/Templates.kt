package zhe.sim

import zhe.big.BigEntry
import zhe.big.BigSource
import zhe.ini.IniBlock
import zhe.ini.IniDocument
import zhe.ini.IniParser
import zhe.ini.firstIniToken
import zhe.ini.splitOnWhitespace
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

/** The three retail superweapon delivery shapes (slice 20). */
enum class SuperweaponKind { PARTICLE_BEAM, SCUD_STORM, NUKE }

/**
 * Slice 20: a superweapon structure's resolved firing spec — every
 * number from the real INI chain (the owning Object's special-power
 * module → its SpecialPower template's ReloadTime → the payload
 * weapon chain), converted to kernel units at load. The kernel
 * applies the payload through its normal area-damage path; only the
 * DELIVERY is scheduled (see Simulation.fireSuperweapon):
 *
 *  - PARTICLE_BEAM — [pulses] area hits of [damagePerPulseMilli]
 *    each, spread evenly over the firing duration, radius
 *    [payloadRadiusMilli] (the trail-remnant weapon's
 *    PrimaryDamageRadius × the update module's DamageRadiusScalar —
 *    the derivation is documented at the parse site).
 *  - SCUD_STORM — [projectiles] impacts at the target plus the
 *    weapon's own ScatterTarget fractional offsets ×
 *    ScatterTargetScalar; the first lands after
 *    [firstDelayTicks] (the firing weapon's PreAttackDelay,
 *    PER_CLIP), the rest every [delayBetweenTicks] (the
 *    deterministic midpoint of DelayBetweenShots Min/Max — the
 *    retail value is a random range; the kernel has no randomness).
 *  - NUKE — one impact after [firstDelayTicks] (the missile's
 *    NeutronMissileUpdate SpecialSpeedTime + the single damaging
 *    slow-death ring's Delay — an anchored approximation of the
 *    missile's flight + death sequence), with linear falloff:
 *    [damagePerPulseMilli] inside [falloffInnerRadiusMilli],
 *    down to [falloffMinDamageMilli] at [payloadRadiusMilli].
 */
data class SuperweaponSpec(
    val kind: SuperweaponKind,
    /** The SpecialPower template name (data case), e.g. SuperweaponScudStorm. */
    val powerName: String,
    /** SpecialPower ReloadTime in base ticks: the full charge from empty to ready. */
    val reloadTicks: Int,
    val damageType: String,
    /** Per-pulse (beam) / per-missile (scud) / at-centre (nuke) damage, milli-units. */
    val damagePerPulseMilli: Long,
    /** Damage radius, milli-units (nuke: the damaging ring's OuterRadius). */
    val payloadRadiusMilli: Long,
    /** Beam only: number of pulses over the firing duration. */
    val pulses: Int = 1,
    /** Beam only: total firing duration in base ticks (pulse k lands at k × duration / pulses). */
    val firingDurationTicks: Int = 0,
    /** Scud only: number of missile impacts. */
    val projectiles: Int = 1,
    /** Scud/nuke: ticks from launch to the first impact, in base ticks. */
    val firstDelayTicks: Int = 0,
    /** Scud only: ticks between impacts, in base ticks. */
    val delayBetweenTicks: Int = 0,
    /** Scud only: absolute impact offsets (milli-units) from the target point, in data order. */
    val scatterOffsetsMilli: List<Pair<Long, Long>> = emptyList(),
    /** Nuke only: radius inside which damage is full, milli-units. */
    val falloffInnerRadiusMilli: Long = 0,
    /** Nuke only: damage at the outer edge, milli-units. */
    val falloffMinDamageMilli: Long = 0
)

/**
 * Slice 29: one `SpecialPower` block of SpecialPower.ini, resolved —
 * the catalog entry a General's power's timer and science gate read.
 * [reloadMs] is `ReloadTime` verbatim; [requiredScience] is
 * `RequiredScience` verbatim (data case), null when the template
 * declares none (measured: SuperweaponSpySatellite declares none).
 */
data class SpecialPowerStats(
    val name: String,
    val reloadMs: Long,
    val requiredScience: String?
)

/** Slice 29: the kernel-expressible shapes of a General's power's payload. */
enum class GeneralPowerKind {
    /** Scheduled area-damage impacts of resolved weapons (delivered bombs, MOAB). */
    AREA_DAMAGE,

    /** Player-owned units appear at the target (paradrop, rebel ambush). */
    SPAWN_UNITS,

    /** One-burst heal of the firing player's units at the target (emergency repair). */
    AREA_HEAL
}

/**
 * Slice 29: one resolved payload effect of a General's power — every
 * number traced to the retail chain that produced it (see
 * slice29-ocl-census.md). Times are base ticks; the delivery flight
 * (when [transportName] is set) is added at fire time from the
 * transport template's resolved speed and the map geometry.
 */
data class GeneralPowerEffect(
    val kind: GeneralPowerKind,
    /** Transport object name (data case) whose resolved speed anchors the flight delay; null = no flight (applies at launch). */
    val transportName: String? = null,
    /** AREA_DAMAGE: (weapon, extra delay in base ticks after the flight) in firing order. */
    val impacts: List<Pair<WeaponStats, Int>> = emptyList(),
    /** SPAWN_UNITS: (template name in data case, count) in drop order. */
    val spawns: List<Pair<String, Int>> = emptyList(),
    /** AREA_HEAL: heal per entity, milli-units (the marker's `HealingAmount`). */
    val healAmountMilli: Long = 0,
    /** AREA_HEAL: the marker's `Radius`, milli-units. */
    val healRadiusMilli: Long = 0,
    /** AREA_HEAL: the marker's `KindOf` filter tokens (uppercase). */
    val healKindOf: Set<String> = emptySet()
)

/**
 * Slice 29: one OCL variant of a General's power module: the base OCL
 * ([scienceName] null) or one `UpgradeOCL = <science> <ocl>` line.
 * Variants stay in data order — retail lists UpgradeOCL lines
 * strongest-first, and the kernel takes the first whose science the
 * firing player owns.
 */
data class GeneralPowerVariant(
    val scienceName: String?,
    val effect: GeneralPowerEffect
)

/**
 * Slice 29: a command-center General's power whose OCL chain resolved
 * into kernel mechanisms (see slice29-ocl-census.md for the census and
 * the refusal rules). The timer is per player (the retail
 * `SharedSyncedTimer` model), gated by [requiredScience]; the module's
 * carrier structure is the delivery home.
 */
data class GeneralPowerSpec(
    /** The SpecialPower template name (data case). */
    val powerName: String,
    /** `RequiredScience` of the SpecialPower template (data case), or null. */
    val requiredScience: String?,
    /** `ReloadTime` of the SpecialPower template, in base ticks. */
    val reloadTicks: Int,
    /** The module's `CreateLocation` is CREATE_AT_EDGE_NEAR_SOURCE: delivery flies from the edge nearest the carrier. */
    val createAtEdgeNearSource: Boolean,
    /** Base variant first, then the module's UpgradeOCL variants in data order. */
    val variants: List<GeneralPowerVariant>
)

/** Slice 29: one `OCLSpecialPower` module as written, before chain resolution (loader-internal). */
private data class RawGeneralPowerModule(
    /** The module's `SpecialPowerTemplate` (data case). */
    val powerName: String,
    /** The module's `OCL` field (data case), when it declares one. */
    val baseOclName: String?,
    /** The module's `UpgradeOCL` lines as (science, OCL) pairs, in data order. */
    val upgradeOcls: List<Pair<String, String>>,
    /** The module's `CreateLocation` (uppercase), when declared. */
    val createLocation: String?
)

/** Slice 29: the outcome of resolving one OCL — exactly one of [effect] / [refusal] is non-null (loader-internal). */
private class OclResolution(val effect: GeneralPowerEffect?, val refusal: String?)

/** Slice 20: one `Upgrade` block of Upgrade.ini, resolved. */
data class UpgradeStats(
    /** The upgrade template name (data case), e.g. Upgrade_AmericaAdvancedControlRods. */
    val name: String,
    /** The block's own `Type` field verbatim (OBJECT / PLAYER / …), when it declares one. */
    val declaredType: String?,
    val buildCost: Int,
    /** BuildTime (seconds in the data) in base ticks. */
    val buildTimeTicks: Int
)

/**
 * Slice 28: one `Science` block of Science.ini, resolved — the
 * General's-powers catalog behind PURCHASE_SCIENCE. Every number
 * is the file's own: [purchasePointCost] is
 * `SciencePurchasePointCost` verbatim, and the file's own comment
 * states the rule for 0: "note that this means \"not purchasable\",
 * NOT \"free\"!" — the kernel enforces exactly that.
 * [prerequisites] is the `PrerequisiteSciences` list verbatim
 * (data case; a lone `None` in the data reads as no prerequisites).
 * [grantable] is `IsGrantable = Yes`; an absent field reads No —
 * the intrinsic/rank sciences all declare it explicitly.
 */
data class ScienceStats(
    /** The science template name (data case), e.g. SCIENCE_PaladinTank. */
    val name: String,
    /** SciencePurchasePointCost: points a purchase deducts; 0 = not purchasable (see class doc). */
    val purchasePointCost: Int,
    /** Prerequisite science names (data case), in file order; empty when the data says None. */
    val prerequisites: List<String>,
    /** IsGrantable = Yes in the data. */
    val grantable: Boolean
)

/** Slice 20: who an upgrade's researched state belongs to, from its CommandButton's Command. */
enum class ResearchScope { PLAYER, OBJECT }

/** Slice 20: one research button of one command set, resolved. */
data class ResearchOption(
    val upgradeName: String,
    val scope: ResearchScope
)

/**
 * Slice 20: the upgrade/research graph, resolved from the real INI
 * chain the same way [ProductionGraph] resolves products:
 *
 *   Upgrade.ini blocks → the catalog ([upgrades]).
 *   CommandSet slots → CommandButton blocks with Command =
 *   PLAYER_UPGRADE / OBJECT_UPGRADE and an `Upgrade =` field →
 *   per-set research options ([contentsBySet]), alongside the set's
 *   UNIT_BUILD products (the exact production-graph rules, so the
 *   base-set contents are identical by construction).
 *   Object `CommandSetUpgrade` modules → per-object set swaps
 *   ([swapsByObject]): when the swap's TriggeredBy upgrade is
 *   researched (by the factory's owner for PLAYER scope, by the
 *   factory entity itself for OBJECT scope), that object's
 *   effective command set becomes the swap's — in module order, so
 *   a later module wins over an earlier one.
 *
 * Category-(ب) honesty: an upgrade's STAT effects (weapon/armor
 * PLAYER_UPGRADE condition sets, WeaponBonus fields, add-on
 * objects) are NOT modeled — the data does not name which upgrade
 * a `Conditions = PLAYER_UPGRADE` set belongs to; that binding is
 * engine-internal in retail. Those upgrades research and record
 * exactly like the rest; their absence of effect is declared in
 * the README, never faked. The effects the kernel DOES apply are
 * the research state itself, the PowerPlantUpgrade EnergyBonus
 * link, and these command-set swaps (availability effects).
 */
class ResearchGraph(
    /** Upgrade name (lowercase) → its stats. */
    val upgrades: Map<String, UpgradeStats>,
    /** Command set name (lowercase) → (product object names, research options), slot order. */
    val contentsBySet: Map<String, Pair<List<String>, List<ResearchOption>>>,
    /** Object template name (lowercase) → (TriggeredBy upgrade name, replacement set name), module order. */
    val swapsByObject: Map<String, List<Pair<String, String>>>,
    /** Object template name (lowercase) → its base command set name (lowercase). */
    val baseSetByObject: Map<String, String>
) {
    fun upgrade(name: String): UpgradeStats? = upgrades[name.lowercase()]

    /** Research options of a command set (empty for an unknown set). */
    fun researchOptionsOf(setName: String?): List<ResearchOption> =
        setName?.let { contentsBySet[it.lowercase()]?.second } ?: emptyList()

    /** Product object names of a command set (empty for an unknown set). */
    fun productsOf(setName: String?): List<String> =
        setName?.let { contentsBySet[it.lowercase()]?.first } ?: emptyList()

    /**
     * The effective command set name for [objectName] given the
     * researched state visible to one factory entity: its owner's
     * PLAYER-scope set and the entity's own OBJECT-scope set.
     */
    fun effectiveSetName(
        objectName: String,
        entityUpgrades: Set<String>,
        playerUpgrades: Set<String>
    ): String? {
        var set = baseSetByObject[objectName.lowercase()] ?: return null
        for ((trigger, target) in swapsByObject[objectName.lowercase()] ?: emptyList()) {
            val key = trigger.lowercase()
            if (key in entityUpgrades || key in playerUpgrades) set = target.lowercase()
        }
        return set
    }

    companion object {
        val EMPTY = ResearchGraph(emptyMap(), emptyMap(), emptyMap(), emptyMap())
    }
}

/** One resolved Object template with its weapon/armor chains already followed. */
data class ObjectTemplate(
    val name: String,
    val side: String?,
    val buildCost: Int,
    /** BuildTime converted from seconds to base ticks; rescaled by a [Simulation] when consumed. */
    val buildTimeTicks: Int,
    /**
     * Slice 17: the Object block's `EnergyProduction` field, verbatim —
     * POSITIVE values produce power, NEGATIVE values consume it, 0 is
     * neutral (the Default_Object.ini comment states the sign rule:
     * "Energy required, below 0 values produce energy" is the file's own
     * garbled wording; the census is unambiguous — the 9 templates with
     * E > 0 are exactly the faction power plants, and every GLA
     * structure in the corpus carries E = 0). Absent field = 0.
     */
    val energyProduction: Int = 0,
    /**
     * Slice 17: the Object block's `EnergyBonus` field — the EXTRA
     * production a power plant gains from its upgrade (e.g. the USA
     * control-rods upgrade; census: AmericaPowerPlant E=5/EB=5,
     * ChinaPowerPlant E=10/EB=5, SupW_AmericaPowerPlant E=5/EB=15).
     * Parsed and stored; NOT applied until upgrades exist (slice 20).
     */
    val energyBonus: Int = 0,
    /** Slice 17: `GeometryMinorRadius`, milli-units; null when undeclared. */
    val geometryMinorRadiusMilli: Long? = null,
    /** Slice 17: the `Geometry` shape token (BOX / CYLINDER / ...), verbatim; null when undeclared. */
    val geometryShape: String? = null,
    /**
     * Slice 17: `RepairHealthPercentPerSecond` of the template's
     * builder-AI module (`DozerAIUpdate` for dozers, `WorkerAIUpdate`
     * for the GLA worker), in ten-thousandths of the TARGET's max
     * health per second (2% = 200). Census: all three retail builders
     * carry exactly 2%. 0 for non-builders.
     */
    val repairPercentPerSecondTenThousandths: Int = 0,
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
    val commandSetName: String? = null,
    /**
     * Slice 20 (part 0): true when the object's Body module class is
     * `ImmortalBody` — retail's un-damageable fixture bodies (census:
     * the AngryMobNexus map spawners, MaxHealth 99999.0; the nexus is
     * a mob SPAWN POINT, not a combatant — the mob members it would
     * spawn are a module system the kernel does not model). Such an
     * entity takes no damage, is never auto-acquired as a target and
     * does not count as a surviving force for elimination.
     */
    val immortal: Boolean = false,
    /**
     * Slice 20: the resolved superweapon spec when this object is a
     * superweapon structure (carries an OCLSpecialPower or
     * ParticleUplinkCannonUpdate module whose chain resolved);
     * null for everything else.
     */
    val superweapon: SuperweaponSpec? = null,
    /**
     * Slice 20: the upgrade name that triggers this object's
     * `PowerPlantUpgrade` module (its `TriggeredBy` field): when the
     * upgrade is researched ON THIS ENTITY (OBJECT scope), the
     * plant's [energyBonus] joins its [energyProduction] in the
     * power accounting. Null when the object has no such module.
     * (ChinaPowerPlant declares an EnergyBonus but NO
     * PowerPlantUpgrade module — its file comment assigns the bonus
     * to the player-triggered overcharge ability instead — so it
     * stays null there and the bonus is never applied to it.)
     */
    val energyUpgradeName: String? = null,
    /**
     * Slice 28: the Object block's `RefundValue` field — the
     * template's explicit sell value (the Default_Object.ini
     * template comment: "Sell value (0 = use default)"). 0 (or an
     * absent field) means the GameData default applies instead:
     * [TemplateDb.sellPercentageTenThousandths] of [buildCost].
     * Census: only the supply centers and tunnel networks declare
     * a non-zero value (e.g. AmericaSupplyCenter 400 on a 2000
     * cost, GLATunnelNetwork 100 on 800).
     */
    val refundValue: Int = 0,
    /**
     * Slice 29: this object's resolved General's powers (its
     * `OCLSpecialPower` modules whose OCL chains the kernel can
     * express — see [GeneralPowerSpec] and slice29-ocl-census.md).
     * Empty for almost every object; command centers carry several.
     */
    val generalPowers: List<GeneralPowerSpec> = emptyList(),
    /**
     * Slice 29: this object's General's powers that REFUSE, by power
     * name (data case) with the named reason (the missing kernel
     * mechanism, from the census). A power present here is never
     * silently dropped: the session refuses it by name.
     */
    val generalPowerRefusals: Map<String, String> = emptyMap()
) {
    val isStructure: Boolean get() = "STRUCTURE" in kindOf

    /** Slice 29: the resolved General's power [powerName] this template carries, or null. */
    fun generalPower(powerName: String): GeneralPowerSpec? =
        generalPowers.firstOrNull { it.powerName.equals(powerName, ignoreCase = true) }
}

/** Harvester-AI module classes whose fields define a [SupplySpec] (shared retail schema). */
val SUPPLY_AI_MODULES: Set<String> = setOf("SupplyTruckAIUpdate", "ChinookAIUpdate", "WorkerAIUpdate")

/** Builder-AI module classes whose `RepairHealthPercentPerSecond` field defines a template's repair rate (slice 17). */
val BUILDER_AI_MODULES: Set<String> = setOf("DozerAIUpdate", "WorkerAIUpdate")

/**
 * The builder→structure graph (slice 17), resolved from the real INI
 * data through the retail chain the dozer/worker command bars use:
 *
 *   Object.`CommandSet` field → CommandSet block (numbered slots, in
 *   slot order) → CommandButton block → its `Object` field, keeping
 *   only buttons whose `Command` is `DOZER_CONSTRUCT`.
 *
 * Census: 192 DOZER_CONSTRUCT buttons exist in CommandButton.ini; the
 * three retail builders resolve to 11 (America dozer), 12 (China
 * dozer) and 10 (GLA worker) structures respectively, in slot order.
 * Products that do not resolve to a known STRUCTURE Object template
 * are dropped, and duplicates within one palette keep their first
 * slot position.
 */
class ConstructionGraph(
    /** Builder template name (original case) → structure template names in CommandSet slot order. */
    val structuresByBuilder: Map<String, List<String>>,
    /** Structure template name (original case) → builder template names that can raise it. */
    val buildersByStructure: Map<String, List<String>>
) {
    /** Structures a builder template can raise (case-insensitive), slot order; empty for non-builders. */
    fun structuresOf(builderTemplateName: String): List<String> =
        structuresByBuilder.entries
            .firstOrNull { it.key.equals(builderTemplateName, ignoreCase = true) }?.value
            ?: emptyList()

    /** The graph resolved against a loaded DB: builder template name (lowercase) → structure templates. */
    fun resolve(db: TemplateDb): Map<String, List<ObjectTemplate>> {
        val out = LinkedHashMap<String, List<ObjectTemplate>>()
        for ((builder, structures) in structuresByBuilder) {
            val resolved = structures.mapNotNull { db.objectTemplate(it) }
            if (resolved.isNotEmpty()) out[builder.lowercase()] = resolved
        }
        return out
    }

    companion object {
        val EMPTY = ConstructionGraph(emptyMap(), emptyMap())
    }
}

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
 * Slice 21: compose same-name Object blocks the way the retail engine
 * composes them — a later block is a PARTIAL override, not a wholesale
 * replacement. The Community Patch's object files are authored for
 * exactly this: e.g. its `AirF_AmericaAirfield.ini` is 1,059 lines of
 * Draw/presentation modules with no Side/BuildCost/Body at all — under
 * wholesale replacement the template collapses to a null-field shell,
 * while the patched game (and the engine's own template manager, which
 * looks the template up by name and parses the new block INTO it)
 * keeps every field/module the override does not mention.
 *
 * Composition rules, applied in encounter order; the composed block
 * sits at its first occurrence's position:
 *  - scalar fields: the later block's value list for a key replaces
 *    the earlier one's; unmentioned keys persist;
 *  - NAMED children (modules — `Draw/Behavior/Body/… = Class Tag`):
 *    replaced by (kind, tag) identity at the earlier position; new
 *    tags append in order;
 *  - UNNAMED children: keyed by (kind, `Conditions` field) — the
 *    condition is the identity the data model itself uses for
 *    WeaponSet/ArmorSet variants, so a patch block redefining only
 *    the PLAYER_UPGRADE armor set leaves the NONE set standing (the
 *    patch's ArmsDealer blocks do exactly this); children without a
 *    Conditions field (Prerequisites, UnitSpecificSounds) key by
 *    kind alone and replace as a group. New keys append.
 *
 * Non-Object blocks and nameless blocks pass through untouched. Used
 * ONLY when a patch layer is being applied (see [TemplateDb.load]);
 * the retail-only path keeps the historically proven wholesale
 * behavior bit-for-bit.
 */
fun mergeObjectBlocks(blocks: List<IniBlock>): List<IniBlock> {
    val out = ArrayList<IniBlock>()
    val posByKey = HashMap<String, Int>()
    for (b in blocks) {
        val key = if (b.kind.equals("Object", ignoreCase = true)) b.name?.lowercase() else null
        if (key == null) {
            out += b
            continue
        }
        val pos = posByKey[key]
        if (pos == null) {
            posByKey[key] = out.size
            out += b
        } else {
            out[pos] = composeObjectBlock(out[pos], b)
        }
    }
    return out
}

private fun composeObjectBlock(base: IniBlock, over: IniBlock): IniBlock {
    val fields = LinkedHashMap<String, List<String>>(base.fields)
    for ((k, v) in over.fields) fields[k] = v

    // Unnamed-child identity: (kind, Conditions) — see mergeObjectBlocks.
    fun unnamedKey(c: IniBlock): String =
        c.kind.lowercase() + "|" + (c.field("conditions")?.trim()?.uppercase() ?: "")

    val overNamed = HashMap<String, IniBlock>()
    val overUnnamedGroups = LinkedHashMap<String, MutableList<IniBlock>>()
    for (c in over.children) {
        val n = c.name
        if (n != null) overNamed[c.kind.lowercase() + "|" + n.lowercase()] = c
        else overUnnamedGroups.getOrPut(unnamedKey(c)) { ArrayList() } += c
    }
    val children = ArrayList<IniBlock>()
    val usedNamed = HashSet<String>()
    val emittedUnnamed = HashSet<String>()
    for (c in base.children) {
        val n = c.name
        if (n != null) {
            val ck = c.kind.lowercase() + "|" + n.lowercase()
            val rep = overNamed[ck]
            if (rep != null) {
                children += rep
                usedNamed += ck
            } else {
                children += c
            }
        } else {
            val ck = unnamedKey(c)
            val group = overUnnamedGroups[ck]
            if (group != null) {
                if (emittedUnnamed.add(ck)) children += group
            } else {
                children += c
            }
        }
    }
    for (c in over.children) {
        val n = c.name ?: continue
        val ck = c.kind.lowercase() + "|" + n.lowercase()
        if (ck !in usedNamed && overNamed[ck] === c) {
            children += c
            usedNamed += ck
        }
    }
    for ((ck, group) in overUnnamedGroups) {
        if (ck !in emittedUnnamed) children += group
    }
    return IniBlock(base.kind, base.name, base.moduleClass, fields, children, base.headerLine)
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
    val productions: ProductionGraph = ProductionGraph.EMPTY,
    /** Builder→structure graph (CommandSet → DOZER_CONSTRUCT CommandButton chain, slice 17); empty when no CommandSet data was loaded. */
    val constructions: ConstructionGraph = ConstructionGraph.EMPTY,
    /** Slice 20: the upgrade/research graph (Upgrade.ini + research buttons + CommandSetUpgrade swaps); empty when no upgrade data was loaded. */
    val research: ResearchGraph = ResearchGraph.EMPTY,
    /**
     * GameData.ini `MinLowEnergyProductionSpeed` (0.5 in the extract
     * set) in ten-thousandths: the production speed factor of a
     * low-power side producing NOTHING. The default is the measured
     * retail value, used when a document set carries no GameData.
     */
    val minLowEnergyProductionSpeedTenThousandths: Int = 5_000,
    /** GameData.ini `MaxLowEnergyProductionSpeed` (0.8 measured): the low-power factor as coverage approaches 100%. */
    val maxLowEnergyProductionSpeedTenThousandths: Int = 8_000,
    /** GameData.ini `LowEnergyPenaltyModifier` (1.0 measured): a final multiplier on the low-power factor. */
    val lowEnergyPenaltyModifierTenThousandths: Int = 10_000,
    /** GameData.ini `BuildSpeed` (1.0 measured), milli-units: global construction-speed divisor. */
    val buildSpeedMilli: Long = 1_000L,
    /** GameData.ini `MinDistFromEdgeOfMapForBuild` (30.0 measured), milli-units: structures may not be placed closer to the playable edge. */
    val minDistFromEdgeOfMapForBuildMilli: Long = 30_000L,
    /** GameData.ini `AllowedHeightVariationForBuilding` (10.0 measured), milli-units: max ground-height spread across a build footprint. */
    val allowedHeightVariationForBuildingMilli: Long = 10_000L,
    /**
     * GameData.ini `SupplyBuildBorder` (20.0 measured), milli-units:
     * the minimum footprint gap between a CANNOT_BUILD_NEAR_SUPPLIES
     * template (every FS_SUPPLY_CENTER in the corpus carries that
     * KindOf — 15 of 15) and any supply source.
     */
    val supplyBuildBorderMilli: Long = 20_000L,
    /**
     * Slice 28: the Science.ini catalog (science name, lowercase →
     * its stats); empty when no Science document was loaded.
     * Backs PURCHASE_SCIENCE — see [ScienceStats].
     */
    val sciences: Map<String, ScienceStats> = emptyMap(),
    /**
     * Slice 28: GameData.ini `SellPercentage` (50% in the extract
     * set — the file's own comment: "You get this percentage back
     * of the cost to build") in ten-thousandths: the sell refund
     * of a structure whose template declares no [ObjectTemplate.refundValue].
     * The default is the measured retail value, used when a
     * document set carries no GameData.
     */
    val sellPercentageTenThousandths: Int = 5_000,
    /**
     * Slice 29: the SpecialPower.ini catalog (power name, lowercase →
     * its stats); empty when no SpecialPower document was loaded.
     * Backs the General's-power timers — see [SpecialPowerStats].
     */
    val specialPowers: Map<String, SpecialPowerStats> = emptyMap()
) {
    fun objectTemplate(name: String): ObjectTemplate? = objects[name.lowercase()]

    companion object {
        /**
         * Slice 26: rebuild a database from a [TemplateStore] binary
         * cache entry — the exact inverse of the store's serializer.
         * Only the store calls this, after it has verified the entry's
         * source fingerprint; the parameter list mirrors the private
         * constructor's, in order.
         */
        internal fun restored(
            objects: Map<String, ObjectTemplate>,
            weapons: Map<String, WeaponStats>,
            armors: Map<String, ArmorStats>,
            locomotors: Map<String, Long>,
            defaultStartingCash: Int,
            valuePerSupplyBox: Int,
            notes: List<String>,
            productions: ProductionGraph,
            constructions: ConstructionGraph,
            research: ResearchGraph,
            minLowEnergyProductionSpeedTenThousandths: Int,
            maxLowEnergyProductionSpeedTenThousandths: Int,
            lowEnergyPenaltyModifierTenThousandths: Int,
            buildSpeedMilli: Long,
            minDistFromEdgeOfMapForBuildMilli: Long,
            allowedHeightVariationForBuildingMilli: Long,
            supplyBuildBorderMilli: Long,
            sciences: Map<String, ScienceStats> = emptyMap(),
            sellPercentageTenThousandths: Int = 5_000,
            specialPowers: Map<String, SpecialPowerStats> = emptyMap()
        ): TemplateDb = TemplateDb(
            objects, weapons, armors, locomotors,
            defaultStartingCash, valuePerSupplyBox, notes,
            productions, constructions, research,
            minLowEnergyProductionSpeedTenThousandths,
            maxLowEnergyProductionSpeedTenThousandths,
            lowEnergyPenaltyModifierTenThousandths,
            buildSpeedMilli, minDistFromEdgeOfMapForBuildMilli,
            allowedHeightVariationForBuildingMilli, supplyBuildBorderMilli,
            sciences, sellPercentageTenThousandths, specialPowers
        )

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
            commandButtonDocs: List<IniDocument> = emptyList(),
            specialPowerDoc: IniDocument? = null,
            objectCreationListDoc: IniDocument? = null,
            upgradeDoc: IniDocument? = null,
            scienceDoc: IniDocument? = null
        ): TemplateDb {
            val notes = mutableListOf<String>()

            // ---- Armor.ini: `Armor = TYPE NN%` lines inside Armor blocks ----
            val armors = LinkedHashMap<String, ArmorStats>()
            armorDoc?.blocks("Armor")?.forEach { b ->
                val name = b.name ?: return@forEach
                val byType = LinkedHashMap<String, Int>()
                var defaultMult = 10_000
                for (v in b.fieldAll("armor")) {
                    val tok = splitOnWhitespace(v)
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
                        val tok = splitOnWhitespace(v)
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
                // Slice 20: the ProjectileObject field is recorded for
                // EVERY weapon that declares one (the superweapon
                // payload chains follow it); previously it was only
                // kept when the speed had to be resolved through it.
                // Nothing outside this file reads the field, so the
                // wider recording cannot change simulation behaviour.
                var projectileObjectName: String? = b.field("projectileobject")?.trim()
                    ?.takeIf { it.isNotEmpty() && !it.equals("None", ignoreCase = true) }
                if (rawSpeed <= 1000L) {
                    val projObj = projectileObjectName
                    val locoSpeed = projObj
                        ?.let { objectLocomotors[it.lowercase()] }
                        ?.let { locomotors[it.lowercase()] }
                    if (locoSpeed != null && locoSpeed > 0) {
                        speed = locoSpeed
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

            // ---- Slice 20: superweapon chains (SpecialPower reload
            // times, ObjectCreationList blocks, raw weapon blocks for
            // the fields WeaponStats does not carry, and per-object
            // pre-passes for the payload chains) ----
            val specialPowerReloadMs = LinkedHashMap<String, Long>()
            // Slice 29: the same blocks, with RequiredScience, form the
            // General's-power catalog (TemplateDb.specialPowers).
            val specialPowerStats = LinkedHashMap<String, SpecialPowerStats>()
            specialPowerDoc?.blocks("SpecialPower")?.forEach { b ->
                val n = b.name ?: return@forEach
                val reload = b.field("reloadtime")?.let { parseLeadingLong(it) } ?: return@forEach
                specialPowerReloadMs[n.lowercase()] = reload
                specialPowerStats[n.lowercase()] = SpecialPowerStats(
                    name = n,
                    reloadMs = reload,
                    requiredScience = b.field("requiredscience")?.trim()
                        ?.takeIf { it.isNotEmpty() && !it.equals("None", ignoreCase = true) }
                )
            }
            val oclBlocks = LinkedHashMap<String, IniBlock>()
            objectCreationListDoc?.blocks("ObjectCreationList")?.forEach { b ->
                val n = b.name ?: return@forEach
                oclBlocks[n.lowercase()] = b
            }
            val rawWeaponBlocks = LinkedHashMap<String, IniBlock>()
            weaponDoc?.blocks("Weapon")?.forEach { b ->
                val n = b.name ?: return@forEach
                rawWeaponBlocks[n.lowercase()] = b
            }
            // Object name -> PRIMARY weapon name of its Conditions=None
            // WeaponSet (the beam's trail-remnant chain).
            val objectPrimaryWeapon = LinkedHashMap<String, String>()
            // Object name -> DeathWeapon of its first
            // FireWeaponWhenDeadBehavior (the scud missile's payload).
            val objectDeathWeapon = LinkedHashMap<String, String>()
            // Object name -> NeutronMissileUpdate SpecialSpeedTime, ms
            // (the nuke missile's flight-time anchor).
            val objectSpecialSpeedMs = LinkedHashMap<String, Long>()
            // Object name -> the damaging ring of its *SlowDeathBehavior
            // (delay ms, inner/outer radius milli, max/min damage milli).
            val objectBlastRing = LinkedHashMap<String, LongArray>()
            // Slice 29: General's-power chain pre-passes (see
            // slice29-ocl-census.md). Object name -> CreationList of
            // its CreateObjectDie (the DaisyCutter bomb's second hop).
            val objectCreateObjectDieOcl = LinkedHashMap<String, String>()
            // Object name -> (SlowDeath DestructionDelay ms, its
            // `Weapon = <phase> <name>` entries in data order).
            val objectSlowDeathWeapons =
                LinkedHashMap<String, Pair<Long, List<Pair<String, String>>>>()
            // Object name -> (heal amount milli, radius milli, KindOf
            // tokens) of its SingleBurst AutoHealBehavior (the
            // emergency-repair markers).
            val objectAutoHealBurst = LinkedHashMap<String, Triple<Long, Long, Set<String>>>()
            // Object name -> its Behavior module classes (lowercase):
            // the marker classification the OCL resolver refuses by.
            val objectModuleClasses = LinkedHashMap<String, MutableSet<String>>()
            for (doc in objectDocs) {
                for (b in doc.blocks("Object")) {
                    val n = b.name?.lowercase() ?: continue
                    for (ws in b.children("WeaponSet")) {
                        val cond = ws.field("conditions")?.trim()
                        if (cond != null && !cond.equals("None", ignoreCase = true)) continue
                        for (v in ws.fieldAll("weapon")) {
                            val tok = splitOnWhitespace(v)
                            if (tok.size >= 2 && tok[0].equals("PRIMARY", ignoreCase = true) &&
                                !tok[1].equals("None", ignoreCase = true)
                            ) {
                                objectPrimaryWeapon.putIfAbsent(n, tok[1])
                                break
                            }
                        }
                        if (n in objectPrimaryWeapon) break
                    }
                    for (beh in b.children("Behavior")) {
                        val mc = beh.moduleClass ?: continue
                        objectModuleClasses.getOrPut(n) { LinkedHashSet() } += mc.lowercase()
                        // The beam's trail remnant carries its weapon
                        // in a FireWeaponUpdate module, not a WeaponSet
                        // (measured: ParticleUplinkCannonTrailRemnant).
                        if (mc.equals("FireWeaponUpdate", ignoreCase = true)) {
                            beh.field("weapon")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                objectPrimaryWeapon.putIfAbsent(n, it)
                            }
                        }
                        if (mc.equals("FireWeaponWhenDeadBehavior", ignoreCase = true) &&
                            beh.field("deathweapon") != null
                        ) {
                            objectDeathWeapon.putIfAbsent(n, beh.field("deathweapon")!!.trim())
                        }
                        // Slice 29: a bomb's CreateObjectDie second hop.
                        if (mc.equals("CreateObjectDie", ignoreCase = true)) {
                            beh.field("creationlist")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                objectCreateObjectDieOcl.putIfAbsent(n, it)
                            }
                        }
                        // Slice 29: a gas/marker's SlowDeath weapon
                        // entries (`Weapon = FINAL <name>`), with the
                        // DestructionDelay that schedules them.
                        if (mc.endsWith("SlowDeathBehavior", ignoreCase = true)) {
                            val entries = beh.fieldAll("weapon").mapNotNull { v ->
                                val tok = splitOnWhitespace(v)
                                if (tok.size >= 2) tok[0].uppercase() to tok[1] else null
                            }
                            if (entries.isNotEmpty()) {
                                val delay = beh.field("destructiondelay")
                                    ?.let { parseLeadingLong(it) } ?: 0L
                                objectSlowDeathWeapons.putIfAbsent(n, delay to entries)
                            }
                        }
                        // Slice 29: a repair marker's one-burst heal.
                        if (mc.equals("AutoHealBehavior", ignoreCase = true) &&
                            beh.field("singleburst")?.trim()
                                ?.equals("Yes", ignoreCase = true) == true
                        ) {
                            val amount = beh.field("healingamount")?.let { parseMilli(it) } ?: 0L
                            val radius = beh.field("radius")?.let { parseMilli(it) } ?: 0L
                            val kinds = beh.field("kindof")
                                ?.let { splitOnWhitespace(it) }
                                ?.map { it.uppercase() }?.toSet() ?: emptySet()
                            if (amount > 0 && radius > 0) {
                                objectAutoHealBurst.putIfAbsent(n, Triple(amount, radius, kinds))
                            }
                        }
                        if (mc.equals("NeutronMissileUpdate", ignoreCase = true)) {
                            beh.field("specialspeedtime")?.let {
                                objectSpecialSpeedMs.putIfAbsent(n, parseLeadingLong(it))
                            }
                        }
                        if (mc.endsWith("SlowDeathBehavior", ignoreCase = true)) {
                            var best: LongArray? = null
                            for (ring in 1..12) {
                                val max = beh.field("blast${ring}maxdamage")
                                    ?.let { parseMilli(it) } ?: continue
                                if (max <= 0) continue
                                val cand = longArrayOf(
                                    beh.field("blast${ring}delay")?.let { parseLeadingLong(it) } ?: 0L,
                                    beh.field("blast${ring}innerradius")?.let { parseMilli(it) } ?: 0L,
                                    beh.field("blast${ring}outerradius")?.let { parseMilli(it) } ?: 0L,
                                    max,
                                    beh.field("blast${ring}mindamage")?.let { parseMilli(it) } ?: 0L
                                )
                                if (best == null || cand[3] > best[3]) best = cand
                            }
                            if (best != null) objectBlastRing.putIfAbsent(n, best)
                        }
                    }
                }
            }

            // ---- Object files ----
            val objects = LinkedHashMap<String, ObjectTemplate>()
            // Slice 20: CommandSetUpgrade swaps per object (module order).
            val swapsRaw = LinkedHashMap<String, MutableList<Pair<String, String>>>()
            // Slice 29: raw General's-power modules per object
            // (lowercase object name -> lowercase power name -> raw
            // module / refusal), resolved in the post-pass below —
            // resolution needs every template built (transports,
            // payloads, markers are objects too).
            val generalPowerRaw =
                LinkedHashMap<String, LinkedHashMap<String, RawGeneralPowerModule>>()
            val generalPowerRawRefusals =
                LinkedHashMap<String, LinkedHashMap<String, String>>()
            var objectBlocks = 0
            for (doc in objectDocs) {
                for (b in doc.blocks("Object")) {
                    val name = b.name ?: continue
                    objectBlocks++

                    // Body module: MaxHealth / InitialHealth.
                    val body = b.children("Body").firstOrNull()
                    val maxHealth = body?.field("maxhealth")?.let { parseMilli(it) }
                    val immortal = body?.moduleClass?.equals("ImmortalBody", ignoreCase = true) == true

                    // WeaponSet with Conditions = None (the base set): PRIMARY slot.
                    var weaponName: String? = null
                    for (ws in b.children("WeaponSet")) {
                        val cond = ws.field("conditions")?.trim()
                        if (cond != null && !cond.equals("None", ignoreCase = true)) continue
                        for (v in ws.fieldAll("weapon")) {
                            val tok = splitOnWhitespace(v)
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
                            ?.let { firstIniToken(it) }
                        if (armorName != null) break
                    }

                    // Locomotor = SET_NORMAL <template>.
                    var locoName: String? = null
                    for (v in b.fieldAll("locomotor")) {
                        val tok = splitOnWhitespace(v)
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

                    // Builder-AI module (slice 17): the repair rate a
                    // dozer/worker applies to a structure it services.
                    var repairPct = 0
                    for (beh in b.children("Behavior")) {
                        if (beh.moduleClass == null ||
                            BUILDER_AI_MODULES.none { it.equals(beh.moduleClass, ignoreCase = true) }
                        ) continue
                        repairPct = beh.field("repairhealthpercentpersecond")
                            ?.let { parsePercentTenThousandths(it) } ?: 0
                        if (repairPct > 0) break
                    }

                    // Slice 20: PowerPlantUpgrade link + CommandSetUpgrade
                    // swaps + the superweapon module chain.
                    var energyUpgradeName: String? = null
                    var superweapon: SuperweaponSpec? = null
                    for (beh in b.children("Behavior")) {
                        val mc = beh.moduleClass ?: continue
                        when {
                            mc.equals("PowerPlantUpgrade", ignoreCase = true) ->
                                energyUpgradeName = beh.field("triggeredby")?.trim()
                                    ?.takeIf { it.isNotEmpty() }
                            mc.equals("CommandSetUpgrade", ignoreCase = true) -> {
                                val trig = beh.field("triggeredby")?.trim()
                                val set = beh.field("commandset")?.trim()
                                if (!trig.isNullOrEmpty() && !set.isNullOrEmpty()) {
                                    swapsRaw.getOrPut(name.lowercase()) { ArrayList() } += trig to set
                                }
                            }
                            mc.equals("ParticleUplinkCannonUpdate", ignoreCase = true) -> {
                                val power = beh.field("specialpowertemplate")?.trim()
                                val reloadMs = power?.let { specialPowerReloadMs[it.lowercase()] }
                                val remnant = beh.field("damagepulseremnantobjectname")?.trim()
                                val remnantWeapon = remnant
                                    ?.let { objectPrimaryWeapon[it.lowercase()] }
                                    ?.let { weapons[it.lowercase()] }
                                val pulses = beh.field("totaldamagepulses")
                                    ?.let { parseLeadingLong(it).toInt() } ?: 0
                                val dps = beh.field("damagepersecond")
                                    ?.let { parseMilli(it) } ?: 0L
                                val scalar = beh.field("damageradiusscalar")
                                    ?.let { parseMilli(it) } ?: 0L
                                if (power != null && reloadMs != null && remnantWeapon != null &&
                                    pulses > 0 && dps > 0
                                ) {
                                    // Payload derivation (data-verbatim):
                                    // DamagePerSecond over TotalDamagePulses
                                    // pulses across TotalFiringTime — the
                                    // per-second damage is dealt by the
                                    // pulses of one second, so each pulse
                                    // carries DPS x 1000ms / pulsesPerSecond
                                    // where pulsesPerSecond = pulses /
                                    // (TotalFiringTime seconds) — with the
                                    // retail numbers (400 DPS, 40 pulses,
                                    // 10000 ms) that is 400 x 1000 / 4 =
                                    // 100 per pulse. Radius = the remnant
                                    // weapon's PrimaryDamageRadius (10)
                                    // x DamageRadiusScalar (3.4) = 34.
                                    val firingMs = beh.field("totalfiringtime")
                                        ?.let { parseLeadingLong(it) } ?: 0L
                                    val perPulse = if (firingMs > 0) {
                                        dps * firingMs / (pulses * 1000L)
                                    } else {
                                        0L
                                    }
                                    superweapon = SuperweaponSpec(
                                        kind = SuperweaponKind.PARTICLE_BEAM,
                                        powerName = power,
                                        reloadTicks = msecToTicks(reloadMs),
                                        damageType = beh.field("damagetype")?.trim()?.uppercase()
                                            ?: "PARTICLE_BEAM",
                                        damagePerPulseMilli = perPulse,
                                        payloadRadiusMilli =
                                            remnantWeapon.damageRadiusMilli * scalar / 1000L,
                                        pulses = pulses,
                                        firingDurationTicks = msecToTicks(firingMs)
                                    )
                                }
                            }
                            mc.equals("OCLSpecialPower", ignoreCase = true) -> {
                                val power = beh.field("specialpowertemplate")?.trim()
                                val reloadMs = power?.let { specialPowerReloadMs[it.lowercase()] }
                                val ocl = beh.field("ocl")?.trim()
                                    ?.let { oclBlocks[it.lowercase()] }
                                if (power != null && reloadMs != null && ocl != null) {
                                    val attack = ocl.children.firstOrNull {
                                        it.kind.equals("Attack", ignoreCase = true)
                                    }
                                    val fireWeapon = ocl.children.firstOrNull {
                                        it.kind.equals("FireWeapon", ignoreCase = true)
                                    }
                                    if (attack != null) {
                                        // SCUD pattern: the building's OWN
                                        // primary weapon fires the missiles;
                                        // the payload is the missile's
                                        // DeathWeapon.
                                        val shots = attack.field("numberofshots")
                                            ?.let { parseLeadingLong(it).toInt() } ?: 0
                                        val raw = weaponName?.let { rawWeaponBlocks[it.lowercase()] }
                                        val firing = weaponName?.let { weapons[it.lowercase()] }
                                        val death = firing?.projectileObjectName
                                            ?.let { objectDeathWeapon[it.lowercase()] }
                                            ?.let { weapons[it.lowercase()] }
                                        if (shots > 0 && raw != null && death != null) {
                                            val preMs = raw.field("preattackdelay")
                                                ?.let { parseLeadingLong(it) } ?: 0L
                                            val betweenTok = raw.field("delaybetweenshots")
                                                ?.trim()?.let { splitOnWhitespace(it) }
                                                ?.mapNotNull { it.substringAfter(':').toLongOrNull() }
                                                ?: emptyList()
                                            val betweenMs = if (betweenTok.size >= 2) {
                                                (betweenTok[0] + betweenTok[1]) / 2
                                            } else {
                                                betweenTok.firstOrNull() ?: 0L
                                            }
                                            val scalarF = raw.field("scattertargetscalar")
                                                ?.trim()?.toDoubleOrNull() ?: 0.0
                                            val offsets = raw.fieldAll("scattertarget").map { v ->
                                                val nums = Regex("-?\\d+\\.\\d+").findAll(v)
                                                    .map { it.value.toDouble() }.toList()
                                                if (nums.size >= 2) {
                                                    Math.round(nums[0] * scalarF * 1000.0) to
                                                        Math.round(nums[1] * scalarF * 1000.0)
                                                } else {
                                                    0L to 0L
                                                }
                                            }
                                            superweapon = SuperweaponSpec(
                                                kind = SuperweaponKind.SCUD_STORM,
                                                powerName = power,
                                                reloadTicks = msecToTicks(reloadMs),
                                                damageType = death.damageType,
                                                damagePerPulseMilli = death.damageMilli,
                                                payloadRadiusMilli = death.damageRadiusMilli,
                                                projectiles = shots,
                                                firstDelayTicks = msecToTicks(preMs),
                                                delayBetweenTicks = msecToTicks(betweenMs),
                                                scatterOffsetsMilli = offsets
                                            )
                                        }
                                    } else if (fireWeapon != null) {
                                        // NUKE pattern: the OCL fires a
                                        // weapon whose projectile flies
                                        // (SpecialSpeedTime) and dies
                                        // through its slow-death rings;
                                        // the one damaging ring is the
                                        // blast.
                                        val wName = fireWeapon.field("weapon")?.trim()
                                        val w = wName?.let { weapons[it.lowercase()] }
                                        val proj = w?.projectileObjectName?.lowercase()
                                        val speedMs = proj?.let { objectSpecialSpeedMs[it] } ?: 0L
                                        val ring = proj?.let { objectBlastRing[it] }
                                        if (w != null && ring != null) {
                                            superweapon = SuperweaponSpec(
                                                kind = SuperweaponKind.NUKE,
                                                powerName = power,
                                                reloadTicks = msecToTicks(reloadMs),
                                                damageType = w.damageType,
                                                damagePerPulseMilli = ring[3],
                                                payloadRadiusMilli = ring[2],
                                                firstDelayTicks = msecToTicks(speedMs + ring[0]),
                                                falloffInnerRadiusMilli = ring[1],
                                                falloffMinDamageMilli = ring[4]
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Slice 29: collect this object's General's-power
                    // modules raw (the post-pass below resolves them).
                    for (beh in b.children("Behavior")) {
                        val mc = beh.moduleClass ?: continue
                        if (mc.equals("OCLSpecialPower", ignoreCase = true)) {
                            val power = beh.field("specialpowertemplate")?.trim()
                                ?.takeIf { it.isNotEmpty() } ?: continue
                            val upgrades = beh.fieldAll("upgradeocl").mapNotNull { v ->
                                val tok = splitOnWhitespace(v)
                                if (tok.size >= 2) tok[0] to tok[1] else null
                            }
                            generalPowerRaw.getOrPut(name.lowercase()) { LinkedHashMap() }
                                .putIfAbsent(
                                    power.lowercase(),
                                    RawGeneralPowerModule(
                                        powerName = power,
                                        baseOclName = beh.field("ocl")?.trim()
                                            ?.takeIf { it.isNotEmpty() },
                                        upgradeOcls = upgrades,
                                        createLocation = beh.field("createlocation")?.trim()
                                            ?.uppercase()
                                    )
                                )
                        } else if (mc.equals("SpectreGunshipDeploymentUpdate", ignoreCase = true)) {
                            val power = beh.field("specialpowertemplate")?.trim()
                                ?.takeIf { it.isNotEmpty() } ?: continue
                            val ship = beh.field("gunshiptemplatename")?.trim()
                                ?.takeIf { it.isNotEmpty() } ?: "the gunship"
                            generalPowerRawRefusals.getOrPut(name.lowercase()) { LinkedHashMap() }
                                .putIfAbsent(
                                    power,
                                    "delivered by SpectreGunshipDeploymentUpdate: an orbiting " +
                                        "gunship ($ship) firing inside its attack area — the kernel " +
                                        "has no orbit/attack-area aircraft behaviour"
                                )
                        }
                    }

                    objects[name.lowercase()] = ObjectTemplate(
                        name = name,
                        side = b.field("side")?.trim(),
                        buildCost = b.field("buildcost")?.let { parseLeadingLong(it).toInt() } ?: 0,
                        buildTimeTicks = msecToTicks(buildTimeMs),
                        energyProduction =
                            b.field("energyproduction")?.let { parseLeadingLong(it).toInt() } ?: 0,
                        energyBonus =
                            b.field("energybonus")?.let { parseLeadingLong(it).toInt() } ?: 0,
                        geometryMinorRadiusMilli =
                            b.field("geometryminorradius")?.let { parseMilli(it) },
                        geometryShape = b.field("geometry")?.trim()?.takeIf { it.isNotEmpty() },
                        repairPercentPerSecondTenThousandths = repairPct,
                        maxHealthMilli = maxHealth,
                        kindOf = b.field("kindof")
                            ?.let { splitOnWhitespace(it) }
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
                            ?.takeIf { it.isNotEmpty() },
                        immortal = immortal,
                        superweapon = superweapon,
                        energyUpgradeName = energyUpgradeName,
                        refundValue =
                            b.field("refundvalue")?.let { parseLeadingLong(it).toInt() } ?: 0
                    )
                }
            }
            notes += "object blocks parsed: $objectBlocks; distinct templates: ${objects.size}"

            // ---- Slice 29: resolve the General's powers collected
            // above (the census + rules live in
            // slice29-ocl-census.md). Each module's base OCL and every
            // UpgradeOCL variant resolve independently; a variant that
            // cannot be expressed refuses the WHOLE power by name —
            // a partially-modelled power would be a fake success. A
            // module whose power the carrier already resolves as its
            // structure superweapon is skipped (the slice-20 path owns
            // it: the scud/nuke launchers and missiles carry such
            // modules, and they are not General's powers). ----
            fun gpWeapon(name: String): WeaponStats? = weapons[name.lowercase()]

            fun gpMultiBomb(payloadName: String, count: Int) = OclResolution(
                null,
                "payload $payloadName x$count falls as a scattered stick along the delivery " +
                    "run (DropVariance) — the kernel has no delivery-run scatter model"
            )

            fun gpResolveDeliverPayload(child: IniBlock): OclResolution {
                val transport = child.field("transport")?.trim()?.takeIf { it.isNotEmpty() }
                if (child.field("visiblepayloadtemplatename") != null ||
                    child.field("strafingweaponslot") != null
                ) {
                    return OclResolution(
                        null,
                        "delivered by a strafing formation (FormationSize=" +
                            "${child.field("formationsize")?.trim() ?: "1"}, " +
                            "VisiblePayloadTemplateName=" +
                            "${child.field("visiblepayloadtemplatename")?.trim() ?: "none"}) — " +
                            "the delivery aircraft's own fire is part of the payload and the " +
                            "kernel has no aircraft strafe/formation behaviour"
                    )
                }
                val payloadField = child.field("payload")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return OclResolution(null, "the DeliverPayload names no Payload")
                val tok = splitOnWhitespace(payloadField)
                val payloadName = tok[0]
                val count = tok.getOrNull(1)?.toIntOrNull() ?: 1
                val payloadKey = payloadName.lowercase()
                val mods = objectModuleClasses[payloadKey] ?: emptySet()
                if ("leafletdropbehavior" in mods) {
                    return OclResolution(
                        null,
                        "payload $payloadName's only effect is LeafletDropBehavior (disable " +
                            "enemy units in an area for a duration) — the kernel has no " +
                            "disabled status"
                    )
                }
                if ("generateminefieldbehavior" in mods) {
                    return OclResolution(
                        null,
                        "payload $payloadName carries GenerateMinefieldBehavior — the kernel " +
                            "has no minefield model"
                    )
                }
                // The detonation chains apply only to PROJECTILE
                // payloads: a delivered live unit may also carry a
                // death weapon (a BattleMaster's death explosion) —
                // that is its own dying, not the delivery's payload
                // effect, and must never reclassify a paradrop.
                val payloadTemplate = objects[payloadKey]
                if (payloadTemplate != null && "PROJECTILE" in payloadTemplate.kindOf) {
                    // Detonation hop 1: the payload dies firing a
                    // weapon (MOAB, AnthraxBomb, BlackMarketNuke).
                    val deathWeapon = objectDeathWeapon[payloadKey]?.let { gpWeapon(it) }
                    if (deathWeapon != null) {
                        if (count != 1) return gpMultiBomb(payloadName, count)
                        return OclResolution(
                            GeneralPowerEffect(
                                kind = GeneralPowerKind.AREA_DAMAGE,
                                transportName = transport,
                                impacts = listOf(deathWeapon to 0)
                            ),
                            null
                        )
                    }
                    // Detonation hop 2: the payload dies creating an
                    // object whose SlowDeath fires weapons (DaisyCutter).
                    val dieOclName = objectCreateObjectDieOcl[payloadKey]
                if (dieOclName != null) {
                    val dieOcl = oclBlocks[dieOclName.lowercase()]
                    val created = dieOcl?.children
                        ?.filter { it.kind.equals("CreateObject", ignoreCase = true) }
                        ?.flatMap {
                            it.field("objectnames")
                                ?.let { v -> splitOnWhitespace(v) } ?: emptyList()
                        }
                        ?: emptyList()
                    val impacts = ArrayList<Pair<WeaponStats, Int>>()
                    var chained = false
                    for (createdName in created) {
                        val sd = objectSlowDeathWeapons[createdName.lowercase()] ?: continue
                        chained = true
                        val delayTicks = msecToTicks(sd.first)
                        for ((phase, wName) in sd.second) {
                            val w = gpWeapon(wName) ?: continue
                            impacts += w to
                                if (phase == "MIDPOINT") delayTicks / 2 else delayTicks
                        }
                    }
                    if (chained && impacts.isNotEmpty()) {
                        if (count != 1) return gpMultiBomb(payloadName, count)
                        return OclResolution(
                            GeneralPowerEffect(
                                kind = GeneralPowerKind.AREA_DAMAGE,
                                transportName = transport,
                                impacts = impacts
                            ),
                            null
                        )
                    }
                    return OclResolution(
                        null,
                        "payload $payloadName's death chain (CreateObjectDie -> $dieOclName) " +
                            "resolves no detonation weapon — its effect is not area damage " +
                            "the kernel can express"
                    )
                    }
                }
                // Spawnable-unit payload (paradrop): a real template
                // with a body — and never a projectile (a missile
                // that resolves no detonation chain is a refusal,
                // not a unit to place on the ground).
                if (payloadTemplate != null && "PROJECTILE" !in payloadTemplate.kindOf &&
                    payloadTemplate.maxHealthMilli != null
                ) {
                    return OclResolution(
                        GeneralPowerEffect(
                            kind = GeneralPowerKind.SPAWN_UNITS,
                            transportName = transport,
                            spawns = listOf(payloadTemplate.name to count)
                        ),
                        null
                    )
                }
                val fireFlag = child.field("fireweapon")?.trim()
                    .equals("Yes", ignoreCase = true)
                return OclResolution(
                    null,
                    if (fireFlag) {
                        "the transport fires its own weapon during delivery " +
                            "(FireWeapon = Yes) and payload $payloadName resolves no " +
                            "detonation weapon — the kernel has no aircraft " +
                            "delivery-fire behaviour"
                    } else {
                        "payload $payloadName resolves no detonation weapon and is not a " +
                            "spawnable unit"
                    }
                )
            }

            fun gpResolveCreateObject(child: IniBlock): OclResolution {
                val names = child.field("objectnames")
                    ?.let { splitOnWhitespace(it) } ?: emptyList()
                if (names.isEmpty()) {
                    return OclResolution(null, "the CreateObject names no ObjectNames")
                }
                val count = child.field("count")?.let { parseLeadingLong(it).toInt() } ?: 1
                var heal: GeneralPowerEffect? = null
                val spawns = ArrayList<Pair<String, Int>>()
                for (objName in names) {
                    val key = objName.lowercase()
                    val burst = objectAutoHealBurst[key]
                    if (burst != null) {
                        heal = GeneralPowerEffect(
                            kind = GeneralPowerKind.AREA_HEAL,
                            healAmountMilli = burst.first,
                            healRadiusMilli = burst.second,
                            healKindOf = burst.third
                        )
                        continue
                    }
                    val t = objects[key]
                        ?: return OclResolution(null, "creates unknown object $objName")
                    val mods = objectModuleClasses[key] ?: emptySet()
                    when {
                        "tunnelcontain" in mods -> return OclResolution(
                            null,
                            "creates $objName, a tunnel-network structure (TunnelContain) — " +
                                "tunnel-network transit is not modeled in the kernel"
                        )
                        "weaponbonusupdate" in mods -> return OclResolution(
                            null,
                            "creates $objName, a weapon-bonus marker (WeaponBonusUpdate) — " +
                                "the kernel has no buff model"
                        )
                        "grantstealthbehavior" in mods -> return OclResolution(
                            null,
                            "creates $objName, a stealth-granting marker " +
                                "(GrantStealthBehavior) — the kernel has no stealth model"
                        )
                        ("dynamicshroudclearingrangeupdate" in mods ||
                            "stealthdetectorupdate" in mods) &&
                            t.weapon == null && t.speedMilliPerSec <= 0L ->
                            return OclResolution(
                                null,
                                "creates $objName, a sensor whose only effects are shroud " +
                                    "clearing and stealth detection — the kernel has no " +
                                    "shroud or stealth model"
                            )
                        "STRUCTURE" in t.kindOf -> return OclResolution(
                            null,
                            "creates $objName, a structure — General's powers do not place " +
                                "structures in the kernel"
                        )
                        t.weapon == null && t.speedMilliPerSec <= 0L ->
                            return OclResolution(
                                null,
                                "creates $objName, an unarmed immobile object with no " +
                                    "kernel function"
                            )
                        else -> spawns += t.name to count
                    }
                }
                if (heal != null) {
                    if (spawns.isNotEmpty()) {
                        return OclResolution(
                            null,
                            "mixes a repair marker with unit creation — not modeled"
                        )
                    }
                    return OclResolution(heal, null)
                }
                if (spawns.isEmpty()) {
                    return OclResolution(null, "creates nothing the kernel can express")
                }
                return OclResolution(
                    GeneralPowerEffect(kind = GeneralPowerKind.SPAWN_UNITS, spawns = spawns),
                    null
                )
            }

            fun gpMergeEffects(a: GeneralPowerEffect, b: GeneralPowerEffect):
                GeneralPowerEffect? {
                if (a.kind != b.kind) return null
                if (a.transportName != null && b.transportName != null &&
                    !a.transportName.equals(b.transportName, ignoreCase = true)
                ) {
                    return null
                }
                val transport = a.transportName ?: b.transportName
                return when (a.kind) {
                    GeneralPowerKind.AREA_DAMAGE -> a.copy(
                        transportName = transport, impacts = a.impacts + b.impacts
                    )
                    GeneralPowerKind.SPAWN_UNITS -> a.copy(
                        transportName = transport, spawns = a.spawns + b.spawns
                    )
                    GeneralPowerKind.AREA_HEAL -> null
                }
            }

            fun gpResolveOcl(oclName: String): OclResolution {
                val ocl = oclBlocks[oclName.lowercase()]
                    ?: return OclResolution(
                        null,
                        "its ObjectCreationList $oclName is not in the loaded data"
                    )
                if (ocl.children.any { it.kind.equals("Attack", ignoreCase = true) } ||
                    ocl.children.any { it.kind.equals("FireWeapon", ignoreCase = true) }
                ) {
                    return OclResolution(
                        null,
                        "its ObjectCreationList $oclName uses the Attack/FireWeapon pattern — " +
                            "that is the structure-superweapon pattern (slice 20), not a " +
                            "General's power delivered from a command center"
                    )
                }
                var merged: GeneralPowerEffect? = null
                for (child in ocl.children) {
                    val r = when {
                        child.kind.equals("DeliverPayload", ignoreCase = true) ->
                            gpResolveDeliverPayload(child)
                        child.kind.equals("CreateObject", ignoreCase = true) ->
                            gpResolveCreateObject(child)
                        else -> continue
                    }
                    if (r.effect == null) return r
                    val e = r.effect
                    merged = if (merged == null) {
                        e
                    } else {
                        gpMergeEffects(merged, e)
                            ?: return OclResolution(
                                null,
                                "its ObjectCreationList $oclName mixes payload kinds the " +
                                    "kernel cannot combine"
                            )
                    }
                }
                return if (merged != null) {
                    OclResolution(merged, null)
                } else {
                    OclResolution(
                        null,
                        "its ObjectCreationList $oclName contains no DeliverPayload/" +
                            "CreateObject the kernel can express"
                    )
                }
            }

            var gpResolvedCount = 0
            var gpRefusedCount = 0
            for ((objKey, modules) in generalPowerRaw) {
                val template = objects[objKey] ?: continue
                val specs = ArrayList<GeneralPowerSpec>()
                val refusals = LinkedHashMap<String, String>()
                generalPowerRawRefusals[objKey]?.let { refusals.putAll(it) }
                for ((_, raw) in modules) {
                    if (template.superweapon?.powerName
                            ?.equals(raw.powerName, ignoreCase = true) == true
                    ) {
                        continue
                    }
                    val stats = specialPowerStats[raw.powerName.lowercase()]
                    if (stats == null) {
                        refusals.putIfAbsent(
                            raw.powerName,
                            "its SpecialPower template ${raw.powerName} is not in the " +
                                "loaded data"
                        )
                        continue
                    }
                    if (raw.baseOclName == null) {
                        refusals.putIfAbsent(
                            raw.powerName,
                            "its OCLSpecialPower module names no OCL"
                        )
                        continue
                    }
                    val variants = ArrayList<GeneralPowerVariant>()
                    var refusal: String? = null
                    val base = gpResolveOcl(raw.baseOclName)
                    if (base.effect == null) {
                        refusal = base.refusal
                    } else {
                        variants += GeneralPowerVariant(null, base.effect)
                        for ((science, oclName) in raw.upgradeOcls) {
                            val r = gpResolveOcl(oclName)
                            if (r.effect == null) {
                                refusal = r.refusal
                                break
                            }
                            variants += GeneralPowerVariant(science, r.effect)
                        }
                    }
                    if (refusal != null) {
                        refusals.putIfAbsent(raw.powerName, refusal)
                        continue
                    }
                    specs += GeneralPowerSpec(
                        powerName = stats.name,
                        requiredScience = stats.requiredScience,
                        reloadTicks = msecToTicks(stats.reloadMs),
                        createAtEdgeNearSource =
                            raw.createLocation == "CREATE_AT_EDGE_NEAR_SOURCE",
                        variants = variants
                    )
                }
                if (specs.isNotEmpty() || refusals.isNotEmpty()) {
                    objects[objKey] = template.copy(
                        generalPowers = specs,
                        generalPowerRefusals = refusals
                    )
                    gpResolvedCount += specs.size
                    gpRefusedCount += refusals.size
                }
            }
            if (gpResolvedCount + gpRefusedCount > 0) {
                notes += "general powers resolved: $gpResolvedCount; " +
                    "refused by name: $gpRefusedCount"
            }

            // ---- GameData.ini: economy + slice-17 build/power constants
            // (searched across blocks, like the cash fields). Speed
            // factors are stored as reals (0.5 / 0.8 / 1.0): parseMilli
            // gives thousandths, x10 makes ten-thousandths. Absent
            // fields keep the measured retail defaults declared on
            // TemplateDb itself. ----
            var cash = 0
            var perBox = 0
            var minLowSpeed = 5_000
            var maxLowSpeed = 8_000
            var lowPenalty = 10_000
            var buildSpeed = 1_000L
            var edgeDist = 30_000L
            var heightVar = 10_000L
            var supplyBorder = 20_000L
            var sellPct = 5_000
            gameDataDoc?.blocks?.forEach { b ->
                b.field("defaultstartingcash")?.let { cash = parseLeadingLong(it).toInt() }
                b.field("valuepersupplybox")?.let { perBox = parseLeadingLong(it).toInt() }
                b.field("sellpercentage")?.let { sellPct = parsePercentTenThousandths(it) }
                b.field("minlowenergyproductionspeed")?.let { minLowSpeed = (parseMilli(it) * 10).toInt() }
                b.field("maxlowenergyproductionspeed")?.let { maxLowSpeed = (parseMilli(it) * 10).toInt() }
                b.field("lowenergypenaltymodifier")?.let { lowPenalty = (parseMilli(it) * 10).toInt() }
                b.field("buildspeed")?.let { buildSpeed = parseMilli(it) }
                b.field("mindistfromedgeofmapforbuild")?.let { edgeDist = parseMilli(it) }
                b.field("allowedheightvariationforbuilding")?.let { heightVar = parseMilli(it) }
                b.field("supplybuildborder")?.let { supplyBorder = parseMilli(it) }
            }

            // ---- Slice 28: the Science.ini catalog (PURCHASE_SCIENCE).
            // Fields verbatim; a lone "None" prerequisite token reads
            // as no prerequisites, exactly as the file uses it. ----
            val sciences = LinkedHashMap<String, ScienceStats>()
            scienceDoc?.blocks("Science")?.forEach { b ->
                val n = b.name ?: return@forEach
                val prereqs = b.field("prerequisitesciences")
                    ?.let { splitOnWhitespace(it) }
                    ?.filter { !it.equals("None", ignoreCase = true) }
                    ?: emptyList()
                sciences[n.lowercase()] = ScienceStats(
                    name = n,
                    purchasePointCost =
                        b.field("sciencepurchasepointcost")?.let { parseLeadingLong(it).toInt() } ?: 0,
                    prerequisites = prereqs,
                    grantable = b.field("isgrantable")?.trim()?.equals("Yes", ignoreCase = true) == true
                )
            }
            if (sciences.isNotEmpty()) {
                notes += "science catalog: ${sciences.size} sciences, " +
                    "${sciences.values.count { it.purchasePointCost > 0 }} purchasable"
            }

            // ---- Production graph: Object.CommandSet -> CommandSet slots
            // (numeric field keys, ascending) -> CommandButton blocks,
            // keeping only Command = UNIT_BUILD buttons and resolving
            // their Object field against the loaded templates. Later
            // button documents override earlier ones by name ("last
            // definition wins", as with objects). ----
            val graphs = run {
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
                val byBuilder = LinkedHashMap<String, List<String>>()
                val byStructure = LinkedHashMap<String, MutableList<String>>()
                for ((_, t) in objects) {
                    val csName = t.commandSetName ?: continue
                    val slotButtons = sets[csName.lowercase()] ?: continue
                    val products = ArrayList<String>()
                    val structures = ArrayList<String>()
                    for (btnName in slotButtons) {
                        val (cmd, objName) = buttons[btnName.lowercase()] ?: continue
                        val target = objName?.let { objects[it.lowercase()] } ?: continue
                        if (cmd.equals("UNIT_BUILD", ignoreCase = true)) {
                            if (target.name !in products) products += target.name
                        } else if (cmd.equals("DOZER_CONSTRUCT", ignoreCase = true) && target.isStructure) {
                            if (target.name !in structures) structures += target.name
                        }
                    }
                    if (products.isNotEmpty()) {
                        byFactory[t.name] = products
                        for (p in products) byProduct.getOrPut(p) { ArrayList() } += t.name
                    }
                    if (structures.isNotEmpty()) {
                        byBuilder[t.name] = structures
                        for (s in structures) byStructure.getOrPut(s) { ArrayList() } += t.name
                    }
                }
                if (byFactory.isNotEmpty()) {
                    notes += "production graph: ${byFactory.size} producer templates, " +
                        "${byProduct.size} distinct products (CommandSet -> UNIT_BUILD button chain)"
                }
                if (byBuilder.isNotEmpty()) {
                    notes += "construction graph: ${byBuilder.size} builder templates, " +
                        "${byStructure.size} distinct structures (CommandSet -> DOZER_CONSTRUCT button chain)"
                }
                ProductionGraph(byFactory, byProduct) to ConstructionGraph(byBuilder, byStructure)
            }

            // ---- Slice 20: the research graph — the Upgrade.ini
            // catalog, per-set contents (products with the exact
            // production-graph rules + research options from the
            // upgrade buttons) and the CommandSetUpgrade swaps
            // captured in the object loop. ----
            val research = run {
                val catalog = LinkedHashMap<String, UpgradeStats>()
                upgradeDoc?.blocks("Upgrade")?.forEach { b ->
                    val n = b.name ?: return@forEach
                    catalog[n.lowercase()] = UpgradeStats(
                        name = n,
                        declaredType = b.field("type")?.trim()?.takeIf { it.isNotEmpty() },
                        buildCost = b.field("buildcost")?.let { parseLeadingLong(it).toInt() } ?: 0,
                        buildTimeTicks = msecToTicks(
                            b.field("buildtime")?.let { parseMilli(it) } ?: 0L
                        )
                    )
                }
                val buttons = LinkedHashMap<String, Triple<String, String?, String?>>()
                for (doc in commandButtonDocs) {
                    for (b in doc.blocks("CommandButton")) {
                        val n = b.name ?: continue
                        buttons[n.lowercase()] = Triple(
                            b.field("command")?.trim() ?: "",
                            b.field("object")?.trim(),
                            b.field("upgrade")?.trim()
                        )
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
                val contents = LinkedHashMap<String, Pair<List<String>, List<ResearchOption>>>()
                for ((setName, slotButtons) in sets) {
                    val products = ArrayList<String>()
                    val options = ArrayList<ResearchOption>()
                    val seenOptions = HashSet<String>()
                    for (btnName in slotButtons) {
                        val (cmd, objName, upgName) = buttons[btnName.lowercase()] ?: continue
                        if (cmd.equals("UNIT_BUILD", ignoreCase = true)) {
                            val target = objName?.let { objects[it.lowercase()] } ?: continue
                            if (target.name !in products) products += target.name
                        } else if (cmd.equals("PLAYER_UPGRADE", ignoreCase = true) ||
                            cmd.equals("OBJECT_UPGRADE", ignoreCase = true)
                        ) {
                            val upg = upgName?.let { catalog[it.lowercase()] } ?: continue
                            if (!seenOptions.add(upg.name.lowercase())) continue
                            options += ResearchOption(
                                upg.name,
                                if (cmd.equals("PLAYER_UPGRADE", ignoreCase = true)) {
                                    ResearchScope.PLAYER
                                } else {
                                    ResearchScope.OBJECT
                                }
                            )
                        }
                    }
                    if (products.isNotEmpty() || options.isNotEmpty()) {
                        contents[setName] = products to options
                    }
                }
                val baseSets = LinkedHashMap<String, String>()
                for ((key, t) in objects) {
                    t.commandSetName?.let { baseSets[key] = it.lowercase() }
                }
                if (catalog.isNotEmpty()) {
                    notes += "research graph: ${catalog.size} upgrades, " +
                        "${contents.values.sumOf { it.second.size }} research options across " +
                        "${contents.size} command sets, ${swapsRaw.values.sumOf { it.size }} command-set swaps"
                }
                val swResolved = LinkedHashMap<String, List<Pair<String, String>>>()
                for ((obj, swaps) in swapsRaw) {
                    swResolved[obj] = swaps.map { (trig, set) -> trig to set.lowercase() }
                }
                ResearchGraph(catalog, contents, swResolved, baseSets)
            }
            val swCount = objects.values.count { it.superweapon != null }
            if (swCount > 0) notes += "superweapon specs resolved: $swCount"

            return TemplateDb(
                objects, weapons, armors, locomotors, cash, perBox, notes,
                graphs.first, graphs.second, research,
                minLowSpeed, maxLowSpeed, lowPenalty, buildSpeed, edgeDist, heightVar, supplyBorder,
                sciences, sellPct, specialPowerStats
            )
        }

        /**
         * Load the whole database from an extracted-INI directory (the
         * `out/extract` layout: files named `Data_INI_*.ini`). The Default
         * object file is applied first, then the Object family in file-name
         * order, mirroring the base-then-faction layering of the archives.
         *
         * Slice 21: when [patch] (the Community Patch layer) is present it
         * applies OVER the retail documents — button documents append
         * after the retail ones (last definition wins by name), Object
         * blocks are composed over the retail ones with engine
         * semantics ([mergeObjectBlocks]: the patch's object files are
         * partial overrides), command-set documents merge over the
         * retail set document, and each single-document role takes the
         * patch's document when the layer carries one with content.
         * A null [patch] reproduces the retail load bit-for-bit.
         */
        fun load(extractDir: File, patch: IniPatchLayer? = null): TemplateDb {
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

            val baseCommandSetDoc =
                pick { it.equals("Data_INI_CommandSet.ini", ignoreCase = true) }?.let { parseFile(it) }

            return assemble(objectDocs, buttonDocs, baseCommandSetDoc, patch) { name ->
                pick { it.equals(name, ignoreCase = true) }?.let { parseFile(it) }
            }
        }

        /**
         * Slice 26 (old-port adoption 3): the same load as
         * [load] from an extracted directory, but reading the INI
         * entries directly from the INI archive's bytes — the
         * RAMFile pattern of the original engine (one seek + one
         * full read per entry, parse from memory), with no
         * extract-to-disk roundabout in the load path. Entry names
         * are matched by their extract-flattened form (the same
         * `Data_INI_*.ini` names the directory layout uses), in the
         * same order, so the assembled database is identical to the
         * directory load over the same data (proven by test).
         */
        fun loadFromArchive(inizh: BigSource, patch: IniPatchLayer? = null): TemplateDb {
            fun flat(name: String): String = name.replace('\\', '_').replace('/', '_')
            val iniEntries = inizh.entries
                .filter { it.name.endsWith(".ini", ignoreCase = true) }
                .sortedBy { flat(it.name) }
            fun docOf(entry: BigEntry): IniDocument = IniParser.parse(inizh.extract(entry))
            fun byName(name: String): IniDocument? =
                iniEntries.firstOrNull { flat(it.name).equals(name, ignoreCase = true) }
                    ?.let { docOf(it) }

            val objectDocs = mutableListOf<IniDocument>()
            byName("Data_INI_Default_Object.ini")?.let { objectDocs += it }
            iniEntries.filter { flat(it.name).startsWith("Data_INI_Object", ignoreCase = true) }
                .forEach { objectDocs += docOf(it) }

            val buttonDocs = mutableListOf<IniDocument>()
            byName("Data_INI_Default_CommandButton.ini")?.let { buttonDocs += it }
            byName("Data_INI_CommandButton.ini")?.let { buttonDocs += it }

            return assemble(objectDocs, buttonDocs, byName("Data_INI_CommandSet.ini"), patch) { name ->
                byName(name)
            }
        }

        /** The layering + resolution both load routes share. */
        private fun assemble(
            objectDocs: MutableList<IniDocument>,
            buttonDocs: MutableList<IniDocument>,
            baseCommandSetDoc: IniDocument?,
            patch: IniPatchLayer?,
            roleDoc: (String) -> IniDocument?
        ): TemplateDb {

            if (patch != null) {
                buttonDocs += patch.commandButtonDocs
            }
            // Slice 21: with a patch layer present, Object blocks are
            // composed with engine semantics ([mergeObjectBlocks]) —
            // the patch's files are partial overrides (some carry only
            // Draw modules), so wholesale replacement would hollow out
            // every partially-redefined template. Without a patch the
            // documents pass through exactly as before.
            val finalObjectDocs: List<IniDocument> = if (patch == null) {
                objectDocs
            } else {
                val allBlocks = (objectDocs + patch.objectDocs).flatMap { it.blocks }
                listOf(IniDocument(mergeObjectBlocks(allBlocks), emptyMap()))
            }
            val commandSetDoc = when {
                patch == null || patch.commandSetDocs.isEmpty() -> baseCommandSetDoc
                baseCommandSetDoc == null -> IniPatchLayer.merged(patch.commandSetDocs)
                else -> IniPatchLayer.merged(listOf(baseCommandSetDoc) + patch.commandSetDocs)
            }

            return fromDocuments(
                objectDocs = finalObjectDocs,
                weaponDoc = patch?.weaponDoc ?: roleDoc("Data_INI_Weapon.ini"),
                armorDoc = patch?.armorDoc ?: roleDoc("Data_INI_Armor.ini"),
                locomotorDoc = patch?.locomotorDoc ?: roleDoc("Data_INI_Locomotor.ini"),
                gameDataDoc = patch?.gameDataDoc ?: roleDoc("Data_INI_GameData.ini"),
                commandSetDoc = commandSetDoc,
                commandButtonDocs = buttonDocs,
                specialPowerDoc = patch?.specialPowerDoc ?: roleDoc("Data_INI_SpecialPower.ini"),
                objectCreationListDoc = patch?.objectCreationListDoc ?: roleDoc("Data_INI_ObjectCreationList.ini"),
                upgradeDoc = patch?.upgradeDoc ?: roleDoc("Data_INI_Upgrade.ini"),
                scienceDoc = patch?.scienceDoc ?: roleDoc("Data_INI_Science.ini")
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
