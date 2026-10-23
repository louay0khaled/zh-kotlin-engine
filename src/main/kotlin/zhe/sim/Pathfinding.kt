package zhe.sim

import java.util.PriorityQueue
import kotlin.math.abs

/**
 * Stage-3 slice-2 ground passability + A* pathfinding over the map's tile
 * grid (one cell = one heightmap tile = 10 world units, the [SimWorld]
 * convention; tile (tx, ty) is row-major, index ty * width + tx).
 *
 * Coordinate frames: the grid lives in FULL tile space (including the
 * unplayable border frame), while every other sim coordinate is in the
 * map's object space (origin at the playable area's corner — proven on
 * real files: only with the border offset do the four Tundra player
 * starts land on symmetric open plateau corners; see World.kt). The
 * converters [cellOf] / [centerOf] translate between the two.
 *
 * The passability model is LAYERED: every blocked cell records the
 * reason(s) as a bitmask, so future rules (water, deep water) can be
 * added as new layers without touching the existing ones. All layers are
 * derived from decoded real data only:
 *
 *  - [REASON_FRAME]: the HeightMapData border frame — outside the
 *    playable extent by definition.
 *  - [REASON_CLIFF_STATE]: the BlendTileData painted passability bits
 *    (`cellCliffState`). This is THE painted signal: on Tournament
 *    Tundra it paints the whole border frame (94,498 cells) plus 1,639
 *    interior cells whose height gradient has median 22 samples/cell —
 *    the cliff faces AND the editor-marked impassable ground. (The stage-2
 *    renderer established the same bits as the cliff/passability paint.)
 *  - [REASON_CLIFF_INDEX]: cells naming a cliff record
 *    (`cliffIndices != 0`). Tundra uses none, but across the 116 retail
 *    maps 20 maps use them for 43,292 cells — the two cliff signals are
 *    complementary per map, so both block.
 *  - [REASON_SLOPE]: height gradient (max |delta| over the 8 neighbours,
 *    in height samples per cell) at or above [DEFAULT_SLOPE_THRESHOLD].
 *    The painted bits are the authority (they deliberately leave the
 *    maps' ramps unpainted); the slope layer is only a safety net for
 *    extreme unpainted faces. Derivation on Tundra: non-cliff-cell
 *    gradients have p99 = 13 and p99.9 = 27 samples/cell, while interior
 *    painted-cliff cells have median 22 — a threshold of 30 sits above
 *    the entire ordinary-terrain distribution and blocks only ~30
 *    unpainted cells on Tundra (measured exactly by the sim probe).
 *  - [REASON_STRUCTURE]: cells whose centre lies inside a placed
 *    structure's footprint (the template's GeometryMajorRadius around
 *    the placed position, from [SimWorld.staticSpawns]).
 *
 * Water: NO rule. The decoded map data carries no water level (neither
 * per-cell nor a global in the sections decoded so far), so water is not
 * modelled rather than invented; the layer bit [REASON_DYNAMIC] is used
 * only for transient entity-occupancy copies during replans.
 */
