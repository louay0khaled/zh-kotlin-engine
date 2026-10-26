package probe

import zhe.big.BigSource
import zhe.big.StreamedBigArchive
import zhe.gui.GuiImageResolver
import zhe.gui.GuiMenuModel
import zhe.gui.GuiStringTable
import zhe.gui.MappedImages
import zhe.gui.WndParser
import java.io.File

/**
 * Stage-4 slice 23 census: builds the render-ready menu models for
 * the two screens the app renders (MainMenu + SkirmishGameOptionsMenu)
 * from the REAL layered archives and reports what the app will face:
 * control counts, hidden controls, per-screen image-resolution rate
 * through the game's own chain (MappedImage INIs layered base -> ZH,
 * textures across WindowZH/TexturesZH/Textures/W3DZH), and string
 * table coverage for the screens' TEXT keys (generals.csf from
 * W3DEnglishZH.big).
 *
 * Args: <WindowZH.big> <Ini.big> <INIZH.big> <TexturesZH.big>
 *       <Textures.big> <W3DZH.big> <W3DEnglishZH.big> <outFile>
 */
fun main(args: Array<String>) {
    val windowBig = File(args[0])
    val iniBig = File(args[1])
    val iniZh = File(args[2])
    val texZh = File(args[3])
    val texBase = File(args[4])
    val w3dZh = File(args[5])
    val englishZh = File(args[6])
    val outFile = File(args[7])

    val out = StringBuilder()
    fun line(s: String = "") {
        out.append(s).append('\n')
        println(s)
    }

    // ---- MappedImage layers (base under ZH, as the game layers them) -----
    val mapped = MappedImages()
    fun loadMapped(f: File, layer: String) {
        StreamedBigArchive(f).use { big ->
            for (e in big.entries) {
                if (!e.name.lowercase().replace('/', '\\').contains("data\\ini\\mappedimages\\")) continue
                mapped.loadLayer(String(big.extract(e), Charsets.ISO_8859_1))
            }
        }
        line("MappedImages after $layer: ${mapped.size} definitions")
    }
    loadMapped(iniBig, "Ini.big (base)")
    loadMapped(iniZh, "INIZH (ZH override)")

    // ---- texture index across the layered texture archives ---------------
    val textureIndex = LinkedHashMap<String, String>()
    fun indexTextures(f: File) {
        if (!f.exists()) {
            line("texture archive MISSING: ${f.path}")
            return
        }
        StreamedBigArchive(f).use { big ->
            for (e in big.entries) {
                val base = e.name.replace('\\', '/').substringAfterLast('/').lowercase()
                textureIndex.putIfAbsent(base, e.name)
            }
            line("texture index ${f.name}: ${big.entries.size} entries (cumulative files=${textureIndex.size})")
        }
    }
    indexTextures(windowBig)
    indexTextures(texZh)
    indexTextures(texBase)
    indexTextures(w3dZh)
    val resolver = GuiImageResolver(mapped, textureIndex)

    // ---- string table ------------------------------------------------------
    var strings: GuiStringTable? = null
    StreamedBigArchive(englishZh).use { big ->
        val entry = big.entries.firstOrNull { it.name.lowercase().endsWith("generals.csf") }
        if (entry == null) {
            line("generals.csf NOT FOUND in ${englishZh.name}")
        } else {
            strings = GuiStringTable.parseCsf(big.extract(entry))
            line("generals.csf: ${strings!!.size} labels (declared ${strings!!.declaredLabels}, language ${strings!!.languageId})")
        }
    }

    // ---- the two screens ----------------------------------------------------
    val screens = listOf(
        "Window\\Menus\\MainMenu.wnd",
        "Window\\Menus\\SkirmishGameOptionsMenu.wnd"
    )
    StreamedBigArchive(windowBig).use { big ->
        for (screen in screens) {
            val bytes = big.extract(screen)
                ?: throw IllegalStateException("$screen missing from ${windowBig.name}")
            val file = WndParser.parseBytes(bytes, screen)
            val model = GuiMenuModel.build(file, screen, strings, resolver)
            line()
            line("== $screen ==")
            line("controls=${model.controls.size} design=${model.designWidth}x${model.designHeight}")
            line("hidden=${model.controls.count { it.hidden }} " +
                "interactive=${model.controls.count { it.isInteractiveType && !it.noInput }}")
            line("images resolved=${model.imagesResolved}/${model.imagesTotal}")
            val unresolved = LinkedHashSet<String>()
            for (c in model.controls) {
                for (l in c.layersEnabled + c.layersDisabled + c.layersHilite) {
                    val r = l.resolution
                    if (r != null && !r.resolved) unresolved += "${r.imageName}:${r.status}"
                }
            }
            line("unresolved refs: ${if (unresolved.isEmpty()) "none" else unresolved.joinToString(", ")}")
            var tableHits = 0
            var keyedTexts = 0
            for (c in model.controls) {
                val k = c.textKey ?: continue
                keyedTexts++
                if (strings?.resolve(k) != null) tableHits++
            }
            line("texts: $keyedTexts keyed, $tableHits from generals.csf, ${keyedTexts - tableHits} via key-tail/literal rule")
            for (c in model.controls) {
                if (c.type.name == "PUSHBUTTON" || c.type.name == "STATICTEXT") {
                    line("  ${c.controlName} [${c.type}] rect=${c.rect} hidden=${c.hidden} text='${c.text}'")
                }
            }
        }
    }

    outFile.parentFile?.mkdirs()
    outFile.writeText(out.toString())
    println("gui menu census written to ${outFile.path}")
}
