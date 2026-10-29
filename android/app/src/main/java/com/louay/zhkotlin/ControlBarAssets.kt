package com.louay.zhkotlin

import zhe.big.BigSource
import zhe.gui.CommandButtonDb
import zhe.gui.CommandSetResolver
import zhe.gui.ControlBarModel
import zhe.gui.ControlBarSchemes
import zhe.gui.GuiFile
import zhe.gui.GuiImageResolver
import zhe.gui.GuiStringTable
import zhe.gui.MappedImages
import zhe.gui.WndParser
import zhe.ini.IniParser
import zhe.sim.TemplateDb

/**
 * Parity integration: the original in-match ControlBar's assets,
 * built at match load from the game's own archives — the
 * ControlBar.wnd tree (WindowZH.big), the faction ControlBarScheme
 * skins (Ini.big Default under INIZH), the CommandButton/CommandSet
 * corpus and generals.csf labels, all resolved through the same
 * MappedImage chain the menus use (mirrors [GuiMenuAssets]' layering;
 * kept separate because the bar is built per match, from the match's
 * own INI archive, not at shell boot).
 *
 * Degrades piecemeal like the menus do: no CSF → key-tail labels; no
 * scheme for the side → the Default scheme; a missing .wnd or
 * button corpus → null (the match plays without the bar).
 */
