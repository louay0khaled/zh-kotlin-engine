package zhe.test

import zhe.big.BigArchive
import zhe.gui.GuiColor
import zhe.gui.GuiImageResolver
import zhe.gui.GuiImageStatus
import zhe.gui.GuiLabels
import zhe.gui.GuiMenuModel
import zhe.gui.GuiRect
import zhe.gui.GuiStringTable
import zhe.gui.GuiWindowType
import zhe.gui.MappedImages
import zhe.gui.WndParser
import java.io.File
import java.nio.charset.Charset

/**
 * Stage-4 slice 22: the .wnd GUI foundation parser (zhe.gui).
 *
 * The two embedded fixtures are VERBATIM retail content: the complete
 * Window\Menus\BlankWindow.wnd, and the ButtonStart window block of
 * Window\Menus\SkirmishGameOptionsMenu.wnd (wrapped in a minimal
 * header + parent so it parses as a file; the wrapper's layout/root
 * lines are also copied from that file's real header). Every asserted
 * name/rect/count below was read from the extracted files in out/gui/,
 * never invented.
 *
 * testGuiRealCorpus additionally parses the full extracted corpus
 * (all 80 files, 1,670 windows) when out/gui/ is present — the
 * GuiCensusProbe in build.sh regenerates that directory from
 * WindowZH.big on every build and independently fails the build if
 * any file stops parsing.
 */
fun testGui() {
    testGuiBlankWindowVerbatim()
    testGuiButtonStartVerbatim()
    testGuiMalformed()
    testGuiRealCorpus()
    testGuiLabels()
    testGuiStringTableSynthetic()
    testGuiMappedImages()
    testGuiMenuModelRealFiles()
    testGuiStringTableRealCsf()
}

/** The complete retail BlankWindow.wnd, byte-for-byte as extracted. */
private val BLANK_WINDOW = """
FILE_VERSION = 2;
STARTLAYOUTBLOCK
  LAYOUTINIT = [None];
  LAYOUTUPDATE = [None];
  LAYOUTSHUTDOWN = [None];
ENDLAYOUTBLOCK
WINDOW
  WINDOWTYPE = USER;
  SCREENRECT = UPPERLEFT: 0 0,
               BOTTOMRIGHT: 800 600,
               CREATIONRESOLUTION: 800 600;
  NAME = "BlankWindow.wnd:BlankWindow";
  STATUS = ENABLED+IMAGE;
  STYLE = USER;
  SYSTEMCALLBACK = "[None]";
  INPUTCALLBACK = "[None]";
  TOOLTIPCALLBACK = "[None]";
  DRAWCALLBACK = "[None]";
  FONT = NAME: "Times New Roman", SIZE: 14, BOLD: 0;
  TOOLTIPDELAY = -1;
  TEXTCOLOR = ENABLED:  255 255 255 255, ENABLEDBORDER:  255 255 255 255,
              DISABLED: 255 255 255 255, DISABLEDBORDER: 255 255 255 255,
              HILITE:   255 255 255 255, HILITEBORDER:   255 255 255 255;
  ENABLEDDRAWDATA = IMAGE: MainMenuBackdrop, COLOR: 2 2 2 255, BORDERCOLOR: 2 2 2 255,
                    IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                    IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                    IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                    IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                    IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                    IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                    IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                    IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255;
  DISABLEDDRAWDATA = IMAGE: NoImage, COLOR: 64 64 64 255, BORDERCOLOR: 254 254 254 255,
                     IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                     IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                     IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                     IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                     IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                     IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                     IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                     IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255;
  HILITEDRAWDATA = IMAGE: NoImage, COLOR: 128 128 255 255, BORDERCOLOR: 254 254 254 255,
                   IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                   IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                   IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                   IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                   IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                   IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                   IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255,
                   IMAGE: NoImage, COLOR: 255 255 255 255, BORDERCOLOR: 255 255 255 255;
END
""".trimIndent()

