package probe

import zhe.big.BigArchive
import zhe.ini.IniBlock
import zhe.ini.IniParser
import java.io.File

/**
 * Cross-validation probe (read-only on the parsers): walks every INI in the
 * retail INIZH archive with the project's own BigArchive + IniParser and emits
 * a facts TSV for offline comparison against the REA FieldParse tables.
 *
 * Emitted lines (tab-separated):
 *   ENTRY  name
 *   B      file  kind  name                       (top-level block instance)
 *   F      file  path  blockName  fieldKey        (one per field instance;
 *                                                  path = Kind or Kind/ChildKind)
 *   V      file  path  blockName  fieldKey  value (values for anchored fields,
 *                                                  plus ANY field whose first
 *                                                  value token is DEFAULT)
 *   C      file  topKind  childKind  moduleClass  (depth-1 child census)
 *   G      file  key  count                       (file-scope globals)
 *   FAIL   file  message
 * Also extracts every .ini byte-exact into out/extract/ for raw-text arbitration.
 */

private fun esc(s: String?): String =
    (s ?: "-").replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

private val weaponValueFields = setOf(
    "damagetype", "damagestatustype", "deathtype", "radiusdamageaffects",
    "projectilecollideswith", "autoreloadsclip", "preattacktype", "weaponbonus"
)
private val objectValueFields = setOf(
    "kindof", "radarpriority", "buildable", "buildcompletion", "editorsorting", "shadow"
)
private val armorSetValueFields = setOf("conditions", "armor", "damagefx")
private val weaponSetValueFields = setOf("conditions", "weapon", "autochoosesources")

private fun firstToken(v: String): String =
    v.trim().split(Regex("\\s+")).firstOrNull() ?: ""

fun main(args: Array<String>) {
    val archivePath = args[0]
    val outTsv = File(args[1])
    val extractDir = File(args[2])
    extractDir.mkdirs()

    val arc = BigArchive.parse(File(archivePath).readBytes())
    val w = outTsv.bufferedWriter()

    fun emit(vararg cols: String) {
        w.write(cols.joinToString("\t"))
        w.newLine()
    }

    fun emitFields(file: String, path: String, block: IniBlock) {
        val bname = esc(block.name)
        for ((key, values) in block.fields) {
            for (v in values) {
                emit("F", file, path, bname, key)
                val anchored = when {
                    path == "Weapon" -> key in weaponValueFields
                    path == "Object" -> key in objectValueFields
                    path == "Object/ArmorSet" -> key in armorSetValueFields
                    path == "Object/WeaponSet" -> key in weaponSetValueFields
                    path == "Armor" -> key == "armor"
                    key == "conditions" && path.startsWith("Object/") -> true
                    else -> false
                }
                if (anchored || firstToken(v).equals("DEFAULT", ignoreCase = true)) {
                    emit("V", file, path, bname, key, esc(v))
                }
            }
        }
    }

    for (e in arc.entries) {
        emit("ENTRY", esc(e.name))
        if (!e.name.lowercase().endsWith(".ini")) continue
        val raw = arc.extract(e)
        // Byte-exact copy for raw-text arbitration.
        File(extractDir, e.name.replace('\\', '_').replace('/', '_')).writeBytes(raw)
        val file = esc(e.name)
        try {
            val doc = IniParser.parse(raw)
            for ((k, vs) in doc.globals) emit("G", file, k, vs.size.toString())
            for (b in doc.blocks) {
                emit("B", file, esc(b.kind), esc(b.name))
                emitFields(file, b.kind, b)
                for (c in b.children) {
                    emit("C", file, esc(b.kind), esc(c.kind), esc(c.moduleClass))
                    emitFields(file, b.kind + "/" + c.kind, c)
                }
            }
        } catch (t: Throwable) {
            emit("FAIL", file, esc(t.message))
        }
    }
    w.close()
    println("facts written to $outTsv")
}
