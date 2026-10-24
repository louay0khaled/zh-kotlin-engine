package probe

import zhe.big.BigArchive
import zhe.game.FactionKit
import zhe.game.Factions
import zhe.game.GameSession
import zhe.map.ZhMap
import zhe.sim.PassabilityGrid
import zhe.sim.SimWorld
import zhe.sim.TemplateDb
import java.io.File

/**
 * Diagnostic for slice-18 probe matches: replays ONE from-scratch
 * match (configurable map + kits) with the SAME v2 driver as
 * SkirmishProbe, printing a per-side census every 10,000 ticks and
 * a full alive-entity census at the end, so a TIMEOUT's endgame
 * state (mass forming? staged deaths? assault outcomes? remnant
 * hunt?) is measured instead of guessed.
 *
 * Args: <extractDir> <MapsZH.big> <map entry basename> <humanKitId> <aiKitId> [tickCap]
 */
private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

fun main(args: Array<String>) {
    val db = TemplateDb.load(File(args[0]))
    val arc = BigArchive.parse(File(args[1]).readBytes())
    val mapName = args[2]
    val humanKit = Factions.byId(args[3]) ?: error("unknown kit ${args[3]}")
    val aiKit = Factions.byId(args[4]) ?: error("unknown kit ${args[4]}")
    val cap = if (args.size > 5) args[5].toInt() else GameSession.DEFAULT_MAX_TICKS
    val entry = arc.entries.first { baseName(it.name).equals(mapName, ignoreCase = true) }
    val world = SimWorld(ZhMap.parse(arc.extract(entry)))
    val grid = PassabilityGrid.fromMap(world, db)
    val s = GameSession(
        db = db, world = world, passability = grid,
        humanKit = humanKit, aiKit = aiKit, powerEnabled = true
    )
    val driver = SkirmishDiagDriver(s, humanKit)
    var ticks = 0
    fun census(tick: Int) {
        for ((label, id) in listOf("HUMAN ${humanKit.label}" to s.human.id, "AI ${aiKit.label}" to s.aiPlayer.id)) {
            val alive = s.sim.entities.filter { it.alive && it.ownerId == id }
            val structs = alive.filter { it.isStatic }.map { it.template.name }
            val units = alive.filter { !it.isStatic }
            val byTemplate = units.groupBy { it.template.name }.mapValues { it.value.size }
            val player = if (id == s.human.id) s.human else s.aiPlayer
            // Order mix + combat centroid: decisive for staging
            // questions (are units Idle at the march point, still
            // MoveTo-marching, or AttackMove-assaulting?).
            val combat = units.filter { it.template.weapon != null }
            val orderMix = combat.groupBy { it.order.javaClass.simpleName }.mapValues { it.value.size }
            val cx = if (combat.isNotEmpty()) combat.sumOf { it.xMilli / 1000 } / combat.size else 0L
            val cy = if (combat.isNotEmpty()) combat.sumOf { it.yMilli / 1000 } / combat.size else 0L
            val spread = combat.maxOfOrNull {
                kotlin.math.max(
                    kotlin.math.abs(it.xMilli / 1000 - cx),
                    kotlin.math.abs(it.yMilli / 1000 - cy)
                )
            } ?: 0L
            println("  tick=$tick $label cash=${player.cash} structures=${structs.size} $structs units=${units.size} $byTemplate")
            println("    combatOrders=$orderMix centroid=($cx, $cy) spread=$spread home=(${player.homeXMilli / 1000}, ${player.homeYMilli / 1000})")
        }
        println("  tick=$tick deaths=${s.sim.totalDeaths} outcome=${s.outcome()}")
    }
    census(0)
    while (!s.isOver && ticks < cap) {
        s.step()
        ticks++
        if (ticks % 15 == 0) driver.drive()
        if (ticks % 10_000 == 0) census(ticks)
    }
    println("== END ticks=$ticks outcome=${s.outcome()} ==")
    census(ticks)
    for ((label, id) in listOf("HUMAN ${humanKit.label}" to s.human.id, "AI ${aiKit.label}" to s.aiPlayer.id)) {
        println("  remnants $label:")
        for (e in s.sim.entities.filter { it.alive && it.ownerId == id }) {
            println("    ${e.template.name} static=${e.isStatic} hp=${e.healthMilli} pos=(${e.xMilli / 1000}, ${e.yMilli / 1000}) order=${e.order}")
        }
    }
}

/** Copy of SkirmishProbe's v2 ScriptedHuman (same rules, probe-local). */
private class SkirmishDiagDriver(private val s: GameSession, private val kit: FactionKit) {

    private fun isCombatProduct(name: String): Boolean {
        val t = s.db.objectTemplate(name) ?: return false
        return t.weapon != null && !t.isStructure && t.supplySpec == null && t.maxHealthMilli != null
    }

    private fun findSpot(template: String): Pair<Long, Long>? {
        val builder = s.sim.entities.firstOrNull {
            it.alive && it.ownerId == s.human.id && it.template.name.equals(kit.builderTemplate, ignoreCase = true)
        } ?: return null
        val hx = s.human.homeXMilli
        val hy = s.human.homeYMilli
        for (ring in 1..8) {
            for (dy in -ring..ring) {
                for (dx in -ring..ring) {
                    if (maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != ring) continue
                    val x = hx + dx * 40_000L
                    val y = hy + dy * 40_000L
                    if (s.validateBuild(builder.id, template, x, y) == null) return x to y
                }
            }
        }
        return null
    }

