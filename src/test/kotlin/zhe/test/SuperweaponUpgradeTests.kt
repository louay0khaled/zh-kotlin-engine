package zhe.test

import zhe.ini.IniParser
import zhe.sim.ArmorStats
import zhe.sim.ObjectTemplate
import zhe.sim.PowerModel
import zhe.sim.ResearchGraph
import zhe.sim.ResearchOption
import zhe.sim.ResearchScope
import zhe.sim.SimEvent
import zhe.sim.Simulation
import zhe.sim.SkirmishAi
import zhe.sim.SuperweaponKind
import zhe.sim.SuperweaponSpec
import zhe.sim.TemplateDb
import zhe.sim.UpgradeStats
import zhe.sim.WeaponStats

/**
 * Stage 4 slice 20 — superweapons + upgrades. Parse-level tests run
 * the real INI chain over small synthetic documents (the same
 * shapes the retail files carry, values chosen for exact
 * arithmetic); kernel tests construct templates directly.
 */
fun testSlice20() {
    testSlice20ParseScud()
    testSlice20ParseParticle()
    testSlice20ParseNuke()
    testSlice20ParseResearch()
    testSlice20NukeCycle()
    testSlice20LowPowerPause()
    testSlice20ScudImpacts()
    testSlice20ParticlePulses()
    testSlice20ResearchKernel()
    testSlice20AiOptIn()
}

// ------------------------------------------------------------ parse level

private fun testSlice20ParseScud() {
    val objects = IniParser.parse(
        """
        Object TestScud
          Side = Tst
          BuildCost = 5000
          BuildTime = 60.0
          KindOf = STRUCTURE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 1000.0
          End
          WeaponSet
            Conditions = None
            Weapon = PRIMARY TestStormWeapon
          End
          Behavior = OCLSpecialPower ModuleTag_10
            SpecialPowerTemplate = SuperweaponTestStorm
            OCL = SUPERWEAPON_TestStorm
          End
        End
        Object TestStormMissile
          Side = Tst
          KindOf = VEHICLE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 50.0
          End
          Behavior = FireWeaponWhenDeadBehavior ModuleTag_08
            DeathWeapon = TestBoomWeapon
            StartsActive = Yes
          End
        End
        """.trimIndent()
    )
    val weapons = IniParser.parse(
        """
        Weapon TestStormWeapon
          PrimaryDamage = 0
          DamageType = EXPLOSION
          WeaponSpeed = 99999
          ProjectileObject = TestStormMissile
          DelayBetweenShots = Min:100 Max:300
          PreAttackDelay = 2000
          ScatterTargetScalar = 100
          ScatterTarget = X: 0.500 Y:-0.500
          ScatterTarget = X: 0.000 Y: 0.250
        End
        Weapon TestBoomWeapon
          PrimaryDamage = 250.0
          PrimaryDamageRadius = 40.0
          DamageType = EXPLOSION
        End
        """.trimIndent()
    )
    val powers = IniParser.parse(
        """
        SpecialPower SuperweaponTestStorm
          ReloadTime = 90000
        End
        """.trimIndent()
    )
    val ocl = IniParser.parse(
        """
        ObjectCreationList SUPERWEAPON_TestStorm
          Attack
            WeaponSlot = PRIMARY
            NumberOfShots = 2
          End
        End
        """.trimIndent()
    )
    val db = TemplateDb.fromDocuments(
        listOf(objects), weapons, null, null, null,
        specialPowerDoc = powers, objectCreationListDoc = ocl
    )
    val spec = db.objectTemplate("TestScud")?.superweapon
    Check.isTrue("swparse.scud.resolved", spec != null)
    spec!!
    Check.eq("swparse.scud.kind", SuperweaponKind.SCUD_STORM, spec.kind)
    Check.eq("swparse.scud.reloadTicks", 2700, spec.reloadTicks)
    Check.eq("swparse.scud.damage", 250_000L, spec.damagePerPulseMilli)
    Check.eq("swparse.scud.radius", 40_000L, spec.payloadRadiusMilli)
    Check.eq("swparse.scud.type", "EXPLOSION", spec.damageType)
    Check.eq("swparse.scud.shots", 2, spec.projectiles)
    Check.eq("swparse.scud.firstDelay", 60, spec.firstDelayTicks)
    Check.eq("swparse.scud.between", 6, spec.delayBetweenTicks)
    Check.eq(
        "swparse.scud.offsets",
        listOf(50_000L to -50_000L, 0L to 25_000L),
        spec.scatterOffsetsMilli
    )
}

