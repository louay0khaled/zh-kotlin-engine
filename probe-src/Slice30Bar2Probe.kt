package probe

import zhe.big.BigArchive
import zhe.gui.ControlBarModel
import zhe.gui.ControlBarSchemes
import zhe.gui.GuiImageResolver
import zhe.gui.GuiStringTable
import zhe.gui.MappedImages
import zhe.gui.WndParser
import zhe.ini.IniParser
import java.io.File

/**
 * Slice 30 D3 probe #2: per-control layer detail for the America
 * bar — which controls carry texture art, what the big frame
 * windows' layers look like, and where the command buttons get
 * their faces. Args as Slice30BarProbe.
 */
fun main(args: Array<String>) {
    val windowArc = BigArchive.parse(File(args[0]).readBytes())
    val extractDir = File(args[1])
    val texArcs = listOf(BigArchive.parse(File(args[2]).readBytes()), BigArchive.parse(File(args[3]).readBytes()))
    val engArc = BigArchive.parse(File(args[4]).readBytes())
    val barFile = WndParser.parseBytes(windowArc.extract("Window\\ControlBar.wnd")!!, "Window\\ControlBar.wnd")
    val mapped = MappedImages()
    for (f in extractDir.listFiles()!!.filter { it.name.contains("MappedImages") && it.name.endsWith(".ini", true) }) {
        mapped.loadLayer(f.readText(Charsets.ISO_8859_1))
    }
    val textureIndex = LinkedHashMap<String, String>()
    for (arc in texArcs) for (e in arc.entries) {
        textureIndex.putIfAbsent(e.name.replace('\\', '/').substringAfterLast('/').lowercase(), e.name)
    }
    val resolver = GuiImageResolver(mapped, textureIndex)
    val csfEntry = engArc.entries.firstOrNull { it.name.lowercase().endsWith("generals.csf") }
    val strings = csfEntry?.let { GuiStringTable.parseCsf(engArc.extract(it)) }
    val schemeFile = extractDir.listFiles()!!.firstOrNull { it.name.equals("Data_INI_ControlBarScheme.ini", true) }
    val schemes = ControlBarSchemes.fromDocuments(listOfNotNull(schemeFile?.let { IniParser.parse(it.readBytes()) }))
    val model = ControlBarModel.build(barFile, "Window\\ControlBar.wnd", strings, resolver, schemes.scheme("America8x6"))
    for (c in model.controls) {
        val layers = c.layersEnabled
        if (layers.isEmpty()) continue
        val desc = layers.joinToString(" | ") { l ->
            val r = l.resolution
            when {
                l.hasTexture && r?.textureEntry != null -> "TEX(${r.imageName}->${r.textureEntry})"
                l.hasTexture -> "TEXMISS(${r?.imageName})"
                l.color.a > 0 -> "COL(${l.color.r},${l.color.g},${l.color.b},${l.color.a})"
                else -> "INV"
            }
        }
        println("${c.controlName} [${c.type}] rect=${c.rect} :: $desc")
    }
    println("================ BAR2 DONE ================")
}