class PassabilityGrid(
    val width: Int,
    val height: Int,
    /** Tile offset of the object-space origin (the map's HeightMapData borderSize; 0 for synthetic grids). */
    val borderTiles: Int = 0,
    val reasons: IntArray = IntArray(width * height)
) {
    val cellCount: Int get() = width * height
    val blockedCount: Int get() = reasons.count { it != 0 }
    val passableCount: Int get() = cellCount - blockedCount

    fun inBounds(tx: Int, ty: Int): Boolean = tx in 0 until width && ty in 0 until height

    fun isPassable(tx: Int, ty: Int): Boolean =
        inBounds(tx, ty) && reasons[ty * width + tx] == 0

    /** Reason bitmask of a cell; out-of-bounds reads as [REASON_FRAME] (outside the map is unplayable). */
    fun reasonAt(tx: Int, ty: Int): Int =
        if (inBounds(tx, ty)) reasons[ty * width + tx] else REASON_FRAME

    fun countReason(reason: Int): Int = reasons.count { it and reason != 0 }

    /** Tile cell containing an object-space world position (milli-units). */
    fun cellOf(xMilli: Long, yMilli: Long): Pair<Int, Int> =
        (borderTiles + Math.floorDiv(xMilli, CELL_MILLI).toInt()) to
            (borderTiles + Math.floorDiv(yMilli, CELL_MILLI).toInt())

    /** Object-space world position (milli-units) of a tile cell's centre. */
    fun centerOf(tx: Int, ty: Int): Pair<Long, Long> =
        ((tx - borderTiles) * CELL_MILLI + CELL_MILLI / 2) to
            ((ty - borderTiles) * CELL_MILLI + CELL_MILLI / 2)

    fun isPassableAt(xMilli: Long, yMilli: Long): Boolean {
        val (tx, ty) = cellOf(xMilli, yMilli)
        return isPassable(tx, ty)
    }

    /** A copy with [cells] (row-major indices) additionally blocked with [reason]. */
    fun withCellsBlocked(cells: Collection<Int>, reason: Int): PassabilityGrid {
        val copy = reasons.copyOf()
        for (c in cells) if (c in copy.indices) copy[c] = copy[c] or reason
        return PassabilityGrid(width, height, borderTiles, copy)
    }

    companion object {
        const val REASON_CLIFF_STATE = 1
        const val REASON_CLIFF_INDEX = 2
        const val REASON_SLOPE = 4
        const val REASON_STRUCTURE = 8
        const val REASON_FRAME = 16
        const val REASON_DYNAMIC = 32

        /** One tile cell in milli-units (10 world units). */
        const val CELL_MILLI = 10_000L

        /** Height-gradient threshold (samples per cell) of the slope layer; derivation in the class doc. */
        const val DEFAULT_SLOPE_THRESHOLD = 30

        /** Synthetic grid for tests: [blocked] maps (tx, ty) to a reason bitmask. */
        fun of(width: Int, height: Int, blocked: Map<Pair<Int, Int>, Int>, borderTiles: Int = 0): PassabilityGrid {
            val g = PassabilityGrid(width, height, borderTiles)
            for ((cell, reason) in blocked) {
                if (g.inBounds(cell.first, cell.second)) {
                    g.reasons[cell.second * width + cell.first] = reason
                }
            }
            return g
        }

        /**
         * Derive the grid for a real map from its decoded data (layers in
         * the class doc). [slopeThreshold] is a parameter so callers can
         * re-derive with a different net; the default is the data-derived
         * value.
         */
        fun fromMap(world: SimWorld, db: TemplateDb, slopeThreshold: Int = DEFAULT_SLOPE_THRESHOLD): PassabilityGrid {
            val hm = world.map.heightMap
                ?: return PassabilityGrid(0, 0, world.borderTiles)
            val w = hm.width
            val h = hm.height
            val border = hm.borderSize
            val grid = PassabilityGrid(w, h, border)
            val bt = world.map.blendTile
            for (y in 0 until h) {
                for (x in 0 until w) {
                    var r = 0
                    if (x < border || y < border || x >= w - border || y >= h - border) {
                        r = r or REASON_FRAME
                    }
                    if (bt != null) {
                        if (bt.cliffStateAt(x, y)) r = r or REASON_CLIFF_STATE
                        if (bt.cliffIndexAt(y * w + x) != 0) r = r or REASON_CLIFF_INDEX
                    }
                    val c = hm.sampleAt(x, y)
                    var grad = 0
                    for (dy in -1..1) for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = x + dx
                        val ny = y + dy
                        if (nx !in 0 until w || ny !in 0 until h) continue
                        val d = abs(hm.sampleAt(nx, ny) - c)
                        if (d > grad) grad = d
                    }
                    if (grad >= slopeThreshold) r = r or REASON_SLOPE
                    if (r != 0) grid.reasons[y * w + x] = r
                }
            }
            // Structure footprints: every cell whose centre lies within
            // the placed structure's GeometryMajorRadius.
            for (s in world.staticSpawns(db)) {
                val t = db.objectTemplate(s.templateName) ?: continue
                val radius = t.geometryMajorRadiusMilli ?: Entity.DEFAULT_RADIUS_MILLI
                val (scx, scy) = grid.cellOf(s.xMilli, s.yMilli)
                val cellRadius = (radius / CELL_MILLI).toInt() + 1
                val r2 = radius * radius
                for (ty in maxOf(0, scy - cellRadius)..minOf(h - 1, scy + cellRadius)) {
                    for (tx in maxOf(0, scx - cellRadius)..minOf(w - 1, scx + cellRadius)) {
                        val (cx, cy) = grid.centerOf(tx, ty)
                        val dx = cx - s.xMilli
                        val dy = cy - s.yMilli
                        if (dx * dx + dy * dy <= r2) {
                            grid.reasons[ty * w + tx] =
                                grid.reasons[ty * w + tx] or REASON_STRUCTURE
                        }
                    }
                }
            }
            return grid
        }
    }
}

