package zhe.test

import zhe.game.GameSession
import zhe.ini.IniParser
import zhe.map.ZhMap
import zhe.sim.Entity
import zhe.sim.Order
import zhe.sim.PassabilityGrid
import zhe.sim.PowerModel
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.Simulation
import zhe.sim.SkirmishAi
import zhe.sim.TemplateDb

/**
 * Stage-4 slice 17 — construction + power, over synthetic two-faction
 * data (a power-using "Pwr" faction and a Side=GLA faction, mirroring
 * the measured retail shapes). The real-data proofs live in
 * probe-src/BuildProbe.kt (AI builds from scratch on Tundra, digest
 * x2) and the slice-17 census in the README; these tests pin the
 * kernel/session semantics exactly: template parsing of the new
 * fields, placement validation, the construction lifecycle (dozer
 * stays / GLA worker initiates), cancel refunds, repair rates, power
 * accounting, both low-power effects, and a full builder-AI match.
 */
fun testConstruction() {
    testConstructionTemplateData()
    testPlacementValidation()
    testConstructionLifecycle()
    testConstructionGlaSelfBuild()
    testConstructionCancelRefund()
    testConstructionBuilderDeathResume()
    testPowerAccounting()
    testLowPowerProductionSlowdown()
    testLowPowerDefenseShutdown()
    testRepair()
    testAiBuildsFromScratch()
    testGameSessionConstruction()
}

// ---------------------------------------------------------------- DB

