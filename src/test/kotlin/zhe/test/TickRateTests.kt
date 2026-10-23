package zhe.test

import zhe.ini.IniParser
import zhe.sim.ArmorStats
import zhe.sim.ObjectTemplate
import zhe.sim.Order
import zhe.sim.SimEvent
import zhe.sim.Simulation
import zhe.sim.SkirmishAi
import zhe.sim.TICKS_PER_SECOND
import zhe.sim.TemplateDb
import zhe.sim.WeaponStats
import zhe.sim.rescaleTicks

/**
 * Slice 10 — switchable simulation tick rate (30/60).
 *
 * The kernel's rate contract: template durations live in BASE ticks
 * (30/s, the retail rate) and are converted by
 * [zhe.sim.rescaleTicks] where consumed; per-second speeds integrate
 * against the sim's own rate. These tests pin the contract:
 *  - the conversion rule itself (identity at 30, exact doubling at 60);
 *  - identical WALL-CLOCK behaviour at both rates for movement,
 *    weapon cadence, production, projectile flight and the supply
 *    loop, with the expected tick numbers derived by hand in each
 *    test's comment (positions/times are exact-average thanks to the
 *    remainder accumulators, so the numbers are sharp, not fuzzy);
 *  - full-battle determinism at 60 plus outcome comparability with
 *    the same battle at 30 over the same number of seconds;
 *  - the AI decision cadence staying at 0.5 s of game time.
 * The 30-rate regression gate for real data (the Tundra match digest)
 * lives in the probes (SimProbe / ReplayRender / AudioProbe assert it
 * in build.sh) and in probe-src/TickRateProbe.kt for the 60 side.
 */

private fun rateWeapon(
    name: String = "W",
    damageMilli: Long = 10_000,
    delayTicks: Int = 30,
    speedMilliPerSec: Long = 999_999_000,
    rangeMilli: Long = 150_000
) = WeaponStats(name, damageMilli, 0L, rangeMilli, 0L, "ARMOR_PIERCING", delayTicks, speedMilliPerSec, 0, 0)

private fun rateTank(
    name: String,
    hpMilli: Long,
    weapon: WeaponStats?,
    speedMilliPerSec: Long = 30_000,
    cost: Int = 0,
    buildTimeTicks: Int = 0
) = ObjectTemplate(
    name = name, side = "Test", buildCost = cost, buildTimeTicks = buildTimeTicks,
    maxHealthMilli = hpMilli, kindOf = setOf("VEHICLE"),
    weaponName = weapon?.name, weapon = weapon,
    armorName = "none", armor = ArmorStats.NONE,
    locomotorName = "Loco", speedMilliPerSec = speedMilliPerSec,
    visionRangeMilli = 150_000, geometryMajorRadiusMilli = 15_000
)

private fun rateStructure(name: String, hpMilli: Long, visionMilli: Long) = ObjectTemplate(
    name = name, side = "Test", buildCost = 0, buildTimeTicks = 0,
    maxHealthMilli = hpMilli, kindOf = setOf("STRUCTURE"),
    weaponName = null, weapon = null,
    armorName = "none", armor = ArmorStats.NONE,
    locomotorName = null, speedMilliPerSec = 0,
    visionRangeMilli = visionMilli, geometryMajorRadiusMilli = 20_000
)

fun testTickRate() {
    testRescaleRule()
    testRateMovementParity()
    testRateCooldownParity()
    testRateProductionParity()
    testRateProjectileFlight()
    testRateSupplyParity()
    testRateBattleDeterminism()
    testRateAiCadence()
}

private fun testRescaleRule() {
    // Identity at the base rate for every probed duration.
    for (b in listOf(0, 1, 2, 7, 10, 12, 15, 30, 60, 300, 6715)) {
        Check.eq("rate.rescale.id30.$b", b, rescaleTicks(b, TICKS_PER_SECOND))
    }
    // Exact doubling at 60.
    for ((b, want) in listOf(0 to 0, 1 to 2, 7 to 14, 10 to 20, 12 to 24, 15 to 30, 30 to 60, 300 to 600)) {
        Check.eq("rate.rescale.x60.$b", want, rescaleTicks(b, 60))
    }
    // The Simulation facade: default rate is the retail rate; the
    // parameter is exposed and drives durationTicks.
    Check.eq("rate.sim.defaultRate", TICKS_PER_SECOND, Simulation().ticksPerSecond)
    Check.eq("rate.sim.rate60", 60, Simulation(ticksPerSecond = 60).ticksPerSecond)
    Check.eq("rate.sim.dur30", 15, Simulation().durationTicks(15))
    Check.eq("rate.sim.dur60", 30, Simulation(ticksPerSecond = 60).durationTicks(15))
    // A non-positive rate is rejected at construction.
    var rejected = false
    try {
        Simulation(ticksPerSecond = 0)
    } catch (e: IllegalArgumentException) {
        rejected = true
    }
    Check.isTrue("rate.sim.rateRejected", rejected)
}

