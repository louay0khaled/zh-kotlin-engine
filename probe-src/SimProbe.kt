package probe

import zhe.big.BigArchive
import zhe.map.ZhMap
import zhe.sim.Order
import zhe.sim.Entity
import zhe.sim.PassabilityGrid
import zhe.sim.Pathfinder
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.Simulation
import zhe.sim.SkirmishAi
import zhe.sim.TICKS_PER_SECOND
import zhe.sim.IniPatchLayer
import zhe.sim.TemplateDb
import java.io.File
import kotlin.system.exitProcess

/**
 * Stage-3 headless proof on real data (slice 2: pathfinding + splash):
 *
 *  - templates resolved from the real extract set (INIZH.big contents)
 *  - world = the real Tournament Tundra map from MapsZH.big: sides, player
 *    starts, placed structures instantiated as statics
 *  - passability grid derived from the map's decoded data (layer counts
 *    printed); the skirmish routes through A* over it
 *  - skirmish: America Crusaders vs GLA Scorpions + Quad Cannons, spawned
 *    at two player starts with attack-move orders toward each other; one
 *    production order (a Crusader) executed by the America player
 *  - pathfinding scenario: one Crusader walks between two player starts
 *    whose straight line crosses painted-cliff cells; the A* route must
 *    cross none, arrive within budget, and never occupy a blocked cell
 *  - assertions: movement, shots, damage (incl. at least one armor
 *    multiplier != 100%), death(s), production cash/spawn exactness
 *  - determinism: both scenarios run twice; digests/ticks must match
 *
 * Slice 3 adds two scenarios on the same real map:
 *  - armed static: GLA armor ordered at an America Patriot battery
 *    (scenario-placed at the America start — Tundra's 21 placed statics
 *    are all unarmed, verified at runtime); the battery must acquire,
 *    fire with its real PatriotMissileWeapon stats, and damage the
 *    attackers; the attackers may kill it (targetable statics)
 *  - supply: a China SupplyCenter (scenario-placed at a third start) +
 *    a ChinaVehicleSupplyTruck hauling from Tundra's real neutral
 *    SupplyDocks; one full round trip must pay exactly
 *    MaxBoxes x ValuePerSupplyBox (4 x 75 = 300), twice, identically
 *
 * Slice 4 adds the full-match scenario:
 *  - AI vs AI on Tundra: America vs GLA at the first two player starts,
 *    each side scenario-given its own faction's CommandCenter + vehicle
 *    factory + supply structure (AmericaCommandCenter/AmericaWarFactory/
 *    AmericaSupplyCenter vs GLACommandCenter/GLAArmsDealer/
 *    GLASupplyStash — all resolved from the real INI set; production
 *    catalogs derived through the Object -> CommandSet -> CommandButton
 *    UNIT_BUILD chain) plus one supply hauler each (Chinook / Worker)
 *    and the real DefaultStartingCash. After setup the match is fully
 *    AI-driven (zhe.sim.SkirmishAi): no scripted orders to either side.
 *    It runs until an elimination or a 60,000-tick cap.
 *
 * Any failed assertion aborts with a nonzero exit code.
 */
private var failures = 0

private fun assert(name: String, cond: Boolean, detail: String = "") {
    if (cond) {
        println("  PASS $name")
    } else {
        failures++
        println("  FAIL $name $detail")
    }
}

private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

private class ScenarioResult(
    val digest: String,
    val sim: Simulation,
    val ticksRun: Int,
    val movedCount: Int,
    val producedSpawned: Boolean,
    val damageByMult: Map<Pair<String, Int>, Long>
)