private fun constructionTestDb(): TemplateDb {
    val objects = IniParser.parse(
        """
        Object PwrCC
          Side = Pwr
          BuildCost = 2000
          BuildTime = 45.0
          KindOf = STRUCTURE SELECTABLE IMMOBILE COMMANDCENTER FS_FACTORY
          CommandSet = PwrCCCommandSet
          Geometry = BOX
          GeometryMajorRadius = 60.0
          GeometryMinorRadius = 70.0
          VisionRange = 200.0
          Body = ActiveBody ModuleTag_01
            MaxHealth = 800.0
          End
        End
        Object PwrDozer
          Side = Pwr
          BuildCost = 1000
          BuildTime = 5.0
          KindOf = VEHICLE SELECTABLE DOZER
          CommandSet = PwrDozerCommandSet
          GeometryMajorRadius = 15.0
          Body = ActiveBody ModuleTag_01
            MaxHealth = 300.0
          End
          Behavior = DozerAIUpdate ModuleTag_03
            RepairHealthPercentPerSecond = 2%
          End
          Locomotor = SET_NORMAL TestLoco
        End
        Object PwrPlant
          Side = Pwr
          BuildCost = 100
          BuildTime = 1.0
          EnergyProduction = 5
          EnergyBonus = 5
          KindOf = STRUCTURE SELECTABLE IMMOBILE FS_POWER
          Geometry = BOX
          GeometryMajorRadius = 22.0
          GeometryMinorRadius = 30.0
          VisionRange = 200.0
          Body = ActiveBody ModuleTag_01
            MaxHealth = 400.0
          End
        End
        Object PwrSupply
          Side = Pwr
          BuildCost = 200
          BuildTime = 1.0
          EnergyProduction = -1
          KindOf = STRUCTURE SELECTABLE IMMOBILE CASH_GENERATOR CANNOT_BUILD_NEAR_SUPPLIES FS_SUPPLY_CENTER
          GeometryMajorRadius = 44.0
          VisionRange = 200.0
          Body = ActiveBody ModuleTag_01
            MaxHealth = 600.0
          End
        End
        Object PwrFactory
          Side = Pwr
          BuildCost = 200
          BuildTime = 2.0
          EnergyProduction = -1
          KindOf = STRUCTURE SELECTABLE IMMOBILE FS_FACTORY
          CommandSet = PwrFactoryCommandSet
          GeometryMajorRadius = 53.0
          VisionRange = 200.0
          Body = ActiveBody ModuleTag_01
            MaxHealth = 800.0
          End
        End
        Object PwrDefense
          Side = Pwr
          BuildCost = 150
          BuildTime = 1.0
          EnergyProduction = -3
          KindOf = STRUCTURE SELECTABLE IMMOBILE POWERED FS_BASE_DEFENSE CAN_ATTACK
          GeometryMajorRadius = 12.0
          VisionRange = 200.0
          WeaponSet
            Conditions = None
            Weapon = PRIMARY TestGun
          End
          Body = ActiveBody ModuleTag_01
            MaxHealth = 400.0
          End
        End
        Object PwrTank
          Side = Pwr
          BuildCost = 500
          BuildTime = 5.0
          KindOf = VEHICLE SELECTABLE CAN_ATTACK
          GeometryMajorRadius = 15.0
          WeaponSet
            Conditions = None
            Weapon = PRIMARY TestGun
          End
          Body = ActiveBody ModuleTag_01
            MaxHealth = 400.0
          End
          Locomotor = SET_NORMAL TestLoco
        End
        Object PwrHauler
          Side = Pwr
          BuildCost = 300
          BuildTime = 2.0
          KindOf = VEHICLE SELECTABLE HARVESTER
          GeometryMajorRadius = 17.0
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
        Object GlaCC
          Side = GLA
          BuildCost = 2000
          BuildTime = 45.0
          KindOf = STRUCTURE SELECTABLE IMMOBILE COMMANDCENTER FS_FACTORY
          CommandSet = GlaCCCommandSet
          GeometryMajorRadius = 65.0
          VisionRange = 200.0
          Body = ActiveBody ModuleTag_01
            MaxHealth = 800.0
          End
        End
        Object GlaWorker
          Side = GLA
          BuildCost = 200
          BuildTime = 3.0
          KindOf = INFANTRY SELECTABLE DOZER HARVESTER
          CommandSet = GlaWorkerCommandSet
          GeometryMajorRadius = 10.0
          Body = ActiveBody ModuleTag_01
            MaxHealth = 300.0
          End
          Behavior = WorkerAIUpdate ModuleTag_03
            MaxBoxes = 1
            SupplyCenterActionDelay = 150
            SupplyWarehouseActionDelay = 150
            RepairHealthPercentPerSecond = 2%
          End
          Locomotor = SET_NORMAL TestLoco
        End
        Object GlaStash
          Side = GLA
          BuildCost = 150
          BuildTime = 1.0
          KindOf = STRUCTURE SELECTABLE IMMOBILE CASH_GENERATOR CANNOT_BUILD_NEAR_SUPPLIES FS_SUPPLY_CENTER
          CommandSet = GlaStashCommandSet
          GeometryMajorRadius = 36.0
          VisionRange = 200.0
          Body = ActiveBody ModuleTag_01
            MaxHealth = 600.0
          End
        End
        Object GlaDealer
          Side = GLA
          BuildCost = 250
          BuildTime = 2.0
          KindOf = STRUCTURE SELECTABLE IMMOBILE FS_FACTORY FS_WARFACTORY
          CommandSet = GlaDealerCommandSet
          GeometryMajorRadius = 40.0
          VisionRange = 200.0
          Body = ActiveBody ModuleTag_01
            MaxHealth = 800.0
          End
        End
        Object GlaTank
          Side = GLA
          BuildCost = 500
          BuildTime = 5.0
          KindOf = VEHICLE SELECTABLE CAN_ATTACK
          GeometryMajorRadius = 15.0
          WeaponSet
            Conditions = None
            Weapon = PRIMARY TestGun
          End
          Body = ActiveBody ModuleTag_01
            MaxHealth = 400.0
          End
          Locomotor = SET_NORMAL TestLoco
        End
        Object SupplyDock
          KindOf = STRUCTURE
          GeometryMajorRadius = 30.0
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
          MinLowEnergyProductionSpeed = 0.5
          MaxLowEnergyProductionSpeed = 0.8
          LowEnergyPenaltyModifier = 1.0
          BuildSpeed = 1.0
          MinDistFromEdgeOfMapForBuild = 0.0
          AllowedHeightVariationForBuilding = 10.0
          SupplyBuildBorder = 20.0
        End
        """.trimIndent()
    )
    val commandSets = IniParser.parse(
        """
        CommandSet PwrCCCommandSet
          1 = Command_BuildPwrDozer
        End
        CommandSet PwrDozerCommandSet
          1 = Command_ConstructPwrPlant
          2 = Command_ConstructPwrSupply
          3 = Command_ConstructPwrFactory
          4 = Command_ConstructPwrDefense
        End
        CommandSet PwrFactoryCommandSet
          1 = Command_BuildPwrTank
          2 = Command_BuildPwrHauler
        End
        CommandSet GlaCCCommandSet
          1 = Command_BuildGlaWorker
        End
        CommandSet GlaWorkerCommandSet
          1 = Command_ConstructGlaStash
          2 = Command_ConstructGlaDealer
        End
        CommandSet GlaStashCommandSet
          1 = Command_BuildGlaWorker
        End
        CommandSet GlaDealerCommandSet
          1 = Command_BuildGlaTank
        End
        """.trimIndent()
    )
    val buttons = IniParser.parse(
        """
        CommandButton Command_BuildPwrDozer
          Command = UNIT_BUILD
          Object = PwrDozer
        End
        CommandButton Command_ConstructPwrPlant
          Command = DOZER_CONSTRUCT
          Object = PwrPlant
        End
        CommandButton Command_ConstructPwrSupply
          Command = DOZER_CONSTRUCT
          Object = PwrSupply
        End
        CommandButton Command_ConstructPwrFactory
          Command = DOZER_CONSTRUCT
          Object = PwrFactory
        End
        CommandButton Command_ConstructPwrDefense
          Command = DOZER_CONSTRUCT
          Object = PwrDefense
        End
        CommandButton Command_BuildPwrTank
          Command = UNIT_BUILD
          Object = PwrTank
        End
        CommandButton Command_BuildPwrHauler
          Command = UNIT_BUILD
          Object = PwrHauler
        End
        CommandButton Command_BuildGlaWorker
          Command = UNIT_BUILD
          Object = GlaWorker
        End
        CommandButton Command_ConstructGlaStash
          Command = DOZER_CONSTRUCT
          Object = GlaStash
        End
        CommandButton Command_ConstructGlaDealer
          Command = DOZER_CONSTRUCT
          Object = GlaDealer
        End
        CommandButton Command_BuildGlaTank
          Command = UNIT_BUILD
          Object = GlaTank
        End
        """.trimIndent()
    )
    return TemplateDb.fromDocuments(
        listOf(objects), weapons, null, locos, gameData, commandSets, listOf(buttons)
    )
}

