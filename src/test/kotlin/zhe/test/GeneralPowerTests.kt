package zhe.test

import zhe.game.GameSession
import zhe.game.SelectionModel
import zhe.gui.CommandButtonDb
import zhe.gui.CommandSetResolver
import zhe.ini.IniParser
import zhe.map.ZhMap
import zhe.sim.ArmorStats
import zhe.sim.GeneralPowerEffect
import zhe.sim.GeneralPowerKind
import zhe.sim.GeneralPowerSpec
import zhe.sim.GeneralPowerVariant
import zhe.sim.ObjectTemplate
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.Simulation
import zhe.sim.TemplateDb
import zhe.sim.WeaponStats
import java.io.File

/**
 * Slice 29 — command-center General's powers (the OCL census lives in
 * slice29-ocl-census.md):
 *
 *  - parse level: a synthetic corpus carrying the retail chain shapes
 *    (delivered bomb via CreateObjectDie -> SlowDeath weapons, a
 *    FireWeaponWhenDead upgrade variant, paradrop, the SingleBurst
 *    repair marker) resolves into specs with data-exact numbers, and
 *    the refused chains (leaflet disable, satellite sensor, strafe
 *    formation, spectre deployment) refuse BY NAME with the missing
 *    mechanism in the reason;
 *  - kernel level: per-player charge (carrier + science gates),
 *    variant selection, the flight derivation, and the three effects
 *    (area damage lands after the flight, paradrop spawns the exact
 *    formation, repair heals only own VEHICLE-kind in radius), plus
 *    the catalog-off gate that keeps standard scenarios untouched;
 *  - session level: the SelectionModel press path — resolved powers
 *    arm and launch, refused powers stay Unsupported with the reason;
 *  - real corpus (guarded on out/extract): the America command
 *    center's measured specs and refusals, the pattern beneficiaries
 *    (rebel ambush, anthrax bomb), and the corpus-wide census.
 */
fun testGeneralPowers() {
    testGpParseSynthetic()
    testGpKernel()
    testGpSession()
    testGpRealCorpus()
}

// ------------------------------------------------------------ parse level

private val GP_WEAPONS = """
    Weapon S29Gun
      PrimaryDamage = 10.0
      AttackRange = 150.0
      DamageType = ARMOR_PIERCING
      DelayBetweenShots = 1000
      WeaponSpeed = 1000
    End
    Weapon S29BoomWeapon
      PrimaryDamage = 2000.0
      PrimaryDamageRadius = 100.0
      DamageType = EXPLOSION
      DelayBetweenShots = 1000
      WeaponSpeed = 1000
    End
    Weapon S29FlameWeapon
      PrimaryDamage = 5.0
      PrimaryDamageRadius = 100.0
      DamageType = FLAME
      DelayBetweenShots = 1000
      WeaponSpeed = 1000
    End
    Weapon S29BigWeapon
      PrimaryDamage = 900.0
      PrimaryDamageRadius = 150.0
      DamageType = EXPLOSION
      DelayBetweenShots = 1000
      WeaponSpeed = 1000
    End
    """.trimIndent()

private val GP_LOCOS = """
    Locomotor S29PlaneLoco
      Speed = 60
    End
    Locomotor S29Loco
      Speed = 30
    End
    """.trimIndent()

private val GP_POWERS = """
    SpecialPower SuperweaponS29Bomb
      ReloadTime = 360000
      RequiredScience = SCIENCE_S29Bomb
    End
    SpecialPower SuperweaponS29Drop
      ReloadTime = 240000
    End
    SpecialPower SuperweaponS29Repair
      ReloadTime = 60000
    End
    SpecialPower SuperweaponS29Leaflet
      ReloadTime = 300000
      RequiredScience = SCIENCE_S29Bomb
    End
    SpecialPower SuperweaponS29Sat
      ReloadTime = 60000
    End
    SpecialPower SuperweaponS29Strafe
      ReloadTime = 240000
    End
    SpecialPower SuperweaponS29Spectre
      ReloadTime = 240000
    End
    """.trimIndent()

private val GP_SCIENCES = """
    Science SCIENCE_TEST
      PrerequisiteSciences = None
      SciencePurchasePointCost = 0
      IsGrantable = No
    End
    Science SCIENCE_S29Bomb
      PrerequisiteSciences = SCIENCE_TEST
      SciencePurchasePointCost = 1
      IsGrantable = Yes
    End
    Science SCIENCE_S29BigBomb
      PrerequisiteSciences = SCIENCE_S29Bomb
      SciencePurchasePointCost = 1
      IsGrantable = Yes
    End
    """.trimIndent()

