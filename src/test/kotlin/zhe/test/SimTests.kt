package zhe.test

import zhe.ini.IniParser
import zhe.map.ZhMap
import zhe.sim.ArmorStats
import zhe.sim.ObjectTemplate
import zhe.sim.Order
import zhe.sim.PassabilityGrid
import zhe.sim.Pathfinder
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.Simulation
import zhe.sim.SkirmishAi
import zhe.sim.TemplateDb
import zhe.sim.WeaponStats
import zhe.sim.msecToTicks
import zhe.sim.parseMilli
import zhe.sim.parsePercentTenThousandths

/**
 * Stage-3 slice-1 tests: template resolution through the real INI chains
 * (on synthetic documents), and kernel behavior — damage/armor math,
 * cooldown timing, production cash/time, death, movement, determinism —
 * on synthetic templates. All expected values are derived by hand from the
 * fixture numbers below.
 */
fun testSim() {
    // ---- fixed-point parsing & retail duration conversion ----
    Check.eq("sim.parseMilli.int", 480_000L, parseMilli("480"))
    Check.eq("sim.parseMilli.frac", 12_500L, parseMilli("12.5"))
    Check.eq("sim.parseMilli.neg", -15_000L, parseMilli("-15"))
    Check.eq("sim.parseMilli.big", 999_999_000L, parseMilli("999999.0"))
    Check.eq("sim.percent.25", 2500, parsePercentTenThousandths("25%"))
    Check.eq("sim.percent.100", 10_000, parsePercentTenThousandths("100%"))
    Check.eq("sim.ticks.2000ms", 60, msecToTicks(2000))
    Check.eq("sim.ticks.1000ms", 30, msecToTicks(1000))
    Check.eq("sim.ticks.40ms.ceil", 2, msecToTicks(40)) // retail x0.03 ceiling: 1.2 -> 2

    testSimTemplateResolution()
    testSimDamageMath()
    testSimCooldown()
    testSimProduction()
    testSimDeath()
    testSimMovement()
    testSimDeterminism()
    testPathfinder()
    testPassabilityFromMapFixture()
    testSplash()
    testSimPathFailed()
    testKernelFixesSlice20()
    testSimDynamicRepath()
    testSimMazeWalk()
    testSimArmedStatic()
    testSimStaticDeathUnblocks()
    testSimProjectileIntercept()
    testSimSupplyTrip()
    testSimSupplyTruckKilled()
    testProductionGraphResolution()
    testFactoryProduction()
    testFactoryProductionGridSpawn()
    testAiProductionGate()
    testAiEconomyReplacement()
    testAiWaveAndDefense()
    testAiElimination()
    testSimGuard()
}

/**
 * Slice 28: the guard stance at kernel level, hermetically (a
 * session world always has bases inside a guard's VisionRange
 * radius, so chase-and-engage is proven here where the only enemy
 * is the intruder). Weapon range 100 < vision 150: an intruder at
 * 140 from the anchor is seen and inside the guarded area but out
 * of weapon range — the guarder must close ~40 units, then fire,
 * and keep the stance. An enemy beyond the guard radius is not
 * engaged at all.
 */
private fun testSimGuard() {
    val sim = Simulation()
    val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
    val gun = simWeapon(damageMilli = 10_000, delayTicks = 30, rangeMilli = 100_000)
    val guarder = sim.spawn(simTank("Guarder", 400_000, gun, ArmorStats.NONE), p1.id, 0, 0)
    val foe = sim.spawn(simTank("Foe", 400_000, null, ArmorStats.NONE), p2.id, 140_000, 0)
    guarder.order = Order.GuardTo(0, 0)
    sim.run(200)
    Check.isTrue("sim.guard.chased", guarder.xMilli > 20_000)
    Check.isTrue("sim.guard.enemyHurt", foe.healthMilli < 400_000)
    Check.isTrue("sim.guard.stanceKept", guarder.order is Order.GuardTo)

    // Beyond the guard radius (= vision, 150): never engaged.
    val sim2 = Simulation()
    val q1 = sim2.addPlayer("P1", "Test", 0, 0, 0)
    val q2 = sim2.addPlayer("P2", "Test", 0, 0, 0)
    val g2 = sim2.spawn(simTank("Guarder", 400_000, gun, ArmorStats.NONE), q1.id, 0, 0)
    val far = sim2.spawn(simTank("Far", 400_000, null, ArmorStats.NONE), q2.id, 200_000, 0)
    g2.order = Order.GuardTo(0, 0)
    sim2.run(100)
    Check.eq("sim.guard.farHeldX", 0L, g2.xMilli)
    Check.eq("sim.guard.farUnhurt", 400_000L, far.healthMilli)

    // No pursuit: holds its post exactly even with a foe inside
    // the guarded area but out of weapon range.
    val sim3 = Simulation()
    val r1p = sim3.addPlayer("P1", "Test", 0, 0, 0)
    val r2p = sim3.addPlayer("P2", "Test", 0, 0, 0)
    val g3 = sim3.spawn(simTank("Guarder", 400_000, gun, ArmorStats.NONE), r1p.id, 0, 0)
    sim3.spawn(simTank("Foe", 400_000, null, ArmorStats.NONE), r2p.id, 140_000, 0)
    g3.order = Order.GuardTo(0, 0, pursue = false)
    sim3.run(100)
    Check.eq("sim.guard.noPursuitHeldX", 0L, g3.xMilli)
    Check.eq("sim.guard.noPursuitHeldY", 0L, g3.yMilli)
}

private fun simStructure(
    name: String,
    hpMilli: Long,
    weapon: WeaponStats?,
    armor: ArmorStats,
    radiusMilli: Long = 25_000
) = ObjectTemplate(
    name = name, side = "Test", buildCost = 0, buildTimeTicks = 0,
    maxHealthMilli = hpMilli, kindOf = setOf("STRUCTURE"),
    weaponName = weapon?.name, weapon = weapon,
    armorName = armor.name, armor = armor,
    locomotorName = null, speedMilliPerSec = 0,
    visionRangeMilli = 200_000, geometryMajorRadiusMilli = radiusMilli
)

private fun testSimArmedStatic() {
    // An armed static (PRIMARY weapon in its template) acquires targets in
    // range and fires with the normal cooldown/damage/armor path; statics
    // are targetable and die at 0 health.
    val sim = Simulation()
    val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
    val battery = sim.spawnStatic(
        simStructure("Battery", 200_000, simWeapon(damageMilli = 60_000, rangeMilli = 200_000), ArmorStats.NONE),
        0, 0, p1.id
    )
    val tank = sim.spawn(
        simTank("Tank", 100_000, simWeapon(damageMilli = 250_000, rangeMilli = 200_000), ArmorStats.NONE),
        p2.id, 100_000, 0
    )
    sim.step() // both fire; both projectiles land the same tick
    val fires = sim.events.filterIsInstance<SimEvent.Fire>()
    Check.eq("sim.static.fires", 2, fires.size)
    Check.isTrue(
        "sim.static.staticFired",
        fires.any { it.shooterId == battery.id && it.targetId == tank.id }
    )
    Check.isTrue(
        "sim.static.mobileTargetedStatic",
        fires.any { it.shooterId == tank.id && it.targetId == battery.id }
    )
    Check.eq("sim.static.batteryDead", false, battery.alive)
    val death = sim.events.filterIsInstance<SimEvent.Death>().single()
    Check.eq("sim.static.deathId", battery.id, death.entityId)
    Check.eq("sim.static.tankHp", 40_000L, tank.healthMilli)
}

private fun testSimStaticDeathUnblocks() {
    // A 5x5 synthetic grid with a STRUCTURE wall at x=2; the middle wall
    // cell also carries REASON_SLOPE. Killing the static clears exactly
    // the STRUCTURE bits.
    val grid = PassabilityGrid.of(
        5, 5, mapOf(
            (2 to 1) to PassabilityGrid.REASON_STRUCTURE,
            (2 to 2) to (PassabilityGrid.REASON_STRUCTURE or PassabilityGrid.REASON_SLOPE),
            (2 to 3) to PassabilityGrid.REASON_STRUCTURE
        )
    )
    val sim = Simulation(null, grid)
    val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
    val (cx, cy) = grid.centerOf(2, 2)
    val wall = sim.spawnStatic(simStructure("Wall", 50_000, null, ArmorStats.NONE, 25_000), cx, cy, p1.id)
    sim.spawn(
        simTank("Gunner", 100_000, simWeapon(damageMilli = 60_000, rangeMilli = 200_000), ArmorStats.NONE),
        p2.id, cx - 100_000, cy
    )
    sim.step()
    Check.eq("sim.unblock.wallDead", false, wall.alive)
    // The sim owns its passability copy (defensive copy at construction),
    // so the assertions read the sim's grid, not the caller's original.
    val simGrid = sim.passability ?: error("sim grid missing")
    Check.eq("sim.unblock.cell21", 0, simGrid.reasonAt(2, 1))
    Check.eq("sim.unblock.cell23", 0, simGrid.reasonAt(2, 3))
    Check.eq("sim.unblock.cell22slopeKept", PassabilityGrid.REASON_SLOPE, simGrid.reasonAt(2, 2))
    Check.isTrue("sim.unblock.cell22stillBlocked", !simGrid.isPassable(2, 2))
    Check.isTrue("sim.unblock.cell21open", simGrid.isPassable(2, 1))
}