private fun testGuiBlankWindowVerbatim() {
    val f = WndParser.parse(BLANK_WINDOW, "BlankWindow.wnd")
    Check.eq("gui.blank.version", 2, f.fileVersion)
    Check.eq("gui.blank.layoutInit", "[None]", f.layoutInit)
    Check.eq("gui.blank.windowCount", 1, f.windowCount)
    val root = f.root
    Check.eq("gui.blank.type", GuiWindowType.USER, root.type)
    Check.eq("gui.blank.name", "BlankWindow.wnd:BlankWindow", root.name)
    Check.eq("gui.blank.controlName", "BlankWindow", root.controlName)
    Check.eq("gui.blank.rect", GuiRect(0, 0, 800, 600), root.rect)
    Check.eq("gui.blank.creationRes", 800 to 600, root.creationWidth to root.creationHeight)
    Check.eq("gui.blank.status", listOf("ENABLED", "IMAGE"), root.status)
    Check.eq("gui.blank.children", 0, root.children.size)
    Check.eq("gui.blank.text", null, root.text)
    // Draw data: three states, nine layers each; layer 0 is the backdrop.
    Check.eq(
        "gui.blank.drawStates",
        listOf("ENABLEDDRAWDATA", "DISABLEDDRAWDATA", "HILITEDRAWDATA"),
        root.drawData.keys.toList()
    )
    val enabled = root.drawData.getValue("ENABLEDDRAWDATA")
    Check.eq("gui.blank.enabledLayers", 9, enabled.images.size)
    Check.eq("gui.blank.enabledLayer0Image", "MainMenuBackdrop", enabled.images[0].image)
    Check.eq("gui.blank.enabledLayer0Color", GuiColor(2, 2, 2, 255), enabled.images[0].color)
    Check.eq("gui.blank.enabledLayer1Image", "NoImage", enabled.images[1].image)
    Check.eq("gui.blank.imageRefs", listOf("MainMenuBackdrop", "NoImage"), root.imageRefs)
    Check.eq("gui.blank.fileImageRefs", setOf("MainMenuBackdrop", "NoImage"), f.imageRefs())
    // This file has no HEADERTEMPLATE field (one of 34 such windows corpus-wide per key census).
    Check.eq("gui.blank.headerTemplateAbsent", null, root.fields["HEADERTEMPLATE"])
}

/**
 * Minimal file wrapper (header + root copied from the real
 * SkirmishGameOptionsMenu.wnd) around the VERBATIM ButtonStart block.
 */
