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
 *    (never a substitute order);
 *  - slice 28 completeness: sell (default + RefundValue rules,
 *    power unwind), queue cancel (unit + research, refund
 *    fractions), guard (chase / return / no-pursuit / flying-only),
 *    science purchase (Science.ini rules), and targeted
 *    SPECIAL_POWER through the structure-superweapon flow — each
 *    over its own synthetic session, plus the real-corpus science
 *    census (guarded on out/extract).
 */
fun testControlBar() {
    testSchemeSynthetic()
    testControlBarRealWnd()
    testCommandSetsSynthetic()
    testCommandSetsRealCorpus()
    testSelectionModel()
    testSlice28Sell()
    testSlice28CancelQueue()
    testSlice28Guard()
    testSlice28Science()
    testSlice28TargetedPower()
    testSlice28RealCorpus()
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

    // SELL press is exercised at the END of this test (slice 28
    // made it real: it removes the factory, which the steps below
    // still need). A sell aimed at a FOREIGN structure is refused.
    Check.isTrue(
        "sel.sellForeignRejected",
        model.issue(SelectionModel.OrderIntent.Sell(enemyCcId)) is SelectionModel.OrderResult.Rejected
    )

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

    // GUARD button (slice 28): arms, the ground click anchors the
    // stance, and the tank's order becomes the kernel GuardTo.
    val guardBtn = tankPage.buttonAt(13)!!
    val r7 = model.pressButton(guardBtn, snap2)
    Check.isTrue("sel.guardArmed", r7 is SelectionModel.PressResult.Armed)
    val r7b = model.issueTarget(tank.xMilli + 10_000, tank.yMilli)
    Check.isTrue("sel.guardApplied", r7b is SelectionModel.OrderResult.Applied)
    Check.isTrue(
        "sel.tankGuarding",
        session.sim.entity(tank.id)?.order is zhe.sim.Order.GuardTo
    )
    // STOP button: applied, the guard stance ends, order back to Idle.
    val stopBtn = tankPage.buttonAt(14)!!
    val r8 = model.pressButton(stopBtn, snap2)
    Check.isTrue("sel.stopApplied", r8 is SelectionModel.PressResult.Applied)
    Check.eq("sel.tankIdle", "Idle", session.sim.entity(tank.id)?.order.toString())

    // Slice 28 intents on empty state refuse honestly (no fakes):
    // the factory queue is empty by now, so a cancel is Rejected.
    Check.isTrue(
        "sel.intentCancelEmptyRejected",
        model.issue(SelectionModel.OrderIntent.CancelQueueItem(factoryId, 0)) is SelectionModel.OrderResult.Rejected
    )

    // SELL press on the factory (slice 28): applied for the
    // GameData default — SelFactory declares no RefundValue and
    // this fixture's GameData declares no SellPercentage, so the
    // refund is the measured retail default, 50% of 2000 = 1000.
    model.select(snap2, listOf(factoryId))
    val factoryPage2 = model.barPage(resolver, snap2)
    val sellBtn = factoryPage2!!.buttonAt(14)!!
    val cashBeforeSell = session.human.cash
    val r9 = model.pressButton(sellBtn, snap2)
    Check.isTrue("sel.sellApplied", r9 is SelectionModel.PressResult.Applied)
    Check.eq("sel.sellRefund", cashBeforeSell + 1000, session.human.cash)
    Check.eq("sel.factoryGone", false, session.sim.entity(factoryId)?.alive)
    // Restore the tank selection for the additive-selection checks below.
    model.select(snap2, listOf(tank.id))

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

// ---------------------------------------------------------------- slice 28 fixtures

private val S28_OBJECTS = """
    Object S28CC
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      CommandSet = S28CCCommandSet
      Body = ActiveBody ModuleTag_01
        MaxHealth = 2000.0
      End
    End
    Object S28Factory
      Side = Test
      BuildCost = 2000
      BuildTime = 30.0
      EnergyProduction = -5
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      CommandSet = S28FactoryCommandSet
      Body = ActiveBody ModuleTag_01
        MaxHealth = 2000.0
      End
    End
    Object S28Supply
      Side = Test
      BuildCost = 2000
      BuildTime = 30.0
      RefundValue = 400
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      CommandSet = S28SupplyCommandSet
      Body = ActiveBody ModuleTag_01
        MaxHealth = 2000.0
      End
    End
    Object S28Plant
      Side = Test
      BuildCost = 1000
      BuildTime = 10.0
      EnergyProduction = 10
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 1000.0
      End
    End
    Object S28Tank
      Side = Test
      BuildCost = 500
      BuildTime = 5.0
      VisionRange = 250.0
      KindOf = VEHICLE SELECTABLE CAN_ATTACK
      CommandSet = S28TankCommandSet
      WeaponSet
        Conditions = None
        Weapon = PRIMARY TestGun
      End
      Body = ActiveBody ModuleTag_01
        MaxHealth = 400.0
      End
      Locomotor = SET_NORMAL TestLoco
    End
    Object S28Jet
      Side = Test
      BuildCost = 1000
      BuildTime = 5.0
      VisionRange = 250.0
      KindOf = VEHICLE AIRCRAFT SELECTABLE CAN_ATTACK
      WeaponSet
        Conditions = None
        Weapon = PRIMARY TestGun
      End
      Body = ActiveBody ModuleTag_01
        MaxHealth = 300.0
      End
      Locomotor = SET_NORMAL TestJetLoco
    End
    Object S28Hauler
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
    Object S28BeamRemnant
      Side = Test
      KindOf = SELECTABLE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 100.0
      End
      Behavior = FireWeaponUpdate ModuleTag_02
        Weapon = S28BeamWeapon
      End
    End
    Object S28Beam
      Side = Test
      BuildCost = 5000
      BuildTime = 30.0
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      CommandSet = S28BeamCommandSet
      Body = ActiveBody ModuleTag_01
        MaxHealth = 2000.0
      End
      Behavior = ParticleUplinkCannonUpdate ModuleTag_77
        SpecialPowerTemplate = SuperweaponS28Beam
        DamagePulseRemnantObjectName = S28BeamRemnant
        TotalDamagePulses = 4
        DamagePerSecond = 400.0
        TotalFiringTime = 10000
        DamageRadiusScalar = 3.4
        DamageType = PARTICLE_BEAM
      End
    End
    Object S28EnemyCC
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 5.0
      End
    End
    Object S28EnemyFactory
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 5.0
      End
    End
    Object S28EnemySupply
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 5.0
      End
    End
    """.trimIndent()

private val S28_SETS = """
    CommandSet S28CCCommandSet
      14 = Command_S28Sell
    End
    CommandSet S28FactoryCommandSet
      1 = Command_BuildS28Tank
      2 = Command_ResearchS28Optics
      3 = Command_PurchaseScienceS28Armor
      11 = Command_CancelUnitCreate
      12 = Command_CancelUpgradeCreate
      14 = Command_S28Sell
    End
    CommandSet S28SupplyCommandSet
      14 = Command_S28Sell
    End
    CommandSet S28TankCommandSet
      10 = Command_S28GuardFlying
      11 = Command_S28AttackMove
      12 = Command_S28Guard
      13 = Command_S28GuardNoPursuit
      14 = Command_S28Stop
    End
    CommandSet S28BeamCommandSet
      1 = Command_FireS28Beam
      2 = Command_S28ForeignPower
      14 = Command_S28Sell
    End
    """.trimIndent()

private val S28_BUTTONS = """
    CommandButton Command_S28Sell
      Command = SELL
      TextLabel = CONTROLBAR:Sell
    End
    CommandButton Command_BuildS28Tank
      Command = UNIT_BUILD
      Object = S28Tank
    End
    CommandButton Command_ResearchS28Optics
      Command = PLAYER_UPGRADE
      Upgrade = Upgrade_S28Optics
    End
    CommandButton Command_PurchaseScienceS28Armor
      Command = PURCHASE_SCIENCE
      Science = SCIENCE_S28Armor
    End
    CommandButton Command_CancelUnitCreate
      Command = CANCEL_UNIT_BUILD
    End
    CommandButton Command_CancelUpgradeCreate
      Command = CANCEL_UPGRADE
    End
    CommandButton Command_S28AttackMove
      Command = ATTACK_MOVE
      Options = OK_FOR_MULTI_SELECT NEED_TARGET_POS
    End
    CommandButton Command_S28Guard
      Command = GUARD
      Options = OK_FOR_MULTI_SELECT NEED_TARGET_POS
    End
    CommandButton Command_S28GuardNoPursuit
      Command = GUARD_WITHOUT_PURSUIT
      Options = OK_FOR_MULTI_SELECT NEED_TARGET_POS
    End
    CommandButton Command_S28GuardFlying
      Command = GUARD_FLYING_UNITS_ONLY
      Options = OK_FOR_MULTI_SELECT NEED_TARGET_POS
    End
    CommandButton Command_S28Stop
      Command = STOP
    End
    CommandButton Command_FireS28Beam
      Command = SPECIAL_POWER
      SpecialPower = SuperweaponS28Beam
      Options = NEED_TARGET_POS
    End
    CommandButton Command_S28ForeignPower
      Command = SPECIAL_POWER
      SpecialPower = SuperweaponS28CcOnly
      Options = NEED_TARGET_POS
    End
    """.trimIndent()

private val S28_SCIENCES = """
    Science SCIENCE_TEST
      PrerequisiteSciences = None
      SciencePurchasePointCost = 0
      IsGrantable = No
    End
    Science SCIENCE_Rank1
      PrerequisiteSciences = None
      SciencePurchasePointCost = 0
      IsGrantable = No
    End
    Science SCIENCE_S28Armor
      PrerequisiteSciences = SCIENCE_TEST SCIENCE_Rank1
      SciencePurchasePointCost = 1
      IsGrantable = Yes
    End
    Science SCIENCE_S28Expensive
      PrerequisiteSciences = SCIENCE_TEST
      SciencePurchasePointCost = 3
      IsGrantable = Yes
    End
    """.trimIndent()

private fun s28Db(): TemplateDb {
    val weapons = IniParser.parse(
        "Weapon TestGun\n  PrimaryDamage = 10.0\n  AttackRange = 150.0\n" +
            "  DamageType = ARMOR_PIERCING\n  DelayBetweenShots = 1000\n  WeaponSpeed = 1000\nEnd\n" +
            "Weapon S28BeamWeapon\n  PrimaryDamage = 5.0\n  PrimaryDamageRadius = 10.0\n" +
            "  AttackRange = 0.0\n  DamageType = PARTICLE_BEAM\n  DelayBetweenShots = 1000\n  WeaponSpeed = 1000\nEnd\n"
    )
    val locos = IniParser.parse(
        "Locomotor TestLoco\n  Speed = 30\nEnd\n" +
            "Locomotor TestTruckLoco\n  Speed = 60\nEnd\n" +
            "Locomotor TestJetLoco\n  Speed = 60\nEnd\n"
    )
    val gameData = IniParser.parse(
        "GameData\n  DefaultStartingCash = 10000\n  ValuePerSupplyBox = 75\n  SellPercentage = 50%\nEnd\n"
    )
    val upgrades = IniParser.parse(
        "Upgrade Upgrade_S28Optics\n  Type = PLAYER\n  BuildCost = 300\n  BuildTime = 5.0\nEnd\n"
    )
    val powers = IniParser.parse(
        "SpecialPower SuperweaponS28Beam\n  ReloadTime = 5000\nEnd\n"
    )
    return TemplateDb.fromDocuments(
        objectDocs = listOf(IniParser.parse(S28_OBJECTS)),
        weaponDoc = weapons,
        armorDoc = null,
        locomotorDoc = locos,
        gameDataDoc = gameData,
        commandSetDoc = IniParser.parse(S28_SETS),
        commandButtonDocs = listOf(IniParser.parse(S28_BUTTONS)),
        specialPowerDoc = powers,
        upgradeDoc = upgrades,
        scienceDoc = IniParser.parse(S28_SCIENCES)
    )
}

private fun s28Session(db: TemplateDb): GameSession = GameSession(
    db = db,
    world = SimWorld(ZhMap.parse(Fixtures.mapFile())),
    passability = null,
    humanSide = GameSession.SideConfig(
        playerName = "Human", factionLabel = "Test",
        commandCenterTemplate = "S28CC", factoryTemplate = "S28Factory",
        supplyTemplate = "S28Supply", haulerTemplate = "S28Hauler",
        supplySideDyMilli = 90_000L
    ),
    aiSide = GameSession.SideConfig(
        playerName = "CPU", factionLabel = "Test",
        commandCenterTemplate = "S28EnemyCC", factoryTemplate = "S28EnemyFactory",
        supplyTemplate = "S28EnemySupply", haulerTemplate = "S28Hauler",
        supplySideDyMilli = -90_000L
    ),
    starts = listOf(100_000L to 100_000L, 400_000L to 100_000L)
)

private fun s28Resolver(db: TemplateDb): CommandSetResolver = CommandSetResolver(
    db,
    CommandButtonDb.fromDocuments(
        listOf(IniParser.parse(S28_BUTTONS)), listOf(IniParser.parse(S28_SETS))
    ),
    null, null
)

/** Produce one S28Tank for the human and return its entity id (fresh from the snapshot). */
private fun s28ProduceTank(session: GameSession): Int {
    val factoryId = session.humanBaseIds[1]
    Check.isTrue("s28.tankEnqueued", session.enqueueProduction(factoryId, "S28Tank"))
    session.run(250)
    val tank = session.snapshot().entities.firstOrNull {
        it.ownerId == session.human.id && it.templateName == "S28Tank"
    }
    Check.isTrue("s28.tankProduced", tank != null)
    return tank!!.id
}

// ---------------------------------------------------------------- slice 28: sell

private fun testSlice28Sell() {
    val db = s28Db()
    Check.eq("s28.sellPctParsed", 5_000, db.sellPercentageTenThousandths)
    Check.eq("s28.factoryRefundDefault", 0, db.objectTemplate("S28Factory")?.refundValue)
    Check.eq("s28.supplyRefundExplicit", 400, db.objectTemplate("S28Supply")?.refundValue)

    // Default rule: 50% of BuildCost, queue dropped without refund,
    // structure gone from the snapshot.
    run {
        val session = s28Session(db)
        val model = SelectionModel(session)
        val factoryId = session.humanBaseIds[1]
        Check.isTrue("s28.sell.enqueueFirst", session.enqueueProduction(factoryId, "S28Tank"))
        Check.eq("s28.sell.cashAfterEnqueue", 9_500, session.human.cash)
        val r = model.issue(SelectionModel.OrderIntent.Sell(factoryId))
        Check.isTrue("s28.sell.applied", r is SelectionModel.OrderResult.Applied)
        Check.eq(
            "s28.sell.detailRefund", "refund 1000",
            (r as? SelectionModel.OrderResult.Applied)?.detail
        )
        Check.eq("s28.sell.cash", 10_500, session.human.cash)
        Check.eq("s28.sell.alive", false, session.sim.entity(factoryId)?.alive)
        Check.eq("s28.sell.queueDropped", 0, session.factoryQueue(factoryId).size)
        Check.isTrue(
            "s28.sell.notInSnapshot",
            session.snapshot().entities.none { it.id == factoryId }
        )
        Check.isTrue(
            "s28.sell.eventLogged",
            session.sim.events.any { it is zhe.sim.SimEvent.Sold && it.refund == 1000 }
        )
    }

    // Explicit RefundValue wins over the percentage (supply center:
    // 400, NOT 50% of 2000), via the bar's SELL button press.
    run {
        val session = s28Session(db)
        val model = SelectionModel(session)
        val resolver = s28Resolver(db)
        val supplyId = session.humanBaseIds[2]
        val snap = session.snapshot()
        model.select(snap, listOf(supplyId))
        val page = model.barPage(resolver, snap)
        val r = model.pressButton(page!!.buttonAt(14)!!, snap)
        Check.isTrue("s28.sellExplicit.applied", r is SelectionModel.PressResult.Applied)
        Check.eq("s28.sellExplicit.cash", 10_400, session.human.cash)
    }

    // Power unwinds: a sold plant stops producing the moment it goes.
    run {
        val session = s28Session(db)
        val plant = session.sim.spawnStatic(
            db.objectTemplate("S28Plant")!!, 100_000L, 400_000L, session.human.id
        )
        val before = session.snapshot()
        Check.eq("s28.sellPower.producedBefore", 10, before.human.powerProduced)
        Check.eq("s28.sellPower.usedBefore", 5, before.human.powerUsed)
        Check.eq("s28.sellPower.refund", 500, session.sellStructure(plant.id))
        val after = session.snapshot()
        Check.eq("s28.sellPower.producedAfter", 0, after.human.powerProduced)
        Check.eq("s28.sellPower.usedAfter", 5, after.human.powerUsed)
    }

    // Refusals: a unit, a foreign structure, an under-construction site.
    run {
        val session = s28Session(db)
        val tankId = s28ProduceTank(session)
        Check.eq("s28.sell.unitRefused", -1, session.sellStructure(tankId))
        Check.eq("s28.sell.foreignRefused", -1, session.sellStructure(session.aiBaseIds[1]))
        val site = session.sim.spawnStatic(
            db.objectTemplate("S28Plant")!!, 100_000L, 400_000L, session.human.id
        )
        site.constructionTotalTicks = 60
        Check.eq("s28.sell.siteRefused", -1, session.sellStructure(site.id))
    }
}

// ---------------------------------------------------------------- slice 28: queue cancel

private fun testSlice28CancelQueue() {
    val db = s28Db()

    // Index cancel: a never-started item refunds in FULL; the head
    // refunds the remaining tick fraction (the slice-17 principle).
    run {
        val session = s28Session(db)
        val model = SelectionModel(session)
        val factoryId = session.humanBaseIds[1]
        session.enqueueProduction(factoryId, "S28Tank")
        session.enqueueProduction(factoryId, "S28Tank")
        Check.eq("s28.cancel.cashAfterTwo", 9_000, session.human.cash)
        val r1 = model.issue(SelectionModel.OrderIntent.CancelQueueItem(factoryId, 1))
        Check.isTrue("s28.cancel.tailApplied", r1 is SelectionModel.OrderResult.Applied)
        Check.eq(
            "s28.cancel.tailRefund", "refund 500",
            (r1 as? SelectionModel.OrderResult.Applied)?.detail
        )
        Check.eq("s28.cancel.cashAfterTail", 9_500, session.human.cash)
        Check.eq("s28.cancel.queueAfterTail", 1, session.factoryQueue(factoryId).size)
        // Head halfway: 50 of its 150 ticks elapse, 100 remain.
        // (Cash is read relatively from here — the session's own
        // economy may move it while ticks run; the refund detail
        // and the delta are the kernel's exact outputs.)
        session.run(50)
        val cashBeforeHead = session.human.cash
        val r2 = model.issue(SelectionModel.OrderIntent.CancelQueueItem(factoryId, 0))
        Check.eq(
            "s28.cancel.headRefund", "refund 333",
            (r2 as? SelectionModel.OrderResult.Applied)?.detail
        )
        Check.eq("s28.cancel.cashAfterHead", cashBeforeHead + 333, session.human.cash)
        Check.eq("s28.cancel.queueEmpty", 0, session.factoryQueue(factoryId).size)
        Check.isTrue(
            "s28.cancel.outOfRange",
            model.issue(SelectionModel.OrderIntent.CancelQueueItem(factoryId, 3))
                is SelectionModel.OrderResult.Rejected
        )
        Check.isTrue(
            "s28.cancel.eventLogged",
            session.sim.events.any { it is zhe.sim.SimEvent.QueueCancelled && !it.isResearch }
        )
    }

    // Bar presses cancel by KIND: CANCEL_UNIT_BUILD finds the unit
    // item, CANCEL_UPGRADE the research item; neither substitutes.
    run {
        val session = s28Session(db)
        val model = SelectionModel(session)
        val resolver = s28Resolver(db)
        val factoryId = session.humanBaseIds[1]
        session.enqueueProduction(factoryId, "S28Tank")
        Check.isTrue("s28.cancelPress.researchQueued", session.enqueueResearch(factoryId, "Upgrade_S28Optics"))
        Check.eq("s28.cancelPress.cash", 10_000 - 500 - 300, session.human.cash)
        val snap = session.snapshot()
        model.select(snap, listOf(factoryId))
        val page = model.barPage(resolver, snap)!!
        // Cancel the upgrade press first: the research item sits at
        // queue index 1 (never started) — full 300 back.
        val r1 = model.pressButton(page.buttonAt(12)!!, snap)
        Check.isTrue("s28.cancelPress.upgradeApplied", r1 is SelectionModel.PressResult.Applied)
        Check.eq("s28.cancelPress.cashAfterUpgrade", 10_000 - 500, session.human.cash)
        Check.eq("s28.cancelPress.queueAfterUpgrade", 1, session.factoryQueue(factoryId).size)
        Check.eq("s28.cancelPress.remainingIsUnit", false, session.factoryQueue(factoryId)[0].isResearch)
        // A second CANCEL_UPGRADE press finds nothing of its kind.
        val r2 = model.pressButton(page.buttonAt(12)!!, snap)
        Check.isTrue("s28.cancelPress.upgradeNoneRejected", r2 is SelectionModel.PressResult.Rejected)
        // CANCEL_UNIT_BUILD clears the head unit (no ticks ran: full).
        val r3 = model.pressButton(page.buttonAt(11)!!, snap)
        Check.isTrue("s28.cancelPress.unitApplied", r3 is SelectionModel.PressResult.Applied)
        Check.eq("s28.cancelPress.cashFinal", 10_000, session.human.cash)
        Check.eq("s28.cancelPress.queueEmpty", 0, session.factoryQueue(factoryId).size)
    }
}

// ---------------------------------------------------------------- slice 28: guard

/**
 * Issue a guard order for [tankId] at the map's empty southern
 * edge and let it settle onto its anchor; returns the anchor.
 * The spot is deliberate: a guard's engagement radius is its
 * VisionRange (250 units here), and both bases sit within that
 * radius of the map's middle — a guarder posted there engages the
 * enemy BASE, not a test intruder. (70k, 380k) is more than 250
 * units from every structure of both sides, so the only enemy a
 * guarder can ever see there is the one a scenario spawns.
 */
private fun s28SettledGuard(
    session: GameSession, model: SelectionModel, tankId: Int,
    pursue: Boolean = true, flyingOnly: Boolean = false
): Pair<Long, Long> {
    val r = model.issue(
        SelectionModel.OrderIntent.Guard(listOf(tankId), 70_000, 380_000, pursue, flyingOnly)
    )
    Check.isTrue("s28.guard.issued", r is SelectionModel.OrderResult.Applied)
    session.run(700)
    val ord = session.sim.entity(tankId)?.order as? zhe.sim.Order.GuardTo
    Check.isTrue("s28.guard.orderIsGuardTo", ord != null)
    val e = session.sim.entity(tankId)!!
    Check.isTrue(
        "s28.guard.settledOnAnchor",
        kotlin.math.abs(e.xMilli - ord!!.xMilli) + kotlin.math.abs(e.yMilli - ord.yMilli) < 30_000
    )
    return ord.xMilli to ord.yMilli
}

private fun testSlice28Guard() {
    val db = s28Db()

    // The bar flow: GUARD press arms, the ground click anchors.
    run {
        val session = s28Session(db)
        val model = SelectionModel(session)
        val resolver = s28Resolver(db)
        val tankId = s28ProduceTank(session)
        val snap = session.snapshot()
        model.select(snap, listOf(tankId))
        val page = model.barPage(resolver, snap)!!
        val r1 = model.pressButton(page.buttonAt(12)!!, snap)
        Check.isTrue("s28.guard.pressArmed", r1 is SelectionModel.PressResult.Armed)
        val tankView = snap.entities.first { it.id == tankId }
        val r2 = model.issueTarget(tankView.xMilli + 10_000, tankView.yMilli)
        Check.isTrue("s28.guard.pressApplied", r2 is SelectionModel.OrderResult.Applied)
        Check.isTrue(
            "s28.guard.pressOrder",
            session.sim.entity(tankId)?.order is zhe.sim.Order.GuardTo
        )
    }

    // Chase + engage is proven at kernel level (SimTests
    // testSimGuard): a session world is never hermetic for it —
    // the opponent's economy keeps producing and moving units
    // through any guard radius, and both bases sit inside a
    // 250-unit radius of most of the map, so a session guarder's
    // nearest foe is rarely the intruder a scenario spawns. What
    // the session level proves here is the stance itself: posted
    // at the empty southern anchor, the guarder holds its post
    // and keeps the GuardTo order indefinitely.
    run {
        val session = s28Session(db)
        val model = SelectionModel(session)
        val tankId = s28ProduceTank(session)
        s28SettledGuard(session, model, tankId)
        session.run(300)
        Check.isTrue(
            "s28.guard.stanceKept",
            session.sim.entity(tankId)?.order is zhe.sim.Order.GuardTo
        )
    }

    // Return: pulled far off post with a clear area, the guarder
    // walks back toward its anchor and keeps the stance. (The
    // anchor is placed far south so the guarded area never
    // overlaps the enemy base to the east.)
    run {
        val session = s28Session(db)
        val model = SelectionModel(session)
        val tankId = s28ProduceTank(session)
        val r = model.issue(
            SelectionModel.OrderIntent.Guard(listOf(tankId), 120_000, 380_000)
        )
        Check.isTrue("s28.guardReturn.issued", r is SelectionModel.OrderResult.Applied)
        session.run(500)
        val ord = session.sim.entity(tankId)?.order as? zhe.sim.Order.GuardTo
        Check.isTrue("s28.guardReturn.orderIsGuardTo", ord != null)
        val ax = ord!!.xMilli
        val ay = ord.yMilli
        val settled = session.sim.entity(tankId)!!
        Check.isTrue(
            "s28.guardReturn.settled",
            kotlin.math.abs(settled.xMilli - ax) + kotlin.math.abs(settled.yMilli - ay) < 30_000
        )
        settled.xMilli = ax + 200_000
        settled.yMilli = ay
        session.run(100)
        val after = session.sim.entity(tankId)!!
        val distAfter = kotlin.math.abs(after.xMilli - ax) + kotlin.math.abs(after.yMilli - ay)
        Check.isTrue("s28.guard.returned", distAfter < 150_000)
        Check.isTrue(
            "s28.guard.returnStanceKept",
            after.order is zhe.sim.Order.GuardTo
        )
    }

    // No pursuit: the guarder never leaves its post — it ignores an
    // out-of-range intruder and fires (without moving) once the
    // intruder steps into weapon range.
    run {
        val session = s28Session(db)
        val model = SelectionModel(session)
        val tankId = s28ProduceTank(session)
        val (ax, ay) = s28SettledGuard(session, model, tankId, pursue = false)
        val post = session.sim.entity(tankId)!!
        val postX = post.xMilli
        val postY = post.yMilli
        val enemy = session.sim.spawn(db.objectTemplate("S28Tank")!!, session.aiPlayer.id, ax + 200_000, ay)
        session.run(100)
        val held = session.sim.entity(tankId)!!
        Check.eq("s28.guardNoPursuit.heldX", postX, held.xMilli)
        Check.eq("s28.guardNoPursuit.heldY", postY, held.yMilli)
        enemy.xMilli = ax + 120_000
        enemy.yMilli = ay
        session.run(60)
        Check.isTrue(
            "s28.guardNoPursuit.fired",
            session.sim.events.any { it is zhe.sim.SimEvent.Fire && it.shooterId == tankId }
        )
        Check.isTrue(
            "s28.guardNoPursuit.damageOnIntruder",
            session.sim.events.any { it is zhe.sim.SimEvent.Damage && it.targetId == enemy.id }
        )
        val still = session.sim.entity(tankId)!!
        Check.eq("s28.guardNoPursuit.stillHeldX", postX, still.xMilli)
    }

    // Flying-only: a ground intruder in the area is NOT chased;
    // an aircraft in the area IS.
    run {
        val session = s28Session(db)
        val model = SelectionModel(session)
        val tankId = s28ProduceTank(session)
        val (ax, ay) = s28SettledGuard(session, model, tankId, flyingOnly = true)
        val post = session.sim.entity(tankId)!!
        val postX = post.xMilli
        val postY = post.yMilli
        session.sim.spawn(db.objectTemplate("S28Tank")!!, session.aiPlayer.id, ax + 200_000, ay)
        session.run(100)
        val held = session.sim.entity(tankId)!!
        Check.eq("s28.guardFlying.groundIgnoredX", postX, held.xMilli)
        Check.eq("s28.guardFlying.groundIgnoredY", postY, held.yMilli)
        session.sim.spawn(db.objectTemplate("S28Jet")!!, session.aiPlayer.id, ax + 200_000, ay)
        session.run(150)
        val chasing = session.sim.entity(tankId)!!
        Check.isTrue(
            "s28.guardFlying.airChased",
            chasing.xMilli > postX + 10_000
        )
    }
}

// ---------------------------------------------------------------- slice 28: sciences

private fun testSlice28Science() {
    val db = s28Db()
    Check.eq("s28.science.count", 4, db.sciences.size)
    Check.eq("s28.science.armorCost", 1, db.sciences["science_s28armor"]?.purchasePointCost)
    Check.eq(
        "s28.science.armorPrereqs",
        listOf("SCIENCE_TEST", "SCIENCE_Rank1"),
        db.sciences["science_s28armor"]?.prerequisites
    )

    val session = s28Session(db)
    val model = SelectionModel(session)
    val resolver = s28Resolver(db)

    // Prerequisites first: SCIENCE_TEST is intrinsic to the "Test"
    // faction, SCIENCE_Rank1 is not — the refusal names it.
    val r0 = model.issue(SelectionModel.OrderIntent.PurchaseScience("SCIENCE_S28Armor"))
    Check.isTrue("s28.science.prereqRejected", r0 is SelectionModel.OrderResult.Rejected)
    Check.eq(
        "s28.science.prereqReason", "requires SCIENCE_Rank1 first",
        (r0 as? SelectionModel.OrderResult.Rejected)?.reason
    )
    // Grant the rank science (the award path), still no points.
    Check.isTrue("s28.science.grantRank", session.grantScience("SCIENCE_Rank1"))
    val r1 = model.issue(SelectionModel.OrderIntent.PurchaseScience("SCIENCE_S28Armor"))
    Check.eq(
        "s28.science.pointsReason", "needs 1 science points (you have 0)",
        (r1 as? SelectionModel.OrderResult.Rejected)?.reason
    )
    // Points awarded: the bar's PURCHASE_SCIENCE press completes it.
    session.grantSciencePoints(2)
    val factoryId = session.humanBaseIds[1]
    val snap = session.snapshot()
    model.select(snap, listOf(factoryId))
    val page = model.barPage(resolver, snap)!!
    val r2 = model.pressButton(page.buttonAt(3)!!, snap)
    Check.isTrue("s28.science.pressApplied", r2 is SelectionModel.PressResult.Applied)
    Check.eq("s28.science.pointsAfter", 1, session.human.sciencePoints)
    Check.isTrue(
        "s28.science.ownedInSnapshot",
        "SCIENCE_S28Armor" in session.snapshot().human.sciences
    )
    Check.isTrue(
        "s28.science.eventLogged",
        session.sim.events.any { it is zhe.sim.SimEvent.SciencePurchased }
    )
    // Already owned refuses; the intrinsic science itself is
    // not purchasable (cost 0 in the data — "not purchasable,
    // NOT free"); an expensive science waits for its points.
    Check.isTrue(
        "s28.science.rebuyRejected",
        model.issue(SelectionModel.OrderIntent.PurchaseScience("SCIENCE_S28Armor"))
            is SelectionModel.OrderResult.Rejected
    )
    Check.isTrue(
        "s28.science.intrinsicNotPurchasable",
        model.issue(SelectionModel.OrderIntent.PurchaseScience("SCIENCE_TEST"))
            is SelectionModel.OrderResult.Rejected
    )
    Check.isTrue(
        "s28.science.expensiveRejected",
        model.issue(SelectionModel.OrderIntent.PurchaseScience("SCIENCE_S28Expensive"))
            is SelectionModel.OrderResult.Rejected
    )
    session.grantSciencePoints(2)
    Check.isTrue(
        "s28.science.expensiveApplied",
        model.issue(SelectionModel.OrderIntent.PurchaseScience("SCIENCE_S28Expensive"))
            is SelectionModel.OrderResult.Applied
    )
    Check.eq("s28.science.pointsFinal", 0, session.human.sciencePoints)
    Check.eq("s28.science.grantUnknown", false, session.grantScience("SCIENCE_Nope"))
}

// ---------------------------------------------------------------- slice 28: targeted powers

private fun testSlice28TargetedPower() {
    val db = s28Db()
    val beamTemplate = db.objectTemplate("S28Beam")
    Check.isTrue("s28.power.specResolved", beamTemplate?.superweapon != null)
    Check.eq("s28.power.specName", "SuperweaponS28Beam", beamTemplate?.superweapon?.powerName)
    Check.eq("s28.power.specReload", 150, beamTemplate?.superweapon?.reloadTicks)

    val session = s28Session(db)
    val model = SelectionModel(session)
    val resolver = s28Resolver(db)
    val beam = session.sim.spawnStatic(beamTemplate!!, 150_000L, 300_000L, session.human.id)
    val snap = session.snapshot()
    model.select(snap, listOf(beam.id))
    val page = model.barPage(resolver, snap)
    Check.eq("s28.power.pageSlots", listOf(1, 2, 14), page?.buttons?.map { it.slot })

    // A power that is NOT this structure's own spec stays
    // Unsupported — the General's-power payload gap, named.
    val foreign = model.pressButton(page!!.buttonAt(2)!!, snap)
    Check.isTrue("s28.power.foreignUnsupported", foreign is SelectionModel.PressResult.Unsupported)

    // The launch button arms; completing it before the charge is
    // full is REFUSED by the session (never a fake launch).
    val armedEarly = model.pressButton(page.buttonAt(1)!!, snap)
    Check.isTrue("s28.power.armedEarly", armedEarly is SelectionModel.PressResult.Armed)
    val early = model.issueTarget(500_000, 500_000)
    Check.isTrue("s28.power.earlyRejected", early is SelectionModel.OrderResult.Rejected)
    Check.isTrue(
        "s28.power.noLaunchYet",
        session.sim.events.none { it is zhe.sim.SimEvent.SuperweaponLaunched }
    )

    // Charge to full (150 ticks of reload), arm again, launch.
    session.run(200)
    val snap2 = session.snapshot()
    Check.eq(
        "s28.power.readyInSnapshot", true,
        snap2.entities.first { it.id == beam.id }.superweaponReady
    )
    model.select(snap2, listOf(beam.id))
    val armed = model.pressButton(page.buttonAt(1)!!, snap2)
    Check.isTrue("s28.power.armed", armed is SelectionModel.PressResult.Armed)
    val launched = model.issueTarget(500_000, 500_000)
    Check.isTrue("s28.power.launched", launched is SelectionModel.OrderResult.Applied)
    Check.isTrue(
        "s28.power.launchEvent",
        session.sim.events.any {
            it is zhe.sim.SimEvent.SuperweaponLaunched && it.powerName == "SuperweaponS28Beam"
        }
    )
    Check.eq(
        "s28.power.chargeReset", 0,
        session.snapshot().entities.first { it.id == beam.id }.superweaponChargePermille
    )
}

// ---------------------------------------------------------------- slice 28: real corpus

private fun testSlice28RealCorpus() {
    val dir = File("out/extract")
    if (!dir.isDirectory) {
        println("  (out/extract not present; slice-28 real-corpus checks skipped)")
        return
    }
    val db = TemplateDb.load(dir)
    // Science.ini census, measured from the file itself: 96 blocks,
    // 78 purchasable at exactly 1 point, 18 at cost 0 (intrinsic +
    // rank sciences — "not purchasable", per the file's comment).
    Check.eq("s28corpus.scienceCount", 96, db.sciences.size)
    Check.eq("s28corpus.sciencePurchasable", 78, db.sciences.values.count { it.purchasePointCost > 0 })
    Check.eq("s28corpus.sellPercentage", 5_000, db.sellPercentageTenThousandths)
    // RefundValue census: only supply centers + tunnel networks
    // declare one; everything else falls back to SellPercentage.
    Check.eq("s28corpus.refundSupply", 400, db.objectTemplate("AmericaSupplyCenter")?.refundValue)
    Check.eq("s28corpus.refundTunnel", 100, db.objectTemplate("GLATunnelNetwork")?.refundValue)
    Check.eq("s28corpus.refundFactoryDefault", 0, db.objectTemplate("AmericaWarFactory")?.refundValue)
    // The science-rank command sets resolve through the same
    // resolver the bar uses: every button is a PURCHASE_SCIENCE
    // naming a catalog science.
    val buttonDb = CommandButtonDb.load(dir)
    val resolver = CommandSetResolver(db, buttonDb, null, null)
    val rank1 = resolver.resolveSet("SCIENCE_AMERICA_CommandSetRank1")
    Check.eq("s28corpus.rank1Count", 3, rank1?.buttons?.size)
    Check.isTrue(
        "s28corpus.rank1AllScience",
        rank1?.buttons?.all {
            it.def.command == "PURCHASE_SCIENCE" &&
                it.def.scienceName != null &&
                db.sciences.containsKey(it.def.scienceName!!.lowercase())
        } == true
    )
}
