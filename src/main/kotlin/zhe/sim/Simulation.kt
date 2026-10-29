package zhe.sim

import java.security.MessageDigest
import kotlin.math.abs

/** Minimum BASE ticks between two (re)plans of one entity (goal-change and dynamic replans); rescaled to the sim's rate. */
private const val REPLAN_MIN_TICKS = 10

/**
 * How far (in cells) a blocked goal may be adjusted to a passable
 * neighbour cell. Slice 20, census-grounded: a placed structure
 * blocks a footprint disc of (radius / cell + 1) cells — the
 * AmericaSupplyCenter (radius 52 units) blocks ~6 cells, the
 * largest faction structure (AmericaAirfield, radius 112) ~12 —
 * while this radius was 2, so EVERY plan whose goal was a large
 * structure's centre failed structurally (62,382 of 75,091
 * PathFailed events in one measured BuildProbe trace targeted a
 * single supply centre no unit could ever plan to; structure kills
 * in earlier slices happened by chase-adjacent proximity fire in
 * spite of it). 16 covers every faction footprint plus an
 * adjacent-structure margin; scenery landmarks with radius > 160
 * units stay unadjustable — their centres are genuinely
 * unstandable, and plans to them fail honestly.
 */
private const val GOAL_ADJUST_RADIUS = 16

/** How far (in cells) a factory's production door search reaches for a passable spawn cell. */
private const val FACTORY_SPAWN_SEARCH_RADIUS = 4

/** Sim parameter (not a template stat): rally standoff beyond a factory's radius for produced units. */
private const val RALLY_STANDOFF_MILLI = 25_000L

/** Sim parameter (slice 17, not a template stat): how far beyond the two body circles a builder may stand and still work on a site. */
private const val BUILD_REACH_MILLI = 5_000L

/** Sim parameter (slice 17, not a template stat): standoff beyond the two body circles for a builder's approach point at a site. */
private const val BUILD_APPROACH_STANDOFF_MILLI = 2_000L

/**
 * Sim parameter (slice 20, not a template stat): base ticks without
 * PROGRESS toward the final point of a movement leg after which the
 * leg counts as ARRIVED. Measured root cause (slice-18 probe traces):
 * a leg used to complete only within one tick's step of the exact
 * point (~0.67 units for a 20 u/s unit), while the separation pass
 * displaces crowded units by whole body radii per application — so
 * 199 of 201 units in a crowd sat in MoveTo forever, never Idle,
 * never staged. A radius rule cannot fix that (a unit stuck behind
 * one row of bodies sits a full body diameter from the point, and a
 * tolerance that large would break the builder approach precision
 * the construction system depends on); the measured mechanism is a
 * closing rate: inside [ARRIVAL_ZONE_MILLI] of the destination, a
 * unit that closes at under a quarter of its free speed for a whole
 * window is as arrived as the crowd lets it be (the slice-20
 * reduction measured the jam's net closing at ≈3% of free speed).
 * 150 base ticks = 5 s.
 */
private const val ARRIVAL_STALL_BASE_TICKS = 150

/**
 * Sim parameter (slice 20): radius around a move order's destination
 * inside which the arrival rule applies — 100 units. The jam forms
 * within a few body diameters of the point (census median body
 * radius 14 units); 100 covers the goal cell plus the packed ring
 * around it, while a unit still 100+ units out never triggers it.
 */
private const val ARRIVAL_ZONE_MILLI = 100_000L

/**
 * Sim parameter (slice 20): chase progress counts only when the
 * best-so-far distance to the chased enemy improves by at least
 * this much (0.5 units) — sub-epsilon creep and separation shuffle
 * do not reset the drop clock of [CHASE_DROP_BASE_TICKS]. (The
 * arrival rule uses a windowed closing-rate bar instead; see
 * [ARRIVAL_STALL_BASE_TICKS].)
 */
private const val PROGRESS_EPSILON_MILLI = 500L

/**
 * Sim parameter (slice 20, not a template stat): base ticks without
 * progress toward a chased enemy after which an attack-move drops
 * that enemy for the rest of the order and falls back to its
 * destination. Measured root cause (slice-18 probe traces): a unit
 * chasing an unreachable neutral (its plan adjusts into a blocked
 * footprint and fails) re-planned to it forever, frozen 95+ units
 * out for 1000+ ticks. 90 base ticks = 3 s.
 */
private const val CHASE_DROP_BASE_TICKS = 90

/**
 * Sim parameter (slice 20): base ticks a chase's plan may keep
 * failing (the enemy stands where no path reaches — a blocked
 * pocket) before the chase is dropped for the rest of the order.
 * Plan attempts are throttled to one per 15 base ticks, so 45 base
 * ticks ≈ three consecutive failed attempts. Unlike the
 * no-progress drop, this one has no siege exemption: a target no
 * path can reach is unreachable however close to the destination
 * it stands.
 */
private const val CHASE_FAIL_BASE_TICKS = 45

/**
 * Sim parameter (slice 28, not a template stat): how close to its
 * guard anchor a guarding unit counts as "back on post" — it
 * returns toward the anchor until it stands within its own body
 * radius plus this margin (5 units, the slice-17 builder reach),
 * then holds. The engagement radius itself is NOT a sim
 * parameter: it is the unit's own VisionRange from the data (see
 * [Order.GuardTo]).
 */
private const val GUARD_RETURN_MARGIN_MILLI = 5_000L

/**
 * Stage-3 simulation kernel: a fixed-step, fully deterministic world of
 * entities built from the real INI templates.
 *
 * Determinism contract: integer math only (milli-unit positions/health,
 * ten-thousandths armor), entities and projectiles always processed in id
 * order, nearest-target ties broken by lower id, no wall-clock, no RNG.
 * Running the same scripted scenario twice yields the same [digest].
 *
 * Tick structure (one step = 1/[ticksPerSecond] of a second; the
 * default rate is the retail logic frame rate — see [TICKS_PER_SECOND]
 * and the REA duration-conversion proof):
 *   1. production queues advance; finished units spawn
 *   2. entities in id order: cooldowns, target acquisition, fire, movement
 *   3. projectiles in id order: travel, arrival, damage, death
 *   4. separation pass over mobile combatants (pairs in id order)
 *
 * Slice 10: the logic rate is a constructor parameter
 * ([ticksPerSecond], 30 by default, 60 = the Generals Online patch
 * rate). Template durations are stored in base ticks and converted
 * with [rescaleTicks] exactly where the kernel consumes them
 * (production queues, weapon cooldowns, supply dwells, the replan
 * throttle); per-second speeds (locomotor, projectile) integrate
 * against the sim's own rate via the existing remainder accumulators.
 * One mechanism has no duration to rescale: the separation pass
 * applies a fixed geometric correction per application, so its
 * CADENCE is normalized instead (once per base-rate step — see
 * [separationIntervalTicks]); without that, a 60-rate match measurably
 * ran ~40% fast in game seconds, with it the same match lands within
 * ~5% of the 30-rate duration (probe-src/TickRateProbe.kt).
 * A scenario therefore plays out over the same number of SECONDS at
 * any rate — only the step granularity changes. Spatial quantities
 * (damage, radii, ranges, costs) are never rescaled. At the default
 * rate every conversion is the identity, so 30-tick behaviour (and
 * the AI-vs-AI match digest) is bit-identical to slices 1–9.
 *
 * Slice 3: armed statics (a PRIMARY weapon in the
 * template) acquire targets and fire with the same cooldown/damage/armor
 * path as mobiles, and ALL statics are targetable; projectile travel
 * segments intercept the first third party they cross (either side,
 * shooter excluded, lower id breaks ties); destroyed structures clear
 * their REASON_STRUCTURE footprint bits. A supply-haul state machine
 * runs for trucks: nearest SupplyDock/SupplyPile -> load dwell per box
 * -> return to center -> unload dwell -> cash += boxes x
 * ValuePerSupplyBox (GameData), logged as SUPPLY_DELIVERED. Without a
 * grid the kernel keeps the slice-1 straight-line movement exactly.
 *
 * Slice 4 (this version): production moves into real factory
 * structures — a per-factory serial build queue fed by
 * [enqueueFactoryProduction] against the INI-derived factory catalog
 * ([factoryProducts]); finished units spawn at the factory's edge onto
 * a passable cell and move to its rally point. Factory-produced
 * haulers join the supply loop via [startSupplyHaul]. A destroyed
 * factory loses its queue (no refunds). Players can be announced
 * eliminated ([markEliminated]) by the AI layer's match rule.
 *
 * Slice 17 (this version): construction and power. Structures can be
 * placed as construction sites ([placeConstruction]) and raised by
 * DOZER-kindOf builders (US/China dozers stay on site; GLA structures
 * self-complete after the worker initiates them), cancelled for the
 * un-built fraction of their cost, and repaired by builders at the
 * template's RepairHealthPercentPerSecond. Power is accounted per
 * player from the templates' EnergyProduction ([powerState]); with a
 * [PowerModel] present, a low-power side's production runs at the
 * GameData low-energy factor and its POWERED statics hold fire. Both
 * systems are opt-in per scenario (construction only happens through
 * the new orders; power effects only with a model), so every earlier
 * scenario — including both standing match digests — is bit-identical.
 *
 * Honest remaining simplifications (full list in README): projectiles
 * still home on a clear path and fizzle if the target dies first,
 * supply sources are inexhaustible, projectile flight is a straight
 * segment (no ballistic arcs), no experience/upgrades/scripts.
 */
sealed interface SimEvent {
    fun serialize(): String

    data class Fire(val tick: Int, val shooterId: Int, val targetId: Int, val weaponName: String) : SimEvent {
        override fun serialize() = "FIRE t=$tick shooter=$shooterId target=$targetId weapon=$weaponName"
    }

    data class Damage(
        val tick: Int, val targetId: Int, val amountMilli: Long,
        val multiplierTenThousandths: Int, val damageType: String,
        val healthAfterMilli: Long
    ) : SimEvent {
        override fun serialize() =
            "DAMAGE t=$tick target=$targetId amount=$amountMilli mult=$multiplierTenThousandths type=$damageType hpAfter=$healthAfterMilli"
    }

    data class Death(val tick: Int, val entityId: Int, val templateName: String, val ownerId: Int) : SimEvent {
        override fun serialize() = "DEATH t=$tick entity=$entityId template=$templateName owner=$ownerId"
    }

    data class Spawn(val tick: Int, val entityId: Int, val templateName: String, val ownerId: Int, val produced: Boolean) : SimEvent {
        override fun serialize() =
            "SPAWN t=$tick entity=$entityId template=$templateName owner=$ownerId produced=$produced"
    }

    data class ProduceStart(val tick: Int, val playerId: Int, val templateName: String, val cost: Int) : SimEvent {
        override fun serialize() = "PRODUCE t=$tick player=$playerId template=$templateName cost=$cost"
    }

    data class ProduceRejected(val tick: Int, val playerId: Int, val templateName: String, val cost: Int, val cash: Int) : SimEvent {
        override fun serialize() =
            "PRODUCE_REJECTED t=$tick player=$playerId template=$templateName cost=$cost cash=$cash"
    }

    /** A movement order found no route to its goal; the entity stops (its order is cleared). */
    data class PathFailed(val tick: Int, val entityId: Int, val goalXMilli: Long, val goalYMilli: Long) : SimEvent {
        override fun serialize() = "PATH_FAILED t=$tick entity=$entityId goal=$goalXMilli,$goalYMilli"
    }

    /**
     * A projectile's travel segment intersected a third party before
     * reaching its intended target: the third party takes the full impact
     * (and the splash then centres on it).
     */
    data class Intercept(val tick: Int, val shooterId: Int, val victimId: Int, val intendedTargetId: Int) : SimEvent {
        override fun serialize() =
            "INTERCEPT t=$tick shooter=$shooterId victim=$victimId intended=$intendedTargetId"
    }

    /** A supply truck finished unloading at its center: the player is paid boxes x ValuePerSupplyBox. */
    data class SupplyDelivered(val tick: Int, val playerId: Int, val truckId: Int, val boxes: Int, val cash: Int) : SimEvent {
        override fun serialize() =
            "SUPPLY_DELIVERED t=$tick player=$playerId truck=$truckId boxes=$boxes cash=$cash"
    }

    /** A factory structure accepted a production order (slice 4): cost already deducted from the player. */
    data class FactoryProduceStart(val tick: Int, val factoryId: Int, val playerId: Int, val templateName: String, val cost: Int) : SimEvent {
        override fun serialize() =
            "FACTORY_PRODUCE t=$tick factory=$factoryId player=$playerId template=$templateName cost=$cost"
    }

    /** A player lost its last structure and unit (slice 4 match rule, announced once per player). */
    data class Eliminated(val tick: Int, val playerId: Int) : SimEvent {
        override fun serialize() = "ELIMINATED t=$tick player=$playerId"
    }

    /** A builder placed a structure's foundation (slice 17): full BuildCost already deducted. */
    data class ConstructionPlaced(
        val tick: Int, val siteId: Int, val playerId: Int, val templateName: String, val cost: Int
    ) : SimEvent {
        override fun serialize() =
            "CONSTRUCTION_PLACED t=$tick site=$siteId player=$playerId template=$templateName cost=$cost"
    }

    /** A structure under construction reached full progress (slice 17): it is now a normal structure. */
    data class ConstructionCompleted(val tick: Int, val siteId: Int, val playerId: Int, val templateName: String) : SimEvent {
        override fun serialize() =
            "CONSTRUCTION_COMPLETED t=$tick site=$siteId player=$playerId template=$templateName"
    }

    /** A superweapon structure's charge reached full (slice 20): it may now be launched. */
    data class SuperweaponCharged(val tick: Int, val structureId: Int, val playerId: Int, val powerName: String) : SimEvent {
        override fun serialize() = "SW_CHARGED t=$tick structure=$structureId player=$playerId power=$powerName"
    }

    /** A superweapon was launched at a target point (slice 20): its impacts are scheduled. */
    data class SuperweaponLaunched(
        val tick: Int, val structureId: Int, val playerId: Int, val powerName: String,
        val xMilli: Long, val yMilli: Long
    ) : SimEvent {
        override fun serialize() =
            "SW_LAUNCHED t=$tick structure=$structureId player=$playerId power=$powerName at=$xMilli,$yMilli"
    }

    /** A General's power finished charging for its player (slice 29). */
    data class GeneralPowerCharged(val tick: Int, val playerId: Int, val powerName: String) : SimEvent {
        override fun serialize() = "GP_CHARGED t=$tick player=$playerId power=$powerName"
    }

    /** A General's power was launched from a carrier structure (slice 29): its effect is applied or scheduled. */
    data class GeneralPowerLaunched(
        val tick: Int, val sourceId: Int, val playerId: Int, val powerName: String,
        val xMilli: Long, val yMilli: Long
    ) : SimEvent {
        override fun serialize() =
            "GP_LAUNCHED t=$tick source=$sourceId player=$playerId power=$powerName at=$xMilli,$yMilli"
    }

    /** A factory accepted a research order (slice 20): cost already deducted. */
    data class ResearchStarted(
        val tick: Int, val factoryId: Int, val playerId: Int, val upgradeName: String, val cost: Int
    ) : SimEvent {
        override fun serialize() =
            "RESEARCH_STARTED t=$tick factory=$factoryId player=$playerId upgrade=$upgradeName cost=$cost"
    }

    /** A research item completed (slice 20): the upgrade is now in force for its scope. */
    data class ResearchCompleted(
        val tick: Int, val factoryId: Int, val playerId: Int, val upgradeName: String, val scope: String
    ) : SimEvent {
        override fun serialize() =
            "RESEARCH_COMPLETED t=$tick factory=$factoryId player=$playerId upgrade=$upgradeName scope=$scope"
    }

    /**
     * A construction site was cancelled by its owner (slice 17): the
     * refund is the un-built fraction of the BuildCost,
     * cost x (total - done) / total — see [Simulation.cancelConstruction].
     */
    data class ConstructionCancelled(
        val tick: Int, val siteId: Int, val playerId: Int, val templateName: String, val refund: Int
    ) : SimEvent {
        override fun serialize() =
            "CONSTRUCTION_CANCELLED t=$tick site=$siteId player=$playerId template=$templateName refund=$refund"
    }

    /**
     * A completed structure was sold by its owner (slice 28): the
     * refund is the template's RefundValue when it declares one,
     * else SellPercentage of its BuildCost — see
     * [Simulation.sellStructure].
     */
    data class Sold(
        val tick: Int, val entityId: Int, val playerId: Int, val templateName: String, val refund: Int
    ) : SimEvent {
        override fun serialize() =
            "SOLD t=$tick entity=$entityId player=$playerId template=$templateName refund=$refund"
    }

    /**
     * One queued production/research item was cancelled by its
     * owner (slice 28): the refund follows the queue-cancel rule
     * of [Simulation.cancelFactoryQueueItem] (full for an item
     * that never started; the remaining tick fraction for the
     * head item).
     */
    data class QueueCancelled(
        val tick: Int, val factoryId: Int, val playerId: Int,
        val itemName: String, val refund: Int, val isResearch: Boolean
    ) : SimEvent {
        override fun serialize() =
            "QUEUE_CANCELLED t=$tick factory=$factoryId player=$playerId item=$itemName refund=$refund research=$isResearch"
    }

