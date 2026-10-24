package probe

import zhe.big.BigArchive
import zhe.game.FactionKit
import zhe.game.Factions
import zhe.game.GameSession
import zhe.map.MapCensus
import zhe.map.ZhMap
import zhe.sim.PassabilityGrid
import zhe.sim.SimEvent
import zhe.sim.SimWorld
import zhe.sim.IniPatchLayer
import zhe.sim.TemplateDb
import java.io.File
import kotlin.system.exitProcess

/**
 * Stage-4 slice 18 proof on real data, through the PUBLIC GameSession
 * API (the same calls the Android game loop makes):
 *
 *  1. KITS — every retail faction kit validates against the real
 *     TemplateDb (CC exists and produces the builder, the build order
 *     sits in the builder's real DOZER_CONSTRUCT palette).
 *  2. CENSUS — MapCensus over MapsZH.big is regenerated into
 *     out/map-census.tsv; the skirmish count (strict Player_N_Start
 *     rule) is asserted to the measured value.
 *  3. MATCHES — two from-scratch skirmishes on two real maps neither
 *     gate used before, both pairs including China:
 *       - Tournament Desert (270 grid): America (scripted human) vs China (builder AI)
 *       - Killing Fields (320 grid): GLA (scripted human) vs China (builder AI)
 *     (Match 1 was first China vs America: it timed out at the
 *     cap — America's cheap-infantry flood, 123 units by 50k
 *     against China's static tank/Gattling defense, is a
 *     perpetual attrition war neither base loses. America as
 *     the scripted human, massing with the same v2.4 driver,
 *     breaks that symmetry instead of mirroring it.)
 *     The scripted human drives the SAME game the player will play:
 *     it raises its kit's build order through orderBuild (spots found
 *     by asking the session's own validateBuild), produces haulers
 *     and combat units at its completed structures, and assaults
 *     with massed forces. Assertions: the human completes its whole
 *     build order, both sides produce combat units, the match is
 *     decided before the tick cap, and the whole match is
 *     deterministic (digest x2 identical).
 *
 * Driver v2 (neutral-pin discipline — measured, not guessed):
 * attack-moving straight at the enemy anchor bled the first
 * driver version onto the map's neutral civilian structures, and
 * both probe matches timed out at the 60,000-tick cap with both
 * bases intact (match 1: 393/359 combat produced, 389 deaths;
 * match 2: 431/77, 197 deaths). The march traces proved the
 * mechanism in the kernel: a unit that acquires an immune neutral
 * in weapon range holds fire on it forever (Jarmen Kell: 61 shots
 * at IndustrialBuilding02, 0 damage every time, target never
 * dies), and a unit chasing an unreachable neutral re-plans to
 * it every tick without falling back to its order (Terrorist
 * frozen 95 units out for 1000+ ticks). Fixing that pin in the
 * kernel would change the three standing digests, so it is OUT
 * of slice-18 scope (recorded as the honest blocker in README);
 * the driver instead marches around it: idle units MoveTo a
 * staging point short of the enemy base — MoveTo ignores seen
 * enemies and cannot pin — and only a massed force attack-moves
 * the anchor; once no enemy structure stands, idle units hunt
 * the nearest surviving enemy unit (mop-up). Staging distance
 * is 800 units, not 250: the first v2 diag (China vs America,
 * Tournament Desert) showed a 250-short staging point sitting
 * inside the enemy base's defensive fire, so the staged mass
 * was attrited faster than it formed (China stuck at 8 combat
 * units from tick 10k to 20k while America grew 27 to 46) and
 * the mass threshold never fired. Driver v2.2 adds batching:
 * orderMove/orderAttackMove lay a 3-wide formation grid, so a
 * single order over a 200-unit idle set spans ~1600 units and
 * the staging radius never fills, and re-issuing MoveTo every
 * drive tick reshuffles formation points faster than units
 * settle — so only not-yet-staged units are moved, in batches
 * of 12, and assaults go out in batches of 24. Driver v2.3
 * stages on POSITION, not on Idle: the v2.2 diag showed 199
 * of 201 GLA units sitting in MoveTo around the march point
 * and never becoming Idle, because the kernel completes a
 * leg only within one tick's step (~0.67 units) of the exact
 * waypoint while separation displaces crowded units by many
 * units per tick — so crowded units never arrive, never go
 * Idle, and Idle-based staging never fires. Positions do
 * advance every tick regardless, so proximity staging works
 * where order-state staging cannot. Driver v2.4 targets
 * assaults at the NEAREST surviving enemy structure to the
 * march point, not the anchor: the v2.3 diag razed China to
 * a lone SupplyCenter by 20k, then stalled to 40k because
 * masses kept attack-moving the anchor while the SupplyCenter
 * stood elsewhere.
 *
 * Args: <extractDir> <MapsZH.big>
 */