private val GP_OCLS = """
    ObjectCreationList OCL_S29Bomb
      DeliverPayload
        Transport = S29Plane
        Payload = S29Bomb
        DeliveryDistance = 140
      End
    End
    ObjectCreationList OCL_S29BigBomb
      DeliverPayload
        Transport = S29Plane
        Payload = S29BigBomb
        DeliveryDistance = 160
      End
    End
    ObjectCreationList OCL_S29Explode
      CreateObject
        ObjectNames = S29Gas
        Count = 1
      End
    End
    ObjectCreationList OCL_S29Drop
      DeliverPayload
        Transport = S29Plane
        Payload = S29Ranger 5
        DropDelay = 150
      End
    End
    ObjectCreationList OCL_S29Repair
      CreateObject
        ObjectNames = S29RepairMarker
        Count = 1
      End
    End
    ObjectCreationList OCL_S29Leaflet
      DeliverPayload
        Transport = S29Plane
        Payload = S29LeafletContainer
        DeliveryDistance = 160
      End
    End
    ObjectCreationList OCL_S29Sat
      CreateObject
        ObjectNames = S29Ping
        Count = 1
      End
    End
    ObjectCreationList OCL_S29Strafe
      DeliverPayload
        Transport = S29Plane
        FormationSize = 2
        VisibleNumBones = 6
        VisiblePayloadTemplateName = S29Bomb
        VisiblePayloadWeaponTemplate = S29BoomWeapon
        StrafingWeaponSlot = PRIMARY
        StrafeLength = 450
      End
    End
    """.trimIndent()

private val GP_OBJECTS = """
    Object S29Plane
      Side = Test
      KindOf = VEHICLE AIRCRAFT
      Body = ActiveBody ModuleTag_01
        MaxHealth = 500.0
      End
      Locomotor = SET_NORMAL S29PlaneLoco
    End
    Object S29Bomb
      Side = Test
      KindOf = PROJECTILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 10.0
      End
      Behavior = HeightDieUpdate ModuleTag_02
        TargetHeight = 50.0
      End
      Behavior = CreateObjectDie ModuleTag_03
        CreationList = OCL_S29Explode
      End
    End
    Object S29Gas
      Side = Test
      Body = ActiveBody ModuleTag_01
        MaxHealth = 10.0
      End
      Behavior = SlowDeathBehavior ModuleTag_02
        DestructionDelay = 1000
        Weapon = MIDPOINT S29FlameWeapon
        Weapon = FINAL S29BoomWeapon
      End
    End
    Object S29BigBomb
      Side = Test
      KindOf = PROJECTILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 10.0
      End
      Behavior = FireWeaponWhenDeadBehavior ModuleTag_02
        DeathWeapon = S29BigWeapon
        StartsActive = Yes
      End
    End
    Object S29Ranger
      Side = Test
      KindOf = INFANTRY SELECTABLE CAN_ATTACK
      GeometryMajorRadius = 5.0
      Body = ActiveBody ModuleTag_01
        MaxHealth = 100.0
      End
      WeaponSet
        Conditions = None
        Weapon = PRIMARY S29Gun
      End
      Behavior = FireWeaponWhenDeadBehavior ModuleTag_09
        DeathWeapon = S29FlameWeapon
        StartsActive = Yes
      End
      Locomotor = SET_NORMAL S29Loco
    End
    Object S29RepairMarker
      Side = Test
      KindOf = INERT UNATTACKABLE
      Body = ImmortalBody ModuleTag_01
        MaxHealth = 1.0
      End
      Behavior = AutoHealBehavior ModuleTag_02
        HealingAmount = 100.0
        HealingDelay = 1
        Radius = 100.0
        KindOf = VEHICLE
        SingleBurst = Yes
        StartsActive = Yes
      End
      Behavior = DeletionUpdate ModuleTag_03
        MinLifetime = 0
        MaxLifetime = 0
      End
    End
    Object S29LeafletContainer
      Side = Test
      KindOf = PROJECTILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 10.0
      End
      Behavior = HeightDieUpdate ModuleTag_02
        TargetHeight = 5.0
      End
      Behavior = LeafletDropBehavior ModuleTag_03
        DisabledDuration = 20000
        Delay = 2500
        AffectRadius = 110.0
      End
    End
    Object S29Ping
      Side = Test
      KindOf = NO_COLLIDE IMMOBILE UNATTACKABLE INERT
      Body = ImmortalBody ModuleTag_01
        MaxHealth = 1.0
      End
      Behavior = DynamicShroudClearingRangeUpdate ModuleTag_02
        FinalVision = 300.0
      End
      Behavior = DeletionUpdate ModuleTag_03
        MinLifetime = 13000
        MaxLifetime = 13000
      End
    End
    """.trimIndent()

