package zhe.gui

import zhe.io.FormatException
import java.nio.charset.Charset

/**
 * Stage-4 slice 23: the game's own string table — `Data\English\
 * generals.csf`, shipped inside W3DEnglishZH.big (found there in the
 * retail layering; 6,364 labels in the local copy). .wnd TEXT fields
 * are keys into this table ("GUI:Start" -> "PLAY GAME"); without it a
 * menu would have to guess labels from key names.
 *
 * CSF format (version 3, as read from the retail file): a 24-byte
 * header — magic stored as the little-endian dword " FSC" ("CSF "
 * byte-reversed), version, label count, string count, one unused
 * dword, language id — then per label a chunk whose 4-byte tag is
 * likewise stored reversed (" LBL"): string count, label length,
 * label bytes (ASCII), then per string a " RTS"/"WRTS" chunk: char
 * count, then that many UTF-16LE code units with EVERY BYTE INVERTED
 * (xor 0xFF — the format's trivial obfuscation; verified against the
 * retail file: GUI:Start decodes to "PLAY GAME"). "STRW" chunks carry
 * one extra dword-length-prefixed block after the string bytes
 * (speech/animation data), skipped here.
 *
 * Parsing is strict about structure (bad magic/truncation throws
 * [FormatException]) because silently rendering wrong labels is worse
 * than falling back to the key-tail rule in [GuiLabels].
 */
class GuiStringTable private constructor(
    private val byKey: Map<String, String>,
    /** Header label count as declared (== byKey size when nothing is shadowed). */
    val declaredLabels: Int,
    val languageId: Int
) {
    val size: Int get() = byKey.size

    /** The label for an exact key (case-insensitive fallback), or null. */
    fun resolve(key: String): String? =
        byKey[key] ?: byKey.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

    companion object {
        fun parseCsf(bytes: ByteArray): GuiStringTable {
            val r = CsfReader(bytes)
            val magic = r.tag()
            if (magic != "CSF ") {
                throw FormatException("generals.csf: bad magic '$magic'")
            }
            r.u32() // version (3 in retail)
            val numLabels = r.u32()
            r.u32() // num strings
            r.u32() // unused
            val language = r.u32()
            val out = LinkedHashMap<String, String>()
            var parsed = 0
            while (r.remaining() > 0 && parsed < numLabels) {
                val tag = r.tag()
                if (tag != "LBL ") {
                    throw FormatException("generals.csf: expected LBL chunk, found '$tag'")
                }
                val count = r.u32()
                val labelLen = r.u32()
                val label = String(r.bytes(labelLen), Charsets.US_ASCII)
                var value: String? = null
                for (i in 0 until count) {
                    val stag = r.tag()
                    if (stag != "STR " && stag != "STRW") {
                        throw FormatException("generals.csf: expected STR chunk, found '$stag'")
                    }
                    val chars = r.u32()
                    val raw = r.bytes(chars * 2)
                    if (stag == "STRW") {
                        val extra = r.u32()
                        r.bytes(extra)
                    }
                    if (value == null) {
                        val decoded = ByteArray(raw.size) { (raw[it].toInt() xor 0xFF).toByte() }
                        value = String(decoded, Charset.forName("UTF-16LE"))
                    }
                }
                if (value != null) out[label] = value
                parsed++
            }
            return GuiStringTable(out, numLabels, language)
        }
    }

    /** Little-endian cursor over the CSF bytes; all reads bounds-checked. */
    private class CsfReader(private val bytes: ByteArray) {
        private var pos = 0

        fun remaining(): Int = bytes.size - pos

        fun u32(): Int {
            if (remaining() < 4) throw FormatException("generals.csf: truncated (u32 at $pos)")
            val v = (bytes[pos].toInt() and 0xFF) or
                ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return v
        }

        fun bytes(n: Int): ByteArray {
            if (n < 0 || remaining() < n) {
                throw FormatException("generals.csf: truncated (wanted $n bytes at $pos)")
            }
            val out = bytes.copyOfRange(pos, pos + n)
            pos += n
            return out
        }

        /** Chunk tags are stored byte-reversed (" LBL" on disk = "LBL "). */
        fun tag(): String {
            val b = bytes(4)
            return String(byteArrayOf(b[3], b[2], b[1], b[0]), Charsets.US_ASCII)
        }
    }
}

/**
 * Label resolution for .wnd TEXT keys, used by the menu model:
 * the string table wins; a key with no table entry (or no table at
 * all) falls back to the text after the last ':' ("GUI:Start" ->
 * "Start") — the game's key-naming convention keeps that readable.
 * Keys that are not table references at all (e.g. "Static Text",
 * "NUMBER:0") pass through verbatim, except the "PREFIX:value" forms
 * the game treats as literals ("NUMBER:0" -> "0").
 */
object GuiLabels {
    fun resolve(textKey: String?, table: GuiStringTable?): String {
        if (textKey.isNullOrEmpty()) return ""
        table?.resolve(textKey)?.let { return it }
        // Literal forms the game renders without a table lookup.
        if (textKey.startsWith("NUMBER:")) return textKey.substringAfter(':')
        // "GUI:Start" -> "Start"; plain text stays plain.
        return if (textKey.contains(':')) textKey.substringAfterLast(':') else textKey
    }
}