private fun testRateMovementParity() {
    // 30 units/sec over 100 units = 3 1/3 s at any rate. The remainder
    // accumulator makes the average speed exact: halfway (50 units)
    // at 50 ticks @30 and at 100 ticks @60; arrival at 100 / 200.
    fun mover(tps: Int): Pair<Simulation, zhe.sim.Entity> {
        val sim = Simulation(ticksPerSecond = tps)
        val p = sim.addPlayer("P1", "Test", 0, 0, 0)
        val unit = sim.spawn(
            rateTank("Mover", 100_000, null, speedMilliPerSec = 30_000), p.id, 0, 0
        )
        unit.order = Order.MoveTo(100_000, 0)
        return sim to unit
    }
    val (sim30, u30) = mover(30)
    sim30.run(50)
    Check.eq("rate.move.half30", 50_000L, u30.xMilli)
    sim30.run(50)
    Check.eq("rate.move.arrived30", 100_000L, u30.xMilli)

    val (sim60, u60) = mover(60)
    sim60.run(100)
    Check.eq("rate.move.half60", 50_000L, u60.xMilli)
    sim60.run(100)
    Check.eq("rate.move.arrived60", 100_000L, u60.xMilli)
    Check.isTrue("rate.move.idle60", u60.order == Order.Idle)
}

private fun testRateCooldownParity() {
    // DelayBetweenShots of 30 base ticks = 1 s: shots at ticks
    // 1, 31, 61 @30 (the pre-existing cadence) and 1, 61, 121 @60 —
    // the same three shots in the same 2+ seconds of game time.
    fun duel(tps: Int, ticks: Int): List<Int> {
        val sim = Simulation(ticksPerSecond = tps)
        val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
        val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
        sim.spawn(rateTank("Shooter", 100_000, rateWeapon(damageMilli = 100, delayTicks = 30)), p1.id, 0, 0)
        sim.spawn(rateTank("Target", 10_000_000, null), p2.id, 100_000, 0)
        sim.run(ticks)
        return sim.events.filterIsInstance<SimEvent.Fire>().map { it.tick }
    }
    Check.eq("rate.cd.ticks30", listOf(1, 31, 61), duel(30, 61))
    Check.eq("rate.cd.ticks60", listOf(1, 61, 121), duel(60, 121))
}

private fun testRateProductionParity() {
    // BuildTime of 300 base ticks = 10 s: the unit leaves the player
    // queue at tick 300 @30 and at tick 600 @60.
    fun produce(tps: Int): Pair<Simulation, zhe.sim.SimPlayer> {
        val sim = Simulation(ticksPerSecond = tps)
        val p = sim.addPlayer("P1", "Test", 1000, 500_000, 500_000)
        val tank = rateTank("Tank", 100_000, null, cost = 900, buildTimeTicks = 300)
        Check.isTrue("rate.prod.accepted$tps", sim.orderProduction(p, tank))
        return sim to p
    }
    val (sim30, p30) = produce(30)
    sim30.run(299)
    Check.eq("rate.prod.notYet30", 0, sim30.aliveCombatantsOf(p30.id).size)
    sim30.step()
    Check.eq("rate.prod.spawned30", 1, sim30.aliveCombatantsOf(p30.id).size)

    val (sim60, p60) = produce(60)
    sim60.run(599)
    Check.eq("rate.prod.notYet60", 0, sim60.aliveCombatantsOf(p60.id).size)
    sim60.step()
    Check.eq("rate.prod.spawned60", 1, sim60.aliveCombatantsOf(p60.id).size)
    Check.eq("rate.prod.cash60", 100, p60.cash)
}