    /** A science was bought with science points (slice 28): points already deducted. */
    data class SciencePurchased(
        val tick: Int, val playerId: Int, val scienceName: String, val cost: Int
    ) : SimEvent {
        override fun serialize() =
            "SCIENCE_PURCHASED t=$tick player=$playerId science=$scienceName cost=$cost"
    }

    /** A science was granted without purchase (slice 28): the rank/intrinsic award path. */
    data class ScienceGranted(
        val tick: Int, val playerId: Int, val scienceName: String
    ) : SimEvent {
        override fun serialize() =
            "SCIENCE_GRANTED t=$tick player=$playerId science=$scienceName"
    }
}

/** Supply-haul phases for a truck (slice 3): source -> load -> center -> unload, repeating. */
internal enum class SupplyPhase { TO_SOURCE, LOADING, TO_CENTER, UNLOADING }

/** A movement/combat order for one entity. */
sealed interface Order {
    data object Idle : Order
    data class MoveTo(val xMilli: Long, val yMilli: Long) : Order

    /** Move toward the point, stopping to engage enemies in weapon range and chasing enemies seen within vision range. */
    data class AttackMoveTo(val xMilli: Long, val yMilli: Long) : Order

    /**
     * Slice 28: the GUARD order of the original control bar (the
     * Command_Guard button's own fields: `Options = OK_FOR_MULTI_SELECT
     * NEED_TARGET_POS` — a ground point, not an object; the button
     * block's own comment notes a NEED_TARGET_OBJECT variant is
     * "legal (thought currently not desired)", so the retail data
     * ships the point form and that is the form modeled here).
     * The unit holds the anchor point (xMilli, yMilli): it engages
     * the nearest damageable enemy standing within
     * [radiusMilli] of the ANCHOR (0 = the unit's own VisionRange
     * from its template) that it can itself see (within its
     * VisionRange), chasing it while [pursue] holds, and returns
     * to the anchor when the area is clear. With [pursue] false
     * (GUARD_WITHOUT_PURSUIT) it never leaves the anchor — it only
     * fires at what enters its weapon range. With [flyingOnly]
     * (GUARD_FLYING_UNITS_ONLY) only AIRCRAFT-kindOf enemies count.
     * The order never completes on its own: Stop / a new order
     * replaces it, exactly like the retail guard stance.
     */
    data class GuardTo(
        val xMilli: Long,
        val yMilli: Long,
        val radiusMilli: Long = 0L,
        val pursue: Boolean = true,
        val flyingOnly: Boolean = false
    ) : Order
}

/** A simulation player: cash, a production queue, and the spawn anchor (its start position). */
class SimPlayer(
    val id: Int,
    val name: String,
    val faction: String?,
    startingCash: Int,
    val homeXMilli: Long,
    val homeYMilli: Long
) {
    var cash: Int = startingCash

    internal val queue = ArrayDeque<ProductionItem>()
    internal var producedCount = 0

    /**
     * Slice 20: this player's researched PLAYER-scope upgrade names
     * (lowercase). Empty for every pre-slice-20 scenario — research
     * only ever enters through [Simulation.enqueueResearch].
     */
    val researchedUpgrades = LinkedHashSet<String>()

    /**
     * Slice 28: this player's science points — the currency
     * PURCHASE_SCIENCE spends (Science.ini
     * `SciencePurchasePointCost`). Earned in retail by ranking up;
     * the kernel models no experience/rank progression, so points
     * enter only through [Simulation.grantSciencePoints] (a
     * scenario/session grant, mirroring the rank-up award). Always
     * 0 in every pre-slice-28 scenario.
     */
    var sciencePoints: Int = 0
        internal set

    /**
     * Slice 28: this player's owned science names (lowercase) —
     * purchased through [Simulation.purchaseScience] or granted
     * through [Simulation.grantScience]. The faction's intrinsic
     * science (SCIENCE_AMERICA for an America player, …) is NOT
     * stored here: [Simulation.scienceOwned] treats it as owned by
     * construction, from [faction]. Empty in every pre-slice-28
     * scenario.
     */
    val sciences = LinkedHashSet<String>()

    /**
     * Slice 29: this player's General's-power charge, per power
     * (lowercase power name -> base ticks charged) — the per-player
     * timer of the retail `SharedSyncedTimer` model. A power accrues
     * only while it is unlocked (its `RequiredScience` owned, or none
     * declared) and a completed carrier structure is alive; firing
     * resets it to 0. Stays empty unless the scenario passes a
     * SpecialPower catalog to [Simulation].
     */
    val generalPowerChargeTicks = LinkedHashMap<String, Int>()

    /**
     * One queued item: either a unit production ([template] set) or
     * an upgrade research ([upgrade] + [researchScope] set) — never
     * both (slice 20; the factory queue mechanism is shared).
     */
    class ProductionItem(
        val template: ObjectTemplate?,
        val upgrade: UpgradeStats?,
        val researchScope: ResearchScope?,
        var remainingTicks: Int,
        /**
         * Slice 28: the item's full build time in SIM ticks (the
         * value [remainingTicks] started from). The queue-cancel
         * refund is computed from the remaining/total fraction —
         * the same tick-fraction rule construction cancellation
         * has used since slice 17.
         */
        val totalTicks: Int = remainingTicks
    ) {
        constructor(template: ObjectTemplate, remainingTicks: Int) :
            this(template, null, null, remainingTicks)

        constructor(upgrade: UpgradeStats, scope: ResearchScope, remainingTicks: Int) :
            this(null, upgrade, scope, remainingTicks)

        /** Display/serialization name: the product template or the upgrade. */
        val displayName: String get() = template?.name ?: upgrade?.name ?: "?"
        /**
         * Slice 17: fractional production credit (ten-thousandths of a
         * tick) accumulated while the owner is at low power — the
         * low-power speed factor is applied through this accumulator so
         * the countdown stays integer-exact. Always 0 when the power
         * model is off or the owner is fully powered (the legacy
         * one-tick-per-tick path never touches it).
         */
        internal var slowAccumTenThousandths: Int = 0
    }
}

/** One simulated entity. Positions are milli-units; [zMilli] is ground height (cosmetic in this slice). */
class Entity internal constructor(
    val id: Int,
    val template: ObjectTemplate,
    /** Owning player id, or -1 for neutral (map statics). */
    val ownerId: Int,
    var xMilli: Long,
    var yMilli: Long,
    val isStatic: Boolean,
    /** Combatants move, acquire targets and are targeted; statics are inert in this slice. */
    val combatant: Boolean
) {
    var zMilli: Long = 0
    var healthMilli: Long = template.maxHealthMilli ?: 0
    var alive: Boolean = true
        internal set
    var order: Order = Order.Idle
    internal var targetId: Int = -1
    internal var cooldownTicks: Int = 0
    internal var shotsInClip: Int = 0
    internal var moveRemainder: Long = 0

    // Pathfinding state (slice 2; only used when the sim has a grid).
    /** Remaining waypoints (object-space milli positions) of the current plan. */
    internal var pathPoints: List<Pair<Long, Long>>? = null
    internal var pathIndex: Int = 0
    /** The order the current plan was made for (order changes trigger a replan). */
    internal var plannedOrder: Order? = null
    /** The goal cell the current plan targets (goal moves trigger a throttled replan). */
    internal var planGoalCell: Pair<Int, Int>? = null
    internal var lastPlanTick: Int = Int.MIN_VALUE / 2
    internal var lastDynamicReplanTick: Int = Int.MIN_VALUE / 2

    // Slice-20 movement-progress state (arrival rule + chase drop).
    /** The final point the arrival tracker is measuring progress toward (Long.MIN_VALUE = untracked). */
    internal var moveStallGoalX: Long = Long.MIN_VALUE
    internal var moveStallGoalY: Long = Long.MIN_VALUE
    /** Best-so-far distance to the tracked final point. */
    internal var moveBestDistMilli: Long = Long.MAX_VALUE
    /** The best distance at the start of the current arrival window. */
    internal var moveWindowStartBestMilli: Long = Long.MAX_VALUE
    /** Ticks elapsed in the current arrival window. */
    internal var moveStallTicks: Int = 0
    /** The enemy the chase tracker is measuring progress toward, or -1. */
    internal var chaseTargetId: Int = -1
    internal var chaseBestDistMilli: Long = Long.MAX_VALUE
    internal var chaseStallTicks: Int = 0
    /** An enemy dropped by the chase rule, ignored while [ignoredChaseOrder] is still the live order. */
    internal var ignoredChaseId: Int = -1
    internal var ignoredChaseOrder: Order? = null
    /** Consecutive ticks the current chase's last plan attempt has been failed (set by followPath). */
    internal var chaseFailTicks: Int = 0
    /** Whether the most recent plan attempt inside followPath failed (read by the chase logic). */
    internal var planAttemptFailed: Boolean = false

    /** Collision/separation radius: the template's GeometryMajorRadius, else the labeled sim default. */
    val radiusMilli: Long get() = template.geometryMajorRadiusMilli ?: DEFAULT_RADIUS_MILLI

    /**
     * Slice-3 targeting rule: every alive entity is targetable — mobiles
     * and ALL statics (armed or not). Owner -1 (neutral map statics)
     * counts as an enemy of every player.
     */
    val targetable: Boolean get() = alive && (combatant || isStatic)

    /** True for entities that may acquire targets and fire: mobiles plus armed statics. */
    val canFight: Boolean get() = combatant || template.weapon != null

    // Factory-production state (slice 4; only used by static entities
    // whose template is a producer in the sim's factory catalog).
    /** Serial build queue of this factory (one item builds at a time, as in retail). */
    internal val factoryQueue = ArrayDeque<SimPlayer.ProductionItem>()
    internal var factoryProducedCount: Int = 0
    /** Rally point override for units leaving this factory; null uses the kernel default. */
    internal var factoryRallyXMilli: Long? = null
    internal var factoryRallyYMilli: Long? = null

    // Construction state (slice 17; only used by statics placed via
    // [Simulation.placeConstruction]). constructionTotalTicks > 0 is
    // the under-construction marker; health tracks the progress cap
    // (see Simulation.constructionCapMilli).
    var constructionTotalTicks: Int = 0
        internal set
    var constructionDoneTicks: Int = 0
        internal set
    /** The builder entity raising this site, or -1 (unassigned / GLA self-build after initiation). */
    var constructionBuilderId: Int = -1
        internal set
    /** True once a builder has first reached the site (GLA sites self-complete from this moment). */
    var constructionInitiated: Boolean = false
        internal set

    /** True while this static is a construction site rather than a finished structure. */
    val underConstruction: Boolean get() = constructionTotalTicks > 0

    /** Construction progress in permille (1000 = complete / not under construction). */
    val constructionProgressPermille: Int
        get() = if (constructionTotalTicks <= 0) 1000
        else (constructionDoneTicks * 1000 / constructionTotalTicks).coerceIn(0, 999)

    // Builder-assignment state (slice 17; only used by mobile entities
    // whose template carries the DOZER kindOf — the retail builders).
    /** The construction site this builder is assigned to, or -1. */
    var buildSiteId: Int = -1
        internal set
    /** The structure this builder is repairing, or -1. */
    var repairTargetId: Int = -1
        internal set
    /** Remainder accumulator for the integer repair rate (see Simulation.advanceRepair). */
    internal var repairAccum: Long = 0

    // Superweapon + research state (slice 20; only used by entities
    // whose template carries a superweapon spec / research results).
    /** Charge accumulated toward the spec's reload, in SIM ticks (rescaled at comparison). */
    var swChargeTicks: Int = 0
        internal set
    /** This entity's researched OBJECT-scope upgrade names (lowercase). */
    val objectUpgrades = LinkedHashSet<String>()

    // Supply-haul state (slice 3; only used by trucks spawned via
    // [Simulation.spawnSupplyTruck]).
    internal var supplyPhase: SupplyPhase? = null
    internal var supplyTimer: Int = 0
    internal var supplyBoxes: Int = 0
    internal var supplySourceId: Int = -1
    internal var supplyCenterId: Int = -1
    internal var supplyEnRoute: Boolean = false

    companion object {
        /** Sim parameter (not a template stat): separation radius when a template declares no geometry. */
        const val DEFAULT_RADIUS_MILLI: Long = 10_000L
    }
}

internal class Projectile(
    val id: Int,
    val shooterId: Int,
    val ownerId: Int,
    val targetId: Int,
    var xMilli: Long,
    var yMilli: Long,
    val weapon: WeaponStats
) {
    var speedRemainder: Long = 0
    var done: Boolean = false
}

/** Integer square root (floor) for non-negative Longs — deterministic on every JVM. */
internal fun isqrt(v: Long): Long {
    if (v <= 0) return 0
    var x = v
    var y = (x + 1) / 2
    while (y < x) {
        x = y
        y = (x + v / x) / 2
    }
    return x
}

internal fun distMilli(x1: Long, y1: Long, x2: Long, y2: Long): Long {
    val dx = x2 - x1
    val dy = y2 - y1
    return isqrt(dx * dx + dy * dy)
}

/**
 * Slice 17: the low-power production model, parameterized by the three
 * GameData.ini constants the template layer parses
 * (`MinLowEnergyProductionSpeed` / `MaxLowEnergyProductionSpeed` /
 * `LowEnergyPenaltyModifier`). A null [Simulation.powerModel] disables
 * every power EFFECT (the accounting in [Simulation.powerState] is
 * always available): legacy scenarios that predate the mechanic play
 * bit-identically.
 *
 * Factor rule (the documented reading of the three constants): a side
 * whose used > produced is low-power; its production speed factor is
 * the linear interpolation between [minLowSpeedTenThousandths] (at
 * zero production) and [maxLowSpeedTenThousandths] (as produced ->
 * used), scaled by [penaltyTenThousandths]; at full coverage the
 * factor is exactly 10000 (100%). The extract set's values are
 * 5000 / 8000 / 10000 — see [RETAIL].
 */
data class PowerModel(
    val minLowSpeedTenThousandths: Int,
    val maxLowSpeedTenThousandths: Int,
    val penaltyTenThousandths: Int
) {
    companion object {
        /** The extract set's GameData.ini values, measured (slice-17 census). */
        val RETAIL = PowerModel(5_000, 8_000, 10_000)
    }
}

/**
 * Slice 17: placement/construction rules parameterized by GameData.ini
 * (`MinDistFromEdgeOfMapForBuild`, `AllowedHeightVariationForBuilding`,
 * `BuildSpeed`). The defaults are the measured retail values.
 */
data class BuildRules(
    /** Structures may not be placed closer than this to the playable area's edge (milli-units). */
    val minDistFromEdgeMilli: Long = 30_000L,
    /** Max ground-height spread across a footprint for the site to count as flat (milli-units). */
    val allowedHeightVariationMilli: Long = 10_000L,
    /** Global construction-speed divisor in milli-units (1000 = the retail 1.0). */
    val buildSpeedMilli: Long = 1_000L,
    /**
     * Minimum footprint gap (milli-units) between a
     * CANNOT_BUILD_NEAR_SUPPLIES template and any supply source —
     * GameData.ini `SupplyBuildBorder` (20.0 measured).
     */
    val supplyBuildBorderMilli: Long = 20_000L
) {
    companion object {
        val RETAIL = BuildRules()
    }
}

/** One player's power balance (slice 17): completed structures only; under-construction sites count neither way. */
data class PowerState(val produced: Int, val used: Int) {
    /** used > produced: the side is short on power. A side using nothing is never low (GLA's all-zero census case). */
    val lowPower: Boolean get() = used > produced
}

