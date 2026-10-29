package zhe.game

import zhe.sim.BuildRules
import zhe.sim.Entity
import zhe.sim.ObjectTemplate
import zhe.sim.Order
import zhe.sim.PassabilityGrid
import zhe.sim.PowerModel
import zhe.sim.SimEvent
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
 * through the INI-derived factory catalog ([Simulation.enqueueFactoryProduction]).
 *
 * Slice 17 adds the construction game on top: the human produces a
 * dozer/worker at the command center (the real UNIT_BUILD product of
 * every faction's CC) and raises any structure of its DOZER_CONSTRUCT
 * palette through [orderBuild] — placement validity, build progress,
 * cancellation refunds and dozer repair are the kernel's. Construction
 * is human-driven in this controller (the AI keeps its pre-built base;
 * the builder-mode AI plays only in its own from-scratch scenario).
 * Power accounting is always visible in the snapshot; power EFFECTS
 * (production slowdown, POWERED-defense shutdown) run only when the
 * session is created with [powerEnabled] — the default keeps every
 * pre-slice-17 scripted match bit-identical.
 *
 * Slice 18 adds the from-scratch skirmish mode: when [humanKit] and
 * [aiKit] are both given, NO base is scenario-placed — each side
 * starts with only its faction kit (command center + one builder +
 * DefaultStartingCash) at its real map start, the retail skirmish
 * opening. The AI side is registered in the AI's builder mode (it
 * raises its own base through the slice-17 construction chain); the
 * human drives their builder through this same API, and the human
 * auto-haul assist resolves the supply center dynamically once the
 * human has raised one. With both kits null the session is exactly
 * the pre-built slice-12/17 match, bit for bit.
 *
 * Slice 28 completes the traditional control set on this API:
 * guard orders ([orderGuard]), structure selling ([sellStructure]),
 * production/research queue cancellation ([cancelQueueItem]) and
 * science purchase ([purchaseScience]) — all kernel operations
 * with data-derived numbers (Science.ini costs, GameData
 * SellPercentage, per-template RefundValue), none of them reached
 * by any pre-slice-28 scripted path, so the standing digests are
 * untouched.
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
     * Slice 18: the human's faction kit for a from-scratch match
     * (see the class doc). Must be given together with [aiKit];
     * both null = the pre-built match.
     */
    val humanKit: FactionKit? = null,
    /** Slice 18: the AI's faction kit for a from-scratch match; see [humanKit]. */
    val aiKit: FactionKit? = null,
    /**
     * Start positions (object-space milli-units) for [humanSide] then
     * [aiSide]; defaults to the map's first two player starts in
     * waypoint-number order, like the slice-4 match.
     */
    starts: List<Pair<Long, Long>> = world.playerStarts.entries.sortedBy { it.key }.map { it.value },
    val ticksPerSecond: Int = TICKS_PER_SECOND,
    /** Match length cap in sim ticks; reaching it undecided ends the match as [Outcome.TIMEOUT]. */
    val maxTicks: Int = DEFAULT_MAX_TICKS,
    /**
     * Slice 17: run the kernel's power EFFECTS (low-power production
     * slowdown + POWERED-defense shutdown) with the GameData factors
     * of the loaded DB. Default false: the slice-12 scripted match and
     * every other pre-slice-17 driver stay bit-identical. The Android
     * game passes true.
     */
    val powerEnabled: Boolean = false,
    /**
     * Slice 20: let the builder AI raise + fire its faction
     * superweapon (from-scratch mode only). Default false — the
     * slice-12/18 scripted matches stay bit-identical; the Android
     * game passes true.
     */
    val aiSuperweapon: Boolean = false,
    /**
     * Slice 20: the AI's research list (from-scratch mode only).
     * Null (the default — every scripted probe) = the AI researches
     * NOTHING; pass the AI kit's [FactionKit.researchList] to enable
     * it, as the Android game does.
     */
    val aiResearchList: List<String>? = null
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

        /**
         * Slice 26 (owner's order: «60 فريم افتراضي وتخطي قيود اللعبة
         * الاصلية» — 60 fps by default, past the original game's
         * restriction): the tick rate matches started from the
         * Android app run at. The original game locks simulation to
         * 30 ticks/sec; the kernel has supported 60 natively since
         * slice 10 (durations rescale via [zhe.sim.rescaleTicks],
         * speeds integrate per-second, determinism proven at both
         * rates), so the app simply chooses the higher rate.
         *
         * This is deliberately NOT the constructor default: the
         * constructor (and [zhe.sim.Simulation]) stays at the retail
         * [zhe.sim.TICKS_PER_SECOND], because every scripted JVM
         * probe and standing digest baseline is built on it. Only
         * the app's session wiring (EngineLoader) passes this
         * constant; 30 remains selectable by passing
         * TICKS_PER_SECOND instead.
         */
        const val APP_DEFAULT_TICKS_PER_SECOND = 60

        /** Factory offset from the start anchor, toward the enemy start (slice-4 arrangement). */
        const val FACTORY_FORWARD_MILLI = 90_000L

        /** From-scratch builder offset from the start anchor, toward the enemy start (slice 17/18 arrangement). */
        const val BUILDER_FORWARD_MILLI = 90_000L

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
        val selectable: Boolean,
        /**
         * Slice 16 (presentation-only): true when the entity's
         * position changed since the previous snapshot. Renderers use
         * it for state-based clip choice; the kernel never sees it.
         */
        val moving: Boolean,
        /** Slice 16: ground speed estimate, milli-units per sim tick (0 when still/unknown). */
        val speedMilliPerTick: Long,
        /**
         * Slice 16: the sim tick of this entity's most recent
         * [SimEvent.Fire], or -1 when it has never fired. Derived by
         * scanning the kernel's append-only event log with a cursor —
         * read-only, exactly once per event.
         */
        val lastFiredTick: Int,
        /**
         * Slice 16: the entity's CURRENT kernel target position
         * (object-space milli-units), or null when it has no live
         * target. Lets the renderer aim turrets the way the original
         * game does, without the renderer touching the kernel.
         */
        val targetXMilli: Long?,
        /** See [targetXMilli]. */
        val targetYMilli: Long?,
        /**
         * Slice 17: construction progress in permille for a structure
         * being raised (0..999); 1000 for everything else (finished
         * structures and all units). Renderers scale the model up
         * from the ground by this fraction.
         */
        val constructionPermille: Int = 1000,
        /**
         * Slice 20: superweapon charge in permille for a superweapon
         * structure (1000 = ready to launch); -1 for everything else.
         */
        val superweaponChargePermille: Int = -1,
        /** Slice 20: the structure's superweapon is charged and may be launched. */
        val superweaponReady: Boolean = false
    )

    /** One player's public state for the HUD. */
    data class PlayerView(
        val id: Int,
        val name: String,
        val cash: Int,
        val combatUnitCount: Int,
        val structureCount: Int,
        val eliminated: Boolean,
        /** Slice 17: power produced by the player's completed structures (EnergyProduction sum). */
        val powerProduced: Int = 0,
        /** Slice 17: power consumed by the player's completed structures. */
        val powerUsed: Int = 0,
        /** Slice 17: the player is short on power AND this session runs power effects. */
        val lowPower: Boolean = false,
        /** Slice 20: the player's researched PLAYER-scope upgrade names (data case). */
        val researchedUpgrades: Set<String> = emptySet(),
        /** Slice 28: the player's unspent science points (PURCHASE_SCIENCE currency). */
        val sciencePoints: Int = 0,
        /**
         * Slice 28: the player's owned science names (data case),
         * purchased or granted — the faction's intrinsic science is
         * owned by construction and is NOT listed here (see
         * [zhe.sim.Simulation.scienceOwned]).
         */
        val sciences: Set<String> = emptySet()
    )

    /** One queued production item at a factory (head of queue first). */
    data class QueueEntryView(
        val templateName: String,
        /** Build ticks left for this item (sim ticks; only the head item counts down). */
        val remainingTicks: Int,
        /** The product's full build time in this session's sim ticks. */
        val totalTicks: Int,
        /** Slice 20: true when the item is an upgrade research (templateName is the upgrade). */
        val isResearch: Boolean = false
    )

    /** One research option of a human factory, for the research UI (slice 20). */
    data class ResearchOptionView(
        val upgradeName: String,
        val cost: Int,
        /** Full research time in this session's sim ticks. */
        val totalTicks: Int,
        /** "PLAYER" or "OBJECT" (see zhe.sim.ResearchScope). */
        val scope: String,
        /** Already in force for its scope (player-wide or on this structure). */
        val researched: Boolean,
        /** Currently queued at this factory or (PLAYER scope) anywhere of the player's. */
        val queued: Boolean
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
        researchGraph = db.research,
        templateIndex = db.objects,
        ticksPerSecond = ticksPerSecond,
        powerModel = if (powerEnabled) {
            PowerModel(
                db.minLowEnergyProductionSpeedTenThousandths,
                db.maxLowEnergyProductionSpeedTenThousandths,
                db.lowEnergyPenaltyModifierTenThousandths
            )
        } else {
            null
        },
        buildRules = BuildRules(
            db.minDistFromEdgeOfMapForBuildMilli,
            db.allowedHeightVariationForBuildingMilli,
            db.buildSpeedMilli,
            db.supplyBuildBorderMilli
        ),
        scienceCatalog = db.sciences,
        sellPercentageTenThousandths = db.sellPercentageTenThousandths,
        generalPowerTemplates = db.specialPowers
    )

    /** The resolved construction palettes (builder template name, lowercase → structure templates). */
    private val constructionPalettes: Map<String, List<ObjectTemplate>> = db.constructions.resolve(db)

    val human: SimPlayer
    val aiPlayer: SimPlayer

    /**
     * Entity ids of the human's starting structures, in setup order
     * (pre-built mode: command center, factory, supply; from-scratch
     * mode: the command center only).
     */
    val humanBaseIds: List<Int>

    /** Entity ids of the AI's starting structures, in setup order; see [humanBaseIds]. */
    val aiBaseIds: List<Int>

    private val ai: SkirmishAi
    private val humanSupplyCenterId: Int

    // Presentation-only facing state (never read by the kernel).
    private val lastPositions = HashMap<Int, Pair<Long, Long>>()
    private val facings = HashMap<Int, Float>()

    // Presentation-only animation state (slice 16, never read by the
    // kernel): a cursor into the kernel's append-only event log, the
    // per-entity last-fired table it feeds, and the previous
    // snapshot's tick (the speed estimate's denominator).
    private var fireEventCursor = 0
    private val lastFiredTickById = HashMap<Int, Int>()
    private var lastSnapshotTick = -1

    init {
        require(starts.size >= 2) { "GameSession needs two player starts, got ${starts.size}" }
        require((humanKit == null) == (aiKit == null)) {
            "GameSession: humanKit and aiKit must be given together (from-scratch mode) or not at all"
        }
        val (hx, hy) = starts[0]
        val (ex, ey) = starts[1]

        human = sim.addPlayer(
            humanKit?.label ?: humanSide.playerName,
            humanKit?.label ?: humanSide.factionLabel,
            db.defaultStartingCash, hx, hy
        )
        aiPlayer = sim.addPlayer(
            aiKit?.label ?: aiSide.playerName,
            aiKit?.label ?: aiSide.factionLabel,
            db.defaultStartingCash, ex, ey
        )

        // The map's placed structures become neutral statics (owner -1),
        // exactly as in the slice-4 match.
        for (s in world.staticSpawns(db)) {
            sim.spawnStatic(db.objectTemplate(s.templateName)!!, s.xMilli, s.yMilli)
        }

        ai = SkirmishAi(sim)
        val hk = humanKit
        val ak = aiKit
        if (hk != null && ak != null) {
            // Slice 18 from-scratch: each side's kit only (command
            // center + builder) at its real start; the AI raises its
            // base in builder mode, the human drives their own
            // builder through this session's construction API.
            val humanCc = setupScratchSide(human, hk, hx, hy, ex, ey)
            val aiCc = setupScratchSide(aiPlayer, ak, ex, ey, hx, hy)
            humanBaseIds = listOf(humanCc)
            aiBaseIds = listOf(aiCc)
            // No fixed center exists at setup: the assist resolves
            // the human's supply structure dynamically (see below).
            humanSupplyCenterId = -1
            fun template(name: String): ObjectTemplate =
                db.objectTemplate(name) ?: error("GameSession: template $name missing from the loaded data")
            ai.registerBuilder(
                aiPlayer.id, aiCc, template(ak.builderTemplate),
                ak.buildOrder.map { template(it) }, ak.supplyTemplate,
                superweaponTemplate = if (aiSuperweapon) template(ak.superweaponTemplate) else null,
                // Opt-in only: null (every scripted probe) = the AI
                // researches nothing, so standing digests cannot
                // observe slice 20. The Android game passes the AI
                // kit's own list explicitly.
                researchList = aiResearchList ?: emptyList()
            )
        } else {
            val humanSetup = setupSide(human, humanSide, hx, hy, ex, ey)
            val aiSetup = setupSide(aiPlayer, aiSide, ex, ey, hx, hy)
            humanBaseIds = humanSetup.first
            aiBaseIds = aiSetup.first
            humanSupplyCenterId = humanSetup.second
            ai.register(aiPlayer.id, aiSetup.first, aiSetup.second)
        }
    }

    /**
     * Slice 18: place one side's from-scratch kit — the command
     * center on the start anchor and one builder [BUILDER_FORWARD_MILLI]
     * toward the enemy anchor (the slice-17 BuildProbe arrangement).
     * Returns the command center's entity id.
     */
    private fun setupScratchSide(
        player: SimPlayer,
        kit: FactionKit,
        hx: Long, hy: Long, ex: Long, ey: Long
    ): Int {
        fun template(name: String): ObjectTemplate =
            db.objectTemplate(name) ?: error("GameSession: template $name missing from the loaded data")
        val cc = sim.spawnStatic(template(kit.commandCenterTemplate), hx, hy, player.id)
        val dirX = if (ex > hx) 1L else -1L
        sim.spawn(template(kit.builderTemplate), player.id, hx + dirX * BUILDER_FORWARD_MILLI, hy)
        return cc.id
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

    /**
     * The human's live supply-deposit structure. Pre-built mode: the
     * scenario-given center remembered at setup. From-scratch mode:
     * the first completed human structure carrying the human kit's
     * supply template — the human raises it during the match, so no
     * fixed id exists at setup (null until it stands).
     */
    private fun humanSupplyCenter(): Entity? {
        val kit = humanKit
        if (kit != null) {
            return sim.entities.firstOrNull {
                it.alive && it.ownerId == human.id && it.isStatic &&
                    !it.underConstruction &&
                    it.template.name.equals(kit.supplyTemplate, ignoreCase = true)
            }
        }
        return sim.entity(humanSupplyCenterId)?.takeIf { it.alive && it.ownerId == human.id }
    }

    private fun humanAssists() {
        // Elimination (the SkirmishAi rule, applied to the human):
        // no alive structures and no alive units left — ImmortalBody
        // fixtures do not count as surviving units (slice 20).
        if (!sim.isEliminated(human.id) &&
            sim.structuresOf(human.id).isEmpty() &&
            sim.aliveEntitiesOf(human.id).all { it.template.immortal }
        ) {
            sim.markEliminated(human)
        }
        // Auto-haul join: an idle human hauler joins the supply loop at
        // the human's supply center (the join half of SkirmishAi.economy).
        val center = humanSupplyCenter() ?: return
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
            sim.detachBuilder(e) // slice 17: re-tasking a builder releases its site/repair target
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
            sim.detachBuilder(e) // slice 17: as in orderMove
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

    /**
     * Guard order to a point (slice 28): each unit guards its
     * formation-offset anchor — it engages enemies that enter the
     * guarded area (radius = the unit's own VisionRange, the
     * kernel rule of [zhe.sim.Order.GuardTo]), chases them when
     * [pursue] holds, and returns to its anchor when the area is
     * clear. [flyingOnly] restricts engagement to aircraft.
     * Ordering a hauler pulls it out of the supply loop and
     * re-tasking a builder releases its site, exactly as for a
     * move order. Returns how many units accepted the order.
     */
    fun orderGuard(
        entityIds: Collection<Int>,
        xMilli: Long,
        yMilli: Long,
        pursue: Boolean = true,
        flyingOnly: Boolean = false
    ): Int {
        val units = orderableMobiles(entityIds)
        units.forEachIndexed { i, e ->
            if (e.supplyPhase != null) sim.cancelSupplyHaul(e)
            sim.detachBuilder(e) // slice 17: as in orderMove
            val (dx, dy) = formationOffset(i)
            e.order = Order.GuardTo(
                xMilli + dx, yMilli + dy, pursue = pursue, flyingOnly = flyingOnly
            )
        }
        return units.size
    }

    /** Stop order: units halt; a hauling truck leaves the supply loop. Returns units ordered. */
    fun orderStop(entityIds: Collection<Int>): Int {
        val units = orderableMobiles(entityIds)
        for (e in units) {
            if (e.supplyPhase != null) sim.cancelSupplyHaul(e)
            sim.detachBuilder(e) // slice 17: a stopped builder leaves its site waiting
            e.order = Order.Idle
        }
        return units.size
    }

    // ------------------------------------------------------------ construction (slice 17)

    /** The human builder entity behind [builderId], or null when it is not one (foreign/static/dead/non-builder). */
    private fun humanBuilder(builderId: Int): Entity? {
        val e = sim.entity(builderId) ?: return null
        if (!e.alive || e.ownerId != human.id || !sim.isBuilder(e)) return null
        return e
    }

    /**
     * The structure templates [builderId] may raise for the human —
     * the builder's own DOZER_CONSTRUCT palette from the INI chain,
     * in command-bar slot order; empty when [builderId] is not a live
     * human builder.
     */
    fun buildableStructures(builderId: Int): List<ObjectTemplate> {
        val b = humanBuilder(builderId) ?: return emptyList()
        return constructionPalettes[b.template.name.lowercase()] ?: emptyList()
    }

    /**
     * Why a build order would fail, or null when it would succeed —
     * the placement ghost's single source of truth (builder validity,
     * palette membership, funds, then the kernel's terrain check).
     */
    fun validateBuild(builderId: Int, templateName: String, xMilli: Long, yMilli: Long): String? {
        val b = humanBuilder(builderId) ?: return "not your builder"
        val template = buildableStructures(builderId)
            .firstOrNull { it.name.equals(templateName, ignoreCase = true) }
            ?: return "this builder cannot raise $templateName"
        if (human.cash < template.buildCost) return "insufficient funds"
        return sim.validatePlacement(template, xMilli, yMilli, human.id)
    }

    /**
     * Order the human builder [builderId] to raise [templateName] at
     * (xMilli, yMilli); returns null on success or the failure reason
     * (the same strings [validateBuild] produces). When the point
     * lands on one of the human's own builderless construction sites
     * of the same template, the builder instead RESUMES that site.
     */
    fun orderBuild(builderId: Int, templateName: String, xMilli: Long, yMilli: Long): String? {
        val b = humanBuilder(builderId) ?: return "not your builder"
        val template = buildableStructures(builderId)
            .firstOrNull { it.name.equals(templateName, ignoreCase = true) }
            ?: return "this builder cannot raise $templateName"
        // Resume: an own site of this template whose footprint covers
        // the point (or whose centre is within its radius) and which
        // has no builder — send this builder back to it.
        val resume = sim.entities.firstOrNull { site ->
            site.alive && site.ownerId == human.id && site.underConstruction &&
                site.constructionBuilderId < 0 &&
                site.template.name.equals(template.name, ignoreCase = true) &&
                distMilli(xMilli, yMilli, site.xMilli, site.yMilli) <= site.radiusMilli
        }
        if (resume != null) {
            return if (sim.assignBuilder(b, resume)) null else "cannot assign builder"
        }
        val reason = validateBuild(builderId, templateName, xMilli, yMilli)
        if (reason != null) return reason
        return if (sim.placeConstruction(human, b, template, xMilli, yMilli) != null) {
            null
        } else {
            "placement failed"
        }
    }

    /** Cancel the human's construction site [siteId] (kernel refund rules). Returns success. */
    fun orderCancelConstruction(siteId: Int): Boolean {
        val site = sim.entity(siteId) ?: return false
        return sim.cancelConstruction(human, site)
    }

    /**
     * Order the human builder [builderId] to repair the human
     * structure [structureId]; returns null on success or a reason.
     */
    fun orderRepair(builderId: Int, structureId: Int): String? {
        val b = humanBuilder(builderId) ?: return "not your builder"
        val target = sim.entity(structureId) ?: return "no such structure"
        if (!target.isStatic || target.ownerId != human.id) return "not your structure"
        return if (sim.orderRepair(b, target)) null else "cannot repair that"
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

    /**
     * Sell the human structure [structureId] (slice 28): returns
     * the refund (the kernel's sell rule — RefundValue when the
     * template declares one, else SellPercentage of BuildCost),
     * or -1 when refused (not the human's, not a structure, dead,
     * or still under construction — a site is cancelled, not sold).
     */
    fun sellStructure(structureId: Int): Int {
        val s = sim.entity(structureId) ?: return -1
        if (!s.isStatic || s.ownerId != human.id) return -1
        return sim.sellStructure(human, s)
    }

    /**
     * Cancel the queued item at [queueIndex] (0 = head) of the
     * human factory [factoryId] (slice 28): returns the refund
     * (full cost for an item that never started; the remaining
     * tick fraction for the head — see
     * [zhe.sim.Simulation.cancelFactoryQueueItem]), or -1 when
     * refused. Unit and research items share this one path.
     */
    fun cancelQueueItem(factoryId: Int, queueIndex: Int): Int {
        val f = sim.entity(factoryId) ?: return -1
        if (!f.isStatic || f.ownerId != human.id) return -1
        return sim.cancelFactoryQueueItem(human, f, queueIndex)
    }

    /** The human factory's queue, head first (empty when [factoryId] is not a human factory). */
    fun factoryQueue(factoryId: Int): List<QueueEntryView> {
        val f = sim.entity(factoryId) ?: return emptyList()
        if (!f.isStatic || f.ownerId != human.id) return emptyList()
        return sim.factoryQueueItems(f).map { item ->
            QueueEntryView(
                templateName = item.displayName,
                remainingTicks = item.remainingTicks,
                totalTicks = rescaleTicks(
                    item.template?.buildTimeTicks ?: item.upgrade?.buildTimeTicks ?: 0,
                    ticksPerSecond
                ),
                isResearch = item.upgrade != null
            )
        }
    }

    // ------------------------------------------------------------ slice 20: superweapon + research orders

    /**
     * Slice 29: the state of one General's power on a human
     * structure: whether its OCL chain resolved, the named refusal
     * when it did not (never a substitute), and — for a resolved
     * power — the science gate and the live per-player timer.
     */
    data class GeneralPowerView(
        val powerName: String,
        val resolved: Boolean,
        val refusalReason: String?,
        val unlocked: Boolean,
        /** Charged ticks toward [reloadTicks], in session ticks. */
        val chargeTicks: Int,
        /** Full reload in session ticks. */
        val reloadTicks: Int
    ) {
        val ready: Boolean get() = resolved && unlocked && chargeTicks >= reloadTicks
    }

    /**
     * Launch the human superweapon structure [structureId]'s weapon
     * at (xMilli, yMilli). Returns false when the structure is not
     * the human's, not a superweapon, unfinished, or not charged
     * (see [Simulation.fireSuperweapon]).
     */
    fun orderLaunchSuperweapon(structureId: Int, xMilli: Long, yMilli: Long): Boolean {
        val s = sim.entity(structureId) ?: return false
        if (!s.isStatic || s.ownerId != human.id) return false
        return sim.fireSuperweapon(human, s, xMilli, yMilli)
    }

    /** The human factory [factoryId]'s research options with live state (empty when not a human factory). */
    fun researchOptions(factoryId: Int): List<ResearchOptionView> {
        val f = sim.entity(factoryId) ?: return emptyList()
        if (!f.alive || !f.isStatic || f.ownerId != human.id) return emptyList()
        return sim.researchOptions(f).map { option ->
            val stats = db.research.upgrade(option.upgradeName)
            val key = option.upgradeName.lowercase()
            val researched = when (option.scope) {
                zhe.sim.ResearchScope.PLAYER -> key in human.researchedUpgrades
                zhe.sim.ResearchScope.OBJECT -> key in f.objectUpgrades
            }
            val queued = when (option.scope) {
                zhe.sim.ResearchScope.PLAYER -> sim.entities.any { e ->
                    e.alive && e.ownerId == human.id &&
                        e.factoryQueue.any { it.upgrade?.name?.lowercase() == key }
                }
                zhe.sim.ResearchScope.OBJECT ->
                    f.factoryQueue.any { it.upgrade?.name?.lowercase() == key }
            }
            ResearchOptionView(
                upgradeName = option.upgradeName,
                cost = stats?.buildCost ?: 0,
                totalTicks = rescaleTicks(stats?.buildTimeTicks ?: 0, ticksPerSecond),
                scope = option.scope.name,
                researched = researched,
                queued = queued
            )
        }
    }

    /** Enqueue research of [upgradeName] at the human factory [factoryId] (kernel rules apply). */
    fun enqueueResearch(factoryId: Int, upgradeName: String): Boolean {
        val f = sim.entity(factoryId) ?: return false
        if (!f.alive || !f.isStatic || f.ownerId != human.id) return false
        return sim.enqueueResearch(human, f, upgradeName)
    }

    // ------------------------------------------------------------ slice 28: sciences

    /**
     * Buy science [scienceName] for the human with science points
     * (PURCHASE_SCIENCE): returns null on success or the refusal
     * reason. The checks mirror [zhe.sim.Simulation.purchaseScience]
     * in its own order, so the reason names the actual blocker;
     * the kernel remains the authority (it re-validates).
     */
    fun purchaseScience(scienceName: String): String? {
        val stats = db.sciences[scienceName.lowercase()] ?: return "unknown science $scienceName"
        if (stats.purchasePointCost <= 0) return "${stats.name} is not purchasable (it is granted, not bought)"
        if (!stats.grantable) return "${stats.name} cannot be purchased"
        if (sim.scienceOwned(human, stats.name)) return "${stats.name} is already owned"
        val missing = stats.prerequisites.firstOrNull { !sim.scienceOwned(human, it) }
        if (missing != null) return "requires $missing first"
        if (human.sciencePoints < stats.purchasePointCost) {
            return "needs ${stats.purchasePointCost} science points (you have ${human.sciencePoints})"
        }
        return if (sim.purchaseScience(human, stats.name)) null else "purchase refused"
    }

    /**
     * Award science points to the human — the session-level
     * counterpart of a rank-up (the kernel models no experience
     * progression, so points enter a match only through here or a
     * scenario grant; see [zhe.sim.SimPlayer.sciencePoints]).
     */
    fun grantSciencePoints(points: Int) = sim.grantSciencePoints(human, points)

    /** Grant a science to the human without purchase (the rank/intrinsic award path). */
    fun grantScience(scienceName: String): Boolean = sim.grantScience(human, scienceName)

    /** The superweapon power name [structureId]'s template carries, or null (not the human's / not a superweapon). */
    fun superweaponPowerName(structureId: Int): String? {
        val s = sim.entity(structureId) ?: return null
        if (!s.isStatic || s.ownerId != human.id) return null
        return s.template.superweapon?.powerName
    }

    /**
     * Slice 29: the General's-power state of [powerName] on the
     * human structure [structureId] — null when the structure is not
     * the human's or its template carries the power in neither
     * resolved nor refused form.
     */
    fun generalPowerView(structureId: Int, powerName: String): GeneralPowerView? {
        val s = sim.entity(structureId) ?: return null
        if (!s.isStatic || s.ownerId != human.id) return null
        val spec = s.template.generalPower(powerName)
        if (spec == null) {
            val reason = s.template.generalPowerRefusals.entries
                .firstOrNull { it.key.equals(powerName, ignoreCase = true) }?.value
                ?: return null
            return GeneralPowerView(
                powerName = powerName,
                resolved = false,
                refusalReason = reason,
                unlocked = false,
                chargeTicks = 0,
                reloadTicks = 0
            )
        }
        val (charged, full) = sim.generalPowerCharge(human, spec)
        return GeneralPowerView(
            powerName = spec.powerName,
            resolved = true,
            refusalReason = null,
            unlocked = spec.requiredScience == null ||
                sim.scienceOwned(human, spec.requiredScience),
            chargeTicks = charged,
            reloadTicks = full
        )
    }

    /**
     * Slice 29: launch the human carrier [structureId]'s General's
     * power [powerName] at (xMilli, yMilli). Returns false when the
     * structure is not the human's or the kernel refuses (science
     * gate, charge, carrier state — see [Simulation.fireGeneralPower]).
     */
    fun orderGeneralPower(
        structureId: Int, powerName: String, xMilli: Long, yMilli: Long
    ): Boolean {
        val s = sim.entity(structureId) ?: return false
        if (!s.isStatic || s.ownerId != human.id) return false
        return sim.fireGeneralPower(human, s, powerName, xMilli, yMilli)
    }

    /** Set the rally point for units produced by the human factory [factoryId]. */
    fun setRallyPoint(factoryId: Int, xMilli: Long, yMilli: Long): Boolean {
        val f = sim.entity(factoryId) ?: return false
        if (!f.alive || !f.isStatic || f.ownerId != human.id) return false
        sim.setFactoryRallyPoint(f, xMilli, yMilli)
        return true
    }

    // ------------------------------------------------------------ snapshot

    private fun playerView(p: SimPlayer): PlayerView {
        val power = sim.powerState(p.id)
        return PlayerView(
            id = p.id,
            name = p.name,
            cash = p.cash,
            combatUnitCount = sim.combatUnitsOf(p.id).size,
            structureCount = sim.structuresOf(p.id).size,
            eliminated = sim.isEliminated(p.id),
            powerProduced = power.produced,
            powerUsed = power.used,
            lowPower = powerEnabled && power.lowPower,
            researchedUpgrades = db.research.upgrades.values
                .filter { it.name.lowercase() in p.researchedUpgrades }
                .map { it.name }
                .toSet(),
            sciencePoints = p.sciencePoints,
            sciences = db.sciences.values
                .filter { it.name.lowercase() in p.sciences }
                .map { it.name }
                .toSet()
        )
    }

    /**
     * Build the immutable presentation snapshot. Also advances the
     * facing cache: a mobile whose position changed since the previous
     * snapshot faces its movement direction; everything else keeps its
     * last facing. Call it on the same thread that steps the session,
     * after stepping.
     */
    fun snapshot(): GameSnapshot {
        // Slice 16: fold every Fire event appended since the previous
        // snapshot into the last-fired table (read-only; the kernel's
        // log is append-only, so the cursor visits each event once).
        val events = sim.events
        while (fireEventCursor < events.size) {
            val ev = events[fireEventCursor++]
            if (ev is SimEvent.Fire) lastFiredTickById[ev.shooterId] = ev.tick
        }
        val tickDelta = if (lastSnapshotTick < 0) 1 else maxOf(1, tick - lastSnapshotTick)
        lastSnapshotTick = tick
        val views = ArrayList<EntityView>(sim.entities.size)
        for (e in sim.entities) {
            if (!e.alive) continue
            var moving = false
            var speedMilliPerTick = 0L
            if (!e.isStatic) {
                val prev = lastPositions[e.id]
                if (prev != null && (prev.first != e.xMilli || prev.second != e.yMilli)) {
                    facings[e.id] = atan2(
                        (e.yMilli - prev.second).toDouble(),
                        (e.xMilli - prev.first).toDouble()
                    ).toFloat()
                    val d = distMilli(prev.first, prev.second, e.xMilli, e.yMilli)
                    moving = d > 0
                    speedMilliPerTick = d / tickDelta
                }
                lastPositions[e.id] = e.xMilli to e.yMilli
            }
            val target = if (e.targetId >= 0) sim.entity(e.targetId)?.takeIf { it.alive } else null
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
                selectable = e.ownerId == human.id,
                moving = moving,
                speedMilliPerTick = speedMilliPerTick,
                lastFiredTick = lastFiredTickById[e.id] ?: -1,
                targetXMilli = target?.xMilli,
                targetYMilli = target?.yMilli,
                constructionPermille = e.constructionProgressPermille,
                superweaponChargePermille =
                    if (e.template.superweapon != null) sim.superweaponChargePermille(e) else -1,
                superweaponReady = e.template.superweapon != null && sim.superweaponReady(e)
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
