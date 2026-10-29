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
 * Slice 30 D3 probe: mirror ControlBarAssets.build's wiring on the
 * JVM (extract dir = INIZH content) and account for every America
 * bar layer: resolved texture vs color-only fallback (the white-slab
 * mechanism); cameo/radar rects; the ButtonImage mapped chain.
 * Args: <WindowZH.big> <extractDir> <TexturesZH.big> <Textures.big>
 *       <W3DEnglishZH.big>
 */
fun main(args: Array<String>) {
    val windowArc = BigArchive.parse(File(args[0]).readBytes())
    val extractDir = File(args[1])
    val texArcs = listOf(BigArchive.parse(File(args[2]).readBytes()), BigArchive.parse(File(args[3]).readBytes()))
    val engArc = BigArchive.parse(File(args[4]).readBytes())

    val barBytes = windowArc.extract("Window\\ControlBar.wnd") ?: error("no wnd")
    val barFile = WndParser.parseBytes(barBytes, "Window\\ControlBar.wnd")

    val mapped = MappedImages()
    var mappedCount = 0
    for (f in extractDir.listFiles()!!.filter { it.name.contains("MappedImages") && it.name.endsWith(".ini", true) }) {
        mapped.loadLayer(f.readText(Charsets.ISO_8859_1)); mappedCount++
    }
    println("mapped layers loaded: $mappedCount")

    val textureIndex = LinkedHashMap<String, String>()
    for (arc in texArcs) for (e in arc.entries) {
        val base = e.name.replace('\\', '/').substringAfterLast('/').lowercase()
        textureIndex.putIfAbsent(base, e.name)
    }
    val resolver = GuiImageResolver(mapped, textureIndex)

    val csfEntry = engArc.entries.firstOrNull { it.name.lowercase().endsWith("generals.csf") }
    val strings = csfEntry?.let { GuiStringTable.parseCsf(engArc.extract(it)) }
    println("csf entry: ${csfEntry?.name} parsed: ${strings != null}")

    val schemeFile = extractDir.listFiles()!!.firstOrNull { it.name.equals("Data_INI_ControlBarScheme.ini", true) }
    val schemes = ControlBarSchemes.fromDocuments(listOfNotNull(schemeFile?.let { IniParser.parse(it.readBytes()) }))
    println("schemes: ${schemes.size}")
    println("scheme names: ${schemes.all().map { it.name }}")
    val scheme = schemes.scheme("America8x6") ?: schemes.scheme("America") ?: schemes.scheme("Default")
    println("scheme in use: ${scheme?.name}")

    val model = ControlBarModel.build(barFile, "Window\\ControlBar.wnd", strings, resolver, scheme)
    var layerTex = 0; var layerColorOnly = 0; var layerMissing = 0; var layerInvisible = 0
    val missingTex = LinkedHashSet<String>()
    val colorOnlyControls = LinkedHashSet<String>()
    for (c in model.controls) {
        for (layer in c.layersEnabled) {
            val res = layer.resolution
            when {
                layer.hasTexture && res?.textureEntry != null -> layerTex++
                layer.hasTexture -> { layerMissing++; missingTex += (res?.imageName ?: "?") }
                layer.color.a > 0 -> { layerColorOnly++; colorOnlyControls += c.controlName }
                else -> layerInvisible++
            }
        }
    }
    println("controls=${model.controls.size} layers: textured=$layerTex colorOnly=$layerColorOnly missingTexture=$layerMissing invisible=$layerInvisible")
    println("missing textures: ${missingTex.take(20)}")
    println("color-only controls: ${colorOnlyControls.take(20)}")
    println("cameo rect: ${model.cameoWindow?.rect}")
    println("slot rects: 1=${model.slotRect(1)} 14=${model.slotRect(14)} queue=${model.queueSlots.size} first=${model.queueSlots.firstOrNull()?.rect}")
    for (img in listOf("SACDozer", "SARanger", "SAHummer", "SACLeopard", "SAAvnger")) {
        val r = resolver.resolve(img)
        println("mapped $img -> entry=${r?.textureEntry} coords=${r?.coords}")
    }
    // The scheme's own image fields (bar background etc.):
    if (scheme != null) {
        for (field in listOf("SideBarImage", "CommandBarImage", "QueueButtonImage", "PowerBarImage", "UpDownButtons")) {
            val v = scheme.imageField(field)
            val r = v?.let { resolver.resolve(it) }
            println("scheme $field = $v -> entry=${r?.textureEntry}")
        }
    }
    println("================ BAR PROBE DONE ================")
}