    fun drive() {
        val human = s.human
        val completed = HashSet<String>()
        val building = HashSet<String>()
        for (e in s.sim.entities) {
            if (!e.alive || e.ownerId != human.id || !e.isStatic) continue
            if (e.underConstruction) building += e.template.name.lowercase() else completed += e.template.name.lowercase()
        }
        val cc = s.sim.entity(s.humanBaseIds[0])
        val builderAlive = s.sim.entities.any {
            it.alive && it.ownerId == human.id && it.template.name.equals(kit.builderTemplate, ignoreCase = true)
        }
        if (!builderAlive && cc != null && cc.alive) {
            val bt = s.productsOf(cc.id).firstOrNull { it.name.equals(kit.builderTemplate, ignoreCase = true) }
            val queued = s.factoryQueue(cc.id).any { it.templateName.equals(kit.builderTemplate, ignoreCase = true) }
            if (bt != null && !queued && human.cash >= bt.buildCost) {
                s.enqueueProduction(cc.id, bt.name)
            }
        }
        val nextBuild = kit.buildOrder.firstOrNull {
            it.lowercase() !in completed && it.lowercase() !in building
        }
        val reserve = nextBuild?.let { s.db.objectTemplate(it)?.buildCost } ?: 0
        if (nextBuild != null && building.isEmpty() && human.cash >= reserve) {
            val spot = findSpot(nextBuild)
            if (spot != null) {
                val builder = s.sim.entities.firstOrNull {
                    it.alive && it.ownerId == human.id &&
                        it.template.name.equals(kit.builderTemplate, ignoreCase = true) &&
                        it.buildSiteId < 0 && it.repairTargetId < 0
                }
                if (builder != null) s.orderBuild(builder.id, nextBuild, spot.first, spot.second)
            }
        }
        val factories = s.sim.entities.filter {
            it.alive && it.ownerId == human.id && it.isStatic && !it.underConstruction &&
                s.productsOf(it.id).isNotEmpty()
        }
        var haulers = s.sim.entities.count {
            it.alive && it.ownerId == human.id && it.template.supplySpec != null
        }
        haulers += factories.sumOf { f ->
            s.factoryQueue(f.id).count { s.db.objectTemplate(it.templateName)?.supplySpec != null }
        }
        val combatQueued = factories.sumOf { f ->
            s.factoryQueue(f.id).count { isCombatProduct(it.templateName) }
        }
        for (f in factories) {
            val products = s.productsOf(f.id)
            val haulerOpt = products.firstOrNull { it.supplySpec != null }
            if (haulerOpt != null && haulers < 2 && human.cash >= haulerOpt.buildCost + reserve) {
                if (s.enqueueProduction(f.id, haulerOpt.name)) haulers++
            }
            val combatOpts = products.filter { isCombatProduct(it.name) }
            if (combatOpts.isEmpty()) continue
            val cheapest = combatOpts.minOf { it.buildCost }
            var pending = combatQueued
            while (pending < 12 && human.cash >= cheapest + 300 + reserve) {
                val pick = combatOpts.firstOrNull { it.buildCost <= human.cash } ?: break
                if (!s.enqueueProduction(f.id, pick.name)) break
                pending++
            }
        }
        fun dist2(ax: Long, ay: Long, bx: Long, by: Long): Long {
            val dx = ax - bx
            val dy = ay - by
            return dx * dx + dy * dy
        }
        val enemyStructuresAlive = s.sim.entities.any {
            it.alive && it.ownerId == s.aiPlayer.id && it.isStatic
        }
        if (!enemyStructuresAlive) {
            val remnants = s.sim.entities.filter { it.alive && it.ownerId == s.aiPlayer.id && !it.isStatic }
            if (remnants.isNotEmpty()) {
                val target = remnants.minWithOrNull(
                    compareBy(
                        { dist2(it.xMilli, it.yMilli, human.homeXMilli, human.homeYMilli) },
                        { it.id }
                    )
                )!!
                s.sim.combatUnitsOf(human.id).chunked(24).forEach { batch ->
                    s.orderAttackMove(batch.map { it.id }, target.xMilli, target.yMilli)
                }
            }
            return
        }
        val hx = human.homeXMilli
        val hy = human.homeYMilli
        val ex = s.aiPlayer.homeXMilli
        val ey = s.aiPlayer.homeYMilli
        val dx = (ex - hx) / 1000.0
        val dy = (ey - hy) / 1000.0
        val len = kotlin.math.sqrt(dx * dx + dy * dy)
        val mx = if (len > 0) (ex - (ex - hx) * 800.0 / len).toLong() else ex
        val my = if (len > 0) (ey - (ey - hy) * 800.0 / len).toLong() else ey
        // v2.3 proximity staging (see SkirmishProbe): stage on
        // position, not on Idle — crowded units never arrive, so
        // Idle-based staging never fires for a big army.
        val combat = s.sim.combatUnitsOf(human.id)
        val staged = combat.filter {
            it.order !is zhe.sim.Order.AttackMoveTo &&
                dist2(it.xMilli, it.yMilli, mx, my) <= 300_000L * 300_000L
        }
        if (staged.size >= 20) {
            // v2.4: nearest surviving enemy structure to the march
            // point, not the anchor (see SkirmishProbe).
            val target = s.sim.entities
                .filter { it.alive && it.ownerId == s.aiPlayer.id && it.isStatic }
                .minWithOrNull(
                    compareBy(
                        { dist2(it.xMilli, it.yMilli, mx, my) },
                        { it.id }
                    )
                )
            if (target != null) {
                staged.chunked(24).forEach { batch ->
                    s.orderAttackMove(batch.map { it.id }, target.xMilli, target.yMilli)
                }
            }
        }
        val far = combat.filter {
            it.order !is zhe.sim.Order.AttackMoveTo &&
                dist2(it.xMilli, it.yMilli, mx, my) > 300_000L * 300_000L
        }
        far.chunked(12).forEach { batch ->
            s.orderMove(batch.map { it.id }, mx, my)
        }
    }
}
