package probe

import zhe.big.BigArchive
import zhe.game.Factions
import zhe.game.GameSession
import zhe.map.ZhMap
import zhe.sim.PassabilityGrid
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.TemplateDb
import java.io.File

/**
 * Fast discriminator for the Killing Fields no-combat puzzle:
 * run GLA (scripted v2.2 driver) vs China (builder AI) for a few
 * thousand ticks and count PathFailed events per side, plus the
 * order mix. If PathFailed floods, A* finds no route (terrain
 * barrier) and AttackMove units fall back to Idle forever. If
 * PathFailed is ~0 while GLA units sit in MoveTo, the stuck
 * mechanism is arrival-threshold vs separation noise instead.
 *
 * Args: <extractDir> <MapsZH.big> [ticks]
 */
private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

fun main(args: Array<String>) {
    val db = TemplateDb.load(File(args[0]))
    val arc = BigArchive.parse(File(args[1]).readBytes())
    val cap = if (args.size > 2) args[2].toInt() else 3000
    val entry = arc.entries.first { baseName(it.name).equals("Killing Fields.map", ignoreCase = true) }
    val world = SimWorld(ZhMap.parse(arc.extract(entry)))
    val grid = PassabilityGrid.fromMap(world, db)
    val s = GameSession(
        db = db, world = world, passability = grid,
        humanKit = Factions.GLA, aiKit = Factions.CHINA, powerEnabled = true
    )
    // Minimal human driver: build order + production only (no
    // offense) — enough to field units; the question is whether
    // their MoveTo/AttackMove plans fail.
    var ticks = 0
    while (!s.isOver && ticks < cap) {
        s.step()
        ticks++
    }
    val fails = s.sim.events.filterIsInstance<SimEvent.PathFailed>()
    println("ticks=$ticks PathFailed total=${fails.size}")
    println("  by shooter owner: ${fails.groupBy { s.sim.entity(it.entityId)?.ownerId }.mapValues { it.value.size }}")
    println("  first 10: ${fails.take(10).map { "t=${it.tick} e=${it.entityId} goal=(${it.goalXMilli / 1000}, ${it.goalYMilli / 1000})" }}")
    for ((label, id) in listOf("HUMAN GLA" to s.human.id, "AI China" to s.aiPlayer.id)) {
        val combat = s.sim.entities.filter { it.alive && it.ownerId == id && !it.isStatic && it.template.weapon != null }
        val mix = combat.groupBy { it.order.javaClass.simpleName }.mapValues { it.value.size }
        val cx = if (combat.isNotEmpty()) combat.sumOf { it.xMilli / 1000 } / combat.size else 0L
        val cy = if (combat.isNotEmpty()) combat.sumOf { it.yMilli / 1000 } / combat.size else 0L
        println("  $label combat=${combat.size} orders=$mix centroid=($cx, $cy) home=(${if (id == s.human.id) s.human.homeXMilli / 1000 else s.aiPlayer.homeXMilli / 1000}, ${if (id == s.human.id) s.human.homeYMilli / 1000 else s.aiPlayer.homeYMilli / 1000})")
    }
    println("deaths=${s.sim.totalDeaths} shots=${s.sim.totalShotsFired}")
}
