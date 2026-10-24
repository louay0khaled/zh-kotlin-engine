package zhe.test

import zhe.game.FactionKit
import zhe.game.Factions
import zhe.game.GameSession
import zhe.ini.IniParser
import zhe.map.MapCensus
import zhe.map.ZhMap
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.TemplateDb

/**
 * Stage-4 slice 18 — faction/map choice: the strict player-start
 * rule, the map census (info + TSV round trip), the faction kits'
 * data validation, and GameSession's from-scratch mode over a
 * synthetic two-faction DB and a synthetic 90x90-tile map with two
 * real `Player_N_Start` waypoints (built below through the real
 * CkMp framing, so GameSession derives its starts from the map
 * itself). The real-data proofs (kits against the retail DB,
 * from-scratch matches on two real maps, the regenerated census)
 * live in probe-src/SkirmishProbe.kt and probe-src/MapCensusProbe.kt.
 */
fun testSkirmish() {
    testScratchMapStarts()
    testMapCensusTsv()
    testFactionKitValidation()
    testScratchSessionSetup()
    testScratchAiBuilds()
    testScratchHumanBuildsAndHauls()
    testScratchDeterministicDigest()
    testScratchRequiresBothKits()
}

// ---------------------------------------------------------------- synthetic map

/**
 * A synthetic .map (EAR + literal RefPack, the Fixtures framing) on a
 * flat 90x90 grid with border 15 (playable 600x600 world units): two
 * `Player_N_Start` waypoints at (100,100) and (500,500), plus one
 * cinematic decoy waypoint whose name contains "Start" and a digit —
 * the pre-slice-18 loose rule mistook such names for player starts;
 * the strict rule must ignore it.
 */
private fun scratchMapFile(): ByteArray {
    val names = listOf(
        "HeightMapData", "WorldInfo", "ObjectsList", "WaypointsList",
        "mapName", "waypointName", "uniqueID", "waypointID"
    )
    val table = ByteBuilder().u32le(names.size.toLong())
    names.forEachIndexed { i, n ->
        table.u8(n.length).ascii(n).u32le((names.size - i).toLong())
    }
    val id = { n: String -> (names.size - names.indexOf(n)).toLong() }
    fun section(name: String, type: Int, value: ByteArray): ByteArray =
        ByteBuilder().u32le(id(name)).u16le(type).u32le(value.size.toLong()).raw(value).build()

    val heightMap = ByteBuilder()
        .u32le(90).u32le(90).u32le(15)       // width, height, border
        .u32le(1)                            // area count
        .u32le(60).u32le(60)                 // area pair (playable extent)
        .u32le(8100)                         // sample count == 90*90
        .raw(ByteArray(8100) { 50 })         // flat ground
        .build()

    val worldInfo = ByteBuilder()
        .u16le(1)
        .u8(3).u16le(id("mapName").toInt()).u8(0).u16le(15).ascii("MAP:ScratchTest")
        .build()

    fun waypoint(x: Float, y: Float, name: String, wpId: Int): ByteArray {
        val wp = "*Waypoints/Waypoint"
        return ByteBuilder()
            .u32le(10).u16le(3).u32le(121)
            .f32(x).f32(y).f32(0f).f32(0f)
            .u32le(0)
            .u16le(wp.length).ascii(wp)
            .u16le(3)
            .u8(3).u16le(id("waypointName").toInt()).u8(0).u16le(name.length).ascii(name)
            .u8(3).u16le(id("uniqueID").toInt()).u8(0).u16le(name.length).ascii(name)
            .u8(1).u16le(id("waypointID").toInt()).u8(0).u32le(wpId.toLong())
            .build()
    }
    val objects = ByteBuilder()
        .raw(waypoint(100f, 100f, "Player_1_Start", 1))
        .raw(waypoint(500f, 500f, "Player_2_Start", 2))
        .raw(waypoint(300f, 300f, "BG1 Attack Waypath Start Point", 3))
        .build()

    val stream = ByteBuilder()
        .ascii("CkMp")
        .raw(table.build())
        .raw(section("HeightMapData", 4, heightMap))
        .raw(section("WorldInfo", 1, worldInfo))
        .raw(section("ObjectsList", 3, objects))
        .raw(section("WaypointsList", 1, ByteBuilder().u32le(0).build()))
        .build()
    return ByteBuilder()
        .ascii("EAR").u8(0)
        .u32le(stream.size.toLong())
        .raw(Fixtures.refPackLiteralOnly(stream))
        .build()
}

