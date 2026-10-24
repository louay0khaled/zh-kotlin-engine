package probe

import zhe.big.BigArchive
import zhe.game.GameSession
import zhe.map.ZhMap
import zhe.sim.Order
import zhe.sim.PassabilityGrid
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.IniPatchLayer
import zhe.sim.TemplateDb
import java.io.File
import kotlin.system.exitProcess

/**
 * Stage-4 slice 12 headless proof on real data: a SCRIPTED human
 * player driving zhe.game.GameSession's public API (production +
 * attack-move waves only) against the GLA SkirmishAi on the real
 * Tournament Tundra — America at the first player start, GLA at the
 * second, the slice-4 base setups, real DefaultStartingCash, the real
 * passability grid, and the INI-derived production catalogs.
 *
 * The script (deterministic, tick-driven, no randomness):
 *  - every 15 ticks (the AI's own decision cadence): while cash covers
 *    the cheapest combat product + 300 reserve and fewer than 4 combat
 *    items are queued across the human's factories, enqueue the next
 *    combat product in (factory id, CommandSet slot) round-robin —
 *    the SkirmishAi production policy, re-issued through GameSession;
 *  - whenever 6+ human combat units stand idle, the whole wave
 *    attack-moves the nearest standing enemy structure (from the
 *    human home anchor), else the enemy home anchor.
 * The human gets NO defense script and NO economy script (GameSession's
 * idle-hauler auto-join is the only assist), so the script is strictly
 * weaker than a second SkirmishAi — either side may win; the gate is
 * that the match plays out through the controller's API with real
 * production, real supply deliveries and real deaths, and that two
 * runs digest IDENTICALLY (the controller layer adds no
 * nondeterminism).
 *
 * Any failed assertion aborts with a nonzero exit code.
 */
private var failures = 0

private fun assert(name: String, cond: Boolean, detail: String = "") {
    if (cond) {
        println("  PASS $name")
    } else {
        failures++
        println("  FAIL $name $detail")
    }
}

private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

private class MatchResult(
    val digest: String,
    val ticksRun: Int,
    val outcome: GameSession.Outcome,
    val humanCombatProduced: Int,
    val humanDeliveries: Int,
    val deaths: Int,
    val humanCash: Int,
    val aiCash: Int,
    val humanArmy: Int,
    val aiArmy: Int,
    val humanStructures: Int,
    val aiStructures: Int
)

private fun isCombatProduct(t: zhe.sim.ObjectTemplate): Boolean =
    t.weapon != null && !t.isStructure && t.supplySpec == null && t.maxHealthMilli != null

private fun runScriptedMatch(db: TemplateDb, world: SimWorld, grid: PassabilityGrid): MatchResult {
    val session = GameSession(db, world, grid)
    val sim = session.sim
    val human = session.human
    val aiPlayer = session.aiPlayer
    val factoryIds = session.humanBaseIds

    // Combat options in (factory id, CommandSet slot) order, first
    // factory wins a duplicated product — the AI's own enumeration.
    val options = ArrayList<Pair<Int, zhe.sim.ObjectTemplate>>()
    val seen = HashSet<String>()
    for (fid in factoryIds) {
        for (t in session.productsOf(fid)) {
            if (!isCombatProduct(t)) continue
            if (seen.add(t.name.lowercase())) options += fid to t
        }
    }
    check(options.isNotEmpty()) { "no human combat products resolved from the real catalogs" }
    val cheapest = options.minOf { it.second.buildCost }
    var cursor = 0

    var ticks = 0
    while (!session.isOver && ticks < session.maxTicks) {
        session.step()
        ticks++
        if (sim.tick % 15 != 0) continue

        // Production (through GameSession.enqueueProduction only).
        var pending = factoryIds.sumOf { fid ->
            session.factoryQueue(fid).count { q ->
                db.objectTemplate(q.templateName)?.let { isCombatProduct(it) } == true
            }
        }
        while (pending < 4 && human.cash >= cheapest + 300) {
            var picked = -1
            for (k in options.indices) {
                val idx = (cursor + k) % options.size
                if (options[idx].second.buildCost <= human.cash) {
                    picked = idx
                    break
                }
            }
            if (picked < 0) break
            val (fid, t) = options[picked]
            if (!session.enqueueProduction(fid, t.name)) break
            cursor = picked + 1
            pending++
        }

        // Offense: a 6+ idle wave attack-moves the nearest enemy
        // structure (from the human home anchor), else the enemy anchor.
        val army = sim.combatUnitsOf(human.id).filter { it.order == Order.Idle }
        if (army.size >= 6) {
            var tx = aiPlayer.homeXMilli
            var ty = aiPlayer.homeYMilli
            var bestD2 = Long.MAX_VALUE
            for (o in sim.entities) {
                if (!o.alive || !o.isStatic || o.ownerId != aiPlayer.id) continue
                val dx = o.xMilli - human.homeXMilli
                val dy = o.yMilli - human.homeYMilli
                val d2 = dx * dx + dy * dy
                if (d2 < bestD2) {
                    bestD2 = d2
                    tx = o.xMilli
                    ty = o.yMilli
                }
            }
            session.orderAttackMove(army.map { it.id }, tx, ty)
        }
    }

    val humanFactories = factoryIds.toSet()
    val combatProduced = sim.events.filterIsInstance<SimEvent.FactoryProduceStart>()
        .count { it.factoryId in humanFactories && db.objectTemplate(it.templateName)?.let { t -> isCombatProduct(t) } == true }
    val deliveries = sim.events.filterIsInstance<SimEvent.SupplyDelivered>()
        .count { it.playerId == human.id }
    return MatchResult(
        digest = session.digest(),
        ticksRun = ticks,
        outcome = session.outcome(),
        humanCombatProduced = combatProduced,
        humanDeliveries = deliveries,
        deaths = sim.totalDeaths,
        humanCash = human.cash,
        aiCash = aiPlayer.cash,
        humanArmy = sim.combatUnitsOf(human.id).size,
        aiArmy = sim.combatUnitsOf(aiPlayer.id).size,
        humanStructures = sim.structuresOf(human.id).size,
        aiStructures = sim.structuresOf(aiPlayer.id).size
    )
}