/**
 * Deterministic 8-directional A* over a [PassabilityGrid].
 *
 * Costs are integers (cardinal 10, diagonal 14). A diagonal step is legal
 * only when BOTH orthogonal neighbours are passable (no corner-cutting).
 * The open set is a priority queue under the total order (f, h, cell
 * index), neighbours are expanded in a fixed order, and a cell is only
 * relaxed on a strictly lower g — so identical inputs always yield the
 * identical path. The single exemption: the start cell itself may be
 * blocked (a unit can stand in a blocked cell after a spawn or a shove);
 * it is treated as a legal origin, including for its first diagonal step.
 */
object Pathfinder {

    /** Step costs: cardinal, diagonal. */
    const val COST_CARDINAL = 10
    const val COST_DIAGONAL = 14

    // Fixed expansion order: N, NE, E, SE, S, SW, W, NW.
    private val DIRS = arrayOf(
        intArrayOf(0, -1), intArrayOf(1, -1), intArrayOf(1, 0), intArrayOf(1, 1),
        intArrayOf(0, 1), intArrayOf(-1, 1), intArrayOf(-1, 0), intArrayOf(-1, -1)
    )

    private fun heuristic(x: Int, y: Int, gx: Int, gy: Int): Int {
        val dx = abs(x - gx)
        val dy = abs(y - gy)
        return COST_CARDINAL * (dx + dy) - (2 * COST_CARDINAL - COST_DIAGONAL) * minOf(dx, dy)
    }

    /** Is the step (x, y) -> (nx, ny) legal for a unit that may stand on a blocked [startIdx] origin? */
    private fun canStep(grid: PassabilityGrid, x: Int, y: Int, nx: Int, ny: Int, startIdx: Int): Boolean {
        if (!grid.isPassable(nx, ny)) return false
        val dx = nx - x
        val dy = ny - y
        if (dx != 0 && dy != 0) {
            // No corner-cutting — exempt only when leaving a blocked start cell.
            val leavingBlockedOrigin = (y * grid.width + x) == startIdx && !grid.isPassable(x, y)
            if (!leavingBlockedOrigin) {
                if (!grid.isPassable(x + dx, y)) return false
                if (!grid.isPassable(x, y + dy)) return false
            }
        }
        return true
    }

    /**
     * A* from (sx, sy) to (gx, gy); the returned list includes both
     * endpoints. Null when the goal is out of bounds, blocked, or
     * unreachable. The start cell is a legal origin even when blocked.
     */
    fun findPath(grid: PassabilityGrid, sx: Int, sy: Int, gx: Int, gy: Int): List<Pair<Int, Int>>? {
        if (!grid.inBounds(sx, sy) || !grid.inBounds(gx, gy)) return null
        if (!grid.isPassable(gx, gy)) return null
        if (sx == gx && sy == gy) return listOf(sx to sy)
        val w = grid.width
        val n = grid.cellCount
        val startIdx = sy * w + sx
        val goalIdx = gy * w + gx
        val gScore = IntArray(n) { Int.MAX_VALUE }
        val fScore = IntArray(n) { Int.MAX_VALUE }
        val hScore = IntArray(n)
        val cameFrom = IntArray(n) { -1 }
        val closed = BooleanArray(n)
        val open = PriorityQueue<Int>(
            64,
            Comparator { a, b ->
                if (fScore[a] != fScore[b]) fScore[a].compareTo(fScore[b])
                else if (hScore[a] != hScore[b]) hScore[a].compareTo(hScore[b])
                else a.compareTo(b)
            }
        )
        gScore[startIdx] = 0
        hScore[startIdx] = heuristic(sx, sy, gx, gy)
        fScore[startIdx] = hScore[startIdx]
        open.add(startIdx)
        while (open.isNotEmpty()) {
            val cur = open.poll()
            if (closed[cur]) continue
            closed[cur] = true
            if (cur == goalIdx) {
                val path = ArrayList<Pair<Int, Int>>()
                var c = cur
                while (c != -1) {
                    path += (c % w) to (c / w)
                    c = cameFrom[c]
                }
                path.reverse()
                return path
            }
            val cx = cur % w
            val cy = cur / w
            for (dir in DIRS) {
                val nx = cx + dir[0]
                val ny = cy + dir[1]
                if (!grid.inBounds(nx, ny)) continue
                val nIdx = ny * w + nx
                if (closed[nIdx]) continue
                if (!canStep(grid, cx, cy, nx, ny, startIdx)) continue
                val stepCost = if (dir[0] != 0 && dir[1] != 0) COST_DIAGONAL else COST_CARDINAL
                val tentative = gScore[cur] + stepCost
                if (tentative < gScore[nIdx]) {
                    gScore[nIdx] = tentative
                    cameFrom[nIdx] = cur
                    hScore[nIdx] = heuristic(nx, ny, gx, gy)
                    fScore[nIdx] = tentative + hScore[nIdx]
                    open.add(nIdx)
                }
            }
        }
        return null
    }

