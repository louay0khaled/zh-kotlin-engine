package zhe.ini

/**
 * One block of a Generals INI file: a top-level object (`Object AmericaTankLeopard`),
 * a module inside it (`Body = ActiveBody ModuleTag_01`), or a bare nested block
 * (`DefaultConditionState`). Scalar `key = value` lines live in [fields]; nested
 * blocks live in [children].
 *
 * For a header of the form `Kind = Class Tag`, [kind] is the key, [moduleClass]
 * the class and [name] the tag. For `Object Name`, [kind] is "Object" and [name]
 * is the object name. For a bare header, [name] is the second token if present.
 */
class IniBlock(
    val kind: String,
    val name: String?,
    val moduleClass: String?,
    val fields: Map<String, List<String>>,
    val children: List<IniBlock>,
    val headerLine: Int
) {
    /** First value of a scalar field (keys are case-insensitive), or null. */
    fun field(key: String): String? = fields[key.lowercase()]?.firstOrNull()

    /** All values of a repeated scalar field. */
    fun fieldAll(key: String): List<String> = fields[key.lowercase()] ?: emptyList()

    fun children(kind: String): List<IniBlock> =
        children.filter { it.kind.equals(kind, ignoreCase = true) }

    fun child(kind: String): IniBlock? = children(kind).firstOrNull()

    override fun toString(): String = buildString {
        append(kind)
        moduleClass?.let { append(" = ").append(it) }
        name?.let { append(' ').append(it) }
    }
}

/** A parsed Generals INI file: its top-level blocks plus any file-scope assignments. */
class IniDocument(
    val blocks: List<IniBlock>,
    val globals: Map<String, List<String>>
) {
    fun blocks(kind: String): List<IniBlock> =
        blocks.filter { it.kind.equals(kind, ignoreCase = true) }

    fun find(kind: String, name: String): IniBlock? =
        blocks(kind).firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun global(key: String): String? = globals[key.lowercase()]?.firstOrNull()
}

/**
 * Parser for the Generals INI dialect:
 *  - `;` starts a comment (unless inside a double-quoted string)
 *  - blocks open with a header line and close with an `End` line (a line
 *    whose first token is `End`; retail tolerates trailing annotations)
 *  - whether a line opens a block is decided the way retail decides it — by
 *    TOKEN, not by indentation. Module bodies are routinely written at their
 *    header's own indent (every `Draw = W3DLaserDraw` body; `W3DModelDraw`
 *    bodies starting with a bare field like `OkToChangeModelColor`), so
 *    indentation alone misplaces whole subtrees. The decision, in order:
 *      1. inside a flat block (sounds, sets, prerequisites, condition states,
 *         turrets — retail parsers that read only `name = value` until `End`)
 *         a line is always a field;
 *      2. a `Kind = Class Tag` module assignment always opens its module;
 *      3. a name the retail FieldParse tables list as a sub-block opener of
 *         the enclosing kind/module class opens a block;
 *      4. a name those tables list as a scalar field of the enclosing context
 *         — or as a scalar field in every retail table — is always a field;
 *      5. anything else (unknown kinds, mod extensions) falls back to the
 *         structural test: a header is followed by more-indented lines (its
 *         body) or by an `End` aligned with the header itself (empty body).
 *         An `End` indented deeper than the line belongs to the enclosing
 *         block, so the line is that block's last field, never a header.
 *         Two line shapes are excluded from the test up front: a bare
 *         numeric key is a slot entry (`1 = Button` in a command set),
 *         never a header; and an unknown `key = value` line outside a
 *         Draw module is always a field (the condition-state family
 *         inside Draw modules is the one genuine '=' sub-header).
 *         Flush-left files — the Community Patch writes most files
 *         with no indentation — otherwise collapse: their last field
 *         before an `End` sits at the End's own indent and reads as
 *         an empty-bodied header, swallowing every following block
 *         into the first one.
 *    The tables live in [IniVocabulary], generated from the retail FieldParse
 *    extraction; a name whose retail parser is unknown joins neither set, so
 *    extraction gaps can never veto a genuine header.
 *  - the UI family of INIs (ControlBarScheme, RadiusCursor blocks, ...) writes
 *    fields WITHOUT '=': `Side America`, `Position X:1 Y:2`. A bare line is a
 *    block header only when the rules above say so; otherwise it is a field
 *    whose key is the first token and whose value is the rest.
 */
object IniParser {

    private data class Line(val text: String, val indent: Int, val number: Int) {
        // A block ends at a line whose first token is `End`. Trailing text is
        // tolerated because retail tolerates it: shipped files contain lines
        // like `End Upgrade_AmericaHallfireDrone` (an annotating typo), and
        // requiring an exact match leaves the block open and cascades.
        // Slice 26: manual first-token scan — this getter runs on EVERY
        // parsed line, and the previous split(Regex("\\s+")) form built a
        // fresh Regex + token list per call (the corpus is ~550k lines).
        val isEnd: Boolean
            get() {
                var end = 0
                while (end < text.length && !isIniWhitespace(text[end])) end++
                return text.substring(0, end).equals("End", ignoreCase = true)
            }
    }

