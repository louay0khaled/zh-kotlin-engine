package probe

import zhe.big.BigArchive
import zhe.map.ZhMap
import zhe.sim.PassabilityGrid
import zhe.sim.PowerModel
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.Simulation
import zhe.sim.SkirmishAi
import zhe.sim.IniPatchLayer
import zhe.sim.TemplateDb
import java.io.File
import kotlin.system.exitProcess

/**
 * Stage-4 slice 17 proof on real data: an AI-vs-AI match on the real
 * Dust Devil map (290x290 tiles — the smallest 2-player map with
 * supply statics in the corpus, by census: 2 starts, 4 supply
 * statics; Tundra's 410x410 made from-scratch matches with full
 * retail production catalogs a wall-clock outlier) that starts from
 * NOTHING but a CommandCenter and one builder per side. The
 * builder-mode SkirmishAi must raise each
 * faction's real base through the real construction chain (dozer /
 * worker palettes from CommandButton.ini, BuildCost/BuildTime/
 * EnergyProduction from the real Object INI), power the America side
 * from its own power plant, field armies through the dynamically
 * discovered factories, and fight to an actual elimination.
 *
 * Assertions: both build orders complete in full, combat units are
 * produced on both sides, America ends with produced power > 0 while
 * GLA (no power plants in its data) stays 0/0, a winner is declared
 * before the tick cap, and the whole match is deterministic (digest
 * x2 identical). The digest printed here is the slice-17 regression
 * value; it does NOT replace the slice-4 / GameProbe gates (those
 * scenarios never enable construction or the power model).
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

private class BuildResult(
    val digest: String,
    val ticksRun: Int,
    val winnerName: String?,
    val completedByPlayer: Map<Int, Set<String>>,
    val americaCombatProduced: Int,
    val glaCombatProduced: Int,
    val americaPowerProduced: Int,
    val americaPowerUsed: Int,
    val glaPowerProduced: Int,
    val glaPowerUsed: Int,
    val deaths: Int
)

private fun runBuildMatch(db: TemplateDb, world: SimWorld, grid: PassabilityGrid): BuildResult {
    val powerModel = PowerModel(
        db.minLowEnergyProductionSpeedTenThousandths,
        db.maxLowEnergyProductionSpeedTenThousandths,
        db.lowEnergyPenaltyModifierTenThousandths
    )
    val sim = Simulation(world, grid, db.valuePerSupplyBox, db.productions.resolve(db), powerModel = powerModel)
    val startNums = world.playerStarts.keys.sorted()
    require(startNums.size >= 2) { "need at least 2 player starts, got $startNums" }
    val (ax, ay) = world.playerStarts[startNums[0]]!!
    val (bx, by) = world.playerStarts[startNums[1]]!!

    val america = sim.addPlayer("America", "America", db.defaultStartingCash, ax, ay)
    val gla = sim.addPlayer("GLA", "GLA", db.defaultStartingCash, bx, by)
    for (s in world.staticSpawns(db)) {
        sim.spawnStatic(db.objectTemplate(s.templateName)!!, s.xMilli, s.yMilli)
    }

    fun template(name: String) = db.objectTemplate(name) ?: error("$name missing from the real data")

    val americaCC = sim.spawnStatic(template("AmericaCommandCenter"), ax, ay, america.id)
    sim.spawn(template("AmericaVehicleDozer"), america.id, ax + 90_000, ay)
    val glaCC = sim.spawnStatic(template("GLACommandCenter"), bx, by, gla.id)
    sim.spawn(template("GLAInfantryWorker"), gla.id, bx - 90_000, by)

    println(
        "  power model: min=${powerModel.minLowSpeedTenThousandths}" +
            " max=${powerModel.maxLowSpeedTenThousandths} penalty=${powerModel.penaltyTenThousandths}" +
            " (from the real GameData.ini)"
    )
    println(
        "  America palette: ${db.constructions.structuresOf("AmericaVehicleDozer")}" +
            " | GLA palette: ${db.constructions.structuresOf("GLAInfantryWorker")}"
    )

    // The Airfield is in the order (before the last defense) because
    // it is America's ONLY Chinook source in the real data — without
    // it a from-scratch America has no supply income at all.
    val americaOrder = listOf(
        "AmericaPowerPlant", "AmericaSupplyCenter", "AmericaBarracks",
        "AmericaWarFactory", "AmericaAirfield", "AmericaPatriotBattery"
    )
    val glaOrder = listOf("GLASupplyStash", "GLABarracks", "GLAArmsDealer", "GLAStingerSite")

    val ai = SkirmishAi(sim)
    ai.registerBuilder(
        america.id, americaCC.id, template("AmericaVehicleDozer"),
        americaOrder.map { template(it) }, "AmericaSupplyCenter"
    )
    ai.registerBuilder(
        gla.id, glaCC.id, template("GLAInfantryWorker"),
        glaOrder.map { template(it) }, "GLASupplyStash"
    )

    // Slice 20: the cap was 60,000 in slice 17, calibrated to a
    // match the pathfinding defects had shortened (waves stalled on
    // failed plans and corpse points; GLA won at 36,798). With the
    // part-0 kernel fixes (goal adjustment across real footprints,
    // chase rules, hauler re-join), both AIs play full-length wars —
    // measured fronts still live at 60,000 — so the budget follows
    // the measured match lengths. The assertion is unchanged: the
    // match must still be DECIDED by elimination before the cap.
    val maxTicks = 150_000
    var ticks = 0
    var winnerId: Int? = null
    // America's power is sampled as a PEAK during the match: the
    // loser ends with no structures at all, so a final reading
    // would be 0/0 no matter how well it powered its base.
    var peakProducedA = 0
    var peakUsedA = 0
    while (ticks < maxTicks) {
        sim.step()
        ticks++
        ai.act()
        if (ticks % 100 == 0) {
            val st = sim.powerState(america.id)
            if (st.produced > peakProducedA) peakProducedA = st.produced
            if (st.used > peakUsedA) peakUsedA = st.used
        }
        if (ticks % 10_000 == 0) {
            println(
                "  .. tick=$ticks entities=${sim.entities.count { it.alive }}" +
                    " cash A=${america.cash} G=${gla.cash}" +
                    " army A=${sim.combatUnitsOf(america.id).size} G=${sim.combatUnitsOf(gla.id).size}" +
                    " structures A=${sim.structuresOf(america.id).size} G=${sim.structuresOf(gla.id).size}" +
                    " deaths=${sim.totalDeaths}"
            )
        }
        val w = ai.winner()
        if (w != null) {
            winnerId = w
            break
        }
    }

    val completed = HashMap<Int, MutableSet<String>>()
    for (ev in sim.events.filterIsInstance<SimEvent.ConstructionCompleted>()) {
        completed.getOrPut(ev.playerId) { HashSet() } += ev.templateName
    }
    fun isCombatProduct(name: String): Boolean = db.objectTemplate(name)?.let {
        it.weapon != null && it.supplySpec == null && !it.isStructure
    } == true
    val combat = sim.events.filterIsInstance<SimEvent.FactoryProduceStart>()
    val gPower = sim.powerState(gla.id)
    val result = BuildResult(
        digest = sim.digest(),
        ticksRun = ticks,
        winnerName = winnerId?.let { sim.players[it]?.name },
        completedByPlayer = completed,
        americaCombatProduced = combat.count { it.playerId == america.id && isCombatProduct(it.templateName) },
        glaCombatProduced = combat.count { it.playerId == gla.id && isCombatProduct(it.templateName) },
        americaPowerProduced = peakProducedA,
        americaPowerUsed = peakUsedA,
        glaPowerProduced = gPower.produced,
        glaPowerUsed = gPower.used,
        deaths = sim.totalDeaths.toInt()
    )
    println(
        "  build match: ticks=${result.ticksRun} winner=${result.winnerName ?: "NONE (cap)"}" +
            " deaths=${result.deaths}" +
            " combatProduced A=${result.americaCombatProduced} G=${result.glaCombatProduced}" +
            " powerPeak A=${result.americaPowerProduced}/${result.americaPowerUsed}" +
            " powerFinal G=${result.glaPowerProduced}/${result.glaPowerUsed}"
    )
    println("  completed A: ${(completed[america.id] ?: emptySet()).sorted()}")
    println("  completed G: ${(completed[gla.id] ?: emptySet()).sorted()}")
    return result
}

fun main(args: Array<String>) {
    val extractDir = File(args[0])
    val bigPath = args[1]

    println("== BUILD PROBE (slice 17): AI builds from scratch on real data ==")
    // Slice 21: optional Community Patch layer (3rd arg = patch .big).
    val patchLayer = args.getOrNull(2)?.let { p ->
        IniPatchLayer.fromArchive(BigArchive.parse(File(p).readBytes())).also {
            println("== COMMUNITY PATCH LAYER: active — ${it.totalIniEntries} INI entries, ${it.consumedIniEntries} consumed by the sim roles ==")
        }
    }
    val db = TemplateDb.load(extractDir, patchLayer)
    val arc = BigArchive.parse(File(bigPath).readBytes())
    val entry = arc.entries.firstOrNull { baseName(it.name).equals("Dust Devil.map", ignoreCase = true) }
    check(entry != null) { "Dust Devil.map not in archive" }
    val world = SimWorld(ZhMap.parse(arc.extract(entry)))
    val grid = PassabilityGrid.fromMap(world, db)
    println("  world: starts=${world.playerStarts.size} grid=${grid.width}x${grid.height} blocked=${grid.blockedCount}")

    println("== RUN 1 ==")
    val r1 = runBuildMatch(db, world, grid)
    println("== RUN 2 (determinism) ==")
    val r2 = runBuildMatch(db, world, grid)

    println("== SLICE-17 ASSERTIONS ==")
    assert("build match: winner declared before the cap", r1.winnerName != null, "ticks=${r1.ticksRun}")
    assert(
        "build match: America completed its whole build order",
        (r1.completedByPlayer[0] ?: emptySet()).containsAll(
            setOf(
                "AmericaPowerPlant", "AmericaSupplyCenter", "AmericaBarracks",
                "AmericaWarFactory", "AmericaAirfield", "AmericaPatriotBattery"
            )
        ),
        "completed=${r1.completedByPlayer[0]}"
    )
    assert(
        "build match: GLA completed its whole build order",
        (r1.completedByPlayer[1] ?: emptySet()).containsAll(
            setOf("GLASupplyStash", "GLABarracks", "GLAArmsDealer", "GLAStingerSite")
        ),
        "completed=${r1.completedByPlayer[1]}"
    )
    assert("build match: America produced combat units", r1.americaCombatProduced > 0, "n=${r1.americaCombatProduced}")
    assert("build match: GLA produced combat units", r1.glaCombatProduced > 0, "n=${r1.glaCombatProduced}")
    assert(
        "build match: America powered its base during the match (peak produced >= one plant)",
        r1.americaPowerProduced >= 5, "peakProduced=${r1.americaPowerProduced}"
    )
    assert(
        "build match: GLA power stays 0/0 (no power in its data)",
        r1.glaPowerProduced == 0 && r1.glaPowerUsed == 0,
        "G=${r1.glaPowerProduced}/${r1.glaPowerUsed}"
    )
    assert(
        "build match deterministic (digest x2)",
        r1.digest == r2.digest && r1.ticksRun == r2.ticksRun,
        "${r1.digest} vs ${r2.digest}"
    )
    println("  build-match digest: ${r1.digest}")

    if (failures > 0) {
        println("BUILD PROBE: $failures ASSERTION(S) FAILED")
        exitProcess(1)
    }
    println("BUILD PROBE: ALL ASSERTIONS PASSED")
}