private val SKIRMISH_BUTTON_START = """
FILE_VERSION = 2;
STARTLAYOUTBLOCK
  LAYOUTINIT = SkirmishGameOptionsMenuInit;
  LAYOUTUPDATE = SkirmishGameOptionsMenuUpdate;
  LAYOUTSHUTDOWN = SkirmishGameOptionsMenuShutdown;
ENDLAYOUTBLOCK
WINDOW
  WINDOWTYPE = USER;
  SCREENRECT = UPPERLEFT: 0 0,
               BOTTOMRIGHT: 800 600,
               CREATIONRESOLUTION: 800 600;
  NAME = "SkirmishGameOptionsMenu.wnd:SkirmishGameOptionsMenuParent";
  STATUS = ENABLED;
  STYLE = USER;
  CHILD
  WINDOW
    WINDOWTYPE = USER;
    SCREENRECT = UPPERLEFT: 42 41,
                 BOTTOMRIGHT: 760 559,
                 CREATIONRESOLUTION: 800 600;
    NAME = "SkirmishGameOptionsMenu.wnd:SubParent";
    STATUS = ENABLED;
    STYLE = USER;
    SYSTEMCALLBACK = "PassMessagesToParentSystem";
    CHILD
    WINDOW
      WINDOWTYPE = PUSHBUTTON;
      SCREENRECT = UPPERLEFT: 94 513,
                   BOTTOMRIGHT: 268 549,
                   CREATIONRESOLUTION: 800 600;
      NAME = "SkirmishGameOptionsMenu.wnd:ButtonStart";
      STATUS = ENABLED+IMAGE+NOFOCUS;
      STYLE = PUSHBUTTON+MOUSETRACK;
      SYSTEMCALLBACK = "[None]";
      INPUTCALLBACK = "[None]";
      TOOLTIPCALLBACK = "[None]";
      DRAWCALLBACK = "[None]";
      FONT = NAME: "Generals", SIZE: 15, BOLD: 0;
      HEADERTEMPLATE = "MainButton";
      TOOLTIPDELAY = -1;
      TEXT = "GUI:Start";
      TEXTCOLOR = ENABLED:  255 255 255 255, ENABLEDBORDER:  0 0 0 255,
                  DISABLED: 62 64 92 255, DISABLEDBORDER: 31 32 47 255,
                  HILITE:   186 255 12 255, HILITEBORDER:   0 2 0 255;
      ENABLEDDRAWDATA = IMAGE: Buttons-Left, COLOR: 255 0 0 255, BORDERCOLOR: 255 128 128 255,
                        IMAGE: NoImage, COLOR: 47 55 168 255, BORDERCOLOR: 254 254 254 255,
                        IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                        IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                        IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                        IMAGE: Buttons-Middle, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                        IMAGE: Buttons-Right, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                        IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                        IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0;
      DISABLEDDRAWDATA = IMAGE: Buttons-Disabled-Left, COLOR: 128 128 128 255, BORDERCOLOR: 192 192 192 255,
                         IMAGE: NoImage, COLOR: 192 192 192 255, BORDERCOLOR: 128 128 128 255,
                         IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                         IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                         IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                         IMAGE: Buttons-Disabled-Middle, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                         IMAGE: Buttons-Disabled-Right, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                         IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                         IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0;
      HILITEDRAWDATA = IMAGE: Buttons-HiLite-Left, COLOR: 209 253 4 255, BORDERCOLOR: 59 60 52 255,
                       IMAGE: Buttons-Pushed-Left, COLOR: 47 55 168 255, BORDERCOLOR: 254 254 254 255,
                       IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                       IMAGE: Buttons-Pushed-Middle, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                       IMAGE: Buttons-Pushed-Right, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                       IMAGE: Buttons-HiLite-Middle, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                       IMAGE: Buttons-HiLite-Right, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                       IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0,
                       IMAGE: NoImage, COLOR: 255 255 255 0, BORDERCOLOR: 255 255 255 0;
    END
  ENDALLCHILDREN
  END
ENDALLCHILDREN
END
""".trimIndent()

private fun testGuiButtonStartVerbatim() {
    val f = WndParser.parse(SKIRMISH_BUTTON_START, "SkirmishGameOptionsMenu.wnd (ButtonStart excerpt)")
    Check.eq("gui.skirmish.layoutInit", "SkirmishGameOptionsMenuInit", f.layoutInit)
    Check.eq("gui.skirmish.windowCount", 3, f.windowCount)
    val root = f.root
    Check.eq("gui.skirmish.rootName", "SkirmishGameOptionsMenu.wnd:SkirmishGameOptionsMenuParent", root.name)
    Check.eq("gui.skirmish.rootChildren", 1, root.children.size)
    val sub = root.children[0]
    Check.eq("gui.skirmish.subName", "SkirmishGameOptionsMenu.wnd:SubParent", sub.name)
    Check.eq("gui.skirmish.subRect", GuiRect(42, 41, 760, 559), sub.rect)
    Check.isTrue("gui.skirmish.subParentLink", sub.parent === root)
    val btn = sub.children.single()
    Check.eq("gui.skirmish.btnName", "SkirmishGameOptionsMenu.wnd:ButtonStart", btn.name)
    Check.eq("gui.skirmish.btnType", GuiWindowType.PUSHBUTTON, btn.type)
    Check.eq("gui.skirmish.btnRect", GuiRect(94, 513, 268, 549), btn.rect)
    Check.eq("gui.skirmish.btnText", "GUI:Start", btn.text)
    Check.eq("gui.skirmish.btnHeaderTemplate", "MainButton", btn.headerTemplate)
    Check.eq("gui.skirmish.btnStatus", listOf("ENABLED", "IMAGE", "NOFOCUS"), btn.status)
    Check.eq("gui.skirmish.btnStyle", listOf("PUSHBUTTON", "MOUSETRACK"), btn.style)
    Check.eq("gui.skirmish.btnFont", "Generals" to 15, btn.fontName to btn.fontSize)
    Check.eq("gui.skirmish.btnDepth", 2, btn.depth)
    val enabledImages = btn.drawData.getValue("ENABLEDDRAWDATA").images.map { it.image }
    Check.eq(
        "gui.skirmish.btnEnabledImages",
        listOf(
            "Buttons-Left", "NoImage", "NoImage", "NoImage", "NoImage",
            "Buttons-Middle", "Buttons-Right", "NoImage", "NoImage"
        ),
        enabledImages
    )
    Check.eq(
        "gui.skirmish.btnEnabledLayer0Color",
        GuiColor(255, 0, 0, 255),
        btn.drawData.getValue("ENABLEDDRAWDATA").images[0].color
    )
    Check.eq(
        "gui.skirmish.btnHiliteLayer0",
        "Buttons-HiLite-Left",
        btn.drawData.getValue("HILITEDRAWDATA").images[0].image
    )
    Check.isTrue("gui.skirmish.findByControlName", f.root.find("ButtonStart") === btn)
    Check.isTrue(
        "gui.skirmish.findByFullName",
        f.root.find("SkirmishGameOptionsMenu.wnd:ButtonStart") === btn
    )
}

