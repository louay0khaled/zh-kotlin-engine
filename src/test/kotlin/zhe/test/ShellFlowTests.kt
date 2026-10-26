package zhe.test

import zhe.game.ShellFlow

/**
 * Slice 25: pin the shell-first startup contract (zhe.game.ShellFlow).
 * The boot path's phase list is the whole guarantee that launching
 * the app can never again hide a match build behind the menu: exact
 * contents, exact order, and no phase shared with — or even named
 * like — the lazy census or the on-demand match load.
 */
fun testShellFlow() {
    Check.eq(
        "shellflow.boot.order",
        listOf("RESOLVE_SOURCES", "MENU_ASSETS", "SHOW_MENU"),
        ShellFlow.bootPhases.map { it.name }
    )
    Check.eq("shellflow.boot.first", ShellFlow.BootPhase.RESOLVE_SOURCES, ShellFlow.bootPhases.first())
    Check.eq("shellflow.boot.last", ShellFlow.BootPhase.SHOW_MENU, ShellFlow.bootPhases.last())
    Check.eq("shellflow.boot.size", 3, ShellFlow.bootPhases.size)

    // No boot phase is a match phase, and none is even named like
    // match/census work — a future edit that smuggles a match build
    // (or the map census) into the boot list fails here by name.
    val matchNames = ShellFlow.matchPhases.map { it.name }
    Check.isTrue(
        "shellflow.boot.noMatchPhase",
        ShellFlow.bootPhases.none { it.name in matchNames }
    )
    Check.isTrue(
        "shellflow.boot.noMatchWork",
        ShellFlow.bootPhases.none {
            it.name.contains("MATCH") || it.name.contains("CENSUS") ||
                it.name.contains("MAP") || it.name.contains("SCENE")
        }
    )

    // The census is lazy-only: present in the lazy list, absent from
    // the boot list (the enum types already keep it out — this pins
    // the lazy list itself so the phase cannot quietly move).
    Check.eq(
        "shellflow.lazy.contents",
        listOf("MAP_CENSUS"),
        ShellFlow.lazyPhases.map { it.name }
    )
    Check.eq(
        "shellflow.match.order",
        listOf("MATCH_BUILD", "READY"),
        ShellFlow.matchPhases.map { it.name }
    )
}