private fun testSlice20ParseParticle() {
    val objects = IniParser.parse(
        """
        Object TestBeam
          Side = Tst
          BuildCost = 5000
          BuildTime = 60.0
          KindOf = STRUCTURE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 1000.0
          End
          Behavior = ParticleUplinkCannonUpdate ModuleTag_12
            SpecialPowerTemplate = SuperweaponTestBeam
            TotalFiringTime = 1000
            DamagePerSecond = 100
            TotalDamagePulses = 10
            DamageType = PARTICLE_BEAM
            DamageRadiusScalar = 2.0
            DamagePulseRemnantObjectName = TestRemnant
          End
        End
        Object TestRemnant
          Side = Tst
          KindOf = STRUCTURE IMMOBILE
          Body = ImmortalBody ModuleTag_01
            MaxHealth = 50.0
          End
          Behavior = FireWeaponUpdate ModuleTag_02
            Weapon = TestRemnantWeapon
          End
        End
        """.trimIndent()
    )
    val weapons = IniParser.parse(
        """
        Weapon TestRemnantWeapon
          PrimaryDamage = 15.0
          PrimaryDamageRadius = 20.0
          DamageType = PARTICLE_BEAM
        End
        """.trimIndent()
    )
    val powers = IniParser.parse(
        """
        SpecialPower SuperweaponTestBeam
          ReloadTime = 60000
        End
        """.trimIndent()
    )
    val db = TemplateDb.fromDocuments(
        listOf(objects), weapons, null, null, null, specialPowerDoc = powers
    )
    val spec = db.objectTemplate("TestBeam")?.superweapon
    Check.isTrue("swparse.beam.resolved", spec != null)
    spec!!
    Check.eq("swparse.beam.kind", SuperweaponKind.PARTICLE_BEAM, spec.kind)
    Check.eq("swparse.beam.reloadTicks", 1800, spec.reloadTicks)
    // 100 damage/sec over 10 pulses in 1 s = 10 per pulse.
    Check.eq("swparse.beam.perPulse", 10_000L, spec.damagePerPulseMilli)
    // Remnant radius 20 x scalar 2.0 = 40.
    Check.eq("swparse.beam.radius", 40_000L, spec.payloadRadiusMilli)
    Check.eq("swparse.beam.pulses", 10, spec.pulses)
    Check.eq("swparse.beam.duration", 30, spec.firingDurationTicks)
}

private fun testSlice20ParseNuke() {
    val objects = IniParser.parse(
        """
        Object TestNuke
          Side = Tst
          BuildCost = 5000
          BuildTime = 60.0
          KindOf = STRUCTURE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 1000.0
          End
          Behavior = OCLSpecialPower ModuleTag_07
            SpecialPowerTemplate = SuperweaponTestNuke
            OCL = SUPERWEAPON_TestNuke
          End
        End
        Object TestNukeMissile
          Side = Tst
          KindOf = VEHICLE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 50.0
          End
          Behavior = NeutronMissileUpdate ModuleTag_03
            SpecialSpeedTime = 1000
          End
          Behavior = NeutronMissileSlowDeathBehavior ModuleTag_06
            Blast1Enabled = Yes
            Blast1Delay = 100
            Blast1InnerRadius = 60.0
            Blast1OuterRadius = 60.0
            Blast1MaxDamage = 0.0
            Blast1MinDamage = 0.0
            Blast2Enabled = Yes
            Blast2Delay = 500
            Blast2InnerRadius = 10.0
            Blast2OuterRadius = 50.0
            Blast2MaxDamage = 900.0
            Blast2MinDamage = 100.0
          End
        End
        """.trimIndent()
    )
    val weapons = IniParser.parse(
        """
        Weapon TestNukeWeapon
          PrimaryDamage = 0
          DamageType = RADIATION
          WeaponSpeed = 99999
          ProjectileObject = TestNukeMissile
        End
        """.trimIndent()
    )
    val powers = IniParser.parse(
        """
        SpecialPower SuperweaponTestNuke
          ReloadTime = 120000
        End
        """.trimIndent()
    )
    val ocl = IniParser.parse(
        """
        ObjectCreationList SUPERWEAPON_TestNuke
          FireWeapon
            Weapon = TestNukeWeapon
          End
        End
        """.trimIndent()
    )
    val db = TemplateDb.fromDocuments(
        listOf(objects), weapons, null, null, null,
        specialPowerDoc = powers, objectCreationListDoc = ocl
    )
    val spec = db.objectTemplate("TestNuke")?.superweapon
    Check.isTrue("swparse.nuke.resolved", spec != null)
    spec!!
    Check.eq("swparse.nuke.kind", SuperweaponKind.NUKE, spec.kind)
    Check.eq("swparse.nuke.reloadTicks", 3600, spec.reloadTicks)
    Check.eq("swparse.nuke.damage", 900_000L, spec.damagePerPulseMilli)
    Check.eq("swparse.nuke.radius", 50_000L, spec.payloadRadiusMilli)
    Check.eq("swparse.nuke.inner", 10_000L, spec.falloffInnerRadiusMilli)
    Check.eq("swparse.nuke.min", 100_000L, spec.falloffMinDamageMilli)
    // Flight 1000 ms + ring delay 500 ms = 1500 ms = 45 ticks.
    Check.eq("swparse.nuke.firstDelay", 45, spec.firstDelayTicks)
    Check.eq("swparse.nuke.type", "RADIATION", spec.damageType)
}

