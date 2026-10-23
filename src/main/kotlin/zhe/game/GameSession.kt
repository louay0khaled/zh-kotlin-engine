package zhe.game

import zhe.sim.Entity
import zhe.sim.ObjectTemplate
import zhe.sim.Order
import zhe.sim.PassabilityGrid
import zhe.sim.SimPlayer
import zhe.sim.SimWorld
import zhe.sim.Simulation
import zhe.sim.SkirmishAi
import zhe.sim.TICKS_PER_SECOND
import zhe.sim.TemplateDb
import zhe.sim.distMilli
import zhe.sim.rescaleTicks
import kotlin.math.atan2

/**
 * Stage-4 slice 12 — the playable-match controller: a human player
 * (issuing orders through this class's API) against the deterministic
 * [SkirmishAi] on a real decoded map, over the unchanged slice-1..11
 * kernel.
 *
 * Setup mirrors the proven slice-4 AI-vs-AI match (probe-src/SimProbe.kt)
 * exactly in shape: the map's placed structures become neutral statics;
 * each side is scenario-given its own faction's CommandCenter + vehicle
 * factory + supply structure at its real player start (factory 90 units
 * toward the enemy start, supply structure 90 units sideways), one
 * supply hauler, and the data's DefaultStartingCash. Production runs
 * through the INI-derived factory catalog ([Simulation.enqueueFactoryProduction]);
 * the kernel has no power mechanic and no construction (dozer)
 * mechanic, so no power plants are placed and buildings cannot be
 * built during a match — base construction is a v2 item, documented
 * in the README slice section.
 *
 * The AI side is driven by a [SkirmishAi] registered for that player
 * only. The human side gets ONE assist, the join half of the AI's
 * economy step: a human hauler standing idle (freshly produced, or
 * released by an order) joins the supply loop at the human's supply
 * center. The human gets no production, defense, or offense automation
 * — every other decision is the player's.
 *
 * Determinism: this class adds no randomness and reads no wall clock.
 * Its only mutable state beyond the sim's is PRESENTATION state (the
 * per-entity facing cache used by [snapshot]); facing never feeds back
 * into the kernel, so a scripted match driven through this API digests
 * identically across runs (proven by probe-src/GameProbe.kt on real
 * data and by the synthetic suite in GameTests.kt).
 *
 * Threading: NOT thread-safe. The owner serializes [step], the order
 * methods, and [snapshot] on one thread (the Android game loop does
 * exactly this) and publishes the immutable [GameSnapshot] to readers.
 */
