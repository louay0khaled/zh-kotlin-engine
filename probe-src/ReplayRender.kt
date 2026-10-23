package probe

import zhe.big.BigArchive
import zhe.map.ZhMap
import zhe.sim.Entity
import zhe.sim.PassabilityGrid
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.Simulation
import zhe.sim.SkirmishAi
import zhe.sim.TICKS_PER_SECOND
import zhe.sim.TemplateDb
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.BufferedOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.ceil
import kotlin.system.exitProcess

/**
 * Stage-3 slice-4 replay renderer: re-runs the SimProbe AI-vs-AI match
 * (America vs GLA on Tournament Tundra) with read-only per-tick hooks
 * and encodes a watchable top-down video of the battle.
 *
 * Reproduction gate: the match setup below is a verbatim copy of
 * SimProbe.runMatchScenario (same templates, starts, cash, rally math,
 * AI controllers, and loop order: step -> act -> winner check). A dry
 * run must reproduce the probe's outcome EXACTLY (digest
 * [EXPECTED_DIGEST], elimination at tick [EXPECTED_TICKS], winner
 * America) before any frame is encoded; the rendering run re-asserts
 * the same values and deletes its output on mismatch.
 *
 * Projectiles: the kernel's projectile list is not exposed outside the
 * Simulation, so shots are drawn as tracer streaks from
 * [SimEvent.Fire] events (shooter/target positions at snapshot time)
 * plus an impact flash per [SimEvent.Damage].
 *
 * Coordinates: entities live in object space (playable-area origin);
 * the background is the stage-2 textured render in full-grid tile
 * space, so a position maps as tile = border + milli/10_000 with the
 * image y axis flipped (tile row 0 at the bottom), matching how
 * MapTexturedRender placed terrain cells. Live entities therefore
 * align with the terrain itself. (The stage-2 render's own baked
 * object markers were placed without the border offset and sit shifted
 * by it; they are part of the background image and are left as-is.)
 */
private const val EXPECTED_DIGEST = "4c1560ffcfdb39ccc691299fec26ea413a841e050a8aaa4e78ab0c233a071303"
private const val EXPECTED_TICKS = 6715
private const val EXPECTED_WINNER = "America"

private const val FRAME = 1024
private const val FPS = 24
private const val END_CARD_FRAMES = 60 // ~2.5 s at 24 fps
private const val DEATH_RING_FRAMES = 6
private const val FX_RING_FRAMES = 6
private const val PRODUCE_RING_FRAMES = 3

private val AMERICA_BLUE = Color(70, 145, 255)
private val GLA_TAN = Color(212, 175, 55)
private val NEUTRAL_GRAY = Color(165, 165, 165)
private val OUTLINE = Color(15, 15, 15)
private val GOLD = Color(255, 215, 64)

private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

/** Verbatim copy of SimProbe's helper (used by the match setup's rally math). */
private fun isqrt(v: Long): Long {
    var r = kotlin.math.sqrt(v.toDouble()).toLong()
    while ((r + 1) * (r + 1) <= v) r++
    while (r * r > v) r--
    return r
}

private class MatchOutcome(
    val digest: String,
    val ticksRun: Int,
    val winnerName: String?,
    val americaCombatProduced: Int,
    val glaCombatProduced: Int,
    val americaDeliveries: Int,
    val glaDeliveries: Int,
    val deaths: Int
)

/**
 * The slice-4 match, copied from SimProbe.runMatchScenario. [onSetup]
 * fires once after setup (before the first step) and [onTick] after
 * each ai.act(); both are read-only observers and never mutate the sim.
 */