private val GP_CC_OBJECTS = """
    Object S29CC
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 2000.0
      End
      Behavior = OCLSpecialPower ModuleTag_20
        SpecialPowerTemplate = SuperweaponS29Bomb
        OCL = OCL_S29Bomb
        UpgradeOCL = SCIENCE_S29BigBomb OCL_S29BigBomb
        CreateLocation = CREATE_AT_EDGE_NEAR_SOURCE
      End
      Behavior = OCLSpecialPower ModuleTag_21
        SpecialPowerTemplate = SuperweaponS29Drop
        OCL = OCL_S29Drop
        CreateLocation = CREATE_AT_EDGE_NEAR_SOURCE
      End
      Behavior = OCLSpecialPower ModuleTag_22
        SpecialPowerTemplate = SuperweaponS29Repair
        OCL = OCL_S29Repair
        CreateLocation = CREATE_AT_LOCATION
      End
      Behavior = OCLSpecialPower ModuleTag_23
        SpecialPowerTemplate = SuperweaponS29Leaflet
        OCL = OCL_S29Leaflet
        CreateLocation = CREATE_AT_EDGE_NEAR_SOURCE
      End
      Behavior = OCLSpecialPower ModuleTag_24
        SpecialPowerTemplate = SuperweaponS29Sat
        OCL = OCL_S29Sat
        CreateLocation = CREATE_AT_LOCATION
      End
      Behavior = OCLSpecialPower ModuleTag_25
        SpecialPowerTemplate = SuperweaponS29Strafe
        OCL = OCL_S29Strafe
        CreateLocation = CREATE_AT_EDGE_NEAR_SOURCE
      End
      Behavior = SpectreGunshipDeploymentUpdate ModuleTag_26
        SpecialPowerTemplate = SuperweaponS29Spectre
        GunshipTemplateName = S29Plane
        AttackAreaRadius = 200
        CreateLocation = CREATE_AT_EDGE_FARTHEST_FROM_TARGET
      End
    End
    Object S29SessCC
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      CommandSet = S29SessCCCommandSet
      Body = ActiveBody ModuleTag_01
        MaxHealth = 2000.0
      End
      Behavior = OCLSpecialPower ModuleTag_20
        SpecialPowerTemplate = SuperweaponS29QuickBomb
        OCL = OCL_S29Bomb
        CreateLocation = CREATE_AT_EDGE_NEAR_SOURCE
      End
      Behavior = OCLSpecialPower ModuleTag_21
        SpecialPowerTemplate = SuperweaponS29Leaflet
        OCL = OCL_S29Leaflet
        CreateLocation = CREATE_AT_EDGE_NEAR_SOURCE
      End
      Behavior = SpectreGunshipDeploymentUpdate ModuleTag_22
        SpecialPowerTemplate = SuperweaponS29Spectre
        GunshipTemplateName = S29Plane
        AttackAreaRadius = 200
        CreateLocation = CREATE_AT_EDGE_FARTHEST_FROM_TARGET
      End
    End
    Object S29Factory
      Side = Test
      BuildCost = 2000
      BuildTime = 30.0
      EnergyProduction = -5
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 2000.0
      End
    End
    Object S29Supply
      Side = Test
      BuildCost = 2000
      BuildTime = 30.0
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 2000.0
      End
    End
    Object S29Hauler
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
      Locomotor = SET_NORMAL S29Loco
    End
    Object S29EnemyCC
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 5.0
      End
    End
    Object S29EnemyFactory
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 5.0
      End
    End
    Object S29EnemySupply
      Side = Test
      KindOf = STRUCTURE SELECTABLE IMMOBILE
      Body = ActiveBody ModuleTag_01
        MaxHealth = 5.0
      End
    End
    """.trimIndent()

private val GP_SETS = """
    CommandSet S29SessCCCommandSet
      1 = Command_S29FireBomb
      2 = Command_S29FireLeaflet
      3 = Command_S29FireSpectre
    End
    """.trimIndent()

private val GP_BUTTONS = """
    CommandButton Command_S29FireBomb
      Command = SPECIAL_POWER
      SpecialPower = SuperweaponS29QuickBomb
      Options = NEED_TARGET_POS
    End
    CommandButton Command_S29FireLeaflet
      Command = SPECIAL_POWER
      SpecialPower = SuperweaponS29Leaflet
      Options = NEED_TARGET_POS
    End
    CommandButton Command_S29FireSpectre
      Command = SPECIAL_POWER
      SpecialPower = SuperweaponS29Spectre
      Options = NEED_TARGET_POS
    End
    """.trimIndent()

private fun gpDb(): TemplateDb {
    val gameData = IniParser.parse(
        "GameData\n  DefaultStartingCash = 10000\n  ValuePerSupplyBox = 75\n  SellPercentage = 50%\nEnd\n"
    )
    val powers = IniParser.parse(
        GP_POWERS + "\n" +
            "SpecialPower SuperweaponS29QuickBomb\n  ReloadTime = 3000\n" +
            "  RequiredScience = SCIENCE_S29Bomb\nEnd\n"
    )
    return TemplateDb.fromDocuments(
        objectDocs = listOf(IniParser.parse(GP_OBJECTS), IniParser.parse(GP_CC_OBJECTS)),
        weaponDoc = IniParser.parse(GP_WEAPONS),
        armorDoc = null,
        locomotorDoc = IniParser.parse(GP_LOCOS),
        gameDataDoc = gameData,
        commandSetDoc = IniParser.parse(GP_SETS),
        commandButtonDocs = listOf(IniParser.parse(GP_BUTTONS)),
        specialPowerDoc = powers,
        objectCreationListDoc = IniParser.parse(GP_OCLS),
        scienceDoc = IniParser.parse(GP_SCIENCES)
    )
}