class ControlBarAssets private constructor(
    private val barFile: GuiFile,
    private val strings: GuiStringTable?,
    private val resolver: GuiImageResolver,
    private val schemes: ControlBarSchemes,
    val commandResolver: CommandSetResolver,
    private val textureSourceByEntry: Map<String, BigSource>,
    /** Slice 30 (D3): per-template GUI facts from the Object INI blocks. */
    private val objectGui: Map<String, ObjectGuiInfo>
) {
    private val modelCache = HashMap<String, ControlBarModel>()

    /** One Object block's bar-facing fields (either may be absent in the data). */
    class ObjectGuiInfo(val displayNameKey: String?, val buttonImage: String?)

    /**
     * The bar model skinned for [side] (the human's faction). Scheme
     * blocks are named "<Side>8x6" (plus per-general variants), so the
     * bare side almost never matches directly — slice 30 tries the
     * authored naming before the old fallbacks (which could silently
     * hand an America player the first scheme in file order).
     */
    fun modelFor(side: String?): ControlBarModel {
        val key = side?.lowercase() ?: ""
        modelCache[key]?.let { return it }
        val scheme = (side?.let { schemes.scheme(it) ?: schemes.scheme(it + "8x6") })
            ?: schemes.scheme("Default")
            ?: schemes.all().firstOrNull()
        val model = ControlBarModel.build(barFile, "Window\\ControlBar.wnd", strings, resolver, scheme)
        modelCache[key] = model
        return model
    }

    /**
     * Slice 30 (D3): the human-readable label for a template — the
     * CSF value of its Object block's `DisplayName` key, key-tail
     * fallback — never the raw template name when the data names it
     * properly. Null when the template is unknown to the Object
     * corpus (the caller then falls back to a button label).
     */
    fun displayLabel(templateName: String): String? {
        val info = objectGui[templateName.lowercase()] ?: return null
        val key = info.displayNameKey ?: return null
        return zhe.gui.GuiLabels.resolve(key, strings).ifEmpty { null }
    }

    /** Slice 30 (D3): the Object block's `ButtonImage` MappedImage name, or null. */
    fun cameoImageName(templateName: String): String? =
        objectGui[templateName.lowercase()]?.buttonImage

    /** The resolver the view draws slot/cameo art through. */
    fun resolutionOf(imageName: String): zhe.gui.GuiImageResolution? = resolver.resolve(imageName)

    /** Raw bytes of a resolved texture entry, from the archive that first provided it. */
    fun textureBytes(entryName: String): ByteArray? {
        val src = textureSourceByEntry[entryName] ?: return null
        return try {
            src.extract(entryName)
        } catch (e: Exception) {
            CrashTrap.recordNonFatal(e, "controlbar texture extract $entryName")
            null
        }
    }

    companion object {
        private val TEXTURE_ARCHIVES = listOf("WindowZH.big", "TexturesZH.big", "Textures.big", "W3DZH.big")
        private val CSF_ARCHIVES = listOf("W3DEnglishZH.big", "EnglishZH.big", "W3DEnglish.big", "English.big")

        fun build(
            source: ArchiveSource,
            inizhArc: BigSource,
            db: TemplateDb,
            log: (String) -> Unit
        ): ControlBarAssets? {
            val windowBig = try {
                source.openArchive("WindowZH.big")
            } catch (e: Exception) {
                CrashTrap.recordNonFatal(e, "controlbar: open WindowZH.big")
                null
            } ?: run {
                log("ControlBar: UNAVAILABLE — WindowZH.big not found")
                return null
            }
            val barBytes = try {
                windowBig.extract("Window\\ControlBar.wnd")
            } catch (e: Exception) {
                CrashTrap.recordNonFatal(e, "controlbar: extract ControlBar.wnd")
                null
            } ?: run {
                log("ControlBar: UNAVAILABLE — ControlBar.wnd missing from WindowZH.big")
                return null
            }
            val barFile = WndParser.parseBytes(barBytes, "Window\\ControlBar.wnd")

            // ---- MappedImage layers (base Ini.big under INIZH) ----
            val mapped = MappedImages()
            for (arcName in listOf("Ini.big", "INIZH.big")) {
                try {
                    val arc = source.openArchive(arcName) ?: continue
                    for (e in arc.entries) {
                        if (!e.name.lowercase().replace('/', '\\').contains("data\\ini\\mappedimages\\")) continue
                        try {
                            mapped.loadLayer(String(arc.extract(e), Charsets.ISO_8859_1))
                        } catch (ex: Exception) {
                            CrashTrap.recordNonFatal(ex, "controlbar: mapped layer ${e.name}")
                        }
                    }
                } catch (e: Exception) {
                    CrashTrap.recordNonFatal(e, "controlbar: open $arcName")
                }
            }

            // ---- texture index across the layered texture archives ----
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
                    CrashTrap.recordNonFatal(e, "controlbar: open $arcName")
                }
            }
            val resolver = GuiImageResolver(mapped, textureIndex)

            // ---- string table ----
            var strings: GuiStringTable? = null
            for (arcName in CSF_ARCHIVES) {
                if (strings != null) break
                try {
                    val arc = source.openArchive(arcName) ?: continue
                    val entry = arc.entries.firstOrNull {
                        it.name.lowercase().endsWith("generals.csf")
                    } ?: continue
                    strings = GuiStringTable.parseCsf(arc.extract(entry))
                } catch (e: Exception) {
                    CrashTrap.recordNonFatal(e, "controlbar: string table in $arcName")
                }
            }

            // ---- INI docs from the match's INI archive (+ base Ini.big schemes) ----
            fun flat(name: String): String = name.replace('\\', '_').replace('/', '_')
            val iniEntries = inizhArc.entries
                .filter { it.name.endsWith(".ini", ignoreCase = true) }
            fun docOf(arc: BigSource, entries: List<zhe.big.BigEntry>, name: String) =
                entries.firstOrNull { flat(it.name).equals(name, ignoreCase = true) }
                    ?.let { try { IniParser.parse(arc.extract(it)) } catch (e: Exception) { null } }
            val buttonDocs = listOfNotNull(
                docOf(inizhArc, iniEntries, "Data_INI_Default_CommandButton.ini"),
                docOf(inizhArc, iniEntries, "Data_INI_CommandButton.ini")
            )
            val setDocs = listOfNotNull(docOf(inizhArc, iniEntries, "Data_INI_CommandSet.ini"))
            if (buttonDocs.isEmpty() || setDocs.isEmpty()) {
                log("ControlBar: UNAVAILABLE — CommandButton/CommandSet INI missing")
                return null
            }
            val buttonDb = CommandButtonDb.fromDocuments(buttonDocs, setDocs)

            val schemeDocs = ArrayList<zhe.ini.IniDocument>()
            try {
                source.openArchive("Ini.big")?.let { iniBig ->
                    val entries = iniBig.entries.filter { it.name.endsWith(".ini", ignoreCase = true) }
                    docOf(iniBig, entries, "Data_INI_ControlBarScheme.ini")?.let { schemeDocs += it }
                }
            } catch (e: Exception) {
                CrashTrap.recordNonFatal(e, "controlbar: schemes in Ini.big")
            }
            docOf(inizhArc, iniEntries, "Data_INI_ControlBarScheme.ini")?.let { schemeDocs += it }
            val schemes = ControlBarSchemes.fromDocuments(schemeDocs)

            // ---- Object-block GUI facts (slice 30, D3): DisplayName
            // + ButtonImage per template, from the match INI archive's
            // Object documents — the cameo + queue labels' data. ----
            val objectGui = HashMap<String, ObjectGuiInfo>()
            for (e in iniEntries) {
                val flatName = flat(e.name)
                if (!flatName.startsWith("Data_INI_Object", ignoreCase = true)) continue
                val doc = try {
                    IniParser.parse(inizhArc.extract(e))
                } catch (ex: Exception) {
                    null
                } ?: continue
                for (b in doc.blocks("Object")) {
                    val name = b.name ?: continue
                    val dn = b.field("displayname")?.trim()?.takeIf { it.isNotEmpty() }
                    val bi = b.field("buttonimage")?.trim()?.takeIf { it.isNotEmpty() }
                    if (dn == null && bi == null) continue
                    val prev = objectGui[name.lowercase()]
                    objectGui[name.lowercase()] = ObjectGuiInfo(
                        dn ?: prev?.displayNameKey,
                        bi ?: prev?.buttonImage
                    )
                }
            }

            val commandResolver = CommandSetResolver(db, buttonDb, strings, resolver)
            log(
                "ControlBar: ${buttonDb.buttonCount} buttons, ${buttonDb.setCount} sets, " +
                    "${schemes.size} schemes, ${objectGui.size} object GUI facts, " +
                    "labels ${if (strings != null) "from generals.csf" else "key-tail fallback"}"
            )
            return ControlBarAssets(
                barFile, strings, resolver, schemes, commandResolver, textureSourceByEntry, objectGui
            )
        }
    }
}
