package zhe.sim

import zhe.map.ZhMap

/**
 * Stage-3 world: a parsed .map exposed in simulation terms — ground height,
 * player sides, player start positions, and the placed structures.
 *
 * Coordinate conventions: one heightmap tile = 10 world units. All world
 * (object-space) coordinates — placed-object positions, waypoint
 * positions, and therefore every sim position — are relative to the
 * PLAYABLE area's corner, not the full grid's: tile (tx, ty) covers
 * object-space [(tx-border)*10, (tx-border+1)*10) x [(ty-border)*10,
 * (ty-border+1)*10). Proven on real files (slice 2): on Tournament
 * Tundra the placed objects' world ranges span 15..2676 in both axes —
 * exactly the 2700-unit playable extent, not the 4100-unit full grid —
 * and only with the border offset do the four player starts land on
 * symmetric open plateau-corner cells (objects on painted-cliff cells
 * drop 511 -> 21, starts on painted-cliff cells 3/4 -> 0/4; a y-flip is
 * decisively worse on MD_USA03). [PassabilityGrid.cellOf] performs the
 * same translation for pathfinding.
 *
 * Height scale: the retail byte->world height factor is not pinned by any
 * artifact on this machine, so ground height is reported in "height units"
 * where 1 sample = 1 world unit (sample * 1000 milli). It grounds entities
 * visually; combat uses 2D distance, so the choice cannot affect any
 * asserted outcome. Labeled here, not hidden.
 */
class SimWorld(val map: ZhMap) {

    /** One decoded player side of the map's SidesList. */
    data class SideInfo(val name: String, val faction: String?, val isHuman: Boolean)

    /** One placed map object that resolves to a STRUCTURE template with health. */
    data class StaticSpawn(
        val templateName: String,
        val xMilli: Long,
        val yMilli: Long,
        /** The map's "originalOwner" property, verbatim (e.g. a team name); null when absent. */
        val ownerLabel: String?
    )

    val widthTiles: Int get() = map.heightMap?.width ?: 0
    val heightTiles: Int get() = map.heightMap?.height ?: 0
    val borderTiles: Int get() = map.heightMap?.borderSize ?: 0

    /** Playable extent in world units: (width - 2*border) * 10 by (height - 2*border) * 10. */
    val playableWidthMilli: Long get() = (widthTiles - 2 * borderTiles) * 10_000L
    val playableHeightMilli: Long get() = (heightTiles - 2 * borderTiles) * 10_000L

    /** Ground height (milli-units) under an object-space world position; 0 outside the map. */
    fun groundHeightMilliAt(xMilli: Long, yMilli: Long): Long {
        val hm = map.heightMap ?: return 0L
        val tx = hm.borderSize + Math.floorDiv(xMilli, 10_000L).toInt()
        val ty = hm.borderSize + Math.floorDiv(yMilli, 10_000L).toInt()
        if (tx !in 0 until hm.width || ty !in 0 until hm.height) return 0L
        return hm.sampleAt(tx, ty) * 1000L
    }

    /** The player sides declared by the map, in SidesList order. */
    val sides: List<SideInfo> = map.sides.map { dict ->
        SideInfo(
            name = dict.firstOrNull { it.key == "playerName" }?.value as? String ?: "",
            faction = dict.firstOrNull { it.key == "playerFaction" }?.value as? String,
            isHuman = (dict.firstOrNull { it.key == "playerIsHuman" }?.value as? Int) == 1
        )
    }

    /**
     * Player start positions by player number, from the map's waypoint
     * objects whose waypointName contains "Start" (e.g. "Player_1_Start") —
     * the same convention the stage-2 renderer used. Values are world
     * milli-unit coordinates of the waypoint.
     */
    val playerStarts: Map<Int, Pair<Long, Long>> = run {
        val out = sortedMapOf<Int, Pair<Long, Long>>()
        for (o in map.waypoints) {
            val wname = o.property("waypointName") as? String ?: continue
            if (!wname.contains("Start")) continue
            val num = wname.filter { it.isDigit() }.toIntOrNull() ?: continue
            out[num] = (o.x * 1000).toLong() to (o.y * 1000).toLong()
        }
        out
    }

    /**
     * The map's placed structures as static-entity spawns: every placed
     * object whose INI template is a STRUCTURE with a Body MaxHealth.
     * Ownership is the map's raw "originalOwner" label; matching labels to
     * simulation players is the scenario's business, not the world's.
     */
    fun staticSpawns(db: TemplateDb): List<StaticSpawn> {
        val out = ArrayList<StaticSpawn>()
        for (o in map.objects) {
            if (o.isWaypoint) continue
            val t = db.objectTemplate(o.typeName) ?: continue
            if (!t.isStructure || t.maxHealthMilli == null) continue
            out += StaticSpawn(
                templateName = t.name,
                xMilli = (o.x * 1000).toLong(),
                yMilli = (o.y * 1000).toLong(),
                ownerLabel = o.property("originalOwner") as? String
            )
        }
        return out
    }
}
