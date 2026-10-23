package zhe.test

import zhe.game.GameSession
import zhe.ini.IniParser
import zhe.map.ZhMap
import zhe.sim.Order
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.TemplateDb

/**
 * Stage-4 slice 12 — GameSession (the playable-match controller) over a
 * synthetic two-faction DB. The real-data scripted match (Tundra,
 * America human-script vs GLA AI, digest x2) is probe-src/GameProbe.kt;
 * these tests pin the controller's API semantics: setup shape, order
 * validation, production delegation, snapshot contents, the human
 * assists (auto-haul join, elimination), and a full scripted synthetic
 * match to elimination with identical digests.
 */
fun testGame() {
    testGameSetupAndSnapshot()
    testGameOrders()
    testGameProduction()
    testGameAutoHaulJoin()
    testGameTimeout()
    testGameScriptedMatch()
}

/**
 * Synthetic DB: a strong human side and a deliberately weak AI side
 * (5.0-health structures, no factory products) so a scripted match can
 * run to a real elimination in a few thousand ticks.
 */
private fun gameTestDb(): TemplateDb {
    val objects = IniParser.parse(
        """
        Object HumanCC
          Side = Test
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 2000.0
          End
        End
        Object HumanFactory
          Side = Test
          BuildCost = 2000
          BuildTime = 30.0
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          CommandSet = HumanFactoryCommandSet
          Body = ActiveBody ModuleTag_01
            MaxHealth = 2000.0
          End
        End
        Object HumanSupply
          Side = Test
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 2000.0
          End
        End
        Object HumanTank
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
        Object HumanHauler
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
        Object AiCC
          Side = Test
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 5.0
          End
        End
        Object AiFactory
          Side = Test
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          CommandSet = AiFactoryCommandSet
          Body = ActiveBody ModuleTag_01
            MaxHealth = 5.0
          End
        End
        Object AiSupply
          Side = Test
          KindOf = STRUCTURE SELECTABLE IMMOBILE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 5.0
          End
        End
        Object AiHauler
          Side = Test
          BuildCost = 200
          BuildTime = 2.0
          KindOf = VEHICLE SELECTABLE
          Body = ActiveBody ModuleTag_01
            MaxHealth = 20.0
          End
          Behavior = SupplyTruckAIUpdate ModuleTag_03
            MaxBoxes = 1
            SupplyCenterActionDelay = 150
            SupplyWarehouseActionDelay = 150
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
        End
        """.trimIndent()
    )
    val commandSets = IniParser.parse(
        """
        CommandSet HumanFactoryCommandSet
          1 = Command_BuildHumanTank
          2 = Command_BuildHumanHauler
        End
        CommandSet AiFactoryCommandSet
          1 = Command_BuildAiHauler
        End
        """.trimIndent()
    )
    val buttons = IniParser.parse(
        """
        CommandButton Command_BuildHumanTank
          Command = UNIT_BUILD
          Object = HumanTank
        End
        CommandButton Command_BuildHumanHauler
          Command = UNIT_BUILD
          Object = HumanHauler
        End
        CommandButton Command_BuildAiHauler
          Command = UNIT_BUILD
          Object = AiHauler
        End
        """.trimIndent()
    )
    return TemplateDb.fromDocuments(
        listOf(objects), weapons, null, locos, gameData, commandSets, listOf(buttons)
    )
}

private val HUMAN_SIDE = GameSession.SideConfig(
    playerName = "Human", factionLabel = "Test",
    commandCenterTemplate = "HumanCC", factoryTemplate = "HumanFactory",
    supplyTemplate = "HumanSupply", haulerTemplate = "HumanHauler",
    supplySideDyMilli = 90_000L
)
private val AI_SIDE = GameSession.SideConfig(
    playerName = "CPU", factionLabel = "Test",
    commandCenterTemplate = "AiCC", factoryTemplate = "AiFactory",
    supplyTemplate = "AiSupply", haulerTemplate = "AiHauler",
    supplySideDyMilli = -90_000L
)
private val HUMAN_START = 100_000L to 100_000L
private val AI_START = 400_000L to 100_000L

private fun gameTestWorld(): SimWorld = SimWorld(ZhMap.parse(Fixtures.mapFile()))

private fun newSession(db: TemplateDb, maxTicks: Int = 60_000): GameSession = GameSession(
    db = db,
    world = gameTestWorld(),
    passability = null,
    humanSide = HUMAN_SIDE,
    aiSide = AI_SIDE,
    starts = listOf(HUMAN_START, AI_START),
    maxTicks = maxTicks
)

