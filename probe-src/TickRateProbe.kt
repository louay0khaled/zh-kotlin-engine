package probe

import zhe.big.BigArchive
import zhe.map.ZhMap
import zhe.sim.Entity
import zhe.sim.PassabilityGrid
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.Simulation
import zhe.sim.SkirmishAi
import zhe.sim.TemplateDb
import java.io.File
import kotlin.system.exitProcess

/**
 * Stage-4 slice-10 probe: the slice-4 AI-vs-AI match (America vs GLA
 * on Tournament Tundra) at switchable logic rates.
 *
 * The match setup is a verbatim copy of SimProbe.runMatchScenario —
 * same templates, starts, cash, rally math, AI controllers and loop
 * order (step -> act -> winner check) — parameterized only by the
 * Simulation's ticksPerSecond and a max-tick cap that scales with
 * the rate (the same number of game SECONDS at any rate).
 *
 * Gates:
 *  - rate 30 reproduces the canonical digest EXACTLY (the slice-4
 *    regression gate shared with SimProbe/ReplayRender/AudioProbe);
 *  - rate 60 run twice yields two identical digests (determinism
 *    at the fine rate);
 *  - the 60-rate match still ends in an actual elimination, in a
 *    comparable number of game seconds, with comparable production /
 *    delivery / death counts (printed side by side).
 */
private const val EXPECTED_DIGEST_30 = "4c1560ffcfdb39ccc691299fec26ea413a841e050a8aaa4e78ab0c233a071303"

private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

private fun isqrt(v: Long): Long {
    var r = kotlin.math.sqrt(v.toDouble()).toLong()
    while ((r + 1) * (r + 1) <= v) r++
    while (r * r > v) r--
    return r
}

private class RateMatchResult(
    val digest: String,
    val ticksRun: Int,
    val winnerName: String?,
    val americaCombatProduced: Int,
    val glaCombatProduced: Int,
    val americaDeliveries: Int,
    val glaDeliveries: Int,
    val deaths: Int,
    val americaCash: Int,
    val glaCash: Int,
    val americaArmy: Int,
    val glaArmy: Int,
    val americaStructures: Int,
    val glaStructures: Int,
    val shots: Long
)

private fun runMatch(db: TemplateDb, world: SimWorld, grid: PassabilityGrid, ticksPerSecond: Int): RateMatchResult {
    val sim = Simulation(world, grid, db.valuePerSupplyBox, db.productions.resolve(db), ticksPerSecond)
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

    fun setupSide(
        player: zhe.sim.SimPlayer,
        hx: Long, hy: Long, ex: Long, ey: Long, sideDy: Long,
        commandCenter: String, factory: String, supply: String, hauler: String
    ): Pair<List<Int>, Entity> {
        val cc = sim.spawnStatic(template(commandCenter), hx, hy, player.id)
        val dirX = if (ex > hx) 1L else -1L
        val fac = sim.spawnStatic(template(factory), hx + dirX * 90_000, hy, player.id)
        val sup = sim.spawnStatic(template(supply), hx, hy + sideDy, player.id)
        sim.spawnSupplyTruck(template(hauler), player, sup)
        val dx = ex - fac.xMilli
        val dy = ey - fac.yMilli
        val len = isqrt(dx * dx + dy * dy).coerceAtLeast(1)
        val standoff = (fac.template.geometryMajorRadiusMilli ?: 10_000L) + 80_000
        sim.setFactoryRallyPoint(fac, fac.xMilli + dx * standoff / len, fac.yMilli + dy * standoff / len)
        return listOf(cc.id, fac.id, sup.id) to sup
    }

    val (americaFactories, americaSupply) = setupSide(
        america, ax, ay, bx, by, 90_000,
        "AmericaCommandCenter", "AmericaWarFactory", "AmericaSupplyCenter", "AmericaVehicleChinook"
    )
    val (glaFactories, glaSupply) = setupSide(
        gla, bx, by, ax, ay, -90_000,
        "GLACommandCenter", "GLAArmsDealer", "GLASupplyStash", "GLAInfantryWorker"
    )

    val ai = SkirmishAi(sim)
    ai.register(america.id, americaFactories, americaSupply.id)
    ai.register(gla.id, glaFactories, glaSupply.id)

    val maxTicks = 60_000 * ticksPerSecond / 30
    var ticks = 0
    var winnerId: Int? = null
    while (ticks < maxTicks) {
        sim.step()
        ticks++
        ai.act()
        val w = ai.winner()
        if (w != null) {
            winnerId = w
            break
        }
    }

    fun isCombatProduct(name: String): Boolean = db.objectTemplate(name)?.let {
        it.weapon != null && it.supplySpec == null && !it.isStructure
    } == true
    fun combatProduced(factoryIds: List<Int>): Int = sim.events
        .filterIsInstance<SimEvent.FactoryProduceStart>()
        .count { it.factoryId in factoryIds && isCombatProduct(it.templateName) }
    fun deliveries(playerId: Int): Int = sim.events
        .filterIsInstance<SimEvent.SupplyDelivered>()
        .count { it.playerId == playerId }

    return RateMatchResult(
        digest = sim.digest(),
        ticksRun = ticks,
        winnerName = winnerId?.let { sim.players[it]?.name },
        americaCombatProduced = combatProduced(americaFactories),
        glaCombatProduced = combatProduced(glaFactories),
        americaDeliveries = deliveries(america.id),
        glaDeliveries = deliveries(gla.id),
        deaths = sim.totalDeaths.toInt(),
        americaCash = america.cash,
        glaCash = gla.cash,
        americaArmy = sim.combatUnitsOf(america.id).size,
        glaArmy = sim.combatUnitsOf(gla.id).size,
        americaStructures = sim.structuresOf(america.id).size,
        glaStructures = sim.structuresOf(gla.id).size,
        shots = sim.totalShotsFired
    )
}

