package zhe.render3d

import java.util.Locale

/**
 * Slice 14: frame counters for the game screen's HUD — the numbers
 * that make the owner's device verdict comparable across builds
 * (frames per second, triangles drawn, draw calls, and how many
 * bytes of buffer uploads a frame cost). The renderer feeds one
 * [onFrame] per drawn frame; the HUD reads [summary] whenever it
 * refreshes. Pure bookkeeping — timestamps are injected, so the FPS
 * window math is testable on the JVM.
 *
 * Threading: [onFrame] runs on the GL thread, [summary]/[fps] on
 * whatever thread renders the HUD; all entry points are synchronized
 * and the values are snapshots, never live views.
 */
class FrameStats {

    /** Total frames recorded since creation. */
    @Volatile
    var frames: Long = 0
        private set

    /** Total triangles drawn across all recorded frames. */
    @Volatile
    var totalTriangles: Long = 0
        private set

    /** Total buffer-upload bytes across all recorded frames. */
    @Volatile
    var totalUploadBytes: Long = 0
        private set

    /** Triangles drawn by the most recent frame. */
    @Volatile
    var lastTriangles: Int = 0
        private set

    /** Draw calls issued by the most recent frame. */
    @Volatile
    var lastDrawCalls: Int = 0
        private set

    /** Buffer uploads (glBufferData / glBufferSubData) in the most recent frame. */
    @Volatile
    var lastUploadCalls: Int = 0
        private set

    /** Buffer-upload bytes in the most recent frame. */
    @Volatile
    var lastUploadBytes: Long = 0
        private set

    private val stamps = ArrayList<Long>()

    /** Record one drawn frame. [nowNanos] is the frame's timestamp (System.nanoTime domain). */
    @Synchronized
    fun onFrame(nowNanos: Long, triangles: Int, drawCalls: Int, uploadCalls: Int, uploadBytes: Long) {
        frames++
        totalTriangles += triangles
        totalUploadBytes += uploadBytes
        lastTriangles = triangles
        lastDrawCalls = drawCalls
        lastUploadCalls = uploadCalls
        lastUploadBytes = uploadBytes
        stamps += nowNanos
        if (stamps.size > WINDOW) stamps.removeAt(0)
    }

    /**
     * Frames per second over the retained timestamp window
     * (span-based: intervals / elapsed, so a partial window still
     * reads honestly). 0 until two frames exist.
     */
    @Synchronized
    fun fps(): Double {
        if (stamps.size < 2) return 0.0
        val span = stamps.last() - stamps.first()
        if (span <= 0) return 0.0
        return (stamps.size - 1) * 1e9 / span.toDouble()
    }

    /** One-line HUD summary of the latest frame + current FPS. */
    @Synchronized
    fun summary(): String = String.format(
        Locale.US,
        "%.0f fps · %,d tris · %d draws · %s up/frame",
        fps(), lastTriangles, lastDrawCalls, formatBytes(lastUploadBytes)
    )

    companion object {
        /** Frame timestamps retained for the FPS window (~2 s at 60 fps). */
        const val WINDOW = 120

        /** Compact byte count: raw under 1 KB, then one-decimal KB / MB. */
        fun formatBytes(bytes: Long): String = when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        }
    }
}
