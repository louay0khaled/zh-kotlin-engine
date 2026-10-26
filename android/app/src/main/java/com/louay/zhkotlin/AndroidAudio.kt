package com.louay.zhkotlin

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import zhe.audio.AudioCue
import zhe.audio.AudioResolver
import zhe.audio.PcmCache
import zhe.audio.PcmMixer
import zhe.audio.WavDecoder
import zhe.big.BigSource
import java.io.Closeable
import java.io.File
import kotlin.math.max

/**
 * Slice 19: byte access for resolved audio cues. The implementation
 * (built by MainActivity's background audio load) maps a cue's
 * archive name to the opened [BigSource] and extracts the entry on
 * demand — streamed archives make that one disk read per clip.
 */
interface ClipBytes {
    /** The cue's WAV bytes, or null when the archive/entry is unavailable. */
    fun bytesFor(cue: AudioCue): ByteArray?

    /** A named entry's bytes from a named archive (the music path), or null. */
    fun bytesForEntry(archive: String, entry: String): ByteArray?
}

/**
 * Slice 19: what the background audio load built — the real
 * [AudioResolver] over the device's layered folders, the byte
 * source, and the human faction's resolved music track. Set by
 * MainActivity off the match's critical path (like the Radar Van);
 * GameActivity reads it when a match starts and simply plays silent
 * when it is not ready. Re-installing closes the previous streamed
 * sources — installs only happen from a fresh load, which the user
 * can only trigger after leaving any running match (its loop is
 * stopped), so no live player can hold a closed source.
 */
object GameAudioHolder {
    @Volatile
    var resolver: AudioResolver? = null
        private set

    @Volatile
    var clipBytes: ClipBytes? = null
        private set

    /** The human faction's music file name (e.g. "USA_09.mp3"), or null when no track resolved. */
    @Volatile
    var musicFileName: String? = null
        private set

    /** The music track's full entry name inside Music.big, or null. */
    @Volatile
    var musicEntryName: String? = null
        private set

    private var sources: List<BigSource> = emptyList()

    val ready: Boolean get() = resolver != null && clipBytes != null

    fun install(
        resolver: AudioResolver,
        clipBytes: ClipBytes,
        musicFileName: String?,
        musicEntryName: String?,
        sources: List<BigSource>
    ) {
        closeSources()
        this.resolver = resolver
        this.clipBytes = clipBytes
        this.musicFileName = musicFileName
        this.musicEntryName = musicEntryName
        this.sources = sources
    }

    private fun closeSources() {
        for (s in sources) {
            if (s is Closeable) {
                try {
                    s.close()
                } catch (_: Exception) {
                    // Already closed / never opened cleanly — nothing to do.
                }
            }
        }
        sources = emptyList()
    }
}

/**
 * Slice 19: WAV playback — one streaming [AudioTrack] fed by the
 * engine's [PcmMixer]. Game-loop thread calls [play] (decode + cache
 * + enqueue; the [PcmCache] keeps the hot gunfire clips resident);
 * the writer thread renders fixed chunks into the track. Muting
 * drops every live voice and pauses the track, so unmuting starts
 * from silence rather than a backlog.
 */
class AndroidAudioPlayer {
    private val cache = PcmCache()
    private val mixer = PcmMixer(OUTPUT_RATE, MAX_VOICES)

    @Volatile
    private var track: AudioTrack? = null

    @Volatile
    private var running = false

    @Volatile
    private var outputMuted = false

    /**
     * Phase 1: set when the writer thread died while it should have
     * kept running. [play] becomes a no-op from then on — the match
     * continues in silence instead of enqueueing voices into a mixer
     * nobody drains — and the death itself is in CrashTrap's ring
     * (the phase-0 audit found this thread could vanish silently:
     * a failed AudioTrack.write just broke the loop, and any other
     * exception killed the thread with no trace at all).
     */
    @Volatile
    var audioDisabled: Boolean = false
        private set

    private var writer: Thread? = null