private fun testGpParseSynthetic() {
    val db = gpDb()
    val cc = db.objectTemplate("S29CC")
    Check.isTrue("gp.parse.ccExists", cc != null)
    Check.eq(
        "gp.parse.resolvedNames",
        listOf("SuperweaponS29Bomb", "SuperweaponS29Drop", "SuperweaponS29Repair"),
        cc!!.generalPowers.map { it.powerName }
    )
    val bomb = cc.generalPower("SuperweaponS29Bomb")!!
    Check.eq("gp.parse.bombReload", 10_800, bomb.reloadTicks)
    Check.eq("gp.parse.bombScience", "SCIENCE_S29Bomb", bomb.requiredScience)
    Check.isTrue("gp.parse.bombAtEdge", bomb.createAtEdgeNearSource)
    Check.eq("gp.parse.bombVariants", 2, bomb.variants.size)
    val base = bomb.variants[0]
    Check.eq("gp.parse.bombBaseScience", null, base.scienceName)
    Check.eq("gp.parse.bombKind", GeneralPowerKind.AREA_DAMAGE, base.effect.kind)
    Check.eq("gp.parse.bombTransport", "S29Plane", base.effect.transportName)
    Check.eq(
        "gp.parse.bombImpacts",
        mapOf("S29FlameWeapon" to 15, "S29BoomWeapon" to 30),
        base.effect.impacts.associate { it.first.name to it.second }
    )
    val big = bomb.variants[1]
    Check.eq("gp.parse.bigScience", "SCIENCE_S29BigBomb", big.scienceName)
    Check.eq(
        "gp.parse.bigImpacts",
        listOf("S29BigWeapon" to 0),
        big.effect.impacts.map { it.first.name to it.second }
    )
    val drop = cc.generalPower("SuperweaponS29Drop")!!
    Check.eq("gp.parse.dropKind", GeneralPowerKind.SPAWN_UNITS, drop.variants[0].effect.kind)
    Check.eq(
        "gp.parse.dropSpawns",
        listOf("S29Ranger" to 5),
        drop.variants[0].effect.spawns
    )
    Check.eq("gp.parse.dropTransport", "S29Plane", drop.variants[0].effect.transportName)
    val repair = cc.generalPower("SuperweaponS29Repair")!!
    Check.eq("gp.parse.repairKind", GeneralPowerKind.AREA_HEAL, repair.variants[0].effect.kind)
    Check.eq("gp.parse.repairAmount", 100_000L, repair.variants[0].effect.healAmountMilli)
    Check.eq("gp.parse.repairRadius", 100_000L, repair.variants[0].effect.healRadiusMilli)
    Check.eq(
        "gp.parse.repairKindOf",
        setOf("VEHICLE"),
        repair.variants[0].effect.healKindOf
    )
    Check.isTrue("gp.parse.repairNotEdge", !repair.createAtEdgeNearSource)
    // Every refused power refuses BY NAME, with its missing mechanism.
    Check.eq(
        "gp.parse.refusedNames",
        setOf(
            "SuperweaponS29Leaflet", "SuperweaponS29Sat",
            "SuperweaponS29Strafe", "SuperweaponS29Spectre"
        ),
        cc.generalPowerRefusals.keys
    )
    Check.isTrue(
        "gp.parse.leafletReason",
        cc.generalPowerRefusals["SuperweaponS29Leaflet"]!!.contains("LeafletDropBehavior")
    )
    Check.isTrue(
        "gp.parse.satReason",
        cc.generalPowerRefusals["SuperweaponS29Sat"]!!.contains("shroud")
    )
    Check.isTrue(
        "gp.parse.strafeReason",
        cc.generalPowerRefusals["SuperweaponS29Strafe"]!!.contains("strafing formation")
    )
    Check.isTrue(
        "gp.parse.spectreReason",
        cc.generalPowerRefusals["SuperweaponS29Spectre"]!!
            .contains("SpectreGunshipDeploymentUpdate")
    )
    // The SpecialPower catalog carries reload + science gate verbatim.
    Check.eq("gp.parse.catalogReload", 360_000L, db.specialPowers["superweapons29bomb"]?.reloadMs)
    Check.eq(
        "gp.parse.catalogScience",
        "SCIENCE_S29Bomb",
        db.specialPowers["superweapons29bomb"]?.requiredScience
    )
    Check.eq(
        "gp.parse.catalogNoScience",
        null,
        db.specialPowers["superweapons29sat"]?.requiredScience
    )
}

// ------------------------------------------------------------ kernel level

private fun gpWeapon(name: String, dmg: Long, radius: Long) = WeaponStats(
    name = name, damageMilli = dmg, damageRadiusMilli = radius,
    attackRangeMilli = 0, minRangeMilli = 0, damageType = "EXPLOSION",
    delayTicks = 30, weaponSpeedMilliPerSec = 1_000_000,
    clipSize = 0, clipReloadTicks = 0, projectileObjectName = null
)

private fun gpStruct(
    name: String, hp: Long, powers: List<GeneralPowerSpec> = emptyList()
) = ObjectTemplate(
    name = name, side = "Tst", buildCost = 0, buildTimeTicks = 0,
    energyProduction = 0, maxHealthMilli = hp,
    kindOf = setOf("STRUCTURE", "IMMOBILE"),
    weaponName = null, weapon = null,
    armorName = "None", armor = ArmorStats.NONE,
    locomotorName = null, speedMilliPerSec = 0,
    visionRangeMilli = 200_000, geometryMajorRadiusMilli = 30_000,
    generalPowers = powers
)

