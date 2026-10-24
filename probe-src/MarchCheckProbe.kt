package probe

import zhe.big.BigArchive
import zhe.game.Factions
import zhe.game.GameSession
import zhe.map.ZhMap
import zhe.sim.PassabilityGrid
import zhe.sim.SimWorld
import zhe.sim.TemplateDb
import java.io.File

/**
 * Micro-diagnostic for the slice-18 TIMEOUT: track the first GLA
 * combat units from spawn through rally/dispatch/march on
 * Tournament Desert (China scripted human, GLA builder AI — the
 * same setup as the timed-out probe match). Snapshots every 500
 * ticks to 6000 ticks show whether dispatched units actually
 * advance, and at what speed.
 *
 * Args: <extractDir> <MapsZH.big>
 */
private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

fun main(args: Array<String>) {
    val db = TemplateDb.load(File(args[0]))
    val arc = BigArchive.parse(File(args[1]).readBytes())
    val entry = arc.entries.first { baseName(it.name).equals("Tournament Desert.map", ignoreCase = true) }
    val world = SimWorld(ZhMap.parse(arc.extract(entry)))
    val grid = PassabilityGrid.fromMap(world, db)
    val s = GameSession(
        db = db, world = world, passability = grid,
        humanKit = Factions.CHINA, aiKit = Factions.GLA, powerEnabled = true
    )
    // Minimal driver: keep the human out of the way economically
    // (no orders) so the trace isolates GLA movement. The human
    // still builds nothing; GLA's builder AI runs on its own.
    val tracked = LinkedHashMap<Int, String>()
    for (tick in 0..6000) {
        if (tick % 15 == 0 && tick > 0) {
            // Let the AI act via session steps only (AI acts inside
            // GameSession.step); nothing to drive for the human here.
        }
        if (tick % 500 == 0) {
            val glaCombat = s.sim.entities.filter {
                it.alive && it.ownerId == s.aiPlayer.id && !it.isStatic && it.template.weapon != null
            }
            for (e in glaCombat) {
                if (e.id !in tracked && tracked.size < 12) {
                    tracked[e.id] = e.template.name
                    println("tick=$tick TRACK ${e.template.name} id=${e.id} speed=${e.template.speedMilliPerSec} spawn=(${e.xMilli / 1000}, ${e.yMilli / 1000})")
                }
            }
            println("tick=$tick GLA combat=${glaCombat.size} cash=${s.aiPlayer.cash}")
            for ((id, name) in tracked) {
                val e = s.sim.entity(id)
                if (e == null || !e.alive) {
                    println("  $name id=$id DEAD")
                } else {
                    println("  $name id=$id pos=(${e.xMilli / 1000}, ${e.yMilli / 1000}) order=${e.order}")
                }
            }
        }
        if (tick < 6000) s.step()
    }
    // End-state forensics: for every tracked unit, resolve its
    // combat target (if any) and list nearby entities — a unit
    // frozen mid-map with AttackMove is almost always holding fire
    // on something, and the target tells us what.
    println("== END-STATE TARGETS (from the public event log) ==")
    val fires = s.sim.events.filterIsInstance<zhe.sim.SimEvent.Fire>()
    val damages = s.sim.events.filterIsInstance<zhe.sim.SimEvent.Damage>()
    for ((id, name) in tracked) {
        val e = s.sim.entity(id) ?: continue
        val lastFire = fires.lastOrNull { it.shooterId == id }
        val tgt = lastFire?.let { s.sim.entity(it.targetId) }
        val dmgToTgt = damages.filter { it.targetId == (lastFire?.targetId ?: -1) }
        println("  $name id=$id pos=(${e.xMilli / 1000}, ${e.yMilli / 1000}) order=${e.order} lastFireTarget=${tgt?.template?.name} targetOwner=${tgt?.ownerId} targetAlive=${tgt?.alive} targetHp=${tgt?.healthMilli} targetPos=${if (tgt != null) "(${tgt.xMilli / 1000}, ${tgt.yMilli / 1000})" else "-"} fireCount=${fires.count { it.shooterId == id }} dmgEventsToTarget=${dmgToTgt.size} lastApplied=${dmgToTgt.lastOrNull()?.amountMilli}")
        val near = s.sim.entities.filter { o ->
            o.alive && o.id != id &&
                kotlin.math.abs(o.xMilli - e.xMilli) < 200_000L &&
                kotlin.math.abs(o.yMilli - e.yMilli) < 200_000L
        }
        println("    nearby(<200u): ${near.map { "${it.template.name}(owner=${it.ownerId},hp=${it.healthMilli})" }}")
    }
    println("totalShots=${s.sim.totalShotsFired} totalDeaths=${s.sim.totalDeaths} totalDamageMilli=${s.sim.totalDamageDealtMilli}")
}
