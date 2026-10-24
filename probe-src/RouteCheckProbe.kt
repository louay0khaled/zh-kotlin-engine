package probe

import zhe.big.BigArchive
import zhe.map.ZhMap
import zhe.sim.PassabilityGrid
import zhe.sim.Pathfinder
import zhe.sim.SimWorld
import zhe.sim.TemplateDb
import java.io.File

/**
 * Decisive discriminator for the slice-18 match-1 TIMEOUT:
 * is there an A* route from the GLA start to the China start on
 * Tournament Desert, and what does the passability grid look like
 * along the corridor? If a route exists, the home-clustered
 * GLA army is a crowd-gridlock effect; if no route exists, the
 * map's own data blocks the march.
 *
 * Args: <extractDir> <MapsZH.big>
 */
private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

fun main(args: Array<String>) {
    val db = TemplateDb.load(File(args[0]))
    val arc = BigArchive.parse(File(args[1]).readBytes())
    val entry = arc.entries.first { baseName(it.name).equals("Tournament Desert.map", ignoreCase = true) }
    val map = ZhMap.parse(arc.extract(entry))
    val world = SimWorld(map)
    val grid = PassabilityGrid.fromMap(world, db)
    val starts = map.playerStartPositions
    println("starts (player -> milli): $starts")
    // GameSession gives starts[0] to the human, starts[1] to the AI;
    // in the diag run the human was China, the AI GLA.
    val ordered = starts.entries.sortedBy { it.key }.map { it.value }
    val china = ordered[0]
    val gla = ordered[1]
    println("China home (milli): $china  GLA home (milli): $gla")
    val startCell = grid.cellOf(gla.first, gla.second)
    val goalCell = grid.cellOf(china.first, china.second)
    val path = Pathfinder.findPath(grid, startCell.first, startCell.second, goalCell.first, goalCell.second)
    if (path == null) {
        println("ROUTE: NO PATH from GLA home to China home")
    } else {
        println("ROUTE: path exists, ${path.size} cells")
        println("  first 5 cells: ${path.take(5)}")
        println("  last 5 cells: ${path.takeLast(5)}")
    }
    // Corridor sample: passability + block reason every 100 world
    // units along the straight line between the two homes.
    println("corridor samples (every 100 units): pos -> passable? reason-bits")
    var t = 0.0
    while (t <= 1.0) {
        val x = (gla.first + (china.first - gla.first) * t).toLong()
        val y = (gla.second + (china.second - gla.second) * t).toLong()
        val cell = grid.cellOf(x, y)
        val reason = grid.reasonAt(cell.first, cell.second)
        println("  t=${"%.2f".format(t)} pos=(${x / 1000}, ${y / 1000}) cell=$cell pass=${reason == 0} reason=$reason")
        t += 0.05
    }
    println("grid: ${grid.width}x${grid.height} passable=${grid.passableCount} blocked=${grid.blockedCount}")
}