private fun gpUnit(name: String, hp: Long, kindOf: Set<String>) = ObjectTemplate(
    name = name, side = "Tst", buildCost = 0, buildTimeTicks = 0,
    energyProduction = 0, maxHealthMilli = hp, kindOf = kindOf,
    weaponName = null, weapon = null,
    armorName = "None", armor = ArmorStats.NONE,
    locomotorName = null, speedMilliPerSec = 0,
    visionRangeMilli = 200_000, geometryMajorRadiusMilli = 5_000
)

private val GP_BOMB_SPEC = GeneralPowerSpec(
    powerName = "SuperweaponGpBomb", requiredScience = "SCIENCE_GpBomb",
    reloadTicks = 90, createAtEdgeNearSource = false,
    variants = listOf(
        GeneralPowerVariant(
            null,
            GeneralPowerEffect(
                kind = GeneralPowerKind.AREA_DAMAGE, transportName = "GpPlane",
                impacts = listOf(gpWeapon("GpBoom", 500_000, 100_000) to 0)
            )
        ),
        GeneralPowerVariant(
            "SCIENCE_GpBigBomb",
            GeneralPowerEffect(
                kind = GeneralPowerKind.AREA_DAMAGE, transportName = "GpPlane",
                impacts = listOf(gpWeapon("GpBigBoom", 900_000, 100_000) to 0)
            )
        )
    )
)

private val GP_DROP_SPEC = GeneralPowerSpec(
    powerName = "SuperweaponGpDrop", requiredScience = null,
    reloadTicks = 60, createAtEdgeNearSource = false,
    variants = listOf(
        GeneralPowerVariant(
            null,
            GeneralPowerEffect(
                kind = GeneralPowerKind.SPAWN_UNITS, transportName = "GpPlane",
                spawns = listOf("GpRanger" to 3)
            )
        )
    )
)

private val GP_HEAL_SPEC = GeneralPowerSpec(
    powerName = "SuperweaponGpRepair", requiredScience = null,
    reloadTicks = 30, createAtEdgeNearSource = false,
    variants = listOf(
        GeneralPowerVariant(
            null,
            GeneralPowerEffect(
                kind = GeneralPowerKind.AREA_HEAL,
                healAmountMilli = 100_000, healRadiusMilli = 100_000,
                healKindOf = setOf("VEHICLE")
            )
        )
    )
)

