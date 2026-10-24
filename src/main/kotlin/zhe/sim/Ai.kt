package zhe.sim

/**
 * Stage-3 slice-4 deterministic skirmish AI: one controller per player,
 * driven by the match harness (probe/tests) calling [act] after each
 * simulation step.
 *
 * Determinism contract: decisions happen on a fixed tick cadence
 * ([DECISION_INTERVAL_TICKS]); every scan runs over entities in id
 * order and players in registration order; ties break to the lower id;
 * there is NO randomness anywhere — the "mix" of produced units is a
 * fixed round-robin cursor over the faction's combat templates, so a
 * match run twice yields the identical simulation digest.
 *
 * Policy (per decision, per player, in this order):
 *  1. ECONOMY — produced haulers standing idle join the supply loop at
 *     the player's supply center; while the player's hauler count
 *     (alive + queued) is below [DESIRED_HAULERS], one replacement
 *     hauler is enqueued at the cheapest producer that offers one.
 *  2. PRODUCTION — while cash ≥ cheapest combat product + reserve and
 *     the army queue is below its cap, enqueue combat units, cycling
 *     through the factories' combat products in (factory id, CommandSet
 *     slot) order. A "combat product" is a mobile, armed, non-hauler
 *     template from the INI-derived factory catalog.
 *  3. DEFENSE — if an enemy that can fight (the kernel's hostility
 *     rule: any owner ≠ self, neutrals included) stands within a
 *     structure's own VisionRange of any own structure, all idle own
 *     combat units attack-move to it.
 *  4. OFFENSE — when the idle combat army reaches [WAVE_THRESHOLD],
 *     the whole wave attack-moves at the nearest enemy-player
 *     structure (from the player's home anchor), or at the enemy's
 *     home anchor when no structures remain.
 *
 * Elimination (checked on every [act] call, before decisions): a
 * player with no alive structures and no alive units is announced
 * eliminated via [Simulation.markEliminated]. The winner is the last
 * non-eliminated player ([winner]).
 *
 * All thresholds are labeled sim parameters below — none of them comes
 * from the game data (the data has no skirmish-AI policy; retail's
 * AIData.ini scripts are a later stage).
 */