// ---------------------------------------------------------------- template data

private fun testConstructionTemplateData() {
    val db = constructionTestDb()
    Check.eq("build.data.plantEnergy", 5, db.objectTemplate("PwrPlant")!!.energyProduction)
    Check.eq("build.data.plantBonus", 5, db.objectTemplate("PwrPlant")!!.energyBonus)
    Check.eq("build.data.factoryEnergy", -1, db.objectTemplate("PwrFactory")!!.energyProduction)
    Check.eq("build.data.defenseEnergy", -3, db.objectTemplate("PwrDefense")!!.energyProduction)
    Check.eq("build.data.glaEnergyAbsentIsZero", 0, db.objectTemplate("GlaStash")!!.energyProduction)
    Check.eq("build.data.dozerRepairPct", 200, db.objectTemplate("PwrDozer")!!.repairPercentPerSecondTenThousandths)
    Check.eq("build.data.workerRepairPct", 200, db.objectTemplate("GlaWorker")!!.repairPercentPerSecondTenThousandths)
    Check.eq("build.data.tankRepairPct", 0, db.objectTemplate("PwrTank")!!.repairPercentPerSecondTenThousandths)
    Check.eq("build.data.plantMinorRadius", 30_000L, db.objectTemplate("PwrPlant")!!.geometryMinorRadiusMilli)
    Check.eq("build.data.plantShape", "BOX", db.objectTemplate("PwrPlant")!!.geometryShape)
    Check.eq(
        "build.data.dozerPalette",
        listOf("PwrPlant", "PwrSupply", "PwrFactory", "PwrDefense"),
        db.constructions.structuresOf("PwrDozer")
    )
    Check.eq(
        "build.data.workerPalette",
        listOf("GlaStash", "GlaDealer"),
        db.constructions.structuresOf("GlaWorker")
    )
    Check.eq(
        "build.data.buildersByStructure",
        listOf("PwrDozer"),
        db.constructions.buildersByStructure["PwrPlant"]
    )
    Check.eq("build.data.minLowSpeed", 5_000, db.minLowEnergyProductionSpeedTenThousandths)
    Check.eq("build.data.maxLowSpeed", 8_000, db.maxLowEnergyProductionSpeedTenThousandths)
    Check.eq("build.data.lowPenalty", 10_000, db.lowEnergyPenaltyModifierTenThousandths)
    Check.eq("build.data.buildSpeed", 1_000L, db.buildSpeedMilli)
    Check.eq("build.data.edgeDist", 0L, db.minDistFromEdgeOfMapForBuildMilli)
    Check.eq("build.data.heightVar", 10_000L, db.allowedHeightVariationForBuildingMilli)
    Check.eq("build.data.supplyBorder", 20_000L, db.supplyBuildBorderMilli)
}

// ---------------------------------------------------------------- placement

private fun testPlacementValidation() {
    val db = constructionTestDb()
    val grid = PassabilityGrid(40, 40, 0)
    // A cliff patch east of the test area.
    for (ty in 9..11) for (tx in 14..16) {
        grid.reasons[ty * 40 + tx] = PassabilityGrid.REASON_CLIFF_STATE
    }
    val sim = Simulation(null, grid, db.valuePerSupplyBox)
    val p = sim.addPlayer("P", "Pwr", 10_000, 0, 0)
    val plant = db.objectTemplate("PwrPlant")!!
    val tank = db.objectTemplate("PwrTank")!!

    Check.eq("build.place.openOk", null, sim.validatePlacement(plant, 105_000, 105_000, p.id))
    Check.eq(
        "build.place.cliffRejected", "terrain is not buildable there",
        sim.validatePlacement(plant, 155_000, 105_000, p.id)
    )
    Check.eq(
        "build.place.notStructure", "not a structure",
        sim.validatePlacement(tank, 105_000, 105_000, p.id)
    )
    // A unit standing on the spot blocks it.
    sim.spawn(tank, p.id, 105_000, 105_000)
    Check.eq(
        "build.place.unitBlocks", "blocked by a unit",
        sim.validatePlacement(plant, 105_000, 105_000, p.id)
    )
    // A placed structure blocks its own footprint and overlaps nearby.
    val dozer = sim.spawn(db.objectTemplate("PwrDozer")!!, p.id, 300_000, 300_000)
    val site = sim.placeConstruction(p, dozer, plant, 205_000, 205_000)
    Check.isTrue("build.place.siteCreated", site != null)
    Check.eq(
        "build.place.overlapRejected", "overlaps another structure",
        sim.validatePlacement(plant, 225_000, 205_000, p.id)
    )
    Check.eq("build.place.farOk", null, sim.validatePlacement(plant, 305_000, 105_000, p.id))
    // Supply border: a CANNOT_BUILD_NEAR_SUPPLIES template (the
    // fixture's supply center, radius 44) keeps a 20-unit footprint
    // gap from a supply source (the dock, radius 30): center distance
    // 85 -> gap 11 -> rejected; 100 -> gap 26 -> accepted. A template
    // without the KindOf is unaffected at the same spot. (Grid-less
    // sim: the rule is purely about entity distances.)
    val supply = db.objectTemplate("PwrSupply")!!
    val simB = Simulation(null, null, db.valuePerSupplyBox)
    val pb = simB.addPlayer("P", "Pwr", 10_000, 0, 0)
    simB.spawnStatic(db.objectTemplate("SupplyDock")!!, 600_000, 400_000)
    Check.eq(
        "build.place.supplyBorderRejected", "too close to supplies",
        simB.validatePlacement(supply, 685_000, 400_000, pb.id)
    )
    Check.eq("build.place.supplyBorderOk", null, simB.validatePlacement(supply, 700_000, 400_000, pb.id))
    Check.eq(
        "build.place.supplyBorderOnlyFlagged", null,
        simB.validatePlacement(plant, 685_000, 400_000, pb.id)
    )
    // Placed footprint cells carry REASON_STRUCTURE (on the sim's own
    // defensive copy of the grid — the caller's grid is never mutated).
    val simGrid = sim.passability!!
    val (cx, cy) = simGrid.cellOf(205_000, 205_000)
    Check.isTrue(
        "build.place.footprintBlocked",
        simGrid.reasons[cy * 40 + cx] and PassabilityGrid.REASON_STRUCTURE != 0
    )
    Check.eq("build.place.callerGridUntouched", 0, grid.reasons[cy * 40 + cx] and PassabilityGrid.REASON_STRUCTURE)
}

