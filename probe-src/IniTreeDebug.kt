package probe

import zhe.ini.IniBlock
import zhe.ini.IniParser
import java.io.File

/**
 * Debug helper: parse one INI file and print the block tree of one named
 * top-level block (plus the file-scope globals), to arbitrate tree disputes
 * against the raw text.
 *   args: <iniFile> <blockName>
 */
object IniTreeDebug {
    @JvmStatic
    fun main(args: Array<String>) {
        val text = File(args[0]).readText(Charsets.ISO_8859_1)
        val doc = IniParser.parse(text)
        println("top-level blocks: ${doc.blocks.size}, globals: ${doc.globals.keys}")
        val target = doc.blocks.firstOrNull { it.name == args[1] }
        if (target == null) {
            println("block ${args[1]} NOT FOUND at top level")
            return
        }
        printBlock(target, 0)
    }

    private fun printBlock(b: IniBlock, depth: Int) {
        val pad = "  ".repeat(depth)
        println("$pad$b (line ${b.headerLine}) fields=${b.fields.keys}")
        for (c in b.children) printBlock(c, depth + 1)
    }
}
