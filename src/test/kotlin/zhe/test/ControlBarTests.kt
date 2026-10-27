package zhe.test

import zhe.game.GameSession
import zhe.game.SelectionModel
import zhe.gui.CommandButtonDb
import zhe.gui.CommandSetResolver
import zhe.gui.ControlBarModel
import zhe.gui.ControlBarSchemes
import zhe.gui.GuiRect
import zhe.gui.SchemePoint
import zhe.gui.WndParser
import zhe.ini.IniParser
import zhe.map.ZhMap
import zhe.sim.SimWorld
import zhe.sim.TemplateDb
import java.io.File

/**
 * Parity slice (Track B) — the original in-match control bar:
 *
 *  - scheme parsing over a verbatim-dialect fixture (the stage-1
 *    ControlBarScheme fixture: bare fields + ImagePart child);
 *  - the bar model over the REAL extracted Window\ControlBar.wnd
 *    (guarded like the slice-22/23 corpus tests: skipped when
 *    out/gui is absent; the ControlBarProbe in build.sh regenerates
 *    it every build and gates the same numbers);
 *  - CommandSet resolution over synthetic docs AND over the real
 *    extracted INI corpus + real TemplateDb (guarded on
 *    out/extract): a dozer, a war factory, a barracks, the GLA
 *    worker/arms dealer, and the sparse generic slots of a tank;
 *  - SelectionModel transitions over a synthetic GameSession:
 *    select/prune/primary, group move/stop dispatch, button press
 *    (produce immediate, build arming + placement completion,
 *    rally arming), and the unsupported kinds returning Unsupported
 *    (never a substitute order).
 */
fun testControlBar() {
    testSchemeSynthetic()
    testControlBarRealWnd()
    testCommandSetsSynthetic()
    testCommandSetsRealCorpus()
    testSelectionModel()
}

// ---------------------------------------------------------------- schemes

private fun testSchemeSynthetic() {
    val schemes = ControlBarSchemes.fromDocuments(listOf(IniParser.parse(Fixtures.iniText)))
    Check.eq("cbscheme.count", 1, schemes.size)
    val s = schemes.scheme("TestScheme")
    Check.isTrue("cbscheme.found", s != null)
    Check.eq("cbscheme.side", "America", s?.side)
    Check.eq("cbscheme.res", SchemePoint(1640, 720), s?.screenCreationRes)
    Check.eq("cbscheme.parts", 1, s?.imageParts?.size)
    Check.eq("cbscheme.part.pos", SchemePoint(1, 2), s?.imageParts?.firstOrNull()?.position)
    Check.eq("cbscheme.part.image", "TestImage", s?.imageParts?.firstOrNull()?.imageName)
    Check.eq("cbscheme.noRegions", 0, s?.regions?.size)
}

// ---------------------------------------------------------------- the bar (real .wnd)

private fun testControlBarRealWnd() {
    val file = File("out/gui/Window/ControlBar.wnd")
    if (!file.isFile) {
        println("  (out/gui not present; control bar model checks skipped)")
        return
    }
    val parsed = WndParser.parseBytes(file.readBytes(), "Window\\ControlBar.wnd")
    Check.eq("cbbar.windows", 98, parsed.windowCount)
    val bar = ControlBarModel.build(parsed, "Window\\ControlBar.wnd", null, null, null)
    Check.eq("cbbar.design", 800 to 600, bar.designWidth to bar.designHeight)
    Check.eq("cbbar.commandSlots", 14, bar.commandSlots.size)
    Check.eq("cbbar.queueSlots", 9, bar.queueSlots.size)
    Check.eq("cbbar.slot1Rect", GuiRect(223, 494, 273, 538), bar.slotRect(1))
    Check.eq("cbbar.slot14Rect", GuiRect(553, 545, 603, 589), bar.slotRect(14))
    Check.eq("cbbar.commandWindowRect", GuiRect(189, 492, 606, 592), bar.commandWindow?.rect)
    Check.eq("cbbar.cameoRect", GuiRect(622, 484, 713, 553), bar.cameoWindow?.rect)
    Check.isTrue("cbbar.moneyPresent", bar.control("MoneyDisplay") != null)
    Check.isTrue("cbbar.powerPresent", bar.control("PowerWindow") != null)
    Check.isTrue("cbbar.idleWorkerPresent", bar.control("ButtonIdleWorker") != null)
    Check.isTrue("cbbar.optionsPresent", bar.control("ButtonOptions") != null)
    Check.isTrue("cbbar.underConstructionPresent", bar.control("UnderConstructionWindow") != null)
}