// ---------------------------------------------------------------- lifecycle

private fun testConstructionLifecycle() {
    val db = constructionTestDb()
    val sim = Simulation(null, null, db.valuePerSupplyBox)
    val p = sim.addPlayer("P", "Pwr", 10_000, 0, 0)
    val dozer = sim.spawn(db.objectTemplate("PwrDozer")!!, p.id, 200_000, 200_000)
    val plant = db.objectTemplate("PwrPlant")!!
    val site = sim.placeConstruction(p, dozer, plant, 260_000, 200_000)
    Check.isTrue("build.life.siteCreated", site != null)
    site!!
    Check.eq("build.life.cashDeducted", 10_000 - 100, p.cash)
    Check.isTrue("build.life.underConstruction", site.underConstruction)
    // Foundation health: cap(0) = maxHp x 1/(total+1) = 400_000/31.
    Check.eq("build.life.foundationHealth", 400_000L / 31, site.healthMilli)
    Check.eq("build.life.initialPermille", 0, site.constructionProgressPermille)

    var sawMidProgress = false
    var guard = 0
    while (!sim.events.any { it is SimEvent.ConstructionCompleted } && guard < 3_000) {
        sim.step()
        guard++
        val pm = site.constructionProgressPermille
        if (site.underConstruction && pm in 1..999) sawMidProgress = true
    }
    Check.isTrue("build.life.completedEvent", sim.events.any { it is SimEvent.ConstructionCompleted })
    Check.isTrue("build.life.midProgressSeen", sawMidProgress)
    Check.isTrue("build.life.finished", !site.underConstruction)
    Check.eq("build.life.fullHealth", 400_000L, site.healthMilli)
    Check.eq("build.life.powerProduced", 5, sim.powerState(p.id).produced)
    Check.eq("build.life.powerUsed", 0, sim.powerState(p.id).used)
    // Event order: placed before completed.
    val placedIdx = sim.events.indexOfFirst { it is SimEvent.ConstructionPlaced }
    val doneIdx = sim.events.indexOfFirst { it is SimEvent.ConstructionCompleted }
    Check.isTrue("build.life.eventOrder", placedIdx >= 0 && doneIdx > placedIdx)
    // The dozer is free again.
    Check.eq("build.life.dozerFree", -1, dozer.buildSiteId)
}

private fun testConstructionGlaSelfBuild() {
    val db = constructionTestDb()
    val sim = Simulation(null, null, db.valuePerSupplyBox)
    val p = sim.addPlayer("G", "GLA", 10_000, 0, 0)
    val worker = sim.spawn(db.objectTemplate("GlaWorker")!!, p.id, 200_000, 200_000)
    val stash = db.objectTemplate("GlaStash")!!
    val site = sim.placeConstruction(p, worker, stash, 260_000, 200_000)
    Check.isTrue("build.gla.siteCreated", site != null)
    site!!
    // Wait until the worker initiates the site, then pull it far away:
    // a GLA site must complete on its own.
    var guard = 0
    while (worker.buildSiteId >= 0 && guard < 3_000) {
        sim.step()
        guard++
    }
    Check.isTrue("build.gla.workerFreed", worker.buildSiteId < 0)
    Check.isTrue("build.gla.siteStillBuilding", site.underConstruction)
    worker.order = Order.MoveTo(900_000, 900_000)
    guard = 0
    while (site.underConstruction && guard < 3_000) {
        sim.step()
        guard++
    }
    Check.isTrue("build.gla.completedAlone", !site.underConstruction && site.alive)
    Check.isTrue(
        "build.gla.completedEvent",
        sim.events.any { it is SimEvent.ConstructionCompleted && it.siteId == site.id }
    )
}

