package com.louay.zhkotlin

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/**
 * Slice 9 shell: a GL view, a status line, and two buttons — pick the
 * game-data folder (SAF tree, persisted) and cycle the loaded views
 * (self-test / Radar Van / Tundra scene, whichever the folder supports).
 *
 * Game data NEVER ships in the APK: the app reads the retail archives
 * from the folder the user points at, the same legal distribution
 * model as the original port. Without a folder, the built-in
 * self-test archive proves the whole engine pipeline on-device.
 */
class MainActivity : Activity() {

    private lateinit var glView: ZhGlView
    private lateinit var statusView: TextView
    private lateinit var modeButton: Button
    private var packets: List<RenderPacket> = emptyList()
    private var packetIndex = 0
    private var loadThread: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val dataButton = Button(this).apply {
            text = "Game data folder"
            setOnClickListener { pickFolder() }
        }
        modeButton = Button(this).apply {
            text = "View: —"
            setOnClickListener { cyclePacket() }
        }
        bar.addView(dataButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(modeButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(bar)

        statusView = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.START
            setPadding(16, 8, 16, 8)
        }
        root.addView(statusView)

        glView = ZhGlView(this)
        root.addView(
            glView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(root)

        val saved = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_TREE_URI, null)
        if (saved != null) {
            beginLoad(Uri.parse(saved))
        } else {
            showSelfTestOnly("No data folder picked yet — showing the built-in self-test. " +
                "Tap “Game data folder” and choose the folder holding the game's .big archives.")
        }
    }

    override fun onResume() {
        super.onResume()
        if (::glView.isInitialized) glView.onResume()
    }

    override fun onPause() {
        if (::glView.isInitialized) glView.onPause()
        super.onPause()
    }

    // ------------------------------------------------------------ folder

    private fun pickFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_TREE)
    }

    @Deprecated("Classic request-code flow; the app has no AndroidX dependency by design.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_TREE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        // takePersistableUriPermission accepts only the READ/WRITE mode bits
        // (0x3). The result intent's flags also carry the 0x40 bit (the grant
        // being persistable/prefix) — passing it through throws
        // IllegalArgumentException, so mask down to the mode bits only.
        val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            if (flags != 0) contentResolver.takePersistableUriPermission(uri, flags)
        } catch (e: SecurityException) {
            // Non-persistable grant: the folder still works this session.
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_TREE_URI, uri.toString()).apply()
        beginLoad(uri)
    }

    // ------------------------------------------------------------ loading

    private fun showSelfTestOnly(note: String) {
        val packet = EngineLoader.selfTestPacket()
        packets = listOf(packet)
        packetIndex = 0
        applyCurrentPacket()
        statusView.text = note
    }

    private fun beginLoad(treeUri: Uri) {
        if (loadThread?.isAlive == true) return
        statusView.text = "Loading game data…"
        val extractDir = File(filesDir, "ini-extract")
        loadThread = Thread {
            val lines = mutableListOf<String>()
            val loaded = try {
                EngineLoader.loadFromTree(contentResolver, treeUri, extractDir) { line ->
                    synchronized(lines) { lines += line }
                }
            } catch (e: Exception) {
                synchronized(lines) { lines += "Load failed: ${e.message}" }
                emptyList()
            }
            val all = loaded + EngineLoader.selfTestPacket()
            runOnUiThread {
                packets = all
                packetIndex = 0
                applyCurrentPacket()
                val logText = synchronized(lines) { lines.joinToString(" · ") }
                statusView.text = if (loaded.isEmpty()) {
                    "No usable game archives found in that folder. $logText"
                } else {
                    logText
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun cyclePacket() {
        if (packets.isEmpty()) return
        packetIndex = (packetIndex + 1) % packets.size
        applyCurrentPacket()
    }

    private fun applyCurrentPacket() {
        val packet = packets.getOrNull(packetIndex) ?: return
        glView.renderer.applyPacket(packet)
        glView.renderer.azimuthDeg = -38f
        modeButton.text = "View: ${packet.label}"
        statusView.text = "${packet.label}\n${packet.detail}"
    }

    companion object {
        private const val PREFS = "zh-kotlin"
        private const val KEY_TREE_URI = "tree_uri"
        private const val REQ_TREE = 9001
    }
}