// ---------------------------------------------------------------- command sets, synthetic

private val CB_OBJECTS = """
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
    Object TestTank
      Side = Test
      BuildCost = 500
      BuildTime = 5.0
      KindOf = VEHICLE SELECTABLE CAN_ATTACK
      CommandSet = TestTankCommandSet
      Body = ActiveBody ModuleTag_01
        MaxHealth = 400.0
      End
    End
    """.trimIndent()

private val CB_SETS = """
    CommandSet TestFactoryCommandSet
      1 = Command_BuildTestTank
      11 = Command_SetRallyPointTest
      14 = Command_SellTest
    End
    CommandSet TestTankCommandSet
      11 = Command_AttackMoveTest
      13 = Command_GuardTest
      14 = Command_StopTest
    End
    """.trimIndent()

private val CB_BUTTONS = """
    CommandButton Command_BuildTestTank
      Command = UNIT_BUILD
      Object = TestTank
      TextLabel = CONTROLBAR:BuildTestTank
      ButtonImage = SATestTank
      ButtonBorderType = BUILD
    End
    CommandButton Command_SetRallyPointTest
      Command = SET_RALLY_POINT
      Options = NEED_TARGET_POS
      TextLabel = CONTROLBAR:SetRallyPoint
      ButtonImage = SSRally
      ButtonBorderType = SYSTEM
    End
    CommandButton Command_SellTest
      Command = SELL
      TextLabel = CONTROLBAR:Sell
      ButtonImage = SSSell2
      ButtonBorderType = SYSTEM
    End
    CommandButton Command_AttackMoveTest
      Command = ATTACK_MOVE
      Options = OK_FOR_MULTI_SELECT NEED_TARGET_POS
      TextLabel = CONTROLBAR:AttackMove
    End
    CommandButton Command_GuardTest
      Command = GUARD
      Options = OK_FOR_MULTI_SELECT NEED_TARGET_POS
      TextLabel = CONTROLBAR:Guard
    End
    CommandButton Command_StopTest
      Command = STOP
      TextLabel = CONTROLBAR:Stop
    End
    """.trimIndent()

private fun cbSyntheticDb(): TemplateDb {
    val gameData = IniParser.parse("GameData\n  DefaultStartingCash = 10000\n  ValuePerSupplyBox = 75\nEnd\n")
    return TemplateDb.fromDocuments(
        listOf(IniParser.parse(CB_OBJECTS)), null, null, null, gameData,
        IniParser.parse(CB_SETS), listOf(IniParser.parse(CB_BUTTONS))
    )
}

private fun testCommandSetsSynthetic() {
    val db = cbSyntheticDb()
    val buttonDb = CommandButtonDb.fromDocuments(
        listOf(IniParser.parse(CB_BUTTONS)), listOf(IniParser.parse(CB_SETS))
    )
    Check.eq("cbsets.buttonCount", 6, buttonDb.buttonCount)
    Check.eq("cbsets.setCount", 2, buttonDb.setCount)
    val resolver = CommandSetResolver(db, buttonDb, null, null)
    Check.eq("cbsets.factorySetName", "TestFactoryCommandSet", resolver.setNameFor("TestFactory"))

    val factory = resolver.resolveTemplate("TestFactory")
    Check.isTrue("cbsets.factoryPage", factory != null)
    Check.eq("cbsets.factorySlots", listOf(1, 11, 14), factory?.buttons?.map { it.slot })
    Check.eq("cbsets.factoryFirstKind", "UNIT_BUILD", factory?.buttons?.firstOrNull()?.def?.command)
    // No string table: the key-tail fallback labels the button.
    Check.eq("cbsets.factoryFirstLabel", "BuildTestTank", factory?.buttons?.firstOrNull()?.label)
    Check.eq("cbsets.factoryRallyNeedsTarget", true, factory?.buttonAt(11)?.def?.needsTargetPos)
    Check.eq("cbsets.factoryMissing", 0, factory?.missingButtons?.size)

    val tank = resolver.resolveTemplate("TestTank")
    Check.eq("cbsets.tankSlots", listOf(11, 13, 14), tank?.buttons?.map { it.slot })
    Check.eq("cbsets.tankMaxSlot", 14, tank?.maxSlot)
    Check.eq("cbsets.unknownTemplate", null, resolver.resolveTemplate("NoSuchThing"))
}