private fun scratchWorld(): SimWorld = SimWorld(ZhMap.parse(scratchMapFile()))

private fun testScratchMapStarts() {
    val map = ZhMap.parse(scratchMapFile())
    Check.eq(
        "skirmish.starts.strict",
        mapOf(1 to (100_000L to 100_000L), 2 to (500_000L to 500_000L)),
        map.playerStartPositions
    )
    val world = SimWorld(map)
    Check.eq("skirmish.starts.worldDelegates", map.playerStartPositions, world.playerStarts)
    val info = MapCensus.infoOf("Maps\\Scratch Valley\\Scratch Valley.map", map)
    Check.eq("skirmish.census.displayName", "Scratch Valley", info.displayName)
    Check.eq("skirmish.census.mapNameKey", "MAP:ScratchTest", info.mapNameKey)
    Check.eq("skirmish.census.startCount", 2, info.startCount)
    Check.eq("skirmish.census.startNumbers", listOf(1, 2), info.startNumbers)
    Check.isTrue("skirmish.census.isSkirmish", info.isSkirmish)
}

private fun testMapCensusTsv() {
    val infos = listOf(
        zhe.map.MapInfo(
            entryName = "Maps\\Alpine Assault\\Alpine Assault.map",
            displayName = "Alpine Assault",
            mapNameKey = "MAP:AlpineAssault",
            startCount = 2, startNumbers = listOf(1, 2), sideCount = 14
        ),
        zhe.map.MapInfo(
            entryName = "Maps\\MD_USA03\\MD_USA03.map",
            displayName = "MD_USA03",
            mapNameKey = null,
            startCount = 0, startNumbers = emptyList(), sideCount = 9
        )
    )
    val roundTripped = MapCensus.fromTsv(MapCensus.toTsv(infos))
    Check.eq("skirmish.census.tsvRoundTrip", infos, roundTripped)
    Check.eq(
        "skirmish.census.skirmishFilter",
        listOf("Alpine Assault"),
        roundTripped.filter { it.isSkirmish }.map { it.displayName }
    )
    Check.eq("skirmish.census.tsvGarbageSafe", 0, MapCensus.fromTsv("nonsense\n\t\t\n").size)
}

// ---------------------------------------------------------------- synthetic DB + kits

