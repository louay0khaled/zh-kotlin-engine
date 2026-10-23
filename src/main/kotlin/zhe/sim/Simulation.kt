package zhe.sim

import java.security.MessageDigest
import kotlin.math.abs

/** Minimum BASE ticks between two (re)plans of one entity (goal-change and dynamic replans); rescaled to the sim's rate. */
private const val REPLAN_MIN_TICKS = 10

/** How far (in cells) a blocked goal may be adjusted to a passable neighbour cell. */
private const val GOAL_ADJUST_RADIUS = 2

/** How far (in cells) a factory's production door search reaches for a passable spawn cell. */
private const val FACTORY_SPAWN_SEARCH_RADIUS = 4

/** Sim parameter (not a template stat): rally standoff beyond a factory's radius for produced units. */
private const val RALLY_STANDOFF_MILLI = 25_000L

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
}

/** Supply-haul phases for a truck (slice 3): source -> load -> center -> unload, repeating. */
internal enum class SupplyPhase { TO_SOURCE, LOADING, TO_CENTER, UNLOADING }

/** A movement/combat order for one entity. */
sealed interface Order {
    data object Idle : Order
    data class MoveTo(val xMilli: Long, val yMilli: Long) : Order

    /** Move toward the point, stopping to engage enemies in weapon range and chasing enemies seen within vision range. */
    data class AttackMoveTo(val xMilli: Long, val yMilli: Long) : Order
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
        internal set

    internal val queue = ArrayDeque<ProductionItem>()
    internal var producedCount = 0

    class ProductionItem(val template: ObjectTemplate, var remainingTicks: Int)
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
    val ticksPerSecond: Int = TICKS_PER_SECOND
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

    /** True once [playerId] has been announced eliminated (see [markEliminated]). */
    fun isEliminated(playerId: Int): Boolean = playerId in _eliminatedPlayers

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
                it.template.weapon != null && it.template.supplySpec == null
        }

    /** The product templates [factory] may build per the sim's factory catalog (empty when not a producer). */
    fun productsOf(factory: Entity): List<ObjectTemplate> =
        factoryProducts[factory.template.name.lowercase()] ?: emptyList()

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

    fun step() {
        tick++

        // ---- 1. production ----
        for (p in _players.values) {
            val head = p.queue.firstOrNull() ?: continue
            head.remainingTicks--
            if (head.remainingTicks <= 0) {
                p.queue.removeFirst()
                // Deterministic rally offsets around the home anchor.
                val idx = p.producedCount++
                val dx = ((idx % 3) - 1) * 30_000L
                val dy = (idx / 3) * 30_000L
                spawn(head.template, p.id, p.homeXMilli + dx, p.homeYMilli + dy, produced = true)
            }
        }
        // Factory queues (slice 4): each producing structure advances
        // its own serial queue in entity id order. The snapshot list is
        // taken first because completions append new entities.
        for (f in _entities.filter { it.factoryQueue.isNotEmpty() }) {
            if (!f.alive) continue
            val head = f.factoryQueue.first()
            head.remainingTicks--
            if (head.remainingTicks <= 0) {
                f.factoryQueue.removeFirst()
                val (sx, sy) = factorySpawnPosition(f)
                val unit = spawn(head.template, f.ownerId, sx, sy, produced = true)
                f.factoryProducedCount++
                val (rx, ry) = factoryRallyPoint(f)
                unit.order = Order.MoveTo(rx, ry)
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
                    distMilli(e.xMilli, e.yMilli, cur.xMilli, cur.yMilli) <= weapon.attackRangeMilli
                ) {
                    target = cur
                } else {
                    var best: Entity? = null
                    var bestD2 = Long.MAX_VALUE
                    val range2 = weapon.attackRangeMilli * weapon.attackRangeMilli
                    for (o in _entities) {
                        if (!o.targetable || o.ownerId == e.ownerId || o.id == e.id) continue
                        val dx = o.xMilli - e.xMilli
                        val dy = o.yMilli - e.yMilli
                        val d2 = dx * dx + dy * dy
                        if (d2 <= range2 && d2 < bestD2) { bestD2 = d2; best = o }
                    }
                    target = best
                    e.targetId = best?.id ?: -1
                }
            }

            // Fire.
            if (target != null && weapon != null && e.cooldownTicks == 0) {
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
                    is Order.MoveTo -> {
                        // Move orders keep moving even with a target in range (fire on the move).
                        val arrived = if (passability != null) {
                            followPath(e, ord.xMilli, ord.yMilli, destinationGoal = true)
                        } else {
                            moveToward(e, ord.xMilli, ord.yMilli)
                        }
                        if (arrived) e.order = Order.Idle
                    }
                    is Order.AttackMoveTo -> {
                        if (target == null) {
                            // Chase a seen enemy, else advance on the destination.
                            val seen = weapon?.let { nearestEnemyWithin(e, e.template.visionRangeMilli) }
                            if (passability != null) {
                                if (seen != null) {
                                    followPath(e, seen.xMilli, seen.yMilli, destinationGoal = false)
                                } else if (followPath(e, ord.xMilli, ord.yMilli, destinationGoal = true)) {
                                    e.order = Order.Idle
                                }
                            } else {
                                if (seen != null) {
                                    moveToward(e, seen.xMilli, seen.yMilli)
                                } else if (moveToward(e, ord.xMilli, ord.yMilli)) {
                                    e.order = Order.Idle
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

    private fun nearestEnemyWithin(e: Entity, rangeMilli: Long): Entity? {
        var best: Entity? = null
        var bestD2 = Long.MAX_VALUE
        val range2 = rangeMilli * rangeMilli
        for (o in _entities) {
            if (!o.targetable || o.ownerId == e.ownerId || o.id == e.id) continue
            val dx = o.xMilli - e.xMilli
            val dy = o.yMilli - e.yMilli
            val d2 = dx * dx + dy * dy
            if (d2 <= range2 && d2 < bestD2) { bestD2 = d2; best = o }
        }
        return best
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
    private fun followPath(e: Entity, gx: Long, gy: Long, destinationGoal: Boolean): Boolean {
        val grid = passability ?: return false
        val goalCell = grid.cellOf(gx, gy)
        val orderChanged = e.plannedOrder != e.order
        val needsPlan = orderChanged || e.pathPoints == null || e.planGoalCell != goalCell
        if (needsPlan && (orderChanged || tick - e.lastPlanTick >= replanMinTicks)) {
            e.lastPlanTick = tick
            if (!planPath(e, gx, gy, grid, goalCell)) {
                if (destinationGoal) {
                    _events += SimEvent.PathFailed(tick, e.id, gx, gy)
                    e.order = Order.Idle
                    clearPath(e)
                }
                return false
            }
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
        }
        return false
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
        for (p in _players.values) append("PLAYER ${p.id} cash=${p.cash} queued=${p.queue.size}\n")
        for (e in _entities) {
            append(
                "ENTITY ${e.id} ${e.template.name} owner=${e.ownerId} alive=${e.alive}" +
                    " x=${e.xMilli} y=${e.yMilli} hp=${e.healthMilli}"
            )
            if (e.supplyPhase != null) append(" supply=${e.supplyPhase}:${e.supplyBoxes}")
            if (e.factoryQueue.isNotEmpty()) append(" factoryQueue=${e.factoryQueue.size}")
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