// ---------------------------------------------------------------- command sets, real corpus

/**
 * The retail chain over the real extract set (guarded): the exact
 * templates the device build will show. Every count below was
 * measured from Data_INI_CommandSet.ini / CommandButton.ini, not
 * assumed (see ControlBarProbe output in build logs).
 */
private fun testCommandSetsRealCorpus() {
    val dir = File("out/extract")
    if (!dir.isDirectory) {
        println("  (out/extract not present; real-corpus command set checks skipped)")
        return
    }
    val db = TemplateDb.load(dir)
    val buttonDb = CommandButtonDb.load(dir)
    Check.isTrue("cbcorpus.buttons>=800", buttonDb.buttonCount >= 800)
    Check.isTrue("cbcorpus.sets>=400", buttonDb.setCount >= 400)
    val resolver = CommandSetResolver(db, buttonDb, null, null)

    val dozer = resolver.resolveTemplate("AmericaVehicleDozer")
    Check.eq("cbcorpus.dozerSet", "AmericaDozerCommandSet", dozer?.setName)
    Check.eq("cbcorpus.dozerCount", 12, dozer?.buttons?.size)
    Check.eq(
        "cbcorpus.dozerFirst", "Command_ConstructAmericaPowerPlant",
        dozer?.buttons?.firstOrNull()?.def?.name
    )
    Check.eq(
        "cbcorpus.dozerFirstTarget", "AmericaPowerPlant",
        dozer?.buttons?.firstOrNull()?.def?.objectName
    )
    // The dozer set is SPARSE (slots 1-9, 11, 13, 14): eleven
    // DOZER_CONSTRUCT buttons plus slot 14's FIRE_WEAPON mine-disarm.
    Check.eq("cbcorpus.dozerSlots", listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 11, 13, 14), dozer?.buttons?.map { it.slot })
    Check.eq(
        "cbcorpus.dozerConstructCount", 11,
        dozer?.buttons?.count { it.def.command == "DOZER_CONSTRUCT" }
    )
    Check.eq("cbcorpus.dozerLastKind", "FIRE_WEAPON", dozer?.buttons?.lastOrNull()?.def?.command)

    val factory = resolver.resolveTemplate("AmericaWarFactory")
    Check.eq("cbcorpus.factoryCount", 12, factory?.buttons?.size)
    Check.eq("cbcorpus.factorySlots", listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 11, 13, 14), factory?.buttons?.map { it.slot })
    Check.eq(
        "cbcorpus.factoryKinds",
        listOf(
            "UNIT_BUILD", "UNIT_BUILD", "UNIT_BUILD", "UNIT_BUILD", "UNIT_BUILD",
            "UNIT_BUILD", "UNIT_BUILD", "UNIT_BUILD",
            "PLAYER_UPGRADE", "PLAYER_UPGRADE", "SET_RALLY_POINT", "SELL"
        ),
        factory?.buttons?.map { it.def.command }
    )
    Check.eq("cbcorpus.factoryRallySlot", 13, factory?.buttons?.firstOrNull { it.def.command == "SET_RALLY_POINT" }?.slot)
    Check.eq("cbcorpus.factorySellSlot", 14, factory?.buttons?.firstOrNull { it.def.command == "SELL" }?.slot)

    val barracks = resolver.resolveTemplate("AmericaBarracks")
    Check.eq("cbcorpus.barracksCount", 9, barracks?.buttons?.size)
    Check.eq("cbcorpus.barracksSlots", listOf(1, 2, 3, 4, 6, 7, 8, 13, 14), barracks?.buttons?.map { it.slot })
    Check.eq(
        "cbcorpus.barracksFirstTarget", "AmericaInfantryRanger",
        barracks?.buttons?.firstOrNull()?.def?.objectName
    )

    val worker = resolver.resolveTemplate("GLAInfantryWorker")
    Check.eq("cbcorpus.workerCount", 12, worker?.buttons?.size)
    Check.eq("cbcorpus.workerSlots", listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 13, 14), worker?.buttons?.map { it.slot })

    val arms = resolver.resolveTemplate("GLAArmsDealer")
    Check.eq("cbcorpus.armsCount", 14, arms?.buttons?.size)
    Check.eq("cbcorpus.armsMaxSlot", 14, arms?.maxSlot)

    val crusader = resolver.resolveTemplate("AmericaTankCrusader")
    Check.eq("cbcorpus.crusaderSlots", listOf(1, 2, 3, 11, 13, 14), crusader?.buttons?.map { it.slot })
    Check.eq(
        "cbcorpus.crusaderSystemKinds",
        listOf("ATTACK_MOVE", "GUARD", "STOP"),
        crusader?.buttons?.filter { it.slot >= 11 }?.map { it.def.command }
    )

    val cc = resolver.resolveTemplate("AmericaCommandCenter")
    Check.eq("cbcorpus.ccCount", 11, cc?.buttons?.size)
    Check.eq("cbcorpus.ccSlots", listOf(1, 2, 4, 5, 6, 7, 8, 9, 10, 13, 14), cc?.buttons?.map { it.slot })
    Check.eq("cbcorpus.ccFirstKind", "UNIT_BUILD", cc?.buttons?.firstOrNull()?.def?.command)
    Check.eq(
        "cbcorpus.ccFirstTarget", "AmericaVehicleDozer",
        cc?.buttons?.firstOrNull()?.def?.objectName
    )
    Check.isTrue(
        "cbcorpus.ccHasSpecialPower",
        cc?.buttons?.any { it.def.command == "SPECIAL_POWER" } == true
    )
}