class SkirmishAi(
    private val sim: Simulation,
    /**
     * Decision cadence in SIM ticks. The default derives from
     * [DECISION_INTERVAL_TICKS] (a base-rate value) rescaled to the
     * sim's rate, so decisions happen every 0.5 s of game time at any
     * rate; an explicitly passed value is taken verbatim in sim ticks.
     */
    private val decisionIntervalTicks: Int = DECISION_INTERVAL_TICKS * sim.ticksPerSecond / TICKS_PER_SECOND
) {
    companion object {
        /** Decisions are taken every this many BASE ticks (0.5 s at the retail rate). */
        const val DECISION_INTERVAL_TICKS = 15

        /** Haulers (supply trucks / Chinooks / Workers) each AI keeps alive. */
        const val DESIRED_HAULERS = 2

        /** Cash kept unspent while deciding to produce combat units. */
        const val ARMY_RESERVE_CASH = 300

        /** Max combat units queued across a player's factories at once. */
        const val ARMY_QUEUE_CAP = 4

        /** Idle combat units that trigger an offensive wave. */
        const val WAVE_THRESHOLD = 6

        /** Idle defenders dispatched per visible intruder in [defense] (slice 20). */
        const val DEFENDERS_PER_THREAT = 3

        /** Build-spot candidate spacing around the command center (slice 17 sim parameter). */
        const val BUILD_SPOT_STEP_MILLI = 40_000L

        /** Outermost build-spot candidate ring (8 rings x 40 units = up to ~320 units out; slice 17). */
        const val BUILD_SPOT_MAX_RING = 8

        /** Decision cycles a site may sit stalled before the AI cancels and re-sites it (slice 17). */
        const val STALL_CANCEL_CYCLES = 3
    }

    /** Per-player wiring: which factory entities produce for the player, and where haulers deposit. */
    class PlayerSetup(val factoryIds: List<Int>, val supplyCenterId: Int)

    /**
     * Slice 17: builder-mode wiring for a player that starts with
     * only a command center and must CONSTRUCT its base: the CC
     * entity, the builder template it produces, the ordered list of
     * structure templates to raise (each at most once, in order),
     * and the supply structure's template name (its completed entity
     * becomes the haulers' deposit point once it exists).
     */
    class BuilderSetup(
        val commandCenterId: Int,
        val builderTemplate: ObjectTemplate,
        val buildOrder: List<ObjectTemplate>,
        val supplyTemplateName: String?,
        /**
         * Slice 20 (opt-in): the faction's superweapon structure,
         * raised LAST once the build order stands, and launched by
         * [superweaponStep] whenever charged. Null (the default) =
         * the AI never builds or fires one — every pre-slice-20
         * registration is bit-identical.
         */
        val superweaponTemplate: ObjectTemplate? = null,
        /**
         * Slice 20 (opt-in): a short deterministic research list —
         * upgrade names researched in order once the build order
         * stands and cash allows. Empty (the default) = no research.
         */
        val researchList: List<String> = emptyList()
    )

    private val setups = LinkedHashMap<Int, PlayerSetup>()
    private val builderSetups = LinkedHashMap<Int, BuilderSetup>()
    private val armyCursor = HashMap<Int, Int>()

    /** Slice 17: build-spot candidates that proved unusable per player (position blacklist after a stalled site). */
    private val buildBlacklist = HashMap<Int, MutableSet<Pair<Long, Long>>>()

    /** Slice 17: consecutive stalled decision cycles per construction site id. */
    private val buildStall = HashMap<Int, Int>()

    /** Register a player for AI control. [factoryIds] should be in entity id order. */
    fun register(playerId: Int, factoryIds: List<Int>, supplyCenterId: Int) {
        setups[playerId] = PlayerSetup(factoryIds, supplyCenterId)
        armyCursor.putIfAbsent(playerId, 0)
    }

    /**
     * Slice 17: register a player that builds its base from scratch
     * (see [BuilderSetup]). Legacy [register] players are untouched:
     * the builder logic runs only for builder-registered players, so
     * pre-built-base matches (and their digests) cannot observe it.
     */
    fun registerBuilder(
        playerId: Int,
        commandCenterId: Int,
        builderTemplate: ObjectTemplate,
        buildOrder: List<ObjectTemplate>,
        supplyTemplateName: String?,
        superweaponTemplate: ObjectTemplate? = null,
        researchList: List<String> = emptyList()
    ) {
        builderSetups[playerId] = BuilderSetup(
            commandCenterId, builderTemplate, buildOrder, supplyTemplateName,
            superweaponTemplate, researchList
        )
        armyCursor.putIfAbsent(playerId, 0)
    }

    /** Every AI-controlled player id, legacy registrations first, each in registration order. */
    private fun registeredIds(): List<Int> {
        val out = ArrayList<Int>(setups.keys)
        for (pid in builderSetups.keys) if (pid !in setups) out += pid
        return out
    }

    /** The last non-eliminated registered player, or null while the match is undecided (or drawn). */
    fun winner(): Int? {
        val alive = registeredIds().filter { !sim.isEliminated(it) }
        return if (alive.size == 1) alive.single() else null
    }

    /**
     * Advance the controllers by one harness tick: elimination checks
     * run every call; decisions run on the cadence. Call AFTER
     * [Simulation.step].
     */
    fun act() {
        for (pid in registeredIds()) {
            val p = sim.players[pid] ?: continue
            checkElimination(p)
        }
        if (decisionIntervalTicks > 1 && sim.tick % decisionIntervalTicks != 0) return
        for ((pid, setup) in setups) {
            val p = sim.players[pid] ?: continue
            if (sim.isEliminated(pid)) continue
            if (pid in builderSetups) continue // builder players decide below
            decide(p, setup)
        }
        for ((pid, bsetup) in builderSetups) {
            val p = sim.players[pid] ?: continue
            if (sim.isEliminated(pid)) continue
            builderDecide(p, bsetup)
        }
    }

    private fun checkElimination(p: SimPlayer) {
        if (sim.isEliminated(p.id)) return
        // Slice 20 (part 0): ImmortalBody fixtures (map spawners) do
        // not count as a surviving force — a side whose only remaining
        // entities are immortal fixtures is eliminated. Measured on
        // Dust Devil: GLA's map-placed AngryMobNexus (ImmortalBody,
        // 99999 HP) kept GLA "alive" forever after its real base fell,
        // and no match on that map could ever be decided.
        if (sim.structuresOf(p.id).isEmpty() &&
            sim.aliveEntitiesOf(p.id).all { it.template.immortal }
        ) {
            sim.markEliminated(p)
        }
    }

    private fun decide(p: SimPlayer, setup: PlayerSetup) {
        val factories = setup.factoryIds
            .mapNotNull { sim.entity(it) }
            .filter { it.alive && it.ownerId == p.id }
        economy(p, setup, factories)
        production(p, factories)
        defense(p)
        offense(p)
    }

    private fun isCombatProduct(t: ObjectTemplate): Boolean =
        t.weapon != null && !t.isStructure && t.supplySpec == null && t.maxHealthMilli != null

    private fun economy(p: SimPlayer, setup: PlayerSetup, factories: List<Entity>, reserve: Int = 0) {
        // Factory-produced haulers join the loop at the supply center.
        // Slice 20 (part-0 companion fix, measured): a hauler whose
        // registered center has DIED re-joins at the current center
        // too. The kernel's haul machine idles a center-less hauler
        // forever, and the join below used to take only phase-less
        // haulers — so when a fast enemy rush killed America's first
        // supply center on Dust Devil, its two Chinooks stood idle
        // with ZERO deliveries for the rest of the match while the
        // builder AI raised two more centers beside them (BuildProbe
        // trace, slice 20): permanent economic death from one early
        // kill. A hauler bound to a LIVE center is never touched.
        val center = sim.entity(setup.supplyCenterId)
            ?.takeIf { it.alive && it.ownerId == p.id }
        if (center != null) {
            for (e in sim.entities) {
                if (!e.alive || e.ownerId != p.id || e.template.supplySpec == null) continue
                val bound = sim.entity(e.supplyCenterId)
                if (e.supplyPhase == null || bound == null || !bound.alive) {
                    sim.startSupplyHaul(e, center)
                }
            }
        }
        val haulersAlive = sim.entities.count {
            it.alive && it.ownerId == p.id && it.template.supplySpec != null
        }
        val haulersQueued = factories.sumOf { f ->
            f.factoryQueue.count { it.template?.supplySpec != null }
        }
        if (haulersAlive + haulersQueued >= DESIRED_HAULERS) return
        // Cheapest hauler option across own factories (first factory wins ties).
        var bestFactory: Entity? = null
        var bestTemplate: ObjectTemplate? = null
        for (f in factories) {
            for (t in sim.productsOf(f)) {
                if (t.supplySpec == null) continue
                if (bestTemplate == null || t.buildCost < bestTemplate.buildCost) {
                    bestFactory = f
                    bestTemplate = t
                }
            }
        }
        val bt = bestTemplate ?: return
        if (p.cash >= bt.buildCost + reserve) sim.enqueueFactoryProduction(p, bestFactory!!, bt)
    }

    private fun production(p: SimPlayer, factories: List<Entity>, reserve: Int = 0) {
        // Combat options in (factory id, CommandSet slot) order; a
        // template offered by several factories is produced at the first.
        val options = ArrayList<Pair<Entity, ObjectTemplate>>()
        val seen = HashSet<String>()
        for (f in factories) {
            for (t in sim.productsOf(f)) {
                if (!isCombatProduct(t)) continue
                if (seen.add(t.name.lowercase())) options += f to t
            }
        }
        if (options.isEmpty()) return
        val cheapest = options.minOf { it.second.buildCost }
        var pending = factories.sumOf { f ->
            f.factoryQueue.count { it.template?.let { t -> isCombatProduct(t) } == true }
        }
        var cursor = armyCursor[p.id] ?: 0
        while (pending < ARMY_QUEUE_CAP && p.cash >= cheapest + ARMY_RESERVE_CASH + reserve) {
            var picked = -1
            for (k in options.indices) {
                val idx = (cursor + k) % options.size
                if (options[idx].second.buildCost <= p.cash) {
                    picked = idx
                    break
                }
            }
            if (picked < 0) break
            val (f, t) = options[picked]
            if (!sim.enqueueFactoryProduction(p, f, t)) break
            cursor = picked + 1
            pending++
        }
        armyCursor[p.id] = cursor
    }

    private fun defense(p: SimPlayer) {
        val idle = sim.combatUnitsOf(p.id).filter { it.order == Order.Idle }
        if (idle.isEmpty()) return
        for (s in sim.structuresOf(p.id)) {
            val range = s.template.visionRangeMilli
            if (range <= 0) continue
            val range2 = range * range
            var threat: Entity? = null
            var bestD2 = Long.MAX_VALUE
            var threatCount = 0
            for (o in sim.entities) {
                if (!o.alive || !o.canFight || o.ownerId == p.id) continue
                val dx = o.xMilli - s.xMilli
                val dy = o.yMilli - s.yMilli
                val d2 = dx * dx + dy * dy
                if (d2 <= range2) {
                    threatCount++
                    if (d2 < bestD2) {
                        bestD2 = d2
                        threat = o
                    }
                }
            }
            val t = threat ?: continue
            // Slice 20 (part 0): the response is PROPORTIONATE — at
            // most [DEFENDERS_PER_THREAT] Idle defenders per visible
            // intruder, nearest to the threat first. The slice-12
            // form committed EVERY Idle unit to the first structure
            // that saw anything; measured on Dust Devil (BuildProbe
            // scenario): one GLA AngryMobNexus lingering inside an
            // America structure's vision absorbed attack-move orders
            // for the entire produced army (132 of 136 combat units
            // at tick 30,000 all ordered onto the mob's stale
            // position), offense never received an Idle unit again,
            // and the match could not be decided. A raid still scales
            // the response (3 per intruder, capped by the Idle pool);
            // a lone intruder gets 3.
            val defenders = idle
                .sortedBy { val dx = it.xMilli - t.xMilli; val dy = it.yMilli - t.yMilli; dx * dx + dy * dy }
                .take(threatCount * DEFENDERS_PER_THREAT)
            for (d in defenders) d.order = Order.AttackMoveTo(t.xMilli, t.yMilli)
            return
        }
    }

    private fun offense(p: SimPlayer, mopUpAll: Boolean = false) {
        // Builder-mode endgame (slice 17): once no enemy structure
        // stands, EVERY combat unit joins the mop-up, re-tasked each
        // decision. Without this, units still attack-moving onto a
        // dead structure's position can mill around its crowded
        // corpse point indefinitely (separation keeps them out of
        // exact-arrival reach) while the last enemy remnant — often
        // a lone hauler — survives forever and the match never ends.
        // The legacy path never sets mopUpAll: its waves, thresholds
        // and digest are untouched.
        val enemyHasStructure = sim.entities.any {
            it.alive && it.isStatic && it.ownerId >= 0 && it.ownerId != p.id && !sim.isEliminated(it.ownerId)
        }
        val mopUp = mopUpAll && !enemyHasStructure
        val army = if (mopUp) {
            sim.combatUnitsOf(p.id)
        } else {
            sim.combatUnitsOf(p.id).filter { it.order == Order.Idle }
        }
        if (army.isEmpty()) return
        if (!mopUp && army.size < WAVE_THRESHOLD) return
        var target: Entity? = null
        var bestD2 = Long.MAX_VALUE
        for (o in sim.entities) {
            if (!o.alive || !o.isStatic || o.ownerId == p.id || o.ownerId < 0) continue
            if (sim.isEliminated(o.ownerId)) continue
            val dx = o.xMilli - p.homeXMilli
            val dy = o.yMilli - p.homeYMilli
            val d2 = dx * dx + dy * dy
            if (d2 < bestD2) {
                bestD2 = d2
                target = o
            }
        }
        val tx: Long
        val ty: Long
        if (target != null) {
            tx = target.xMilli
            ty = target.yMilli
        } else {
            // No enemy structure left standing: mop up the lowest-id
            // surviving enemy entity; failing that, march on another
            // player's start position.
            val remnant = sim.entities
                .firstOrNull { it.alive && it.ownerId >= 0 && it.ownerId != p.id && !sim.isEliminated(it.ownerId) }
            if (remnant != null) {
                tx = remnant.xMilli
                ty = remnant.yMilli
            } else {
                val enemy = sim.players.values
                    .firstOrNull { it.id != p.id && !sim.isEliminated(it.id) } ?: return
                tx = enemy.homeXMilli
                ty = enemy.homeYMilli
            }
        }
        for (u in army) u.order = Order.AttackMoveTo(tx, ty)
    }

    // ---------------------------------------------------------------
    // Slice 17: builder mode — construct the base from scratch.
    //
    // The policy adds ONE step in front of the ordinary decide():
    // keep a builder alive, keep it raising the first missing
    // structure of the build order, then run the unchanged
    // economy/production/defense/offense over the factories and
    // supply center that EXIST BY NOW (both are discovered per
    // decision, not registered — a war factory becomes a producer
    // the tick its construction completes). Everything is scan-order
    // deterministic like the rest of this class: entities in id
    // order, build-spot candidates in a fixed ring scan around the
    // command center, first valid spot wins (supply structures prefer
    // the valid spot nearest a supply source — retail supply centers
    // belong next to their docks).
    // ---------------------------------------------------------------

    private fun builderDecide(p: SimPlayer, bs: BuilderSetup) {
        buildStep(p, bs)
        val factories = sim.entities.filter {
            it.alive && it.isStatic && it.ownerId == p.id && sim.productsOf(it).isNotEmpty()
        }
        val supply = bs.supplyTemplateName?.let { name ->
            sim.entities.firstOrNull {
                it.alive && it.isStatic && it.ownerId == p.id && it.template.name.equals(name, ignoreCase = true)
            }
        }
        val transient = PlayerSetup(factories.map { it.id }, supply?.id ?: -1)
        // Build-order discipline: while a structure is still missing,
        // its BuildCost is held in reserve — army and hauler production
        // may not spend the cash the next building needs. Without this
        // a from-scratch side can deadlock (production drains the cash
        // before the economy building — e.g. America's Airfield, its
        // only Chinook source — is ever afforded). The legacy path
        // never reserves (reserve = 0 there, bit-identical).
        val reserve = chooseBuildGoal(p, bs)?.buildCost ?: 0
        economy(p, transient, factories, reserve)
        production(p, factories, reserve)
        defense(p)
        offense(p, mopUpAll = true)
        if (bs.superweaponTemplate != null) superweaponStep(p)
        if (bs.researchList.isNotEmpty() && chooseBuildGoal(p, bs) == null) researchStep(p, bs)
    }

    /**
     * Slice 20: fire every ready superweapon this player owns. The
     * ONE targeting rule (documented, deterministic): the enemy
     * command center when one stands; otherwise the enemy structure
     * with the most enemy structures within 100 units of it (the
     * densest cluster), ties to the lowest entity id. Fires at the
     * chosen structure's position.
     */
    private fun superweaponStep(p: SimPlayer) {
        val targets = sim.entities.filter {
            it.alive && it.isStatic && it.ownerId != p.id && it.ownerId >= 0 &&
                !sim.isEliminated(it.ownerId)
        }
        if (targets.isEmpty()) return
        val cc = targets.filter { it.template.name.contains("CommandCenter", ignoreCase = true) }
            .minByOrNull { it.id }
        val aim = cc ?: targets.maxWithOrNull(
            compareBy(
                { t: Entity ->
                    targets.count { o ->
                        o.ownerId == t.ownerId &&
                            distMilli(o.xMilli, o.yMilli, t.xMilli, t.yMilli) <= 100_000L
                    }
                },
                { t: Entity -> -t.id }
            )
        ) ?: return
        for (e in sim.entities) {
            if (!e.alive || e.ownerId != p.id || e.template.superweapon == null) continue
            if (sim.superweaponReady(e)) {
                sim.fireSuperweapon(p, e, aim.xMilli, aim.yMilli)
            }
        }
    }

    /**
     * Slice 20: research the next unresearched entry of the setup's
     * list at the first own completed factory that offers it and
     * stands idle, when cash covers the cost plus the army reserve.
     */
    private fun researchStep(p: SimPlayer, bs: BuilderSetup) {
        for (name in bs.researchList) {
            if (name.lowercase() in p.researchedUpgrades) continue
            val stats = sim.researchGraph.upgrade(name) ?: continue
            if (p.cash < stats.buildCost + ARMY_RESERVE_CASH) return
            // Try every idle completed factory offering this upgrade
            // (an OBJECT-scope upgrade may already sit on one plant
            // while another can still take it); one success ends the
            // step, matching the one-decision-one-action cadence.
            val candidates = sim.entities.filter { f ->
                f.alive && f.isStatic && f.ownerId == p.id && !f.underConstruction &&
                    f.factoryQueue.isEmpty() &&
                    sim.researchOptions(f).any { it.upgradeName.equals(name, ignoreCase = true) }
            }
            for (f in candidates) {
                if (sim.enqueueResearch(p, f, name)) return
            }
        }
    }

    private fun buildStep(p: SimPlayer, bs: BuilderSetup) {
        val cc = sim.entity(bs.commandCenterId)?.takeIf { it.alive && it.ownerId == p.id }
        val builders = sim.entities.filter {
            it.alive && it.ownerId == p.id && it.template.name.equals(bs.builderTemplate.name, ignoreCase = true)
        }
        if (builders.isEmpty()) {
            // Replace a lost builder at the command center (its
            // UNIT_BUILD product in the real data for all factions).
            if (cc != null) {
                val bt = sim.productsOf(cc)
                    .firstOrNull { it.name.equals(bs.builderTemplate.name, ignoreCase = true) }
                val queued = cc.factoryQueue.any {
                    it.template?.name.equals(bs.builderTemplate.name, ignoreCase = true)
                }
                if (bt != null && !queued && p.cash >= bt.buildCost) {
                    sim.enqueueFactoryProduction(p, cc, bt)
                }
            }
            return
        }

        // Stall recovery: a site whose builder stands idle out of
        // range (its approach path failed) will never progress —
        // after a few decision cycles, cancel it (the kernel refunds
        // the un-built fraction, ~full for a site that never started)
        // and blacklist the spot so the retry lands elsewhere.
        for (site in sim.entities) {
            if (!site.alive || site.ownerId != p.id || !site.underConstruction) continue
            val b = sim.entity(site.constructionBuilderId) ?: continue
            val reach = site.radiusMilli + b.radiusMilli + 5_000L
            val stalled = b.buildSiteId == site.id && b.order == Order.Idle &&
                distMilli(b.xMilli, b.yMilli, site.xMilli, site.yMilli) > reach
            if (stalled) {
                val n = (buildStall[site.id] ?: 0) + 1
                if (n >= STALL_CANCEL_CYCLES) {
                    buildStall.remove(site.id)
                    buildBlacklist.getOrPut(p.id) { HashSet() } += site.xMilli to site.yMilli
                    sim.cancelConstruction(p, site)
                } else {
                    buildStall[site.id] = n
                }
            } else {
                buildStall.remove(site.id)
            }
        }

        val freeBuilder = builders.firstOrNull { it.buildSiteId < 0 && it.repairTargetId < 0 } ?: return

        // Resume a builderless site before starting a new one (an
        // initiated GLA site self-builds and needs nobody).
        val orphan = sim.entities.firstOrNull { site ->
            site.alive && site.ownerId == p.id && site.underConstruction &&
                site.constructionBuilderId < 0 &&
                !(site.template.side?.equals("GLA", ignoreCase = true) == true && site.constructionInitiated)
        }
        if (orphan != null) {
            sim.assignBuilder(freeBuilder, orphan)
            return
        }

        val goal = chooseBuildGoal(p, bs) ?: return
        if (p.cash < goal.buildCost) return
        val anchor = cc ?: sim.structuresOf(p.id).firstOrNull()
        val ax = anchor?.xMilli ?: p.homeXMilli
        val ay = anchor?.yMilli ?: p.homeYMilli
        val spot = findBuildSpot(p, goal, ax, ay) ?: return
        sim.placeConstruction(p, freeBuilder, goal, spot.first, spot.second)
    }

    /**
     * The next structure to raise: when the power model is on and the
     * side is low on power despite owning a completed non-plant
     * structure, another power plant jumps the queue (retail players
     * do the same); otherwise the first build-order template with no
     * completed and no under-construction instance.
     */
    private fun chooseBuildGoal(p: SimPlayer, bs: BuilderSetup): ObjectTemplate? {
        val completed = HashSet<String>()
        val building = HashSet<String>()
        for (e in sim.entities) {
            if (!e.alive || e.ownerId != p.id || !e.isStatic) continue
            if (e.underConstruction) building += e.template.name.lowercase() else completed += e.template.name.lowercase()
        }
        val plant = bs.buildOrder.firstOrNull { it.energyProduction > 0 }
        if (plant != null && sim.powerEnabled && sim.powerState(p.id).lowPower &&
            plant.name.lowercase() !in building &&
            completed.any { it != plant.name.lowercase() }
        ) {
            return plant
        }
        for (t in bs.buildOrder) {
            val n = t.name.lowercase()
            if (n !in completed && n !in building) return t
        }
        // Slice 20 (opt-in): the superweapon structure is the FINAL
        // build goal, after the whole order stands.
        val sw = bs.superweaponTemplate
        if (sw != null) {
            val n = sw.name.lowercase()
            if (n !in completed && n !in building) return sw
        }
        return null
    }

    /**
     * Deterministic candidate scan around (ax, ay): Chebyshev rings
     * of [BUILD_SPOT_STEP_MILLI] out to [BUILD_SPOT_MAX_RING] rings,
     * row-major within a ring — the first position the kernel's own
     * [Simulation.validatePlacement] accepts (blacklisted positions
     * skipped). A supply-center template instead picks, among ALL
     * valid candidates, the one nearest a supply source.
     */
    private fun findBuildSpot(
        p: SimPlayer, template: ObjectTemplate, ax: Long, ay: Long
    ): Pair<Long, Long>? {
        val banned = buildBlacklist[p.id] ?: emptySet()
        val preferSupply = "FS_SUPPLY_CENTER" in template.kindOf
        val sources = if (preferSupply) {
            sim.entities.filter {
                it.alive && it.isStatic && it.template.name.lowercase() in Simulation.SUPPLY_SOURCE_NAMES
            }
        } else {
            emptyList()
        }
        var best: Pair<Long, Long>? = null
        var bestD2 = Long.MAX_VALUE
        for (ring in 1..BUILD_SPOT_MAX_RING) {
            for (dy in -ring..ring) {
                for (dx in -ring..ring) {
                    if (maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != ring) continue
                    val x = ax + dx * BUILD_SPOT_STEP_MILLI
                    val y = ay + dy * BUILD_SPOT_STEP_MILLI
                    if ((x to y) in banned) continue
                    if (sim.validatePlacement(template, x, y, p.id) != null) continue
                    if (!preferSupply) return x to y
                    // No live supply source left (docks are 1-HP
                    // statics in the real data and die): every valid
                    // candidate ties at 0 and the first one wins, as
                    // in the plain scan — otherwise a supply center
                    // could never be rebuilt once the docks are gone.
                    var d2 = if (sources.isEmpty()) 0L else Long.MAX_VALUE
                    for (s in sources) {
                        val ddx = s.xMilli - x
                        val ddy = s.yMilli - y
                        val dd = ddx * ddx + ddy * ddy
                        if (dd < d2) d2 = dd
                    }
                    if (d2 < bestD2) {
                        bestD2 = d2
                        best = x to y
                    }
                }
            }
        }
        return best
    }
}