private fun runScenario(db: TemplateDb, world: SimWorld, grid: PassabilityGrid): ScenarioResult {
    val sim = Simulation(world, grid, db.valuePerSupplyBox)
    val starts = world.playerStarts
    val startNums = starts.keys.sorted()
    require(startNums.size >= 2) { "need at least 2 player starts, got $startNums" }
    val (ax, ay) = starts[startNums[0]]!!
    val (bx, by) = starts[startNums[1]]!!

    val america = sim.addPlayer("America", "America", db.defaultStartingCash, ax, ay)
    val gla = sim.addPlayer("GLA", "GLA", db.defaultStartingCash, bx, by)

    // The map's placed structures become inert statics (health, no fire).
    var statics = 0
    for (s in world.staticSpawns(db)) {
        val t = db.objectTemplate(s.templateName) ?: continue
        sim.spawnStatic(t, s.xMilli, s.yMilli)
        statics++
    }

    val crusader = db.objectTemplate("AmericaTankCrusader")!!
    val scorpion = db.objectTemplate("GLATankScorpion")!!
    val quad = db.objectTemplate("GLAVehicleQuadCannon")!!

    // Formation offsets (milli-units) around each start anchor.
    val formation = listOf(
        0L to 0L, 35_000L to 0L, -35_000L to 0L,
        0L to 35_000L, 0L to -35_000L, 35_000L to 35_000L
    )
    val spawnPos = HashMap<Int, Pair<Long, Long>>()
    val forceA = ArrayList<Int>()
    val forceB = ArrayList<Int>()
    repeat(4) { i ->
        val (dx, dy) = formation[i]
        val e = sim.spawn(crusader, america.id, ax + dx, ay + dy)
        e.order = Order.AttackMoveTo(bx, by)
        spawnPos[e.id] = e.xMilli to e.yMilli
        forceA += e.id
    }
    repeat(4) { i ->
        val (dx, dy) = formation[i]
        val e = sim.spawn(scorpion, gla.id, bx + dx, by + dy)
        e.order = Order.AttackMoveTo(ax, ay)
        spawnPos[e.id] = e.xMilli to e.yMilli
        forceB += e.id
    }
    repeat(2) { i ->
        val (dx, dy) = formation[4 + i]
        val e = sim.spawn(quad, gla.id, bx + dx, by + dy)
        e.order = Order.AttackMoveTo(ax, ay)
        spawnPos[e.id] = e.xMilli to e.yMilli
        forceB += e.id
    }

    // One production order: America builds a Crusader at tick 0.
    val cashBefore = america.cash
    val accepted = sim.orderProduction(america, crusader)
    check(accepted) { "production order unexpectedly rejected" }
    check(america.cash == cashBefore - crusader.buildCost) {
        "cash after order ${america.cash} != $cashBefore - ${crusader.buildCost}"
    }

    var producedSpawned = false
    var seenEvents = 0
    var ticksRun = 0
    val maxTicks = 9000 // 300 sim-seconds: travel + a full battle
    while (ticksRun < maxTicks) {
        sim.step()
        ticksRun++
        // Order freshly produced units into the battle.
        while (seenEvents < sim.events.size) {
            val ev = sim.events[seenEvents++]
            if (ev is SimEvent.Spawn && ev.produced) {
                producedSpawned = true
                sim.entity(ev.entityId)?.order = Order.AttackMoveTo(bx, by)
            }
        }
        val aAlive = sim.aliveCombatantsOf(america.id).size
        val bAlive = sim.aliveCombatantsOf(gla.id).size
        if (ticksRun >= crusader.buildTimeTicks && (aAlive == 0 || bAlive == 0)) break
    }

    var moved = 0
    for ((id, pos) in spawnPos) {
        val e = sim.entity(id) ?: continue
        val dx = e.xMilli - pos.first
        val dy = e.yMilli - pos.second
        if (dx * dx + dy * dy > 1_000_000L) moved++ // moved more than 1 world unit
    }
    val damageByMult = sim.events.filterIsInstance<SimEvent.Damage>()
        .groupingBy { it.damageType to it.multiplierTenThousandths }
        .fold(0L) { acc, ev -> acc + ev.amountMilli }

    println(
        "  scenario: ticks=$ticksRun statics=$statics shots=${sim.totalShotsFired}" +
            " damage=${sim.totalDamageDealtMilli} deaths=${sim.totalDeaths}" +
            " aliveA=${sim.aliveCombatantsOf(america.id).size} aliveB=${sim.aliveCombatantsOf(gla.id).size}" +
            " cashA=${america.cash} cashB=${gla.cash}"
    )
    return ScenarioResult(sim.digest(), sim, ticksRun, moved, producedSpawned, damageByMult)
}