// ---------------------------------------------------------------- selection model

private val SEL_OBJECTS = """
    Object SelCC
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      CommandSet = SelCCCommandSet
      Body = ActiveBody ModuleTag_01
        MaxHealth = 2000.0
      End
    End
    Object SelFactory
      Side = Test
      BuildCost = 2000
      BuildTime = 30.0
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      CommandSet = SelFactoryCommandSet
      Body = ActiveBody ModuleTag_01
        MaxHealth = 2000.0
      End
    End
    Object SelSupply
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 2000.0
      End
    End
    Object SelTank
      Side = Test
      BuildCost = 500
      BuildTime = 5.0
      KindOf = VEHICLE SELECTABLE CAN_ATTACK
      CommandSet = SelTankCommandSet
      WeaponSet
        Conditions = None
        Weapon = PRIMARY TestGun
      End
      Body = ActiveBody ModuleTag_01
        MaxHealth = 400.0
      End
      Locomotor = SET_NORMAL TestLoco
    End
    Object SelHauler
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
    Object SelEnemyCC
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 5.0
      End
    End
    Object SelEnemyFactory
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 5.0
      End
    End
    Object SelEnemySupply
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 5.0
      End
    End
    """.trimIndent()

private val SEL_SETS = """
    CommandSet SelCCCommandSet
      1 = Command_BuildSelFactoryUnit
    End
    CommandSet SelFactoryCommandSet
      1 = Command_BuildSelTank
      11 = Command_SetRallyPointTest
      14 = Command_SellTest
    End
    CommandSet SelTankCommandSet
      11 = Command_AttackMoveTest
      13 = Command_GuardTest
      14 = Command_StopTest
    End
    """.trimIndent()

private val SEL_BUTTONS = """
    CommandButton Command_BuildSelFactoryUnit
      Command = UNIT_BUILD
      Object = SelFactory
    End
    CommandButton Command_BuildSelTank
      Command = UNIT_BUILD
      Object = SelTank
      TextLabel = CONTROLBAR:BuildSelTank
    End
    CommandButton Command_SetRallyPointTest
      Command = SET_RALLY_POINT
      Options = NEED_TARGET_POS
    End
    CommandButton Command_SellTest
      Command = SELL
    End
    CommandButton Command_AttackMoveTest
      Command = ATTACK_MOVE
      Options = OK_FOR_MULTI_SELECT NEED_TARGET_POS
    End
    CommandButton Command_GuardTest
      Command = GUARD
      Options = OK_FOR_MULTI_SELECT NEED_TARGET_POS
    End
    CommandButton Command_StopTest
      Command = STOP
    End
    """.trimIndent()