private fun testGpKernel() {
    val ccT = gpStruct("GpCC", 2_000_000, listOf(GP_BOMB_SPEC, GP_DROP_SPEC, GP_HEAL_SPEC))
    val planeT = gpUnit("GpPlane", 500_000, setOf("VEHICLE", "AIRCRAFT"))
        .copy(speedMilliPerSec = 60_000)
    val rangerT = gpUnit("GpRanger", 100_000, setOf("INFANTRY"))
    val catalog = mapOf(
        "superweapongpbomb" to zhe.sim.SpecialPowerStats("SuperweaponGpBomb", 3_000, "SCIENCE_GpBomb"),
        "superweapongpdrop" to zhe.sim.SpecialPowerStats("SuperweaponGpDrop", 2_000, null),
        "superweapongprepair" to zhe.sim.SpecialPowerStats("SuperweaponGpRepair", 1_000, null)
    )
    val sciences = mapOf(
        "science_gpbomb" to zhe.sim.ScienceStats("SCIENCE_GpBomb", 1, emptyList(), true),
        "science_gpbigbomb" to
            zhe.sim.ScienceStats("SCIENCE_GpBigBomb", 1, listOf("SCIENCE_GpBomb"), true)
    )
    val sim = Simulation(
        templateIndex = mapOf("gpplane" to planeT, "gpranger" to rangerT),
        scienceCatalog = sciences,
        generalPowerTemplates = catalog
    )
    val p1 = sim.addPlayer("P1", "Tst", 0, 0, 0)
    val p2 = sim.addPlayer("P2", "Tst", 0, 0, 0)
    val cc = sim.spawnStatic(ccT, 100_000, 100_000, p1.id)
    val victim = sim.spawnStatic(gpStruct("GpVictim", 2_000_000), 400_000, 100_000, p2.id)

    // The science gate: without SCIENCE_GpBomb the bomb timer never
    // accrues, while the science-free powers charge from tick 0.
    sim.run(200)
    Check.eq("gp.k.scienceGateCharge", 0 to 90, sim.generalPowerCharge(p1, GP_BOMB_SPEC))
    Check.eq("gp.k.dropCharged", 60 to 60, sim.generalPowerCharge(p1, GP_DROP_SPEC))
    Check.eq("gp.k.noCarrierNoCharge", 0 to 60, sim.generalPowerCharge(p2, GP_DROP_SPEC))
    Check.isTrue(
        "gp.k.bombFireRefusedNoScience",
        !sim.fireGeneralPower(p1, cc, "SuperweaponGpBomb", 400_000, 100_000)
    )
    Check.isTrue(
        "gp.k.unknownPowerRefused",
        !sim.fireGeneralPower(p1, cc, "SuperweaponGpLeaflet", 400_000, 100_000)
    )
    Check.isTrue(
        "gp.k.wrongOwnerRefused",
        !sim.fireGeneralPower(p2, cc, "SuperweaponGpDrop", 100_000, 400_000)
    )

    // Paradrop: flight = 300_000 milli at 60_000 milli/s = 5000 ms =
    // 150 base ticks (no world: measured from the carrier).
    Check.isTrue(
        "gp.k.dropFire",
        sim.fireGeneralPower(p1, cc, "SuperweaponGpDrop", 100_000, 400_000)
    )
    Check.isTrue(
        "gp.k.dropLaunched",
        sim.events.any {
            it is SimEvent.GeneralPowerLaunched && it.powerName == "SuperweaponGpDrop"
        }
    )
    Check.eq("gp.k.dropChargeReset", 0 to 60, sim.generalPowerCharge(p1, GP_DROP_SPEC))
    sim.run(149)
    Check.eq("gp.k.dropNotYet", 0, sim.entities.count { it.template.name == "GpRanger" })
    sim.run(1)
    val rangers = sim.entities.filter { it.template.name == "GpRanger" }
    Check.eq("gp.k.dropCount", 3, rangers.size)
    Check.isTrue("gp.k.dropOwner", rangers.all { it.ownerId == p1.id })
    Check.eq(
        "gp.k.dropPositions",
        setOf(
            100_000L to 400_000L, 90_000L to 390_000L, 100_000L to 390_000L
        ),
        rangers.map { it.xMilli to it.yMilli }.toSet()
    )

    // Bomb, base variant: grant the science, charge 90, fire; the
    // impact lands exactly one flight (150 ticks) later.
    Check.isTrue("gp.k.grantBomb", sim.grantScience(p1, "SCIENCE_GpBomb"))
    sim.run(90)
    Check.eq("gp.k.bombCharged", 90 to 90, sim.generalPowerCharge(p1, GP_BOMB_SPEC))
    Check.isTrue(
        "gp.k.bombChargedEvent",
        sim.events.any {
            it is SimEvent.GeneralPowerCharged && it.powerName == "SuperweaponGpBomb"
        }
    )
    Check.isTrue(
        "gp.k.bombFire",
        sim.fireGeneralPower(p1, cc, "SuperweaponGpBomb", 400_000, 100_000)
    )
    sim.run(149)
    Check.eq("gp.k.bombNotYet", 2_000_000L, victim.healthMilli)
    sim.run(1)
    Check.eq("gp.k.bombDamage", 1_500_000L, victim.healthMilli)

    // Bomb, upgrade variant: with SCIENCE_GpBigBomb owned the same
    // power delivers the variant weapon (900) instead.
    Check.isTrue("gp.k.grantBig", sim.grantScience(p1, "SCIENCE_GpBigBomb"))
    sim.run(90)
    Check.isTrue(
        "gp.k.bigFire",
        sim.fireGeneralPower(p1, cc, "SuperweaponGpBomb", 400_000, 100_000)
    )
    sim.run(150)
    Check.eq("gp.k.bigDamage", 600_000L, victim.healthMilli)

    // Repair burst: own VEHICLE-kind in radius heals (capped); the
    // infantry, the enemy vehicle and the far vehicle do not.
    val vehT = gpUnit("GpTruck", 200_000, setOf("VEHICLE"))
    val infT = gpUnit("GpRanger", 100_000, setOf("INFANTRY"))
    val vehA = sim.spawn(vehT, p1.id, 150_000, 100_000)
    val vehB = sim.spawn(vehT, p1.id, 150_000, 100_000)
    val inf = sim.spawn(infT, p1.id, 150_000, 100_000)
    val foe = sim.spawn(vehT, p2.id, 150_000, 100_000)
    val far = sim.spawn(vehT, p1.id, 400_000, 100_000)
    vehA.healthMilli = 50_000
    vehB.healthMilli = 150_000
    inf.healthMilli = 50_000
    foe.healthMilli = 50_000
    far.healthMilli = 50_000
    Check.isTrue(
        "gp.k.healFire",
        sim.fireGeneralPower(p1, cc, "SuperweaponGpRepair", 150_000, 100_000)
    )
    Check.eq("gp.k.healA", 150_000L, vehA.healthMilli)
    Check.eq("gp.k.healCapped", 200_000L, vehB.healthMilli)
    Check.eq("gp.k.healInfantrySkipped", 50_000L, inf.healthMilli)
    Check.eq("gp.k.healEnemySkipped", 50_000L, foe.healthMilli)
    Check.eq("gp.k.healFarSkipped", 50_000L, far.healthMilli)

    // Catalog off (the default): nothing accrues and nothing fires —
    // the gate that keeps every standard scenario bit-identical.
    val simOff = Simulation(
        templateIndex = mapOf("gpplane" to planeT, "gpranger" to rangerT),
        scienceCatalog = sciences
    )
    val q1 = simOff.addPlayer("Q1", "Tst", 0, 0, 0)
    val ccOff = simOff.spawnStatic(ccT, 100_000, 100_000, q1.id)
    simOff.run(200)
    Check.eq("gp.k.offCharge", 0 to 60, simOff.generalPowerCharge(q1, GP_DROP_SPEC))
    Check.isTrue(
        "gp.k.offFireRefused",
        !simOff.fireGeneralPower(q1, ccOff, "SuperweaponGpDrop", 100_000, 400_000)
    )
    Check.isTrue(
        "gp.k.offNoEvents",
        simOff.events.none { it is SimEvent.GeneralPowerLaunched }
    )
}