/** Distinct blocked cells the straight segment a->b enters (quarter-cell sampling), excluding the start cell. */
private fun straightLineBlockedCells(grid: PassabilityGrid, ax: Long, ay: Long, bx: Long, by: Long): Int {
    val dx = bx - ax
    val dy = by - ay
    val dist = kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toLong()
    val steps = maxOf(1L, (dist + 2_499L) / 2_500L).toInt()
    val blocked = HashSet<Pair<Int, Int>>()
    var prev = grid.cellOf(ax, ay)
    for (i in 1..steps) {
        val x = ax + dx * i / steps
        val y = ay + dy * i / steps
        val cell = grid.cellOf(x, y)
        if (cell != prev) {
            if (!grid.isPassable(cell.first, cell.second)) blocked += cell
            prev = cell
        }
    }
    return blocked.size
}

private class PathRunResult(val arrivalTick: Int, val violations: Int, val endX: Long, val endY: Long)

private class ArmedStaticResult(
    val digest: String,
    val batteryFires: Int,
    val damageToAttackersMilli: Long,
    val batteryAlive: Boolean,
    val attackersAlive: Int,
    val ticksRun: Int,
    val setupNote: String
)

/** Slice-3: an armed structure defends against an ordered attack, on the real map. */
private fun runArmedStaticScenario(db: TemplateDb, world: SimWorld, grid: PassabilityGrid): ArmedStaticResult {
    val sim = Simulation(world, grid, db.valuePerSupplyBox)
    val starts = world.playerStarts
    val startNums = starts.keys.sorted()
    val (ax, ay) = starts[startNums[0]]!!
    val (bx, by) = starts[startNums[1]]!!
    val america = sim.addPlayer("America", "America", db.defaultStartingCash, ax, ay)
    val gla = sim.addPlayer("GLA", "GLA", db.defaultStartingCash, bx, by)

    for (s in world.staticSpawns(db)) {
        sim.spawnStatic(db.objectTemplate(s.templateName)!!, s.xMilli, s.yMilli)
    }
    val armedStatics = sim.entities.filter { it.isStatic && it.template.weapon != null }
    val battery: Entity
    val setupNote: String
    if (armedStatics.isEmpty()) {
        // Verified on the real map: none of Tundra's 21 statics is armed.
        val pt = db.objectTemplate("AmericaPatriotBattery")
            ?: error("AmericaPatriotBattery missing from the real data")
        battery = sim.spawnStatic(pt, ax + 100_000, ay, america.id)
        setupNote = "map has no armed statics; scenario-placed AmericaPatriotBattery (owner America) at start #${startNums[0]}"
    } else {
        battery = armedStatics.first()
        setupNote = "using map static ${battery.template.name}"
    }
    val bw = battery.template.weapon!!
    println(
        "  $setupNote; weapon=${battery.template.weaponName} dmg=${bw.damageMilli}" +
            " range=${bw.attackRangeMilli} delayTicks=${bw.delayTicks}" +
            " projSpeed=${bw.weaponSpeedMilliPerSec} projObj=${bw.projectileObjectName}"
    )

    val scorpion = db.objectTemplate("GLATankScorpion")!!
    val attackers = ArrayList<Entity>()
    repeat(3) { i ->
        val e = sim.spawn(scorpion, gla.id, bx + i * 40_000L, by)
        e.order = Order.AttackMoveTo(battery.xMilli, battery.yMilli)
        attackers += e
    }
    val attackerIds = attackers.map { it.id }.toSet()
    var ticks = 0
    val maxTicks = 30000
    while (ticks < maxTicks) {
        sim.step()
        ticks++
        if (attackers.none { it.alive } || !battery.alive) break
    }
    val batteryFires = sim.events.filterIsInstance<SimEvent.Fire>().count { it.shooterId == battery.id }
    // Only the battery shoots EXPLOSION here (scorpions share one owner,
    // so they never damage each other); splash is radius-5 and cannot
    // reach them from battery impacts either.
    val damageToAttackers = sim.events.filterIsInstance<SimEvent.Damage>()
        .filter { it.targetId in attackerIds }
        .sumOf { it.amountMilli }
    println(
        "  armed-static: ticks=$ticks batteryFires=$batteryFires" +
            " damageToAttackers=$damageToAttackers batteryAlive=${battery.alive}" +
            " attackersAlive=${attackers.count { it.alive }} shots=${sim.totalShotsFired}"
    )
    return ArmedStaticResult(
        sim.digest(), batteryFires, damageToAttackers, battery.alive,
        attackers.count { it.alive }, ticks, setupNote
    )
}