private fun testSlice20ParseResearch() {
    val objects = IniParser.parse(
        """
        Object TestFactory
          Side = Tst
          BuildCost = 200
          BuildTime = 2.0
          KindOf = STRUCTURE IMMOBILE FS_FACTORY
          CommandSet = SetA
          Body = ActiveBody ModuleTag_01
            MaxHealth = 800.0
          End
          Behavior = CommandSetUpgrade ModuleTag_25
            CommandSet = SetB
            TriggeredBy = Upgrade_TestSwap
          End
        End
        Object TestPlant
          Side = Tst
          BuildCost = 100
          BuildTime = 1.0
          EnergyProduction = 5
          EnergyBonus = 5
          KindOf = STRUCTURE IMMOBILE FS_POWER
          CommandSet = SetA
          Body = ActiveBody ModuleTag_01
            MaxHealth = 400.0
          End
          Behavior = PowerPlantUpgrade ModuleTag_03
            TriggeredBy = Upgrade_TestObj
          End
        End
        Object TestTank
          Side = Tst
          BuildCost = 500
          BuildTime = 5.0
          KindOf = VEHICLE CAN_ATTACK
          Body = ActiveBody ModuleTag_01
            MaxHealth = 400.0
          End
        End
        Object TestTankB
          Side = Tst
          BuildCost = 700
          BuildTime = 5.0
          KindOf = VEHICLE CAN_ATTACK
          Body = ActiveBody ModuleTag_01
            MaxHealth = 400.0
          End
        End
        """.trimIndent()
    )
    val sets = IniParser.parse(
        """
        CommandSet SetA
          1 = BtnTank
          2 = BtnUpgObj
          3 = BtnUpgPlayer
          4 = BtnUpgSwap
        End
        CommandSet SetB
          1 = BtnTank
          2 = BtnTankB
        End
        """.trimIndent()
    )
    val buttons = IniParser.parse(
        """
        CommandButton BtnTank
          Command = UNIT_BUILD
          Object = TestTank
        End
        CommandButton BtnTankB
          Command = UNIT_BUILD
          Object = TestTankB
        End
        CommandButton BtnUpgObj
          Command = OBJECT_UPGRADE
          Upgrade = Upgrade_TestObj
        End
        CommandButton BtnUpgPlayer
          Command = PLAYER_UPGRADE
          Upgrade = Upgrade_TestPlayer
        End
        CommandButton BtnUpgSwap
          Command = PLAYER_UPGRADE
          Upgrade = Upgrade_TestSwap
        End
        """.trimIndent()
    )
    val upgrades = IniParser.parse(
        """
        Upgrade Upgrade_TestObj
          Type = OBJECT
          BuildCost = 500
          BuildTime = 30.0
        End
        Upgrade Upgrade_TestPlayer
          BuildCost = 300
          BuildTime = 10.0
        End
        Upgrade Upgrade_TestSwap
          BuildCost = 100
          BuildTime = 5.0
        End
        """.trimIndent()
    )
    val db = TemplateDb.fromDocuments(
        listOf(objects), null, null, null, null,
        commandSetDoc = sets, commandButtonDocs = listOf(buttons), upgradeDoc = upgrades
    )
    val r = db.research
    Check.eq("rsparse.catalog", 3, r.upgrades.size)
    Check.eq("rsparse.obj.cost", 500, r.upgrade("Upgrade_TestObj")?.buildCost)
    Check.eq("rsparse.obj.time", 900, r.upgrade("Upgrade_TestObj")?.buildTimeTicks)
    Check.eq("rsparse.obj.type", "OBJECT", r.upgrade("Upgrade_TestObj")?.declaredType)
    Check.eq("rsparse.player.type", null, r.upgrade("Upgrade_TestPlayer")?.declaredType)
    Check.eq(
        "rsparse.setA.products", listOf("TestTank"), r.productsOf("SetA")
    )
    Check.eq(
        "rsparse.setA.options",
        listOf(
            "Upgrade_TestObj" to ResearchScope.OBJECT,
            "Upgrade_TestPlayer" to ResearchScope.PLAYER,
            "Upgrade_TestSwap" to ResearchScope.PLAYER
        ),
        r.researchOptionsOf("SetA").map { it.upgradeName to it.scope }
    )
    Check.eq("rsparse.setB.products", listOf("TestTank", "TestTankB"), r.productsOf("SetB"))
    Check.eq("rsparse.baseSet", "seta", r.effectiveSetName("TestFactory", emptySet(), emptySet()))
    Check.eq(
        "rsparse.swappedSet", "setb",
        r.effectiveSetName("TestFactory", emptySet(), setOf("upgrade_testswap"))
    )
    Check.eq(
        "rsparse.plantLink", "Upgrade_TestObj",
        db.objectTemplate("TestPlant")?.energyUpgradeName
    )
}

