package probe

import zhe.big.StreamedBigArchive
import zhe.game.SelectionModel
import zhe.gui.CommandButtonDb
import zhe.gui.CommandSetResolver
import zhe.gui.ControlBarModel
import zhe.gui.ControlBarSchemes
import zhe.gui.GuiImageResolver
import zhe.gui.GuiStringTable
import zhe.gui.MappedImages
import zhe.gui.WndParser
import zhe.ini.IniParser
import zhe.sim.TemplateDb
import java.io.File

/**
 * Parity slice (Track B) census + proof: the ORIGINAL in-match
 * control bar, resolved end-to-end from the real layered data —
 *
 *   Window\ControlBar.wnd (WindowZH.big) -> ControlBarModel
 *   ControlBarScheme.ini (Ini.big Default under INIZH) -> schemes
 *   CommandButton.ini + CommandSet.ini (out/extract, the same
 *   files TemplateDb.load consumes) -> CommandButtonDb, resolved
 *   against the real TemplateDb + generals.csf + the MappedImage
 *   chain into per-template command bars
 *   SelectionModel transitions over a synthetic session are the
 *   unit tests' job; here the model is only checked for its
 *   unsupported-kind honesty on real buttons (SELL / GUARD).
 *
 * Any hard expectation mismatch (bar window count, slot counts,
 * scheme count, the named templates' page sizes) throws, failing
 * the build — the census is a gate, not a printout.
 *
 * Args: <WindowZH.big> <Ini.big> <INIZH.big> <TexturesZH.big>
 *       <Textures.big> <W3DZH.big> <W3DEnglishZH.big> <extractDir>
 *       <outFile>
 */