private fun testConstructionCancelRefund() {
    val db = constructionTestDb()
    val grid = PassabilityGrid(40, 40, 0)
    val sim = Simulation(null, grid, db.valuePerSupplyBox)
    val p = sim.addPlayer("P", "Pwr", 10_000, 0, 0)
    val plant = db.objectTemplate("PwrPlant")!!
    // Dozer already in build range: progress starts on the first ticks.
    val sitePos = 205_000L to 205_000L
    val dozer = sim.spawn(
        db.objectTemplate("PwrDozer")!!, p.id,
        sitePos.first + 22_000 + 15_000 + 2_000, sitePos.second
    )
    val site = sim.placeConstruction(p, dozer, plant, sitePos.first, sitePos.second)!!
    Check.eq("build.cancel.cashAfterPlace", 10_000 - 100, p.cash)
    var guard = 0
    while (site.constructionDoneTicks < 10 && guard < 500) {
        sim.step()
        guard++
    }
    Check.eq("build.cancel.progressed", 10, site.constructionDoneTicks)
    Check.isTrue("build.cancel.accepted", sim.cancelConstruction(p, site))
    // Refund = cost x (total - done) / total = 100 x 20/30 = 66.
    Check.eq("build.cancel.refund", 10_000 - 100 + 66, p.cash)
    Check.isTrue("build.cancel.siteGone", !site.alive)
    val ev = sim.events.filterIsInstance<SimEvent.ConstructionCancelled>().single()
    Check.eq("build.cancel.eventRefund", 66, ev.refund)
    // Footprint unblocked again, and the spot is placeable again.
    val simGrid = sim.passability!!
    val (cx, cy) = simGrid.cellOf(sitePos.first, sitePos.second)
    Check.eq("build.cancel.footprintCleared", 0, simGrid.reasons[cy * 40 + cx])
    Check.eq("build.cancel.spotFreeAgain", null, sim.validatePlacement(plant, sitePos.first, sitePos.second, p.id))
}

private fun testConstructionBuilderDeathResume() {
    val db = constructionTestDb()
    val sim = Simulation(null, null, db.valuePerSupplyBox)
    val p = sim.addPlayer("P", "Pwr", 10_000, 0, 0)
    val plant = db.objectTemplate("PwrPlant")!!
    val dozer1 = sim.spawn(db.objectTemplate("PwrDozer")!!, p.id, 244_000, 200_000)
    val site = sim.placeConstruction(p, dozer1, plant, 205_000, 200_000)!!
    var guard = 0
    while (site.constructionDoneTicks < 5 && guard < 500) {
        sim.step()
        guard++
    }
    Check.eq("build.resume.progressed", 5, site.constructionDoneTicks)
    // Kill the builder mid-build (direct health manipulation stands in
    // for combat here — the kernel notices on the next advance).
    dozer1.healthMilli = 1
    val enemy = sim.addPlayer("E", "Pwr", 0, 0, 0)
    val killer = sim.spawn(db.objectTemplate("PwrTank")!!, enemy.id, 230_000, 200_000)
    killer.order = Order.AttackMoveTo(dozer1.xMilli, dozer1.yMilli)
    guard = 0
    while (dozer1.alive && guard < 2_000) {
        sim.step()
        guard++
    }
    Check.isTrue("build.resume.builderDied", !dozer1.alive)
    killer.order = Order.MoveTo(900_000, 900_000) // clear the area for the replacement dozer
    val doneAtDeath = site.constructionDoneTicks
    repeat(60) { sim.step() }
    Check.eq("build.resume.sitePaused", doneAtDeath, site.constructionDoneTicks)
    Check.eq("build.resume.siteBuilderless", -1, site.constructionBuilderId)
    // A second dozer resumes and finishes it.
    val dozer2 = sim.spawn(db.objectTemplate("PwrDozer")!!, p.id, 244_000, 200_000)
    Check.isTrue("build.resume.assignOk", sim.assignBuilder(dozer2, site))
    guard = 0
    while (site.underConstruction && guard < 3_000) {
        sim.step()
        guard++
    }
    Check.isTrue("build.resume.completed", !site.underConstruction && site.alive)
}

// ---------------------------------------------------------------- power