private fun testRateProjectileFlight() {
    // 200 units at 400 units/sec = exactly 0.5 s of flight. Step
    // accumulation: @30 the per-tick steps cycle 13333/13333/13334
    // milli (40 units per 3 ticks) and the arrival rule (remaining
    // distance <= this tick's step) first holds on tick 15; @60 the
    // steps cycle 6666/6667/6667 (20 units per 3 ticks) and it first
    // holds on tick 30. Same 0.5 s, exactly.
    fun flight(tps: Int, ticks: Int): List<Int> {
        val sim = Simulation(ticksPerSecond = tps)
        val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
        val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
        sim.spawn(
            rateTank(
                "Shooter", 100_000,
                rateWeapon(damageMilli = 100, delayTicks = 30, speedMilliPerSec = 400_000, rangeMilli = 300_000)
            ),
            p1.id, 0, 0
        )
        sim.spawn(rateTank("Target", 10_000_000, null), p2.id, 200_000, 0)
        sim.run(ticks)
        return sim.events.filterIsInstance<SimEvent.Damage>().map { it.tick }
    }
    Check.eq("rate.flight.damageTick30", listOf(15), flight(30, 30))
    Check.eq("rate.flight.damageTick60", listOf(30), flight(60, 60))
}

/** The supply fixture, mirroring SimTests' supplyTestDb values (75/box, 4 boxes, 400/1000 ms dwells, 60 u/s truck). */
private fun rateSupplyDb(): TemplateDb {
    val objects = IniParser.parse(
        """
        Object SupplyCenter
          Side = Test
          BuildCost = 800
          BuildTime = 30.0
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 2000.0
          End
        End
        Object SupplyDock
          Side = Civilian
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 1.0
          End
        End
        Object SupplyTruck
          Side = Test
          BuildCost = 0
          BuildTime = 1.0
          KindOf = VEHICLE SELECTABLE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 300.0
          End
          Behavior = SupplyTruckAIUpdate ModuleTag_03
            MaxBoxes = 4
            SupplyCenterActionDelay = 400
            SupplyWarehouseActionDelay = 1000
          End
          Locomotor = SET_NORMAL TestTruckLoco
        End
        """.trimIndent()
    )
    val locos = IniParser.parse(
        """
        Locomotor TestTruckLoco
          Speed = 60.0
        End
        """.trimIndent()
    )
    val gameData = IniParser.parse(
        """
        GameData
          DefaultStartingCash = 10000
          ValuePerSupplyBox = 75
        End
        """.trimIndent()
    )
    return TemplateDb.fromDocuments(listOf(objects), null, null, locos, gameData)
}

private fun testRateSupplyParity() {
    // Round trip: 300 units out (5 s), load 4 boxes x 1 s (4 s),
    // 300 units back (5 s), unload dwell 0.4 s = 14.4 s of activity.
    // Tick-exact derivation @30: the first tick only issues the move
    // order; each 150-tick leg then starts the next tick, so arrival
    // phases land on ticks 151 (dock) and 421 (center); the dwells
    // (120 and 12 ticks) deliver on tick 433 — the same 433 the
    // slice-3 supply test has always printed. @60 every leg and dwell
    // doubles except the single order-issuing tick, so delivery lands
    // on 2*433 - 1 = 865. Cash and boxes are rate-independent.
    fun trip(tps: Int): Pair<Int, SimEvent.SupplyDelivered> {
        val db = rateSupplyDb()
        val sim = Simulation(valuePerSupplyBox = db.valuePerSupplyBox, ticksPerSecond = tps)
        val p1 = sim.addPlayer("P1", "Test", 1000, 0, 0)
        val center = sim.spawnStatic(db.objectTemplate("SupplyCenter")!!, 0, 0, p1.id)
        sim.spawnStatic(db.objectTemplate("SupplyDock")!!, 300_000, 0)
        sim.spawnSupplyTruck(db.objectTemplate("SupplyTruck")!!, p1, center)
        var guard = 0
        while (sim.events.none { it is SimEvent.SupplyDelivered } && guard < 40_000) {
            sim.step()
            guard++
        }
        val delivered = sim.events.filterIsInstance<SimEvent.SupplyDelivered>().single()
        return delivered.tick to delivered
    }
    val (tick30, d30) = trip(30)
    Check.eq("rate.supply.tick30", 433, tick30)
    Check.eq("rate.supply.boxes30", 4, d30.boxes)
    Check.eq("rate.supply.cash30", 300, d30.cash)
    val (tick60, d60) = trip(60)
    Check.eq("rate.supply.tick60", 865, tick60)
    Check.eq("rate.supply.boxes60", 4, d60.boxes)
    Check.eq("rate.supply.cash60", 300, d60.cash)
}