private fun testSimProjectileIntercept() {
    // Shooter (P1) fires at a target (P2) 200 units away; an ALLY of the
    // shooter stands on the segment midpoint. The interception rule hits
    // the first third party along the segment — either side — so the
    // ally takes the impact and the target is untouched.
    val sim = Simulation()
    val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
    val gun = simWeapon(damageMilli = 50_000, rangeMilli = 250_000, speedMilliPerSec = 300_000)
    sim.spawn(simTank("Shooter", 100_000, gun, ArmorStats.NONE), p1.id, 0, 0)
    val target = sim.spawn(simTank("Target", 100_000, null, ArmorStats.NONE), p2.id, 200_000, 0)
    val blocker = sim.spawn(simTank("Blocker", 100_000, null, ArmorStats.NONE), p1.id, 100_000, 0)
    repeat(25) { sim.step() } // one shot (cooldown 30); it intercepts ~tick 10
    val intercepts = sim.events.filterIsInstance<SimEvent.Intercept>()
    Check.eq("sim.intercept.one", 1, intercepts.size)
    Check.eq("sim.intercept.victim", blocker.id, intercepts.single().victimId)
    Check.eq("sim.intercept.intended", target.id, intercepts.single().intendedTargetId)
    Check.eq("sim.intercept.blockerHp", 50_000L, blocker.healthMilli)
    Check.eq("sim.intercept.targetUntouched", 100_000L, target.healthMilli)

    // Control: no third party on the segment — the intended target is hit.
    val sim2 = Simulation()
    val q1 = sim2.addPlayer("P1", "Test", 0, 0, 0)
    val q2 = sim2.addPlayer("P2", "Test", 0, 0, 0)
    sim2.spawn(simTank("Shooter", 100_000, gun, ArmorStats.NONE), q1.id, 0, 0)
    val target2 = sim2.spawn(simTank("Target", 100_000, null, ArmorStats.NONE), q2.id, 200_000, 0)
    repeat(25) { sim2.step() }
    Check.eq("sim.intercept.controlNoEvent", 0, sim2.events.filterIsInstance<SimEvent.Intercept>().size)
    Check.eq("sim.intercept.controlHit", 50_000L, target2.healthMilli)
}

