package zhe.gui

import zhe.io.FormatException

/**
 * Parser for the original Generals / Zero Hour window definition files
 * (.wnd) — the game's own GUI description format, stored as text inside
 * WindowZH.big (80 files: Window\Menus\*.wnd, Window\ControlBar.wnd, …).
 * This is the foundation for rebuilding the app's interface (and a later
 * UI mod) from the game's real layouts instead of screenshots.
 *
 * Grammar, as read from the retail files (all 80 verified):
 *
 *   FILE_VERSION = 2;
 *   STARTLAYOUTBLOCK
 *     LAYOUTINIT = <callback name or [None]>;
 *     LAYOUTUPDATE = ...;
 *     LAYOUTSHUTDOWN = ...;
 *   ENDLAYOUTBLOCK
 *   WINDOW
 *     WINDOWTYPE = <USER|PUSHBUTTON|STATICTEXT|COMBOBOX|CHECKBOX|
 *                   SCROLLLISTBOX|PROGRESSBAR|ENTRYFIELD|RADIOBUTTON|
 *                   HORZSLIDER|VERTSLIDER>;
 *     SCREENRECT = UPPERLEFT: x y, BOTTOMRIGHT: x y,
 *                  CREATIONRESOLUTION: w h;
 *     NAME = "<file>.wnd:<ControlName>";
 *     STATUS = ENABLED+IMAGE+...;         (flags joined by '+')
 *     STYLE = ...;
 *     ... callback/font/text fields ...
 *     <STATE>DRAWDATA = IMAGE: <name>, COLOR: r g b a,
 *                       BORDERCOLOR: r g b a, ... (layer triples);
 *     CHILD
 *     WINDOW ... END                        (nested child window)
 *     ...
 *   ENDALLCHILDREN                          (only when children exist)
 *   END
 *
 * A field statement runs from `KEY =` to the terminating ';' and may span
 * several lines (continuation lines end with ','). There are no comments
 * and no ';' inside quoted strings anywhere in the retail corpus, so
 * statement accumulation by line is exact. Structural keywords (WINDOW,
 * CHILD, END, ENDALLCHILDREN, STARTLAYOUTBLOCK, ENDLAYOUTBLOCK) are
 * standalone lines.
 *
 * Strictness policy: the block structure is strict — a malformed or
 * truncated file throws [FormatException] rather than returning a partial
 * tree. Individual field VALUES are lenient: an unparsable SCREENRECT
 * yields a null rect, unknown fields are preserved verbatim in
 * [GuiWindow.fields], and unknown WINDOWTYPEs map to
 * [GuiWindowType.UNKNOWN] with the raw string kept. Mod-authored files
 * therefore degrade field-by-field instead of failing whole.
 */

/** A rectangle in creation-resolution pixels: (left, top) to (right, bottom). */
data class GuiRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/** An RGBA color, channels 0–255 as written in the file. */
data class GuiColor(val r: Int, val g: Int, val b: Int, val a: Int)

/** One drawn layer inside a *DRAWDATA field: an image plus its tint colors. */
data class GuiDrawImage(val image: String, val color: GuiColor, val borderColor: GuiColor)

/** The ordered layer list of one *DRAWDATA field (one window state). */
data class GuiDrawData(val images: List<GuiDrawImage>)

/** The control classes the .wnd format carries. */
enum class GuiWindowType {
    USER, PUSHBUTTON, STATICTEXT, COMBOBOX, CHECKBOX, SCROLLLISTBOX,
    PROGRESSBAR, ENTRYFIELD, RADIOBUTTON, HORZSLIDER, VERTSLIDER, UNKNOWN;

    companion object {
        fun of(raw: String): GuiWindowType =
            values().firstOrNull { it.name == raw.trim().uppercase() } ?: UNKNOWN
    }
}

/**
 * One window/control in a .wnd tree. [fields] preserves every raw field
 * (whitespace-normalized) so no information the format carries is lost;
 * the typed properties are views over the well-known fields.
 */
