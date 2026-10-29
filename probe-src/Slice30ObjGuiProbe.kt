package probe

import zhe.ini.IniParser
import java.io.File

/**
 * Slice 30 D3 probe #4: mirror ControlBarAssets' Object-GUI scan on
 * the extract dir — how many templates get a DisplayName key and/or
 * a ButtonImage, and what the headline cases resolve to.
 * Args: <extractDir>
 */
fun main(args: Array<String>) {
    val dir = File(args[0])
    val gui = HashMap<String, Pair<String?, String?>>()
    for (f in dir.listFiles()!!.filter { it.name.startsWith("Data_INI_Object") && it.name.endsWith(".ini", true) }) {
        val doc = IniParser.parse(f.readBytes())
        for (b in doc.blocks("Object")) {
            val name = b.name ?: continue
            val dn = b.field("displayname")?.trim()?.takeIf { it.isNotEmpty() }
            val bi = b.field("buttonimage")?.trim()?.takeIf { it.isNotEmpty() }
            if (dn == null && bi == null) continue
            val prev = gui[name.lowercase()]
            gui[name.lowercase()] = (dn ?: prev?.first) to (bi ?: prev?.second)
        }
    }
    println("templates with GUI facts: ${gui.size} (displayName=${gui.values.count { it.first != null }}, buttonImage=${gui.values.count { it.second != null }})")
    for (n in listOf("americavehicledozer", "americainfantryranger", "americavehiclehumvee",
        "americavehicletankleopard", "americavehicleavenger", "americastructurecommandcenter",
        "americastructurepowerplant", "americastructurebarracks", "americastructurewarfacts")) {
        println("$n -> ${gui[n]}")
    }
    println("================ OBJGUI DONE ================")
}
