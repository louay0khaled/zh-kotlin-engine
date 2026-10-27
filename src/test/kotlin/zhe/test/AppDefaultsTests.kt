package zhe.test

import zhe.big.BigArchive
import zhe.game.Factions
import zhe.game.GameSession
import zhe.map.ZhMap
import zhe.sim.PassabilityGrid
import zhe.sim.SimWorld
import zhe.sim.Simulation
import zhe.sim.TICKS_PER_SECOND
import zhe.sim.TemplateDb
import java.io.File

/**
 * Slice 26 (owner's orders): the app-facing defaults the Android
 * wiring uses, pinned from the JVM side:
 *  - app matches run at 60 ticks/sec — the original game's 30 lock
 *    is a retail restriction the kernel never had (slice 10 proved
 *    determinism at both rates); [GameSession.APP_DEFAULT_TICKS_PER_SECOND]
 *    is the constant EngineLoader passes;
 *  - the SHARED defaults did NOT move: Simulation's and
 *    GameSession's constructor defaults stay at the retail
 *    [TICKS_PER_SECOND], because every scripted probe and standing
 *    digest baseline is built on them;
 *  - a from-scratch skirmish session at the app rate (60) on real
 *    retail data is deterministic: two identical constructions run
 *    to identical digests.
 * The real-data part is guarded like the other real-data tests.
 */
fun testAppDefaults() {
    Check.eq("app.tps.constantIs60", 60, GameSession.APP_DEFAULT_TICKS_PER_SECOND)
    Check.eq("app.tps.simulationDefaultStays30", TICKS_PER_SECOND, Simulation().ticksPerSecond)

    val home = System.getenv("HOME") ?: System.getProperty("user.home")
    val mapsFile = File(home, "workspace/user/files/MapsZH_2_7444.big")
    val extractDir = File("out/extract")
    if (!mapsFile.exists() || !extractDir.exists()) return

    val db = TemplateDb.load(extractDir)
    val mapsArc = BigArchive.parse(mapsFile.readBytes())
    val entry = mapsArc.entries.first {
        it.name.substringAfterLast('\\').substringAfterLast('/')
            .equals("Tournament Tundra.map", ignoreCase = true)
    }

    fun session(ticksPerSecond: Int?): GameSession {
        val world = SimWorld(ZhMap.parse(mapsArc.extract(entry)))
        val grid = PassabilityGrid.fromMap(world, db)
        return if (ticksPerSecond == null) {
            GameSession(
                db = db, world = world, passability = grid,
                humanKit = Factions.AMERICA, aiKit = Factions.GLA, powerEnabled = true
            )
        } else {
            GameSession(
                db = db, world = world, passability = grid,
                humanKit = Factions.AMERICA, aiKit = Factions.GLA, powerEnabled = true,
                ticksPerSecond = ticksPerSecond
            )
        }
    }

    // The constructor default the probes rely on is untouched.
    Check.eq("app.tps.sessionDefaultStays30", TICKS_PER_SECOND, session(null).ticksPerSecond)

    // Two identical 60-rate from-scratch skirmishes, 600 ticks each
    // (10 s of game time at the app rate): identical digests.
    val a = session(GameSession.APP_DEFAULT_TICKS_PER_SECOND)
    Check.eq("app.tps.sessionRunsAt60", 60, a.ticksPerSecond)
    a.run(600)
    val b = session(GameSession.APP_DEFAULT_TICKS_PER_SECOND)
    b.run(600)
    Check.eq("app.tps.skirmish60Deterministic", a.digest(), b.digest())
    Check.isTrue("app.tps.skirmish60Advanced", a.tick == 600)
}