private fun fmt(label: String, r: RateMatchResult, tps: Int): String {
    val secs = r.ticksRun.toDouble() / tps
    return "  $label: ticks=${r.ticksRun} (${"%.1f".format(secs)} s) winner=${r.winnerName ?: "NONE (cap)"}" +
        " produced A=${r.americaCombatProduced} G=${r.glaCombatProduced}" +
        " deliveries A=${r.americaDeliveries} G=${r.glaDeliveries}" +
        " deaths=${r.deaths} shots=${r.shots}" +
        " cash A=${r.americaCash} G=${r.glaCash}" +
        " army A=${r.americaArmy} G=${r.glaArmy}" +
        " structures A=${r.americaStructures} G=${r.glaStructures}"
}

fun main(args: Array<String>) {
    val extractDir = File(args[0])
    val bigPath = args[1]
    var failures = 0
    fun gate(name: String, ok: Boolean, detail: String) {
        println("  ${if (ok) "PASS" else "FAIL"} $name — $detail")
        if (!ok) failures++
    }

    println("== TICK RATE PROBE (slice 10): loading real data ==")
    val db = TemplateDb.load(extractDir)
    val arc = BigArchive.parse(File(bigPath).readBytes())
    val entry = arc.entries.firstOrNull { baseName(it.name).equals("Tournament Tundra.map", ignoreCase = true) }
    check(entry != null) { "Tournament Tundra.map not in archive" }
    val map = ZhMap.parse(arc.extract(entry))
    val world = SimWorld(map)
    val grid = PassabilityGrid.fromMap(world, db)

    println("== RATE 30 (regression gate) ==")
    val r30 = runMatch(db, world, grid, 30)
    println(fmt("30 tps", r30, 30))
    println("  digest: ${r30.digest}")
    gate("rate30.digestUnchanged", r30.digest == EXPECTED_DIGEST_30, "expected $EXPECTED_DIGEST_30")
    gate("rate30.elimination", r30.winnerName != null, "winner=${r30.winnerName} ticks=${r30.ticksRun}")

    println("== RATE 60 (run A) ==")
    val r60a = runMatch(db, world, grid, 60)
    println(fmt("60 tps A", r60a, 60))
    println("  digest: ${r60a.digest}")

    println("== RATE 60 (run B, determinism) ==")
    val r60b = runMatch(db, world, grid, 60)
    println(fmt("60 tps B", r60b, 60))
    println("  digest: ${r60b.digest}")

    gate("rate60.deterministic", r60a.digest == r60b.digest && r60a.ticksRun == r60b.ticksRun,
        "${r60a.digest} vs ${r60b.digest}")
    gate("rate60.elimination", r60a.winnerName != null, "winner=${r60a.winnerName} ticks=${r60a.ticksRun}")
    val secRatio = (r60a.ticksRun / 60.0) / (r30.ticksRun / 30.0)
    // Measured 1.05x once the separation pass's cadence is normalized
    // to the base rate (it was 0.61x when separation ran every fine
    // tick); the band is kept wide enough for scenario variance but
    // far from the "half / double" failure shapes.
    gate("rate60.comparableSeconds", secRatio in 0.75..1.33,
        "60-rate match length ${"%.2f".format(secRatio)}x the 30-rate seconds")

    if (failures > 0) {
        println("TICK RATE PROBE: $failures GATE(S) FAILED")
        exitProcess(1)
    }
    println("TICK RATE PROBE: ALL GATES PASSED")
}