private fun selDb(): TemplateDb {
    val weapons = IniParser.parse(
        "Weapon TestGun\n  PrimaryDamage = 10.0\n  AttackRange = 150.0\n" +
            "  DamageType = ARMOR_PIERCING\n  DelayBetweenShots = 1000\n  WeaponSpeed = 1000\nEnd\n"
    )
    val locos = IniParser.parse(
        "Locomotor TestLoco\n  Speed = 30\nEnd\nLocomotor TestTruckLoco\n  Speed = 60\nEnd\n"
    )
    val gameData = IniParser.parse("GameData\n  DefaultStartingCash = 10000\n  ValuePerSupplyBox = 75\nEnd\n")
    return TemplateDb.fromDocuments(
        listOf(IniParser.parse(SEL_OBJECTS)), weapons, null, locos, gameData,
        IniParser.parse(SEL_SETS), listOf(IniParser.parse(SEL_BUTTONS))
    )
}

private fun selSession(db: TemplateDb): GameSession = GameSession(
    db = db,
    world = SimWorld(ZhMap.parse(Fixtures.mapFile())),
    passability = null,
    humanSide = GameSession.SideConfig(
        playerName = "Human", factionLabel = "Test",
        commandCenterTemplate = "SelCC", factoryTemplate = "SelFactory",
        supplyTemplate = "SelSupply", haulerTemplate = "SelHauler",
        supplySideDyMilli = 90_000L
    ),
    aiSide = GameSession.SideConfig(
        playerName = "CPU", factionLabel = "Test",
        commandCenterTemplate = "SelEnemyCC", factoryTemplate = "SelEnemyFactory",
        supplyTemplate = "SelEnemySupply", haulerTemplate = "SelHauler",
        supplySideDyMilli = -90_000L
    ),
    starts = listOf(100_000L to 100_000L, 400_000L to 100_000L)
)