/** Synthetic TemplateDb with a supply chain: center + dock + truck, GameData ValuePerSupplyBox = 75. */
private fun supplyTestDb(): TemplateDb {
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

private fun testSimSupplyTrip() {
    val db = supplyTestDb()
    Check.eq("sim.supply.valuePerBox", 75, db.valuePerSupplyBox)
    val truckT = db.objectTemplate("SupplyTruck")!!
    Check.eq("sim.supply.maxBoxes", 4, truckT.supplySpec!!.maxBoxes)
    Check.eq("sim.supply.centerDelay", 12, truckT.supplySpec.centerDelayTicks) // 400 ms
    Check.eq("sim.supply.whDelay", 30, truckT.supplySpec.warehouseDelayTicksPerBox) // 1000 ms
    val centerT = db.objectTemplate("SupplyCenter")!!
    val dockT = db.objectTemplate("SupplyDock")!!
    val sim = Simulation(valuePerSupplyBox = db.valuePerSupplyBox)
    val p1 = sim.addPlayer("P1", "Test", 1000, 0, 0)
    val center = sim.spawnStatic(centerT, 0, 0, p1.id)
    sim.spawnStatic(dockT, 300_000, 0) // neutral dock, 300 units east
    val truck = sim.spawnSupplyTruck(truckT, p1, center)
    var ticks = 0
    while (sim.events.none { it is SimEvent.SupplyDelivered } && ticks < 20000) {
        sim.step()
        ticks++
    }
    val delivered = sim.events.filterIsInstance<SimEvent.SupplyDelivered>()
    Check.eq("sim.supply.deliveredOnce", 1, delivered.size)
    Check.eq("sim.supply.boxes", 4, delivered.single().boxes)
    Check.eq("sim.supply.cashEvent", 300, delivered.single().cash) // 4 boxes x 75
    Check.eq("sim.supply.cashExact", 1300, p1.cash)
    Check.isTrue("sim.supply.truckAlive", truck.alive)
    println("    supply round trip: $ticks ticks")
}

private fun testSimSupplyTruckKilled() {
    // The truck is killed before it can deliver: no SUPPLY_DELIVERED, no
    // cash movement, and its (unlabeled-in-data) cargo is lost with it.
    val db = supplyTestDb()
    val truckT = db.objectTemplate("SupplyTruck")!!
    val centerT = db.objectTemplate("SupplyCenter")!!
    val dockT = db.objectTemplate("SupplyDock")!!
    val sim = Simulation(valuePerSupplyBox = db.valuePerSupplyBox)
    val p1 = sim.addPlayer("P1", "Test", 1000, 0, 0)
    val p2 = sim.addPlayer("P2", "Test", 1000, 10_000_000, 0)
    val center = sim.spawnStatic(centerT, 0, 0, p1.id)
    sim.spawnStatic(dockT, 300_000, 0)
    val truck = sim.spawnSupplyTruck(truckT, p1, center)
    sim.spawn(
        simTank("Killer", 1_000_000, simWeapon(damageMilli = 500_000, rangeMilli = 200_000), ArmorStats.NONE),
        p2.id, 50_000, 0
    )
    repeat(300) { sim.step() }
    Check.eq("sim.supplyKill.truckDead", false, truck.alive)
    Check.eq(
        "sim.supplyKill.noDelivery",
        0,
        sim.events.filterIsInstance<SimEvent.SupplyDelivered>().size
    )
    Check.eq("sim.supplyKill.cashUnchanged", 1000, p1.cash)
}

private fun testSimTemplateResolution() {
    val objects = IniParser.parse(
        """
        Object TestTank
          Side = Test
          BuildCost = 900
          BuildTime = 10.0
          VisionRange = 150
          KindOf = VEHICLE SELECTABLE CAN_ATTACK
          GeometryMajorRadius = 15.0
          WeaponSet
            Conditions = None
            Weapon = PRIMARY TestGun
          End
          ArmorSet
            Conditions = None
            Armor = TestArmor
            DamageFX = TestFX
          End
          Body = ActiveBody ModuleTag_02
            MaxHealth = 480
            InitialHealth = 480
          End
          Locomotor = SET_NORMAL TestLocomotor
        End
        """.trimIndent()
    )
    val weapons = IniParser.parse(
        """
        Weapon TestGun
          PrimaryDamage = 60.0
          PrimaryDamageRadius = 5.0
          AttackRange = 150.0
          DamageType = ARMOR_PIERCING
          DelayBetweenShots = 2000
          WeaponSpeed = 400
          ClipSize = 0
          ClipReloadTime = 0
        End
        """.trimIndent()
    )
    val armors = IniParser.parse(
        """
        Armor TestArmor
          Armor = SMALL_ARMS 25%
          Armor = FLAME 50%
        End
        """.trimIndent()
    )
    val locos = IniParser.parse(
        """
        Locomotor TestLocomotor
          Surfaces = GROUND
          Speed = 30
        End
        """.trimIndent()
    )
    val gamedata = IniParser.parse(
        """
        GameData
          DefaultStartingCash = 5000
        End
        """.trimIndent()
    )
    val db = TemplateDb.fromDocuments(listOf(objects), weapons, armors, locos, gamedata)
    val t = db.objectTemplate("TestTank")
    Check.isTrue("sim.tpl.exists", t != null)
    t!!
    Check.eq("sim.tpl.maxHealth", 480_000L, t.maxHealthMilli)
    Check.eq("sim.tpl.buildCost", 900, t.buildCost)
    Check.eq("sim.tpl.buildTimeTicks", 300, t.buildTimeTicks) // 10.0 s -> 300 ticks
    Check.eq("sim.tpl.weaponName", "TestGun", t.weapon?.name)
    Check.eq("sim.tpl.weaponDamage", 60_000L, t.weapon?.damageMilli)
    Check.eq("sim.tpl.weaponDelayTicks", 60, t.weapon?.delayTicks) // 2000 ms -> 60 ticks
    Check.eq("sim.tpl.weaponRange", 150_000L, t.weapon?.attackRangeMilli)
    Check.eq("sim.tpl.weaponType", "ARMOR_PIERCING", t.weapon?.damageType)
    Check.eq("sim.tpl.armorSmallArms", 2500, t.armor.multiplierFor("SMALL_ARMS"))
    Check.eq("sim.tpl.armorFlame", 5000, t.armor.multiplierFor("FLAME"))
    // Unlisted damage type and no DEFAULT entry in the template -> 100%.
    Check.eq("sim.tpl.armorUnlisted", 10_000, t.armor.multiplierFor("ARMOR_PIERCING"))
    Check.eq("sim.tpl.speed", 30_000L, t.speedMilliPerSec)
    Check.eq("sim.tpl.vision", 150_000L, t.visionRangeMilli)
    Check.eq("sim.tpl.radius", 15_000L, t.geometryMajorRadiusMilli)
    Check.eq("sim.tpl.startingCash", 5000, db.defaultStartingCash)
}

/** Direct-construction template factory for kernel behavior tests. */
private fun simWeapon(
    name: String = "W",
    damageMilli: Long = 10_000,
    type: String = "ARMOR_PIERCING",
    delayTicks: Int = 30,
    speedMilliPerSec: Long = 999_999_000,
    rangeMilli: Long = 150_000,
    radiusMilli: Long = 0L
) = WeaponStats(name, damageMilli, radiusMilli, rangeMilli, 0L, type, delayTicks, speedMilliPerSec, 0, 0)

private fun simTank(
    name: String,
    hpMilli: Long,
    weapon: WeaponStats?,
    armor: ArmorStats,
    speedMilliPerSec: Long = 30_000,
    cost: Int = 0,
    buildTimeTicks: Int = 0,
    radiusMilli: Long = 15_000
) = ObjectTemplate(
    name = name, side = "Test", buildCost = cost, buildTimeTicks = buildTimeTicks,
    maxHealthMilli = hpMilli, kindOf = setOf("VEHICLE"),
    weaponName = weapon?.name, weapon = weapon,
    armorName = armor.name, armor = armor,
    locomotorName = "Loco", speedMilliPerSec = speedMilliPerSec,
    visionRangeMilli = 150_000, geometryMajorRadiusMilli = radiusMilli
)

private fun testSimDamageMath() {
    // SMALL_ARMS at 25%: a 10.0-damage shot applies exactly 2.5.
    val armor = ArmorStats("A25", mapOf("SMALL_ARMS" to 2500), 10_000)
    val sim = Simulation()
    val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
    val shooter = sim.spawn(
        simTank("Shooter", 100_000, simWeapon(type = "SMALL_ARMS"), ArmorStats.NONE),
        p1.id, 0, 0
    )
    val target = sim.spawn(simTank("Target", 100_000, null, armor), p2.id, 100_000, 0)
    Check.isTrue("sim.dmg.inRange", shooter.id != target.id)
    sim.step() // fires and the fast projectile lands in the same tick
    Check.eq("sim.dmg.shots", 1L, sim.totalShotsFired)
    Check.eq("sim.dmg.applied", 2_500L, sim.totalDamageDealtMilli)
    Check.eq("sim.dmg.targetHp", 97_500L, target.healthMilli)
    val dmg = sim.events.filterIsInstance<SimEvent.Damage>().single()
    Check.eq("sim.dmg.mult", 2500, dmg.multiplierTenThousandths)

    // Unlisted damage type against the same armor: DEFAULT (100%) applies in full.
    val sim2 = Simulation()
    val q1 = sim2.addPlayer("P1", "Test", 0, 0, 0)
    val q2 = sim2.addPlayer("P2", "Test", 0, 0, 0)
    sim2.spawn(simTank("Shooter", 100_000, simWeapon(type = "ARMOR_PIERCING"), ArmorStats.NONE), q1.id, 0, 0)
    val target2 = sim2.spawn(simTank("Target", 100_000, null, armor), q2.id, 100_000, 0)
    sim2.step()
    Check.eq("sim.dmg.defaultApplied", 10_000L, sim2.totalDamageDealtMilli)
    Check.eq("sim.dmg.defaultHp", 90_000L, target2.healthMilli)
}

private fun testSimCooldown() {
    // 30-tick delay: shots land on ticks 1, 31, 61 — exactly 3 in 61 ticks.
    val sim = Simulation()
    val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
    sim.spawn(
        simTank("Shooter", 100_000, simWeapon(damageMilli = 100, delayTicks = 30), ArmorStats.NONE),
        p1.id, 0, 0
    )
    sim.spawn(simTank("Target", 10_000_000, null, ArmorStats.NONE), p2.id, 100_000, 0)
    sim.run(61)
    Check.eq("sim.cd.shots", 3L, sim.totalShotsFired)
    val fireTicks = sim.events.filterIsInstance<SimEvent.Fire>().map { it.tick }
    Check.eq("sim.cd.fireTicks", listOf(1, 31, 61), fireTicks)
}

private fun testSimProduction() {
    val sim = Simulation()
    val p = sim.addPlayer("P1", "Test", 1000, 500_000, 500_000)
    val tank = simTank("Tank", 100_000, null, ArmorStats.NONE, cost = 900, buildTimeTicks = 300)
    Check.isTrue("sim.prod.accepted", sim.orderProduction(p, tank))
    Check.eq("sim.prod.cashAfterOrder", 100, p.cash) // 1000 - 900 exactly
    sim.run(299)
    Check.eq("sim.prod.notYet", 0, sim.aliveCombatantsOf(p.id).size)
    sim.step() // tick 300 of queue time: the unit spawns
    Check.eq("sim.prod.spawned", 1, sim.aliveCombatantsOf(p.id).size)
    val produced = sim.aliveCombatantsOf(p.id).single()
    Check.eq("sim.prod.spawnNearHome", true,
        kotlin.math.abs(produced.xMilli - 500_000) <= 30_000 && kotlin.math.abs(produced.yMilli - 500_000) <= 30_000)
    // Unaffordable second order: rejected, cash untouched, never negative.
    Check.isTrue("sim.prod.rejected", !sim.orderProduction(p, tank))
    Check.eq("sim.prod.cashAfterReject", 100, p.cash)
    Check.isTrue(
        "sim.prod.rejectLogged",
        sim.events.any { it is SimEvent.ProduceRejected && it.templateName == "Tank" }
    )
}

private fun testSimDeath() {
    val sim = Simulation()
    val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
    sim.spawn(simTank("Shooter", 100_000, simWeapon(damageMilli = 10_000), ArmorStats.NONE), p1.id, 0, 0)
    val target = sim.spawn(simTank("Fragile", 5_000, null, ArmorStats.NONE), p2.id, 100_000, 0)
    sim.step()
    Check.isTrue("sim.death.dead", !target.alive)
    Check.eq("sim.death.count", 1, sim.totalDeaths)
    Check.isTrue(
        "sim.death.event",
        sim.events.any { it is SimEvent.Death && it.templateName == "Fragile" }
    )
    // A dead entity is never targeted again: no further shots over 60 ticks.
    sim.run(60)
    Check.eq("sim.death.noMoreShots", 1L, sim.totalShotsFired)
}

private fun testSimMovement() {
    val sim = Simulation()
    val p = sim.addPlayer("P1", "Test", 0, 0, 0)
    val unit = sim.spawn(simTank("Mover", 100_000, null, ArmorStats.NONE, speedMilliPerSec = 30_000), p.id, 0, 0)
    unit.order = Order.MoveTo(100_000, 0)
    sim.run(50)
    // 30 units/sec at 30 ticks/sec = exactly 1 unit (1000 milli) per tick.
    Check.eq("sim.move.halfway", 50_000L, unit.xMilli)
    sim.run(50)
    Check.eq("sim.move.arrived", 100_000L, unit.xMilli)
    Check.isTrue("sim.move.idleAfterArrival", unit.order == Order.Idle)
}

private fun testSimDeterminism() {
    fun battle(): Simulation {
        val sim = Simulation()
        val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
        val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
        val w = simWeapon(damageMilli = 6_000, delayTicks = 20, speedMilliPerSec = 400_000)
        val a = sim.spawn(simTank("A", 50_000, w, ArmorStats.NONE), p1.id, 0, 0)
        val b = sim.spawn(simTank("B", 50_000, w, ArmorStats.NONE), p2.id, 200_000, 0)
        a.order = Order.AttackMoveTo(200_000, 0)
        b.order = Order.AttackMoveTo(0, 0)
        sim.run(600)
        return sim
    }
    val s1 = battle()
    val s2 = battle()
    Check.isTrue("sim.det.shotsFired", s1.totalShotsFired > 0)
    Check.isTrue("sim.det.damageDealt", s1.totalDamageDealtMilli > 0)
    Check.eq("sim.det.digest", s1.digest(), s2.digest())
}

// ------------------------------------------------------------------
// Slice 2: A* pathfinding, passability derivation, splash, replans.
// ------------------------------------------------------------------

private fun testPathfinder() {
    val open5 = PassabilityGrid.of(5, 5, emptyMap())
    val diag = Pathfinder.findPath(open5, 0, 0, 4, 4)
    Check.eq("pf.open.path", listOf(0 to 0, 1 to 1, 2 to 2, 3 to 3, 4 to 4), diag)
    Check.eq("pf.open.cost", 56, diag?.let { Pathfinder.pathCost(it) }) // 4 diagonals x 14
    Check.eq("pf.open.sameCell", listOf(2 to 2), Pathfinder.findPath(open5, 2, 2, 2, 2))
    Check.eq(
        "pf.open.smoothed",
        listOf(0 to 0, 4 to 4),
        diag?.let { Pathfinder.smooth(open5, it) }
    )

    // Wall with the only gap on row 2; both diagonal shortcuts are
    // corner-cut-illegal (orthogonal (1,1) is blocked), so the unique
    // shortest legal route costs 4 cardinals = 40.
    val maze = PassabilityGrid.of(
        3, 3,
        mapOf((1 to 0) to PassabilityGrid.REASON_FRAME, (1 to 1) to PassabilityGrid.REASON_FRAME)
    )
    val route = Pathfinder.findPath(maze, 0, 1, 2, 1)
    Check.eq("pf.maze.path", listOf(0 to 1, 0 to 2, 1 to 2, 2 to 2, 2 to 1), route)
    Check.eq("pf.maze.cost", 40, route?.let { Pathfinder.pathCost(it) })
    Check.eq("pf.maze.deterministic", route, Pathfinder.findPath(maze, 0, 1, 2, 1))
    val smoothed = route?.let { Pathfinder.smooth(maze, it) }
    Check.isTrue(
        "pf.maze.smoothedLegal",
        smoothed != null && smoothed.first() == (0 to 1) && smoothed.last() == (2 to 1) &&
            smoothed.all { maze.isPassable(it.first, it.second) } &&
            smoothed.zipWithNext().all {
                Pathfinder.hasLineOfSight(maze, it.first.first, it.first.second, it.second.first, it.second.second)
            }
    )

    // Corner-cutting: with both orthogonals blocked the diagonal is
    // impossible; with one open the route goes around it (cost 20).
    val cut2 = PassabilityGrid.of(
        2, 2,
        mapOf((1 to 0) to PassabilityGrid.REASON_FRAME, (0 to 1) to PassabilityGrid.REASON_FRAME)
    )
    Check.eq("pf.corner.bothBlocked", null, Pathfinder.findPath(cut2, 0, 0, 1, 1))
    val cut1 = PassabilityGrid.of(2, 2, mapOf((1 to 0) to PassabilityGrid.REASON_FRAME))
    Check.eq("pf.corner.oneOpen", listOf(0 to 0, 0 to 1, 1 to 1), Pathfinder.findPath(cut1, 0, 0, 1, 1))

    // Unreachable: a full ring around the goal; plus blocked / out-of-bounds goals.
    val ring = PassabilityGrid.of(
        5, 5,
        listOf(1 to 1, 2 to 1, 3 to 1, 1 to 2, 3 to 2, 1 to 3, 2 to 3, 3 to 3)
            .associateWith { PassabilityGrid.REASON_FRAME }
    )
    Check.eq("pf.unreachable", null, Pathfinder.findPath(ring, 0, 0, 2, 2))
    Check.eq("pf.goalBlocked", null, Pathfinder.findPath(ring, 0, 0, 1, 1))
    Check.eq("pf.goalOutOfBounds", null, Pathfinder.findPath(ring, 0, 0, 9, 9))

    // A unit standing IN a blocked cell (spawn/shove) can still leave it,
    // even diagonally past blocked orthogonals.
    val trapped = PassabilityGrid.of(
        3, 3,
        mapOf(
            (0 to 0) to PassabilityGrid.REASON_FRAME,
            (1 to 0) to PassabilityGrid.REASON_FRAME,
            (0 to 1) to PassabilityGrid.REASON_FRAME
        )
    )
    Check.eq("pf.blockedOriginEscape", listOf(0 to 0, 1 to 1), Pathfinder.findPath(trapped, 0, 0, 1, 1))
}

private fun testPassabilityFromMapFixture() {
    // The synthetic 4x3 map (border 1): heights are a uniform steep ramp
    // (rows 10..40 / 50..80 / 90..120), cliff-state bits at (0,0), (2,0),
    // (3,2), one cliff record at cell 7 = (3,1). Every cell's gradient is
    // >= 30 (the diagonal neighbours differ by 50), so the slope layer
    // fires everywhere; expectations below are derived by hand.
    val map = ZhMap.parse(Fixtures.mapFile())
    val world = SimWorld(map)
    val emptyDb = TemplateDb.fromDocuments(emptyList(), null, null, null, null)
    val grid = PassabilityGrid.fromMap(world, emptyDb)
    Check.eq("pass.width", 4, grid.width)
    Check.eq("pass.height", 3, grid.height)
    Check.eq("pass.border", 1, grid.borderTiles)
    Check.eq("pass.frameCount", 10, grid.countReason(PassabilityGrid.REASON_FRAME))
    Check.eq("pass.cliffStateCount", 3, grid.countReason(PassabilityGrid.REASON_CLIFF_STATE))
    Check.eq("pass.cliffIndexCount", 1, grid.countReason(PassabilityGrid.REASON_CLIFF_INDEX))
    Check.eq("pass.slopeCount", 12, grid.countReason(PassabilityGrid.REASON_SLOPE))
    Check.eq("pass.structureCount", 0, grid.countReason(PassabilityGrid.REASON_STRUCTURE))
    Check.eq("pass.passableCount", 0, grid.passableCount)
    Check.eq(
        "pass.cell00",
        PassabilityGrid.REASON_FRAME or PassabilityGrid.REASON_CLIFF_STATE or PassabilityGrid.REASON_SLOPE,
        grid.reasonAt(0, 0)
    )
    Check.eq(
        "pass.cell31",
        PassabilityGrid.REASON_FRAME or PassabilityGrid.REASON_CLIFF_INDEX or PassabilityGrid.REASON_SLOPE,
        grid.reasonAt(3, 1)
    )
    Check.eq("pass.interior11", PassabilityGrid.REASON_SLOPE, grid.reasonAt(1, 1))
    Check.eq("pass.interior21", PassabilityGrid.REASON_SLOPE, grid.reasonAt(2, 1))
    // Object-space <-> tile-space conversion goes through the border offset.
    Check.eq("pass.cellOfOrigin", 1 to 1, grid.cellOf(0, 0))
    Check.eq("pass.centerOf11", 5_000L to 5_000L, grid.centerOf(1, 1))

    // Structure layer: make the fixture's placed Crusader a STRUCTURE
    // with radius 15.0 at object position (10.5, 20.25); the footprint
    // covers exactly cells (1,2) and (2,2) (hand-computed distances).
    val structDoc = IniParser.parse(
        """
        Object AmericaTankCrusader
          KindOf = STRUCTURE
          GeometryMajorRadius = 15.0
          Body = ActiveBody ModuleTag_01
            MaxHealth = 480
          End
        End
        """.trimIndent()
    )
    val structDb = TemplateDb.fromDocuments(listOf(structDoc), null, null, null, null)
    val grid2 = PassabilityGrid.fromMap(world, structDb)
    Check.eq("pass.structureCount2", 2, grid2.countReason(PassabilityGrid.REASON_STRUCTURE))
    Check.isTrue(
        "pass.structureCell12",
        grid2.reasonAt(1, 2) and PassabilityGrid.REASON_STRUCTURE != 0
    )
    Check.isTrue(
        "pass.structureCell22",
        grid2.reasonAt(2, 2) and PassabilityGrid.REASON_STRUCTURE != 0
    )
    Check.isTrue(
        "pass.structureCell21clear",
        grid2.reasonAt(2, 1) and PassabilityGrid.REASON_STRUCTURE == 0
    )
}

private fun testSplash() {
    // Weapon: 10.0 damage, radius 50.0, type EXPLOSIVE. Impact on the
    // primary at (100, 0): bystanders at distance 0 / 25 / 60 from the
    // impact, one of them friendly, one armored (25%), one fragile.
    val sim = Simulation()
    val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
    val weapon = simWeapon(
        damageMilli = 10_000, type = "EXPLOSIVE", radiusMilli = 50_000
    )
    sim.spawn(simTank("Shooter", 100_000, weapon, ArmorStats.NONE), p1.id, 0, 0)
    val primary = sim.spawn(simTank("Primary", 100_000, null, ArmorStats.NONE), p2.id, 100_000, 0)
    val centerPal = sim.spawn(
        simTank("CenterPal", 100_000, null, ArmorStats("A25", mapOf("EXPLOSIVE" to 2500), 10_000)),
        p2.id, 100_000, 0
    )
    val halfEnemy = sim.spawn(simTank("HalfEnemy", 100_000, null, ArmorStats.NONE), p2.id, 125_000, 0)
    val halfFriend = sim.spawn(simTank("HalfFriend", 100_000, null, ArmorStats.NONE), p1.id, 100_000, 25_000)
    val farEnemy = sim.spawn(simTank("FarEnemy", 100_000, null, ArmorStats.NONE), p2.id, 160_000, 0)
    val fragile = sim.spawn(simTank("Fragile", 4_000, null, ArmorStats.NONE), p2.id, 100_000, -25_000)
    sim.step() // one shot, fast projectile: direct hit + splash land in this tick
    Check.eq("splash.shots", 1L, sim.totalShotsFired)
    Check.eq("splash.primaryHp", 90_000L, primary.healthMilli) // full 10.0 direct
    Check.eq("splash.centerArmored", 97_500L, centerPal.healthMilli) // 10.0 splash x 25% armor
    Check.eq("splash.halfEnemy", 95_000L, halfEnemy.healthMilli) // linear falloff: 50% at r/2
    Check.eq("splash.halfFriend", 95_000L, halfFriend.healthMilli) // friendly fire: no exemption
    Check.eq("splash.farUntouched", 100_000L, farEnemy.healthMilli) // outside the radius
    Check.isTrue("splash.fragileDead", !fragile.alive) // 5.0 splash vs 4.0 hp
    Check.eq("splash.deaths", 1, sim.totalDeaths)
    Check.eq("splash.totalDamage", 27_500L, sim.totalDamageDealtMilli)
    Check.eq("splash.damageEvents", 5, sim.events.filterIsInstance<SimEvent.Damage>().size)
}

private fun testSimPathFailed() {
    // A full-height wall seals the goal's region off: every adjusted
    // goal cell is passable but UNREACHABLE, so A* finds no route,
    // the order fails with PATH_FAILED and the unit does not move.
    // (Slice 20: the goal-adjustment radius grew from 2 to 16 cells
    // — census: real structure footprints block discs up to ~12
    // cells — so the old "5x5 block" fixture no longer seals
    // anything: adjustment legitimately finds a border cell. A
    // disconnection is the radius-independent failure.)
    val blocked = HashMap<Pair<Int, Int>, Int>()
    for (ty in 0..6) blocked[3 to ty] = PassabilityGrid.REASON_FRAME
    val grid = PassabilityGrid.of(7, 7, blocked)
    val sim = Simulation(null, grid)
    val p = sim.addPlayer("P1", "Test", 0, 0, 0)
    val unit = sim.spawn(
        simTank("Mover", 100_000, null, ArmorStats.NONE, radiusMilli = 5_000), p.id, 5_000, 5_000
    )
    unit.order = Order.MoveTo(55_000, 35_000) // behind the wall, cell (5,3)
    sim.run(30)
    Check.isTrue(
        "simfail.eventLogged",
        sim.events.any { it is SimEvent.PathFailed && it.entityId == unit.id }
    )
    Check.eq("simfail.orderCleared", Order.Idle, unit.order)
    Check.eq("simfail.didNotMove", 5_000L to 5_000L, unit.xMilli to unit.yMilli)

    // A blocked goal with a passable neighbour within the adjustment
    // radius: the unit paths to the nearest passable cell (1,1) instead.
    val grid2 = PassabilityGrid.of(5, 5, mapOf((2 to 2) to PassabilityGrid.REASON_FRAME))
    val sim2 = Simulation(null, grid2)
    val q = sim2.addPlayer("P1", "Test", 0, 0, 0)
    val unit2 = sim2.spawn(
        simTank("Mover", 100_000, null, ArmorStats.NONE, radiusMilli = 5_000), q.id, 5_000, 5_000
    )
    unit2.order = Order.MoveTo(25_000, 25_000) // centre of blocked cell (2,2)
    sim2.run(60)
    Check.eq("simfail.adjustedArrival", 15_000L to 15_000L, unit2.xMilli to unit2.yMilli)
    Check.eq("simfail.adjustedOrderDone", Order.Idle, unit2.order)
    Check.isTrue("simfail.noFailureLogged", sim2.events.none { it is SimEvent.PathFailed })
}

// ------------------------------------------------------------------
// Slice 20 part 0: kernel fixes — immune-target pin + arrival rule.
// The scenarios are the synthetic reductions of the two measured
// slice-18 probe traces (Kell's 61 zero-damage shots; the terrorist
// frozen 1000+ ticks; 199/201 crowd units never completing MoveTo).
// ------------------------------------------------------------------

private fun testKernelFixesSlice20() {
    // (a) A weapon that cannot hurt a target NEVER auto-acquires it:
    // SNIPER vs an armor with SNIPER 0% (the real StructureArmor row).
    run {
        val structArmor = ArmorStats("Struct", mapOf("SNIPER" to 0), 10_000)
        val sniperWeapon = simWeapon(name = "Sniper", type = "SNIPER", damageMilli = 180_000, delayTicks = 30)
        val sim = Simulation()
        val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
        val sniper = sim.spawn(simTank("Kell", 100_000, sniperWeapon, ArmorStats.NONE), p1.id, 0, 0)
        val building = sim.spawnStatic(
            simStructure("CivilBuilding", 500_000, null, structArmor), 50_000, 0, ownerId = -1
        )
        // Alone with the immune building in range, the sniper walks
        // its attack-move straight past: no shots, exact arrival.
        sniper.order = Order.AttackMoveTo(200_000, 0)
        sim.run(300)
        Check.eq("pin.alone.noShots", 0L, sim.totalShotsFired)
        Check.eq("pin.alone.buildingUnhurt", 500_000L, building.healthMilli)
        Check.eq("pin.alone.arrived", 200_000L to 0L, sniper.xMilli to sniper.yMilli)
        Check.eq("pin.alone.orderDone", Order.Idle, sniper.order)
    }
    // (a2) With a damageable enemy also in range, fire goes to it —
    // never to the immune building standing closer.
    run {
        val structArmor = ArmorStats("Struct", mapOf("SNIPER" to 0), 10_000)
        val sniperWeapon = simWeapon(name = "Sniper", type = "SNIPER", damageMilli = 180_000, delayTicks = 30)
        val sim = Simulation()
        val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
        val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
        val sniper = sim.spawn(simTank("Kell", 100_000, sniperWeapon, ArmorStats.NONE), p1.id, 0, 0)
        val building = sim.spawnStatic(
            simStructure("CivilBuilding", 500_000, null, structArmor), 50_000, 0, ownerId = -1
        )
        val enemy = sim.spawn(simTank("Target", 100_000, null, ArmorStats.NONE), p2.id, 120_000, 0)
        sniper.order = Order.AttackMoveTo(200_000, 0)
        sim.run(60)
        Check.isTrue("pin.mixed.enemyKilled", !enemy.alive)
        Check.eq("pin.mixed.buildingUnhurt", 500_000L, building.healthMilli)
        Check.eq(
            "pin.mixed.noShotsAtBuilding", 0,
            sim.events.count { it is SimEvent.Fire && it.targetId == building.id }
        )
    }
    // (b) A chase that can never close (the quarry is re-placed out
    // of reach every tick, always inside vision) is dropped for the
    // rest of the order: the chaser falls back to its destination
    // and completes the attack-move instead of chasing forever.
    run {
        val sim = Simulation()
        val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
        val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
        val chaser = sim.spawn(
            simTank(
                "Chaser", 100_000,
                simWeapon(name = "Gun", rangeMilli = 30_000), ArmorStats.NONE,
                speedMilliPerSec = 20_000
            ),
            p1.id, 0, 0
        )
        val quarry = sim.spawn(
            simTank("Quarry", 100_000, null, ArmorStats.NONE, speedMilliPerSec = 0),
            p2.id, 90_000, 90_000
        )
        chaser.order = Order.AttackMoveTo(200_000, 0)
        var ticks = 0
        while (chaser.order != Order.Idle && ticks < 1500) {
            quarry.xMilli = chaser.xMilli + 90_000
            quarry.yMilli = chaser.yMilli + 90_000
            sim.step()
            ticks++
        }
        Check.eq("chase.orderCompleted", Order.Idle, chaser.order)
        Check.eq("chase.reachedDestination", 200_000L to 0L, chaser.xMilli to chaser.yMilli)
        Check.eq("chase.neverFired", 0L, sim.totalShotsFired)
        Check.isTrue("chase.completedBeforeCap ($ticks ticks)", ticks < 1500)
    }
    // (b2) The siege exemption: a unit attack-moving onto a structure
    // it can see but cannot yet reach (a ring of friendly bodies
    // holds it outside weapon range) must NOT drop the chase — the
    // slice-20 BuildProbe regression, where the dropped chase made
    // the last enemy structure permanently immune. Once the ring
    // steps aside, the same order closes and kills.
    run {
        val grid = PassabilityGrid.of(40, 40, emptyMap())
        val sim = Simulation(null, grid)
        val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
        val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
        val target = sim.spawnStatic(
            simStructure("TargetBuilding", 100_000, null, ArmorStats.NONE), 200_000, 200_000, ownerId = p2.id
        )
        // Ring of the ATTACKER's own idle bodies around the target,
        // holding the attacker outside its 30-unit weapon range.
        val ring = (0 until 8).map { i ->
            val ang = i * 45.0
            val rx = 200_000 + (45_000 * kotlin.math.cos(Math.toRadians(ang))).toLong()
            val ry = 200_000 + (45_000 * kotlin.math.sin(Math.toRadians(ang))).toLong()
            sim.spawn(
                simTank("Blocker$i", 100_000, null, ArmorStats.NONE, speedMilliPerSec = 0, radiusMilli = 12_000),
                p1.id, rx, ry
            )
        }
        val attacker = sim.spawn(
            simTank(
                "Besieger", 100_000,
                simWeapon(name = "Gun", rangeMilli = 30_000, damageMilli = 60_000), ArmorStats.NONE,
                speedMilliPerSec = 20_000
            ),
            p1.id, 200_000, 90_000
        )
        attacker.order = Order.AttackMoveTo(200_000, 200_000)
        // The ring holds its ground (positions re-pinned every tick —
        // separation alone would let a pressing attacker burrow
        // through a ring of yielding bodies, which is a different
        // scenario than the siege queue this test isolates).
        val ringSpots = ring.map { it.xMilli to it.yMilli }
        repeat(400) {
            ring.forEachIndexed { i, b ->
                b.xMilli = ringSpots[i].first
                b.yMilli = ringSpots[i].second
            }
            sim.step()
        }
        // Jammed at the ring: no shots (out of range), full target
        // health — and the order must still be the live attack-move
        // (the buggy rule dropped the chase, stall-completed the
        // order at the ring, and the building became untouchable).
        Check.eq("siege.noShotsYet", 0L, sim.totalShotsFired)
        Check.eq("siege.targetUnhurt", 100_000L, target.healthMilli)
        Check.eq("siege.orderAlive", Order.AttackMoveTo(200_000, 200_000), attacker.order)
        // The ring steps aside; the standing order finishes the job.
        for (b in ring) {
            b.xMilli = 20_000
            b.yMilli = 20_000 + ring.indexOf(b) * 15_000L
        }
        var ticks = 0
        while (target.alive && ticks < 600) {
            sim.step()
            ticks++
        }
        Check.isTrue("siege.targetKilledAfterRingClears", !target.alive)
    }
    // (d) The large-footprint goal: a structure whose blocked
    // footprint disc spans ~6 cells (the real AmericaSupplyCenter:
    // radius 52 units) must still be plannable-to. With the old
    // adjustment radius of 2 cells, every plan to its centre failed
    // structurally and the order was cleared on the spot — the
    // measured BuildProbe defect (62,382 PathFailed events to one
    // supply centre). The attacker must keep its order, walk to the
    // footprint's edge, and kill it.
    run {
        val blocked = HashMap<Pair<Int, Int>, Int>()
        for (ty in 0 until 40) {
            for (tx in 0 until 40) {
                val cx = tx * 10_000L + 5_000L
                val cy = ty * 10_000L + 5_000L
                val dx = cx - 200_000L
                val dy = cy - 200_000L
                if (dx * dx + dy * dy <= 52_000L * 52_000L) {
                    blocked[tx to ty] = PassabilityGrid.REASON_FRAME
                }
            }
        }
        val grid = PassabilityGrid.of(40, 40, blocked)
        val sim = Simulation(null, grid)
        val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
        val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
        val big = sim.spawnStatic(
            simStructure("BigDepot", 100_000, null, ArmorStats.NONE, radiusMilli = 52_000),
            200_000, 200_000, ownerId = p2.id
        )
        val attacker = sim.spawn(
            simTank(
                "Attacker", 100_000,
                simWeapon(name = "Gun", rangeMilli = 150_000, damageMilli = 60_000), ArmorStats.NONE,
                speedMilliPerSec = 30_000
            ),
            p1.id, 200_000, 60_000
        )
        attacker.order = Order.AttackMoveTo(200_000, 200_000)
        sim.run(3)
        Check.isTrue("bigfoot.orderSurvivesPlanning", attacker.order != Order.Idle)
        var ticks = 0
        while (big.alive && ticks < 1500) {
            sim.step()
            ticks++
        }
        Check.isTrue("bigfoot.structureKilled ($ticks ticks)", !big.alive)
        Check.eq(
            "bigfoot.noPlanFailuresToIt", 0,
            sim.events.count { it is SimEvent.PathFailed && it.goalXMilli == 200_000L && it.goalYMilli == 200_000L }
        )
    }
    // (c) The crowd: eight movers ordered onto one point all complete
    // the order (pre-fix at most the first arrivals ever did — the
    // rest orbited the packed centre in MoveTo forever).
    run {
        val grid = PassabilityGrid.of(40, 40, emptyMap())
        val sim = Simulation(null, grid)
        val p = sim.addPlayer("P1", "Test", 0, 0, 0)
        val spawns = listOf(
            120_000L to 200_000L, 280_000L to 200_000L, 200_000L to 120_000L, 200_000L to 280_000L,
            143_000L to 143_000L, 257_000L to 143_000L, 143_000L to 257_000L, 257_000L to 257_000L
        )
        val movers = spawns.mapIndexed { i, (x, y) ->
            sim.spawn(
                simTank("Mover$i", 100_000, null, ArmorStats.NONE, radiusMilli = 10_000),
                p.id, x, y
            )
        }
        for (m in movers) m.order = Order.MoveTo(200_000, 200_000)
        var ticks = 0
        while (movers.any { it.order != Order.Idle } && ticks < 3000) {
            sim.step()
            ticks++
        }
        Check.isTrue(
            "crowd.allArrived ($ticks ticks, ${movers.count { it.order != Order.Idle }} still moving)",
            movers.all { it.order == Order.Idle }
        )
        Check.isTrue("crowd.beforeCap ($ticks ticks)", ticks < 3000)
    }
    // (c2) Control: a lone mover still arrives at the EXACT point —
    // the stall rule must not turn into a radius shortcut.
    run {
        val grid = PassabilityGrid.of(40, 40, emptyMap())
        val sim = Simulation(null, grid)
        val p = sim.addPlayer("P1", "Test", 0, 0, 0)
        val lone = sim.spawn(
            simTank("Lone", 100_000, null, ArmorStats.NONE, radiusMilli = 10_000),
            p.id, 50_000, 200_000
        )
        lone.order = Order.MoveTo(200_000, 200_000)
        sim.run(400)
        Check.eq("crowd.loneExactArrival", 200_000L to 200_000L, lone.xMilli to lone.yMilli)
        Check.eq("crowd.loneOrderDone", Order.Idle, lone.order)
    }
    // (e) ImmortalBody fixtures: an attacker ordered onto an immortal
    // entity never fires at it (acquisition excludes it) and its
    // health cannot move — the Dust Devil AngryMobNexus case.
    run {
        val gun = simWeapon(name = "Gun", type = "ARMOR_PIERCING", damageMilli = 50_000, delayTicks = 10)
        val sim = Simulation()
        val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
        val p2 = sim.addPlayer("P2", "Test", 0, 0, 0)
        val tank = sim.spawn(simTank("Tank", 100_000, gun, ArmorStats.NONE), p1.id, 0, 0)
        val nexus = sim.spawn(
            simTank("Nexus", 99_999_000, gun, ArmorStats.NONE).copy(immortal = true),
            p2.id, 60_000, 0
        )
        tank.order = Order.AttackMoveTo(60_000, 0)
        sim.run(600)
        // The tank never fires AT the nexus (the nexus's own weapon
        // may still shoot back — the assertion is about acquisition).
        Check.eq(
            "immortal.noShotsAtIt", 0,
            sim.events.filterIsInstance<SimEvent.Fire>().count { it.targetId == nexus.id }
        )
        Check.eq(
            "immortal.noDamageEvents", 0,
            sim.events.filterIsInstance<SimEvent.Damage>().count { it.targetId == nexus.id }
        )
        Check.eq("immortal.hpIntact", 99_999_000L, nexus.healthMilli)
        Check.isTrue("immortal.alive", nexus.alive)
        Check.eq("immortal.notCountedAsArmy", 0, sim.combatUnitsOf(p2.id).size)
    }
}

private fun testSimDynamicRepath() {
    // Open 5x3 grid; a blocker entity stands on cell (2,1), right on the
    // unit's straight route. The sim must replan around it (row 0 or 2),
    // never enter its cell, and still arrive.
    val grid = PassabilityGrid.of(5, 3, emptyMap())
    val sim = Simulation(null, grid)
    val p = sim.addPlayer("P1", "Test", 0, 0, 0)
    val unit = sim.spawn(
        simTank("Mover", 100_000, null, ArmorStats.NONE, radiusMilli = 5_000), p.id, 5_000, 15_000
    )
    sim.spawn(
        simTank("Blocker", 100_000, null, ArmorStats.NONE, speedMilliPerSec = 0, radiusMilli = 5_000),
        p.id, 25_000, 15_000
    )
    unit.order = Order.MoveTo(45_000, 15_000)
    val visited = HashSet<Pair<Int, Int>>()
    var ticks = 0
    while (unit.order != Order.Idle && ticks < 300) {
        sim.step()
        ticks++
        visited += grid.cellOf(unit.xMilli, unit.yMilli)
        if (!grid.isPassableAt(unit.xMilli, unit.yMilli)) {
            visited += (-1 to -1) // marker: occupied an impassable cell
        }
    }
    Check.eq("repath.arrived", 45_000L to 15_000L, unit.xMilli to unit.yMilli)
    Check.isTrue("repath.avoidedBlockerCell", (2 to 1) !in visited)
    Check.isTrue("repath.alwaysPassable", (-1 to -1) !in visited)
    Check.isTrue("repath.noFailure", sim.events.none { it is SimEvent.PathFailed })
}

private fun testSimMazeWalk() {
    // The corner-cut maze from the A* tests, walked by a real unit: its
    // occupied cells must stay within the legal route's passable cells.
    val grid = PassabilityGrid.of(
        3, 3,
        mapOf((1 to 0) to PassabilityGrid.REASON_FRAME, (1 to 1) to PassabilityGrid.REASON_FRAME)
    )
    val sim = Simulation(null, grid)
    val p = sim.addPlayer("P1", "Test", 0, 0, 0)
    val unit = sim.spawn(
        simTank("Mover", 100_000, null, ArmorStats.NONE, radiusMilli = 5_000), p.id, 5_000, 15_000
    )
    unit.order = Order.MoveTo(25_000, 15_000)
    val routeCells = setOf(0 to 1, 0 to 2, 1 to 2, 2 to 2, 2 to 1)
    var stayedOnRoute = true
    var ticks = 0
    while (unit.order != Order.Idle && ticks < 200) {
        sim.step()
        ticks++
        if (grid.cellOf(unit.xMilli, unit.yMilli) !in routeCells) stayedOnRoute = false
    }
    Check.eq("mazewalk.arrived", 25_000L to 15_000L, unit.xMilli to unit.yMilli)
    Check.isTrue("mazewalk.stayedOnRoute", stayedOnRoute)
    Check.isTrue("mazewalk.noFailure", sim.events.none { it is SimEvent.PathFailed })
}

// ------------------------------------------------------------------
// Slice 4: production graph (CommandSet chain), factory production,
// skirmish AI (economy / production gate / wave / defense / elimination).
// ------------------------------------------------------------------

/**
 * Synthetic slice-4 DB: a war factory (CommandSet with two UNIT_BUILD
 * products, one UPGRADE button, one missing button, one ghost product),
 * a supply post building a hauler, and the three harvester-AI module
 * classes (truck / chinook / worker) for spec generalization.
 */
private fun slice4TestDb(): TemplateDb {
    val objects = IniParser.parse(
        """
        Object TestFactory
          Side = Test
          BuildCost = 2000
          BuildTime = 30.0
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          CommandSet = TestFactoryCommandSet
          Body = ActiveBody ModuleTag_01
            MaxHealth = 2000.0
          End
        End
        Object TestSupplyPost
          Side = Test
          BuildCost = 1500
          BuildTime = 10.0
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          CommandSet = TestSupplyPostCommandSet
          Body = ActiveBody ModuleTag_01
            MaxHealth = 2000.0
          End
        End
        Object TestTankA
          Side = Test
          BuildCost = 500
          BuildTime = 5.0
          KindOf = VEHICLE SELECTABLE CAN_ATTACK
          WeaponSet
            Conditions = None
            Weapon = PRIMARY TestGun
          End
          Body = ActiveBody ModuleTag_01
            MaxHealth = 400.0
          End
          Locomotor = SET_NORMAL TestLoco
        End
        Object TestTankB
          Side = Test
          BuildCost = 800
          BuildTime = 5.0
          KindOf = VEHICLE SELECTABLE CAN_ATTACK
          WeaponSet
            Conditions = None
            Weapon = PRIMARY TestGun
          End
          Body = ActiveBody ModuleTag_01
            MaxHealth = 600.0
          End
          Locomotor = SET_NORMAL TestLoco
        End
        Object TestHauler
          Side = Test
          BuildCost = 300
          BuildTime = 2.0
          KindOf = VEHICLE SELECTABLE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 300.0
          End
          Behavior = SupplyTruckAIUpdate ModuleTag_03
            MaxBoxes = 2
            SupplyCenterActionDelay = 400
            SupplyWarehouseActionDelay = 1000
          End
          Locomotor = SET_NORMAL TestTruckLoco
        End
        Object TestChinook
          Side = Test
          BuildCost = 1200
          BuildTime = 10.0
          KindOf = VEHICLE SELECTABLE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 300.0
          End
          Behavior = ChinookAIUpdate ModuleTag_07
            MaxBoxes = 8
            SupplyCenterActionDelay = 2900
            SupplyWarehouseActionDelay = 1200
          End
          Locomotor = SET_NORMAL TestTruckLoco
        End
        Object TestWorker
          Side = Test
          BuildCost = 200
          BuildTime = 3.0
          KindOf = INFANTRY SELECTABLE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 100.0
          End
          Behavior = WorkerAIUpdate ModuleTag_03
            MaxBoxes = 1
            SupplyCenterActionDelay = 150
            SupplyWarehouseActionDelay = 150
          End
          Locomotor = SET_NORMAL TestLoco
        End
        Object SupplyDock
          Side = Civilian
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 1.0
          End
        End
        """.trimIndent()
    )
    val weapons = IniParser.parse(
        """
        Weapon TestGun
          PrimaryDamage = 10.0
          AttackRange = 150.0
          DamageType = ARMOR_PIERCING
          DelayBetweenShots = 1000
          WeaponSpeed = 1000
        End
        """.trimIndent()
    )
    val locos = IniParser.parse(
        """
        Locomotor TestLoco
          Speed = 30
        End
        Locomotor TestTruckLoco
          Speed = 60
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
    val commandSets = IniParser.parse(
        """
        CommandSet TestFactoryCommandSet
          1 = Command_BuildTestTankA
          2 = Command_UpgradeTestThing
          3 = Command_BuildTestTankB
          4 = Command_BuildMissingButton
          5 = Command_BuildGhostUnit
        End
        CommandSet TestSupplyPostCommandSet
          1 = Command_BuildTestHauler
        End
        """.trimIndent()
    )
    val buttons = IniParser.parse(
        """
        CommandButton Command_BuildTestTankA
          Command = UNIT_BUILD
          Object = TestTankA
        End
        CommandButton Command_UpgradeTestThing
          Command = UPGRADE
          Object = TestTankA
        End
        CommandButton Command_BuildTestTankB
          Command = UNIT_BUILD
          Object = TestTankB
        End
        CommandButton Command_BuildTestHauler
          Command = UNIT_BUILD
          Object = TestHauler
        End
        CommandButton Command_BuildGhostUnit
          Command = UNIT_BUILD
          Object = NoSuchTemplate
        End
        """.trimIndent()
    )
    return TemplateDb.fromDocuments(
        listOf(objects), weapons, null, locos, gameData, commandSets, listOf(buttons)
    )
}

private fun testProductionGraphResolution() {
    val db = slice4TestDb()
    // Slot order preserved; UPGRADE button, missing button and the ghost
    // product (Object resolves to nothing) are all dropped.
    Check.eq(
        "graph.factoryProducts",
        listOf("TestTankA", "TestTankB"),
        db.productions.productsOf("TestFactory")
    )
    Check.eq(
        "graph.supplyPostProducts",
        listOf("TestHauler"),
        db.productions.productsOf("TestSupplyPost")
    )
    Check.eq("graph.nonProducer", emptyList<String>(), db.productions.productsOf("TestTankA"))
    Check.eq(
        "graph.factoriesOfTankA",
        listOf("TestFactory"),
        db.productions.factoriesByProduct["TestTankA"]
    )
    Check.eq("graph.commandSetName", "TestFactoryCommandSet", db.objectTemplate("TestFactory")!!.commandSetName)
    // Harvester-AI generalization: all three retail module classes yield
    // a SupplySpec with the shared field schema.
    val truck = db.objectTemplate("TestHauler")!!.supplySpec!!
    Check.eq("graph.truckSpec", listOf(2, 12, 30), listOf(truck.maxBoxes, truck.centerDelayTicks, truck.warehouseDelayTicksPerBox))
    val chinook = db.objectTemplate("TestChinook")!!.supplySpec!!
    Check.eq("graph.chinookSpec", listOf(8, 87, 36), listOf(chinook.maxBoxes, chinook.centerDelayTicks, chinook.warehouseDelayTicksPerBox))
    val worker = db.objectTemplate("TestWorker")!!.supplySpec!!
    Check.eq("graph.workerSpec", listOf(1, 5, 5), listOf(worker.maxBoxes, worker.centerDelayTicks, worker.warehouseDelayTicksPerBox))
    // The resolved catalog the kernel consumes.
    val resolved = db.productions.resolve(db)
    Check.eq(
        "graph.resolvedFactory",
        listOf("TestTankA", "TestTankB"),
        resolved["testfactory"]?.map { it.name }
    )
}

private fun testFactoryProduction() {
    val db = slice4TestDb()
    val sim = Simulation(valuePerSupplyBox = db.valuePerSupplyBox, factoryProducts = db.productions.resolve(db))
    val p = sim.addPlayer("P1", "Test", 2000, 900_000, 900_000)
    val p2 = sim.addPlayer("P2", "Test", 2000, 900_000, 900_000)
    val factoryT = db.objectTemplate("TestFactory")!!
    val tankA = db.objectTemplate("TestTankA")!!
    val tankB = db.objectTemplate("TestTankB")!!
    val hauler = db.objectTemplate("TestHauler")!!
    val factory = sim.spawnStatic(factoryT, 0, 0, p.id)
    val foreignFactory = sim.spawnStatic(factoryT, 500_000, 0, p2.id)

    // Enqueue deducts the full BuildCost at once and logs the factory event.
    Check.isTrue("fac.accepted", sim.enqueueFactoryProduction(p, factory, tankA))
    Check.eq("fac.cashAfterEnqueue", 1500, p.cash) // 2000 - 500
    Check.eq("fac.queueSize", 1, sim.factoryQueueSize(factory))
    Check.isTrue(
        "fac.eventLogged",
        sim.events.any { it is SimEvent.FactoryProduceStart && it.factoryId == factory.id && it.templateName == "TestTankA" }
    )
    // Spawn timing == BuildTime (5.0 s = 150 ticks of queue time).
    sim.run(149)
    Check.eq("fac.notYetSpawned", 0, sim.aliveCombatantsOf(p.id).size)
    sim.step() // tick 150: the unit leaves the factory
    Check.eq("fac.spawned", 1, sim.aliveCombatantsOf(p.id).size)
    val unit = sim.aliveCombatantsOf(p.id).single()
    Check.eq("fac.spawnTemplate", "TestTankA", unit.template.name)
    // No-grid spawn: rally-offset pattern around the factory (idx 0 ->
    // -30 units x), then one tick of movement toward the default rally
    // (no world -> +x standoff = radius 10 (no geometry -> default) + 25).
    Check.isTrue(
        "fac.spawnNearFactory",
        unit.xMilli in -30_000L..-29_000L && unit.yMilli == 0L
    )
    Check.eq("fac.rallyOrder", Order.MoveTo(35_000, 0), unit.order)
    // Unaffordable: rejected, cash untouched, rejection logged.
    Check.isTrue("fac.secondAccepted", sim.enqueueFactoryProduction(p, factory, tankB)) // cash 1500 -> 700
    Check.isTrue("fac.rejectedUnaffordable", !sim.enqueueFactoryProduction(p, factory, tankB))
    Check.eq("fac.cashAfterReject", 700, p.cash)
    Check.isTrue(
        "fac.rejectLogged",
        sim.events.any { it is SimEvent.ProduceRejected && it.templateName == "TestTankB" }
    )
    // Not in this factory's catalog -> invalid, no event, no charge.
    val eventsBefore = sim.events.size
    Check.isTrue("fac.invalidProduct", !sim.enqueueFactoryProduction(p, factory, hauler))
    Check.eq("fac.invalidNoCharge", 700, p.cash)
    Check.eq("fac.invalidNoEvent", eventsBefore, sim.events.size)
    // Another player's factory -> invalid.
    Check.isTrue("fac.foreignFactory", !sim.enqueueFactoryProduction(p, foreignFactory, tankA))
}

private fun testFactoryProductionGridSpawn() {
    val db = slice4TestDb()
    // The factory stands on a STRUCTURE-blocked cell (as a map-derived
    // grid would paint its footprint); the door search must deliver the
    // unit onto a passable neighbour cell.
    val grid = PassabilityGrid.of(7, 7, mapOf((3 to 3) to PassabilityGrid.REASON_STRUCTURE))
    val sim = Simulation(null, grid, db.valuePerSupplyBox, db.productions.resolve(db))
    val p = sim.addPlayer("P1", "Test", 5000, 0, 0)
    val factoryT = db.objectTemplate("TestFactory")!!
    val tankA = db.objectTemplate("TestTankA")!!
    val (fx, fy) = grid.centerOf(3, 3)
    val factory = sim.spawnStatic(factoryT, fx, fy, p.id)
    sim.setFactoryRallyPoint(factory, 5_000, 5_000) // centre of cell (0,0)
    Check.isTrue("facgrid.accepted", sim.enqueueFactoryProduction(p, factory, tankA))
    sim.run(150)
    val unit = sim.aliveCombatantsOf(p.id).single()
    val spawnCell = grid.cellOf(unit.xMilli, unit.yMilli)
    Check.isTrue("facgrid.spawnPassable", grid.isPassable(spawnCell.first, spawnCell.second))
    Check.isTrue("facgrid.spawnNotFactoryCell", spawnCell != (3 to 3))
    Check.eq("facgrid.rallyOrder", Order.MoveTo(5_000, 5_000), unit.order)
    // The unit walks to the rally point and stops there.
    var ticks = 0
    while (unit.order != Order.Idle && ticks < 600) {
        sim.step()
        ticks++
    }
    Check.eq("facgrid.arrivedAtRally", 5_000L to 5_000L, unit.xMilli to unit.yMilli)
}

private fun testAiProductionGate() {
    val db = slice4TestDb()
    // Rich player: one decision fills the army queue to the cap, cycling
    // A, B, A, B through the two combat products.
    val sim = Simulation(valuePerSupplyBox = db.valuePerSupplyBox, factoryProducts = db.productions.resolve(db))
    val rich = sim.addPlayer("Rich", "Test", 10_000, 0, 0)
    val factory = sim.spawnStatic(db.objectTemplate("TestFactory")!!, 0, 0, rich.id)
    val ai = SkirmishAi(sim, decisionIntervalTicks = 1)
    ai.register(rich.id, listOf(factory.id), factory.id)
    ai.act()
    val starts = sim.events.filterIsInstance<SimEvent.FactoryProduceStart>().map { it.templateName }
    Check.eq("ai.gate.cycle", listOf("TestTankA", "TestTankB", "TestTankA", "TestTankB"), starts)
    Check.eq("ai.gate.cash", 10_000 - 2 * 500 - 2 * 800, rich.cash)
    Check.eq("ai.gate.queueCapped", SkirmishAi.ARMY_QUEUE_CAP, sim.factoryQueueSize(factory))

    // Poor player: cash below cheapest + reserve -> nothing is enqueued.
    val sim2 = Simulation(valuePerSupplyBox = db.valuePerSupplyBox, factoryProducts = db.productions.resolve(db))
    val poor = sim2.addPlayer("Poor", "Test", 500 + SkirmishAi.ARMY_RESERVE_CASH - 1, 0, 0)
    val factory2 = sim2.spawnStatic(db.objectTemplate("TestFactory")!!, 0, 0, poor.id)
    val ai2 = SkirmishAi(sim2, decisionIntervalTicks = 1)
    ai2.register(poor.id, listOf(factory2.id), factory2.id)
    ai2.act()
    Check.eq("ai.gate.poorHolds", 0, sim2.events.filterIsInstance<SimEvent.FactoryProduceStart>().size)
    Check.eq("ai.gate.poorCash", 500 + SkirmishAi.ARMY_RESERVE_CASH - 1, poor.cash)
}

private fun testAiEconomyReplacement() {
    val db = slice4TestDb()
    val sim = Simulation(valuePerSupplyBox = db.valuePerSupplyBox, factoryProducts = db.productions.resolve(db))
    val p = sim.addPlayer("P1", "Test", 5000, 0, 0)
    val enemy = sim.addPlayer("P2", "Test", 0, 10_000_000, 0)
    val postT = db.objectTemplate("TestSupplyPost")!!
    val haulerT = db.objectTemplate("TestHauler")!!
    val post = sim.spawnStatic(postT, 0, 0, p.id)
    sim.spawnStatic(db.objectTemplate("SupplyDock")!!, 300_000, 0) // neutral source
    val truck1 = sim.spawnSupplyTruck(haulerT, p, post)
    val truck2 = sim.spawnSupplyTruck(haulerT, p, post)
    val ai = SkirmishAi(sim, decisionIntervalTicks = 1)
    ai.register(p.id, listOf(post.id), post.id)
    ai.act()
    // Fleet at the desired size: no replacement is ordered.
    Check.eq(
        "ai.eco.noReplacementYet",
        0,
        sim.events.filterIsInstance<SimEvent.FactoryProduceStart>().size
    )
    // A killer parked by the dock destroys a hauler working its loop.
    // Geometry: haulers stop ~26 units short of the dock centre (arrival
    // radius), so the killer at (274k, 100k) with range 102k covers the
    // loading point (100k away) but NOT the dock itself (~103.3k away) —
    // otherwise it would kill the source first and strand the fleet.
    sim.spawn(
        simTank("DockKiller", 1_000_000, simWeapon(damageMilli = 500_000, rangeMilli = 102_000), ArmorStats.NONE),
        enemy.id, 274_000, 100_000
    )
    var ticks = 0
    while (truck1.alive && truck2.alive && ticks < 5000) {
        sim.step()
        ticks++
    }
    Check.isTrue("ai.eco.oneHaulerDown", !truck1.alive || !truck2.alive)
    ai.act()
    val replacements = sim.events.filterIsInstance<SimEvent.FactoryProduceStart>()
        .filter { it.templateName == "TestHauler" }
    Check.eq("ai.eco.replacementOrdered", 1, replacements.size)
    // The replacement rolls out after its BuildTime and the AI starts its
    // haul loop at the center on the next decision.
    sim.run(haulerT.buildTimeTicks + 5)
    ai.act()
    val produced = sim.entities.filter {
        it.alive && it.ownerId == p.id && it.template.name == "TestHauler" &&
            it.id != truck1.id && it.id != truck2.id
    }
    Check.eq("ai.eco.replacementSpawned", 1, produced.size)
    Check.isTrue("ai.eco.replacementHauling", produced.single().supplyPhase != null)
}

private fun testAiWaveAndDefense() {
    // Wave: 6 idle combat units launch at the enemy structure; 5 do not.
    val sim = Simulation()
    val p1 = sim.addPlayer("P1", "Test", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Test", 0, 500_000, 0)
    val ai = SkirmishAi(sim, decisionIntervalTicks = 1)
    ai.register(p1.id, emptyList(), -1)
    val enemyBase = sim.spawnStatic(simStructure("EnemyBase", 200_000, null, ArmorStats.NONE), 500_000, 0, p2.id)
    val five = (1..5).map {
        sim.spawn(simTank("T$it", 100_000, simWeapon(), ArmorStats.NONE), p1.id, 0, it * 40_000L)
    }
    ai.act()
    Check.isTrue("ai.wave.belowThreshold", five.all { it.order == Order.Idle })
    val sixth = sim.spawn(simTank("T6", 100_000, simWeapon(), ArmorStats.NONE), p1.id, 0, 240_000)
    ai.act()
    val wave = five + sixth
    Check.isTrue(
        "ai.wave.launchedAtStructure",
        wave.all { it.order == Order.AttackMoveTo(enemyBase.xMilli, enemyBase.yMilli) }
    )

    // Defense: an enemy inside a structure's VisionRange pulls idle
    // defenders onto it; outside the range nothing happens.
    val sim2 = Simulation()
    val q1 = sim2.addPlayer("P1", "Test", 0, 0, 0)
    val q2 = sim2.addPlayer("P2", "Test", 0, 0, 0)
    val ai2 = SkirmishAi(sim2, decisionIntervalTicks = 1)
    ai2.register(q1.id, emptyList(), -1)
    sim2.spawnStatic(simStructure("HomeBase", 200_000, null, ArmorStats.NONE), 0, 0, q1.id) // vision 200k in the fixture
    val d1 = sim2.spawn(simTank("D1", 100_000, simWeapon(), ArmorStats.NONE), q1.id, 50_000, 0)
    val d2 = sim2.spawn(simTank("D2", 100_000, simWeapon(), ArmorStats.NONE), q1.id, 60_000, 0)
    val raider = sim2.spawn(simTank("Raider", 100_000, simWeapon(), ArmorStats.NONE), q2.id, 150_000, 0)
    ai2.act()
    Check.eq("ai.defense.orders", Order.AttackMoveTo(150_000, 0), d1.order)
    Check.eq("ai.defense.orders2", Order.AttackMoveTo(150_000, 0), d2.order)
    // Move the raider out of vision range: fresh defenders stay idle.
    val sim3 = Simulation()
    val r1 = sim3.addPlayer("P1", "Test", 0, 0, 0)
    val r2 = sim3.addPlayer("P2", "Test", 0, 0, 0)
    val ai3 = SkirmishAi(sim3, decisionIntervalTicks = 1)
    ai3.register(r1.id, emptyList(), -1)
    sim3.spawnStatic(simStructure("HomeBase", 200_000, null, ArmorStats.NONE), 0, 0, r1.id)
    val e1 = sim3.spawn(simTank("D1", 100_000, simWeapon(), ArmorStats.NONE), r1.id, 50_000, 0)
    sim3.spawn(simTank("Raider", 100_000, simWeapon(), ArmorStats.NONE), r2.id, 250_000, 0)
    ai3.act()
    Check.eq("ai.defense.outOfRangeIdle", Order.Idle, e1.order)
    Check.isTrue("ai.defense.raiderUntouched", raider.alive)
}

private fun testAiElimination() {
    val sim = Simulation()
    val pa = sim.addPlayer("PA", "Test", 0, 0, 0)
    val pb = sim.addPlayer("PB", "Test", 0, 200_000, 0)
    val ai = SkirmishAi(sim, decisionIntervalTicks = 1)
    ai.register(pa.id, emptyList(), -1)
    ai.register(pb.id, emptyList(), -1)
    sim.spawnStatic(simStructure("BaseA", 200_000, null, ArmorStats.NONE), 0, 0, pa.id)
    val baseB = sim.spawnStatic(simStructure("BaseB", 50_000, null, ArmorStats.NONE), 200_000, 0, pb.id)
    sim.spawn(
        simTank("Siege", 100_000, simWeapon(damageMilli = 60_000, rangeMilli = 300_000), ArmorStats.NONE),
        pa.id, 100_000, 0
    )
    ai.act()
    // Both sides still hold a structure: nobody is eliminated.
    Check.isTrue("ai.elim.noneYet", !sim.isEliminated(pa.id) && !sim.isEliminated(pb.id))
    Check.eq("ai.elim.noWinnerYet", null, ai.winner())
    var ticks = 0
    while (baseB.alive && ticks < 100) {
        sim.step()
        ticks++
    }
    Check.isTrue("ai.elim.baseBDestroyed", !baseB.alive)
    ai.act()
    Check.isTrue("ai.elim.marked", sim.isEliminated(pb.id))
    Check.isTrue(
        "ai.elim.eventLogged",
        sim.events.any { it is SimEvent.Eliminated && it.playerId == pb.id }
    )
    Check.eq("ai.elim.winner", pa.id, ai.winner())
    // Idempotent: a second act() announces nothing new.
    val elimEvents = sim.events.filterIsInstance<SimEvent.Eliminated>().size
    ai.act()
    Check.eq("ai.elim.idempotent", elimEvents, sim.events.filterIsInstance<SimEvent.Eliminated>().size)
}