private fun skirmishTestDb(): TemplateDb {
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
          CommandSet = PwrSupplyCommandSet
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
        End
        CommandSet PwrSupplyCommandSet
          1 = Command_BuildPwrHauler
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

private val PWR_KIT = FactionKit(
    id = "Pwr", label = "Pwr",
    commandCenterTemplate = "PwrCC", builderTemplate = "PwrDozer",
    supplyTemplate = "PwrSupply",
    buildOrder = listOf("PwrPlant", "PwrSupply", "PwrFactory")
)
private val GLA_KIT = FactionKit(
    id = "GLA", label = "GLA",
    commandCenterTemplate = "GlaCC", builderTemplate = "GlaWorker",
    supplyTemplate = "GlaStash",
    buildOrder = listOf("GlaStash", "GlaDealer")
)

private fun testFactionKitValidation() {
    val db = skirmishTestDb()
    Check.eq("skirmish.kit.pwrValid", emptyList<String>(), PWR_KIT.validate(db))
    Check.eq("skirmish.kit.glaValid", emptyList<String>(), GLA_KIT.validate(db))
    val broken = PWR_KIT.copy(builderTemplate = "PwrTank")
    Check.isTrue("skirmish.kit.brokenDetected", broken.validate(db).isNotEmpty())
    val missing = PWR_KIT.copy(buildOrder = listOf("PwrPlant", "NoSuchStructure"))
    Check.isTrue("skirmish.kit.missingDetected", missing.validate(db).isNotEmpty())
    // The retail registry: three base factions, resolvable by id.
    Check.eq("skirmish.kit.registrySize", 3, Factions.ALL.size)
    Check.eq("skirmish.kit.byId", Factions.CHINA, Factions.byId("china"))
    Check.eq("skirmish.kit.byIdMissing", null, Factions.byId("Nod"))
}

// ---------------------------------------------------------------- from-scratch session

private fun newScratchSession(db: TemplateDb): GameSession = GameSession(
    db = db,
    world = scratchWorld(),
    passability = null,
    humanKit = PWR_KIT,
    aiKit = GLA_KIT,
    powerEnabled = true
)

private fun testScratchSessionSetup() {
    val db = skirmishTestDb()
    val s = newScratchSession(db)
    // Starts come from the map itself (Player_1_Start / Player_2_Start).
    Check.eq("skirmish.scratch.humanHome", 100_000L to 100_000L, s.human.homeXMilli to s.human.homeYMilli)
    Check.eq("skirmish.scratch.aiHome", 500_000L to 500_000L, s.aiPlayer.homeXMilli to s.aiPlayer.homeYMilli)
    Check.eq("skirmish.scratch.humanCash", 10_000, s.human.cash)
    Check.eq("skirmish.scratch.aiCash", 10_000, s.aiPlayer.cash)
    Check.eq("skirmish.scratch.humanBaseIds", 1, s.humanBaseIds.size)
    Check.eq("skirmish.scratch.aiBaseIds", 1, s.aiBaseIds.size)
    val snap = s.snapshot()
    val humanEntities = snap.entities.filter { it.ownerId == s.human.id }
    val aiEntities = snap.entities.filter { it.ownerId == s.aiPlayer.id }
    Check.eq("skirmish.scratch.humanEntityCount", 2, humanEntities.size)
    Check.eq("skirmish.scratch.aiEntityCount", 2, aiEntities.size)
    val cc = s.sim.entity(s.humanBaseIds[0])!!
    Check.eq("skirmish.scratch.ccAtStart", 100_000L to 100_000L, cc.xMilli to cc.yMilli)
    Check.eq("skirmish.scratch.ccTemplate", "PwrCC", cc.template.name)
    val dozer = humanEntities.first { !it.isStructure }
    Check.eq("skirmish.scratch.dozerTemplate", "PwrDozer", dozer.templateName)
    // Builder stands 90 units toward the enemy start (+x here).
    Check.eq("skirmish.scratch.dozerSpot", 190_000L to 100_000L, dozer.xMilli to dozer.yMilli)
    val worker = aiEntities.first { !it.isStructure }
    Check.eq("skirmish.scratch.workerTemplate", "GlaWorker", worker.templateName)
    Check.eq("skirmish.scratch.workerSpot", 410_000L to 500_000L, worker.xMilli to worker.yMilli)
    Check.eq("skirmish.scratch.humanStructures", 1, snap.human.structureCount)
    Check.eq("skirmish.scratch.outcome", GameSession.Outcome.ONGOING, snap.outcome)
}

private fun testScratchAiBuilds() {
    val db = skirmishTestDb()
    val s = newScratchSession(db)
    var guard = 0
    var stashDone = false
    while (guard < 20_000 && !stashDone) {
        s.step()
        guard++
        stashDone = s.sim.events.any {
            it is SimEvent.ConstructionCompleted && it.playerId == s.aiPlayer.id &&
                it.templateName == "GlaStash"
        }
    }
    Check.isTrue("skirmish.scratch.aiBuiltStash", stashDone)
    Check.isTrue(
        "skirmish.scratch.aiPlacedConstruction",
        s.sim.events.any { it is SimEvent.ConstructionPlaced && it.playerId == s.aiPlayer.id }
    )
    // The passive human built nothing on its own.
    Check.isTrue(
        "skirmish.scratch.humanPassive",
        s.sim.events.none { it is SimEvent.ConstructionPlaced && it.playerId == s.human.id }
    )
}

private fun findBuildSpot(s: GameSession, builderId: Int, template: String): Pair<Long, Long>? {
    // Deterministic ring scan around the human start, asking the
    // session's own validator (the same one the UI ghost uses).
    val hx = 100_000L
    val hy = 100_000L
    for (ring in 1..6) {
        for (dy in -ring..ring) {
            for (dx in -ring..ring) {
                if (maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != ring) continue
                val x = hx + dx * 40_000L
                val y = hy + dy * 40_000L
                if (s.validateBuild(builderId, template, x, y) == null) return x to y
            }
        }
    }
    return null
}

private fun buildAndWait(s: GameSession, builderId: Int, template: String): Boolean {
    val spot = findBuildSpot(s, builderId, template) ?: return false
    if (s.orderBuild(builderId, template, spot.first, spot.second) != null) return false
    var guard = 0
    while (guard < 10_000) {
        s.step()
        guard++
        if (s.sim.events.any {
                it is SimEvent.ConstructionCompleted && it.playerId == s.human.id &&
                    it.templateName == template
            }
        ) {
            return true
        }
    }
    return false
}

private fun testScratchHumanBuildsAndHauls() {
    val db = skirmishTestDb()
    val s = newScratchSession(db)
    val dozer = s.sim.entities.first { it.ownerId == s.human.id && !it.isStatic }
    Check.isTrue("skirmish.scratch.humanBuiltPlant", buildAndWait(s, dozer.id, "PwrPlant"))
    Check.eq("skirmish.scratch.powerAfterPlant", 5, s.snapshot().human.powerProduced)
    Check.isTrue("skirmish.scratch.humanBuiltSupply", buildAndWait(s, dozer.id, "PwrSupply"))
    // Produce a hauler at the freshly raised supply center; the
    // session's assist must enlist it into the haul loop at that
    // dynamically-resolved center.
    val supply = s.sim.entities.first {
        it.alive && it.ownerId == s.human.id && it.template.name == "PwrSupply"
    }
    Check.isTrue("skirmish.scratch.haulerQueued", s.enqueueProduction(supply.id, "PwrHauler"))
    var guard = 0
    var hauling = false
    while (guard < 3_000 && !hauling) {
        s.step()
        guard++
        val hauler = s.sim.entities.firstOrNull {
            it.alive && it.ownerId == s.human.id && it.template.name == "PwrHauler"
        }
        if (hauler != null && hauler.supplyPhase != null) hauling = true
    }
    Check.isTrue("skirmish.scratch.haulerAutoJoined", hauling)
}

private fun runScriptedScratch(db: TemplateDb): String {
    val s = newScratchSession(db)
    val dozer = s.sim.entities.first { it.ownerId == s.human.id && !it.isStatic }
    buildAndWait(s, dozer.id, "PwrPlant")
    buildAndWait(s, dozer.id, "PwrSupply")
    repeat(300) { s.step() }
    return s.digest()
}

private fun testScratchDeterministicDigest() {
    val db = skirmishTestDb()
    Check.eq("skirmish.scratch.digestTwice", runScriptedScratch(db), runScriptedScratch(db))
}

private fun testScratchRequiresBothKits() {
    val db = skirmishTestDb()
    var threw = false
    try {
        GameSession(db = db, world = scratchWorld(), passability = null, humanKit = PWR_KIT)
    } catch (e: IllegalArgumentException) {
        threw = true
    }
    Check.isTrue("skirmish.scratch.bothKitsRequired", threw)
}