private fun testSelectionModel() {
    val db = selDb()
    val session = selSession(db)
    val model = SelectionModel(session)
    val resolver = CommandSetResolver(
        db,
        CommandButtonDb.fromDocuments(
            listOf(IniParser.parse(SEL_BUTTONS)), listOf(IniParser.parse(SEL_SETS))
        ),
        null, null
    )
    val snap = session.snapshot()
    val factoryId = session.humanBaseIds[1]
    val ccId = session.humanBaseIds[0]
    val enemyCcId = session.aiBaseIds[0]

    // Selection admits only human-owned (selectable) entities.
    model.select(snap, listOf(factoryId, enemyCcId))
    Check.eq("sel.onlyOwn", listOf(factoryId), model.selectedIds)
    Check.eq("sel.primary", factoryId, model.primary(snap)?.id)

    // The primary's bar page resolves through the resolver.
    val page = model.barPage(resolver, snap)
    Check.eq("sel.pageSet", "SelFactoryCommandSet", page?.setName)
    Check.eq("sel.pageSlots", listOf(1, 11, 14), page?.buttons?.map { it.slot })

    // UNIT_BUILD press: immediate production through the session.
    val buildBtn = page!!.buttonAt(1)!!
    val r1 = model.pressButton(buildBtn, snap)
    Check.isTrue("sel.pressProduceApplied", r1 is SelectionModel.PressResult.Applied)
    Check.eq("sel.queueAfterPress", 1, session.factoryQueue(factoryId).size)
    Check.eq("sel.cashAfterPress", 10_000 - 500, session.human.cash)

    // SET_RALLY_POINT press: arms, ground click completes.
    val rallyBtn = page.buttonAt(11)!!
    val r2 = model.pressButton(rallyBtn, snap)
    Check.isTrue("sel.pressRallyArmed", r2 is SelectionModel.PressResult.Armed)
    Check.isTrue("sel.pendingArmed", model.hasPendingTarget)
    val r3 = model.issueTarget(111_000, 222_000)
    Check.isTrue("sel.rallyApplied", r3 is SelectionModel.OrderResult.Applied)
    Check.isTrue("sel.pendingCleared", !model.hasPendingTarget)

    // SELL press: Unsupported — never a substitute action.
    val sellBtn = page.buttonAt(14)!!
    val r4 = model.pressButton(sellBtn, snap)
    Check.isTrue("sel.sellUnsupported", r4 is SelectionModel.PressResult.Unsupported)

    // Produce a tank, then exercise group orders on it.
    session.run(200)
    val snap2 = session.snapshot()
    val tank = snap2.entities.firstOrNull {
        it.ownerId == session.human.id && it.templateName == "SelTank"
    }
    Check.isTrue("sel.tankProduced", tank != null)
    if (tank == null) return
    model.select(snap2, listOf(tank.id))
    Check.eq("sel.tankSelected", listOf(tank.id), model.selectedIds)
    val tankPage = model.barPage(resolver, snap2)
    Check.eq("sel.tankPageSlots", listOf(11, 13, 14), tankPage?.buttons?.map { it.slot })

    val mv = model.orderMoveSelected(tank.xMilli + 40_000, tank.yMilli)
    Check.isTrue("sel.moveApplied", mv is SelectionModel.OrderResult.Applied)
    // GameSession applies its formation offset: a lone unit is index 0,
    // offset (-25_000, -25_000) — the order is the session's, verbatim.
    Check.eq(
        "sel.tankOrder",
        zhe.sim.Order.MoveTo(tank.xMilli + 40_000 - 25_000, tank.yMilli - 25_000),
        session.sim.entity(tank.id)?.order
    )

    // ATTACK_MOVE button arms and completes onto the selection.
    val amBtn = tankPage!!.buttonAt(11)!!
    val r5 = model.pressButton(amBtn, snap2)
    Check.isTrue("sel.attackMoveArmed", r5 is SelectionModel.PressResult.Armed)
    val r6 = model.issueTarget(tank.xMilli + 80_000, tank.yMilli)
    Check.isTrue("sel.attackMoveApplied", r6 is SelectionModel.OrderResult.Applied)
    Check.isTrue(
        "sel.tankAttackMoving",
        session.sim.entity(tank.id)?.order.toString().startsWith("AttackMoveTo")
    )

    // GUARD button: Unsupported. STOP button: applied, order back to Idle.
    val guardBtn = tankPage.buttonAt(13)!!
    val r7 = model.pressButton(guardBtn, snap2)
    Check.isTrue("sel.guardUnsupported", r7 is SelectionModel.PressResult.Unsupported)
    val stopBtn = tankPage.buttonAt(14)!!
    val r8 = model.pressButton(stopBtn, snap2)
    Check.isTrue("sel.stopApplied", r8 is SelectionModel.PressResult.Applied)
    Check.eq("sel.tankIdle", "Idle", session.sim.entity(tank.id)?.order.toString())

    // Direct unsupported intents.
    Check.isTrue(
        "sel.intentSellUnsupported",
        model.issue(SelectionModel.OrderIntent.Sell(factoryId)) is SelectionModel.OrderResult.Unsupported
    )
    Check.isTrue(
        "sel.intentGuardUnsupported",
        model.issue(SelectionModel.OrderIntent.Guard(listOf(tank.id), 0, 0)) is SelectionModel.OrderResult.Unsupported
    )
    Check.isTrue(
        "sel.intentCancelQueueUnsupported",
        model.issue(SelectionModel.OrderIntent.CancelQueueItem(factoryId, 0)) is SelectionModel.OrderResult.Unsupported
    )

    // Additive selection + prune after the tank dies out of the snapshot rule:
    // selecting a foreign entity additively changes nothing.
    model.select(snap2, listOf(enemyCcId), additive = true)
    Check.eq("sel.additiveForeignIgnored", listOf(tank.id), model.selectedIds)
    // The command center's page: a single UNIT_BUILD button (its factory-unit).
    model.select(snap2, listOf(ccId))
    val ccPage = model.barPage(resolver, snap2)
    Check.eq("sel.ccPageSet", "SelCCCommandSet", ccPage?.setName)
    Check.eq("sel.ccPageButtons", 1, ccPage?.buttons?.size)

    model.clearSelection()
    Check.eq("sel.cleared", 0, model.selectedIds.size)
    Check.eq("sel.primaryNone", null, model.primary(snap2)?.id)
}
