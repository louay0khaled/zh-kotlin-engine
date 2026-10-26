package com.louay.zhkotlin

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Old-port-standard round, phase 0: the in-app crash trap.
 *
 * Run #47 was rejected on the owner's device with "errors, lag and
 * sudden exits", but nothing on the device said WHICH error — the
 * app died silently and the only evidence was a stack trace in a
 * chat message. This trap makes the next build diagnosable from the
 * device itself:
 *
 *  - [install] (called first thing in both activities' onCreate)
 *    registers the process default uncaught-exception handler. A
 *    fatal exception on ANY thread is written to `zh-crash.txt` in
 *    BOTH the internal files dir and the external files dir, then
 *    the PREVIOUS handler still runs — the process dies exactly as
 *    it would have without the trap; only the evidence is new.
 *  - [recordFatal] is the same write for threads that catch their
 *    own death (the game loop, the GL renderer): they record, then
 *    decide their own fate (stop the loop / rethrow).
 *  - [recordNonFatal] appends to a small in-memory ring of recent
 *    swallowed errors; the ring is embedded in the next fatal
 *    report, so a failure cascade reads as one story.
 *  - On the next launch MainActivity reads the stored report and
 *    shows it in a dialog the user can photograph or copy, with a
 *    clear action.
 *
 * The report carries: timestamp, source label, thread, app version,
 * device/Android, the last loader step ([lastStep], mirrored by
 * MainActivity's loader) and the last match state ([matchState],
 * mirrored by GameActivity's loop), the non-fatal ring, and the
 * full stack trace.
 *
 * All writes are best-effort and never throw: a crash trap that can
 * itself crash is worse than none.
 */
object CrashTrap {

    const val REPORT_NAME = "zh-crash.txt"

    /** Latest loader step (MainActivity mirrors its status line here). */
    @Volatile
    var lastStep: String = ""

    /** Latest match state (GameActivity's loop mirrors tick/outcome here). */
    @Volatile
    var matchState: String = ""

    private const val RING_CAP = 12

    private val ring = ArrayDeque<String>()

    @Volatile
    private var installed = false

    private var internalDir: File? = null
    private var externalDir: File? = null
    private var appInfo: String = "unknown build"

    /** Idempotent: safe to call from every activity's onCreate. */
    fun install(context: Context) {
        internalDir = context.filesDir
        externalDir = try {
            context.getExternalFilesDir(null)
        } catch (e: Exception) {
            null
        }
        appInfo = try {
            val pi = if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.getPackageInfo(
                    context.packageName, PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            "${pi.packageName} versionName=${pi.versionName} versionCode=${
                if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            }"
        } catch (e: Exception) {
            "unknown build (${e.message})"
        }
        if (installed) return
        installed = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            writeReport(throwable, "uncaught on thread '${thread.name}'")
            // Preserve the platform's death behaviour exactly.
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                System.exit(1)
            }
        }
    }

    /** A swallowed error worth remembering (embedded in the next fatal report). */
    fun recordNonFatal(throwable: Throwable, source: String) {
        val line = "${timestamp()} [$source] ${throwable.javaClass.simpleName}: ${throwable.message}"
        synchronized(ring) {
            ring.addLast(line)
            while (ring.size > RING_CAP) ring.removeFirst()
        }
    }

    /** Write the full report now (the caller decides what happens next). */
    fun recordFatal(throwable: Throwable, source: String) {
        writeReport(throwable, source)
    }

    /** The stored report, internal dir first, external as fallback; null when none. */
    fun readReport(context: Context): String? {
        val candidates = listOfNotNull(
            File(context.filesDir, REPORT_NAME),
            try {
                context.getExternalFilesDir(null)?.let { File(it, REPORT_NAME) }
            } catch (e: Exception) {
                null
            }
        )
        for (f in candidates) {
            try {
                if (f.isFile && f.length() > 0) return f.readText()
            } catch (e: Exception) {
                // Try the next copy.
            }
        }
        return null
    }

    /** Delete every stored copy (the dialog's clear action). */
    fun clearReport(context: Context) {
        val candidates = listOfNotNull(
            File(context.filesDir, REPORT_NAME),
            try {
                context.getExternalFilesDir(null)?.let { File(it, REPORT_NAME) }
            } catch (e: Exception) {
                null
            },
            internalDir?.let { File(it, REPORT_NAME) },
            externalDir?.let { File(it, REPORT_NAME) }
        )
        for (f in candidates) {
            try {
                f.delete()
            } catch (e: Exception) {
                // Best-effort.
            }
        }
        synchronized(ring) { ring.clear() }
    }

    private fun writeReport(throwable: Throwable, source: String) {
        try {
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            val ringCopy = synchronized(ring) { ring.toList() }
            val text = buildString {
                append("ZH Kotlin Engine — crash report\n")
                append("when: ${timestamp()}\n")
                append("source: $source\n")
                append("app: $appInfo\n")
                append("device: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
                append("last loader step: ${lastStep.ifEmpty { "—" }}\n")
                append("match state: ${matchState.ifEmpty { "—" }}\n")
                if (ringCopy.isNotEmpty()) {
                    append("recent swallowed errors (oldest first):\n")
                    for (line in ringCopy) append("  ").append(line).append('\n')
                }
                append("——— stack trace ———\n")
                append(sw.toString())
            }
            val dirs = listOfNotNull(internalDir, externalDir).distinct()
            for (dir in dirs) {
                try {
                    File(dir, REPORT_NAME).writeText(text)
                } catch (e: Exception) {
                    // Best-effort per copy; the other copy may still land.
                }
            }
        } catch (e: Exception) {
            // The trap must never throw.
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
}

/**
 * Phase 0 perf timers: a fixed-size ring of nanosecond samples with
 * an average in milliseconds — the HUD's "avg over the last 30
 * frames/steps" numbers. All methods are synchronized; contention is
 * one short lock per frame/step, never held across work.
 */
class NanoRing(private val capacity: Int = 30) {
    private val samples = LongArray(capacity)
    private var count = 0
    private var head = 0

    @Synchronized
    fun add(nanos: Long) {
        samples[head] = nanos
        head = (head + 1) % capacity
        if (count < capacity) count++
    }

    /** Average of the retained samples in ms; 0 before the first sample. */
    @Synchronized
    fun avgMs(): Double {
        if (count == 0) return 0.0
        var sum = 0L
        for (i in 0 until count) sum += samples[i]
        return sum.toDouble() / count / 1e6
    }

    @Synchronized
    fun clear() {
        count = 0
        head = 0
    }
}
