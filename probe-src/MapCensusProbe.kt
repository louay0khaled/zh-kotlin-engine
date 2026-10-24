package probe

import zhe.big.BigArchive
import zhe.map.ZhMap
import zhe.sim.SimWorld
import zhe.sim.TemplateDb
import java.io.File

/**
 * Slice 18 measurement probe (run once, by hand — not part of build.sh):
 * the map census + faction starting-kit census over the REAL archives.
 *
 * MAPS — every .map entry of MapsZH.big is parsed and reported:
 * entry name, WorldInfo mapName, the player-start waypoints (the
 * representation is proven by dumping the full property dictionaries
 * of two maps' start waypoints), the start numbers SimWorld derives,
 * and the SidesList sides. Corpus-wide waypoint-name patterns expose
 * any start convention that differs from "Player_N_Start". The table
 * is written to out/map-census.tsv (regenerable census artifact —
 * the same rows zhe.map.MapCensus produces; nothing here is typed by
 * hand).
 *
 * FACTIONS — for America / China / GLA, from the real TemplateDb:
 * command-center template, builder template, the CC's UNIT_BUILD
 * products (does the CC produce the builder?), the builder's
 * DOZER_CONSTRUCT palette, the faction hauler(s) and which factories
 * produce them, the power plants (EnergyProduction), and
 * DefaultStartingCash.
 *
 * Args: <MapsZH.big> <extractDir> <outTsv>
 */
private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

fun main(args: Array<String>) {
    val arc = BigArchive.parse(File(args[0]).readBytes())
    val db = TemplateDb.load(File(args[1]))
    val outTsv = File(args[2])

    // ---------------- proof: how starts are represented ----------------
    println("== START REPRESENTATION PROOF (two real files) ==")
    for (proofName in listOf("Tournament Tundra.map", "Dust Devil.map")) {
        val entry = arc.entries.first { baseName(it.name).equals(proofName, ignoreCase = true) }
        val map = ZhMap.parse(arc.extract(entry))
        println("-- $proofName (entry ${entry.name})")
        for (o in map.waypoints) {
            val wname = o.property("waypointName") as? String ?: continue
            if (!wname.contains("Start")) continue
            println(
                "   type=${o.typeName} pos=(${o.x}, ${o.y}, ${o.z}) angle=${o.angle}" +
                    " props=" + o.properties.joinToString(", ") { "${it.key}=${it.value}" }
            )
        }
    }

    // ---------------- map census ----------------
    println("== MAP CENSUS ==")
    val mapEntries = arc.entries.filter { it.name.lowercase().endsWith(".map") }
        .sortedBy { baseName(it.name).lowercase() }
    println("map entries in MapsZH.big: ${mapEntries.size}")
    val patterns = sortedMapOf<String, Int>()
    var skirmish = 0
    val rows = ArrayList<String>()
    rows += "entry\tmapName\tstarts\tstartNums\tsides\tsideNames"
    for (e in mapEntries) {
        val map = ZhMap.parse(arc.extract(e))
        val world = SimWorld(map)
        val starts = world.playerStarts
        for (o in map.waypoints) {
            val wname = o.property("waypointName") as? String ?: continue
            patterns.merge(wname.replace(Regex("\\d+"), "#"), 1) { a, b -> a + b }
        }
        if (starts.size >= 2) skirmish++
        val sideNames = world.sides.joinToString(";") { it.name }
        rows += listOf(
            baseName(e.name),
            map.mapName ?: "",
            starts.size.toString(),
            starts.keys.joinToString(","),
            world.sides.size.toString(),
            sideNames
        ).joinToString("\t")
        println(
            "  ${baseName(e.name)} | mapName=${map.mapName} | starts=${starts.size} ${starts.keys}" +
                " | sides=${world.sides.size} ${world.sides.map { it.name }}"
        )
    }
    outTsv.parentFile?.mkdirs()
    outTsv.writeText(rows.joinToString("\n") + "\n")
    println("SKIRMISH MAPS (starts >= 2): $skirmish / ${mapEntries.size}")
    println("WAYPOINT NAME PATTERNS (digits -> #):")
    for ((p, n) in patterns) println("  $n x $p")

    // ---------------- faction kits ----------------
    println("== FACTION STARTING KITS (real TemplateDb) ==")
    println("DefaultStartingCash = ${db.defaultStartingCash}")
    val factions = listOf("America", "China", "GLA")
    for (f in factions) {
        println("-- $f")
        val sideObjects = db.objects.values.filter { it.side.equals(f, ignoreCase = true) }
        println("   objects with Side=$f: ${sideObjects.size}")
        val ccs = sideObjects.filter { it.isStructure && it.name.contains("CommandCenter") }
        for (cc in ccs) {
            println("   CC candidate: ${cc.name} cost=${cc.buildCost} energy=${cc.energyProduction}")
            println("     CC products: ${db.productions.productsOf(cc.name)}")
        }
        val builders = sideObjects.filter { t ->
            db.constructions.structuresOf(t.name).isNotEmpty()
        }
        for (b in builders) {
            println("   builder: ${b.name} cost=${b.buildCost} supplySpec=${b.supplySpec != null}")
            println("     palette: ${db.constructions.structuresOf(b.name)}")
            println("     produced by: ${db.productions.factoriesByProduct[b.name]}")
        }
        val haulers = sideObjects.filter { it.supplySpec != null && !it.isStructure }
        for (h in haulers) {
            println("   hauler: ${h.name} cost=${h.buildCost} produced by: ${db.productions.factoriesByProduct[h.name]}")
        }
        val plants = sideObjects.filter { it.energyProduction > 0 }
        for (p in plants) {
            println("   power plant: ${p.name} energy=+${p.energyProduction} bonus=${p.energyBonus} cost=${p.buildCost}")
        }
    }
    // The three known command centers in detail (build orders later
    // pick from the palettes above; this pins the exact names).
    for (name in listOf(
        "AmericaCommandCenter", "ChinaCommandCenter", "GLACommandCenter",
        "AmericaVehicleDozer", "ChinaVehicleDozer", "GLAInfantryWorker"
    )) {
        val t = db.objectTemplate(name)
        println("  template $name: ${if (t == null) "MISSING" else "side=${t.side} cost=${t.buildCost} timeTicks=${t.buildTimeTicks} structure=${t.isStructure} supply=${t.supplySpec != null}"}")
    }
}
