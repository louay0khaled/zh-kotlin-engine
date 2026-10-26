package com.louay.zhkotlin

import zhe.big.BigSource
import zhe.gui.GuiImageResolver
import zhe.gui.GuiMenuModel
import zhe.gui.GuiStringTable
import zhe.gui.MappedImages
import zhe.gui.WndParser

/**
 * Slice 23: everything the original-UI screens need, built once from
 * the game's own archives through the layered [ArchiveSource]:
 *
 *  - the two .wnd trees (WindowZH.big) parsed by the engine's
 *    zhe.gui parser into render-ready [GuiMenuModel]s,
 *  - the MappedImage layer (Ini.big base under INIZH) + the texture
 *    index across WindowZH/TexturesZH/Textures/W3DZH, resolved
 *    through the game's own chain (zhe.gui.GuiImageResolver),
 *  - the string table (Data\English\generals.csf, found in
 *    W3DEnglishZH.big in the retail layering) so TEXT keys render as
 *    the game's real labels; when no archive carries it, the model
 *    falls back to the key-tail rule and this class says so in the
 *    load log.
 *
 * The opened [BigSource]s stay referenced for the assets' lifetime:
 * streamed archives make that cheap (indexes only), and texture
 * bytes are extracted on first draw. Optional layers (CSF, mapped
 * images) degrade independently — a missing one is logged, never
 * fatal; a missing WindowZH.big or an unparseable .wnd is.
 */
class GuiMenuAssets private constructor(
    val mainMenu: GuiMenuModel,
    val skirmishMenu: GuiMenuModel,
    /** True when labels come from generals.csf; false = key-tail fallback. */
    val stringsFromTable: Boolean,
    private val textureSourceByEntry: Map<String, BigSource>
) {
    /** Raw bytes of a resolved texture entry, from the archive that first provided it. */
    fun textureBytes(entryName: String): ByteArray? {
        val src = textureSourceByEntry[entryName] ?: return null
        return try {
            src.extract(entryName)
        } catch (e: Exception) {
            CrashTrap.recordNonFatal(e, "gui texture extract $entryName")
            null
        }
    }

    companion object {
        private val TEXTURE_ARCHIVES = listOf("WindowZH.big", "TexturesZH.big", "Textures.big", "W3DZH.big")

        /** String-table carriers in the retail layering, first hit wins. */
        private val CSF_ARCHIVES = listOf("W3DEnglishZH.big", "EnglishZH.big", "W3DEnglish.big", "English.big")

        fun build(source: ArchiveSource, log: (String) -> Unit): GuiMenuAssets? {
            val windowBig = try {
                source.openArchive("WindowZH.big")
            } catch (e: Exception) {
                CrashTrap.recordNonFatal(e, "gui menu: open WindowZH.big")
                null
            }
            if (windowBig == null) {
                log("Original menu: UNAVAILABLE — WindowZH.big not found in the game folders")
                return null
            }

            // ---- MappedImage layers: base Ini.big under ZH INIZH --------------
            val mapped = MappedImages()
            for (arcName in listOf("Ini.big", "INIZH.big")) {
                try {
                    val arc = source.openArchive(arcName) ?: continue
                    for (e in arc.entries) {
                        if (!e.name.lowercase().replace('/', '\\').contains("data\\ini\\mappedimages\\")) continue
                        try {
                            mapped.loadLayer(String(arc.extract(e), Charsets.ISO_8859_1))
                        } catch (ex: Exception) {
                            CrashTrap.recordNonFatal(ex, "gui menu: mapped layer ${e.name}")
                        }
                    }
                } catch (e: Exception) {
                    CrashTrap.recordNonFatal(e, "gui menu: open $arcName")
                }
            }
            log("Original menu: MappedImage definitions: ${mapped.size}")

            // ---- texture index across the layered texture archives ------------
            val textureIndex = LinkedHashMap<String, String>()
            val textureSourceByEntry = HashMap<String, BigSource>()
            for (arcName in TEXTURE_ARCHIVES) {
                try {
                    val arc = source.openArchive(arcName) ?: continue
                    for (e in arc.entries) {
                        val base = e.name.replace('\\', '/').substringAfterLast('/').lowercase()
                        if (textureIndex.putIfAbsent(base, e.name) == null) {
                            textureSourceByEntry[e.name] = arc
                        }
                    }
                } catch (e: Exception) {
                    CrashTrap.recordNonFatal(e, "gui menu: open $arcName")
                }
            }
            val resolver = GuiImageResolver(mapped, textureIndex)

            // ---- string table ---------------------------------------------------
            var strings: GuiStringTable? = null
            for (arcName in CSF_ARCHIVES) {
                if (strings != null) break
                try {
                    val arc = source.openArchive(arcName) ?: continue
                    val entry = arc.entries.firstOrNull {
                        it.name.lowercase().endsWith("generals.csf")
                    } ?: continue
                    strings = GuiStringTable.parseCsf(arc.extract(entry))
                    log("Original menu: string table generals.csf from $arcName (${strings.size} labels)")
                } catch (e: Exception) {
                    CrashTrap.recordNonFatal(e, "gui menu: string table in $arcName")
                }
            }
            if (strings == null) {
                log("Original menu: no generals.csf found — labels fall back to the string-key tails")
            }

            // ---- the two screens -------------------------------------------------
            fun loadScreen(entryName: String): GuiMenuModel? {
                val bytes = try {
                    windowBig.extract(entryName)
                } catch (e: Exception) {
                    CrashTrap.recordNonFatal(e, "gui menu: extract $entryName")
                    null
                }
                if (bytes == null) {
                    log("Original menu: $entryName missing from WindowZH.big")
                    return null
                }
                val file = WndParser.parseBytes(bytes, entryName)
                val model = GuiMenuModel.build(file, entryName, strings, resolver)
                log(
                    "Original menu: $entryName — ${model.controls.size} controls, " +
                        "images resolved ${model.imagesResolved}/${model.imagesTotal}"
                )
                return model
            }
            val main = loadScreen("Window\\Menus\\MainMenu.wnd") ?: return null
            val skirmish = loadScreen("Window\\Menus\\SkirmishGameOptionsMenu.wnd") ?: return null
            return GuiMenuAssets(main, skirmish, strings != null, textureSourceByEntry)
        }
    }
}
