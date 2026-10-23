package com.louay.zhkotlin

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/**
 * Slice 9 shell: a GL view, a status line, and three buttons — game data,
 * cycle the loaded views (self-test / Radar Van / Tundra scene, whichever
 * the data supports), and battery-exemption state.
 *
 * Game data NEVER ships in the APK: the app reads the retail archives
 * from the user's own copy of the game, the same legal distribution
 * model as the original port. The owner chose direct file access
 * (all-files permission) as the primary route — the app can then find
 * the archives wherever they live and read them as real files; the
 * user-picked SAF tree remains as the fallback when that access is not
 * granted. Without any data, the built-in self-test archive proves the
 * whole engine pipeline on-device.
 */
class MainActivity : Activity() {

    private lateinit var glView: ZhGlView
    private lateinit var statusView: TextView
    private lateinit var modeButton: Button
    private lateinit var batteryButton: Button
    private var packets: List<RenderPacket> = emptyList()
    private var packetIndex = 0
    private var loadThread: Thread? = null
    private var awaitingFilesAccess = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val dataButton = Button(this).apply {
            text = "Game data folder"
            setOnClickListener { onDataButton() }
        }
        modeButton = Button(this).apply {
            text = "View: —"
            setOnClickListener { cyclePacket() }
        }
        batteryButton = Button(this).apply {
            setOnClickListener { onBatteryButton() }
        }
        bar.addView(dataButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
        bar.addView(modeButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(batteryButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f))
        root.addView(bar)

        statusView = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.START
            setPadding(16, 8, 16, 8)
            setTextIsSelectable(true)
        }
        root.addView(statusView)

        glView = ZhGlView(this)
        root.addView(
            glView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(root)
        refreshBatteryButton()

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val fsPath = prefs.getString(KEY_FS_PATH, null)
        val savedSaf = prefs.getString(KEY_TREE_URI, null)
        when {
            hasAllFilesAccess() -> beginLoadFiles(
                fsPath?.let { File(it) } ?: findGameFolder() ?: storageRoot()
            )
            savedSaf != null -> beginLoad(Uri.parse(savedSaf))
            else -> showSelfTestOnly(
                "No data folder picked yet — showing the built-in self-test. " +
                    "Tap “Game data folder” and grant file access (or pick the folder holding the game's .big archives)."
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (::glView.isInitialized) glView.onResume()
        if (::batteryButton.isInitialized) refreshBatteryButton()
        if (awaitingFilesAccess) {
            awaitingFilesAccess = false
            if (hasAllFilesAccess()) {
                val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                val fsPath = prefs.getString(KEY_FS_PATH, null)
                beginLoadFiles(fsPath?.let { File(it) } ?: findGameFolder() ?: storageRoot())
            } else {
                // Access not granted in Settings: fall back to the SAF picker.
                pickFolder()
            }
        }
    }

    override fun onPause() {
        if (::glView.isInitialized) glView.onPause()
        super.onPause()
    }

    // ------------------------------------------------------------ file access

    private fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    private fun onDataButton() {
        if (hasAllFilesAccess()) {
            val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
            val start = prefs.getString(KEY_FS_PATH, null)?.let { File(it) }
                ?.takeIf { it.isDirectory } ?: storageRoot()
            showFolderBrowser(start)
        } else if (Build.VERSION.SDK_INT >= 30) {
            awaitingFilesAccess = true
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            @Suppress("DEPRECATION")
            requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), REQ_READ_PERM)
        }
    }

    @Deprecated("Classic callback; the app has no AndroidX dependency by design.")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_READ_PERM) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            beginLoadFiles(findGameFolder() ?: storageRoot())
        } else {
            pickFolder()
        }
    }

    private fun storageRoot(): File = Environment.getExternalStorageDirectory()

    /**
     * Auto-locate the game folder: the shallowest directory under shared
     * storage whose direct children hold at least two Zero Hour marker
     * archives. A folder laid out like the owner's ("zero hour" holding
     * the ZH archives, base-game archives in a subfolder) is found as
     * that parent folder; the loader's recursive walk merges the rest.
     */
    private fun findGameFolder(): File? {
        val markers = setOf("w3dzh.big", "inizh.big", "mapszh.big", "textureszh.big")
        var best: File? = null
        var bestScore = 1
        var bestDepth = Int.MAX_VALUE
        try {
            val stack = ArrayDeque<Pair<File, Int>>()
            stack.add(storageRoot() to 0)
            while (stack.isNotEmpty()) {
                val (dir, depth) = stack.removeLast()
                val children = dir.listFiles() ?: continue
                val score = children.count { it.isFile && it.name.lowercase() in markers }
                if (score > bestScore || (score == bestScore && score > 1 && depth < bestDepth)) {
                    best = dir; bestScore = score; bestDepth = depth
                }
                if (depth < 3) {
                    for (child in children) {
                        if (child.isDirectory && !child.name.startsWith(".")) {
                            stack.add(child to depth + 1)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // Scan is best-effort; the folder browser is the manual route.
        }
        return best
    }

    private fun showFolderBrowser(start: File) {
        fun show(dir: File) {
            val subs = dir.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedBy { it.name.lowercase() } ?: emptyList()
            val parent = dir.parentFile
            val labels = ArrayList<String>()
            if (parent != null) labels += "⬆  .."
            for (s in subs) labels += "📁  ${s.name}"
            AlertDialog.Builder(this)
                .setTitle(dir.absolutePath)
                .setItems(labels.toTypedArray()) { _, which ->
                    if (parent != null && which == 0) {
                        show(parent)
                    } else {
                        show(subs[which - (if (parent != null) 1 else 0)])
                    }
                }
                .setPositiveButton("Use this folder") { _, _ ->
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString(KEY_FS_PATH, dir.absolutePath).apply()
                    beginLoadFiles(dir)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        show(start)
    }

    // ------------------------------------------------------------ battery

    private fun isBatteryExempt(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun refreshBatteryButton() {
        batteryButton.text = if (isBatteryExempt()) "Battery: free ✓" else "Battery: restricted"
    }

    private fun onBatteryButton() {
        if (isBatteryExempt()) {
            statusView.text = "Battery optimization is already off for this app — loads run unrestricted."
            return
        }
        try {
            @Suppress("DEPRECATION")
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    // ------------------------------------------------------------ SAF folder (fallback)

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

    private fun beginLoad(treeUri: Uri) = runLoad { SafTree(contentResolver, treeUri) }

    private fun beginLoadFiles(root: File) = runLoad { FileTree(root) }

    private fun runLoad(factory: () -> ArchiveSource) {
        if (loadThread?.isAlive == true) return
        statusView.text = "Loading game data…"
        val extractDir = File(filesDir, "ini-extract")
        loadThread = Thread {
            val lines = mutableListOf<String>()
            val loaded = try {
                EngineLoader.loadFrom(factory(), extractDir) { line ->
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
                    "No usable game archives found there. $logText"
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
        private const val KEY_FS_PATH = "fs_path"
        private const val REQ_TREE = 9001
        private const val REQ_READ_PERM = 9002
    }
}