private fun testGameSetupAndSnapshot() {
    val db = gameTestDb()
    val s = newSession(db)
    Check.eq("game.setup.humanCash", 10_000, s.human.cash)
    Check.eq("game.setup.aiCash", 10_000, s.aiPlayer.cash)
    Check.eq("game.setup.humanBaseCount", 3, s.humanBaseIds.size)
    Check.eq("game.setup.aiBaseCount", 3, s.aiBaseIds.size)
    val cc = s.sim.entity(s.humanBaseIds[0])!!
    Check.eq("game.setup.ccAtStart", HUMAN_START, cc.xMilli to cc.yMilli)
    val fac = s.sim.entity(s.humanBaseIds[1])!!
    Check.eq(
        "game.setup.factoryTowardEnemy",
        (HUMAN_START.first + 90_000L) to HUMAN_START.second, fac.xMilli to fac.yMilli
    )
    val sup = s.sim.entity(s.humanBaseIds[2])!!
    Check.eq(
        "game.setup.supplySideways",
        HUMAN_START.first to (HUMAN_START.second + 90_000L), sup.xMilli to sup.yMilli
    )
    val snap = s.snapshot()
    Check.eq("game.snap.tick", 0, snap.tick)
    Check.eq("game.snap.outcome", GameSession.Outcome.ONGOING, snap.outcome)
    // 3 structures + 1 hauler per side; the fixture map contributes no
    // statics this DB can resolve.
    Check.eq("game.snap.entityCount", 8, snap.entities.size)
    Check.eq("game.snap.humanStructures", 3, snap.human.structureCount)
    Check.eq("game.snap.humanCombatUnits", 0, snap.human.combatUnitCount)
    Check.eq("game.snap.humanCash", 10_000, snap.human.cash)
    val hauler = snap.entities.first { it.ownerId == s.human.id && !it.isStructure }
    Check.eq("game.snap.haulerTemplate", "HumanHauler", hauler.templateName)
    Check.eq("game.snap.haulerHealth", 1000, hauler.healthPermille)
    Check.isTrue("game.snap.haulerSelectable", hauler.selectable)
    val aiView = snap.entities.first { it.ownerId == s.aiPlayer.id && it.isStructure }
    Check.isTrue("game.snap.enemyNotSelectable", !aiView.selectable)
}

private fun testGameOrders() {
    val db = gameTestDb()
    val s = newSession(db)
    val factoryId = s.humanBaseIds[1]
    // Produce one tank and wait for it (BuildTime 5.0 s = 150 ticks).
    Check.isTrue("game.orders.produceAccepted", s.enqueueProduction(factoryId, "HumanTank"))
    repeat(200) { s.step() }
    val tank = s.sim.combatUnitsOf(s.human.id).single()
    val spawnX = tank.xMilli
    val spawnY = tank.yMilli

    // Foreign / static / unknown ids are refused.
    val aiHauler = s.sim.entities.first { it.ownerId == s.aiPlayer.id && !it.isStatic }
    Check.eq("game.orders.moveForeign", 0, s.orderMove(listOf(aiHauler.id), 0, 0))
    Check.eq("game.orders.moveStatic", 0, s.orderMove(listOf(factoryId), 0, 0))
    Check.eq("game.orders.moveUnknown", 0, s.orderMove(listOf(999_999), 0, 0))
    Check.eq("game.orders.attackFriendlyTarget", 0, s.orderAttack(listOf(tank.id), tank.id))
    Check.eq("game.orders.attackUnknownTarget", 0, s.orderAttack(listOf(tank.id), 999_999))
    Check.eq("game.orders.attackEnemy", 1, s.orderAttack(listOf(tank.id), aiHauler.id))
    Check.isTrue(
        "game.orders.attackIsAttackMove",
        tank.order is Order.AttackMoveTo
    )

    // Stop clears the order.
    Check.eq("game.orders.stop", 1, s.orderStop(listOf(tank.id)))
    Check.eq("game.orders.stoppedOrder", Order.Idle, tank.order)

    // Move east: single unit takes formation offset (-25k, -25k); the
    // straight-line (no grid) arrival is exact.
    val destX = spawnX + 60_000L
    val destY = spawnY
    Check.eq("game.orders.moveAccepted", 1, s.orderMove(listOf(tank.id), destX, destY))
    var guard = 0
    while (tank.order != Order.Idle && guard < 600) {
        s.step()
        guard++
    }
    Check.eq("game.orders.arrivedIdle", Order.Idle, tank.order)
    Check.eq(
        "game.orders.arrivalPoint",
        (destX - 25_000L) to (destY - 25_000L), tank.xMilli to tank.yMilli
    )
    // Facing follows the movement direction: due east = 0 rad.
    val view = s.snapshot().entities.first { it.id == tank.id }
    Check.isTrue("game.orders.facingEast", kotlin.math.abs(view.facingRad) < 0.01f)
}