private fun testGuiMalformed() {
    Check.throwsFormat("gui.bad.empty") { WndParser.parse("", "empty") }
    Check.throwsFormat("gui.bad.garbage") { WndParser.parse("hello world", "garbage") }
    Check.throwsFormat("gui.bad.noVersion") {
        WndParser.parse("WINDOW\n  WINDOWTYPE = USER;\nEND\n", "noversion")
    }
    Check.throwsFormat("gui.bad.noEquals") {
        WndParser.parse("FILE_VERSION = 2;\nSTARTLAYOUTBLOCK\n  LAYOUTINIT [None];\nENDLAYOUTBLOCK\n", "noeq")
    }
    Check.throwsFormat("gui.bad.unterminatedField") {
        WndParser.parse("FILE_VERSION = 2", "unterminated")
    }
    Check.throwsFormat("gui.bad.missingEnd") {
        WndParser.parse(
            """
            FILE_VERSION = 2;
            STARTLAYOUTBLOCK
              LAYOUTINIT = [None];
            ENDLAYOUTBLOCK
            WINDOW
              WINDOWTYPE = USER;
              NAME = "X.wnd:X";
            """.trimIndent(),
            "missingEnd"
        )
    }
    Check.throwsFormat("gui.bad.childAfterEndAll") {
        WndParser.parse(
            """
            FILE_VERSION = 2;
            STARTLAYOUTBLOCK
              LAYOUTINIT = [None];
            ENDLAYOUTBLOCK
            WINDOW
              WINDOWTYPE = USER;
              NAME = "X.wnd:X";
            ENDALLCHILDREN
              CHILD
              WINDOW
                WINDOWTYPE = USER;
                NAME = "X.wnd:Y";
              END
            END
            """.trimIndent(),
            "childAfterEndAll"
        )
    }
    Check.throwsFormat("gui.bad.trailingContent") {
        WndParser.parse(BLANK_WINDOW + "\nWINDOW\n", "trailing")
    }
    // Lenient per-field behavior: unknown type + unknown field + bad rect
    // must NOT fail the file; the raw values stay available.
    val odd = WndParser.parse(
        """
        FILE_VERSION = 2;
        STARTLAYOUTBLOCK
          LAYOUTINIT = [None];
        ENDLAYOUTBLOCK
        WINDOW
          WINDOWTYPE = FUTUREWIDGET;
          SCREENRECT = UPPERLEFT: x y;
          NAME = "Mod.wnd:Odd";
          SOMENEWFIELD = whatever: 1 2 3;
        END
        """.trimIndent(),
        "odd"
    )
    Check.eq("gui.odd.typeUnknown", GuiWindowType.UNKNOWN, odd.root.type)
    Check.eq("gui.odd.typeRaw", "FUTUREWIDGET", odd.root.typeRaw)
    Check.eq("gui.odd.badRectNull", null, odd.root.rect)
    Check.eq("gui.odd.unknownFieldKept", "whatever: 1 2 3", odd.root.fields["SOMENEWFIELD"])
}