    fun start() {
        if (track != null) return
        val minBuf = AudioTrack.getMinBufferSize(
            OUTPUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(OUTPUT_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(max(minBuf, CHUNK_FRAMES * 2 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        t.play()
        running = true
        writer = Thread {
            val bytes = ByteArray(CHUNK_FRAMES * 2)
            var failure: Throwable? = null
            try {
                while (running) {
                    if (outputMuted) {
                        try {
                            Thread.sleep(40)
                        } catch (e: InterruptedException) {
                            failure = e
                            break
                        }
                        continue
                    }
                    val rendered = synchronized(mixer) { mixer.render(CHUNK_FRAMES) }
                    for (i in rendered.indices) {
                        val v = rendered[i].toInt()
                        bytes[i * 2] = (v and 0xFF).toByte()
                        bytes[i * 2 + 1] = (v shr 8).toByte()
                    }
                    // A failed write used to break the loop silently;
                    // it now propagates to the death check below.
                    t.write(bytes, 0, bytes.size)
                }
            } catch (e: Throwable) {
                failure = e
            }
            // Phase 1: the thread ended. [release] clears [running]
            // BEFORE joining, so still running here means the writer
            // died on its own — record it in CrashTrap's swallowed-
            // error ring and disable audio for the rest of the match
            // instead of vanishing silently.
            if (running) {
                running = false
                audioDisabled = true
                CrashTrap.recordNonFatal(
                    failure ?: RuntimeException("audio writer thread exited unexpectedly"),
                    "audio writer thread (audio disabled)"
                )
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * Play one cue; [bytesProvider] is consulted only on a cache
     * miss. A missing or undecodable clip is silence, never an error
     * on the match loop.
     */
    fun play(cue: AudioCue, bytesProvider: () -> ByteArray?) {
        if (outputMuted || audioDisabled) return
        val key = "${cue.archive}:${cue.entry}"
        var audio = cache.get(key)
        if (audio == null) {
            val bytes = bytesProvider() ?: return
            audio = try {
                WavDecoder.decode(bytes)
            } catch (e: Exception) {
                return
            }
            cache.put(key, audio)
        }
        synchronized(mixer) { mixer.play(audio) }
    }

    /** Master output mute: drops live voices and pauses output immediately. */
    fun setMuted(m: Boolean) {
        outputMuted = m
        if (m) {
            synchronized(mixer) { mixer.clear() }
            try {
                track?.pause()
                track?.flush()
            } catch (_: Exception) {
            }
        } else {
            try {
                track?.play()
            } catch (_: Exception) {
            }
        }
    }

    fun release() {
        running = false
        writer?.join(300)
        writer = null
        try {
            track?.stop()
        } catch (_: Exception) {
        }
        track?.release()
        track = null
    }

    /** Decoded-PCM cache footprint, for the HUD/status diagnostics. */
    val cacheBytes: Long get() = cache.bytesUsed

    companion object {
        /**
         * Mixer output rate. The slice-19 census over 2,919 real
         * headers found exactly two rates in the corpus, 22050 Hz
         * (86%) and 44100 Hz — so 22050 keeps most clips native and
         * only the 44100 minority resamples.
         */
        const val OUTPUT_RATE = 22050

        /** Simultaneous voices; the mixer drops the oldest beyond this. */
        const val MAX_VOICES = 8

        /** Frames per writer chunk (~93 ms at the output rate). */
        const val CHUNK_FRAMES = 2048
    }
}

/**
 * Slice 19: music playback. The JVM engine has no MP3 decoder, so
 * the faction track's bytes are written once to an app-private file
 * (by GameActivity) and played with [MediaPlayer], the platform
 * route. All methods must be called on the UI thread (MediaPlayer's
 * async callbacks need its Looper).
 */
class MusicPlayer {
    private var player: MediaPlayer? = null

    @Volatile
    var playing: Boolean = false
        private set

    fun playFile(file: File, loop: Boolean) {
        stop()
        try {
            val p = MediaPlayer()
            p.setDataSource(file.absolutePath)
            p.isLooping = loop
            p.setOnPreparedListener { mp ->
                try {
                    mp.start()
                    playing = true
                } catch (_: Exception) {
                }
            }
            p.setOnErrorListener { _, _, _ -> true }
            p.prepareAsync()
            player = p
        } catch (_: Exception) {
            player = null
        }
    }

    fun pause() {
        try {
            if (player?.isPlaying == true) player?.pause()
        } catch (_: Exception) {
        }
        playing = false
    }

    fun resume() {
        try {
            player?.start()
            playing = true
        } catch (_: Exception) {
        }
    }

    fun stop() {
        val p = player ?: return
        player = null
        playing = false
        try {
            p.stop()
        } catch (_: Exception) {
        }
        try {
            p.release()
        } catch (_: Exception) {
        }
    }
}