class GuiWindow internal constructor(
    /** Raw WINDOWTYPE string as written (e.g. "PUSHBUTTON"). */
    val typeRaw: String,
    /** Every field of this window, keyed by uppercased field name. */
    val fields: Map<String, String>,
    val children: List<GuiWindow>
) {
    /** Parsed control class; [GuiWindowType.UNKNOWN] for unrecognized types. */
    val type: GuiWindowType = GuiWindowType.of(typeRaw)

    /** Full name as written: "<file>.wnd:<ControlName>" ("" when absent). */
    val name: String = unquote(fields["NAME"] ?: "")

    /** The part of [name] after the ':' — the control's own name. */
    val controlName: String get() = name.substringAfter(':')

    /** The window this one is nested inside, or null for the root. */
    var parent: GuiWindow? = null
        internal set

    /** SCREENRECT corners, or null when the field is absent/unparsable. */
    val rect: GuiRect? = parseRect(fields["SCREENRECT"])

    /** CREATIONRESOLUTION width/height the rect was authored against (0 when absent). */
    val creationWidth: Int = CREATION_RES.find(fields["SCREENRECT"] ?: "")?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val creationHeight: Int = CREATION_RES.find(fields["SCREENRECT"] ?: "")?.groupValues?.get(2)?.toIntOrNull() ?: 0

    /** STATUS flags (e.g. ENABLED, IMAGE, HIDDEN, NOFOCUS), split on '+'. */
    val status: List<String> = splitFlags(fields["STATUS"])

    /** STYLE flags (e.g. PUSHBUTTON+MOUSETRACK), split on '+'. */
    val style: List<String> = splitFlags(fields["STYLE"])

    /** TEXT value with quotes stripped (a string-table key like "GUI:Start"), or null. */
    val text: String? = fields["TEXT"]?.let { unquote(it) }

    /** HEADERTEMPLATE value with quotes stripped, or null. */
    val headerTemplate: String? = fields["HEADERTEMPLATE"]?.let { unquote(it) }

    /** FONT name (quotes stripped), size and bold flag. */
    val fontName: String? = FONT_NAME.find(fields["FONT"] ?: "")?.groupValues?.get(1)
    val fontSize: Int = FONT_SIZE.find(fields["FONT"] ?: "")?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val fontBold: Boolean = FONT_BOLD.find(fields["FONT"] ?: "")?.groupValues?.get(1) == "1"

    /**
     * Draw data by state field name (ENABLEDDRAWDATA, DISABLEDDRAWDATA,
     * HILITEDRAWDATA, plus control-specific variants such as
     * SLIDERTHUMBENABLEDDRAWDATA or the COMBOBOX / LISTBOX families),
     * in file order.
     */
    val drawData: Map<String, GuiDrawData> = run {
        val out = LinkedHashMap<String, GuiDrawData>()
        for ((key, value) in fields) {
            if (key.endsWith("DRAWDATA")) out[key] = GuiDrawData(parseDrawImages(value))
        }
        out
    }

    /** Every image name this window references, across all draw states, in order, de-duplicated. */
    val imageRefs: List<String> =
        drawData.values.flatMap { dd -> dd.images.map { it.image } }.distinct()

    /** This window and all descendants, depth-first, parents before children. */
    fun walk(): List<GuiWindow> {
        val out = ArrayList<GuiWindow>()
        fun rec(w: GuiWindow) {
            out += w
            w.children.forEach(::rec)
        }
        rec(this)
        return out
    }

    /** First window in this subtree (including self) with the given full or control name. */
    fun find(name: String): GuiWindow? =
        walk().firstOrNull { it.name == name || it.controlName == name }

    /** Nesting depth below the tree root (root = 0). */
    val depth: Int get() = generateSequence(parent) { it.parent }.count()

    override fun toString(): String =
        "GuiWindow($typeRaw '$name' rect=$rect children=${children.size})"

    companion object {
        private val UPPER_LEFT = Regex("""UPPERLEFT:\s*(-?\d+)\s+(-?\d+)""")
        private val BOTTOM_RIGHT = Regex("""BOTTOMRIGHT:\s*(-?\d+)\s+(-?\d+)""")
        private val CREATION_RES = Regex("""CREATIONRESOLUTION:\s*(\d+)\s+(\d+)""")
        private val FONT_NAME = Regex("""NAME:\s*"([^"]*)"""")
        private val FONT_SIZE = Regex("""SIZE:\s*(\d+)""")
        private val FONT_BOLD = Regex("""BOLD:\s*(\d+)""")
        private val DRAW_TRIPLE = Regex(
            """IMAGE:\s*([^,]+?)\s*,\s*COLOR:\s*(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s*,\s*BORDERCOLOR:\s*(\d+)\s+(\d+)\s+(\d+)\s+(\d+)"""
        )

        internal fun unquote(v: String): String {
            val t = v.trim()
            return if (t.length >= 2 && t.first() == '"' && t.last() == '"') t.substring(1, t.length - 1) else t
        }

        internal fun splitFlags(v: String?): List<String> =
            v?.split('+')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

        internal fun parseRect(v: String?): GuiRect? {
            if (v == null) return null
            val ul = UPPER_LEFT.find(v) ?: return null
            val br = BOTTOM_RIGHT.find(v) ?: return null
            return GuiRect(
                ul.groupValues[1].toInt(), ul.groupValues[2].toInt(),
                br.groupValues[1].toInt(), br.groupValues[2].toInt()
            )
        }

        internal fun parseDrawImages(v: String): List<GuiDrawImage> =
            DRAW_TRIPLE.findAll(v).map { m ->
                val g = m.groupValues
                GuiDrawImage(
                    image = g[1].trim(),
                    color = GuiColor(g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toInt()),
                    borderColor = GuiColor(g[6].toInt(), g[7].toInt(), g[8].toInt(), g[9].toInt())
                )
            }.toList()
    }
}

/** A parsed .wnd file: header, layout callbacks and the root window tree. */
class GuiFile(
    val fileVersion: Int,
    /** Layout-block callback names ("[None]" when unset). */
    val layoutInit: String?,
    val layoutUpdate: String?,
    val layoutShutdown: String?,
    val root: GuiWindow
) {
    /** Total windows in the tree, root included. */
    val windowCount: Int get() = root.walk().size

    /** Every window in the file, depth-first. */
    fun walk(): List<GuiWindow> = root.walk()

    /** Every distinct image name referenced anywhere in the file. */
    fun imageRefs(): Set<String> =
        root.walk().flatMap { it.imageRefs }.toSet()
}

/** Entry point: parses .wnd text (or latin-1 bytes) into a [GuiFile]. */
object WndParser {

    private val STRUCTURAL = setOf(
        "WINDOW", "CHILD", "END", "ENDALLCHILDREN", "STARTLAYOUTBLOCK", "ENDLAYOUTBLOCK"
    )

    /** One lexical unit: either a structural keyword or a `KEY = value` field. */
    private sealed class Tok {
        data class Keyword(val word: String, val line: Int) : Tok()
        data class Field(val key: String, val value: String, val line: Int) : Tok()
    }

    fun parse(text: String, sourceName: String = "<wnd>"): GuiFile {
        val toks = tokenize(text, sourceName)
        val cur = Cursor(toks, sourceName)

        val versionTok = cur.nextField("FILE_VERSION")
        val version = versionTok.value.trim().toIntOrNull()
            ?: throw FormatException("$sourceName: FILE_VERSION is not a number: '${versionTok.value}'")

        cur.expectKeyword("STARTLAYOUTBLOCK")
        val layout = LinkedHashMap<String, String>()
        while (true) {
            val t = cur.next()
            when (t) {
                is Tok.Keyword -> {
                    if (t.word == "ENDLAYOUTBLOCK") break
                    throw FormatException("$sourceName line ${t.line}: unexpected ${t.word} inside layout block")
                }
                is Tok.Field -> layout[t.key] = t.value
            }
        }

        val root = parseWindow(cur)
        val extra = cur.peek()
        if (extra != null) {
            throw FormatException("$sourceName: trailing content after root window: $extra")
        }
        return GuiFile(
            fileVersion = version,
            layoutInit = layout["LAYOUTINIT"],
            layoutUpdate = layout["LAYOUTUPDATE"],
            layoutShutdown = layout["LAYOUTSHUTDOWN"],
            root = root
        )
    }

    /** .wnd bytes are latin-1 text (names in the retail corpus are pure ASCII). */
    fun parseBytes(bytes: ByteArray, sourceName: String = "<wnd>"): GuiFile =
        parse(String(bytes, Charsets.ISO_8859_1), sourceName)

    private fun parseWindow(cur: Cursor): GuiWindow {
        cur.expectKeyword("WINDOW")
        val fields = LinkedHashMap<String, String>()
        val children = ArrayList<GuiWindow>()
        var sawEndAllChildren = false
        while (true) {
            val t = cur.next()
            when (t) {
                is Tok.Field -> fields[t.key] = t.value
                is Tok.Keyword -> when (t.word) {
                    "CHILD" -> {
                        if (sawEndAllChildren) {
                            throw FormatException(
                                "${cur.source} line ${t.line}: CHILD after ENDALLCHILDREN"
                            )
                        }
                        children += parseWindow(cur)
                    }
                    "ENDALLCHILDREN" -> sawEndAllChildren = true
                    "END" -> {
                        val typeRaw = fields["WINDOWTYPE"]?.trim()
                            ?: throw FormatException(
                                "${cur.source} line ${t.line}: WINDOW without WINDOWTYPE"
                            )
                        val win = GuiWindow(typeRaw, fields, children.toList())
                        children.forEach { it.parent = win }
                        return win
                    }
                    else -> throw FormatException(
                        "${cur.source} line ${t.line}: unexpected ${t.word} inside WINDOW"
                    )
                }
            }
        }
    }

    /**
     * Splits the text into field statements and structural keywords.
     * A field runs from `KEY =` through the first line ending in ';';
     * every other non-empty line must be a structural keyword standing
     * alone (a continuation line that ends with neither ';' nor a
     * keyword is a format error).
     */
    private fun tokenize(text: String, sourceName: String): List<Tok> {
        val toks = ArrayList<Tok>()
        val pending = StringBuilder()
        var pendingLine = -1
        val lines = text.split('\n')
        for ((i, rawLine) in lines.withIndex()) {
            val line = rawLine.trim().trimEnd('\r').trim()
            if (line.isEmpty()) continue
            if (pending.isEmpty()) {
                if (line in STRUCTURAL) {
                    toks += Tok.Keyword(line, i + 1)
                    continue
                }
                pendingLine = i + 1
                pending.append(line)
            } else {
                pending.append(' ').append(line)
            }
            if (line.endsWith(';')) {
                val stmt = pending.toString()
                val eq = stmt.indexOf('=')
                if (eq < 0) {
                    throw FormatException("$sourceName line $pendingLine: statement without '=': '$stmt'")
                }
                val key = stmt.substring(0, eq).trim().uppercase()
                val value = stmt.substring(eq + 1).trim().removeSuffix(";").trim()
                toks += Tok.Field(key, collapseWhitespace(value), pendingLine)
                pending.setLength(0)
                pendingLine = -1
            }
        }
        if (pending.isNotEmpty()) {
            throw FormatException("$sourceName line $pendingLine: unterminated statement: '$pending'")
        }
        return toks
    }

    /** Collapses whitespace runs to single spaces, leaving quoted spans untouched. */
    private fun collapseWhitespace(v: String): String {
        val out = StringBuilder(v.length)
        var inQuotes = false
        var lastWasSpace = false
        for (c in v) {
            if (c == '"') inQuotes = !inQuotes
            if (!inQuotes && c.isWhitespace()) {
                if (!lastWasSpace) out.append(' ')
                lastWasSpace = true
            } else {
                out.append(c)
                lastWasSpace = false
            }
        }
        return out.toString().trim()
    }

    private class Cursor(val toks: List<Tok>, val source: String) {
        private var pos = 0

        fun peek(): Tok? = toks.getOrNull(pos)

        fun next(): Tok =
            toks.getOrNull(pos++) ?: throw FormatException("$source: unexpected end of file")

        fun expectKeyword(word: String) {
            val t = next()
            if (t !is Tok.Keyword || t.word != word) {
                throw FormatException("$source: expected $word but found $t")
            }
        }

        fun nextField(key: String): Tok.Field {
            val t = next()
            if (t !is Tok.Field || t.key != key) {
                throw FormatException("$source: expected field $key but found $t")
            }
            return t
        }
    }
}