private fun testGuiRealCorpus() {
    val dir = File("out/gui")
    if (!dir.isDirectory) {
        println("  (out/gui not present; real-corpus GUI checks skipped — GuiCensusProbe covers the corpus in build.sh)")
        return
    }
    val files = dir.walkTopDown().filter { it.isFile && it.name.lowercase().endsWith(".wnd") }.toList()
    Check.eq("gui.corpus.fileCount", 80, files.size)
    var total = 0
    val byName = HashMap<String, zhe.gui.GuiFile>()
    for (f in files) {
        val rel = f.relativeTo(dir).path.replace('/', '\\')
        val parsed = WndParser.parseBytes(f.readBytes(), rel)
        byName[rel.lowercase()] = parsed
        total += parsed.windowCount
    }
    Check.eq("gui.corpus.totalWindows", 1670, total)

    val main = byName.getValue("window\\menus\\mainmenu.wnd")
    Check.eq("gui.corpus.mainCount", 63, main.windowCount)
    Check.eq("gui.corpus.mainRootName", "MainMenu.wnd:MainMenuParent", main.root.name)
    Check.eq("gui.corpus.mainRootRect", GuiRect(0, 0, 800, 600), main.root.rect)
    Check.eq("gui.corpus.mainRootChildren", 34, main.root.children.size)
    Check.eq(
        "gui.corpus.mainFirstChild",
        "MainMenu.wnd:MainMenuRuler",
        main.root.children[0].name
    )
    Check.eq(
        "gui.corpus.mainBackdropImage",
        "MainMenuBackdrop",
        main.root.drawData.getValue("ENABLEDDRAWDATA").images[0].image
    )
    Check.eq(
        "gui.corpus.mainMapBorderRect",
        GuiRect(532, 108, 756, 320),
        main.root.find("MapBorder4")?.rect
    )

    val sk = byName.getValue("window\\menus\\skirmishgameoptionsmenu.wnd")
    Check.eq("gui.corpus.skirmishCount", 73, sk.windowCount)
    Check.eq("gui.corpus.skirmishRootChildren", 1, sk.root.children.size)
    val start = sk.root.find("ButtonStart")
    Check.isTrue("gui.corpus.skirmishStartFound", start != null)
    Check.eq("gui.corpus.skirmishStartRect", GuiRect(94, 513, 268, 549), start?.rect)
    Check.eq("gui.corpus.skirmishStartText", "GUI:Start", start?.text)

    val cb = byName.getValue("window\\controlbar.wnd")
    Check.eq("gui.corpus.controlBarCount", 98, cb.windowCount)
}

// ---------------------------------------------------------------------
// Stage-4 slice 23: string table, image chain, render-ready menu model.
// ---------------------------------------------------------------------

/** The key-tail / literal fallback rules, no table involved. */
private fun testGuiLabels() {
    Check.eq("guilabels.tailGui", "Start", GuiLabels.resolve("GUI:Start", null))
    Check.eq("guilabels.tailNested", "Start", GuiLabels.resolve("A:B:Start", null))
    Check.eq("guilabels.numberLiteral", "0", GuiLabels.resolve("NUMBER:0", null))
    Check.eq("guilabels.plainPassthrough", "Static Text", GuiLabels.resolve("Static Text", null))
    Check.eq("guilabels.empty", "", GuiLabels.resolve("", null))
    Check.eq("guilabels.null", "", GuiLabels.resolve(null, null))
}