// ------------------------------------------------------------ session level

private fun testGpSession() {
    val db = gpDb()
    val session = GameSession(
        db = db,
        world = SimWorld(ZhMap.parse(Fixtures.mapFile())),
        passability = null,
        humanSide = GameSession.SideConfig(
            playerName = "Human", factionLabel = "Test",
            commandCenterTemplate = "S29SessCC", factoryTemplate = "S29Factory",
            supplyTemplate = "S29Supply", haulerTemplate = "S29Hauler",
            supplySideDyMilli = 90_000L
        ),
        aiSide = GameSession.SideConfig(
            playerName = "CPU", factionLabel = "Test",
            commandCenterTemplate = "S29EnemyCC", factoryTemplate = "S29EnemyFactory",
            supplyTemplate = "S29EnemySupply", haulerTemplate = "S29Hauler",
            supplySideDyMilli = -90_000L
        ),
        starts = listOf(100_000L to 100_000L, 400_000L to 100_000L)
    )
    val model = SelectionModel(session)
    val resolver = CommandSetResolver(
        db,
        CommandButtonDb.fromDocuments(
            listOf(IniParser.parse(GP_BUTTONS)), listOf(IniParser.parse(GP_SETS))
        ),
        null, null
    )
    val ccId = session.humanBaseIds[0]
    val snap = session.snapshot()
    model.select(snap, listOf(ccId))
    val page = model.barPage(resolver, snap)
    Check.eq("gp.s.pageSlots", listOf(1, 2, 3), page?.buttons?.map { it.slot })

    // Refused powers stay Unsupported, with the census reason.
    val leaflet = model.pressButton(page!!.buttonAt(2)!!, snap)
    Check.isTrue("gp.s.leafletUnsupported", leaflet is SelectionModel.PressResult.Unsupported)
    Check.isTrue(
        "gp.s.leafletReason",
        (leaflet as SelectionModel.PressResult.Unsupported).reason
            .contains("LeafletDropBehavior")
    )
    val spectre = model.pressButton(page.buttonAt(3)!!, snap)
    Check.isTrue("gp.s.spectreUnsupported", spectre is SelectionModel.PressResult.Unsupported)
    Check.isTrue(
        "gp.s.spectreReason",
        (spectre as SelectionModel.PressResult.Unsupported).reason
            .contains("SpectreGunshipDeploymentUpdate")
    )

    // The resolved power arms; completing it before its science is
    // owned is refused by the kernel — never a fake launch.
    val armed = model.pressButton(page.buttonAt(1)!!, snap)
    Check.isTrue("gp.s.bombArmed", armed is SelectionModel.PressResult.Armed)
    val early = model.issueTarget(500_000, 500_000)
    Check.isTrue("gp.s.earlyRejected", early is SelectionModel.OrderResult.Rejected)
    Check.isTrue(
        "gp.s.noLaunchYet",
        session.sim.events.none { it is SimEvent.GeneralPowerLaunched }
    )

    // Own the science, charge the (short) timer, launch for real.
    Check.isTrue("gp.s.grant", session.grantScience("SCIENCE_S29Bomb"))
    session.run(120)
    Check.isTrue(
        "gp.s.viewReady",
        session.generalPowerView(ccId, "SuperweaponS29QuickBomb")?.ready == true
    )
    val snap2 = session.snapshot()
    model.select(snap2, listOf(ccId))
    val armed2 = model.pressButton(page.buttonAt(1)!!, snap2)
    Check.isTrue("gp.s.bombArmed2", armed2 is SelectionModel.PressResult.Armed)
    val launched = model.issueTarget(500_000, 500_000)
    Check.isTrue("gp.s.launched", launched is SelectionModel.OrderResult.Applied)
    Check.isTrue(
        "gp.s.launchEvent",
        session.sim.events.any {
            it is SimEvent.GeneralPowerLaunched && it.powerName == "SuperweaponS29QuickBomb"
        }
    )
    Check.eq(
        "gp.s.chargeReset", 0,
        session.generalPowerView(ccId, "SuperweaponS29QuickBomb")?.chargeTicks
    )
}

// ------------------------------------------------------------ real corpus