private fun runMatch(
    db: TemplateDb, world: SimWorld, grid: PassabilityGrid,
    onSetup: ((sim: Simulation) -> Unit)? = null,
    onTick: ((sim: Simulation, ticks: Int) -> Unit)? = null
): MatchOutcome {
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
        val dx = ex - fac.xMilli
        val dy = ey - fac.yMilli
        val len = isqrt(dx * dx + dy * dy).coerceAtLeast(1)
        val standoff = (fac.template.geometryMajorRadiusMilli ?: 10_000L) + 80_000
        sim.setFactoryRallyPoint(fac, fac.xMilli + dx * standoff / len, fac.yMilli + dy * standoff / len)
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

    onSetup?.invoke(sim)

    val maxTicks = 60_000
    var ticks = 0
    var winnerId: Int? = null
    while (ticks < maxTicks) {
        sim.step()
        ticks++
        ai.act()
        onTick?.invoke(sim, ticks)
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

    return MatchOutcome(
        digest = sim.digest(),
        ticksRun = ticks,
        winnerName = winnerId?.let { sim.players[it]?.name },
        americaCombatProduced = combatProduced(americaFactories),
        glaCombatProduced = combatProduced(glaFactories),
        americaDeliveries = deliveries(america.id),
        glaDeliveries = deliveries(gla.id),
        deaths = sim.totalDeaths.toInt()
    )
}

/** Sim clock for a tick: mm:ss, rounded to the nearest second (tick 6715 -> 03:44). */
private fun clockOf(tick: Int): String {
    val secs = (tick.toLong() * 1000 / TICKS_PER_SECOND + 500) / 1000
    return "%02d:%02d".format(secs / 60, secs % 60)
}

private enum class RingKind { DEATH, DELIVERY, PRODUCE }

private class Ring(val xMilli: Long, val yMilli: Long, val color: Color, val kind: RingKind, val bornTick: Int)

/** Everything one frame draws, captured at a snapshot moment. */
private class FrameState(
    val tick: Int,
    val entities: List<Entity>,
    val cashByPlayer: Map<Int, Int>,
    val unitsByPlayer: Map<Int, Int>,
    val structsByPlayer: Map<Int, Int>,
    val neutralStructs: Int
)

fun main(args: Array<String>) {
    val extractDir = File(args[0])
    val bigPath = args[1]
    val outMp4 = File("out/replay-ai-match.mp4")
    val qaDir = File("out/replay")
    qaDir.mkdirs()

    println("== REPLAY RENDER: loading real data ==")
    val db = TemplateDb.load(extractDir)
    val arc = BigArchive.parse(File(bigPath).readBytes())
    val entry = arc.entries.firstOrNull { baseName(it.name).equals("Tournament Tundra.map", ignoreCase = true) }
    check(entry != null) { "Tournament Tundra.map not in archive" }
    val map = ZhMap.parse(arc.extract(entry))
    val world = SimWorld(map)
    val grid = PassabilityGrid.fromMap(world, db)
    println("  world=${world.widthTiles}x${world.heightTiles} border=${world.borderTiles}")

    // ---------- phase 1: reproduction gate (no rendering) ----------
    println("== REPLAY RENDER: phase 1 — reproduction check ==")
    val dry = runMatch(db, world, grid)
    println(
        "  dry run: ticks=${dry.ticksRun} winner=${dry.winnerName}" +
            " produced A=${dry.americaCombatProduced} G=${dry.glaCombatProduced}" +
            " deliveries A=${dry.americaDeliveries} G=${dry.glaDeliveries} deaths=${dry.deaths}"
    )
    println("  dry run digest: ${dry.digest}")
    if (dry.digest != EXPECTED_DIGEST || dry.ticksRun != EXPECTED_TICKS || dry.winnerName != EXPECTED_WINNER) {
        println(
            "REPLAY RENDER: REPRODUCTION FAILED — expected digest $EXPECTED_DIGEST," +
                " ticks $EXPECTED_TICKS, winner $EXPECTED_WINNER. NOT encoding."
        )
        exitProcess(1)
    }
    println("  REPRODUCTION OK: digest + elimination tick + winner match the probe.")

    // Stride: land the snapshot count in ~1,700-2,200 frames.
    val stride = maxOf(1, ceil(dry.ticksRun / 1800.0).toInt())
    println("  stride K=$stride for ${dry.ticksRun} ticks")

    // ---------- background ----------
    val bgRaw = ImageIO.read(File("out/Tournament Tundra-textured.png"))
    check(bgRaw != null) { "background out/Tournament Tundra-textured.png missing" }
    val bg = BufferedImage(FRAME, FRAME, BufferedImage.TYPE_INT_RGB)
    run {
        val g = bg.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(bgRaw, 0, 0, FRAME, FRAME, null)
        g.dispose()
    }
    val pxPerTile = FRAME.toDouble() / world.widthTiles
    fun screenX(xMilli: Long): Double = (world.borderTiles + xMilli / 10_000.0) * pxPerTile
    fun screenY(yMilli: Long): Double =
        (world.heightTiles - (world.borderTiles + yMilli / 10_000.0)) * pxPerTile
    val pxPerMilli = FRAME.toDouble() / (world.widthTiles * 10_000.0)

    fun ownerColor(ownerId: Int, sim: Simulation): Color = when {
        ownerId < 0 -> NEUTRAL_GRAY
        sim.players[ownerId]?.name == "America" -> AMERICA_BLUE
        sim.players[ownerId]?.name == "GLA" -> GLA_TAN
        else -> Color(200, 120, 220)
    }

    // ---------- phase 2: render run, frames streamed into ffmpeg ----------
    println("== REPLAY RENDER: phase 2 — rendering + encoding ==")
    val ffmpegLog = File(qaDir, "ffmpeg.log")
    val proc = ProcessBuilder(
        "ffmpeg", "-y",
        "-f", "image2pipe", "-vcodec", "png", "-framerate", FPS.toString(), "-i", "pipe:",
        "-an", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-crf", "26",
        "-movflags", "+faststart", outMp4.absolutePath
    ).redirectError(ffmpegLog).redirectOutput(File(qaDir, "ffmpeg-out.log")).start()
    val pipe = BufferedOutputStream(proc.outputStream, 1 shl 20)

    val frame = BufferedImage(FRAME, FRAME, BufferedImage.TYPE_INT_RGB)
    val hudFont = Font("SansSerif", Font.BOLD, 15)
    val clockFont = Font("SansSerif", Font.BOLD, 21)
    val cardSubFont = Font("SansSerif", Font.BOLD, 18)

    var framesWritten = 0
    var eventCursor = 0
    val rings = ArrayList<Ring>()
    var pendingTracers = ArrayList<Pair<Int, Int>>() // shooterId -> targetId, current interval
    var pendingFlashes = ArrayList<Int>() // targetIds damaged in the current interval
    val prevPos = HashMap<Int, Pair<Long, Long>>()
    val lastDir = HashMap<Int, Pair<Double, Double>>()
    var lastSnapTick = -1
    var simRef: Simulation? = null
    var savedStart = false
    var savedMid = false
    val midTick = dry.ticksRun / 2

    fun healthBar(g: Graphics2D, cx: Double, topY: Double, w: Double, frac: Double) {
        val h = 3.0
        g.color = Color(0, 0, 0, 190)
        g.fillRect((cx - w / 2).toInt(), (topY - h).toInt(), w.toInt(), h.toInt())
        g.color = when {
            frac > 0.5 -> Color(90, 220, 90)
            frac > 0.25 -> Color(240, 200, 60)
            else -> Color(240, 70, 60)
        }
        g.fillRect((cx - w / 2).toInt(), (topY - h).toInt(), (w * frac).toInt(), h.toInt())
    }

    fun tickMark(g: Graphics2D, cx: Double, cy: Double, dir: Pair<Double, Double>, len: Double) {
        g.color = OUTLINE
        g.stroke = BasicStroke(2f)
        g.drawLine(cx.toInt(), cy.toInt(), (cx + dir.first * len).toInt(), (cy + dir.second * len).toInt())
        g.stroke = BasicStroke(1f)
    }

    fun snapshotState(sim: Simulation, tick: Int): FrameState {
        val units = HashMap<Int, Int>()
        val structs = HashMap<Int, Int>()
        var neutral = 0
        for (e in sim.entities) {
            if (!e.alive) continue
            when {
                e.ownerId < 0 -> if (e.isStatic) neutral++
                e.isStatic -> structs[e.ownerId] = (structs[e.ownerId] ?: 0) + 1
                else -> units[e.ownerId] = (units[e.ownerId] ?: 0) + 1
            }
        }
        return FrameState(
            tick, sim.entities.toList(),
            sim.players.mapValues { it.value.cash }, units, structs, neutral
        )
    }

    fun drawFrame(sim: Simulation, st: FrameState) {
        val g = frame.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.drawImage(bg, 0, 0, null)

        // --- event rings (deaths / deliveries / production) ---
        for (r in rings) {
            val ageFrames = (st.tick - r.bornTick) / stride
            val ttl = when (r.kind) {
                RingKind.DEATH -> DEATH_RING_FRAMES
                RingKind.DELIVERY -> FX_RING_FRAMES
                RingKind.PRODUCE -> PRODUCE_RING_FRAMES
            }
            if (ageFrames < 0 || ageFrames >= ttl) continue
            val frac = ageFrames.toDouble() / ttl
            val cx = screenX(r.xMilli); val cy = screenY(r.yMilli)
            val rad = 5 + frac * 16
            val alpha = (200 * (1 - frac)).toInt().coerceIn(0, 255)
            g.color = Color(r.color.red, r.color.green, r.color.blue, alpha)
            g.stroke = BasicStroke(2.5f)
            g.drawOval((cx - rad).toInt(), (cy - rad).toInt(), (rad * 2).toInt(), (rad * 2).toInt())
        }
        g.stroke = BasicStroke(1f)

        // --- tracers + impact flashes from the interval's events ---
        val byId = st.entities.associateBy { it.id }
        for ((shooterId, targetId) in pendingTracers) {
            val s = byId[shooterId] ?: continue
            val t = byId[targetId] ?: continue
            val sx = screenX(s.xMilli); val sy = screenY(s.yMilli)
            val tx = screenX(t.xMilli); val ty = screenY(t.yMilli)
            val oc = ownerColor(s.ownerId, sim)
            g.stroke = BasicStroke(3f)
            g.color = Color(oc.red, oc.green, oc.blue, 130)
            g.drawLine(sx.toInt(), sy.toInt(), tx.toInt(), ty.toInt())
            g.stroke = BasicStroke(1.2f)
            g.color = Color(255, 255, 255, 220)
            g.drawLine(sx.toInt(), sy.toInt(), tx.toInt(), ty.toInt())
        }
        g.stroke = BasicStroke(1f)
        for (targetId in pendingFlashes) {
            val t = byId[targetId] ?: continue
            val cx = screenX(t.xMilli); val cy = screenY(t.yMilli)
            g.color = Color(255, 240, 180, 230)
            g.fillOval((cx - 3).toInt(), (cy - 3).toInt(), 7, 7)
        }

        // --- entities: structures first, then mobiles (id order) ---
        val ordered = st.entities.filter { it.alive }
            .sortedWith(compareBy({ if (it.isStatic) 0 else 1 }, { it.id }))
        for (e in ordered) {
            val cx = screenX(e.xMilli); val cy = screenY(e.yMilli)
            val col = ownerColor(e.ownerId, sim)
            val maxHp = e.template.maxHealthMilli ?: 0L
            val frac = if (maxHp > 0) (e.healthMilli.toDouble() / maxHp).coerceIn(0.0, 1.0) else 1.0
            val prev = prevPos[e.id]
            if (prev != null) {
                val dx = (e.xMilli - prev.first).toDouble()
                val dy = (e.yMilli - prev.second).toDouble()
                if (dx * dx + dy * dy > 25_000_000.0) { // moved > 5 world units; screen y is flipped
                    val len = kotlin.math.sqrt(dx * dx + dy * dy)
                    lastDir[e.id] = (dx / len) to (-dy / len)
                }
            }
            val dir = lastDir[e.id] ?: (0.0 to -1.0)
            when {
                e.isStatic -> {
                    val half = ((e.template.geometryMajorRadiusMilli ?: 10_000L) * pxPerMilli).coerceIn(6.0, 15.0)
                    g.color = OUTLINE
                    g.fillRect((cx - half - 1.5).toInt(), (cy - half - 1.5).toInt(), (2 * half + 3).toInt(), (2 * half + 3).toInt())
                    g.color = col
                    g.fillRect((cx - half).toInt(), (cy - half).toInt(), (2 * half).toInt(), (2 * half).toInt())
                    if (frac < 1.0) healthBar(g, cx, cy - half - 2, 2 * half, frac)
                }
                e.template.supplySpec != null -> { // hauler: rectangle
                    val w = 12.0; val h = 8.0
                    g.color = OUTLINE
                    g.fillRect((cx - w / 2 - 1).toInt(), (cy - h / 2 - 1).toInt(), (w + 2).toInt(), (h + 2).toInt())
                    g.color = col
                    g.fillRect((cx - w / 2).toInt(), (cy - h / 2).toInt(), w.toInt(), h.toInt())
                    tickMark(g, cx, cy, dir, 9.0)
                    if (frac < 1.0) healthBar(g, cx, cy - h / 2 - 2, w, frac)
                }
                "INFANTRY" in e.template.kindOf -> { // infantry: small dot
                    g.color = OUTLINE
                    g.fillOval((cx - 4).toInt(), (cy - 4).toInt(), 8, 8)
                    g.color = col
                    g.fillOval((cx - 3).toInt(), (cy - 3).toInt(), 6, 6)
                    if (frac < 1.0) healthBar(g, cx, cy - 7, 10.0, frac)
                }
                else -> { // vehicle: circle + direction tick
                    val r = (e.radiusMilli * pxPerMilli).coerceIn(4.0, 6.5)
                    g.color = OUTLINE
                    g.fillOval((cx - r - 1.2).toInt(), (cy - r - 1.2).toInt(), (2 * r + 2.4).toInt(), (2 * r + 2.4).toInt())
                    g.color = col
                    g.fillOval((cx - r).toInt(), (cy - r).toInt(), (2 * r).toInt(), (2 * r).toInt())
                    tickMark(g, cx, cy, dir, r + 4)
                    if (frac < 1.0) healthBar(g, cx, cy - r - 2, 2 * r + 2, frac)
                }
            }
        }
        for (e in st.entities) if (e.alive) prevPos[e.id] = e.xMilli to e.yMilli

        // --- HUD (ASCII only) ---
        g.color = Color(0, 0, 0, 175)
        g.fillRect(0, 0, FRAME, 38)
        val america = sim.players.values.firstOrNull { it.name == "America" }
        val gla = sim.players.values.firstOrNull { it.name == "GLA" }
        g.font = hudFont
        if (america != null) {
            g.color = AMERICA_BLUE; g.fillRect(10, 12, 12, 12)
            g.color = Color.WHITE
            g.drawString(
                "AMERICA  units:${st.unitsByPlayer[america.id] ?: 0}  struct:${st.structsByPlayer[america.id] ?: 0}  cash:${st.cashByPlayer[america.id] ?: 0}",
                28, 25
            )
        }
        if (gla != null) {
            val s = "GLA  units:${st.unitsByPlayer[gla.id] ?: 0}  struct:${st.structsByPlayer[gla.id] ?: 0}  cash:${st.cashByPlayer[gla.id] ?: 0}"
            val wpx = g.fontMetrics.stringWidth(s)
            g.color = Color.WHITE
            g.drawString(s, FRAME - 28 - wpx, 25)
            g.color = GLA_TAN; g.fillRect(FRAME - 22, 12, 12, 12)
        }
        g.font = clockFont
        g.color = Color.WHITE
        val clock = clockOf(st.tick)
        g.drawString(clock, FRAME / 2 - g.fontMetrics.stringWidth(clock) / 2, 27)
        g.font = hudFont
        g.color = Color(0, 0, 0, 150)
        g.fillRect(8, FRAME - 30, 196, 22)
        g.color = NEUTRAL_GRAY; g.fillRect(14, FRAME - 25, 10, 10)
        g.color = Color.WHITE
        g.drawString("NEUTRAL struct:${st.neutralStructs}", 30, FRAME - 14)

        g.dispose()
    }

    fun writeFrame() {
        ImageIO.write(frame, "png", pipe)
        pipe.flush()
        framesWritten++
    }

    fun emitSnapshot(sim: Simulation, tick: Int, saveQa: Boolean) {
        val st = snapshotState(sim, tick)
        drawFrame(sim, st)
        writeFrame()
        lastSnapTick = tick
        if (saveQa) {
            if (!savedStart) { ImageIO.write(frame, "png", File(qaDir, "qa-start.png")); savedStart = true }
            if (!savedMid && tick >= midTick) { ImageIO.write(frame, "png", File(qaDir, "qa-mid.png")); savedMid = true }
        }
        pendingTracers = ArrayList()
        pendingFlashes = ArrayList()
    }

    val outcome = runMatch(
        db, world, grid,
        onSetup = { sim ->
            simRef = sim
            eventCursor = sim.events.size // skip setup Spawn events
            emitSnapshot(sim, 0, saveQa = true)
        },
        onTick = { sim, ticks ->
            simRef = sim
            while (eventCursor < sim.events.size) {
                when (val ev = sim.events[eventCursor++]) {
                    is SimEvent.Fire -> pendingTracers += ev.shooterId to ev.targetId
                    is SimEvent.Damage -> pendingFlashes += ev.targetId
                    is SimEvent.Death -> {
                        val e = sim.entity(ev.entityId)
                        if (e != null) rings += Ring(e.xMilli, e.yMilli, ownerColor(ev.ownerId, sim), RingKind.DEATH, ev.tick)
                    }
                    is SimEvent.SupplyDelivered -> {
                        val e = sim.entity(ev.truckId)
                        if (e != null) rings += Ring(e.xMilli, e.yMilli, GOLD, RingKind.DELIVERY, ev.tick)
                    }
                    is SimEvent.FactoryProduceStart -> {
                        val e = sim.entity(ev.factoryId)
                        if (e != null) rings += Ring(e.xMilli, e.yMilli, Color.WHITE, RingKind.PRODUCE, ev.tick)
                    }
                    else -> {}
                }
            }
            if (ticks % stride == 0) emitSnapshot(sim, ticks, saveQa = true)
        }
    )

    // Final battle frame (elimination state) when the loop ended off-stride.
    if (lastSnapTick != outcome.ticksRun) {
        emitSnapshot(simRef!!, outcome.ticksRun, saveQa = false)
    }
    ImageIO.write(frame, "png", File(qaDir, "qa-end.png"))

    // Re-assert the render run before keeping its video.
    if (outcome.digest != EXPECTED_DIGEST || outcome.ticksRun != EXPECTED_TICKS || outcome.winnerName != EXPECTED_WINNER) {
        pipe.close()
        proc.waitFor()
        outMp4.delete()
        println("REPLAY RENDER: RENDER RUN DIVERGED (digest ${outcome.digest}, ticks ${outcome.ticksRun}) — output deleted.")
        exitProcess(1)
    }
    println("  render run reproduced the match digest; finishing encode.")

    // ---------- end card ----------
    run {
        val g = frame.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.color = Color(0, 0, 0, 150)
        g.fillRect(0, 0, FRAME, FRAME)
        val loserName = if (outcome.winnerName == "America") "GLA" else "America"
        val line = "${outcome.winnerName!!.uppercase()} WINS — ${loserName.uppercase()} ELIMINATED  ${clockOf(outcome.ticksRun)}"
        var size = 34
        g.font = Font("SansSerif", Font.BOLD, size)
        while (g.fontMetrics.stringWidth(line) > FRAME - 80 && size > 16) {
            size -= 2
            g.font = Font("SansSerif", Font.BOLD, size)
        }
        g.color = Color.WHITE
        g.drawString(line, FRAME / 2 - g.fontMetrics.stringWidth(line) / 2, FRAME / 2 - 6)
        val sub = "PRODUCED ${outcome.americaCombatProduced} : ${outcome.glaCombatProduced}" +
            "    DELIVERIES ${outcome.americaDeliveries} : ${outcome.glaDeliveries}" +
            "    DEATHS ${outcome.deaths}"
        g.font = cardSubFont
        g.color = Color(210, 210, 210)
        g.drawString(sub, FRAME / 2 - g.fontMetrics.stringWidth(sub) / 2, FRAME / 2 + 30)
        g.dispose()
        repeat(END_CARD_FRAMES) { writeFrame() }
    }

    pipe.close()
    val rc = proc.waitFor()
    println("  ffmpeg exit=$rc (log: ${ffmpegLog.path})")
    if (rc != 0 || !outMp4.exists()) {
        println("REPLAY RENDER: ENCODING FAILED — see ${ffmpegLog.path}")
        exitProcess(1)
    }
    println("REPLAY RENDER: wrote ${outMp4.path} (${outMp4.length()} B) in $framesWritten frames")
    println("REPLAY RENDER: digest=${outcome.digest} ticks=${outcome.ticksRun} stride=$stride")
    println("REPLAY RENDER: ALL OK")
}