private class SupplyResult(
    val digest: String,
    val deliveries: Int,
    val cash: Int,
    val ticksRun: Int
)

/** Slice-3: a supply truck hauls from the map's real docks to a scenario-placed center. */
private fun runSupplyScenario(db: TemplateDb, world: SimWorld, grid: PassabilityGrid): SupplyResult {
    val sim = Simulation(world, grid, db.valuePerSupplyBox)
    val starts = world.playerStarts
    val startNums = starts.keys.sorted()
    require(startNums.size >= 3) { "need 3 starts for the supply scenario, got $startNums" }
    val (hx, hy) = starts[startNums[2]]!!
    val china = sim.addPlayer("China", "China", 5000, hx, hy)

    for (s in world.staticSpawns(db)) {
        sim.spawnStatic(db.objectTemplate(s.templateName)!!, s.xMilli, s.yMilli)
    }
    val centerT = db.objectTemplate("ChinaSupplyCenter")
        ?: error("ChinaSupplyCenter missing from the real data")
    val truckT = db.objectTemplate("ChinaVehicleSupplyTruck")
        ?: error("ChinaVehicleSupplyTruck missing from the real data")
    val spec = truckT.supplySpec ?: error("ChinaVehicleSupplyTruck has no SupplyTruckAIUpdate spec")
    println(
        "  supply: center=ChinaSupplyCenter truck=ChinaVehicleSupplyTruck" +
            " maxBoxes=${spec.maxBoxes} centerDelayTicks=${spec.centerDelayTicks}" +
            " whDelayTicksPerBox=${spec.warehouseDelayTicksPerBox}" +
            " valuePerSupplyBox=${db.valuePerSupplyBox}"
    )
    val center = sim.spawnStatic(centerT, hx, hy, china.id)
    val truck = sim.spawnSupplyTruck(truckT, china, center)
    var ticks = 0
    val maxTicks = 30000
    while (ticks < maxTicks) {
        sim.step()
        ticks++
        if (sim.events.any { it is SimEvent.SupplyDelivered }) break
    }
    val deliveries = sim.events.filterIsInstance<SimEvent.SupplyDelivered>()
    println(
        "  supply: ticks=$ticks deliveries=${deliveries.size}" +
            " cash=${china.cash} truckAlive=${truck.alive}" +
            (deliveries.firstOrNull()?.let { " first=${it.serialize()}" } ?: "")
    )
    return SupplyResult(sim.digest(), deliveries.size, china.cash, ticks)
}

private class MatchResult(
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
    val glaStructures: Int
)

private fun isqrt(v: Long): Long {
    var r = kotlin.math.sqrt(v.toDouble()).toLong()
    while ((r + 1) * (r + 1) <= v) r++
    while (r * r > v) r--
    return r
}

/**
 * Slice-4: the full AI-vs-AI skirmish. Scenario setup only: both sides
 * get their own faction's CommandCenter + vehicle factory + supply
 * structure at their real player start (factory 90 units toward the
 * enemy, supply structure 90 units sideways), one supply hauler each and
 * the real DefaultStartingCash. Production catalogs come from the
 * INI-derived production graph; after setup, zhe.sim.SkirmishAi drives
 * both sides with no scripted orders. The kernel has no power mechanic,
 * so no power structures are placed.
 */