    /** Total step cost of a cell path (10/14 per step). */
    fun pathCost(path: List<Pair<Int, Int>>): Int {
        var cost = 0
        for (i in 1 until path.size) {
            val dx = abs(path[i].first - path[i - 1].first)
            val dy = abs(path[i].second - path[i - 1].second)
            cost += if (dx != 0 && dy != 0) COST_DIAGONAL else COST_CARDINAL
        }
        return cost
    }

    /**
     * Line of sight between two cell centres, for path smoothing. The
     * segment is sampled at quarter-cell steps in exact integer
     * milli-units; every entered cell must be passable, and every diagonal
     * cell transition additionally requires both shared orthogonal cells
     * passable — the same no-corner-cutting rule as A*, so a smoothed
     * segment never crosses a blocked cell. The origin cell itself is
     * exempt (a unit may stand in a blocked cell; see [findPath]).
     */
    fun hasLineOfSight(grid: PassabilityGrid, ax: Int, ay: Int, bx: Int, by: Int): Boolean {
        if (ax == bx && ay == by) return true
        val x0 = ax * PassabilityGrid.CELL_MILLI + PassabilityGrid.CELL_MILLI / 2
        val y0 = ay * PassabilityGrid.CELL_MILLI + PassabilityGrid.CELL_MILLI / 2
        val x1 = bx * PassabilityGrid.CELL_MILLI + PassabilityGrid.CELL_MILLI / 2
        val y1 = by * PassabilityGrid.CELL_MILLI + PassabilityGrid.CELL_MILLI / 2
        val dist = isqrt((x1 - x0) * (x1 - x0) + (y1 - y0) * (y1 - y0))
        val steps = maxOf(1L, (dist + LOS_STEP_MILLI - 1) / LOS_STEP_MILLI).toInt()
        var prevX = ax
        var prevY = ay
        for (i in 1..steps) {
            val x = x0 + (x1 - x0) * i / steps
            val y = y0 + (y1 - y0) * i / steps
            val cx = (x / PassabilityGrid.CELL_MILLI).toInt()
            val cy = (y / PassabilityGrid.CELL_MILLI).toInt()
            if (cx == prevX && cy == prevY) continue
            if (!grid.isPassable(cx, cy)) return false
            if (cx != prevX && cy != prevY) {
                if (!grid.isPassable(prevX, cy)) return false
                if (!grid.isPassable(cx, prevY)) return false
            }
            prevX = cx
            prevY = cy
        }
        return true
    }

    /** LOS sampling step: a quarter of a cell, in milli-units. */
    private const val LOS_STEP_MILLI = 2_500L

    /**
     * Greedy farthest-visible smoothing of an A* cell path. Deterministic
     * (fixed scan from the far end) and legality-preserving: kept segments
     * satisfy [hasLineOfSight], so the smoothed path crosses only passable
     * cells. Returns a subsequence of the input, endpoints included.
     */
    fun smooth(grid: PassabilityGrid, path: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        if (path.size <= 2) return path
        val out = ArrayList<Pair<Int, Int>>()
        var i = 0
        out += path[0]
        while (i < path.size - 1) {
            var j = path.size - 1
            while (j > i + 1 && !hasLineOfSight(grid, path[i].first, path[i].second, path[j].first, path[j].second)) {
                j--
            }
            out += path[j]
            i = j
        }
        return out
    }
}
