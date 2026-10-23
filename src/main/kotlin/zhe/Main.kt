package zhe

import zhe.probe.runProbe
import zhe.test.runAllTests

/**
 * Stage-1 harness entry point.
 *   (no args) or "test"  -> synthetic-fixture test suite
 *   "probe"              -> run the parsers over real game files on this machine
 */
fun main(args: Array<String>) {
    when (args.getOrNull(0)) {
        "probe" -> runProbe()
        else -> runAllTests()
    }
}