private fun runMatchScenario(db: TemplateDb, world: SimWorld, grid: PassabilityGrid): MatchResult {
    val sim = Simulation(world, grid, db.valuePerSupplyBox, db.productions.resolve(db))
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

    // Returns (factory ids in spawn order, supply-center entity).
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
        // War-factory rally: 80 units past the factory edge toward the enemy start.
        val dx = ex - fac.xMilli
        val dy = ey - fac.yMilli
        val len = isqrt(dx * dx + dy * dy).coerceAtLeast(1)
        val standoff = (fac.template.geometryMajorRadiusMilli ?: 10_000L) + 80_000
        sim.setFactoryRallyPoint(fac, fac.xMilli + dx * standoff / len, fac.yMilli + dy * standoff / len)
        println(
            "  match setup ${player.name}: $commandCenter @($hx, $hy), $factory @(${fac.xMilli}, ${fac.yMilli})," +
                " $supply @(${sup.xMilli}, ${sup.yMilli}), hauler=$hauler," +
                " rally=(${fac.xMilli + dx * standoff / len}, ${fac.yMilli + dy * standoff / len})"
        )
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

    val maxTicks = 60_000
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

    val result = MatchResult(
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
        glaStructures = sim.structuresOf(gla.id).size
    )
    println(
        "  match: ticks=${result.ticksRun} winner=${result.winnerName ?: "NONE (cap)"}" +
            " produced A=${result.americaCombatProduced} G=${result.glaCombatProduced}" +
            " deliveries A=${result.americaDeliveries} G=${result.glaDeliveries}" +
            " deaths=${result.deaths}" +
            " cash A=${result.americaCash} G=${result.glaCash}" +
            " army A=${result.americaArmy} G=${result.glaArmy}" +
            " structures A=${result.americaStructures} G=${result.glaStructures}"
    )
    return result
}

/** One Crusader walks start->goal on the grid; counts ticks spent in blocked cells. */
private fun runPathScenario(
    db: TemplateDb,
    world: SimWorld,
    grid: PassabilityGrid,
    start: Pair<Long, Long>,
    goal: Pair<Long, Long>,
    budget: Int
): PathRunResult {
    val sim = Simulation(world, grid)
    val player = sim.addPlayer("Walker", "America", 0, start.first, start.second)
    val crusader = db.objectTemplate("AmericaTankCrusader")!!
    val unit = sim.spawn(crusader, player.id, start.first, start.second)
    unit.order = Order.MoveTo(goal.first, goal.second)
    var violations = 0
    var tick = 0
    while (unit.order != Order.Idle && tick < budget) {
        sim.step()
        tick++
        if (!grid.isPassableAt(unit.xMilli, unit.yMilli)) violations++
    }
    val arrived = unit.order == Order.Idle && unit.xMilli == goal.first && unit.yMilli == goal.second
    return PathRunResult(if (arrived) tick else -1, violations, unit.xMilli, unit.yMilli)
}