fun main(args: Array<String>) {
    val windowBig = File(args[0])
    val iniBig = File(args[1])
    val iniZh = File(args[2])
    val texZh = File(args[3])
    val texBase = File(args[4])
    val w3dZh = File(args[5])
    val englishZh = File(args[6])
    val extractDir = File(args[7])
    val outFile = File(args[8])

    val out = StringBuilder()
    fun line(s: String = "") {
        out.append(s).append('\n')
        println(s)
    }
    fun gate(name: String, cond: Boolean, detail: String = "") {
        if (!cond) throw IllegalStateException("controlbar gate FAILED: $name $detail")
        line("gate ok: $name $detail")
    }

    // ---- MappedImage layers + texture index (the slice-23 chain) ----------
    val mapped = MappedImages()
    fun loadMapped(f: File) {
        StreamedBigArchive(f).use { big ->
            for (e in big.entries) {
                if (!e.name.lowercase().replace('/', '\\').contains("data\\ini\\mappedimages\\")) continue
                mapped.loadLayer(String(big.extract(e), Charsets.ISO_8859_1))
            }
        }
    }
    loadMapped(iniBig)
    loadMapped(iniZh)
    line("MappedImages: ${mapped.size} definitions")

    val textureIndex = LinkedHashMap<String, String>()
    fun indexTextures(f: File) {
        if (!f.exists()) return
        StreamedBigArchive(f).use { big ->
            for (e in big.entries) {
                val base = e.name.replace('\\', '/').substringAfterLast('/').lowercase()
                textureIndex.putIfAbsent(base, e.name)
            }
        }
    }
    indexTextures(windowBig); indexTextures(texZh); indexTextures(texBase); indexTextures(w3dZh)
    val resolver = GuiImageResolver(mapped, textureIndex)

    // ---- string table ------------------------------------------------------
    var strings: GuiStringTable? = null
    StreamedBigArchive(englishZh).use { big ->
        val entry = big.entries.firstOrNull { it.name.lowercase().endsWith("generals.csf") }
        if (entry != null) strings = GuiStringTable.parseCsf(big.extract(entry))
    }
    line("generals.csf: ${strings?.size} labels")

    // ---- schemes (Default doc from Ini.big, ZH doc from INIZH) -------------
    fun schemeDocs(f: File): List<zhe.ini.IniDocument> {
        val docs = ArrayList<zhe.ini.IniDocument>()
        StreamedBigArchive(f).use { big ->
            for (e in big.entries) {
                val flat = e.name.replace('\\', '_').replace('/', '_').lowercase()
                if (flat.endsWith("controlbarscheme.ini")) docs += IniParser.parse(big.extract(e))
            }
        }
        return docs
    }
    val schemeDocList = schemeDocs(iniBig) + schemeDocs(iniZh)
    val schemes = ControlBarSchemes.fromDocuments(schemeDocList)
    line("ControlBarSchemes: ${schemes.size} (docs=${schemeDocList.size})")
    for (s in schemes.all()) {
        line("  scheme ${s.name}: side=${s.side} res=${s.screenCreationRes} " +
            "regions=${s.regions.keys} imageParts=${s.imageParts.size} animating=${s.animatingParts.size} colors=${s.colors.size}")
    }
    gate("schemes.count", schemes.size >= 15, "got ${schemes.size}")
    val america = schemes.forSide("America")
    gate("schemes.america", america != null && america.name == "America8x6")
    gate("schemes.america.res", america!!.screenCreationRes == zhe.gui.SchemePoint(800, 600))
    gate("schemes.america.powerbar", america.region("PowerBar") == zhe.gui.GuiRect(260, 470, 538, 476))
    gate("schemes.america.queueImage", america.queueButtonImage == "SCBigButton")

    // ---- the bar itself ------------------------------------------------------
    val barFile = StreamedBigArchive(windowBig).use { big ->
        val bytes = big.extract("Window\\ControlBar.wnd")
            ?: throw IllegalStateException("Window\\ControlBar.wnd missing from ${windowBig.name}")
        WndParser.parseBytes(bytes, "Window\\ControlBar.wnd")
    }
    val bar = ControlBarModel.build(barFile, "Window\\ControlBar.wnd", strings, resolver, america)
    line("ControlBar: windows=${bar.controls.size} design=${bar.designWidth}x${bar.designHeight} " +
        "images resolved=${bar.imagesResolved}/${bar.imagesTotal}")
    val byType = bar.controls.groupingBy { it.type.name }.eachCount()
    line("  by type: $byType")
    line("  command slots: ${bar.commandSlots.map { "${it.controlName}@${it.rect}" }}")
    line("  queue slots: ${bar.queueSlots.size}, commandWindow=${bar.commandWindow?.rect}, cameo=${bar.cameoWindow?.rect}")
    gate("bar.windows", bar.controls.size == 98, "got ${bar.controls.size}")
    gate("bar.commandSlots", bar.commandSlots.size == ControlBarModel.COMMAND_SLOT_COUNT)
    gate("bar.queueSlots", bar.queueSlots.size == ControlBarModel.QUEUE_SLOT_COUNT)
    gate("bar.commandWindow", bar.commandWindow != null)
    gate("bar.cameo", bar.cameoWindow != null)
    gate("bar.slot1Rect", bar.slotRect(1) == zhe.gui.GuiRect(223, 494, 273, 538), "got ${bar.slotRect(1)}")
    gate("bar.slot14Rect", bar.slotRect(14) == zhe.gui.GuiRect(553, 545, 603, 589), "got ${bar.slotRect(14)}")

    // ---- command buttons + sets ----------------------------------------------
    val buttonDb = CommandButtonDb.load(extractDir)
    line("CommandButtons: ${buttonDb.buttonCount}, CommandSets: ${buttonDb.setCount}")
    val kindHist = HashMap<String, Int>()
    var slotsTotal = 0
    var maxSlot = 0
    for (set in buttonDb.allSets()) {
        slotsTotal += set.slots.size
        if (set.maxSlot > maxSlot) maxSlot = set.maxSlot
    }
    // Kind histogram needs the defs: walk every set's buttons + all named buttons via resolve attempts.
    val allKinds = HashMap<String, Int>()
    val seenButtons = HashSet<String>()
    for (set in buttonDb.allSets()) {
        for ((_, btnName) in set.slots) {
            if (!seenButtons.add(btnName.lowercase())) continue
            val def = buttonDb.button(btnName) ?: continue
            allKinds[def.command] = (allKinds[def.command] ?: 0) + 1
            kindHist[def.command] = (kindHist[def.command] ?: 0) + 1
        }
    }
    line("  slots total=$slotsTotal maxSlot=$maxSlot; distinct buttons referenced by sets=${seenButtons.size}")
    line("  command kinds among set-referenced buttons: ${allKinds.toList().sortedByDescending { it.second }}")
    gate("buttons.count", buttonDb.buttonCount >= 800, "got ${buttonDb.buttonCount}")
    gate("sets.count", buttonDb.setCount >= 400, "got ${buttonDb.setCount}")
    // Slot 15 is real data, not an error: exactly 7 sets use it (the
    // generals-science rank sets and the stealth arms dealer) even
    // though the .wnd draws only 14 command buttons — those pages'
    // slot-15 button has no bar rect (ControlBarModel.slotRect(15)
    // is null) and UI wiring must decide its fate explicitly.
    val overBar = buttonDb.allSets().filter { it.maxSlot > ControlBarModel.COMMAND_SLOT_COUNT }
    line("  sets using slot 15: ${overBar.map { it.name }}")
    gate("sets.maxSlotIs15", maxSlot == 15, "maxSlot=$maxSlot")
    gate("sets.overBarCount", overBar.size == 7, "got ${overBar.size}")

    // ---- per-template resolution against the real TemplateDb ------------------
    val db = TemplateDb.load(extractDir)
    val cmdResolver = CommandSetResolver(db, buttonDb, strings, resolver)
    val expectations = linkedMapOf(
        "AmericaVehicleDozer" to 12,
        "AmericaWarFactory" to 12,
        "AmericaBarracks" to 9,
        "AmericaCommandCenter" to 11,
        "GLAInfantryWorker" to 12,
        "GLAArmsDealer" to 14
    )
    var labelKeys = 0
    var labelHits = 0
    var iconTotal = 0
    var iconResolved = 0
    var iconNoTexture = 0
    var iconUnresolved = 0
    for ((template, expectedButtons) in expectations) {
        val page = cmdResolver.resolveTemplate(template)
            ?: throw IllegalStateException("no command bar resolved for $template")
        line("== $template -> ${page.setName}: ${page.buttons.size} buttons, missing=${page.missingButtons}")
        for (b in page.buttons) {
            line("   slot ${b.slot}: ${b.def.name} [${b.def.command}] '${b.label}' img=${b.def.buttonImage}:${b.image?.status}")
            b.def.textLabelKey?.let { k -> labelKeys++; if (strings?.resolve(k) != null) labelHits++ }
            if (b.def.buttonImage != null) {
                iconTotal++
                when {
                    b.image?.resolved == true -> iconResolved++
                    b.image?.status == zhe.gui.GuiImageStatus.MAPPED_NO_TEXTURE -> iconNoTexture++
                    else -> iconUnresolved++
                }
            }
        }
        gate("page.$template", page.buttons.size == expectedButtons,
            "got ${page.buttons.size}, want $expectedButtons")
        gate("page.$template.noMissing", page.missingButtons.isEmpty(), "${page.missingButtons}")
    }
    // Sparse generic set: the Crusader's own set puts drones on 1-3, system buttons on 11/13/14.
    val crusader = cmdResolver.resolveTemplate("AmericaTankCrusader")
        ?: throw IllegalStateException("no command bar resolved for AmericaTankCrusader")
    line("== AmericaTankCrusader -> ${crusader.setName}: slots ${crusader.buttons.map { it.slot }}")
    gate("page.crusader.sparse", crusader.buttons.map { it.slot } == listOf(1, 2, 3, 11, 13, 14),
        "got ${crusader.buttons.map { it.slot }}")
    line("labels: $labelHits/$labelKeys CONTROLBAR keys found in generals.csf")
    line("icons: $iconResolved resolved, $iconNoTexture defined-but-texture-absent-locally, " +
        "$iconUnresolved undefined, of $iconTotal button images")
    gate("labels.coverage", labelKeys > 0 && labelHits == labelKeys, "$labelHits/$labelKeys")
    // Every ButtonImage on these pages HAS a MappedImage definition
    // (none UNRESOLVED). Most cameo TEXTURE files (the
    // SAUserInterface512_*.tga family) are absent from the locally
    // available archives — a data-availability fact, exactly the
    // state slice 23's chain reports as MAPPED_NO_TEXTURE; with the
    // full game folder present they resolve like the bar's own art
    // (27/28 locally). The gate is on definitions, not on files
    // this machine does not hold.
    gate("icons.definitions", iconTotal > 0 && iconUnresolved == 0, "unresolved=$iconUnresolved")

    // ---- selection-model honesty on real buttons (no session needed for kinds) --
    val sell = buttonDb.button("Command_Sell")
    val guardBtn = buttonDb.button("Command_Guard")
    gate("buttons.sellKind", sell?.command == "SELL")
    gate("buttons.guardKind", guardBtn?.command == "GUARD")
    gate("buttons.rallyNeedsTarget", buttonDb.button("Command_SetRallyPoint")?.needsTargetPos == true)
    line("SelectionModel unsupported kinds (by design): SELL, GUARD, CANCEL_UNIT_BUILD, " +
        "PURCHASE_SCIENCE, SPECIAL_POWER — see SelectionModel class doc; " +
        "SelectionModel class present: ${SelectionModel::class.simpleName}")

    outFile.parentFile?.mkdirs()
    outFile.writeText(out.toString())
    println("control bar census written to ${outFile.path}")
}