// ------------------------------------------------------------ kernel level

private fun swTemplate(
    name: String,
    spec: SuperweaponSpec?,
    energy: Int = 0,
    hpMilli: Long = 5_000_000
) = ObjectTemplate(
    name = name, side = "Tst", buildCost = 5000, buildTimeTicks = 1800,
    energyProduction = energy,
    maxHealthMilli = hpMilli, kindOf = setOf("STRUCTURE", "IMMOBILE"),
    weaponName = null, weapon = null,
    armorName = "None", armor = ArmorStats.NONE,
    locomotorName = null, speedMilliPerSec = 0,
    visionRangeMilli = 200_000, geometryMajorRadiusMilli = 30_000,
    superweapon = spec
)

private fun plainStructure(name: String, hpMilli: Long, energy: Int = 0) =
    swTemplate(name, null, energy, hpMilli)

private fun nukeSpec(reload: Int = 90, firstDelay: Int = 3) = SuperweaponSpec(
    kind = SuperweaponKind.NUKE, powerName = "SuperweaponTestNuke",
    reloadTicks = reload, damageType = "RADIATION",
    damagePerPulseMilli = 900_000, payloadRadiusMilli = 50_000,
    firstDelayTicks = firstDelay,
    falloffInnerRadiusMilli = 10_000, falloffMinDamageMilli = 100_000
)