class GameSession(
    val db: TemplateDb,
    val world: SimWorld,
    passability: PassabilityGrid? = null,
    /** Which faction setup the human plays (default: the slice-4 America's). */
    val humanSide: SideConfig = AMERICA,
    /** Which faction setup the AI plays (default: the slice-4 GLA's). */
    val aiSide: SideConfig = GLA,
    /**
     * Start positions (object-space milli-units) for [humanSide] then
     * [aiSide]; defaults to the map's first two player starts in
     * waypoint-number order, like the slice-4 match.
     */
    starts: List<Pair<Long, Long>> = world.playerStarts.entries.sortedBy { it.key }.map { it.value },
    val ticksPerSecond: Int = TICKS_PER_SECOND,
    /** Match length cap in sim ticks; reaching it undecided ends the match as [Outcome.TIMEOUT]. */
    val maxTicks: Int = DEFAULT_MAX_TICKS
) {
    /**
     * One side's scenario setup: the four starting templates by role.
     * [supplySideDyMilli] is the sideways offset of the supply
     * structure from the start anchor (the slice-4 arrangement puts
     * the first start's supply +90 units in y, the second's -90).
     */
    data class SideConfig(
        val playerName: String,
        val factionLabel: String,
        val commandCenterTemplate: String,
        val factoryTemplate: String,
        val supplyTemplate: String,
        val haulerTemplate: String,
        val supplySideDyMilli: Long
    )

    companion object {
        /** Match cap: 60,000 ticks = 33⅓ sim-minutes at the retail rate (the slice-4 cap). */
        const val DEFAULT_MAX_TICKS = 60_000

        /** Factory offset from the start anchor, toward the enemy start (slice-4 arrangement). */
        const val FACTORY_FORWARD_MILLI = 90_000L

        /** Multi-unit order formation: 3-wide grid spacing (milli-units). */
        const val FORMATION_SPACING_MILLI = 25_000L

        /** The slice-4 match's America setup (first player start). */
        val AMERICA = SideConfig(
            playerName = "America", factionLabel = "America",
            commandCenterTemplate = "AmericaCommandCenter",
            factoryTemplate = "AmericaWarFactory",
            supplyTemplate = "AmericaSupplyCenter",
            haulerTemplate = "AmericaVehicleChinook",
            supplySideDyMilli = 90_000L
        )

        /** The slice-4 match's GLA setup (second player start). */
        val GLA = SideConfig(
            playerName = "GLA", factionLabel = "GLA",
            commandCenterTemplate = "GLACommandCenter",
            factoryTemplate = "GLAArmsDealer",
            supplyTemplate = "GLASupplyStash",
            haulerTemplate = "GLAInfantryWorker",
            supplySideDyMilli = -90_000L
        )
    }

    /** Match outcome; [TIMEOUT] = the tick cap was reached with both sides standing. */
    enum class Outcome { ONGOING, HUMAN_WON, AI_WON, DRAW, TIMEOUT }

    /** One alive entity as a renderer/UI sees it. Positions are object-space milli-units. */
    data class EntityView(
        val id: Int,
        val templateName: String,
        /** Owning player id, or -1 for neutral (map statics). */
        val ownerId: Int,
        val xMilli: Long,
        val yMilli: Long,
        val zMilli: Long,
        /** Presentation facing (radians about +Z from +X), derived from recent movement; 0 for statics. */
        val facingRad: Float,
        /** Health as permille of the template maximum, 0..1000 (1000 when the template has no health). */
        val healthPermille: Int,
        val radiusMilli: Long,
        val isStructure: Boolean,
        /** True when the entity belongs to the human — the UI may select and command it. */
        val selectable: Boolean
    )

    /** One player's public state for the HUD. */
    data class PlayerView(
        val id: Int,
        val name: String,
        val cash: Int,
        val combatUnitCount: Int,
        val structureCount: Int,
        val eliminated: Boolean
    )

    /** One queued production item at a factory (head of queue first). */
    data class QueueEntryView(
        val templateName: String,
        /** Build ticks left for this item (sim ticks; only the head item counts down). */
        val remainingTicks: Int,
        /** The product's full build time in this session's sim ticks. */
        val totalTicks: Int
    )

    /** An immutable frame of match state for renderers/UIs. */
    data class GameSnapshot(
        val tick: Int,
        val ticksPerSecond: Int,
        val outcome: Outcome,
        val human: PlayerView,
        val ai: PlayerView,
        /** Alive entities only, in id order (map statics included, owner -1). */
        val entities: List<EntityView>
    )

    val sim: Simulation = Simulation(
        world, passability, db.valuePerSupplyBox,
        factoryProducts = db.productions.resolve(db),
        ticksPerSecond = ticksPerSecond
    )

    val human: SimPlayer
    val aiPlayer: SimPlayer

    /** Entity ids of the human's starting structures, in setup order (command center, factory, supply). */
    val humanBaseIds: List<Int>

    /** Entity ids of the AI's starting structures, in setup order. */
    val aiBaseIds: List<Int>

    private val ai: SkirmishAi
    private val humanSupplyCenterId: Int

    // Presentation-only facing state (never read by the kernel).
    private val lastPositions = HashMap<Int, Pair<Long, Long>>()
    private val facings = HashMap<Int, Float>()

    init {
        require(starts.size >= 2) { "GameSession needs two player starts, got ${starts.size}" }
        val (hx, hy) = starts[0]
        val (ex, ey) = starts[1]

        human = sim.addPlayer(humanSide.playerName, humanSide.factionLabel, db.defaultStartingCash, hx, hy)
        aiPlayer = sim.addPlayer(aiSide.playerName, aiSide.factionLabel, db.defaultStartingCash, ex, ey)

        // The map's placed structures become neutral statics (owner -1),
        // exactly as in the slice-4 match.
        for (s in world.staticSpawns(db)) {
            sim.spawnStatic(db.objectTemplate(s.templateName)!!, s.xMilli, s.yMilli)
        }

        val humanSetup = setupSide(human, humanSide, hx, hy, ex, ey)
        val aiSetup = setupSide(aiPlayer, aiSide, ex, ey, hx, hy)
        humanBaseIds = humanSetup.first
        aiBaseIds = aiSetup.first
        humanSupplyCenterId = humanSetup.second

        ai = SkirmishAi(sim)
        ai.register(aiPlayer.id, aiSetup.first, aiSetup.second)
    }

    /**
     * Place one side's starting base and hauler; returns (structure ids
     * in spawn order, supply-center id). Mirrors the slice-4 match
     * setup: command center on the anchor, factory 90 units toward the
     * enemy anchor, supply structure 90 units sideways, the factory's
     * rally point 80 units past its edge toward the enemy.
     */
    private fun setupSide(
        player: SimPlayer,
        side: SideConfig,
        hx: Long, hy: Long, ex: Long, ey: Long
    ): Pair<List<Int>, Int> {
        fun template(name: String): ObjectTemplate =
            db.objectTemplate(name) ?: error("GameSession: template $name missing from the loaded data")
        val cc = sim.spawnStatic(template(side.commandCenterTemplate), hx, hy, player.id)
        val dirX = if (ex > hx) 1L else -1L
        val fac = sim.spawnStatic(template(side.factoryTemplate), hx + dirX * FACTORY_FORWARD_MILLI, hy, player.id)
        val sup = sim.spawnStatic(template(side.supplyTemplate), hx, hy + side.supplySideDyMilli, player.id)
        sim.spawnSupplyTruck(template(side.haulerTemplate), player, sup)
        val dx = ex - fac.xMilli
        val dy = ey - fac.yMilli
        val len = maxOf(1L, distMilli(fac.xMilli, fac.yMilli, ex, ey))
        val standoff = (fac.template.geometryMajorRadiusMilli ?: 10_000L) + 80_000L
        sim.setFactoryRallyPoint(fac, fac.xMilli + dx * standoff / len, fac.yMilli + dy * standoff / len)
        return listOf(cc.id, fac.id, sup.id) to sup.id
    }

    val tick: Int get() = sim.tick

    /** Current match outcome (cheap to poll; derived from elimination state + the tick cap). */
    fun outcome(): Outcome {
        val humanOut = sim.isEliminated(human.id)
        val aiOut = sim.isEliminated(aiPlayer.id)
        return when {
            humanOut && aiOut -> Outcome.DRAW
            aiOut -> Outcome.HUMAN_WON
            humanOut -> Outcome.AI_WON
            tick >= maxTicks -> Outcome.TIMEOUT
            else -> Outcome.ONGOING
        }
    }

    val isOver: Boolean get() = outcome() != Outcome.ONGOING

    /**
     * Advance the match one tick: kernel step, then the AI's act, then
     * the human-side assists (idle-hauler auto-join + the human's
     * elimination check, which the AI layer only performs for its
     * registered players). Once the match is decided, further calls
     * are no-ops so a UI loop can keep calling safely.
     */
    fun step() {
        if (isOver) return
        sim.step()
        ai.act()
        humanAssists()
    }

    /** Advance [ticks] ticks (stops early if the match ends). */
    fun run(ticks: Int) = repeat(ticks) { step() }

    private fun humanAssists() {
        // Elimination (the SkirmishAi rule, applied to the human):
        // no alive structures and no alive units left.
        if (!sim.isEliminated(human.id) &&
            sim.structuresOf(human.id).isEmpty() && sim.aliveEntitiesOf(human.id).isEmpty()
        ) {
            sim.markEliminated(human)
        }
        // Auto-haul join: an idle human hauler joins the supply loop at
        // the human's supply center (the join half of SkirmishAi.economy).
        val center = sim.entity(humanSupplyCenterId)?.takeIf { it.alive && it.ownerId == human.id } ?: return
        for (e in sim.entities) {
            if (e.alive && e.ownerId == human.id && e.template.supplySpec != null &&
                e.supplyPhase == null && e.order == Order.Idle
            ) {
                sim.startSupplyHaul(e, center)
            }
        }
    }

    // ------------------------------------------------------------ orders

    /**
     * The human's entities among [entityIds] that may take a movement
     * order: alive, human-owned, mobile (not static). Haulers are
     * included — ordering one first cancels its haul (retail lets you
     * pull a harvester off its route; the auto-join re-enlists it once
     * it stands idle again).
     */
    private fun orderableMobiles(entityIds: Collection<Int>): List<Entity> {
        val out = ArrayList<Entity>()
        for (id in entityIds) {
            val e = sim.entity(id) ?: continue
            if (!e.alive || e.ownerId != human.id || e.isStatic) continue
            out += e
        }
        return out.sortedBy { it.id }
    }

    /** Deterministic formation offset for the [index]-th unit of a group order (id order). */
    private fun formationOffset(index: Int): Pair<Long, Long> =
        ((index % 3) - 1) * FORMATION_SPACING_MILLI to
            ((index / 3) - 1) * FORMATION_SPACING_MILLI

    /**
     * Move order to a point (object-space milli-units), in formation.
     * Returns how many units accepted the order.
     */
    fun orderMove(entityIds: Collection<Int>, xMilli: Long, yMilli: Long): Int {
        val units = orderableMobiles(entityIds)
        units.forEachIndexed { i, e ->
            if (e.supplyPhase != null) sim.cancelSupplyHaul(e)
            val (dx, dy) = formationOffset(i)
            e.order = Order.MoveTo(xMilli + dx, yMilli + dy)
        }
        return units.size
    }

    /** Attack-move order to a point: units engage what they meet on the way. Returns units ordered. */
    fun orderAttackMove(entityIds: Collection<Int>, xMilli: Long, yMilli: Long): Int {
        val units = orderableMobiles(entityIds)
        units.forEachIndexed { i, e ->
            if (e.supplyPhase != null) sim.cancelSupplyHaul(e)
            val (dx, dy) = formationOffset(i)
            e.order = Order.AttackMoveTo(xMilli + dx, yMilli + dy)
        }
        return units.size
    }

    /**
     * Attack order on a specific enemy entity. The kernel's order set
     * has no focus-fire order, so this is an attack-move onto the
     * target's CURRENT position: units chase enemies they see on the
     * way and engage in weapon range — they do not track the target if
     * it moves off. Returns 0 when the target is not a live enemy.
     */
    fun orderAttack(entityIds: Collection<Int>, targetId: Int): Int {
        val target = sim.entity(targetId) ?: return 0
        if (!target.alive || target.ownerId == human.id) return 0
        return orderAttackMove(entityIds, target.xMilli, target.yMilli)
    }

    /** Stop order: units halt; a hauling truck leaves the supply loop. Returns units ordered. */
    fun orderStop(entityIds: Collection<Int>): Int {
        val units = orderableMobiles(entityIds)
        for (e in units) {
            if (e.supplyPhase != null) sim.cancelSupplyHaul(e)
            e.order = Order.Idle
        }
        return units.size
    }

    // ------------------------------------------------------------ production

    /** The product templates [factoryId] may build for the human (empty when not a human factory). */
    fun productsOf(factoryId: Int): List<ObjectTemplate> {
        val f = sim.entity(factoryId) ?: return emptyList()
        if (!f.alive || !f.isStatic || f.ownerId != human.id) return emptyList()
        return sim.productsOf(f)
    }

    /**
     * Enqueue production of [templateName] at the human factory
     * [factoryId]. Delegates to [Simulation.enqueueFactoryProduction]:
     * the full BuildCost is deducted on accept; an unaffordable order
     * returns false (and logs the kernel's ProduceRejected event);
     * an invalid factory/product pairing returns false silently.
     */
    fun enqueueProduction(factoryId: Int, templateName: String): Boolean {
        val f = sim.entity(factoryId) ?: return false
        if (!f.alive || !f.isStatic || f.ownerId != human.id) return false
        val template = sim.productsOf(f)
            .firstOrNull { it.name.equals(templateName, ignoreCase = true) } ?: return false
        return sim.enqueueFactoryProduction(human, f, template)
    }

    /** The human factory's queue, head first (empty when [factoryId] is not a human factory). */
    fun factoryQueue(factoryId: Int): List<QueueEntryView> {
        val f = sim.entity(factoryId) ?: return emptyList()
        if (!f.isStatic || f.ownerId != human.id) return emptyList()
        return sim.factoryQueueItems(f).map { item ->
            QueueEntryView(
                templateName = item.template.name,
                remainingTicks = item.remainingTicks,
                totalTicks = rescaleTicks(item.template.buildTimeTicks, ticksPerSecond)
            )
        }
    }

    /** Set the rally point for units produced by the human factory [factoryId]. */
    fun setRallyPoint(factoryId: Int, xMilli: Long, yMilli: Long): Boolean {
        val f = sim.entity(factoryId) ?: return false
        if (!f.alive || !f.isStatic || f.ownerId != human.id) return false
        sim.setFactoryRallyPoint(f, xMilli, yMilli)
        return true
    }

    // ------------------------------------------------------------ snapshot

    private fun playerView(p: SimPlayer): PlayerView = PlayerView(
        id = p.id,
        name = p.name,
        cash = p.cash,
        combatUnitCount = sim.combatUnitsOf(p.id).size,
        structureCount = sim.structuresOf(p.id).size,
        eliminated = sim.isEliminated(p.id)
    )

    /**
     * Build the immutable presentation snapshot. Also advances the
     * facing cache: a mobile whose position changed since the previous
     * snapshot faces its movement direction; everything else keeps its
     * last facing. Call it on the same thread that steps the session,
     * after stepping.
     */
    fun snapshot(): GameSnapshot {
        val views = ArrayList<EntityView>(sim.entities.size)
        for (e in sim.entities) {
            if (!e.alive) continue
            if (!e.isStatic) {
                val prev = lastPositions[e.id]
                if (prev != null && (prev.first != e.xMilli || prev.second != e.yMilli)) {
                    facings[e.id] = atan2(
                        (e.yMilli - prev.second).toDouble(),
                        (e.xMilli - prev.first).toDouble()
                    ).toFloat()
                }
                lastPositions[e.id] = e.xMilli to e.yMilli
            }
            val maxHp = e.template.maxHealthMilli
            val permille = if (maxHp != null && maxHp > 0) {
                (e.healthMilli * 1000L / maxHp).toInt().coerceIn(0, 1000)
            } else {
                1000
            }
            views += EntityView(
                id = e.id,
                templateName = e.template.name,
                ownerId = e.ownerId,
                xMilli = e.xMilli,
                yMilli = e.yMilli,
                zMilli = e.zMilli,
                facingRad = if (e.isStatic) 0f else facings[e.id] ?: 0f,
                healthPermille = permille,
                radiusMilli = e.radiusMilli,
                isStructure = e.isStatic,
                selectable = e.ownerId == human.id
            )
        }
        return GameSnapshot(
            tick = tick,
            ticksPerSecond = ticksPerSecond,
            outcome = outcome(),
            human = playerView(human),
            ai = playerView(aiPlayer),
            entities = views
        )
    }

    /** The kernel's match digest (events + final state) — the determinism gate's currency. */
    fun digest(): String = sim.digest()
}
