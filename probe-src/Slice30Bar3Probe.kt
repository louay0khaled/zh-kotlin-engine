package probe

import zhe.big.BigArchive
import zhe.gui.GuiImageResolver
import zhe.gui.MappedImages
import java.io.File

/**
 * Slice 30 D3 probe #3: do the America scheme's named images and the
 * command/cameo ButtonImages resolve through the MappedImage chain
 * against the FULL app texture index (WindowZH + TexturesZH +
 * Textures + W3DZH)? Args: <extractDir> <WindowZH.big>
 * <TexturesZH.big> <Textures.big> <W3DZH.big>
 */
fun main(args: Array<String>) {
    val extractDir = File(args[0])
    val arcs = args.drop(1).map { BigArchive.parse(File(it).readBytes()) }
    val mapped = MappedImages()
    for (f in extractDir.listFiles()!!.filter { it.name.contains("MappedImages") && it.name.endsWith(".ini", true) }) {
        mapped.loadLayer(f.readText(Charsets.ISO_8859_1))
    }
    val textureIndex = LinkedHashMap<String, String>()
    for (arc in arcs) for (e in arc.entries) {
        textureIndex.putIfAbsent(e.name.replace('\\', '/').substringAfterLast('/').lowercase(), e.name)
    }
    val resolver = GuiImageResolver(mapped, textureIndex)
    val names = listOf(
        "SABarButtonGen2IN", "SABarButtonGen2ON", "SAOptions", "SAWorker", "SAChat", "SABeacon",
        "SAGeneral", "SALogo", "SCBigButton", "SAMinMaxU", "SAUAttackI",
        "SACDozer", "SARanger", "SAHummer", "SACLeopard", "SAAvnger", "SABattleDrone",
        "SACommandCenter", "SAPowerPlant", "SABarracks", "SAWarFactory", "SAAirfield",
        "SASupplyCenter", "SAStrategyCenter", "SAPatriot", "SASupplyDrop"
    )
    for (n in names) {
        val r = resolver.resolve(n)
        println("$n -> entry=${r?.textureEntry} coords=${r?.coords}")
    }
    println("================ BAR3 DONE ================")
}