fun main(args: Array<String>) {
    val extractDir = File(args[0])
    val bigPath = args[1]

    println("== TEMPLATE DB (real INI extract set: ${extractDir.path}) ==")
    // Slice 21: optional Community Patch layer (3rd arg = patch .big).
    val patchLayer = args.getOrNull(2)?.let { p ->
        IniPatchLayer.fromArchive(BigArchive.parse(File(p).readBytes())).also {
            println("== COMMUNITY PATCH LAYER: active — ${it.totalIniEntries} INI entries, ${it.consumedIniEntries} consumed by the sim roles ==")
        }
    }
    val db = TemplateDb.load(extractDir, patchLayer)
    println("  GameData DefaultStartingCash = ${db.defaultStartingCash}")

    println("== WORLD (Tournament Tundra from $bigPath) ==")
    val arc = BigArchive.parse(File(bigPath).readBytes())
    val entry = arc.entries.firstOrNull { baseName(it.name).equals("Tournament Tundra.map", ignoreCase = true) }
    check(entry != null) { "Tournament Tundra.map not in archive" }
    val map = ZhMap.parse(arc.extract(entry))
    val world = SimWorld(map)
    val grid = PassabilityGrid.fromMap(world, db)
    println("  playerStarts: " + world.playerStarts.entries.joinToString(", ") {
        "#${it.key} -> (${it.value.first / 1000}, ${it.value.second / 1000})"
    })

    println("== SCRIPTED MATCH 1 (human script via GameSession vs GLA AI) ==")
    val m1 = runScriptedMatch(db, world, grid)
    println(
        "  match: ticks=${m1.ticksRun} outcome=${m1.outcome}" +
            " humanCombatProduced=${m1.humanCombatProduced} humanDeliveries=${m1.humanDeliveries}" +
            " deaths=${m1.deaths}" +
            " cash H=${m1.humanCash} AI=${m1.aiCash}" +
            " army H=${m1.humanArmy} AI=${m1.aiArmy}" +
            " structures H=${m1.humanStructures} AI=${m1.aiStructures}"
    )
    println("== SCRIPTED MATCH 2 (determinism) ==")
    val m2 = runScriptedMatch(db, world, grid)
    println("  match2: ticks=${m2.ticksRun} outcome=${m2.outcome} digest=${m2.digest}")

    println("== ASSERTIONS ==")
    assert("human produced >= 5 combat units via GameSession", m1.humanCombatProduced >= 5, "produced=${m1.humanCombatProduced}")
    assert("human supply deliveries >= 1", m1.humanDeliveries >= 1, "deliveries=${m1.humanDeliveries}")
    assert("total deaths >= 5", m1.deaths >= 5, "deaths=${m1.deaths}")
    assert(
        "match decided or cap reached",
        m1.outcome != GameSession.Outcome.ONGOING,
        "outcome=${m1.outcome} ticks=${m1.ticksRun}"
    )
    if (m1.outcome == GameSession.Outcome.TIMEOUT) {
        println(
            "  STALEMATE at the cap: human cash=${m1.humanCash} army=${m1.humanArmy}" +
                " structures=${m1.humanStructures}; AI cash=${m1.aiCash} army=${m1.aiArmy}" +
                " structures=${m1.aiStructures} — neither side eliminated in ${m1.ticksRun} ticks."
        )
    }
    assert(
        "match deterministic across runs",
        m1.digest == m2.digest && m1.ticksRun == m2.ticksRun,
        "${m1.digest} vs ${m2.digest}"
    )
    println("  match digest: ${m1.digest}")

    if (failures > 0) {
        println("GAME PROBE: $failures ASSERTION(S) FAILED")
        exitProcess(1)
    }
    println("GAME PROBE: ALL ASSERTIONS PASSED")
}