private fun testPowerAccounting() {
    val db = constructionTestDb()
    val sim = Simulation(null, null, db.valuePerSupplyBox, powerModel = PowerModel.RETAIL)
    val p = sim.addPlayer("P", "Pwr", 10_000, 0, 0)
    sim.spawnStatic(db.objectTemplate("PwrPlant")!!, 100_000, 100_000, p.id)
    sim.spawnStatic(db.objectTemplate("PwrFactory")!!, 300_000, 100_000, p.id)
    var st = sim.powerState(p.id)
    Check.eq("build.power.produced", 5, st.produced)
    Check.eq("build.power.used", 1, st.used)
    Check.isTrue("build.power.notLow", !st.lowPower)
    Check.eq("build.power.fullFactor", 10_000, sim.productionSpeedFactorTenThousandths(p.id))
    // Two defenses (-3 each) push the side low: 5 produced vs 7 used.
    sim.spawnStatic(db.objectTemplate("PwrDefense")!!, 100_000, 300_000, p.id)
    sim.spawnStatic(db.objectTemplate("PwrDefense")!!, 160_000, 300_000, p.id)
    st = sim.powerState(p.id)
    Check.eq("build.power.usedWithDefenses", 7, st.used)
    Check.isTrue("build.power.low", st.lowPower)
    // Factor: 5000 + (8000-5000) x 5/7 = 5000 + 2142 = 7142.
    Check.eq("build.power.lowFactor", 7_142, sim.productionSpeedFactorTenThousandths(p.id))
    // A GLA side: all-zero energy data means never low.
    val g = sim.addPlayer("G", "GLA", 10_000, 0, 0)
    sim.spawnStatic(db.objectTemplate("GlaDealer")!!, 600_000, 100_000, g.id)
    val gst = sim.powerState(g.id)
    Check.eq("build.power.glaZero", 0 to 0, gst.produced to gst.used)
    Check.isTrue("build.power.glaNeverLow", !gst.lowPower)
    // No power model: the effects are off even for a short side.
    val legacy = Simulation(null, null, db.valuePerSupplyBox)
    val lp = legacy.addPlayer("P", "Pwr", 10_000, 0, 0)
    legacy.spawnStatic(db.objectTemplate("PwrFactory")!!, 100_000, 100_000, lp.id)
    Check.eq("build.power.legacyFactor", 10_000, legacy.productionSpeedFactorTenThousandths(lp.id))
    Check.isTrue("build.power.legacyNotEnabled", !legacy.powerEnabled)
}

private fun testLowPowerProductionSlowdown() {
    val db = constructionTestDb()
    val catalog = db.productions.resolve(db)
    // No plant: produced 0, factory uses 1 -> factor exactly 5000.
    val sim = Simulation(null, null, db.valuePerSupplyBox, catalog, powerModel = PowerModel.RETAIL)
    val p = sim.addPlayer("P", "Pwr", 10_000, 0, 0)
    val factory = sim.spawnStatic(db.objectTemplate("PwrFactory")!!, 200_000, 200_000, p.id)
    val tank = db.objectTemplate("PwrTank")!!
    Check.eq("build.slow.factor", 5_000, sim.productionSpeedFactorTenThousandths(p.id))
    Check.isTrue("build.slow.enqueue", sim.enqueueFactoryProduction(p, factory, tank))
    // BuildTime 5.0 s = 150 ticks at full speed; at factor 0.5 the
    // accumulator completes it in exactly 300 ticks.
    repeat(299) { sim.step() }
    Check.eq("build.slow.notYetAt299", 0, sim.combatUnitsOf(p.id).size)
    sim.step()
    Check.eq("build.slow.doneAt300", 1, sim.combatUnitsOf(p.id).size)

    // The same setup WITHOUT a power model: legacy 150 ticks.
    val legacy = Simulation(null, null, db.valuePerSupplyBox, catalog)
    val lp = legacy.addPlayer("P", "Pwr", 10_000, 0, 0)
    val lfactory = legacy.spawnStatic(db.objectTemplate("PwrFactory")!!, 200_000, 200_000, lp.id)
    Check.isTrue("build.slow.legacyEnqueue", legacy.enqueueFactoryProduction(lp, lfactory, tank))
    repeat(149) { legacy.step() }
    Check.eq("build.slow.legacyNotYet", 0, legacy.combatUnitsOf(lp.id).size)
    legacy.step()
    Check.eq("build.slow.legacyDoneAt150", 1, legacy.combatUnitsOf(lp.id).size)
}

private fun testLowPowerDefenseShutdown() {
    val db = constructionTestDb()
    fun scenario(powerModel: PowerModel?, withPlant: Boolean): Int {
        val sim = Simulation(null, null, db.valuePerSupplyBox, powerModel = powerModel)
        val p = sim.addPlayer("P", "Pwr", 10_000, 0, 0)
        val e = sim.addPlayer("E", "Pwr", 10_000, 0, 0)
        if (withPlant) sim.spawnStatic(db.objectTemplate("PwrPlant")!!, 100_000, 300_000, p.id)
        val defense = sim.spawnStatic(db.objectTemplate("PwrDefense")!!, 200_000, 200_000, p.id)
        sim.spawn(db.objectTemplate("PwrTank")!!, e.id, 280_000, 200_000) // 80 units away, inside the 150 range
        repeat(120) { sim.step() }
        return sim.events.filterIsInstance<SimEvent.Fire>().count { it.shooterId == defense.id }
    }
    // Powered (plant 5 >= defense 3): the defense fires.
    Check.isTrue("build.defense.poweredFires", scenario(PowerModel.RETAIL, withPlant = true) > 0)
    // Low power (no plant): the POWERED defense holds fire entirely.
    Check.eq("build.defense.lowPowerSilent", 0, scenario(PowerModel.RETAIL, withPlant = false))
    // No power model: the legacy behavior — it fires regardless.
    Check.isTrue("build.defense.legacyFires", scenario(null, withPlant = false) > 0)
}

// ---------------------------------------------------------------- repair

