package zhe.game

/**
 * Slice 25: the Android shell's startup contract, as data — the
 * old-port pattern the owner demanded after the slice-23 build made
 * him wait ~300 s for a menu that was ready in its first seconds.
 *
 * The app has exactly three kinds of startup work, and they are
 * different TYPES so the boot path cannot even name the others:
 *
 *  - [BootPhase]: ALL the boot path may run, in order — resolve the
 *    folder sources, build the original menu's assets, show the menu.
 *    No template database, no map parse, no terrain bake, no session:
 *    a match is never built at boot, not even the quick one.
 *  - [LazyPhase]: work that starts only once the menu is visible AND
 *    the user first asks for the surface that needs it (the map
 *    census, on first opening the skirmish screen). Never on the
 *    boot path, never a gate for a match the user did request.
 *  - [MatchPhase]: the on-demand match load, entered only from an
 *    explicit Play / START with a chosen setup.
 *
 * MainActivity executes the boot by iterating [bootPhases] through an
 * exhaustive `when`, so reordering this list reorders the boot and
 * adding a match phase to it does not compile. The unit tests pin
 * the lists' contents and separation.
 */
object ShellFlow {

    /** The only phases the boot path may run, in boot order. */
    enum class BootPhase { RESOLVE_SOURCES, MENU_ASSETS, SHOW_MENU }

    /** Work that starts only after the menu is up, on first use. */
    enum class LazyPhase { MAP_CENSUS }

    /** The on-demand match load, in order, entered only on Play / START. */
    enum class MatchPhase { MATCH_BUILD, READY }

    val bootPhases: List<BootPhase> = listOf(
        BootPhase.RESOLVE_SOURCES,
        BootPhase.MENU_ASSETS,
        BootPhase.SHOW_MENU
    )

    val lazyPhases: List<LazyPhase> = listOf(LazyPhase.MAP_CENSUS)

    val matchPhases: List<MatchPhase> = listOf(
        MatchPhase.MATCH_BUILD,
        MatchPhase.READY
    )
}