private fun testRateBattleDeterminism() {
    // The slice-1 determinism duel (attack-move head-on) at both
    // rates over the same 20 s of game time: at 60 the digest must
    // be self-identical across runs, and the battle must play out
    // comparably — first blood at ~2x the tick, similar shot volume.
    fun battle(tps: Int, ticks: Int): Simulation {
        val sim = Simulation(ticksPerSecond = tps)
        val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
        val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
        val w = rateWeapon(damageMilli = 6_000, delayTicks = 20, speedMilliPerSec = 400_000)
        val a = sim.spawn(rateTank("A", 50_000, w), p1.id, 0, 0)
        val b = sim.spawn(rateTank("B", 50_000, w), p2.id, 200_000, 0)
        a.order = Order.AttackMoveTo(200_000, 0)
        b.order = Order.AttackMoveTo(0, 0)
        sim.run(ticks)
        return sim
    }
    val s30 = battle(30, 600)
    val s60a = battle(60, 1200)
    val s60b = battle(60, 1200)
    Check.eq("rate.battle.digest60Stable", s60a.digest(), s60b.digest())
    Check.isTrue("rate.battle.shots30", s30.totalShotsFired > 0)
    Check.isTrue("rate.battle.shots60", s60a.totalShotsFired > 0)
    // Shot volume over the same seconds stays within a quarter
    // either way (cadence per second is identical; only engagement
    // micro-timing differs with step granularity).
    val ratio = s60a.totalShotsFired.toDouble() / s30.totalShotsFired.toDouble()
    Check.isTrue("rate.battle.shotVolume (ratio=$ratio)", ratio in 0.75..1.25)
    val death30 = s30.events.filterIsInstance<SimEvent.Death>().firstOrNull()?.tick
    val death60 = s60a.events.filterIsInstance<SimEvent.Death>().firstOrNull()?.tick
    Check.isTrue("rate.battle.deathsBoth", death30 != null && death60 != null)
    if (death30 != null && death60 != null) {
        val tickRatio = death60.toDouble() / death30.toDouble()
        Check.isTrue("rate.battle.deathTickRatio (ratio=$tickRatio)", tickRatio in 1.5..2.5)
    }
    println(
        "    rate battle: shots 30tps=${s30.totalShotsFired} 60tps=${s60a.totalShotsFired}" +
            " firstDeath 30tps=$death30 60tps=$death60 deaths 30tps=${s30.totalDeaths} 60tps=${s60a.totalDeaths}"
    )
}

private fun testRateAiCadence() {
    // Default SkirmishAi cadence is 0.5 s of game time at any rate:
    // the defense reaction (idle defender ordered onto a threat
    // inside a structure's vision) lands on act() at tick 15 @30 and
    // not before tick 30 @60. Explicit-interval callers are untouched
    // (the slice-4 tests pass decisionIntervalTicks = 1 at rate 30).
    fun scenario(tps: Int): Triple<Simulation, zhe.sim.Entity, SkirmishAi> {
        val sim = Simulation(ticksPerSecond = tps)
        val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
        val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
        sim.spawnStatic(rateStructure("Base", 10_000_000, 150_000), 0, 0, p1.id)
        val defender = sim.spawn(rateTank("Defender", 10_000_000, rateWeapon(damageMilli = 100)), p1.id, 0, 50_000)
        sim.spawn(rateTank("Threat", 10_000_000, rateWeapon(damageMilli = 100)), p2.id, 100_000, 0)
        val ai = SkirmishAi(sim)
        ai.register(p1.id, emptyList(), -1)
        return Triple(sim, defender, ai)
    }
    val (sim30, def30, ai30) = scenario(30)
    repeat(14) { sim30.step(); ai30.act() }
    Check.isTrue("rate.ai.noDecisionBefore15", def30.order == Order.Idle)
    sim30.step(); ai30.act() // tick 15: first decision
    Check.isTrue("rate.ai.decisionAt15", def30.order is Order.AttackMoveTo)

    val (sim60, def60, ai60) = scenario(60)
    repeat(29) { sim60.step(); ai60.act() }
    Check.isTrue("rate.ai.noDecisionBefore30", def60.order == Order.Idle)
    sim60.step(); ai60.act() // tick 30: first decision at 0.5 s
    Check.isTrue("rate.ai.decisionAt30", def60.order is Order.AttackMoveTo)
}