private fun testRepair() {
    val db = constructionTestDb()
    val sim = Simulation(null, null, db.valuePerSupplyBox)
    val p = sim.addPlayer("P", "Pwr", 10_000, 0, 0)
    val factory = sim.spawnStatic(db.objectTemplate("PwrFactory")!!, 200_000, 200_000, p.id)
    factory.healthMilli = 400_000 // half of its 800.0 MaxHealth
    val dozer = sim.spawn(db.objectTemplate("PwrDozer")!!, p.id, 270_000, 200_000)
    Check.isTrue("build.repair.accepted", sim.orderRepair(dozer, factory))
    // 2% of 800_000 per second = 16_000/s; the missing 400_000 takes 25 s = 750 ticks.
    var guard = 0
    while (factory.healthMilli < 800_000 && guard < 3_000) {
        sim.step()
        guard++
    }
    Check.eq("build.repair.fullHealth", 800_000L, factory.healthMilli)
    Check.isTrue("build.repair.ticksPlausible", guard in 700..900)
    repeat(3) { sim.step() } // the assignment clears on the tick that finds the target full
    Check.eq("build.repair.assignmentCleared", -1, dozer.repairTargetId)
    // A full-health target and a foreign target are refused.
    Check.isTrue("build.repair.fullRefused", !sim.orderRepair(dozer, factory))
    val e = sim.addPlayer("E", "Pwr", 0, 0, 0)
    val foreign = sim.spawnStatic(db.objectTemplate("PwrFactory")!!, 600_000, 200_000, e.id)
    foreign.healthMilli = 100_000
    Check.isTrue("build.repair.foreignRefused", !sim.orderRepair(dozer, foreign))
}

// ---------------------------------------------------------------- AI builds from scratch

private class BuildMatchResult(
    val digest: String,
    val winnerId: Int?,
    val completedByPlayer: Map<Int, Set<String>>,
    val combatProduced: Int,
    val ticks: Int
)

private fun runBuildMatch(db: TemplateDb): BuildMatchResult {
    val sim = Simulation(
        null, null, db.valuePerSupplyBox, db.productions.resolve(db),
        powerModel = PowerModel(
            db.minLowEnergyProductionSpeedTenThousandths,
            db.maxLowEnergyProductionSpeedTenThousandths,
            db.lowEnergyPenaltyModifierTenThousandths
        )
    )
    val pwr = sim.addPlayer("Pwr", "Pwr", db.defaultStartingCash, 100_000, 100_000)
    val gla = sim.addPlayer("GLA", "GLA", db.defaultStartingCash, 500_000, 100_000)
    // Neutral supply docks between the bases (the haul economy's
    // source). The fixture dock's MaxHealth is 1.0 — the real
    // SupplyDock value measured in the extract set: an
    // indestructible dock would be shelled forever by the first
    // attack-moving unit that acquires it (it is targetable like
    // every static), stalling the match on a fixture invention.
    sim.spawnStatic(db.objectTemplate("SupplyDock")!!, 300_000, 40_000)
    sim.spawnStatic(db.objectTemplate("SupplyDock")!!, 300_000, 160_000)

    val pwrCC = sim.spawnStatic(db.objectTemplate("PwrCC")!!, 100_000, 100_000, pwr.id)
    sim.spawn(db.objectTemplate("PwrDozer")!!, pwr.id, 190_000, 100_000)
    val glaCC = sim.spawnStatic(db.objectTemplate("GlaCC")!!, 500_000, 100_000, gla.id)
    sim.spawn(db.objectTemplate("GlaWorker")!!, gla.id, 410_000, 100_000)

    val ai = SkirmishAi(sim)
    ai.registerBuilder(
        pwr.id, pwrCC.id, db.objectTemplate("PwrDozer")!!,
        listOf("PwrPlant", "PwrSupply", "PwrFactory").map { db.objectTemplate(it)!! },
        "PwrSupply"
    )
    ai.registerBuilder(
        gla.id, glaCC.id, db.objectTemplate("GlaWorker")!!,
        listOf("GlaStash", "GlaDealer").map { db.objectTemplate(it)!! },
        "GlaStash"
    )
    var ticks = 0
    val cap = 90_000
    while (ticks < cap) {
        sim.step()
        ticks++
        ai.act()
        if (ai.winner() != null) break
    }
    val completed = HashMap<Int, MutableSet<String>>()
    for (ev in sim.events.filterIsInstance<SimEvent.ConstructionCompleted>()) {
        completed.getOrPut(ev.playerId) { HashSet() } += ev.templateName
    }
    val combat = sim.events.filterIsInstance<SimEvent.FactoryProduceStart>()
        .count { db.objectTemplate(it.templateName)?.weapon != null }
    return BuildMatchResult(sim.digest(), ai.winner(), completed, combat, ticks)
}

private fun testAiBuildsFromScratch() {
    val db = constructionTestDb()
    val r1 = runBuildMatch(db)
    val r2 = runBuildMatch(db)
    Check.eq("build.ai.digestTwice", r1.digest, r2.digest)
    Check.isTrue("build.ai.matchDecided", r1.winnerId != null)
    Check.eq(
        "build.ai.pwrBuiltAll",
        setOf("PwrPlant", "PwrSupply", "PwrFactory"),
        r1.completedByPlayer[0] ?: emptySet<String>()
    )
    Check.eq(
        "build.ai.glaBuiltAll",
        setOf("GlaStash", "GlaDealer"),
        r1.completedByPlayer[1] ?: emptySet<String>()
    )
    Check.isTrue("build.ai.combatProduced", r1.combatProduced > 0)
}