class Simulation(
    val world: SimWorld? = null,
    passability: PassabilityGrid? = null,
    /**
     * Cash paid per delivered supply box. Pass [TemplateDb.valuePerSupplyBox]
     * for a data-grounded run; the default 75 is the GameData.ini
     * `ValuePerSupplyBox` value of the extract set (kept for synthetic
     * tests that build no TemplateDb).
     */
    val valuePerSupplyBox: Int = 75,
    /**
     * Factory-production catalog (slice 4): factory template name
     * (lowercase) → the product templates it may build, in CommandSet
     * slot order — pass [ProductionGraph.resolve] of the loaded DB.
     * Empty (the default) disables factory production; the slice-1
     * player-home production ([orderProduction]) is unaffected.
     */
    val factoryProducts: Map<String, List<ObjectTemplate>> = emptyMap(),
    /**
     * Simulation logic rate in steps per second (slice 10).
     * [TICKS_PER_SECOND] (30, the retail rate) by default; 60 runs a
     * scenario the way the Generals Online 60 FPS patch runs retail:
     * twice the logic steps with every per-step duration rescaled
     * (see [rescaleTicks] and [durationTicks]). Rates are plain
     * integers — nothing in the kernel special-cases 30 or 60 — but
     * only 30 and 60 are acceptance-tested (see TickRateTests).
     */
    val ticksPerSecond: Int = TICKS_PER_SECOND,
    /**
     * Slice 17: the low-power model. Null (the default) = power
     * effects OFF: production never slows and POWERED defenses never
     * shut down, so every pre-slice-17 scenario is bit-identical.
     * Scenarios that play the construction game pass a model built
     * from the loaded GameData constants.
     */
    val powerModel: PowerModel? = null,
    /** Slice 17: placement/construction rules (GameData-derived; retail defaults). */
    val buildRules: BuildRules = BuildRules.RETAIL,
    /**
     * Slice 20: the upgrade/research graph (pass
     * [TemplateDb.research]). EMPTY (the default) disables research
     * entirely: no options, no swaps, [productsOf] is the legacy
     * catalog lookup — every pre-slice-20 scenario is bit-identical.
     */
    val researchGraph: ResearchGraph = ResearchGraph.EMPTY,
    /**
     * Slice 20: template lookup by name (lowercase keys) for
     * resolving the research graph's effective command-set contents
     * (pass [TemplateDb.objects]). Empty = research resolution off.
     */
    val templateIndex: Map<String, ObjectTemplate> = emptyMap(),
    /**
     * Slice 28: the Science.ini catalog (pass [TemplateDb.sciences]).
     * Empty (the default) disables science purchase entirely —
     * every pre-slice-28 scenario is bit-identical.
     */
    val scienceCatalog: Map<String, ScienceStats> = emptyMap(),
    /**
     * Slice 28: GameData `SellPercentage` in ten-thousandths (pass
     * [TemplateDb.sellPercentageTenThousandths]). The default is
     * the measured retail value (50%).
     */
    val sellPercentageTenThousandths: Int = 5_000,
    /**
     * Slice 29: the SpecialPower catalog (pass
     * [TemplateDb.specialPowers]). Empty (the default) disables
     * General's powers entirely — no charge accrues and nothing
     * fires — so every pre-slice-29 scenario is bit-identical.
     */
    val generalPowerTemplates: Map<String, SpecialPowerStats> = emptyMap()
) {
    init {
        require(ticksPerSecond > 0) { "ticksPerSecond must be positive, got $ticksPerSecond" }
    }

    /**
     * A duration stored in base ticks ([TICKS_PER_SECOND]) expressed
     * in this sim's ticks. Identity at the retail rate; the ONLY
     * conversion the kernel applies to template durations, used at
     * every point a duration enters a live counter.
     */
    internal fun durationTicks(baseTicks: Int): Int = rescaleTicks(baseTicks, ticksPerSecond)

    /** Replan throttle in this sim's ticks ([REPLAN_MIN_TICKS] is a base-rate value). */
    private val replanMinTicks: Int = durationTicks(REPLAN_MIN_TICKS)

    /**
     * Separation cadence in sim ticks: the pass applies a fixed
     * geometric correction (push overlapping pairs fully apart) with
     * no time constant of its own, so running it every tick at a
     * finer rate would double the correction speed per second. It
     * therefore runs once per base-rate step (every tick at 30,
     * every 2nd tick at 60), keeping corrections per second constant
     * across rates — at the default rate this is exactly the
     * pre-slice-10 behaviour.
     */
    private val separationIntervalTicks: Int = maxOf(1, ticksPerSecond / TICKS_PER_SECOND)

    /**
     * Ground passability for pathfinding; null keeps the slice-1
     * straight-line movement. The sim owns its passability state: the
     * grid is defensively copied because destroyed structures clear
     * their REASON_STRUCTURE bits in place — sharing the caller's grid
     * would leak one scenario's battle damage into the next run's
     * terrain (and break digest determinism).
     */
    val passability: PassabilityGrid? =
        passability?.let { PassabilityGrid(it.width, it.height, it.borderTiles, it.reasons.copyOf()) }

    companion object {
        /**
         * Templates that count as supply sources for the haul loop,
         * matched case-insensitively by template name (the retail supply
         * chain: SupplyDock / SupplyPile / SupplyPileSmall / SupplyWarehouse).
         */
        val SUPPLY_SOURCE_NAMES = setOf("supplydock", "supplypile", "supplypilesmall", "supplywarehouse")
    }

    var tick: Int = 0
        private set

    private val _players = LinkedHashMap<Int, SimPlayer>()
    val players: Map<Int, SimPlayer> get() = _players

    private val _entities = ArrayList<Entity>()
    val entities: List<Entity> get() = _entities

    private val projectiles = ArrayList<Projectile>()
    private val _events = ArrayList<SimEvent>()
    val events: List<SimEvent> get() = _events

    private var nextEntityId = 1
    private var nextProjectileId = 1

    var totalShotsFired: Long = 0
        private set
    var totalDamageDealtMilli: Long = 0
        private set
    var totalDeaths: Int = 0
        private set

    private val _eliminatedPlayers = HashSet<Int>()

    /**
     * Slice 17: this step's power snapshot (player id -> state),
     * refreshed at the top of [step] when a [powerModel] is present;
     * empty otherwise. Production slowdown and the POWERED-defense
     * shutdown read it, so a plant completed or destroyed mid-step
     * takes effect on the NEXT step — the same one-step phase lag the
     * rest of the kernel's phases have.
     */
    private var stepPower: Map<Int, PowerState> = emptyMap()

    /** True once [playerId] has been announced eliminated (see [markEliminated]). */
    fun isEliminated(playerId: Int): Boolean = playerId in _eliminatedPlayers

    /** True when a power model is present: power EFFECTS (slowdown, defense shutdown) are live. */
    val powerEnabled: Boolean get() = powerModel != null

    /**
     * Slice 17: [playerId]'s current power balance, computed on demand
     * over alive, COMPLETED structures (a construction site neither
     * produces nor consumes; a GLA side's structures all carry
     * EnergyProduction 0 in the data, so GLA reads 0/0 and is never
     * low). Available whether or not a [powerModel] is present — only
     * the effects are gated.
     */
    fun powerState(playerId: Int): PowerState {
        var produced = 0
        var used = 0
        for (e in _entities) {
            if (!e.alive || !e.isStatic || e.ownerId != playerId || e.underConstruction) continue
            val ep = e.template.energyProduction
            if (ep > 0) {
                produced += ep
                // Slice 20 (category-أ effect): the PowerPlantUpgrade
                // link — a plant whose own OBJECT-scope
                // energyUpgradeName upgrade is researched ON THIS
                // ENTITY contributes its EnergyBonus on top.
                val upg = e.template.energyUpgradeName
                if (upg != null && upg.lowercase() in e.objectUpgrades) {
                    produced += e.template.energyBonus
                }
            } else {
                used -= ep
            }
        }
        return PowerState(produced, used)
    }

    /**
     * Slice 17: [playerId]'s production speed factor in
     * ten-thousandths under the current power balance: exactly 10000
     * when no power model is present or the side is not low; the
     * [PowerModel] interpolation otherwise.
     */
    fun productionSpeedFactorTenThousandths(playerId: Int): Int {
        val m = powerModel ?: return 10_000
        return speedFactor(m, powerState(playerId))
    }

    private fun speedFactor(m: PowerModel, st: PowerState): Int {
        if (!st.lowPower || st.used <= 0) return 10_000
        val interp = m.minLowSpeedTenThousandths +
            (m.maxLowSpeedTenThousandths - m.minLowSpeedTenThousandths) * st.produced / st.used
        return (interp * m.penaltyTenThousandths / 10_000).coerceIn(0, 10_000)
    }

    /**
     * Announce a player's elimination (slice-4 match rule: no alive
     * structures and no alive units left). Idempotent: only the first
     * call logs the [SimEvent.Eliminated] event and returns true. The
     * condition itself is evaluated by the caller (the AI layer).
     */
    fun markEliminated(player: SimPlayer): Boolean {
        if (!_eliminatedPlayers.add(player.id)) return false
        _events += SimEvent.Eliminated(tick, player.id)
        return true
    }

    fun addPlayer(name: String, faction: String?, startingCash: Int, homeXMilli: Long, homeYMilli: Long): SimPlayer {
        val p = SimPlayer(_players.size, name, faction, startingCash, homeXMilli, homeYMilli)
        _players[p.id] = p
        return p
    }

    /** Spawn a combatant entity for a player (scenario placement or production). */
    fun spawn(template: ObjectTemplate, ownerId: Int, xMilli: Long, yMilli: Long, produced: Boolean = false): Entity {
        val e = Entity(nextEntityId++, template, ownerId, xMilli, yMilli, isStatic = false, combatant = true)
        e.zMilli = world?.groundHeightMilliAt(xMilli, yMilli) ?: 0L
        _entities += e
        _events += SimEvent.Spawn(tick, e.id, template.name, ownerId, produced)
        return e
    }

    /**
     * Instantiate a map static (structure): has health and is targetable
     * (slice 3); never moves; fires only when its template resolves a
     * PRIMARY weapon (armed statics). [ownerId] is -1 (neutral) for map
     * statics or a player id for scenario-placed structures.
     */
    fun spawnStatic(template: ObjectTemplate, xMilli: Long, yMilli: Long, ownerId: Int = -1): Entity {
        val e = Entity(nextEntityId++, template, ownerId, xMilli, yMilli, isStatic = true, combatant = false)
        e.zMilli = world?.groundHeightMilliAt(xMilli, yMilli) ?: 0L
        _entities += e
        return e
    }

    /**
     * Spawn a supply truck for [player], starting its haul loop at [center]
     * (the player's SupplyCenter entity). The truck is an unarmed mobile
     * combatant: it moves, is targetable, and runs the supply state
     * machine; it never fires.
     */
    fun spawnSupplyTruck(template: ObjectTemplate, player: SimPlayer, center: Entity): Entity {
        val e = Entity(nextEntityId++, template, player.id, center.xMilli, center.yMilli, isStatic = false, combatant = true)
        e.zMilli = world?.groundHeightMilliAt(center.xMilli, center.yMilli) ?: 0L
        _entities += e
        startSupplyHaul(e, center)
        _events += SimEvent.Spawn(tick, e.id, template.name, player.id, produced = false)
        return e
    }

    /**
     * Put an already-spawned hauler entity into the supply loop,
     * depositing at [center] (slice 4: factory-produced haulers — a
     * Chinook out of the SupplyCenter, a Worker out of the SupplyStash —
     * join the loop through here). The entity keeps any current order;
     * the haul state machine takes over its movement from the next tick.
     */
    fun startSupplyHaul(truck: Entity, center: Entity) {
        require(truck.template.supplySpec != null) {
            "template ${truck.template.name} carries no harvester-AI spec"
        }
        // Slice 17: a builder on a construction/repair assignment is
        // not free to haul (the GLA worker is both builder and hauler;
        // without this guard the AI/session auto-join would steal it
        // off its site). Never triggers for pre-slice-17 entities,
        // whose assignment ids are always -1.
        if (truck.buildSiteId >= 0 || truck.repairTargetId >= 0) return
        truck.supplyPhase = SupplyPhase.TO_SOURCE
        truck.supplyCenterId = center.id
        truck.supplySourceId = -1
        truck.supplyBoxes = 0
        truck.supplyEnRoute = false
    }

    fun entity(id: Int): Entity? = _entities.firstOrNull { it.id == id }

    fun aliveCombatantsOf(ownerId: Int): List<Entity> =
        _entities.filter { it.alive && it.combatant && it.ownerId == ownerId }

    /** Alive static entities (structures) owned by [ownerId], in id order. */
    fun structuresOf(ownerId: Int): List<Entity> =
        _entities.filter { it.alive && it.isStatic && it.ownerId == ownerId }

    /** All alive entities owned by [ownerId] (units and structures), in id order. */
    fun aliveEntitiesOf(ownerId: Int): List<Entity> =
        _entities.filter { it.alive && it.ownerId == ownerId }

    /**
     * Alive mobile combat units of [ownerId]: armed, not static, and not
     * supply haulers (haulers are economy, not army — even if a hauler
     * template carried a weapon it would stay out of the army count).
     */
    fun combatUnitsOf(ownerId: Int): List<Entity> =
        _entities.filter {
            it.alive && it.combatant && !it.isStatic && it.ownerId == ownerId &&
                it.template.weapon != null && it.template.supplySpec == null &&
                !it.template.immortal
        }

    /**
     * The product templates [factory] may build. Legacy path (no
     * research graph, or neither the owner nor this entity has
     * researched anything): the sim's factory catalog verbatim —
     * bit-identical for every pre-slice-20 scenario. Research path:
     * the factory's EFFECTIVE command set (base set with
     * [ResearchGraph] swaps applied for the researched state
     * visible to this entity) resolved through [templateIndex].
     */
    fun productsOf(factory: Entity): List<ObjectTemplate> {
        if (researchGraph.upgrades.isEmpty() || templateIndex.isEmpty()) {
            return factoryProducts[factory.template.name.lowercase()] ?: emptyList()
        }
        val owner = _players[factory.ownerId]
        val ownerResearched = owner?.researchedUpgrades ?: emptySet()
        if (ownerResearched.isEmpty() && factory.objectUpgrades.isEmpty()) {
            return factoryProducts[factory.template.name.lowercase()] ?: emptyList()
        }
        val setName = researchGraph.effectiveSetName(
            factory.template.name, factory.objectUpgrades, ownerResearched
        ) ?: return factoryProducts[factory.template.name.lowercase()] ?: emptyList()
        return researchGraph.productsOf(setName).mapNotNull { templateIndex[it.lowercase()] }
    }

    // ------------------------------------------------------------ slice 20: research

    /** The research options [factory]'s effective command set offers (empty when research is off). */
    fun researchOptions(factory: Entity): List<ResearchOption> {
        if (researchGraph.upgrades.isEmpty()) return emptyList()
        val owner = _players[factory.ownerId]
        val setName = researchGraph.effectiveSetName(
            factory.template.name, factory.objectUpgrades,
            owner?.researchedUpgrades ?: emptySet()
        )
        return researchGraph.researchOptionsOf(setName)
    }

    /** True when [upgradeName] is already researched for [scope] at [factory] (or queued there / by the owner). */
    private fun researchTaken(player: SimPlayer, factory: Entity, option: ResearchOption): Boolean {
        val key = option.upgradeName.lowercase()
        return when (option.scope) {
            ResearchScope.PLAYER ->
                key in player.researchedUpgrades ||
                    _entities.any { e ->
                        e.alive && e.ownerId == player.id &&
                            e.factoryQueue.any { it.upgrade?.name?.lowercase() == key }
                    }
            ResearchScope.OBJECT ->
                key in factory.objectUpgrades ||
                    factory.factoryQueue.any { it.upgrade?.name?.lowercase() == key }
        }
    }

    /**
     * Enqueue research of [upgradeName] at [factory] for [player]
     * (slice 20). Validity mirrors [enqueueFactoryProduction]: the
     * factory must be alive, static, owned, completed; the upgrade
     * must be among the factory's effective research options and not
     * already researched or queued for its scope. The full BuildCost
     * is deducted on accept; unaffordable logs
     * [SimEvent.ProduceRejected] and returns false.
     */
    fun enqueueResearch(player: SimPlayer, factory: Entity, upgradeName: String): Boolean {
        if (!factory.alive || !factory.isStatic || factory.ownerId != player.id ||
            factory.underConstruction
        ) {
            return false
        }
        val option = researchOptions(factory)
            .firstOrNull { it.upgradeName.equals(upgradeName, ignoreCase = true) } ?: return false
        val stats = researchGraph.upgrade(option.upgradeName) ?: return false
        if (researchTaken(player, factory, option)) return false
        if (player.cash < stats.buildCost) {
            _events += SimEvent.ProduceRejected(tick, player.id, stats.name, stats.buildCost, player.cash)
            return false
        }
        player.cash -= stats.buildCost
        factory.factoryQueue.addLast(
            SimPlayer.ProductionItem(stats, option.scope, durationTicks(stats.buildTimeTicks))
        )
        _events += SimEvent.ResearchStarted(tick, factory.id, player.id, stats.name, stats.buildCost)
        return true
    }

    // ------------------------------------------------------------ slice 28: sciences

    /**
     * True when [player] owns science [name]: purchased/granted
     * (in [SimPlayer.sciences]) or INTRINSIC — Science.ini's own
     * "INTRINSIC (Base-Level) Sciences" are the faction sciences
     * (SCIENCE_AMERICA / SCIENCE_CHINA / SCIENCE_GLA), owned by
     * construction by a player of that faction and never stored.
     */
    fun scienceOwned(player: SimPlayer, name: String): Boolean {
        if (name.lowercase() in player.sciences) return true
        val faction = player.faction ?: return false
        return name.equals("SCIENCE_" + faction, ignoreCase = true)
    }

    /** Award [points] science points to [player] (the rank-up award path; non-positive awards are ignored). */
    fun grantSciencePoints(player: SimPlayer, points: Int) {
        if (points > 0) player.sciencePoints += points
    }

    /**
     * Grant science [name] to [player] without purchase — the
     * award path for the intrinsic/rank sciences the data marks
     * not-purchasable (cost 0, IsGrantable = No), which in retail
     * arrive with the player's rank. Returns false for a science
     * the catalog does not carry. Granting an already-owned
     * science is a no-op that still returns true (no duplicate
     * event).
     */
    fun grantScience(player: SimPlayer, name: String): Boolean {
        val stats = scienceCatalog[name.lowercase()] ?: return false
        if (scienceOwned(player, stats.name)) return true
        player.sciences += stats.name.lowercase()
        _events += SimEvent.ScienceGranted(tick, player.id, stats.name)
        return true
    }

    /**
     * Buy science [name] for [player] with science points
     * (slice 28, PURCHASE_SCIENCE): the Science.ini rules, all of
     * them the file's own —
     *  - the science must exist in the catalog;
     *  - `SciencePurchasePointCost` must be > 0 (the file's own
     *    comment: 0 means "not purchasable", NOT "free");
     *  - `IsGrantable` must be Yes;
     *  - it must not already be owned (intrinsic counts);
     *  - every `PrerequisiteSciences` entry must be owned;
     *  - the player must hold at least the cost in points.
     * On success the cost is deducted and the science recorded.
     * Effects of owning a science are the caller's layer (the
     * kernel models no General's-power payloads — see the slice
     * notes); the purchase state itself is real and complete.
     */
    fun purchaseScience(player: SimPlayer, name: String): Boolean {
        val stats = scienceCatalog[name.lowercase()] ?: return false
        if (stats.purchasePointCost <= 0 || !stats.grantable) return false
        if (scienceOwned(player, stats.name)) return false
        if (stats.prerequisites.any { !scienceOwned(player, it) }) return false
        if (player.sciencePoints < stats.purchasePointCost) return false
        player.sciencePoints -= stats.purchasePointCost
        player.sciences += stats.name.lowercase()
        _events += SimEvent.SciencePurchased(tick, player.id, stats.name, stats.purchasePointCost)
        return true
    }

    // ------------------------------------------------------------ slice 20: superweapons

    /** True when [structure] is a completed superweapon structure whose charge is full. */
    fun superweaponReady(structure: Entity): Boolean {
        val spec = structure.template.superweapon ?: return false
        return structure.alive && !structure.underConstruction &&
            structure.swChargeTicks >= durationTicks(spec.reloadTicks)
    }

    /** Charge fraction of [structure]'s superweapon in permille (1000 = ready; 0 for non-superweapons). */
    fun superweaponChargePermille(structure: Entity): Int {
        val spec = structure.template.superweapon ?: return 0
        val full = durationTicks(spec.reloadTicks)
        if (full <= 0) return 1000
        return (structure.swChargeTicks * 1000 / full).coerceIn(0, 1000)
    }

    /**
     * Launch [structure]'s superweapon at (xMilli, yMilli) for
     * [player] (slice 20): validates ownership/aliveness/completion/
     * readiness, resets the charge, logs [SimEvent.SuperweaponLaunched]
     * and schedules the payload's impacts (see [SuperweaponSpec] for
     * the per-kind scheduling — all times rescaled to this sim's
     * rate). Impacts apply through the kernel's normal area-damage
     * path when they land. Returns false without side effects when
     * any check fails.
     */
    fun fireSuperweapon(player: SimPlayer, structure: Entity, xMilli: Long, yMilli: Long): Boolean {
        val spec = structure.template.superweapon ?: return false
        if (!structure.alive || structure.ownerId != player.id || structure.underConstruction) {
            return false
        }
        if (!superweaponReady(structure)) return false
        structure.swChargeTicks = 0
        _events += SimEvent.SuperweaponLaunched(tick, structure.id, player.id, spec.powerName, xMilli, yMilli)
        val weapon = WeaponStats(
            name = spec.powerName,
            damageMilli = spec.damagePerPulseMilli,
            damageRadiusMilli = spec.payloadRadiusMilli,
            attackRangeMilli = 0,
            minRangeMilli = 0,
            damageType = spec.damageType,
            delayTicks = 1,
            weaponSpeedMilliPerSec = 0,
            clipSize = 0,
            clipReloadTicks = 0
        )
        when (spec.kind) {
            SuperweaponKind.PARTICLE_BEAM -> {
                for (k in 0 until spec.pulses) {
                    val offset = if (spec.pulses > 0) {
                        k * spec.firingDurationTicks / spec.pulses
                    } else {
                        0
                    }
                    pendingImpacts += PendingImpact(
                        tick + durationTicks(offset), player.id, xMilli, yMilli, weapon, null
                    )
                }
            }
            SuperweaponKind.SCUD_STORM -> {
                for (k in 0 until spec.projectiles) {
                    val off = spec.scatterOffsetsMilli.getOrNull(k) ?: (0L to 0L)
                    pendingImpacts += PendingImpact(
                        tick + durationTicks(spec.firstDelayTicks + k * spec.delayBetweenTicks),
                        player.id, xMilli + off.first, yMilli + off.second, weapon, null
                    )
                }
            }
            SuperweaponKind.NUKE -> {
                pendingImpacts += PendingImpact(
                    tick + durationTicks(spec.firstDelayTicks), player.id, xMilli, yMilli, weapon, spec
                )
            }
        }
        return true
    }

    /**
     * Slice 29: fire the General's power [powerName] from [source] —
     * a completed carrier structure of [player] — at (xMilli,
     * yMilli). Validates the catalog gate, ownership, carrier state,
     * the power's science gate and the per-player charge; on success
     * the charge resets, [SimEvent.GeneralPowerLaunched] logs, and
     * the resolved effect applies: delivered payloads schedule from
     * the flight derivation (see [generalPowerFlightTicks]), the
     * repair burst applies at once. Returns false — firing nothing —
     * when any check fails. A power the kernel cannot express is not
     * in [ObjectTemplate.generalPowers] at all, so it refuses here
     * too, never with a substitute effect.
     */
    fun fireGeneralPower(
        player: SimPlayer, source: Entity, powerName: String, xMilli: Long, yMilli: Long
    ): Boolean {
        if (generalPowerTemplates.isEmpty()) return false
        if (!source.alive || source.underConstruction || source.ownerId != player.id) return false
        val spec = source.template.generalPower(powerName) ?: return false
        val req = spec.requiredScience
        if (req != null && !scienceOwned(player, req)) return false
        val key = spec.powerName.lowercase()
        val full = durationTicks(spec.reloadTicks)
        if ((player.generalPowerChargeTicks[key] ?: 0) < full) return false
        // Variant: the first UpgradeOCL whose science the player owns
        // (retail lists them strongest-first), else the base OCL.
        val variant = spec.variants.firstOrNull {
            it.scienceName != null && scienceOwned(player, it.scienceName)
        } ?: spec.variants.firstOrNull { it.scienceName == null } ?: return false
        val effect = variant.effect
        player.generalPowerChargeTicks[key] = 0
        _events += SimEvent.GeneralPowerLaunched(
            tick, source.id, player.id, spec.powerName, xMilli, yMilli
        )
        val flightTicks = generalPowerFlightTicks(source, spec, effect, xMilli, yMilli)
        when (effect.kind) {
            GeneralPowerKind.AREA_DAMAGE -> {
                for ((weapon, extraDelay) in effect.impacts) {
                    pendingImpacts += PendingImpact(
                        tick + flightTicks + durationTicks(extraDelay),
                        player.id, xMilli, yMilli, weapon, null
                    )
                }
            }
            GeneralPowerKind.SPAWN_UNITS -> {
                for ((templateName, count) in effect.spawns) {
                    pendingGeneralSpawns += PendingGeneralSpawn(
                        tick + flightTicks, player.id, templateName, count, xMilli, yMilli
                    )
                }
            }
            GeneralPowerKind.AREA_HEAL -> {
                for (e in _entities) {
                    if (!e.alive || e.ownerId != player.id) continue
                    if (effect.healKindOf.isNotEmpty() &&
                        e.template.kindOf.intersect(effect.healKindOf).isEmpty()
                    ) {
                        continue
                    }
                    if (distMilli(e.xMilli, e.yMilli, xMilli, yMilli) >
                        effect.healRadiusMilli
                    ) {
                        continue
                    }
                    val max = e.template.maxHealthMilli ?: continue
                    if (e.healthMilli < max) {
                        e.healthMilli = minOf(max, e.healthMilli + effect.healAmountMilli)
                    }
                }
            }
        }
        return true
    }

    /** Slice 29: [player]'s charged ticks toward [spec]'s full reload (this sim's ticks). */
    fun generalPowerCharge(player: SimPlayer, spec: GeneralPowerSpec): Pair<Int, Int> =
        (player.generalPowerChargeTicks[spec.powerName.lowercase()] ?: 0) to
            durationTicks(spec.reloadTicks)

    /**
     * Slice 29: the delivery flight of a General's-power effect, in
     * sim ticks. With `CreateLocation = CREATE_AT_EDGE_NEAR_SOURCE`
     * the transport enters at the playable-area edge point nearest
     * the carrier and flies to the target at its template's resolved
     * speed — the distance/speed derivation is the nuke's
     * slice-20 flight anchor restated for edge delivery. No
     * transport, no resolved speed, or no world geometry for the
     * edge rule (the flight is then measured from the carrier):
     * documented fallbacks, never invented numbers.
     */
    private fun generalPowerFlightTicks(
        source: Entity,
        spec: GeneralPowerSpec,
        effect: GeneralPowerEffect,
        xMilli: Long,
        yMilli: Long
    ): Int {
        val transportName = effect.transportName ?: return 0
        val transport = templateIndex[transportName.lowercase()] ?: return 0
        val speed = transport.speedMilliPerSec
        if (speed <= 0) return 0
        var entryX = source.xMilli
        var entryY = source.yMilli
        val w = world
        if (w != null && spec.createAtEdgeNearSource) {
            val sx = source.xMilli
            val sy = source.yMilli
            val dLeft = sx
            val dBottom = sy
            val dRight = w.playableWidthMilli - sx
            val dTop = w.playableHeightMilli - sy
            when (minOf(dLeft, dBottom, dRight, dTop)) {
                dLeft -> {
                    entryX = 0L
                    entryY = sy
                }
                dBottom -> {
                    entryX = sx
                    entryY = 0L
                }
                dRight -> {
                    entryX = w.playableWidthMilli
                    entryY = sy
                }
                else -> {
                    entryX = sx
                    entryY = w.playableHeightMilli
                }
            }
        }
        val dist = distMilli(entryX, entryY, xMilli, yMilli)
        if (dist <= 0) return 0
        val flightMs = (dist * 1000L + speed - 1) / speed
        return durationTicks(msecToTicks(flightMs))
    }

    /** Slice 29: apply one due General's-power unit delivery at its target. */
    private fun applyGeneralSpawn(s: PendingGeneralSpawn) {
        val template = templateIndex[s.templateName.lowercase()] ?: return
        val spacing = maxOf((template.geometryMajorRadiusMilli ?: 10_000L) * 2, 1L)
        for (i in 0 until s.count) {
            val (ox, oy) = formationOffset(i, spacing)
            var x = s.xMilli + ox
            var y = s.yMilli + oy
            val w = world
            if (w != null) {
                x = x.coerceIn(0L, w.playableWidthMilli)
                y = y.coerceIn(0L, w.playableHeightMilli)
            }
            spawn(template, s.ownerId, x, y, produced = true)
        }
    }

    /**
     * Slice 29: deterministic square-ring formation offsets for a
     * delivered unit group (index 0 = the target point itself): the
     * kernel's collapse of the retail parachute/formation scatter,
     * the same determinism precedent as the slice-20 scientist count.
     */
    private fun formationOffset(index: Int, spacing: Long): Pair<Long, Long> {
        if (index == 0) return 0L to 0L
        var remaining = index
        var ring = 1
        while (true) {
            val perRing = 8 * ring
            if (remaining <= perRing) {
                val pos = remaining - 1
                val side = pos / (2 * ring)
                val step = pos % (2 * ring)
                val r = ring * spacing
                return when (side) {
                    0 -> -r + step * spacing to -r
                    1 -> r to -r + step * spacing
                    2 -> r - step * spacing to r
                    else -> -r to r - step * spacing
                }
            }
            remaining -= perRing
            ring++
        }
    }

    /** One scheduled superweapon impact; [falloff] is set only for the nuke's ring falloff. */
    private class PendingImpact(
        val atTick: Int,
        val ownerId: Int,
        val xMilli: Long,
        val yMilli: Long,
        val weapon: WeaponStats,
        val falloff: SuperweaponSpec?
    )

    private val pendingImpacts = ArrayList<PendingImpact>()

    /** One scheduled General's-power unit delivery (slice 29). */
    private class PendingGeneralSpawn(
        val atTick: Int,
        val ownerId: Int,
        val templateName: String,
        val count: Int,
        val xMilli: Long,
        val yMilli: Long
    )

    private val pendingGeneralSpawns = ArrayList<PendingGeneralSpawn>()

    /**
     * Apply one landed superweapon impact: every alive targetable
     * entity inside the payload radius takes damage through
     * [dealDamage] (armor applies per victim; friendlies included —
     * the kernel's standing splash rule). Falloff: the kernel's
     * linear centre→0 rule, except the nuke, whose data carries its
     * own ring falloff (full inside the inner radius, linear down
     * to the declared minimum at the outer edge).
     */
    private fun applySuperweaponImpact(impact: PendingImpact) {
        val radius = impact.weapon.damageRadiusMilli
        if (radius <= 0) return
        val fall = impact.falloff
        for (v in _entities) {
            if (!v.targetable) continue
            val d = distMilli(impact.xMilli, impact.yMilli, v.xMilli, v.yMilli)
            if (d >= radius) continue
            val raw = if (fall == null) {
                impact.weapon.damageMilli * (radius - d) / radius
            } else if (d <= fall.falloffInnerRadiusMilli) {
                fall.damagePerPulseMilli
            } else {
                val span = radius - fall.falloffInnerRadiusMilli
                if (span <= 0) {
                    fall.falloffMinDamageMilli
                } else {
                    fall.damagePerPulseMilli -
                        (fall.damagePerPulseMilli - fall.falloffMinDamageMilli) *
                        (d - fall.falloffInnerRadiusMilli) / span
                }
            }
            if (raw > 0) dealDamage(v, impact.weapon, raw)
        }
    }

    /**
     * Order production of [template] at the factory structure [factory]
     * for [player] (slice 4). Validity: the factory must be alive, static,
     * owned by the player, and list the template in the factory catalog
     * (the INI-derived CommandSet chain). The full BuildCost is deducted
     * at enqueue; an unaffordable order logs [SimEvent.ProduceRejected]
     * and returns false (cash never goes negative). An invalid
     * factory/product pairing returns false without an event — callers
     * are expected to consult [productsOf] first. The finished unit
     * spawns at the factory's edge (see [factorySpawnPosition]) after
     * BuildTime ticks and moves to the factory's rally point.
     */
    fun enqueueFactoryProduction(player: SimPlayer, factory: Entity, template: ObjectTemplate): Boolean {
        if (!factory.alive || !factory.isStatic || factory.ownerId != player.id) return false
        if (productsOf(factory).none { it.name.equals(template.name, ignoreCase = true) }) return false
        if (player.cash < template.buildCost) {
            _events += SimEvent.ProduceRejected(tick, player.id, template.name, template.buildCost, player.cash)
            return false
        }
        player.cash -= template.buildCost
        factory.factoryQueue.addLast(SimPlayer.ProductionItem(template, durationTicks(template.buildTimeTicks)))
        _events += SimEvent.FactoryProduceStart(tick, factory.id, player.id, template.name, template.buildCost)
        return true
    }

    /** Items currently queued at [factory] (diagnostics/tests). */
    fun factoryQueueSize(factory: Entity): Int = factory.factoryQueue.size

    /** The queued production items at [factory], head first (diagnostics/UI layers). */
    fun factoryQueueItems(factory: Entity): List<SimPlayer.ProductionItem> =
        factory.factoryQueue.toList()

    /**
     * Take a hauler out of the supply loop (slice 12): it keeps its
     * position and health, drops any cargo claim, and stands idle until
     * ordered again. No-op for entities that are not hauling. This is
     * the player-facing counterpart of [startSupplyHaul] — the haul
     * state machine otherwise owns the truck's orders outright.
     */
    fun cancelSupplyHaul(truck: Entity) {
        if (truck.supplyPhase == null) return
        truck.supplyPhase = null
        truck.supplyEnRoute = false
        truck.supplyBoxes = 0
        truck.supplySourceId = -1
        truck.supplyCenterId = -1
        truck.supplyTimer = 0
        if (truck.alive) truck.order = Order.Idle
    }

    /** Set the rally point for units produced by [factory] (overrides the kernel default). */
    fun setFactoryRallyPoint(factory: Entity, xMilli: Long, yMilli: Long) {
        factory.factoryRallyXMilli = xMilli
        factory.factoryRallyYMilli = yMilli
    }

    // ---------------------------------------------------------------
    // Slice 17: construction + builder orders + repair.
    //
    // Placement validity and construction follow the retail data:
    // the footprint is the circle of the template's
    // GeometryMajorRadius (the exact rule the passability grid paints
    // for map structures and [unblockStructureFootprint] clears on
    // death); the site must sit on passable cells, clear of every
    // other alive entity's body circle, at least
    // [BuildRules.minDistFromEdgeMilli] inside the playable area, and
    // on ground whose height spread across the footprint stays within
    // [BuildRules.allowedHeightVariationMilli]. A template declaring
    // CANNOT_BUILD_NEAR_SUPPLIES additionally keeps
    // [BuildRules.supplyBuildBorderMilli] of footprint gap from every
    // supply source.
    //
    // Who builds: the US/China dozers stay at the site for the whole
    // build (construction advances only while the assigned builder is
    // in reach). GLA structures (template Side = GLA) self-construct:
    // the worker must still travel to the site and initiate it, then
    // it is free and the site completes on its own — the retail GLA
    // rule (its builder is an infantry worker, not a vehicle dozer;
    // the data side of the same fact is that every GLA structure's
    // EnergyProduction is 0 and GLA has no power plants at all).
    // ---------------------------------------------------------------

    /** True when [e] is a live builder unit: mobile, with the DOZER kindOf (all three retail builders carry it). */
    fun isBuilder(e: Entity): Boolean =
        e.alive && !e.isStatic && "DOZER" in e.template.kindOf

    /**
     * Why [template] cannot be placed at (xMilli, yMilli) for
     * [ownerId], or null when the placement is legal. Pure query —
     * the same check the Android placement ghost and the AI's
     * candidate scan consult, so every layer agrees.
     */
    fun validatePlacement(template: ObjectTemplate, xMilli: Long, yMilli: Long, ownerId: Int): String? {
        if (!template.isStructure) return "not a structure"
        if (template.maxHealthMilli == null) return "structure has no health"
        val w = world
        if (w != null) {
            val edge = buildRules.minDistFromEdgeMilli
            if (xMilli < edge || yMilli < edge ||
                xMilli > w.playableWidthMilli - edge || yMilli > w.playableHeightMilli - edge
            ) return "too close to the map edge"
        }
        val radius = template.geometryMajorRadiusMilli ?: Entity.DEFAULT_RADIUS_MILLI
        // Entity overlap is reported before terrain: aiming at an
        // existing structure (whose footprint cells are blocked)
        // should say "overlaps", not "terrain".
        for (o in _entities) {
            if (!o.alive) continue
            val orad = o.radiusMilli
            if (distMilli(xMilli, yMilli, o.xMilli, o.yMilli) < radius + orad) {
                return if (o.isStatic) "overlaps another structure" else "blocked by a unit"
            }
        }
        // Supply border (slice 17): a template declaring
        // CANNOT_BUILD_NEAR_SUPPLIES — every FS_SUPPLY_CENTER in the
        // corpus carries it, 15 of 15 — may not be placed with a
        // footprint gap to a supply source smaller than GameData's
        // SupplyBuildBorder.
        if ("CANNOT_BUILD_NEAR_SUPPLIES" in template.kindOf) {
            for (o in _entities) {
                if (!o.alive) continue
                if (o.template.name.lowercase() !in SUPPLY_SOURCE_NAMES) continue
                val gap = distMilli(xMilli, yMilli, o.xMilli, o.yMilli) - radius - o.radiusMilli
                if (gap < buildRules.supplyBuildBorderMilli) return "too close to supplies"
            }
        }
        val grid = passability
        if (grid != null) {
            val (scx, scy) = grid.cellOf(xMilli, yMilli)
            val cellRadius = (radius / PassabilityGrid.CELL_MILLI).toInt() + 1
            val r2 = radius * radius
            var minH = Long.MAX_VALUE
            var maxH = Long.MIN_VALUE
            for (ty in scy - cellRadius..scy + cellRadius) {
                for (tx in scx - cellRadius..scx + cellRadius) {
                    val (cx, cy) = grid.centerOf(tx, ty)
                    val dx = cx - xMilli
                    val dy = cy - yMilli
                    if (dx * dx + dy * dy > r2) continue
                    if (!grid.inBounds(tx, ty)) return "outside the playable area"
                    if (!grid.isPassable(tx, ty)) return "terrain is not buildable there"
                    if (w != null) {
                        val h = w.groundHeightMilliAt(cx, cy)
                        if (h < minH) minH = h
                        if (h > maxH) maxH = h
                    }
                }
            }
            if (w != null && maxH - minH > buildRules.allowedHeightVariationMilli) {
                return "ground is not flat enough"
            }
        }
        return null
    }

    /**
     * Order [builder] (owned by [player]) to raise [template] at
     * (xMilli, yMilli): validates the placement, deducts the full
     * BuildCost, spawns the site at foundation health, blocks its
     * footprint cells, and sends the builder to it. Returns the site,
     * or null when any check fails (no cash is taken on failure).
     */
    fun placeConstruction(
        player: SimPlayer, builder: Entity, template: ObjectTemplate, xMilli: Long, yMilli: Long
    ): Entity? {
        if (!isBuilder(builder) || builder.ownerId != player.id) return null
        if (validatePlacement(template, xMilli, yMilli, player.id) != null) return null
        if (player.cash < template.buildCost) return null
        player.cash -= template.buildCost
        val site = spawnStatic(template, xMilli, yMilli, player.id)
        val totalBase = durationTicks(template.buildTimeTicks)
        val speed = buildRules.buildSpeedMilli.coerceAtLeast(1L)
        site.constructionTotalTicks =
            ((totalBase.toLong() * 1000 + speed - 1) / speed).toInt().coerceAtLeast(1)
        site.constructionDoneTicks = 0
        site.constructionInitiated = false
        site.healthMilli = constructionCapMilli(site, 0)
        blockStructureFootprint(site)
        assignBuilder(builder, site)
        _events += SimEvent.ConstructionPlaced(tick, site.id, player.id, template.name, template.buildCost)
        return site
    }

    /**
     * Assign [builder] to the under-construction [site] (fresh
     * placement calls this; it is also the resume path for a site
     * whose builder died or was pulled away). The builder paths to
     * the site's edge; any previous assignment of either side is
     * released first. A hauling builder leaves the supply loop.
     */
    fun assignBuilder(builder: Entity, site: Entity): Boolean {
        if (!isBuilder(builder)) return false
        if (!site.alive || !site.isStatic || !site.underConstruction) return false
        if (site.ownerId < 0 || builder.ownerId != site.ownerId) return false
        detachBuilder(builder)
        val prev = entity(site.constructionBuilderId)
        if (prev != null && prev.buildSiteId == site.id) prev.buildSiteId = -1
        if (builder.supplyPhase != null) cancelSupplyHaul(builder)
        builder.buildSiteId = site.id
        builder.repairTargetId = -1
        site.constructionBuilderId = builder.id
        val (ax, ay) = buildApproachPoint(builder, site)
        builder.order = Order.MoveTo(ax, ay)
        return true
    }

    /**
     * Release [builder] from its construction and repair assignments
     * (the sites keep their progress; a US/China site pauses until a
     * builder is assigned again, an initiated GLA site continues on
     * its own). Called by the order layers before re-tasking a
     * builder, and when its site is cancelled or destroyed.
     */
    fun detachBuilder(builder: Entity) {
        val siteId = builder.buildSiteId
        if (siteId >= 0) {
            entity(siteId)?.let { if (it.constructionBuilderId == builder.id) it.constructionBuilderId = -1 }
            builder.buildSiteId = -1
        }
        builder.repairTargetId = -1
        builder.repairAccum = 0
    }

    /**
     * Cancel the under-construction [site] for [player]: the site is
     * removed (its footprint unblocks, its builder is released) and
     * the player is refunded the UN-BUILT fraction of the BuildCost —
     * cost x (total - done) / total, integer-truncated (a site
     * cancelled before its builder arrives refunds in full; one
     * cancelled at the last tick refunds nothing). Returns false when
     * the site is not the player's live construction site.
     */
    fun cancelConstruction(player: SimPlayer, site: Entity): Boolean {
        if (!site.alive || !site.underConstruction || site.ownerId != player.id) return false
        val refund = site.template.buildCost *
            (site.constructionTotalTicks - site.constructionDoneTicks) / site.constructionTotalTicks
        player.cash += refund
        val b = entity(site.constructionBuilderId)
        if (b != null && b.buildSiteId == site.id) b.buildSiteId = -1
        site.constructionBuilderId = -1
        site.constructionTotalTicks = 0
        site.constructionDoneTicks = 0
        site.alive = false
        unblockStructureFootprint(site)
        _events += SimEvent.ConstructionCancelled(tick, site.id, player.id, site.template.name, refund)
        return true
    }

    /**
     * Sell the COMPLETED structure [structure] for [player]
     * (slice 28, the control bar's SELL button): the structure is
     * removed and the player is refunded its sell value — the
     * template's `RefundValue` when it declares a non-zero one
     * (Default_Object.ini's own field comment: "Sell value (0 =
     * use default)"), else [sellPercentageTenThousandths] of its
     * BuildCost (GameData.ini `SellPercentage` = 50%, "You get
     * this percentage back of the cost to build"), integer-truncated.
     *
     * Removal unwinds everything the structure fed, through the
     * same state the destruction path maintains: its footprint
     * unblocks, its factory queue is dropped (queued items are
     * lost WITHOUT refund — the slice-4 destruction rule; a sale
     * is a deliberate removal, not a queue cancellation), builders
     * repairing it are released, and haulers depositing at it
     * leave the supply loop. Power is accounted live from alive
     * structures ([powerState]), so a sold plant/defense stops
     * producing/consuming the moment it is gone. An
     * under-construction site refuses: cancelling a site is
     * [cancelConstruction]'s separate, already-modeled path.
     *
     * Returns the refund, or -1 when the sale is refused (not the
     * player's, not a structure, dead, or under construction).
     */
    fun sellStructure(player: SimPlayer, structure: Entity): Int {
        if (!structure.alive || !structure.isStatic || structure.ownerId != player.id ||
            structure.underConstruction
        ) {
            return -1
        }
        val template = structure.template
        val refund = if (template.refundValue > 0) {
            template.refundValue
        } else {
            (template.buildCost.toLong() * sellPercentageTenThousandths / 10_000L).toInt()
        }
        player.cash += refund
        structure.factoryQueue.clear()
        for (e in _entities) {
            if (!e.alive) continue
            if (e.repairTargetId == structure.id) {
                e.repairTargetId = -1
                e.repairAccum = 0
                if (e.order is Order.MoveTo) e.order = Order.Idle
            }
            if (e.supplyCenterId == structure.id && e.supplyPhase != null) cancelSupplyHaul(e)
        }
        structure.alive = false
        unblockStructureFootprint(structure)
        _events += SimEvent.Sold(tick, structure.id, player.id, template.name, refund)
        return refund
    }

    /**
     * Cancel the queued item at [index] (0 = the head) of
     * [factory]'s production queue for [player] (slice 28, the
     * CANCEL_UNIT_BUILD / CANCEL_UPGRADE buttons — one mechanism
     * for unit and research items alike, as the queue itself is
     * shared since slice 20).
     *
     * Refund rule — the kernel's standing tick-fraction principle,
     * the one construction cancellation has applied since slice
     * 17 (refund = cost x un-built fraction): an item that never
     * started (index > 0 — only the head ever counts down) refunds
     * its FULL cost; the head refunds cost x remainingTicks /
     * totalTicks, integer-truncated (the elapsed fraction is the
     * work the factory already did). No INI field carries a
     * separate production-cancel percentage — GameData's only
     * refund constants are RefundPercent/SellPercentage, both
     * documented in the data as the SELL rule — so the fraction
     * rule is the measured-principle application, declared here,
     * not a data quote.
     *
     * Returns the refund, or -1 when refused (not the player's
     * live factory, or no item at [index]).
     */
    fun cancelFactoryQueueItem(player: SimPlayer, factory: Entity, index: Int): Int {
        if (!factory.alive || !factory.isStatic || factory.ownerId != player.id) return -1
        if (index < 0 || index >= factory.factoryQueue.size) return -1
        val item = factory.factoryQueue[index]
        val cost = item.template?.buildCost ?: item.upgrade?.buildCost ?: 0
        val refund = if (index == 0 && item.totalTicks > 0) {
            (cost.toLong() * item.remainingTicks / item.totalTicks).toInt()
        } else {
            cost
        }
        factory.factoryQueue.removeAt(index)
        player.cash += refund
        _events += SimEvent.QueueCancelled(
            tick, factory.id, player.id, item.displayName, refund, item.upgrade != null
        )
        return refund
    }

    /**
     * Order [builder] to repair the damaged friendly structure
     * [target]: the builder paths to its edge and restores health at
     * the builder template's `RepairHealthPercentPerSecond` of the
     * target's max health per second (2% for all three retail
     * builders), free of charge — the retail dozer rule. Returns
     * false for invalid pairings (not a builder, foreign/dead/full/
     * under-construction target).
     */
    fun orderRepair(builder: Entity, target: Entity): Boolean {
        if (!isBuilder(builder)) return false
        if (!target.alive || !target.isStatic || target.underConstruction) return false
        if (target.ownerId < 0 || builder.ownerId != target.ownerId) return false
        val maxHp = target.template.maxHealthMilli ?: return false
        if (target.healthMilli >= maxHp) return false
        if (builder.template.repairPercentPerSecondTenThousandths <= 0) return false
        detachBuilder(builder)
        if (builder.supplyPhase != null) cancelSupplyHaul(builder)
        builder.repairTargetId = target.id
        builder.repairAccum = 0
        val (ax, ay) = buildApproachPoint(builder, target)
        builder.order = Order.MoveTo(ax, ay)
        return true
    }

    /** Health cap of a construction site after [doneTicks] of progress: an exact integer ramp 1/(total+1) .. total/(total+1) of max health, with completion setting full health. */
    private fun constructionCapMilli(site: Entity, doneTicks: Int): Long {
        val maxHp = site.template.maxHealthMilli ?: 0L
        val total = site.constructionTotalTicks
        if (total <= 0) return maxHp
        return (maxHp * (doneTicks + 1) / (total + 1)).coerceAtLeast(1L)
    }

    /** Where a builder stands to work on [site]: on the line from the site's centre toward the builder, just outside both body circles. */
    private fun buildApproachPoint(builder: Entity, site: Entity): Pair<Long, Long> {
        val reach = site.radiusMilli + builder.radiusMilli + BUILD_APPROACH_STANDOFF_MILLI
        val dx = builder.xMilli - site.xMilli
        val dy = builder.yMilli - site.yMilli
        val dist = isqrt(dx * dx + dy * dy)
        if (dist <= 0) return (site.xMilli + reach) to site.yMilli
        return (site.xMilli + dx * reach / dist) to (site.yMilli + dy * reach / dist)
    }

    /** True when [builder] is close enough to [site] to work on it (centre distance within both radii + the reach margin). */
    private fun inBuildRange(builder: Entity, site: Entity): Boolean =
        distMilli(builder.xMilli, builder.yMilli, site.xMilli, site.yMilli) <=
            site.radiusMilli + builder.radiusMilli + BUILD_REACH_MILLI

    /** Block a placed structure's footprint cells (the inverse of [unblockStructureFootprint], same circle rule). */
    private fun blockStructureFootprint(e: Entity) {
        val grid = passability ?: return
        val radius = e.template.geometryMajorRadiusMilli ?: Entity.DEFAULT_RADIUS_MILLI
        val (scx, scy) = grid.cellOf(e.xMilli, e.yMilli)
        val cellRadius = (radius / PassabilityGrid.CELL_MILLI).toInt() + 1
        val r2 = radius * radius
        for (ty in maxOf(0, scy - cellRadius)..minOf(grid.height - 1, scy + cellRadius)) {
            for (tx in maxOf(0, scx - cellRadius)..minOf(grid.width - 1, scx + cellRadius)) {
                val (cx, cy) = grid.centerOf(tx, ty)
                val dx = cx - e.xMilli
                val dy = cy - e.yMilli
                if (dx * dx + dy * dy <= r2) {
                    val i = ty * grid.width + tx
                    grid.reasons[i] = grid.reasons[i] or PassabilityGrid.REASON_STRUCTURE
                }
            }
        }
    }

    /**
     * Advance every construction site and repair assignment by one
     * tick (step phase 1.5, before entity movement so a builder that
     * arrives this tick starts work next tick — the kernel's usual
     * one-phase lag).
     */
    private fun advanceConstructionAndRepairs() {
        for (e in _entities) {
            if (e.alive && e.underConstruction) advanceConstructionOf(e)
        }
        for (e in _entities) {
            if (e.alive && e.repairTargetId >= 0) advanceRepairOf(e)
        }
    }

    private fun advanceConstructionOf(site: Entity) {
        val selfBuild = site.template.side?.equals("GLA", ignoreCase = true) == true
        var active = selfBuild && site.constructionInitiated
        if (!active) {
            val b = entity(site.constructionBuilderId)
            if (b == null || !b.alive || b.buildSiteId != site.id) {
                // Builder died or was re-tasked: the site waits (a
                // fresh assignBuilder resumes it). An initiated GLA
                // site never waits — handled by the selfBuild arm.
                if (site.constructionBuilderId >= 0) site.constructionBuilderId = -1
            } else if (inBuildRange(b, site)) {
                active = true
                if (!site.constructionInitiated) {
                    site.constructionInitiated = true
                    if (selfBuild) {
                        // GLA: the worker touches the foundation and
                        // walks away free; the site self-completes.
                        b.buildSiteId = -1
                        site.constructionBuilderId = -1
                        if (b.order is Order.MoveTo) b.order = Order.Idle
                    }
                }
            }
        }
        if (!active) return
        val prevCap = constructionCapMilli(site, site.constructionDoneTicks)
        site.constructionDoneTicks++
        val cap = constructionCapMilli(site, site.constructionDoneTicks)
        if (site.healthMilli < cap) {
            site.healthMilli = minOf(cap, site.healthMilli + (cap - prevCap))
        }
        if (site.constructionDoneTicks >= site.constructionTotalTicks) {
            val b = entity(site.constructionBuilderId)
            if (b != null && b.buildSiteId == site.id) b.buildSiteId = -1
            site.constructionBuilderId = -1
            site.constructionTotalTicks = 0
            site.constructionDoneTicks = 0
            site.healthMilli = site.template.maxHealthMilli ?: site.healthMilli
            _events += SimEvent.ConstructionCompleted(tick, site.id, site.ownerId, site.template.name)
        }
    }

    private fun advanceRepairOf(builder: Entity) {
        val target = entity(builder.repairTargetId)
        if (target == null || !target.alive || target.underConstruction) {
            builder.repairTargetId = -1
            builder.repairAccum = 0
            return
        }
        val maxHp = target.template.maxHealthMilli ?: 0L
        if (target.healthMilli >= maxHp) {
            builder.repairTargetId = -1
            builder.repairAccum = 0
            if (builder.order is Order.MoveTo) builder.order = Order.Idle
            return
        }
        if (!inBuildRange(builder, target)) return
        // 2%-of-max-per-second style rate from the builder template,
        // integrated with a remainder accumulator (integer-exact at
        // any tick rate): per tick the target gains
        // maxHp x pct / (10000 x ticksPerSecond).
        builder.repairAccum += maxHp * builder.template.repairPercentPerSecondTenThousandths
        val denom = 10_000L * ticksPerSecond
        val heal = builder.repairAccum / denom
        builder.repairAccum -= heal * denom
        if (heal > 0) target.healthMilli = minOf(maxHp, target.healthMilli + heal)
    }

    /**
     * Where a unit finished at [factory] appears: its production door.
     * With a passability grid, the nearest passable cell to the factory's
     * own cell (Chebyshev rings outward, row-major within a ring —
     * deterministic), so a factory standing inside its own footprint or
     * on painted terrain still delivers onto open ground; the search
     * falls back to the factory position when no cell within
     * [FACTORY_SPAWN_SEARCH_RADIUS] is passable. Without a grid, the
     * deterministic rally-offset pattern around the factory is used
     * (same shape as the player-home spawner).
     */
    private fun factorySpawnPosition(factory: Entity): Pair<Long, Long> {
        val grid = passability
        if (grid == null) {
            val idx = factory.factoryProducedCount
            val dx = ((idx % 3) - 1) * 30_000L
            val dy = (idx / 3) * 30_000L
            return (factory.xMilli + dx) to (factory.yMilli + dy)
        }
        val (fx, fy) = grid.cellOf(factory.xMilli, factory.yMilli)
        for (ring in 0..FACTORY_SPAWN_SEARCH_RADIUS) {
            for (ty in fy - ring..fy + ring) {
                for (tx in fx - ring..fx + ring) {
                    if (maxOf(abs(tx - fx), abs(ty - fy)) != ring) continue
                    if (grid.isPassable(tx, ty)) return grid.centerOf(tx, ty)
                }
            }
        }
        return factory.xMilli to factory.yMilli
    }

    /**
     * The point a unit produced by [factory] rallies to: the factory's
     * override when set, else the kernel default — from the factory's
     * edge toward the playable area's centre (world known), or a +x
     * standoff (no world), at [Entity.radiusMilli] + [RALLY_STANDOFF_MILLI].
     */
    private fun factoryRallyPoint(factory: Entity): Pair<Long, Long> {
        val rx = factory.factoryRallyXMilli
        val ry = factory.factoryRallyYMilli
        if (rx != null && ry != null) return rx to ry
        val standoff = factory.radiusMilli + RALLY_STANDOFF_MILLI
        val w = world ?: return (factory.xMilli + standoff) to factory.yMilli
        val cx = w.playableWidthMilli / 2
        val cy = w.playableHeightMilli / 2
        val dx = cx - factory.xMilli
        val dy = cy - factory.yMilli
        val dist = isqrt(dx * dx + dy * dy)
        if (dist <= 0) return (factory.xMilli + standoff) to factory.yMilli
        return (factory.xMilli + dx * standoff / dist) to (factory.yMilli + dy * standoff / dist)
    }

    /**
     * Order production of [template] for [player]. The full BuildCost is
     * deducted immediately and the unit spawns at the player's home anchor
     * after BuildTime ticks of queue time. Returns false (and logs
     * [SimEvent.ProduceRejected]) when the player cannot afford it — cash
     * can never go negative.
     */
    fun orderProduction(player: SimPlayer, template: ObjectTemplate): Boolean {
        if (player.cash < template.buildCost) {
            _events += SimEvent.ProduceRejected(tick, player.id, template.name, template.buildCost, player.cash)
            return false
        }
        player.cash -= template.buildCost
        player.queue.addLast(SimPlayer.ProductionItem(template, durationTicks(template.buildTimeTicks)))
        _events += SimEvent.ProduceStart(tick, player.id, template.name, template.buildCost)
        return true
    }

    /**
     * Advance one production queue head by one tick under the owner's
     * current power factor; returns true when the item completes this
     * tick. With no power model — or a fully powered owner — this is
     * the exact legacy one-per-tick decrement; at low power the
     * fractional factor accumulates inside the item instead, keeping
     * the countdown integer-exact.
     */
    private fun advanceProductionItem(item: SimPlayer.ProductionItem, ownerId: Int): Boolean {
        val m = powerModel ?: run {
            item.remainingTicks--
            return item.remainingTicks <= 0
        }
        val factor = stepPower[ownerId]?.let { speedFactor(m, it) } ?: 10_000
        if (factor >= 10_000) {
            item.remainingTicks--
        } else {
            item.slowAccumTenThousandths += factor
            val whole = item.slowAccumTenThousandths / 10_000
            item.slowAccumTenThousandths -= whole * 10_000
            item.remainingTicks -= whole
        }
        return item.remainingTicks <= 0
    }

    fun step() {
        tick++

        // ---- 0. power snapshot (slice 17; only with a power model) ----
        stepPower = if (powerModel != null) {
            val m = LinkedHashMap<Int, PowerState>()
            for (p in _players.values) m[p.id] = powerState(p.id)
            m
        } else {
            emptyMap()
        }

        // ---- 1. production ----
        for (p in _players.values) {
            val head = p.queue.firstOrNull() ?: continue
            if (advanceProductionItem(head, p.id)) {
                p.queue.removeFirst()
                // Deterministic rally offsets around the home anchor.
                val idx = p.producedCount++
                val dx = ((idx % 3) - 1) * 30_000L
                val dy = (idx / 3) * 30_000L
                val template = head.template ?: continue
                spawn(template, p.id, p.homeXMilli + dx, p.homeYMilli + dy, produced = true)
            }
        }
        // Factory queues (slice 4): each producing structure advances
        // its own serial queue in entity id order. The snapshot list is
        // taken first because completions append new entities.
        for (f in _entities.filter { it.factoryQueue.isNotEmpty() }) {
            if (!f.alive) continue
            val head = f.factoryQueue.first()
            if (advanceProductionItem(head, f.ownerId)) {
                f.factoryQueue.removeFirst()
                val upgrade = head.upgrade
                if (upgrade != null) {
                    // Slice 20: a research item applies its scope —
                    // PLAYER upgrades land on the owner, OBJECT
                    // upgrades on this factory entity itself.
                    val scope = head.researchScope ?: ResearchScope.PLAYER
                    when (scope) {
                        ResearchScope.PLAYER ->
                            _players[f.ownerId]?.researchedUpgrades?.add(upgrade.name.lowercase())
                        ResearchScope.OBJECT ->
                            f.objectUpgrades.add(upgrade.name.lowercase())
                    }
                    _events += SimEvent.ResearchCompleted(
                        tick, f.id, f.ownerId, upgrade.name, scope.name
                    )
                } else {
                    val template = head.template ?: continue
                    val (sx, sy) = factorySpawnPosition(f)
                    val unit = spawn(template, f.ownerId, sx, sy, produced = true)
                    f.factoryProducedCount++
                    val (rx, ry) = factoryRallyPoint(f)
                    unit.order = Order.MoveTo(rx, ry)
                }
            }
        }

        // ---- 1.5 construction + repairs (slice 17) ----
        advanceConstructionAndRepairs()

        // ---- 1.6 superweapon charge (slice 20) ----
        // A completed superweapon structure charges toward its
        // spec's reload; the count pauses while its owner is
        // low-power (only meaningful with a power model present —
        // the structures draw -10 in the data, and a side that
        // cannot power them cannot fire them in retail either).
        // Inert unless a superweapon template exists in the match.
        for (e in _entities) {
            val spec = e.template.superweapon ?: continue
            if (!e.alive || e.underConstruction) continue
            val full = durationTicks(spec.reloadTicks)
            if (e.swChargeTicks >= full) continue
            if (powerModel != null && stepPower[e.ownerId]?.lowPower == true) continue
            e.swChargeTicks++
            if (e.swChargeTicks >= full) {
                _events += SimEvent.SuperweaponCharged(tick, e.id, e.ownerId, spec.powerName)
            }
        }

        // ---- 1.65 general-power charge (slice 29) ----
        // Per player per power (the retail SharedSyncedTimer model):
        // a power accrues only while it is UNLOCKED (its
        // RequiredScience owned, or none declared) and a completed
        // carrier structure is alive — the delivery module lives on
        // the carrier. Inert unless the scenario passes a
        // SpecialPower catalog, so standard scenarios are untouched.
        if (generalPowerTemplates.isNotEmpty()) {
            for (p in _players.values) {
                val carried = LinkedHashMap<String, GeneralPowerSpec>()
                for (e in _entities) {
                    if (!e.alive || e.underConstruction || e.ownerId != p.id) continue
                    for (spec in e.template.generalPowers) {
                        carried.putIfAbsent(spec.powerName.lowercase(), spec)
                    }
                }
                for ((key, spec) in carried) {
                    val req = spec.requiredScience
                    if (req != null && !scienceOwned(p, req)) continue
                    val full = durationTicks(spec.reloadTicks)
                    val cur = p.generalPowerChargeTicks[key] ?: 0
                    if (cur >= full) continue
                    val next = cur + 1
                    p.generalPowerChargeTicks[key] = next
                    if (next >= full) {
                        _events += SimEvent.GeneralPowerCharged(tick, p.id, spec.powerName)
                    }
                }
            }
        }

        // ---- 2. entities ----
        for (e in _entities) {
            if (!e.alive || !e.canFight) continue
            if (e.cooldownTicks > 0) e.cooldownTicks--
            val weapon = e.template.weapon

            // Target: keep the current one while it is alive and in range,
            // else acquire the nearest targetable enemy in weapon range
            // (slice-3 rule: mobiles AND statics are targetable; id order,
            // strict < keeps the lowest id on ties).
            var target: Entity? = null
            if (weapon != null) {
                val cur = if (e.targetId >= 0) entity(e.targetId) else null
                if (cur != null && cur.alive && cur.ownerId != e.ownerId &&
                    distMilli(e.xMilli, e.yMilli, cur.xMilli, cur.yMilli) <= weapon.attackRangeMilli &&
                    canDamage(e, cur)
                ) {
                    target = cur
                } else {
                    var best: Entity? = null
                    var bestD2 = Long.MAX_VALUE
                    val range2 = weapon.attackRangeMilli * weapon.attackRangeMilli
                    for (o in _entities) {
                        if (!o.targetable || o.ownerId == e.ownerId || o.id == e.id) continue
                        // Slice 20: never auto-acquire a target the
                        // weapon cannot hurt at all (armor multiplier
                        // 0) — the measured Kell pin: SNIPER vs
                        // StructureArmor's SNIPER 0% meant 61 shots
                        // for exactly 0 damage, forever.
                        if (!canDamage(e, o)) continue
                        val dx = o.xMilli - e.xMilli
                        val dy = o.yMilli - e.yMilli
                        val d2 = dx * dx + dy * dy
                        if (d2 <= range2 && d2 < bestD2) { bestD2 = d2; best = o }
                    }
                    target = best
                    e.targetId = best?.id ?: -1
                }
            }

            // Fire. Slice 17: with a power model, an underpowered
            // side's POWERED statics (the retail base defenses carry
            // the POWERED kindOf — the engine's DISABLED_UNDERPOWERED
            // state) hold their fire while the side is low on power;
            // targeting above still runs, so they resume the moment
            // power returns.
            val powerless = powerModel != null && e.isStatic && e.ownerId >= 0 &&
                "POWERED" in e.template.kindOf && stepPower[e.ownerId]?.lowPower == true
            if (target != null && weapon != null && e.cooldownTicks == 0 && !powerless) {
                projectiles += Projectile(
                    nextProjectileId++, e.id, e.ownerId, target.id,
                    e.xMilli, e.yMilli, weapon
                )
                totalShotsFired++
                _events += SimEvent.Fire(tick, e.id, target.id, weapon.name)
                if (weapon.clipSize > 0) {
                    e.shotsInClip++
                    if (e.shotsInClip >= weapon.clipSize) {
                        e.shotsInClip = 0
                        e.cooldownTicks = durationTicks(maxOf(weapon.clipReloadTicks, weapon.delayTicks))
                    } else {
                        e.cooldownTicks = durationTicks(weapon.delayTicks)
                    }
                } else {
                    e.cooldownTicks = durationTicks(weapon.delayTicks)
                }
            }

            // Movement (mobiles only; statics never move). With a
            // passability grid, orders route through A* (followPath);
            // without one, the slice-1 straight line is kept.
            val speed = e.template.speedMilliPerSec
            if (e.combatant && speed > 0) {
                when (val ord = e.order) {
                    is Order.GuardTo -> advanceGuard(e, ord)
                    is Order.MoveTo -> {
                        // Move orders keep moving even with a target in range (fire on the move).
                        val arrived = if (passability != null) {
                            followPath(e, ord.xMilli, ord.yMilli, destinationGoal = true, arrivalRule = true)
                        } else {
                            // Slice 20 arrival rule (straight-line
                            // path): a mover that cannot get closer to
                            // its point for the stall window counts as
                            // arrived (see ARRIVAL_STALL_BASE_TICKS).
                            // Builder assignments keep strict arrival:
                            // a site's work range is measured off the
                            // exact approach point.
                            moveToward(e, ord.xMilli, ord.yMilli) ||
                                (e.buildSiteId < 0 && e.repairTargetId < 0 &&
                                    movementStalled(e, ord.xMilli, ord.yMilli))
                        }
                        if (arrived) e.order = Order.Idle
                    }
                    is Order.AttackMoveTo -> {
                        if (target == null) {
                            // Slice 20: a dropped chase's ignore lasts
                            // only while this exact order stands.
                            if (e.ignoredChaseOrder != ord) {
                                e.ignoredChaseId = -1
                                e.ignoredChaseOrder = null
                            }
                            var seen = weapon?.let {
                                nearestEnemyWithin(e, e.template.visionRangeMilli, e.ignoredChaseId)
                            }
                            if (seen != null) {
                                // Chase-progress tracking (slice 20).
                                val d = distMilli(e.xMilli, e.yMilli, seen.xMilli, seen.yMilli)
                                if (e.chaseTargetId != seen.id) {
                                    e.chaseTargetId = seen.id
                                    e.chaseBestDistMilli = d
                                    e.chaseStallTicks = 0
                                    e.chaseFailTicks = 0
                                } else if (d <= e.chaseBestDistMilli - PROGRESS_EPSILON_MILLI) {
                                    e.chaseBestDistMilli = d
                                    e.chaseStallTicks = 0
                                } else {
                                    e.chaseStallTicks++
                                }
                            }
                            if (passability != null) {
                                if (seen != null) {
                                    followPath(e, seen.xMilli, seen.yMilli, destinationGoal = false)
                                } else if (followPath(
                                        e, ord.xMilli, ord.yMilli,
                                        destinationGoal = true, arrivalRule = true
                                    )
                                ) {
                                    e.order = Order.Idle
                                }
                            } else {
                                if (seen != null) {
                                    moveToward(e, seen.xMilli, seen.yMilli)
                                } else if (moveToward(e, ord.xMilli, ord.yMilli) ||
                                    (e.buildSiteId < 0 && e.repairTargetId < 0 &&
                                        movementStalled(e, ord.xMilli, ord.yMilli))
                                ) {
                                    e.order = Order.Idle
                                }
                            }
                            if (seen != null) {
                                // Chase-drop verdict (after this tick's
                                // move, so the plan-failure flag is
                                // current). Two measured grounds:
                                //  (1) the chase plan itself keeps
                                //      failing — the enemy stands in a
                                //      blocked pocket no path reaches
                                //      (the slice-18 neutral pin);
                                //  (2) no epsilon progress for the drop
                                //      window — UNLESS the chase is a
                                //      siege of the order's own
                                //      destination (the enemy stands at
                                //      the destination, within firing
                                //      distance of it): a besieger
                                //      queued in the crowd outside
                                //      weapon range is not diverted,
                                //      it is doing its job, and
                                //      dropping it made the target
                                //      permanently immune (slice-20
                                //      BuildProbe trace: the last
                                //      enemy structure took zero damage
                                //      for 40,000 ticks while 72,765
                                //      PathFailed events churned).
                                if (passability != null && e.planAttemptFailed) {
                                    e.chaseFailTicks++
                                } else {
                                    e.chaseFailTicks = 0
                                }
                                val siege = distMilli(seen.xMilli, seen.yMilli, ord.xMilli, ord.yMilli) <=
                                    (weapon?.attackRangeMilli ?: 0L) + seen.radiusMilli + e.radiusMilli + 10_000L
                                val planDead = e.chaseFailTicks >= durationTicks(CHASE_FAIL_BASE_TICKS)
                                val stalledOut = !siege &&
                                    e.chaseStallTicks >= durationTicks(CHASE_DROP_BASE_TICKS)
                                if (planDead || stalledOut) {
                                    e.ignoredChaseId = seen.id
                                    e.ignoredChaseOrder = ord
                                    e.chaseTargetId = -1
                                    e.chaseBestDistMilli = Long.MAX_VALUE
                                    e.chaseStallTicks = 0
                                    e.chaseFailTicks = 0
                                    seen = null
                                }
                            }
                        }
                        // With a target in range: hold position and fire.
                    }
                    Order.Idle -> clearPath(e)
                }
            }

            // Supply haul state machine (trucks only; no-ops for others).
            if (e.supplyPhase != null) updateSupply(e)
        }

        // ---- 3. projectiles ----
        // Slice 20: due superweapon impacts land first, in the
        // order they were scheduled (insertion order).
        if (pendingImpacts.isNotEmpty()) {
            val due = pendingImpacts.filter { it.atTick <= tick }
            if (due.isNotEmpty()) {
                pendingImpacts.removeAll(due)
                for (impact in due) applySuperweaponImpact(impact)
            }
        }
        // Slice 29: due General's-power unit deliveries land in
        // scheduling order, with the impacts.
        if (pendingGeneralSpawns.isNotEmpty()) {
            val due = pendingGeneralSpawns.filter { it.atTick <= tick }
            if (due.isNotEmpty()) {
                pendingGeneralSpawns.removeAll(due)
                for (s in due) applyGeneralSpawn(s)
            }
        }
        for (p in projectiles) {
            if (p.done) continue
            val t = entity(p.targetId)
            if (t == null || !t.alive) { p.done = true; continue } // fizzle: target already dead
            val dx = t.xMilli - p.xMilli
            val dy = t.yMilli - p.yMilli
            val dist = isqrt(dx * dx + dy * dy)
            p.speedRemainder += p.weapon.weaponSpeedMilliPerSec
            val stepMilli = p.speedRemainder / ticksPerSecond
            p.speedRemainder %= ticksPerSecond
            if (dist <= maxOf(stepMilli, 1L)) {
                // Arrival at the target: full PrimaryDamage through its
                // armor, then splash around the impact point (slice 2).
                dealDamage(t, p.weapon, p.weapon.damageMilli)
                applySplash(t.xMilli, t.yMilli, p.weapon, primaryVictim = t)
                p.done = true
            } else {
                // Slice-3 interception: the travel segment may strike a
                // third party first. Rule (labeled): the first intersected
                // alive targetable entity along the segment — either side,
                // shooter excluded, intended target left to the arrival
                // rule — takes the full impact (splash then centres on it);
                // ties break to the lower entity id.
                val hit = interceptAlongSegment(p, dx, dy, dist, stepMilli)
                if (hit != null) {
                    dealDamage(hit, p.weapon, p.weapon.damageMilli)
                    applySplash(hit.xMilli, hit.yMilli, p.weapon, primaryVictim = hit)
                    _events += SimEvent.Intercept(tick, p.shooterId, hit.id, p.targetId)
                    p.done = true
                } else {
                    p.xMilli += dx * stepMilli / dist
                    p.yMilli += dy * stepMilli / dist
                }
            }
        }
        projectiles.removeAll { it.done }

        // ---- 4. separation (mobile combatants, pairs in id order) ----
        val mobiles = _entities.filter { it.alive && it.combatant && !it.isStatic }
        if (tick % separationIntervalTicks == 0)
        for (i in mobiles.indices) {
            for (j in i + 1 until mobiles.size) {
                val a = mobiles[i]
                val b = mobiles[j]
                val minDist = a.radiusMilli + b.radiusMilli
                val dx = b.xMilli - a.xMilli
                val dy = b.yMilli - a.yMilli
                val d2 = dx * dx + dy * dy
                if (d2 >= minDist * minDist) continue
                if (d2 == 0L) {
                    // Exactly stacked: split along +x deterministically.
                    val push = minDist / 2
                    displace(a, a.xMilli - push, a.yMilli)
                    displace(b, b.xMilli + (minDist - push), b.yMilli)
                    continue
                }
                val dist = isqrt(d2)
                val overlap = minDist - dist
                val pushA = overlap / 2
                val pushB = overlap - pushA
                displace(a, a.xMilli - dx * pushA / dist, a.yMilli - dy * pushA / dist)
                displace(b, b.xMilli + dx * pushB / dist, b.yMilli + dy * pushB / dist)
            }
        }
        // Ground the moved entities.
        for (e in mobiles) {
            e.zMilli = world?.groundHeightMilliAt(e.xMilli, e.yMilli) ?: e.zMilli
        }
    }

    fun run(ticks: Int) = repeat(ticks) { step() }

    private fun nearestEnemyWithin(e: Entity, rangeMilli: Long, excludeId: Int = -1): Entity? {
        var best: Entity? = null
        var bestD2 = Long.MAX_VALUE
        val range2 = rangeMilli * rangeMilli
        for (o in _entities) {
            if (!o.targetable || o.ownerId == e.ownerId || o.id == e.id || o.id == excludeId) continue
            // Slice 20: the chase never picks a target the weapon
            // cannot hurt (see canDamage) — chasing an immune neutral
            // was the other half of the slice-18 pin.
            if (!canDamage(e, o)) continue
            val dx = o.xMilli - e.xMilli
            val dy = o.yMilli - e.yMilli
            val d2 = dx * dx + dy * dy
            if (d2 <= range2 && d2 < bestD2) { bestD2 = d2; best = o }
        }
        return best
    }

    /**
     * Slice 28: the enemy a guarding unit engages this tick — the
     * nearest damageable enemy (the [canDamage] rule, as everywhere)
     * that stands within the guard radius of the ORDER'S ANCHOR and
     * within the guarder's own VisionRange, or null when the guarded
     * area is clear. Ties break by lower id (iteration order +
     * strict <), as in every kernel search. [Order.GuardTo.flyingOnly]
     * restricts the set to AIRCRAFT-kindOf enemies.
     */
    private fun guardFoe(e: Entity, ord: Order.GuardTo, radiusMilli: Long): Entity? {
        var best: Entity? = null
        var bestD2 = Long.MAX_VALUE
        val vision = e.template.visionRangeMilli
        val vision2 = vision * vision
        val radius2 = radiusMilli * radiusMilli
        for (o in _entities) {
            if (!o.targetable || o.ownerId == e.ownerId || o.id == e.id) continue
            if (ord.flyingOnly && "AIRCRAFT" !in o.template.kindOf) continue
            if (!canDamage(e, o)) continue
            val adx = o.xMilli - ord.xMilli
            val ady = o.yMilli - ord.yMilli
            if (adx * adx + ady * ady > radius2) continue
            val dx = o.xMilli - e.xMilli
            val dy = o.yMilli - e.yMilli
            val d2 = dx * dx + dy * dy
            if (d2 > vision2 || d2 >= bestD2) continue
            bestD2 = d2
            best = o
        }
        return best
    }

    /**
     * Slice 28: one tick of [Order.GuardTo] movement. Engaged (a
     * [guardFoe] exists): a pursuing guarder closes to weapon
     * range — firing itself is the loop's normal in-range path —
     * while a no-pursuit guarder holds its ground entirely. Clear:
     * the guarder walks back to its anchor and holds within its
     * body radius + [GUARD_RETURN_MARGIN_MILLI]. The order is
     * never completed or cleared here; guarding is a stance.
     */
    private fun advanceGuard(e: Entity, ord: Order.GuardTo) {
        val radius = if (ord.radiusMilli > 0) ord.radiusMilli else e.template.visionRangeMilli
        val foe = guardFoe(e, ord, radius)
        if (foe != null) {
            if (ord.pursue) {
                val weaponRange = e.template.weapon?.attackRangeMilli ?: 0L
                if (distMilli(e.xMilli, e.yMilli, foe.xMilli, foe.yMilli) > weaponRange) {
                    if (passability != null) {
                        followPath(e, foe.xMilli, foe.yMilli, destinationGoal = false)
                    } else {
                        moveToward(e, foe.xMilli, foe.yMilli)
                    }
                }
            }
            return
        }
        if (distMilli(e.xMilli, e.yMilli, ord.xMilli, ord.yMilli) >
            e.radiusMilli + GUARD_RETURN_MARGIN_MILLI
        ) {
            if (passability != null) {
                followPath(e, ord.xMilli, ord.yMilli, destinationGoal = true, arrivalRule = true)
            } else {
                moveToward(e, ord.xMilli, ord.yMilli)
            }
        }
    }

    /**
     * First alive targetable entity (other than the shooter and the
     * intended target) whose body intersects this tick's travel segment,
     * or null when the path is clear. Ordering: smallest projection
     * distance along the segment, then lowest entity id. Integer math in
     * whole world units (milli/1000) — the milli-scale cross terms would
     * overflow Long; 1-unit granularity is far below any entity radius.
     */
    private fun interceptAlongSegment(
        p: Projectile, dx: Long, dy: Long, dist: Long, stepMilli: Long
    ): Entity? {
        val ux = dx / 1000
        val uy = dy / 1000
        val udist = dist / 1000
        if (udist <= 0) return null
        val ustep = stepMilli / 1000
        var best: Entity? = null
        var bestDot = Long.MAX_VALUE
        for (c in _entities) {
            if (!c.targetable || c.id == p.shooterId || c.id == p.targetId) continue
            val rx = (c.xMilli - p.xMilli) / 1000
            val ry = (c.yMilli - p.yMilli) / 1000
            val dot = rx * ux + ry * uy
            if (dot < 0 || dot > ustep * udist) continue
            val r2 = rx * rx + ry * ry
            val rad = c.radiusMilli / 1000
            // perp^2 = r2 - (dot/udist)^2 <= rad^2, cleared of denominators.
            if (r2 * udist * udist - dot * dot > rad * rad * udist * udist) continue
            if (dot < bestDot || (dot == bestDot && c.id < (best?.id ?: Int.MAX_VALUE))) {
                bestDot = dot
                best = c
            }
        }
        return best
    }

    /**
     * Splash around an impact point. Rule (labeled, unchanged from slice
     * 2): the parsed weapon data carries no friendly-fire exemption,
     * matching ZH — EVERY alive targetable entity inside
     * PrimaryDamageRadius is hit, friend, foe, or the shooter itself,
     * except the primary victim (already applied at 100%, never
     * double-counted). Falloff is linear from 100% at the impact centre
     * to 0 at the radius edge; the data carries no falloff floor field,
     * so linear-to-0 is the documented rule. Victims are processed in
     * entity id order.
     */
    private fun applySplash(cx: Long, cy: Long, weapon: WeaponStats, primaryVictim: Entity) {
        val radius = weapon.damageRadiusMilli
        if (radius <= 0) return
        for (v in _entities) {
            if (!v.targetable || v.id == primaryVictim.id) continue
            val d = distMilli(cx, cy, v.xMilli, v.yMilli)
            if (d >= radius) continue
            val scale = (radius - d) * 10_000L / radius
            val raw = weapon.damageMilli * scale / 10_000L
            if (raw > 0) dealDamage(v, weapon, raw)
        }
    }

    /**
     * A destroyed structure stops blocking: clear exactly the
     * REASON_STRUCTURE bit on the cells its footprint covered. Other
     * reason bits on those cells (cliff, slope) are preserved — the cell
     * stays blocked for any remaining reason.
     */
    private fun unblockStructureFootprint(e: Entity) {
        val grid = passability ?: return
        val radius = e.template.geometryMajorRadiusMilli ?: Entity.DEFAULT_RADIUS_MILLI
        val (scx, scy) = grid.cellOf(e.xMilli, e.yMilli)
        val cellRadius = (radius / PassabilityGrid.CELL_MILLI).toInt() + 1
        val r2 = radius * radius
        for (ty in maxOf(0, scy - cellRadius)..minOf(grid.height - 1, scy + cellRadius)) {
            for (tx in maxOf(0, scx - cellRadius)..minOf(grid.width - 1, scx + cellRadius)) {
                val (cx, cy) = grid.centerOf(tx, ty)
                val dx = cx - e.xMilli
                val dy = cy - e.yMilli
                if (dx * dx + dy * dy <= r2) {
                    val i = ty * grid.width + tx
                    grid.reasons[i] = grid.reasons[i] and PassabilityGrid.REASON_STRUCTURE.inv()
                }
            }
        }
    }

    /** Advance one entity toward a point; returns true when it has arrived. Exact-average speed via remainder accumulation. */
    private fun moveToward(e: Entity, gx: Long, gy: Long): Boolean {
        val dx = gx - e.xMilli
        val dy = gy - e.yMilli
        val dist = isqrt(dx * dx + dy * dy)
        e.moveRemainder += e.template.speedMilliPerSec
        val stepMilli = e.moveRemainder / ticksPerSecond
        e.moveRemainder %= ticksPerSecond
        if (dist <= stepMilli) {
            e.xMilli = gx; e.yMilli = gy
            e.zMilli = world?.groundHeightMilliAt(gx, gy) ?: e.zMilli
            return true
        }
        if (dist > 0) {
            e.xMilli += dx * stepMilli / dist
            e.yMilli += dy * stepMilli / dist
            e.zMilli = world?.groundHeightMilliAt(e.xMilli, e.yMilli) ?: e.zMilli
        }
        return false
    }

    /**
     * Apply [rawDamageMilli] of [weapon]'s damage to [victim] through the
     * victim's armor multiplier for the weapon's DamageType; logs the
     * Damage (and Death) events and the running totals.
     */
    private fun dealDamage(victim: Entity, weapon: WeaponStats, rawDamageMilli: Long) {
        if (!victim.alive) return
        // Slice 20 (part 0): ImmortalBody fixtures take no damage at
        // all (retail semantics; see ObjectTemplate.immortal).
        if (victim.template.immortal) return
        val mult = victim.template.armor.multiplierFor(weapon.damageType)
        val applied = rawDamageMilli * mult / 10_000L
        victim.healthMilli -= applied
        totalDamageDealtMilli += applied
        _events += SimEvent.Damage(tick, victim.id, applied, mult, weapon.damageType, victim.healthMilli)
        if (victim.healthMilli <= 0 && victim.alive) {
            victim.alive = false
            totalDeaths++
            _events += SimEvent.Death(tick, victim.id, victim.template.name, victim.ownerId)
            // A killed truck's cargo is lost: no data rule for dropped
            // cargo exists in the extract set (its death modules carry
            // only FX/debris), so nothing is deposited.
            if (victim.isStatic) {
                unblockStructureFootprint(victim)
                // A destroyed factory takes its build queue with it:
                // queued items are lost, paid costs are not refunded
                // (labeled slice-4 rule — the kernel models no refunds).
                victim.factoryQueue.clear()
                // Slice 17: a destroyed construction site releases its
                // builder (the paid cost is sunk — no refund on death,
                // unlike an owner's cancel).
                if (victim.underConstruction) {
                    val b = entity(victim.constructionBuilderId)
                    if (b != null && b.buildSiteId == victim.id) b.buildSiteId = -1
                    victim.constructionBuilderId = -1
                    victim.constructionTotalTicks = 0
                    victim.constructionDoneTicks = 0
                }
            }
        }
    }

    /** Nearest alive supply-source static (SupplyDock/SupplyPile/...) to a point. */
    private fun nearestSupplySource(xMilli: Long, yMilli: Long): Entity? {
        var best: Entity? = null
        var bestD2 = Long.MAX_VALUE
        for (o in _entities) {
            if (!o.alive || !o.isStatic) continue
            if (o.template.name.lowercase() !in SUPPLY_SOURCE_NAMES) continue
            val dx = o.xMilli - xMilli
            val dy = o.yMilli - yMilli
            val d2 = dx * dx + dy * dy
            if (d2 < bestD2) { bestD2 = d2; best = o }
        }
        return best
    }

    /**
     * The supply-haul state machine for one truck, advanced once per tick
     * after its movement. Dwell times come from the template's
     * SupplyTruckAIUpdate module (centerDelayTicks one transaction at the
     * center; warehouseDelayTicksPerBox per box at the source); the payout
     * per box is [valuePerSupplyBox]. Supply sources are treated as
     * inexhaustible (labeled simplification — the extract set models
     * sources without box counts). A dead center leaves the truck waiting;
     * a dead source is replaced by the next-nearest one.
     */
    private fun updateSupply(e: Entity) {
        val spec = e.template.supplySpec ?: return
        val center = entity(e.supplyCenterId)
        if (center == null || !center.alive) {
            e.order = Order.Idle
            e.supplyEnRoute = false
            return
        }
        when (e.supplyPhase) {
            SupplyPhase.TO_SOURCE -> {
                var source = entity(e.supplySourceId)?.takeIf { it.alive }
                if (source == null) {
                    source = nearestSupplySource(e.xMilli, e.yMilli)
                    e.supplySourceId = source?.id ?: -1
                }
                if (source == null) {
                    e.order = Order.Idle
                    e.supplyEnRoute = false
                    return
                }
                if (!e.supplyEnRoute) {
                    e.order = Order.MoveTo(source.xMilli, source.yMilli)
                    e.supplyEnRoute = true
                } else if (e.order == Order.Idle) {
                    e.supplyEnRoute = false
                    e.supplyPhase = SupplyPhase.LOADING
                    e.supplyTimer = durationTicks(spec.maxBoxes * spec.warehouseDelayTicksPerBox)
                }
            }
            SupplyPhase.LOADING -> {
                if (--e.supplyTimer <= 0) {
                    e.supplyBoxes = spec.maxBoxes
                    e.supplyPhase = SupplyPhase.TO_CENTER
                    e.order = Order.MoveTo(center.xMilli, center.yMilli)
                    e.supplyEnRoute = true
                }
            }
            SupplyPhase.TO_CENTER -> {
                if (e.supplyEnRoute && e.order == Order.Idle) {
                    e.supplyEnRoute = false
                    e.supplyPhase = SupplyPhase.UNLOADING
                    e.supplyTimer = durationTicks(spec.centerDelayTicks)
                }
            }
            SupplyPhase.UNLOADING -> {
                if (--e.supplyTimer <= 0) {
                    val player = _players[e.ownerId]
                    if (player != null) {
                        val cash = e.supplyBoxes * valuePerSupplyBox
                        player.cash += cash
                        _events += SimEvent.SupplyDelivered(tick, player.id, e.id, e.supplyBoxes, cash)
                    }
                    e.supplyBoxes = 0
                    e.supplyPhase = SupplyPhase.TO_SOURCE
                }
            }
            null -> Unit
        }
    }

    /** Move [e] to a new position, unless a passability grid forbids the destination cell. */
    private fun displace(e: Entity, nx: Long, ny: Long) {
        val grid = passability
        if (grid != null && !grid.isPassableAt(nx, ny)) return
        e.xMilli = nx
        e.yMilli = ny
    }

    private fun clearPath(e: Entity) {
        e.pathPoints = null
        e.pathIndex = 0
        e.plannedOrder = null
        e.planGoalCell = null
    }

    /**
     * Advance [e] along its A* plan toward the goal point (gx, gy),
     * planning/replanning as needed. Returns true when the final point is
     * reached. A failed plan for a DESTINATION goal ([destinationGoal])
     * logs [SimEvent.PathFailed] and clears the order — the unit stops;
     * a failed plan for a transient chase goal just stands this tick
     * (the enemy may move back into reachability).
     */
    private fun followPath(e: Entity, gx: Long, gy: Long, destinationGoal: Boolean, arrivalRule: Boolean = false): Boolean {
        val grid = passability ?: return false
        val goalCell = grid.cellOf(gx, gy)
        val orderChanged = e.plannedOrder != e.order
        val needsPlan = orderChanged || e.pathPoints == null || e.planGoalCell != goalCell
        if (needsPlan && (orderChanged || tick - e.lastPlanTick >= replanMinTicks)) {
            e.lastPlanTick = tick
            if (!planPath(e, gx, gy, grid, goalCell)) {
                e.planAttemptFailed = true
                if (destinationGoal) {
                    _events += SimEvent.PathFailed(tick, e.id, gx, gy)
                    e.order = Order.Idle
                    clearPath(e)
                }
                return false
            }
            e.planAttemptFailed = false
        }
        // Dynamic obstacles: if another entity stands in a cell the
        // segment to the next waypoint passes through, try a detour that
        // treats every occupied cell as blocked (throttled; failure
        // keeps the current plan — the obstacle may move).
        val pts = e.pathPoints ?: return true // plan ended in the goal cell already
        if (e.pathIndex < pts.size && tick - e.lastDynamicReplanTick >= replanMinTicks) {
            val (wx, wy) = pts[e.pathIndex]
            if (segmentBlockedByOtherEntity(e, wx, wy)) {
                e.lastDynamicReplanTick = tick
                dynamicReplan(e, gx, gy)
            }
        }
        val ptsNow = e.pathPoints ?: return false
        if (e.pathIndex >= ptsNow.size) {
            e.pathPoints = null
            return true
        }
        val (wx, wy) = ptsNow[e.pathIndex]
        if (moveToward(e, wx, wy)) {
            e.pathIndex++
            if (e.pathIndex >= ptsNow.size) {
                e.pathPoints = null
                return true
            }
            return false
        }
        // Slice 20 arrival rule: inside the arrival zone around the
        // order's destination, a unit whose closing rate stays under
        // a quarter of its free speed for the whole stall window
        // counts as arrived. That is the crowd case, measured in the
        // slice-20 reduction: bodies pack around the goal, separation
        // shoves latecomers back almost exactly as fast as they
        // advance (net closing ≈ 3% of free speed, ~34 milli/tick for
        // a 1000 milli/tick unit), so the exact-point test never
        // fires for them. The rule tracks the destination point
        // itself — constant across replans — and never a waypoint.
        // Outside the zone it never applies (a long detour may
        // legitimately not close the straight-line distance for a
        // while), and builder assignments are exempt (their work
        // range is measured off the exact approach point; the
        // builder AI already owns stall recovery for sites).
        //
        // Applied to MoveTo destination legs and to attack-move
        // destination legs — the latter ONLY while the unit is
        // unengaged (the attack-move branch runs its destination leg
        // solely when nothing damageable is within vision and no
        // target is in weapon range; an engaged besieger never runs
        // this leg, so its order cannot complete underneath it).
        // Both restrictions are measured verdicts: unrestricted
        // attack-move arrival dissolved live sieges (besiegers went
        // Idle at the corpse point and their controllers recalled
        // them — SkirmishProbe match 1 timed out); but with NO
        // attack-move arrival at all, orders aimed at STALE points
        // (a dead intruder's last position, a razed structure's
        // corpse point in empty ground) stranded whole armies
        // permanently — 238 of 256 combat units in the BuildProbe
        // endgame sat attack-moving to one empty mid-map point.
        // Unengaged-only completion separates the two cases exactly:
        // a stale point is empty by definition.
        if (arrivalRule && destinationGoal && e.buildSiteId < 0 && e.repairTargetId < 0 &&
            distMilli(e.xMilli, e.yMilli, gx, gy) <= ARRIVAL_ZONE_MILLI &&
            movementStalled(e, gx, gy)
        ) {
            e.pathPoints = null
            return true
        }
        return false
    }

    /**
     * Slice 20: windowed closing-rate bookkeeping for the arrival
     * rule. Over each [ARRIVAL_STALL_BASE_TICKS] window, the unit's
     * best distance to (gx, gy) must improve by at least a quarter
     * of what free movement would have closed; if a whole window
     * passes below that bar, the unit is counted arrived/stuck.
     * Trickle improvements (the crowd's milli-creep) therefore
     * cannot reset the verdict forever — they are measured, and
     * they fail the bar. Re-arms whenever the tracked point changes.
     */
    private fun movementStalled(e: Entity, gx: Long, gy: Long): Boolean {
        val d = distMilli(e.xMilli, e.yMilli, gx, gy)
        if (e.moveStallGoalX != gx || e.moveStallGoalY != gy) {
            e.moveStallGoalX = gx
            e.moveStallGoalY = gy
            e.moveBestDistMilli = d
            e.moveWindowStartBestMilli = d
            e.moveStallTicks = 0
            return false
        }
        if (d < e.moveBestDistMilli) e.moveBestDistMilli = d
        e.moveStallTicks++
        val window = durationTicks(ARRIVAL_STALL_BASE_TICKS)
        if (e.moveStallTicks < window) return false
        val stepPerTick = e.template.speedMilliPerSec * 1000L / ticksPerSecond / 1000L
        val bar = window.toLong() * stepPerTick / 4L
        val improved = e.moveWindowStartBestMilli - e.moveBestDistMilli
        if (improved >= bar) {
            e.moveWindowStartBestMilli = e.moveBestDistMilli
            e.moveStallTicks = 0
            return false
        }
        return true
    }

    /**
     * Slice 20: can [attacker]'s PRIMARY weapon actually hurt
     * [target] — the target's armor multiplier for the weapon's
     * damage type is above zero. Auto-acquisition (in range and
     * chase) never selects a target failing this test: the measured
     * case is Jarmen Kell's SNIPER rifle against StructureArmor
     * (SNIPER 0% in Armor.ini) — 61 shots, 0 damage each, forever.
     * There is no focus-fire order in the kernel (attack orders are
     * positional attack-moves), so this rule governs ALL automatic
     * engagement; nothing else ever set a target.
     */
    private fun canDamage(attacker: Entity, target: Entity): Boolean {
        if (target.template.immortal) return false
        val w = attacker.template.weapon ?: return false
        return target.template.armor.multiplierFor(w.damageType) > 0
    }

    /**
     * Plan A* waypoints for [e] toward (gx, gy) on [grid]; [rawGoalCell]
     * is the unadjusted goal cell. The goal is adjusted to the nearest
     * passable cell within [GOAL_ADJUST_RADIUS] cells when blocked (a
     * destination inside a structure footprint still gets the unit next
     * to it). Returns false when no route exists.
     */
    private fun planPath(
        e: Entity,
        gx: Long,
        gy: Long,
        grid: PassabilityGrid,
        rawGoalCell: Pair<Int, Int>
    ): Boolean {
        val startCell = grid.cellOf(e.xMilli, e.yMilli)
        val goalCell = nearestPassableCell(grid, rawGoalCell)
        e.plannedOrder = e.order
        // Change detection tracks the RAW goal cell, not the adjusted
        // one — otherwise an adjusted plan would look "changed" forever
        // and replan (degenerately) every throttle window.
        e.planGoalCell = rawGoalCell
        if (goalCell == null) {
            e.pathPoints = null
            return false
        }
        val cells = Pathfinder.findPath(grid, startCell.first, startCell.second, goalCell.first, goalCell.second)
        if (cells == null) {
            e.pathPoints = null
            return false
        }
        val smoothed = Pathfinder.smooth(grid, cells)
        val pts = ArrayList<Pair<Long, Long>>()
        for (i in 1 until smoothed.size) pts += grid.centerOf(smoothed[i].first, smoothed[i].second)
        if (goalCell == rawGoalCell) {
            // Finish at the exact order point (same cell as the last
            // waypoint centre, so the final leg never leaves the cell).
            val exact = gx to gy
            if (pts.isEmpty() || pts.last() != exact) pts += exact
        }
        if (pts.isNotEmpty() && !segmentClear(e.xMilli, e.yMilli, pts.first().first, pts.first().second)) {
            // The first leg starts at the entity's ACTUAL position, not
            // the start cell's centre the smoother validated from — an
            // off-centre spawn (e.g. a map start anchor) can shift the
            // line into a neighbouring blocked cell. Route via the start
            // cell's centre first: that sub-leg stays inside the start
            // cell, and centre-onward legs are the validated ones.
            val startCenter = grid.centerOf(startCell.first, startCell.second)
            if (startCenter != pts.first()) pts.add(0, startCenter)
        }
        e.pathPoints = pts.ifEmpty { null }
        e.pathIndex = 0
        return true
    }

    /**
     * Sampling line-of-sight in object space (quarter-cell steps, the
     * smoother's rule): every entered cell must be passable, and diagonal
     * cell transitions need both shared orthogonals passable. The origin
     * cell is exempt — the entity already stands there.
     */
    private fun segmentClear(x0: Long, y0: Long, x1: Long, y1: Long): Boolean {
        val grid = passability ?: return true
        val origin = grid.cellOf(x0, y0)
        val dist = distMilli(x0, y0, x1, y1)
        val steps = maxOf(1L, (dist + 2_499L) / 2_500L).toInt()
        var prev = origin
        for (i in 1..steps) {
            val x = x0 + (x1 - x0) * i / steps
            val y = y0 + (y1 - y0) * i / steps
            val cell = grid.cellOf(x, y)
            if (cell == prev) continue
            if (!grid.isPassable(cell.first, cell.second)) return false
            if (cell.first != prev.first && cell.second != prev.second) {
                val o1 = prev.first to cell.second
                val o2 = cell.first to prev.second
                if (o1 != origin && !grid.isPassable(o1.first, o1.second)) return false
                if (o2 != origin && !grid.isPassable(o2.first, o2.second)) return false
            }
            prev = cell
        }
        return true
    }

    /** Replan around the cells currently occupied by other entities; failure keeps the old plan. */
    private fun dynamicReplan(e: Entity, gx: Long, gy: Long) {
        val grid = passability ?: return
        val occupied = HashSet<Int>()
        for (o in _entities) {
            if (!o.alive || !o.combatant || o.id == e.id) continue
            val c = grid.cellOf(o.xMilli, o.yMilli)
            if (grid.inBounds(c.first, c.second)) occupied += c.second * grid.width + c.first
        }
        val myCell = grid.cellOf(e.xMilli, e.yMilli)
        occupied -= myCell.second * grid.width + myCell.first
        // Never dynamically block the cell the current plan ends in.
        val goalCell = e.pathPoints?.lastOrNull()?.let { grid.cellOf(it.first, it.second) }
            ?: (e.planGoalCell ?: grid.cellOf(gx, gy))
        occupied -= goalCell.second * grid.width + goalCell.first
        if (occupied.isEmpty()) return
        val savedPoints = e.pathPoints
        val savedIndex = e.pathIndex
        val grid2 = grid.withCellsBlocked(occupied, PassabilityGrid.REASON_DYNAMIC)
        if (!planPath(e, gx, gy, grid2, grid.cellOf(gx, gy))) {
            e.pathPoints = savedPoints
            e.pathIndex = savedIndex
        }
    }

    /** True when the straight segment from [e] to (wx, wy) enters a cell occupied by another entity. */
    private fun segmentBlockedByOtherEntity(e: Entity, wx: Long, wy: Long): Boolean {
        val grid = passability ?: return false
        val occupied = HashSet<Pair<Int, Int>>()
        for (o in _entities) {
            if (!o.alive || !o.combatant || o.id == e.id) continue
            occupied += grid.cellOf(o.xMilli, o.yMilli)
        }
        if (occupied.isEmpty()) return false
        // Sample the segment at quarter-cell steps (same scheme as the
        // path smoother's line of sight) and test every entered cell.
        val dist = distMilli(e.xMilli, e.yMilli, wx, wy)
        val steps = maxOf(1L, (dist + 2_499L) / 2_500L).toInt()
        var prev = grid.cellOf(e.xMilli, e.yMilli)
        for (i in 1..steps) {
            val x = e.xMilli + (wx - e.xMilli) * i / steps
            val y = e.yMilli + (wy - e.yMilli) * i / steps
            val cell = grid.cellOf(x, y)
            if (cell != prev) {
                if (cell in occupied) return true
                prev = cell
            }
        }
        return false
    }

    /**
     * The goal cell itself when passable, else the nearest passable cell
     * by expanding Chebyshev rings (ring by ring, row-major within a ring
     * — deterministic), up to [GOAL_ADJUST_RADIUS] cells out; null when
     * none exists (the raw goal may sit in the middle of a solid block).
     */
    private fun nearestPassableCell(
        grid: PassabilityGrid,
        raw: Pair<Int, Int>
    ): Pair<Int, Int>? {
        val (rx, ry) = raw
        for (ring in 0..GOAL_ADJUST_RADIUS) {
            for (ty in ry - ring..ry + ring) {
                for (tx in rx - ring..rx + ring) {
                    if (maxOf(abs(tx - rx), abs(ty - ry)) != ring) continue
                    if (grid.isPassable(tx, ty)) return tx to ty
                }
            }
        }
        return null
    }

    /** Canonical final-state snapshot (alive entities + player cash), part of the digest input. */
    fun snapshot(): String = buildString {
        for (p in _players.values) {
            append("PLAYER ${p.id} cash=${p.cash} queued=${p.queue.size}")
            // Slice 20: appended only when non-empty, so research-free
            // scenarios keep their exact pre-slice-20 snapshot bytes.
            if (p.researchedUpgrades.isNotEmpty()) {
                append(" upgrades=${p.researchedUpgrades.sorted().joinToString(",")}")
            }
            // Slice 28: same rule for sciences — appended only when
            // the player holds points or sciences, so every
            // pre-slice-28 scenario keeps its exact snapshot bytes.
            if (p.sciences.isNotEmpty() || p.sciencePoints != 0) {
                append(" sciences=${p.sciences.sorted().joinToString(",")} points=${p.sciencePoints}")
            }
            append("\n")
        }
        for (e in _entities) {
            append(
                "ENTITY ${e.id} ${e.template.name} owner=${e.ownerId} alive=${e.alive}" +
                    " x=${e.xMilli} y=${e.yMilli} hp=${e.healthMilli}"
            )
            if (e.supplyPhase != null) append(" supply=${e.supplyPhase}:${e.supplyBoxes}")
            if (e.factoryQueue.isNotEmpty()) append(" factoryQueue=${e.factoryQueue.size}")
            if (e.template.superweapon != null) append(" sw=${e.swChargeTicks}")
            if (e.objectUpgrades.isNotEmpty()) {
                append(" objUpgrades=${e.objectUpgrades.sorted().joinToString(",")}")
            }
            append("\n")
        }
        append("TOTALS shots=$totalShotsFired damage=$totalDamageDealtMilli deaths=$totalDeaths\n")
    }

    /** SHA-256 over the full event log plus the final snapshot: the scenario outcome digest. */
    fun digest(): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (ev in _events) md.update((ev.serialize() + "\n").toByteArray(Charsets.UTF_8))
        md.update(snapshot().toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