/** Builds a minimal but format-true CSF: reversed tags, inverted UTF-16LE strings. */
private fun syntheticCsf(pairs: List<Pair<String, String>>): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    fun u32(v: Int) {
        out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
        out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
    }
    fun tag(t: String) {
        // Stored byte-reversed on disk ("LBL " -> ' ','L','B','L').
        for (c in t.reversed()) out.write(c.code)
    }
    out.write(' '.code); out.write('F'.code); out.write('S'.code); out.write('C'.code)
    u32(3); u32(pairs.size); u32(pairs.size); u32(0); u32(0)
    for ((label, value) in pairs) {
        tag("LBL ")
        u32(1)
        val lb = label.toByteArray(Charsets.US_ASCII)
        u32(lb.size); out.write(lb)
        tag("STR ")
        val raw = value.toByteArray(Charset.forName("UTF-16LE"))
        u32(raw.size / 2)
        for (b in raw) out.write(b.toInt() xor 0xFF)
    }
    return out.toByteArray()
}

private fun testGuiStringTableSynthetic() {
    val table = GuiStringTable.parseCsf(
        syntheticCsf(listOf("GUI:Start" to "PLAY GAME", "GUI:Faction" to "Army"))
    )
    Check.eq("csf.synthetic.size", 2, table.size)
    Check.eq("csf.synthetic.declared", 2, table.declaredLabels)
    Check.eq("csf.synthetic.start", "PLAY GAME", table.resolve("GUI:Start"))
    Check.eq("csf.synthetic.faction", "Army", table.resolve("GUI:Faction"))
    Check.eq("csf.synthetic.missing", null, table.resolve("GUI:Nope"))
    Check.eq("csf.synthetic.tableWins", "PLAY GAME", GuiLabels.resolve("GUI:Start", table))
    Check.throwsFormat("csf.synthetic.badMagic") {
        GuiStringTable.parseCsf(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
    }
    Check.throwsFormat("csf.synthetic.truncated") {
        GuiStringTable.parseCsf(syntheticCsf(listOf("GUI:A" to "B")).copyOf(20))
    }
}

/** Two verbatim MappedImage blocks from INIZH's HandCreatedMappedImages.INI. */
private val MAPPED_FIXTURE = """
MappedImage LoadPageHuge
  Texture = loadpageuserinterface.tga
  TextureWidth = 1024
  TextureHeight = 1024
  Coords = Left:0 Top:0 Right:799 Bottom:599
  Status = NONE
End

MappedImage SCCAttack
  Texture = SCCAttack.tga
  TextureWidth = 32
  TextureHeight = 32
  Coords = Left:0 Top:0 Right:31 Bottom:31
  Status = NONE
End
""".trimIndent()

private fun testGuiMappedImages() {
    val mapped = MappedImages()
    mapped.loadLayer(MAPPED_FIXTURE)
    Check.eq("mapped.count", 2, mapped.size)
    val huge = mapped.lookup("loadpagehuge")
    Check.eq("mapped.huge.texture", "loadpageuserinterface.tga", huge?.texture)
    Check.eq("mapped.huge.texSize", 1024, huge?.textureWidth)
    Check.eq("mapped.huge.coords", GuiRect(0, 0, 799, 599), huge?.coords)
    Check.eq("mapped.attack.coords", GuiRect(0, 0, 31, 31), mapped.lookup("SCCAttack")?.coords)
    // A higher layer overrides the same name (the base->ZH INI layering rule).
    mapped.loadLayer(
        "MappedImage SCCAttack\n  Texture = override.tga\n  TextureWidth = 64\n" +
            "  TextureHeight = 64\n  Coords = Left:1 Top:2 Right:3 Bottom:4\nEnd\n"
    )
    Check.eq("mapped.override.texture", "override.tga", mapped.lookup("SCCAttack")?.texture)
    Check.eq("mapped.override.coords", GuiRect(1, 2, 3, 4), mapped.lookup("SCCAttack")?.coords)

    val resolver = GuiImageResolver(
        mapped,
        mapOf(
            "loadpageuserinterface.tga" to "Art\\Textures\\loadpageuserinterface.tga",
            "marketingscreen.tga" to "Art\\Textures\\MarketingScreen.tga"
        )
    )
    val r1 = resolver.resolve("LoadPageHuge")
    Check.eq("resolve.mapped.status", GuiImageStatus.RESOLVED_MAPPED, r1.status)
    Check.eq("resolve.mapped.entry", "Art\\Textures\\loadpageuserinterface.tga", r1.textureEntry)
    Check.eq("resolve.mapped.coords", GuiRect(0, 0, 799, 599), r1.coords)
    Check.eq(
        "resolve.mappedNoTexture.status",
        GuiImageStatus.MAPPED_NO_TEXTURE,
        resolver.resolve("SCCAttack").status
    )
    Check.eq(
        "resolve.direct.status",
        GuiImageStatus.RESOLVED_DIRECT,
        resolver.resolve("MarketingScreen").status
    )
    Check.eq(
        "resolve.unresolved.status",
        GuiImageStatus.UNRESOLVED,
        resolver.resolve("NoSuchImage").status
    )
}

/**
 * The menu model over the real extracted screens in out/gui/ (guarded
 * like the corpus test): control counts, panel parentage, rects and
 * fallback labels — every value read from the retail files.
 */
private fun testGuiMenuModelRealFiles() {
    val dir = File("out/gui/Window/Menus")
    if (!dir.isDirectory) {
        println("  (out/gui not present; menu model checks skipped)")
        return
    }
    val mainFile = WndParser.parseBytes(
        File(dir, "MainMenu.wnd").readBytes(), "Window\\Menus\\MainMenu.wnd"
    )
    val main = GuiMenuModel.build(mainFile, "MainMenu.wnd", null, null)
    Check.eq("menu.main.count", 63, main.controls.size)
    Check.eq("menu.main.designW", 800, main.designWidth)
    Check.eq("menu.main.designH", 600, main.designHeight)
    Check.eq("menu.main.singlePlayerRect", GuiRect(540, 116, 748, 152), main.control("ButtonSinglePlayer")?.rect)
    Check.eq("menu.main.exitRect", GuiRect(540, 316, 748, 352), main.control("ButtonExit")?.rect)
    Check.eq("menu.main.exitFallbackText", "Exit", main.control("ButtonExit")?.text)
    Check.eq("menu.main.skirmishParent", "EarthMap", main.control("ButtonSkirmish")?.parentControlName)
    Check.eq(
        "menu.main.mapBorder2OnlyChild",
        listOf("EarthMap2"),
        main.childrenOf("MapBorder2").map { it.controlName }
    )
    Check.eq(
        "menu.main.mainPanelChildren",
        setOf("ButtonExit", "ButtonCredits", "ButtonOptions", "ButtonLoadReplay", "ButtonMultiplayer", "ButtonSinglePlayer"),
        main.childrenOf("EarthMap2").map { it.controlName }.toSet()
    )
    Check.eq(
        "menu.main.singlePanelChildren",
        setOf("ButtonSingleBack", "ButtonSkirmish", "ButtonChina", "ButtonGLA", "ButtonUSA", "ButtonChallenge"),
        main.childrenOf("EarthMap").map { it.controlName }.toSet()
    )
    // SCREENRECT is absolute as authored: the child repeats its parent's rect.
    Check.eq("menu.main.earthMap4Rect", GuiRect(532, 108, 756, 320), main.control("EarthMap4")?.rect)
    Check.eq("menu.main.mapBorder4Rect", GuiRect(532, 108, 756, 320), main.control("MapBorder4")?.rect)
    Check.isTrue("menu.main.factionPaneHidden", main.control("WinFactionUS")?.hidden == true)
    Check.isTrue("menu.main.logoVisible", main.control("Logo")?.hidden == false)
    Check.eq(
        "menu.main.backdropLayer",
        "MainMenuBackdrop",
        main.control("MainMenuParent")?.layersEnabled?.firstOrNull()?.imageName
    )
    Check.isTrue(
        "menu.main.backdropColorFallback",
        main.control("MainMenuParent")?.layersEnabled?.firstOrNull()?.hasTexture == false
    )

    val skFile = WndParser.parseBytes(
        File(dir, "SkirmishGameOptionsMenu.wnd").readBytes(), "Window\\Menus\\SkirmishGameOptionsMenu.wnd"
    )
    val sk = GuiMenuModel.build(skFile, "SkirmishGameOptionsMenu.wnd", null, null)
    Check.eq("menu.skirmish.count", 73, sk.controls.size)
    val start = sk.control("ButtonStart")
    Check.eq("menu.skirmish.startRect", GuiRect(94, 513, 268, 549), start?.rect)
    Check.eq("menu.skirmish.startKey", "GUI:Start", start?.textKey)
    Check.eq("menu.skirmish.startFallbackText", "Start", start?.text)
    Check.eq("menu.skirmish.startFont", 15, start?.fontSize)
    Check.eq("menu.skirmish.startParent", "SubParent", start?.parentControlName)
    Check.eq("menu.skirmish.backKey", "GUI:GotoMainMenu", sk.control("ButtonBack")?.textKey)
    Check.eq("menu.skirmish.template0Rect", GuiRect(283, 112, 491, 136), sk.control("ComboBoxPlayerTemplate0")?.rect)
    Check.eq("menu.skirmish.mapDisplayText", "Static Text", sk.control("TextEntryMapDisplay")?.text)
    Check.isTrue("menu.skirmish.resetHidden", sk.control("ButtonReset")?.hidden == true)
    Check.isTrue("menu.skirmish.startInteractive", start?.isInteractiveType == true)
}

/**
 * The real string table: generals.csf inside the local
 * W3DEnglishZH.big (guarded — the file lives in the user's folder,
 * not the repo). Values verified against the file itself.
 */
private fun testGuiStringTableRealCsf() {
    val home = System.getenv("HOME") ?: System.getProperty("user.home")
    val bigFile = File(home, "workspace/user/files/W3DEnglishZH.big")
    if (!bigFile.isFile) {
        println("  (W3DEnglishZH.big not present; real-CSF checks skipped)")
        return
    }
    val big = BigArchive.parse(bigFile.readBytes())
    val entry = big.entries.firstOrNull { it.name.lowercase().endsWith("generals.csf") }
    Check.isTrue("csf.real.entryFound", entry != null)
    if (entry == null) return
    val table = GuiStringTable.parseCsf(big.extract(entry))
    Check.eq("csf.real.declared", 6364, table.declaredLabels)
    Check.eq("csf.real.start", "PLAY GAME", table.resolve("GUI:Start"))
    Check.eq("csf.real.skirmish", "SKIRMISH", table.resolve("GUI:Skirmish"))
    Check.eq("csf.real.faction", "Army", table.resolve("GUI:Faction"))
    Check.eq("csf.real.exit", "EXIT GAME", table.resolve("GUI:Exit"))
    Check.eq("csf.real.missing", null, table.resolve("GUI:NoSuchKeyAnywhere"))

    // The menu model picks the table's labels over the key-tail rule.
    val dir = File("out/gui/Window/Menus")
    if (dir.isDirectory) {
        val skFile = WndParser.parseBytes(
            File(dir, "SkirmishGameOptionsMenu.wnd").readBytes(), "Window\\Menus\\SkirmishGameOptionsMenu.wnd"
        )
        val sk = GuiMenuModel.build(skFile, "SkirmishGameOptionsMenu.wnd", table, null)
        Check.eq("csf.real.modelStartText", "PLAY GAME", sk.control("ButtonStart")?.text)
        val mainFile = WndParser.parseBytes(
            File(dir, "MainMenu.wnd").readBytes(), "Window\\Menus\\MainMenu.wnd"
        )
        val main = GuiMenuModel.build(mainFile, "MainMenu.wnd", table, null)
        Check.eq("csf.real.modelExitText", "EXIT GAME", main.control("ButtonExit")?.text)
        Check.eq("csf.real.modelSkirmishText", "SKIRMISH", main.control("ButtonSkirmish")?.text)
    }
}