private fun testGpRealCorpus() {
    val dir = File("out/extract")
    if (!dir.isDirectory) {
        println("  (out/extract not present; slice-29 real-corpus checks skipped)")
        return
    }
    val db = TemplateDb.load(dir)
    val cc = db.objectTemplate("AmericaCommandCenter")
    Check.isTrue("gpc.ccExists", cc != null)
    // The three resolved America powers, with measured numbers.
    val daisy = cc!!.generalPower("SuperweaponDaisyCutter")
    Check.isTrue("gpc.daisyResolved", daisy != null)
    Check.eq("gpc.daisyReload", 10_800, daisy!!.reloadTicks)
    Check.eq("gpc.daisyScience", "SCIENCE_DaisyCutter", daisy.requiredScience)
    Check.eq("gpc.daisyVariants", 2, daisy.variants.size)
    Check.eq(
        "gpc.daisyImpacts",
        mapOf("DaisyCutterFlameWeapon" to 15, "DaisyCutterDetonationWeapon" to 30),
        daisy.variants[0].effect.impacts.associate { it.first.name to it.second }
    )
    Check.eq("gpc.daisyTransport", "AmericaJetB52", daisy.variants[0].effect.transportName)
    val moab = daisy.variants[1]
    Check.eq("gpc.moabScience", "SCIENCE_MOAB", moab.scienceName)
    Check.eq(
        "gpc.moabImpact",
        listOf("MOABDetonationWeapon" to 0),
        moab.effect.impacts.map { it.first.name to it.second }
    )
    Check.eq(
        "gpc.moabDamage", 2_000_000L,
        moab.effect.impacts[0].first.damageMilli
    )
    Check.eq(
        "gpc.moabRadius", 150_000L,
        moab.effect.impacts[0].first.damageRadiusMilli
    )
    // The tank paradrop: its payload carries a death weapon (the
    // BattleMaster's own death explosion) and must still resolve as
    // a spawn — the projectile gate on the detonation chains.
    val tankDrop = db.objects.values
        .firstNotNullOfOrNull { it.generalPower("Tank_SuperweaponTankParadrop") }
    Check.isTrue("gpc.tankDropResolved", tankDrop != null)
    Check.eq(
        "gpc.tankDropKind", GeneralPowerKind.SPAWN_UNITS,
        tankDrop!!.variants[0].effect.kind
    )
    Check.eq(
        "gpc.tankDropL3Total", 4,
        tankDrop.variants.maxByOrNull { v -> v.effect.spawns.sumOf { it.second } }
            ?.effect?.spawns?.sumOf { it.second }
    )
    val drop = cc.generalPower("SuperweaponParadropAmerica")
    Check.isTrue("gpc.dropResolved", drop != null)
    Check.eq("gpc.dropVariants", 3, drop!!.variants.size)
    Check.eq(
        "gpc.dropBase",
        listOf("AmericaInfantryRanger" to 5),
        drop.variants[0].effect.spawns
    )
    Check.eq(
        "gpc.dropL3Total", 20,
        drop.variants.first { it.scienceName == "SCIENCE_Paradrop3" }
            .effect.spawns.sumOf { it.second }
    )
    val repair = cc.generalPower("SuperweaponEmergencyRepair")
    Check.isTrue("gpc.repairResolved", repair != null)
    Check.eq("gpc.repairVariants", 3, repair!!.variants.size)
    Check.eq(
        "gpc.repairAmounts",
        listOf(100_000L, 300_000L, 200_000L),
        repair.variants.map { it.effect.healAmountMilli }
    )
    Check.eq(
        "gpc.repairRadius", 100_000L,
        repair.variants[0].effect.healRadiusMilli
    )
    // The five refused America powers, by name.
    for (name in listOf(
        "SuperweaponSpectreGunship", "SuperweaponLeafletDrop",
        "SuperweaponA10ThunderboltMissileStrike",
        "SpecialPowerSpyDrone", "SpecialPowerSpySatellite"
    )) {
        Check.isTrue("gpc.refused.$name", cc.generalPowerRefusals.containsKey(name))
        Check.isTrue("gpc.notResolved.$name", cc.generalPower(name) == null)
    }
    Check.isTrue(
        "gpc.a10Reason",
        cc.generalPowerRefusals["SuperweaponA10ThunderboltMissileStrike"]!!
            .contains("strafing formation")
    )
    Check.isTrue(
        "gpc.droneReason",
        cc.generalPowerRefusals["SpecialPowerSpyDrone"]!!.contains("shroud")
    )
    // The flight anchors: both delivery transports resolve 125.
    Check.eq("gpc.b52Speed", 125_000L, db.objectTemplate("AmericaJetB52")?.speedMilliPerSec)
    Check.eq(
        "gpc.cargoSpeed", 125_000L,
        db.objectTemplate("AmericaJetCargoPlane")?.speedMilliPerSec
    )
    // Pattern beneficiaries: rebel ambush on the GLA command center
    // (base 4, then the data-order UpgradeOCL variants 16 and 8),
    // and the anthrax bomb somewhere in the GLA family.
    val gla = db.objectTemplate("GLACommandCenter")
    val ambush = gla?.generalPower("SuperweaponRebelAmbush")
    Check.isTrue("gpc.ambushResolved", ambush != null)
    Check.eq(
        "gpc.ambushCounts",
        listOf(4, 16, 8),
        ambush!!.variants.map { v -> v.effect.spawns.sumOf { it.second } }
    )
    Check.isTrue(
        "gpc.anthraxResolved",
        db.objects.values.any { it.generalPower("SuperweaponAnthraxBomb") != null }
    )
    // Corpus-wide census (measured; the loader note carries the same
    // numbers): every resolved/refused module in the extract set.
    val resolved = db.objects.values.sumOf { it.generalPowers.size }
    val refused = db.objects.values.sumOf { it.generalPowerRefusals.size }
    println("  slice-29 corpus census: $resolved general powers resolved, $refused refused by name")
    Check.isTrue("gpc.censusResolved", resolved >= 30)
    Check.isTrue("gpc.censusRefused", refused >= 30)
}