private fun testSlice20NukeCycle() {
    val sim = Simulation(powerModel = PowerModel.RETAIL)
    val p1 = sim.addPlayer("P1", "Tst", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Tst", 0, 0, 0)
    sim.spawnStatic(plainStructure("Plant", 1_000_000, energy = 20), 0, 0, p1.id)
    val silo = sim.spawnStatic(swTemplate("Silo", nukeSpec(), energy = -10), 100_000, 0, p1.id)
    val victim = sim.spawnStatic(plainStructure("Victim", 2_000_000), 500_000, 0, p2.id)
    Check.isTrue("sw.fireBeforeReady", !sim.fireSuperweapon(p1, silo, 500_000, 0))
    sim.run(89)
    Check.isTrue("sw.notReadyAt89", !sim.superweaponReady(silo))
    sim.run(1)
    Check.isTrue("sw.readyAt90", sim.superweaponReady(silo))
    Check.isTrue(
        "sw.chargedEvent",
        sim.events.any { it is SimEvent.SuperweaponCharged && it.structureId == silo.id }
    )
    Check.isTrue("sw.fire", sim.fireSuperweapon(p1, silo, 500_000, 0))
    Check.eq("sw.chargeReset", 0, silo.swChargeTicks)
    Check.isTrue(
        "sw.launchedEvent",
        sim.events.any { it is SimEvent.SuperweaponLaunched && it.structureId == silo.id }
    )
    sim.run(2)
    Check.eq("sw.victimBeforeImpact", 2_000_000L, victim.healthMilli)
    sim.run(1)
    // Centre hit: distance 0 <= inner radius -> full 900.
    Check.eq("sw.victimAfterImpact", 1_100_000L, victim.healthMilli)
}

private fun testSlice20LowPowerPause() {
    val sim = Simulation(powerModel = PowerModel.RETAIL)
    val p1 = sim.addPlayer("P1", "Tst", 0, 0, 0)
    val silo = sim.spawnStatic(swTemplate("Silo", nukeSpec(), energy = -10), 0, 0, p1.id)
    sim.run(200)
    Check.eq("swpause.chargeStays0", 0, silo.swChargeTicks)
    Check.isTrue("swpause.neverReady", !sim.superweaponReady(silo))
    sim.spawnStatic(plainStructure("Plant", 1_000_000, energy = 20), 200_000, 0, p1.id)
    sim.run(90)
    Check.isTrue("swpause.chargesWhenPowered", sim.superweaponReady(silo))
}

private fun testSlice20ScudImpacts() {
    val spec = SuperweaponSpec(
        kind = SuperweaponKind.SCUD_STORM, powerName = "SuperweaponTestStorm",
        reloadTicks = 30, damageType = "EXPLOSION",
        damagePerPulseMilli = 100_000, payloadRadiusMilli = 20_000,
        projectiles = 3, firstDelayTicks = 2, delayBetweenTicks = 2,
        scatterOffsetsMilli = listOf(0L to 0L, 30_000L to 0L, -30_000L to 0L)
    )
    val sim = Simulation()
    val p1 = sim.addPlayer("P1", "Tst", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Tst", 0, 0, 0)
    val storm = sim.spawnStatic(swTemplate("Storm", spec), 0, 0, p1.id)
    val v1 = sim.spawnStatic(plainStructure("V1", 1_000_000), 500_000, 0, p2.id)
    val v2 = sim.spawnStatic(plainStructure("V2", 1_000_000), 530_000, 0, p2.id)
    val v3 = sim.spawnStatic(plainStructure("V3", 1_000_000), 470_000, 0, p2.id)
    sim.run(30)
    Check.isTrue("scud.ready", sim.superweaponReady(storm))
    Check.isTrue("scud.fire", sim.fireSuperweapon(p1, storm, 500_000, 0))
    sim.run(10)
    // Each victim sits at the centre of exactly one impact (impacts
    // are 30 apart, radius 20: no cross-splash) -> exactly 100 each.
    Check.eq("scud.v1", 900_000L, v1.healthMilli)
    Check.eq("scud.v2", 900_000L, v2.healthMilli)
    Check.eq("scud.v3", 900_000L, v3.healthMilli)
}

private fun testSlice20ParticlePulses() {
    val spec = SuperweaponSpec(
        kind = SuperweaponKind.PARTICLE_BEAM, powerName = "SuperweaponTestBeam",
        reloadTicks = 30, damageType = "PARTICLE_BEAM",
        damagePerPulseMilli = 50_000, payloadRadiusMilli = 30_000,
        pulses = 4, firingDurationTicks = 40
    )
    val sim = Simulation()
    val p1 = sim.addPlayer("P1", "Tst", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Tst", 0, 0, 0)
    val beam = sim.spawnStatic(swTemplate("Beam", spec), 0, 0, p1.id)
    val victim = sim.spawnStatic(plainStructure("Victim", 5_000_000), 500_000, 0, p2.id)
    sim.run(30)
    Check.isTrue("beam.fire", sim.fireSuperweapon(p1, beam, 500_000, 0))
    sim.run(60)
    val hits = sim.events.filterIsInstance<SimEvent.Damage>().filter { it.targetId == victim.id }
    Check.eq("beam.pulseCount", 4, hits.size)
    Check.eq("beam.totalDamage", 200_000L, 5_000_000L - victim.healthMilli)
    val ticks = hits.map { it.tick }.distinct()
    Check.eq("beam.pulsesSpread", 4, ticks.size)
}

private fun researchFixture(): Triple<ResearchGraph, Map<String, ObjectTemplate>, ObjectTemplate> {
    val tank = ObjectTemplate(
        name = "TestTank", side = "Tst", buildCost = 500, buildTimeTicks = 150,
        maxHealthMilli = 400_000, kindOf = setOf("VEHICLE"),
        weaponName = null, weapon = null, armorName = "None", armor = ArmorStats.NONE,
        locomotorName = "Loco", speedMilliPerSec = 30_000,
        visionRangeMilli = 150_000, geometryMajorRadiusMilli = 15_000
    )
    val tankB = tank.copy(name = "TestTankB", buildCost = 700)
    val factory = ObjectTemplate(
        name = "TestFactory", side = "Tst", buildCost = 200, buildTimeTicks = 60,
        maxHealthMilli = 800_000, kindOf = setOf("STRUCTURE", "IMMOBILE"),
        weaponName = null, weapon = null, armorName = "None", armor = ArmorStats.NONE,
        locomotorName = null, speedMilliPerSec = 0,
        visionRangeMilli = 200_000, geometryMajorRadiusMilli = 30_000,
        commandSetName = "SetA"
    )
    val graph = ResearchGraph(
        upgrades = mapOf(
            "upgrade_testplayer" to UpgradeStats("Upgrade_TestPlayer", "PLAYER", 300, 10),
            "upgrade_testobj" to UpgradeStats("Upgrade_TestObj", "OBJECT", 500, 30),
            "upgrade_testswap" to UpgradeStats("Upgrade_TestSwap", "PLAYER", 100, 5)
        ),
        contentsBySet = mapOf(
            "seta" to (listOf("TestTank") to listOf(
                ResearchOption("Upgrade_TestObj", ResearchScope.OBJECT),
                ResearchOption("Upgrade_TestPlayer", ResearchScope.PLAYER),
                ResearchOption("Upgrade_TestSwap", ResearchScope.PLAYER)
            )),
            "setb" to (listOf("TestTank", "TestTankB") to emptyList())
        ),
        swapsByObject = mapOf("testfactory" to listOf("Upgrade_TestSwap" to "setb")),
        baseSetByObject = mapOf("testfactory" to "seta", "testplant" to "seta")
    )
    val index = mapOf(
        "testtank" to tank, "testtankb" to tankB, "testfactory" to factory
    )
    return Triple(graph, index, factory)
}

private fun testSlice20ResearchKernel() {
    val (graph, index, factoryT) = researchFixture()
    val tank = index.getValue("testtank")
    val sim = Simulation(
        factoryProducts = mapOf("testfactory" to listOf(tank)),
        researchGraph = graph, templateIndex = index
    )
    val p1 = sim.addPlayer("P1", "Tst", 1000, 0, 0)
    val factory = sim.spawnStatic(factoryT, 0, 0, p1.id)
    Check.eq("rs.productsBefore", listOf("TestTank"), sim.productsOf(factory).map { it.name })
    Check.eq("rs.options", 3, sim.researchOptions(factory).size)
    Check.isTrue("rs.unknownRejected", !sim.enqueueResearch(p1, factory, "Upgrade_Nope"))
    Check.isTrue("rs.enqueuePlayer", sim.enqueueResearch(p1, factory, "Upgrade_TestPlayer"))
    Check.eq("rs.cashAfter", 700, p1.cash)
    Check.isTrue("rs.duplicateQueued", !sim.enqueueResearch(p1, factory, "Upgrade_TestPlayer"))
    sim.run(10)
    Check.isTrue(
        "rs.completedEvent",
        sim.events.any { it is SimEvent.ResearchCompleted && it.upgradeName == "Upgrade_TestPlayer" }
    )
    Check.isTrue("rs.playerSet", "upgrade_testplayer" in p1.researchedUpgrades)
    Check.isTrue("rs.duplicateDone", !sim.enqueueResearch(p1, factory, "Upgrade_TestPlayer"))
    // The swap: researching Upgrade_TestSwap switches the factory's
    // effective set to SetB — its products change for real.
    Check.isTrue("rs.enqueueSwap", sim.enqueueResearch(p1, factory, "Upgrade_TestSwap"))
    sim.run(5)
    Check.eq(
        "rs.productsAfterSwap", listOf("TestTank", "TestTankB"),
        sim.productsOf(factory).map { it.name }
    )
    // EnergyBonus: the plant researches Upgrade_TestObj on itself.
    val plantT = ObjectTemplate(
        name = "TestPlant", side = "Tst", buildCost = 100, buildTimeTicks = 30,
        energyProduction = 5, energyBonus = 5,
        maxHealthMilli = 400_000, kindOf = setOf("STRUCTURE", "IMMOBILE"),
        weaponName = null, weapon = null, armorName = "None", armor = ArmorStats.NONE,
        locomotorName = null, speedMilliPerSec = 0,
        visionRangeMilli = 200_000, geometryMajorRadiusMilli = 22_000,
        commandSetName = "SetA", energyUpgradeName = "Upgrade_TestObj"
    )
    val plant = sim.spawnStatic(plantT, 300_000, 0, p1.id)
    Check.eq("rs.powerBefore", 5, sim.powerState(p1.id).produced)
    Check.isTrue("rs.enqueueObj", sim.enqueueResearch(p1, plant, "Upgrade_TestObj"))
    sim.run(30)
    Check.isTrue("rs.plantHasObj", "upgrade_testobj" in plant.objectUpgrades)
    Check.eq("rs.powerAfter", 10, sim.powerState(p1.id).produced)
    Check.isTrue("rs.objDuplicate", !sim.enqueueResearch(p1, plant, "Upgrade_TestObj"))
    // Unaffordable: a fresh player cannot start the 500-cost OBJECT
    // research on a 100-cash budget, and the rejection is logged.
    val p2 = sim.addPlayer("P2", "Tst", 100, 0, 0)
    val factory2 = sim.spawnStatic(factoryT, 600_000, 0, p2.id)
    Check.isTrue("rs.unaffordable", !sim.enqueueResearch(p2, factory2, "Upgrade_TestObj"))
    Check.isTrue(
        "rs.rejectedEvent",
        sim.events.any { it is SimEvent.ProduceRejected && it.playerId == p2.id }
    )
}

private fun testSlice20AiOptIn() {
    val (graph, index, factoryT) = researchFixture()
    val tank = index.getValue("testtank")
    val sim = Simulation(
        factoryProducts = mapOf("testfactory" to listOf(tank)),
        researchGraph = graph, templateIndex = index
    )
    val p1 = sim.addPlayer("P1", "Tst", 5000, 0, 0)
    val p2 = sim.addPlayer("P2", "Tst", 5000, 0, 0)
    val cc = sim.spawnStatic(factoryT, 0, 0, p1.id)
    val silo = sim.spawnStatic(swTemplate("Silo", nukeSpec(reload = 30), energy = 0), 100_000, 0, p1.id)
    val enemyCc = sim.spawnStatic(plainStructure("EnemyCC", 5_000_000), 900_000, 0, p2.id)
    val ai = SkirmishAi(sim)
    ai.registerBuilder(
        p1.id, cc.id, factoryT, emptyList(), null,
        superweaponTemplate = silo.template, researchList = listOf("Upgrade_TestPlayer")
    )
    // The enemy must be registered for elimination bookkeeping; a
    // plain registration with no factories is enough.
    ai.register(p2.id, emptyList(), -1)
    var launched = false
    var researchStarted = false
    for (i in 1..600) {
        sim.step()
        ai.act()
        if (sim.events.any { it is SimEvent.SuperweaponLaunched }) launched = true
        if (sim.events.any { it is SimEvent.ResearchStarted }) researchStarted = true
        if (launched && researchStarted) break
    }
    Check.isTrue("ai.firesSuperweapon", launched)
    Check.isTrue("ai.researches", researchStarted)
    sim.run(10) // let any in-flight impact land
    Check.isTrue("ai.targetWasEnemyCc", enemyCc.healthMilli < 5_000_000L)
}