fun main(args: Array<String>) {
    val extractDir = File(args[0])
    val bigPath = args[1]

    println("== TEMPLATE DB (real INI extract set: ${extractDir.path}) ==")
    // Slice 21: optional Community Patch layer (3rd arg = patch .big).
    val patchLayer = args.getOrNull(2)?.let { p ->
        IniPatchLayer.fromArchive(BigArchive.parse(File(p).readBytes())).also {
            println("== COMMUNITY PATCH LAYER: active — ${it.totalIniEntries} INI entries, ${it.consumedIniEntries} consumed by the sim roles ==")
        }
    }
    val db = TemplateDb.load(extractDir, patchLayer)
    db.notes.forEach { println("  $it") }
    println("  weapons=${db.weapons.size} armors=${db.armors.size} locomotors=${db.locomotors.size}")
    println("  GameData DefaultStartingCash = ${db.defaultStartingCash}")
    for (name in listOf("AmericaTankCrusader", "GLATankScorpion", "GLAVehicleQuadCannon")) {
        val t = db.objectTemplate(name)
        check(t != null) { "template $name missing from the real data" }
        val w = t.weapon
        println(
            "  $name: side=${t.side} hp=${t.maxHealthMilli} cost=${t.buildCost} buildTicks=${t.buildTimeTicks}" +
                " speed=${t.speedMilliPerSec} vision=${t.visionRangeMilli}" +
                " weapon=${t.weaponName}(dmg=${w?.damageMilli} type=${w?.damageType} range=${w?.attackRangeMilli}" +
                " delayTicks=${w?.delayTicks} projSpeed=${w?.weaponSpeedMilliPerSec})" +
                " armor=${t.armorName} locomotor=${t.locomotorName}"
        )
    }
    val tankArmor = db.armors["tankarmor"]
    check(tankArmor != null) { "TankArmor missing" }
    println(
        "  TankArmor multipliers: SMALL_ARMS=${tankArmor.multiplierFor("SMALL_ARMS")} (10k=100%)" +
            " ARMOR_PIERCING=${tankArmor.multiplierFor("ARMOR_PIERCING")} (unlisted -> default ${tankArmor.defaultMult})"
    )

    println("== WORLD (Tournament Tundra from $bigPath) ==")
    val arc = BigArchive.parse(File(bigPath).readBytes())
    val entry = arc.entries.firstOrNull { baseName(it.name).equals("Tournament Tundra.map", ignoreCase = true) }
    check(entry != null) { "Tournament Tundra.map not in archive" }
    val map = ZhMap.parse(arc.extract(entry))
    val world = SimWorld(map)
    println("  map='${map.mapName}' tiles=${world.widthTiles}x${world.heightTiles} border=${world.borderTiles}")
    println("  sides(${world.sides.size}): " + world.sides.joinToString(", ") { "${it.name}[${it.faction}]" })
    println("  playerStarts: " + world.playerStarts.entries.joinToString(", ") {
        "#${it.key} -> (${it.value.first / 1000}, ${it.value.second / 1000})"
    })
    val statics = world.staticSpawns(db)
    println("  static structures instantiated: ${statics.size} " +
        statics.groupingBy { it.templateName }.eachCount().entries
            .sortedByDescending { it.value }.take(8)
            .joinToString(", ") { "${it.key} x${it.value}" })

    println("== PASSABILITY (derived from the decoded map data) ==")
    val grid = PassabilityGrid.fromMap(world, db)
    println(
        "  grid=${grid.width}x${grid.height} border=${grid.borderTiles}" +
            " blocked=${grid.blockedCount} passable=${grid.passableCount}"
    )
    println(
        "  layers: cliffState=${grid.countReason(PassabilityGrid.REASON_CLIFF_STATE)}" +
            " cliffIndex=${grid.countReason(PassabilityGrid.REASON_CLIFF_INDEX)}" +
            " slope>=${PassabilityGrid.DEFAULT_SLOPE_THRESHOLD}=${grid.countReason(PassabilityGrid.REASON_SLOPE)}" +
            " structure=${grid.countReason(PassabilityGrid.REASON_STRUCTURE)}" +
            " frame=${grid.countReason(PassabilityGrid.REASON_FRAME)}"
    )
    // Reachability of every player start from every other (A* must connect them all).
    val startCells = world.playerStarts.entries.sortedBy { it.key }
        .map { it.key to grid.cellOf(it.value.first, it.value.second) }
    var allConnected = true
    for ((na, ca) in startCells) {
        for ((nb, cb) in startCells) {
            if (na >= nb) continue
            val p = Pathfinder.findPath(grid, ca.first, ca.second, cb.first, cb.second)
            println("  starts #$na $ca <-> #$nb $cb: path=${p?.size ?: -1} cells, cost=${p?.let { Pathfinder.pathCost(it) } ?: -1}")
            if (p == null) allConnected = false
        }
    }
    assert("all player starts mutually reachable", allConnected)

    println("== SCENARIO RUN 1 ==")
    val r1 = runScenario(db, world, grid)
    println("== SCENARIO RUN 2 (determinism) ==")
    val r2 = runScenario(db, world, grid)

    println("== PATHFINDING SCENARIO (Tournament Tundra, real cliff bands) ==")
    // First pair of player starts whose straight line crosses blocked
    // cells but which A* connects — the evidence pair for this slice.
    var chosen: Triple<Pair<Long, Long>, Pair<Long, Long>, List<Pair<Int, Int>>>? = null
    var straightBlocked = 0
    val startList = world.playerStarts.entries.sortedBy { it.key }
    outer@ for (i in startList.indices) {
        for (j in i + 1 until startList.size) {
            val a = startList[i].value
            val b = startList[j].value
            val blockedCount = straightLineBlockedCells(grid, a.first, a.second, b.first, b.second)
            if (blockedCount < 1) continue
            val ca = grid.cellOf(a.first, a.second)
            val cb = grid.cellOf(b.first, b.second)
            val path = Pathfinder.findPath(grid, ca.first, ca.second, cb.first, cb.second) ?: continue
            chosen = Triple(a, b, path)
            straightBlocked = blockedCount
            println(
                "  pair: starts #${startList[i].key} $ca -> #${startList[j].key} $cb;" +
                    " straight line crosses $blockedCount blocked cells;" +
                    " A* path = ${path.size} cells, cost ${Pathfinder.pathCost(path)}"
            )
            break@outer
        }
    }
    assert("a cliff-separated start pair exists", chosen != null)
    var pathArrival1 = -1
    var pathArrival2 = -1
    if (chosen != null) {
        val (a, b, path) = chosen
        val pathBlocked = path.count { !grid.isPassable(it.first, it.second) }
        println("  A* path cells on blocked terrain: $pathBlocked")
        assert("A* path crosses 0 blocked cells", pathBlocked == 0)
        val crusaderSpeed = db.objectTemplate("AmericaTankCrusader")!!.speedMilliPerSec
        val approxWorldMilli = Pathfinder.pathCost(path) * 1_000L
        val budget = (approxWorldMilli * TICKS_PER_SECOND / crusaderSpeed * 2 + 600).toInt()
        println("  walk budget: $budget ticks (path ~$approxWorldMilli milli at $crusaderSpeed milli/s)")
        val pr1 = runPathScenario(db, world, grid, a, b, budget)
        val pr2 = runPathScenario(db, world, grid, a, b, budget)
        pathArrival1 = pr1.arrivalTick
        pathArrival2 = pr2.arrivalTick
        println(
            "  walk run1: arrivalTick=${pr1.arrivalTick} blockedCellTicks=${pr1.violations}" +
                " end=(${pr1.endX}, ${pr1.endY}); run2: arrivalTick=${pr2.arrivalTick} blockedCellTicks=${pr2.violations}"
        )
        assert("path walk arrived within budget", pr1.arrivalTick > 0, "arrival=${pr1.arrivalTick} budget=$budget")
        assert("path walk never occupied a blocked cell", pr1.violations == 0, "violations=${pr1.violations}")
        assert("path walk deterministic", pr1.arrivalTick == pr2.arrivalTick && pr1.violations == pr2.violations)
    }

    println("== ARMED-STATIC SCENARIO (slice 3) ==")
    val b1 = runArmedStaticScenario(db, world, grid)
    println("== ARMED-STATIC SCENARIO RUN 2 (determinism) ==")
    val b2 = runArmedStaticScenario(db, world, grid)

    println("== SUPPLY SCENARIO (slice 3) ==")
    val c1 = runSupplyScenario(db, world, grid)
    println("== SUPPLY SCENARIO RUN 2 (determinism) ==")
    val c2 = runSupplyScenario(db, world, grid)

    println("== ASSERTIONS ==")
    assert("units moved", r1.movedCount >= 8, "moved=${r1.movedCount}")
    assert("shots fired > 0", r1.sim.totalShotsFired > 0, "shots=${r1.sim.totalShotsFired}")
    assert("damage dealt > 0", r1.sim.totalDamageDealtMilli > 0, "damage=${r1.sim.totalDamageDealtMilli}")
    val nonDefault = r1.damageByMult.entries.filter { it.key.second != 10_000 }
    assert(
        "an armor multiplier != 100% was applied",
        nonDefault.isNotEmpty(),
        "damageByMult=${r1.damageByMult}"
    )
    nonDefault.forEach {
        println("    non-default multiplier: ${it.key.first} x${it.key.second}/10000 -> ${it.value} milli damage")
    }
    assert("at least one death", r1.sim.totalDeaths >= 1, "deaths=${r1.sim.totalDeaths}")
    assert("production unit spawned", r1.producedSpawned)
    val americaFinal = r1.sim.players.values.first { it.name == "America" }
    val crusaderCost = db.objectTemplate("AmericaTankCrusader")!!.buildCost
    assert(
        "production cash delta == -BuildCost exactly",
        americaFinal.cash == db.defaultStartingCash - crusaderCost,
        "cash=${americaFinal.cash} expected=${db.defaultStartingCash - crusaderCost}"
    )
    assert("determinism: identical digests", r1.digest == r2.digest, "${r1.digest} vs ${r2.digest}")
    println("  digest: ${r1.digest}")

    println("== SLICE-3 ASSERTIONS ==")
    assert("armed static fired its weapon", b1.batteryFires > 0, "fires=${b1.batteryFires}")
    assert(
        "armed static damaged its attackers",
        b1.damageToAttackersMilli > 0,
        "damage=${b1.damageToAttackersMilli}"
    )
    assert(
        "armed-static scenario deterministic",
        b1.digest == b2.digest && b1.batteryFires == b2.batteryFires,
        "${b1.digest} vs ${b2.digest}"
    )
    println("  armed-static digest: ${b1.digest}")
    assert("supply: at least one delivery", c1.deliveries >= 1, "deliveries=${c1.deliveries}")
    val expectedCash = 5000 + 4 * db.valuePerSupplyBox
    assert(
        "supply: cash delta == MaxBoxes x ValuePerSupplyBox exactly",
        c1.cash == expectedCash,
        "cash=${c1.cash} expected=$expectedCash (4 x ${db.valuePerSupplyBox})"
    )
    assert(
        "supply scenario deterministic",
        c1.digest == c2.digest && c1.deliveries == c2.deliveries,
        "${c1.digest} vs ${c2.digest}"
    )
    println("  supply digest: ${c1.digest}")

    println("== SKIRMISH MATCH SCENARIO (slice 4, AI vs AI) ==")
    for (f in listOf(
        "AmericaCommandCenter", "AmericaWarFactory", "AmericaSupplyCenter",
        "GLACommandCenter", "GLAArmsDealer", "GLASupplyStash"
    )) {
        println("  catalog $f -> ${db.productions.productsOf(f)}")
    }
    val m1 = runMatchScenario(db, world, grid)
    println("== SKIRMISH MATCH RUN 2 (determinism) ==")
    val m2 = runMatchScenario(db, world, grid)

    println("== SLICE-4 ASSERTIONS ==")
    assert("match: America produced >= 5 combat units", m1.americaCombatProduced >= 5, "produced=${m1.americaCombatProduced}")
    assert("match: GLA produced >= 5 combat units", m1.glaCombatProduced >= 5, "produced=${m1.glaCombatProduced}")
    assert("match: America supply deliveries >= 2", m1.americaDeliveries >= 2, "deliveries=${m1.americaDeliveries}")
    assert("match: GLA supply deliveries >= 2", m1.glaDeliveries >= 2, "deliveries=${m1.glaDeliveries}")
    assert("match: total deaths >= 5", m1.deaths >= 5, "deaths=${m1.deaths}")
    assert(
        "match: winner declared or 60000-tick cap reached",
        m1.winnerName != null || m1.ticksRun == 60_000,
        "winner=${m1.winnerName} ticks=${m1.ticksRun}"
    )
    if (m1.winnerName == null) {
        println(
            "  STALEMATE at the cap: America cash=${m1.americaCash} army=${m1.americaArmy}" +
                " structures=${m1.americaStructures}; GLA cash=${m1.glaCash} army=${m1.glaArmy}" +
                " structures=${m1.glaStructures} — neither side was eliminated in ${m1.ticksRun} ticks."
        )
    }
    assert(
        "match deterministic",
        m1.digest == m2.digest && m1.ticksRun == m2.ticksRun,
        "${m1.digest} vs ${m2.digest}"
    )
    println("  match digest: ${m1.digest}")

    if (failures > 0) {
        println("SIM PROBE: $failures ASSERTION(S) FAILED")
        exitProcess(1)
    }
    println("SIM PROBE: ALL ASSERTIONS PASSED")
}