// ---------------------------------------------------------------- GameSession API

private fun testGameSessionConstruction() {
    val db = constructionTestDb()
    val world = SimWorld(ZhMap.parse(Fixtures.mapFile()))
    val humanSide = GameSession.SideConfig(
        playerName = "Human", factionLabel = "Pwr",
        commandCenterTemplate = "PwrCC", factoryTemplate = "PwrFactory",
        supplyTemplate = "PwrSupply", haulerTemplate = "PwrHauler",
        supplySideDyMilli = 90_000L
    )
    val aiSide = GameSession.SideConfig(
        playerName = "CPU", factionLabel = "GLA",
        commandCenterTemplate = "GlaCC", factoryTemplate = "GlaDealer",
        supplyTemplate = "GlaStash", haulerTemplate = "GlaWorker",
        supplySideDyMilli = -90_000L
    )
    val s = GameSession(
        db = db, world = world, passability = null,
        humanSide = humanSide, aiSide = aiSide,
        starts = listOf(100_000L to 100_000L, 400_000L to 100_000L),
        powerEnabled = true
    )
    // The fixture map contributes no resolvable supply sources, so the
    // AI side has no income; zeroing its cash keeps this API test free
    // of combat interference (its pre-built base still stands).
    s.aiPlayer.cash = 0
    // Starting base: factory + supply consume 1 + 1, nothing produces.
    val snap0 = s.snapshot()
    Check.eq("build.session.startProduced", 0, snap0.human.powerProduced)
    Check.eq("build.session.startUsed", 2, snap0.human.powerUsed)
    Check.isTrue("build.session.startLowPower", snap0.human.lowPower)

    // Produce a dozer at the command center (its real UNIT_BUILD product).
    val ccId = s.humanBaseIds[0]
    Check.isTrue("build.session.dozerQueued", s.enqueueProduction(ccId, "PwrDozer"))
    var guard = 0
    var dozer: Entity? = null
    while (dozer == null && guard < 2_000) {
        s.step()
        guard++
        dozer = s.sim.entities.firstOrNull {
            it.alive && it.ownerId == s.human.id && it.template.name == "PwrDozer"
        }
    }
    Check.isTrue("build.session.dozerSpawned", dozer != null)
    dozer!!
    Check.eq(
        "build.session.palette",
        listOf("PwrPlant", "PwrSupply", "PwrFactory", "PwrDefense"),
        s.buildableStructures(dozer.id).map { it.name }
    )
    Check.eq(
        "build.session.validateForeignBuilder", "not your builder",
        s.validateBuild(999_999, "PwrPlant", 10_000, 5_000)
    )
    Check.eq("build.session.validateOk", null, s.validateBuild(dozer.id, "PwrPlant", 10_000, 5_000))

    // Build the power plant inside the fixture map's small playable
    // area (the GameData edge distance of this DB is 0).
    Check.eq("build.session.buildAccepted", null, s.orderBuild(dozer.id, "PwrPlant", 10_000, 5_000))
    val siteView = s.snapshot().entities.firstOrNull { it.templateName == "PwrPlant" && it.ownerId == s.human.id }
    Check.isTrue("build.session.siteInSnapshot", siteView != null)
    Check.isTrue("build.session.siteProgressPartial", (siteView?.constructionPermille ?: 1000) < 1000)

    // Cancel it before the dozer arrives: full refund.
    val siteId = siteView!!.id
    val cashBefore = s.human.cash
    Check.isTrue("build.session.cancelOk", s.orderCancelConstruction(siteId))
    Check.eq("build.session.cancelFullRefund", cashBefore + 100, s.human.cash)

    // Rebuild and let it finish: power flips to produced 5, no longer low.
    Check.eq("build.session.rebuildAccepted", null, s.orderBuild(dozer.id, "PwrPlant", 10_000, 5_000))
    guard = 0
    while (guard < 6_000) {
        s.step()
        guard++
        val ev = s.snapshot().entities.firstOrNull { it.templateName == "PwrPlant" && it.ownerId == s.human.id }
        if (ev != null && ev.constructionPermille == 1000) break
    }
    val snapDone = s.snapshot()
    Check.eq("build.session.producedAfterPlant", 5, snapDone.human.powerProduced)
    Check.isTrue("build.session.noLongerLow", !snapDone.human.lowPower)

    // Repair: damage the war factory, send the dozer, it heals to full.
    val factory = s.sim.entity(s.humanBaseIds[1])!!
    factory.healthMilli = 400_000
    Check.eq("build.session.repairAccepted", null, s.orderRepair(dozer.id, factory.id))
    guard = 0
    while (factory.healthMilli < 800_000 && guard < 6_000) {
        s.step()
        guard++
    }
    Check.eq("build.session.repairedFull", 800_000L, factory.healthMilli)
}