private fun testGameProduction() {
    val db = gameTestDb()
    val s = newSession(db)
    val humanFactory = s.humanBaseIds[1]
    val aiFactory = s.aiBaseIds[1]
    Check.eq(
        "game.prod.products",
        listOf("HumanTank", "HumanHauler"),
        s.productsOf(humanFactory).map { it.name }
    )
    Check.eq("game.prod.productsForeignFactory", 0, s.productsOf(aiFactory).size)
    Check.isTrue("game.prod.foreignFactoryRejected", !s.enqueueProduction(aiFactory, "HumanTank"))
    Check.isTrue("game.prod.unknownProductRejected", !s.enqueueProduction(humanFactory, "NoSuchUnit"))
    Check.isTrue("game.prod.wrongProductRejected", !s.enqueueProduction(humanFactory, "AiHauler"))
    Check.isTrue("game.prod.accepted", s.enqueueProduction(humanFactory, "HumanTank"))
    Check.eq("game.prod.cashDeducted", 10_000 - 500, s.human.cash)
    val queue = s.factoryQueue(humanFactory)
    Check.eq("game.prod.queueSize", 1, queue.size)
    Check.eq("game.prod.queueTemplate", "HumanTank", queue[0].templateName)
    Check.eq("game.prod.queueTotalTicks", 150, queue[0].totalTicks)
    // Drain the treasury: 19 more tanks fit (19 x 500 = 9500), #21 is refused.
    repeat(19) { s.enqueueProduction(humanFactory, "HumanTank") }
    Check.eq("game.prod.cashDrained", 0, s.human.cash)
    Check.isTrue("game.prod.unaffordableRejected", !s.enqueueProduction(humanFactory, "HumanTank"))
    Check.isTrue(
        "game.prod.rejectionEventLogged",
        s.sim.events.any { it is SimEvent.ProduceRejected && it.playerId == s.human.id }
    )
    // Rally point setter validates ownership too.
    Check.isTrue("game.prod.rallyForeignRejected", !s.setRallyPoint(aiFactory, 0, 0))
    Check.isTrue("game.prod.rallyAccepted", s.setRallyPoint(humanFactory, 123_000, 456_000))
}

private fun testGameAutoHaulJoin() {
    val db = gameTestDb()
    val s = newSession(db)
    val truck = s.sim.entities.first {
        it.ownerId == s.human.id && it.template.supplySpec != null
    }
    Check.isTrue("game.haul.startsHauling", truck.supplyPhase != null)
    s.sim.cancelSupplyHaul(truck)
    Check.isTrue("game.haul.cancelled", truck.supplyPhase == null)
    Check.eq("game.haul.idleAfterCancel", Order.Idle, truck.order)
    // One session step: the human assist re-enlists the idle hauler.
    s.step()
    Check.isTrue("game.haul.rejoinedByAssist", truck.supplyPhase != null)
    // Ordering the truck pulls it OUT of the loop until it idles again.
    Check.eq("game.haul.orderAccepted", 1, s.orderMove(listOf(truck.id), truck.xMilli + 30_000, truck.yMilli))
    Check.isTrue("game.haul.orderCancelsHaul", truck.supplyPhase == null)
}

private fun testGameTimeout() {
    val db = gameTestDb()
    val s = newSession(db, maxTicks = 10)
    s.run(50)
    Check.eq("game.timeout.tickFrozen", 10, s.tick)
    Check.eq("game.timeout.outcome", GameSession.Outcome.TIMEOUT, s.outcome())
    Check.isTrue("game.timeout.isOver", s.isOver)
}

/**
 * The scripted synthetic match: a fixed policy driving the human
 * through GameSession's public API only (produce + attack-move waves),
 * against the weak AI side, to a real elimination. Run twice: the
 * digests must be identical — the controller adds no nondeterminism.
 */
private fun runScriptedMatch(db: TemplateDb): Pair<GameSession, String> {
    val s = newSession(db)
    val factoryId = s.humanBaseIds[1]
    var guard = 0
    while (!s.isOver && guard < 60_000) {
        s.step()
        guard++
        if (s.tick % 15 == 0) {
            // Production: keep up to 2 tanks queued while affordable.
            while (s.factoryQueue(factoryId).count { it.templateName == "HumanTank" } < 2 &&
                s.human.cash >= 500
            ) {
                if (!s.enqueueProduction(factoryId, "HumanTank")) break
            }
            // Offense: every pair of idle tanks attack-moves the enemy anchor.
            val idle = s.sim.combatUnitsOf(s.human.id).filter { it.order == Order.Idle }
            if (idle.size >= 2) {
                s.orderAttackMove(idle.map { it.id }, AI_START.first, AI_START.second)
            }
        }
    }
    return s to s.digest()
}

private fun testGameScriptedMatch() {
    val db = gameTestDb()
    val (s1, d1) = runScriptedMatch(db)
    val (s2, d2) = runScriptedMatch(db)
    Check.eq("game.match.outcome", GameSession.Outcome.HUMAN_WON, s1.outcome())
    Check.isTrue("game.match.aiEliminated", s1.sim.isEliminated(s1.aiPlayer.id))
    val produced = s1.sim.events.filterIsInstance<SimEvent.FactoryProduceStart>()
        .count { it.playerId == s1.human.id && it.templateName == "HumanTank" }
    Check.isTrue("game.match.producedTanks", produced >= 2)
    Check.isTrue("game.match.deaths", s1.sim.totalDeaths >= 4)
    Check.eq("game.match.deterministic", d1, d2)
}