    private class Builder(
        val kind: String,
        val name: String?,
        val moduleClass: String?,
        val headerLine: Int
    ) {
        val fields = LinkedHashMap<String, MutableList<String>>()
        val children = mutableListOf<IniBlock>()
        fun build(): IniBlock = IniBlock(
            kind, name, moduleClass,
            fields.mapValues { it.value.toList() },
            children.toList(),
            headerLine
        )
    }

    /** Field/block vocabulary of one enclosing block. */
    private class Context(val fields: Set<String>, val blocks: Set<String>)

    private val EMPTY_CONTEXT = Context(emptySet(), emptySet())

    /** Module slots whose header is `Kind = Class Tag` (retail parseModuleName). */
    private val MODULE_ASSIGNMENT_KINDS = setOf("draw", "behavior", "body", "clientupdate")

    /**
     * Blocks whose retail parser consumes only `name = value` lines until
     * `End`; nothing inside them is ever a header. (UnitSpecificSounds and
     * UnitSpecificFX hold open sound/FX slot names; WeaponSet/ArmorSet hold
     * slot assignments; condition states hold state fields; a Turret holds
     * turret fields.)
     */
    private val FLAT_KINDS = setOf(
        "unitspecificsounds", "unitspecificfx", "prerequisites",
        "weaponset", "armorset",
        "conditionstate", "defaultconditionstate", "transitionstate", "aliasconditionstate",
        "turret", "sidesounds"
    )

    /**
     * Names with a block parser in the retail tables that shipped data uses
     * predominantly as a body-less declaration: `AliasConditionState = X` in a
     * draw module usually just aliases an existing state and is followed by
     * the draw's own fields and a single `End`. Treated structurally.
     */
    private val DECLARATION_ONLY_KINDS = setOf("aliasconditionstate")

    fun parse(bytes: ByteArray): IniDocument =
        parse(String(bytes, Charsets.ISO_8859_1))

    fun parse(text: String): IniDocument {
        val lines = meaningfulLines(text)
        val root = Builder("", null, null, 0)
        val stack = ArrayDeque<Builder>()
        stack.addLast(root)

        lines.forEachIndexed { i, line ->
            val next = lines.getOrNull(i + 1)
            when {
                line.isEnd -> {
                    if (stack.size > 1) {
                        val done = stack.removeLast().build()
                        stack.last().children += done
                    }
                    // A stray End at file scope is ignored (some mod files have them).
                }
                opensBlock(line, next, stack) ->
                    stack.addLast(headerBuilder(line))
                else -> addField(stack.last(), line)
            }
        }
        // Lenient EOF: close anything still open.
        while (stack.size > 1) {
            val done = stack.removeLast().build()
            stack.last().children += done
        }
        return IniDocument(
            root.children.toList(),
            root.fields.mapValues { it.value.toList() }
        )
    }

    private fun addField(builder: Builder, line: Line) {
        if (line.text.contains('=')) {
            val eq = line.text.indexOf('=')
            val key = line.text.substring(0, eq).trim().lowercase()
            val value = line.text.substring(eq + 1).trim()
            builder.fields.getOrPut(key) { mutableListOf() } += value
        } else {
            // Bare field of the UI dialect: first token is the key.
            val split = line.text.indexOfFirst { it.isWhitespace() }
            val key: String
            val value: String
            if (split < 0) {
                key = line.text.lowercase()
                value = ""
            } else {
                key = line.text.substring(0, split).lowercase()
                value = line.text.substring(split + 1).trim()
            }
            builder.fields.getOrPut(key) { mutableListOf() } += value
        }
    }

    private fun opensBlock(line: Line, next: Line?, stack: ArrayDeque<Builder>): Boolean {
        if (stack.size == 1) {
            // File-scope bare lines are always block headers (`Object X`, `GameData`).
            if (!line.text.contains('=')) return true
            return opensStructurally(line, next)
        }
        val enclosing = stack.last()
        if (enclosing.kind.lowercase() in FLAT_KINDS) return false
        val key = keyOf(line)
        // A `Kind = Class Tag` module assignment always opens its module,
        // however its body is indented.
        if (line.text.contains('=') && key in MODULE_ASSIGNMENT_KINDS) return true
        val ctx = contextOf(stack)
        if (key in ctx.blocks && key !in DECLARATION_ONLY_KINDS) return true
        // A known field name is a field, never a header: this is what stops a
        // module body's first field (written at the header's own indent, and
        // possibly followed by deeper lines) from opening a phantom block
        // whose `End` then closes the enclosing block early.
        if (key in ctx.fields) return false
        if (key in IniVocabulary.globalScalarOnly) return false
        // A line whose key is a bare number is a slot entry (`1 = Button`
        // in a command set), never a block header — no block kind in this
        // dialect is numeric.
        if (key.isNotEmpty() && key.all { it.isDigit() }) return false
        // An unknown `key = value` line outside a Draw module is a field,
        // never a header. The only '=' sub-headers in this dialect are
        // the condition-state family inside Draw modules (module
        // assignments and vocabulary-listed sub-blocks were handled
        // above), and retail parses rely on the structural path for
        // exactly those (`ConditionState = DAMAGED` is not in the
        // vocabulary for every draw class). Everywhere else the
        // structural test misfires on flush-left files — the Community
        // Patch writes most files unindented, so the last field before
        // `End` sits at the End's own indent, reads as an empty-bodied
        // header, opens a phantom block, and swallows the file's
        // following blocks into the still-open one (its SpecialPower.ini
        // parsed 69 of 79 blocks; its CommandSet files, 1 set of 28).
        if (line.text.contains('=') && !enclosing.kind.equals("draw", ignoreCase = true)) {
            return false
        }
        return opensStructurally(line, next)
    }