private var failures = 0

/** Massed-assault threshold for the v2 driver (idle units staged at the march point). */
private const val ASSAULT_MASS = 20

/** Combat production queue cap for the v2 driver (lets a mass build without flooding). */
private const val COMBAT_QUEUE_CAP = 12

private fun assert(name: String, cond: Boolean, detail: String = "") {
    if (cond) {
        println("  PASS $name")
    } else {
        failures++
        println("  FAIL $name $detail")
    }
}

private fun baseName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')

/** The scripted-human driver: build order, economy, production, offense — via GameSession only. */
private class ScriptedHuman(private val s: GameSession, private val kit: FactionKit) {

    private fun isCombatProduct(name: String): Boolean {
        val t = s.db.objectTemplate(name) ?: return false
        return t.weapon != null && !t.isStructure && t.supplySpec == null && t.maxHealthMilli != null
    }

    private fun findSpot(template: String): Pair<Long, Long>? {
        // Ring scan around the human home, first spot the session's
        // own validator accepts (the UI ghost's source of truth).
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
        // Replace a lost builder at the command center (its UNIT_BUILD product).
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
        // Build step: raise the first missing order item (one at a time).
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
        // Economy + production over the structures that exist by now.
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
            while (pending < COMBAT_QUEUE_CAP && human.cash >= cheapest + 300 + reserve) {
                val pick = combatOpts.firstOrNull { it.buildCost <= human.cash } ?: break
                if (!s.enqueueProduction(f.id, pick.name)) break
                pending++
            }
        }
        // Offense v2: march, mass, assault, hunt (see the file doc).
        fun dist2(ax: Long, ay: Long, bx: Long, by: Long): Long {
            val dx = ax - bx
            val dy = ay - by
            return dx * dx + dy * dy
        }
        val enemyStructuresAlive = s.sim.entities.any {
            it.alive && it.ownerId == s.aiPlayer.id && it.isStatic
        }
        if (!enemyStructuresAlive) {
            // Mop-up: hunt the nearest surviving enemy unit instead
            // of milling at the anchor (the slice-17 lesson). All
            // combat units, whatever their order — arrival is not
            // required (see below).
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
        // March point: 800 world units short of the enemy anchor on
        // the home-to-anchor line (MoveTo cannot pin on neutrals).
        val hx = human.homeXMilli
        val hy = human.homeYMilli
        val ex = s.aiPlayer.homeXMilli
        val ey = s.aiPlayer.homeYMilli
        val dx = (ex - hx) / 1000.0
        val dy = (ey - hy) / 1000.0
        val len = kotlin.math.sqrt(dx * dx + dy * dy)
        val mx = if (len > 0) (ex - (ex - hx) * 800.0 / len).toLong() else ex
        val my = if (len > 0) (ey - (ey - hy) * 800.0 / len).toLong() else ey
        // Staging by PROXIMITY, not by order state (v2.3). The
        // v2.2 diag (GLA vs China, Killing Fields) showed why
        // Idle-based staging can never fire for a big army: at
        // 20k ticks 199 of 201 GLA combat units sat in MoveTo
        // around the march point (centroid on it, spread 1287)
        // and never became Idle. The kernel completes a MoveTo
        // leg only when the unit lands within one tick's step
        // (~0.67 units) of the exact waypoint, while the
        // separation pass displaces crowded units by many units
        // per tick — so crowded units essentially never arrive,
        // never go Idle, and never stage. (That arrival rule is
        // kernel behavior; changing it would move the three
        // standing digests, so it is out of slice-18 scope and
        // recorded in README as the blocker.) Positions, however,
        // DO advance: moveToward walks every tick regardless of
        // arrival. So the driver stages on position: combat units
        // physically within 300 of the march point, whatever
        // their order (except units already assaulting), form
        // the mass; the rest keep MoveTo-marching in batches of
        // 12 (one order over a 200-unit set spans ~1600 units
        // through the 3-wide formation grid, so batching keeps
        // formations compact and re-issues never reshuffle
        // staged units).
        val combat = s.sim.combatUnitsOf(human.id)
        val staged = combat.filter {
            it.order !is zhe.sim.Order.AttackMoveTo &&
                dist2(it.xMilli, it.yMilli, mx, my) <= 300_000L * 300_000L
        }
        if (staged.size >= ASSAULT_MASS) {
            // Assault the NEAREST surviving enemy structure to the
            // march point (v2.4) — NOT the enemy anchor: the v2.3
            // diag (GLA vs China, Killing Fields) razed China's
            // base to a lone SupplyCenter by 20k, then stalled to
            // 40k because every mass attack-moved the anchor
            // (1329,469) while the SupplyCenter stood elsewhere
            // and its trucks kept hauling. Nearest-structure
            // targeting razes one structure at a time, wherever
            // the builder AI put it.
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

private class MatchResult(
    val digest: String,
    val ticks: Int,
    val winnerName: String?,
    val humanCompleted: Set<String>,
    val aiCompleted: Set<String>,
    val humanCombat: Int,
    val aiCombat: Int
)

private fun runMatch(db: TemplateDb, arc: BigArchive, mapName: String, humanKit: FactionKit, aiKit: FactionKit): MatchResult {
    val entry = arc.entries.first { baseName(it.name).equals(mapName, ignoreCase = true) }
    val world = SimWorld(ZhMap.parse(arc.extract(entry)))
    val grid = PassabilityGrid.fromMap(world, db)
    val s = GameSession(
        db = db, world = world, passability = grid,
        humanKit = humanKit, aiKit = aiKit, powerEnabled = true,
        // Slice 20: the session default (60,000) was calibrated to
        // slice-18 match lengths under the defective pathfinding
        // (waves stalled on failed plans; matches ended at 43,025 /
        // 20,323). With the part-0 kernel fixes both sides play
        // full-length wars — match 1 measured still live at 60,000
        // and decided at 74,597 — so the probe budget follows the
        // measured lengths. The assertions are unchanged: every
        // match must still be DECIDED by elimination before the cap.
        maxTicks = 150_000
    )
    val driver = ScriptedHuman(s, humanKit)
    var ticks = 0
    while (!s.isOver && ticks < s.maxTicks) {
        s.step()
        ticks++
        if (ticks % 15 == 0) driver.drive()
    }
    val completed = HashMap<Int, MutableSet<String>>()
    for (ev in s.sim.events.filterIsInstance<SimEvent.ConstructionCompleted>()) {
        completed.getOrPut(ev.playerId) { HashSet() } += ev.templateName
    }
    fun combatOf(playerId: Int): Int = s.sim.events
        .filterIsInstance<SimEvent.FactoryProduceStart>()
        .count {
            it.playerId == playerId &&
                db.objectTemplate(it.templateName)?.let { t ->
                    t.weapon != null && !t.isStructure && t.supplySpec == null
                } == true
        }
    val winner = when (s.outcome()) {
        GameSession.Outcome.HUMAN_WON -> humanKit.label
        GameSession.Outcome.AI_WON -> aiKit.label
        else -> null
    }
    println(
        "  match $mapName ${humanKit.label} (scripted) vs ${aiKit.label} (AI):" +
            " ticks=$ticks outcome=${s.outcome()} winner=$winner" +
            " humanCompleted=${completed[s.human.id] ?: emptySet<String>()}" +
            " aiCompleted=${completed[s.aiPlayer.id] ?: emptySet<String>()}" +
            " combat H=${combatOf(s.human.id)} A=${combatOf(s.aiPlayer.id)}" +
            " deaths=${s.sim.totalDeaths}"
    )
    return MatchResult(
        digest = s.digest(),
        ticks = ticks,
        winnerName = winner,
        humanCompleted = completed[s.human.id] ?: emptySet(),
        aiCompleted = completed[s.aiPlayer.id] ?: emptySet(),
        humanCombat = combatOf(s.human.id),
        aiCombat = combatOf(s.aiPlayer.id)
    )
}

fun main(args: Array<String>) {
    // Slice 21: optional Community Patch layer (3rd arg = patch .big).
    val patchLayer = args.getOrNull(2)?.let { p ->
        IniPatchLayer.fromArchive(BigArchive.parse(File(p).readBytes())).also {
            println("== COMMUNITY PATCH LAYER: active — ${it.totalIniEntries} INI entries, ${it.consumedIniEntries} consumed by the sim roles ==")
        }
    }
    val db = TemplateDb.load(File(args[0]), patchLayer)
    val arc = BigArchive.parse(File(args[1]).readBytes())

    println("== SKIRMISH PROBE (slice 18): kits ==")
    for (kit in Factions.ALL) {
        val problems = kit.validate(db)
        assert("kit ${kit.id} validates against the real DB", problems.isEmpty(), problems.joinToString("; "))
        println("  ${kit.id}: CC=${kit.commandCenterTemplate} builder=${kit.builderTemplate}" +
            " palette=${db.constructions.structuresOf(kit.builderTemplate)}" +
            " order=${kit.buildOrder}")
    }

    println("== SKIRMISH PROBE: census regeneration ==")
    val census = MapCensus.census(arc)
    val skirmish = census.infos.filter { it.isSkirmish }
    println("  maps parsed: ${census.infos.size}, failures: ${census.failures}")
    println("  skirmish maps (strict Player_N_Start, >= 2): ${skirmish.size}")
    println("  2-start maps: " + skirmish.filter { it.startCount == 2 }.map { it.displayName }.sorted().joinToString(", "))
    val tsvFile = File("out/map-census.tsv")
    tsvFile.writeText(MapCensus.toTsv(census.infos))
    assert("census: no parse failures", census.failures.isEmpty(), census.failures.joinToString(", "))
    assert("census: skirmish count matches the measured value", skirmish.size == 62, "got ${skirmish.size}")
    assert(
        "census: TSV round trip is exact",
        MapCensus.fromTsv(MapCensus.toTsv(census.infos)) == census.infos
    )

    println("== SKIRMISH PROBE: match 1 — Tournament Desert, America (scripted) vs China (AI) ==")
    val t0 = System.nanoTime()
    val m1a = runMatch(db, arc, "Tournament Desert.map", Factions.AMERICA, Factions.CHINA)
    println("  run 1: ${"%.1f".format((System.nanoTime() - t0) / 1e9)}s")
    val t1 = System.nanoTime()
    val m1b = runMatch(db, arc, "Tournament Desert.map", Factions.AMERICA, Factions.CHINA)
    println("  run 2: ${"%.1f".format((System.nanoTime() - t1) / 1e9)}s")
    assert("match 1: decided before the cap", m1a.winnerName != null, "outcome ticks=${m1a.ticks}")
    assert(
        "match 1: scripted America completed its whole build order",
        m1a.humanCompleted.containsAll(Factions.AMERICA.buildOrder),
        "completed=${m1a.humanCompleted}"
    )
    assert("match 1: America produced combat units", m1a.humanCombat > 0, "n=${m1a.humanCombat}")
    assert("match 1: China produced combat units", m1a.aiCombat > 0, "n=${m1a.aiCombat}")
    assert("match 1: deterministic (digest x2)", m1a.digest == m1b.digest && m1a.ticks == m1b.ticks)
    println("  match 1 digest: ${m1a.digest}")

    println("== SKIRMISH PROBE: match 2 — Killing Fields, GLA (scripted) vs China (AI) ==")
    val t2 = System.nanoTime()
    val m2a = runMatch(db, arc, "Killing Fields.map", Factions.GLA, Factions.CHINA)
    println("  run 1: ${"%.1f".format((System.nanoTime() - t2) / 1e9)}s")
    val t3 = System.nanoTime()
    val m2b = runMatch(db, arc, "Killing Fields.map", Factions.GLA, Factions.CHINA)
    println("  run 2: ${"%.1f".format((System.nanoTime() - t3) / 1e9)}s")
    assert("match 2: decided before the cap", m2a.winnerName != null, "outcome ticks=${m2a.ticks}")
    assert(
        "match 2: scripted GLA completed its whole build order",
        m2a.humanCompleted.containsAll(Factions.GLA.buildOrder),
        "completed=${m2a.humanCompleted}"
    )
    assert("match 2: GLA produced combat units", m2a.humanCombat > 0, "n=${m2a.humanCombat}")
    assert("match 2: China produced combat units", m2a.aiCombat > 0, "n=${m2a.aiCombat}")
    assert("match 2: deterministic (digest x2)", m2a.digest == m2b.digest && m2a.ticks == m2b.ticks)
    println("  match 2 digest: ${m2a.digest}")

    // Match 3 (slice 20): the pairing that DREW under the slice-18
    // v2.4 driver workarounds — China scripted vs America AI on
    // Tournament Desert (the mirror of match 1). It is the part-0
    // acceptance test: with the kernel fixes in, the plain driver
    // must decide it by elimination; if it ever draws again, the
    // assertion below fails loudly rather than softening.
    println("== SKIRMISH PROBE: match 3 — Tournament Desert, China (scripted) vs America (AI) ==")
    val t4 = System.nanoTime()
    val m3a = runMatch(db, arc, "Tournament Desert.map", Factions.CHINA, Factions.AMERICA)
    println("  run 1: ${"%.1f".format((System.nanoTime() - t4) / 1e9)}s")
    val t5 = System.nanoTime()
    val m3b = runMatch(db, arc, "Tournament Desert.map", Factions.CHINA, Factions.AMERICA)
    println("  run 2: ${"%.1f".format((System.nanoTime() - t5) / 1e9)}s")
    assert("match 3: decided before the cap (the slice-18 draw, retested)", m3a.winnerName != null, "outcome ticks=${m3a.ticks}")
    assert(
        "match 3: scripted China completed its whole build order",
        m3a.humanCompleted.containsAll(Factions.CHINA.buildOrder),
        "completed=${m3a.humanCompleted}"
    )
    assert("match 3: China produced combat units", m3a.humanCombat > 0, "n=${m3a.humanCombat}")
    assert("match 3: America produced combat units", m3a.aiCombat > 0, "n=${m3a.aiCombat}")
    assert("match 3: deterministic (digest x2)", m3a.digest == m3b.digest && m3a.ticks == m3b.ticks)
    println("  match 3 digest: ${m3a.digest}")

    if (failures > 0) {
        println("SKIRMISH PROBE: $failures ASSERTION(S) FAILED")
        exitProcess(1)
    }
    println("SKIRMISH PROBE: ALL ASSERTIONS PASSED")
}
