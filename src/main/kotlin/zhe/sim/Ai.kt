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
    }

    /** Per-player wiring: which factory entities produce for the player, and where haulers deposit. */
    class PlayerSetup(val factoryIds: List<Int>, val supplyCenterId: Int)

    private val setups = LinkedHashMap<Int, PlayerSetup>()
    private val armyCursor = HashMap<Int, Int>()

    /** Register a player for AI control. [factoryIds] should be in entity id order. */
    fun register(playerId: Int, factoryIds: List<Int>, supplyCenterId: Int) {
        setups[playerId] = PlayerSetup(factoryIds, supplyCenterId)
        armyCursor.putIfAbsent(playerId, 0)
    }

    /** The last non-eliminated registered player, or null while the match is undecided (or drawn). */
    fun winner(): Int? {
        val alive = setups.keys.filter { !sim.isEliminated(it) }
        return if (alive.size == 1) alive.single() else null
    }

    /**
     * Advance the controllers by one harness tick: elimination checks
     * run every call; decisions run on the cadence. Call AFTER
     * [Simulation.step].
     */
    fun act() {
        for ((pid, _) in setups) {
            val p = sim.players[pid] ?: continue
            checkElimination(p)
        }
        if (decisionIntervalTicks > 1 && sim.tick % decisionIntervalTicks != 0) return
        for ((pid, setup) in setups) {
            val p = sim.players[pid] ?: continue
            if (sim.isEliminated(pid)) continue
            decide(p, setup)
        }
    }

    private fun checkElimination(p: SimPlayer) {
        if (sim.isEliminated(p.id)) return
        if (sim.structuresOf(p.id).isEmpty() && sim.aliveEntitiesOf(p.id).isEmpty()) {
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

    private fun economy(p: SimPlayer, setup: PlayerSetup, factories: List<Entity>) {
        // Factory-produced haulers join the loop at the supply center.
        val center = sim.entity(setup.supplyCenterId)
            ?.takeIf { it.alive && it.ownerId == p.id }
        if (center != null) {
            for (e in sim.entities) {
                if (e.alive && e.ownerId == p.id && e.template.supplySpec != null && e.supplyPhase == null) {
                    sim.startSupplyHaul(e, center)
                }
            }
        }
        val haulersAlive = sim.entities.count {
            it.alive && it.ownerId == p.id && it.template.supplySpec != null
        }
        val haulersQueued = factories.sumOf { f ->
            f.factoryQueue.count { it.template.supplySpec != null }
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
        if (p.cash >= bt.buildCost) sim.enqueueFactoryProduction(p, bestFactory!!, bt)
    }

    private fun production(p: SimPlayer, factories: List<Entity>) {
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
            f.factoryQueue.count { isCombatProduct(it.template) }
        }
        var cursor = armyCursor[p.id] ?: 0
        while (pending < ARMY_QUEUE_CAP && p.cash >= cheapest + ARMY_RESERVE_CASH) {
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
        val defenders = sim.combatUnitsOf(p.id).filter { it.order == Order.Idle }
        if (defenders.isEmpty()) return
        for (s in sim.structuresOf(p.id)) {
            val range = s.template.visionRangeMilli
            if (range <= 0) continue
            val range2 = range * range
            var threat: Entity? = null
            var bestD2 = Long.MAX_VALUE
            for (o in sim.entities) {
                if (!o.alive || !o.canFight || o.ownerId == p.id) continue
                val dx = o.xMilli - s.xMilli
                val dy = o.yMilli - s.yMilli
                val d2 = dx * dx + dy * dy
                if (d2 <= range2 && d2 < bestD2) {
                    bestD2 = d2
                    threat = o
                }
            }
            val t = threat ?: continue
            for (d in defenders) d.order = Order.AttackMoveTo(t.xMilli, t.yMilli)
            return
        }
    }

    private fun offense(p: SimPlayer) {
        val army = sim.combatUnitsOf(p.id).filter { it.order == Order.Idle }
        if (army.size < WAVE_THRESHOLD) return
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
}