    private fun opensStructurally(line: Line, next: Line?): Boolean {
        if (next == null) return false
        if (next.isEnd) return next.indent == line.indent
        return next.indent > line.indent
    }

    /** Lookup key of a line: the part before '=', or the first token. */
    private fun keyOf(line: Line): String {
        val eq = line.text.indexOf('=')
        return if (eq >= 0) line.text.substring(0, eq).trim().lowercase()
        else firstIniToken(line.text).lowercase()
    }

    private fun moduleClassOf(b: Builder): String? =
        b.moduleClass
            ?: if (b.kind.lowercase() in MODULE_ASSIGNMENT_KINDS) b.name else null

    private fun contextOf(stack: ArrayDeque<Builder>): Context {
        val top = stack.last()
        moduleClassOf(top)?.lowercase()?.let { cls ->
            IniVocabulary.moduleFields[cls]?.let { fields ->
                return Context(fields, IniVocabulary.moduleBlocks[cls].orEmpty())
            }
        }
        if (stack.size >= 3) {
            val parent = stack[stack.size - 2]
            val pair = parent.kind.lowercase() + "/" + top.kind.lowercase()
            IniVocabulary.kindFields[pair]?.let { fields ->
                return Context(fields, IniVocabulary.kindBlocks[pair].orEmpty())
            }
        }
        val kind = top.kind.lowercase()
        IniVocabulary.kindFields[kind]?.let { fields ->
            return Context(fields, IniVocabulary.kindBlocks[kind].orEmpty())
        }
        return EMPTY_CONTEXT
    }

    private fun headerBuilder(line: Line): Builder {
        val eq = line.text.indexOf('=')
        return if (eq >= 0) {
            val kind = line.text.substring(0, eq).trim()
            val tokens = splitOnWhitespace(line.text.substring(eq + 1).trim())
            when {
                tokens.isEmpty() -> Builder(kind, null, null, line.number)
                tokens.size == 1 -> Builder(kind, tokens[0], null, line.number)
                else -> Builder(kind, tokens.drop(1).joinToString(" "), tokens[0], line.number)
            }
        } else {
            val tokens = splitOnWhitespace(line.text)
            Builder(
                tokens[0],
                if (tokens.size > 1) tokens.drop(1).joinToString(" ") else null,
                null,
                line.number
            )
        }
    }

    private fun meaningfulLines(text: String): List<Line> {
        val out = ArrayList<Line>()
        text.lines().forEachIndexed { idx, raw ->
            val noComment = stripComment(raw)
            val trimmed = noComment.trim()
            if (trimmed.isEmpty()) return@forEachIndexed
            out += Line(trimmed, indentOf(raw), idx + 1)
        }
        return out
    }

    private fun indentOf(raw: String): Int {
        var n = 0
        for (c in raw) {
            when (c) {
                ' ' -> n += 1
                '\t' -> n += 4
                else -> return n
            }
        }
        return n
    }

    private fun stripComment(line: String): String {
        var inQuotes = false
        for (i in line.indices) {
            when (line[i]) {
                '"' -> inQuotes = !inQuotes
                ';' -> if (!inQuotes) return line.substring(0, i)
            }
        }
        return line
    }
}

/**
 * Slice 26: the whitespace set of the `Regex("\\s+")` these helpers
 * replace — space, tab, LF, VT, FF, CR, exactly the regex `\s` class
 * (NOT Char.isWhitespace, which also matches Unicode space separators
 * the regex would not split on).
 */
internal fun isIniWhitespace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\u000C' || c == '\r'

/** First whitespace-delimited token of [text] ("" when it has none). */
internal fun firstIniToken(text: String): String {
    var end = 0
    while (end < text.length && !isIniWhitespace(text[end])) end++
    return text.substring(0, end)
}

/**
 * Slice 26: split on whitespace runs, dropping empties — the tokens of
 * `text.split(Regex("\\s+")).filter { it.isNotEmpty() }`, produced by a
 * single scan instead of a per-call Regex construction + split list.
 * The INI corpus is ~550k lines and the template resolution walks it
 * field by field; this runs in all of those loops.
 */
internal fun splitOnWhitespace(text: String): List<String> {
    val out = ArrayList<String>()
    var i = 0
    val n = text.length
    while (i < n) {
        while (i < n && isIniWhitespace(text[i])) i++
        if (i >= n) break
        var j = i
        while (j < n && !isIniWhitespace(text[j])) j++
        out += text.substring(i, j)
        i = j
    }
    return out
}
