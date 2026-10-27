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
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import zhe.audio.ArchiveIndex
import zhe.audio.AudioCue
import zhe.audio.AudioData
import zhe.audio.AudioResolver
import zhe.big.BigSource
import zhe.game.FactionKit
import zhe.game.Factions
import zhe.game.ShellFlow
import zhe.gui.MenuControl
import zhe.map.MapCensus
import zhe.map.MapInfo
import zhe.render3d.SceneCache
import zhe.sim.IniPatchLayer
import java.io.File

/**
 * Slice 9 shell + slice 12 folders/play: a GL view, a status report,
 * and buttons — the two game folders, cycle the loaded views
 * (self-test / Radar Van / Tundra scene, whichever the data supports),
 * play a match, and battery-exemption state.
 *
 * Game data NEVER ships in the APK: the app reads the retail archives
 * from the user's own copy of the game, the same legal distribution
 * model as the original port. The owner keeps Zero Hour and the
 * classic base game in SEPARATE folders, so each has its own picker
 * and persisted path (slice 12, his explicit order), and the loader
 * layers the two: ZH archives shadow same-named base archives. His
 * on-device layout (given 2026-10-24, corrected by him the same
 * night): the Zero Hour files live in the "Command and Conquer
 * Generals Zero Hour Steam Edition" folder itself, and the CLASSIC
 * base-game files live in its "ZH_Generals" subfolder — the two
 * pickers default to exactly those paths when they exist on the
 * device. Independently, when a picked folder does not itself hold a
 * game's archives but a child of it does, the child becomes that
 * game's root and the status says so. The user-picked SAF tree
 * remains as the fallback for either folder when all-files access is
 * not granted. Without any data, the built-in self-test archive
 * proves the whole engine pipeline on-device.
 *
 * The status keeps the full load report under the current view's
 * detail at all times: every packet/game outcome (READY / UNAVAILABLE
 * with named archives / FAILED with the step) and every archive's
 * origin folder stay visible — pasting the status is enough to
 * diagnose the device (slice-12 fix for build #26's "only the Radar
 * Van appears": the old one-line log was overwritten by the View
 * button the moment the user went looking for the missing scene).
 *
 * Slice 25: startup is shell-first (the phase plan is data —
 * zhe.game.ShellFlow). Boot resolves the folders, builds the
 * original menu's assets and shows the menu; nothing else. A match
 * is built only when the user demands one (Play / the menu's
 * START), and the map census only when a skirmish surface first
 * opens. Before this slice, one thread built a whole match before
 * the menu could appear — a ~300 s wait on the owner's device for a
 * screen whose assets were ready in the first seconds.
 */
class MainActivity : Activity() {

    private lateinit var glView: ZhGlView
    private lateinit var statusView: TextView
    private lateinit var modeButton: Button
    private lateinit var batteryButton: Button
    private lateinit var playButton: Button
    private lateinit var skirmishButton: Button
    private var packets: List<RenderPacket> = emptyList()

    /**
     * Slice 18: the skirmish setup state. The census is built from
     * the device's own MapsZH.big (cached to filesDir as TSV + a
     * fingerprint sidecar); the setup surfaces pick from it. Slice
     * 25: the build is LAZY — [ensureCensus] runs it on a background
     * thread the first time a skirmish surface opens, never at boot.
     * [skirmishMaps] is null until the first build lands — tapping
     * setup before then says so in the status.
     */
    @Volatile
    private var skirmishMaps: List<MapInfo>? = null

    /**
     * Slice 21: whether the Community Patch archive was seen in the
     * game folders at the last load — the setup dialog shows the data
     * layer a skirmish will run on before the match starts.
     */
    @Volatile
    private var patchArchivePresent: Boolean = false
    private var skirmishHumanId: String = "America"
    private var skirmishEnemyId: String = "GLA"
    private var skirmishMapEntry: String? = null

    /** One skirmish load request: null = the quick pre-built Tundra match. */
    private data class SkirmishChoice(
        val mapEntry: String,
        val humanKit: FactionKit,
        val aiKit: FactionKit
    )
    private var packetIndex = 0
    private var loadThread: Thread? = null

    /** Slice 25: the shell-only boot thread (see [bootShell]) — never a match load. */
    private var bootThread: Thread? = null

    /** The layered archive source the boot resolved; on-demand match loads reuse it. */
    @Volatile
    private var bootedSource: ArchiveSource? = null

    /** [sourceKeyOf] of the current boot's source; null when no source is booted. */
    @Volatile
    private var bootSourceKey: String? = null

    /** The source key [menuAssets] were built from (null = not built for any source yet). */
    private var menuAssetsKey: String? = null

    /** Slice 25: the lazy census thread and the source key it is building / built for. */
    private var censusThread: Thread? = null
    private var censusRunningKey: String? = null

    @Volatile
    private var censusBuiltKey: String? = null

    /** Latest loader step, mirrored live to the status view while loading. */
    @Volatile
    private var lastLoadStep: String = ""

    /** Set once a load's final report is on screen (stops the heartbeat). */
    @Volatile
    private var loadFinished: Boolean = true

    /** Incremented per load; a stale heartbeat chain stops when it lapses. */
    @Volatile
    private var loadGeneration: Int = 0
    private var awaitingFilesAccess = false
    private var pendingSafFolder = WHICH_ZH
    private var loadReport: String = ""

    // ------------------------------------------------------------ original GUI (slice 23)

    /** Container holding the shell; the original-menu view overlays it full-screen. */
    private lateinit var shellContainer: FrameLayout

    /** The original-menu assets (models + texture/string layers), built on the boot thread. */
    @Volatile
    private var menuAssets: GuiMenuAssets? = null
    private var menuView: GuiMenuView? = null

    /** The assets the current [menuView] was built from — a rebuild swaps the view. */
    private var menuViewAssets: GuiMenuAssets? = null

    /** Set by the menu's START: when the pending load lands, go straight into the match. */
    @Volatile
    private var autoPlayAfterLoad = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Phase 0 crash trap: installed before anything else can
        // throw, so even a failure inside this very onCreate lands
        // in zh-crash.txt instead of dying silently.
        CrashTrap.install(this)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val folderBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val zhButton = Button(this).apply {
            text = "Zero Hour folder"
            setOnClickListener { onFolderButton(WHICH_ZH) }
        }
        val classicButton = Button(this).apply {
            text = "Classic folder"
            setOnClickListener { onFolderButton(WHICH_CLASSIC) }
        }
        folderBar.addView(zhButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        folderBar.addView(classicButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(folderBar)

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        modeButton = Button(this).apply {
            text = "View: —"
            setOnClickListener { cyclePacket() }
        }
        playButton = Button(this).apply {
            text = "Play match"
            isEnabled = false
            setOnClickListener {
                if (GameHolder.bundle != null) {
                    startActivity(Intent(this@MainActivity, GameActivity::class.java))
                } else if (bootedSource != null) {
                    // Slice 25: nothing is preloaded at boot — PLAY
                    // is the demand that builds the quick match,
                    // then goes straight in when it lands.
                    autoPlayAfterLoad = true
                    loadMatch(null)
                }
            }
        }
        batteryButton = Button(this).apply {
            setOnClickListener { onBatteryButton() }
        }
        bar.addView(modeButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(playButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(batteryButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f))
        root.addView(bar)

        skirmishButton = Button(this).apply {
            text = "Skirmish setup…"
            setOnClickListener { onSkirmishSetup() }
        }
        root.addView(skirmishButton)

        val menuButton = Button(this).apply {
            text = "Original menu (Zero Hour GUI)"
            setOnClickListener { showMenu() }
        }
        root.addView(menuButton)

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
        // Slice 23: the shell lives in a container so the original
        // menu can overlay it full-screen (and Back returns here).
        val container = FrameLayout(this)
        container.addView(root)
        shellContainer = container
        setContentView(container)
        refreshBatteryButton()
        showStoredCrashReportIfAny()

        if (hasAllFilesAccess() || zhUri() != null || classicUri() != null) {
            reloadData()
        } else {
            showSelfTestOnly(
                "No data folder picked yet — showing the built-in self-test. " +
                    "Tap “Zero Hour folder” and grant file access (or pick the folder holding the game's .big archives)."
            )
        }
    }

    /**
     * Phase 0: if the previous run died (or a trapped thread
     * recorded a fatal error), its report is the first thing on
     * screen at the next launch — full text in a scrollable,
     * selectable view so it can be photographed or copied, plus a
     * clear action once it has been read.
     */
    private fun showStoredCrashReportIfAny() {
        val report = CrashTrap.readReport(this) ?: return
        val text = TextView(this).apply {
            text = report
            textSize = 11f
            setPadding(24, 16, 24, 16)
            setTextIsSelectable(true)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(text) }
        AlertDialog.Builder(this)
            .setTitle("Crash report from the previous run")
            .setView(scroll)
            .setPositiveButton("Clear report") { _, _ -> CrashTrap.clearReport(this) }
            .setNegativeButton("Keep", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        if (::glView.isInitialized) glView.onResume()
        if (::batteryButton.isInitialized) refreshBatteryButton()
        if (awaitingFilesAccess) {
            awaitingFilesAccess = false
            if (hasAllFilesAccess()) {
                reloadData()
            } else {
                // Access not granted in Settings: fall back to the SAF picker.
                pickFolder(pendingSafFolder)
            }
        }
    }

    override fun onPause() {
        if (::glView.isInitialized) glView.onPause()
        super.onPause()
    }

    // ------------------------------------------------------------ persisted folder choices

    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)

    /** The saved Zero Hour folder path (the pre-slice-12 single path migrates here). */
    private fun zhPath(): String? =
        prefs().getString(KEY_ZH_PATH, null) ?: prefs().getString(KEY_FS_PATH, null)

    private fun classicPath(): String? = prefs().getString(KEY_CLASSIC_PATH, null)

    private fun zhUri(): String? =
        prefs().getString(KEY_ZH_URI, null) ?: prefs().getString(KEY_TREE_URI, null)

    private fun classicUri(): String? = prefs().getString(KEY_CLASSIC_URI, null)

    // ------------------------------------------------------------ file access

    private fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    private fun onFolderButton(which: Int) {
        pendingSafFolder = which
        if (hasAllFilesAccess()) {
            val start = (if (which == WHICH_ZH) zhPath() else classicPath())
                ?.let { File(it) }?.takeIf { it.isDirectory }
                ?: defaultFolder(which)?.takeIf { it.isDirectory }
                ?: storageRoot()
            showFolderBrowser(
                start,
                if (which == WHICH_ZH) "Zero Hour folder" else "Classic Generals folder"
            ) { picked ->
                prefs().edit()
                    .putString(if (which == WHICH_ZH) KEY_ZH_PATH else KEY_CLASSIC_PATH, picked.absolutePath)
                    .apply()
                reloadData()
            }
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
            reloadData()
        } else {
            pickFolder(pendingSafFolder)
        }
    }

    private fun storageRoot(): File = Environment.getExternalStorageDirectory()

    /**
     * Auto-locate a game folder: the directory under shared storage
     * whose DIRECT children hold the most of [markers]; ties go to the
     * DEEPEST candidate — the real data folder (e.g. "ZH_Generals"),
     * not a parent that merely contains it (slice 12: the old
     * shallowest-wins rule parked the scan on the Steam Edition parent).
     */
    private fun findFolderWithMarkers(markers: Set<String>): File? {
        var best: File? = null
        var bestScore = 0
        var bestDepth = -1
        try {
            val stack = ArrayDeque<Pair<File, Int>>()
            stack.add(storageRoot() to 0)
            var visited = 0
            while (stack.isNotEmpty()) {
                // Hard cap: a pathological storage tree must never turn
                // this best-effort scan into an endless load.
                if (++visited > 6000) break
                val (dir, depth) = stack.removeLast()
                val children = dir.listFiles() ?: continue
                val score = children.count { it.isFile && it.name.lowercase() in markers }
                if (score > bestScore || (score == bestScore && score > 0 && depth > bestDepth)) {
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

    /**
     * The effective root for a game: [picked] itself when it directly
     * holds marker archives; otherwise its best archive-holding child
     * (one level down — "ZH_Generals" inside the Steam Edition folder),
     * reported via the Boolean so the status can say the root is a
     * child of the selected folder. Applies to both games' folders.
     */
    private fun resolveGameRoot(picked: File, markers: Set<String>): Pair<File, Boolean> {
        fun directScore(dir: File): Int =
            dir.listFiles()?.count { it.isFile && it.name.lowercase() in markers } ?: 0
        if (directScore(picked) > 0) return picked to false
        val children = picked.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase() } ?: return picked to false
        var best: File? = null
        var bestScore = 0
        for (child in children) {
            val s = directScore(child)
            if (s > bestScore) {
                bestScore = s
                best = child
            }
        }
        return if (best != null) best to true else picked to false
    }

    private fun showFolderBrowser(start: File, title: String, onPicked: (File) -> Unit) {
        fun show(dir: File) {
            val subs = dir.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedBy { it.name.lowercase() } ?: emptyList()
            val parent = dir.parentFile
            val labels = ArrayList<String>()
            if (parent != null) labels += "⬆  .."
            for (s in subs) labels += "📁  ${s.name}"
            AlertDialog.Builder(this)
                .setTitle("$title\n${dir.absolutePath}")
                .setItems(labels.toTypedArray()) { _, which ->
                    if (parent != null && which == 0) {
                        show(parent)
                    } else {
                        show(subs[which - (if (parent != null) 1 else 0)])
                    }
                }
                .setPositiveButton("Use this folder") { _, _ -> onPicked(dir) }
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

    // ------------------------------------------------------------ SAF folder (fallback, per game)

    private fun pickFolder(which: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, if (which == WHICH_ZH) REQ_TREE_ZH else REQ_TREE_CLASSIC)
    }

    @Deprecated("Classic request-code flow; the app has no AndroidX dependency by design.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val which = when (requestCode) {
            REQ_TREE_ZH -> WHICH_ZH
            REQ_TREE_CLASSIC -> WHICH_CLASSIC
            else -> return
        }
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
        prefs().edit()
            .putString(if (which == WHICH_ZH) KEY_ZH_URI else KEY_CLASSIC_URI, uri.toString())
            .apply()
        reloadData()
    }

    // ------------------------------------------------------------ loading

    /** The owner's known on-device folder for a game (defaults for the pickers, his stated layout). */
    private fun defaultFolder(which: Int): File =
        File(if (which == WHICH_ZH) DEFAULT_ZH_DIR else DEFAULT_CLASSIC_DIR)

    /**
     * One game's archive source (runs on the load thread): the picked
     * folder as a FileTree over its resolved root under all-files
     * access (with the child-descend rule + a status line naming the
     * root); when nothing was picked, the owner's known on-device
     * default for that game, then an auto-found folder; or the SAF
     * tree when file access is unavailable.
     */
    private fun folderSource(which: Int, log: (String) -> Unit): ArchiveSource? {
        val label = if (which == WHICH_ZH) "ZH" else "Classic"
        val markers = if (which == WHICH_ZH) ZH_MARKERS else CLASSIC_MARKERS
        if (hasAllFilesAccess()) {
            val saved = (if (which == WHICH_ZH) zhPath() else classicPath())
                ?.let { File(it) }?.takeIf { it.isDirectory }
            val fromDefault = if (saved == null) {
                defaultFolder(which).takeIf { it.isDirectory }
            } else {
                null
            }
            val found = saved ?: fromDefault ?: findFolderWithMarkers(markers)
            if (found == null) {
                log("$label folder: not found on this device")
                return null
            }
            val (root, descended) = resolveGameRoot(found, markers)
            log(
                "$label root: ${root.absolutePath}" +
                    (if (descended) " (child of selected folder)" else "") +
                    (if (fromDefault != null && !descended) " (default layout on this device)" else "")
            )
            return FileTree(root)
        }
        val uriStr = if (which == WHICH_ZH) zhUri() else classicUri()
        if (uriStr != null) {
            log("$label folder: SAF tree")
            return SafTree(contentResolver, Uri.parse(uriStr))
        }
        log("$label folder: not picked")
        return null
    }

    // ------------------------------------------------------------ skirmish setup (slice 18)

    /**
     * Build the map census from the device's own MapsZH.big (runs on
     * the lazy census thread — see [ensureCensus]): a cached TSV +
     * fingerprint sidecar is reused
     * when the archive is unchanged; otherwise every `.map` entry is
     * parsed through the real engine and the skirmish subset (maps
     * with >= 2 strict Player_N_Start waypoints) is kept for the
     * setup dialog.
     */
    private fun buildCensus(source: ArchiveSource, log: (String) -> Unit) {
        val mapsArc = source.openArchive("MapsZH.big")
        if (mapsArc == null) {
            log("Map census: UNAVAILABLE — MapsZH.big not found")
            return
        }
        val fingerprint = SceneCache.sourceFingerprint(listOf("MapsZH.big" to mapsArc))
        val tsvFile = File(filesDir, "map-census.tsv")
        val fpFile = File(filesDir, "map-census.fp")
        val cachedFp = try {
            fpFile.readText().trim()
        } catch (e: Exception) {
            null
        }
        if (cachedFp == fingerprint) {
            val cached = try {
                MapCensus.fromTsv(tsvFile.readText())
            } catch (e: Exception) {
                emptyList()
            }
            val sk = cached.filter { it.isSkirmish }
            if (sk.isNotEmpty()) {
                skirmishMaps = sk
                log("Map census: cache hit — ${sk.size} skirmish maps")
                return
            }
        }
        val result = MapCensus.census(mapsArc)
        val sk = result.infos.filter { it.isSkirmish }
        skirmishMaps = sk
        try {
            tsvFile.writeText(MapCensus.toTsv(result.infos))
            fpFile.writeText(fingerprint)
        } catch (e: Exception) {
            log("Map census: cache write failed (${e.message})")
        }
        log(
            "Map census: ${result.infos.size} maps parsed, ${sk.size} skirmish maps" +
                if (result.failures.isNotEmpty()) {
                    " (${result.failures.size} failed: ${result.failures.joinToString(", ")})"
                } else {
                    ""
                }
        )
    }

    /** The skirmish setup dialog: faction pickers + a map picker from the census, then a skirmish load. */
    private fun onSkirmishSetup() {
        val maps = skirmishMaps
        if (maps == null) {
            // Slice 25: opening this surface is what starts the lazy
            // census — it never runs at boot.
            ensureCensus()
            statusView.text = "Map census is still building in the background — wait for the “Map census: …” line in the status, then tap Skirmish setup again."
            return
        }
        if (maps.isEmpty()) {
            statusView.text = "No skirmish maps found in MapsZH.big — check the game folder."
            return
        }
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Slice 21: name the data layer up front — the match below
        // runs on exactly this data (EngineLoader logs the same line).
        val dataLayerView = TextView(this).apply {
            text = if (patchArchivePresent) {
                "Data: Community Patch (${IniPatchLayer.ARCHIVE_BASENAME}) layered over retail ZH"
            } else {
                "Data: retail Zero Hour (no Community Patch archive found)"
            }
        }
        layout.addView(dataLayerView)
        val humanButton = Button(this)
        val enemyButton = Button(this)
        val mapButton = Button(this)
        fun refreshLabels() {
            humanButton.text = "Your faction: $skirmishHumanId"
            enemyButton.text = "Enemy faction: $skirmishEnemyId"
            val entry = skirmishMapEntry ?: maps.first().entryName
            val info = maps.firstOrNull { it.entryName == entry } ?: maps.first()
            mapButton.text = "Map: ${info.displayName} (${info.startCount} players)"
        }
        refreshLabels()
        humanButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Your faction")
                .setItems(Factions.ALL.map { it.label }.toTypedArray()) { _, which ->
                    skirmishHumanId = Factions.ALL[which].id
                    refreshLabels()
                }
                .show()
        }
        enemyButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Enemy faction")
                .setItems(Factions.ALL.map { it.label }.toTypedArray()) { _, which ->
                    skirmishEnemyId = Factions.ALL[which].id
                    refreshLabels()
                }
                .show()
        }
        mapButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Map (skirmish maps only)")
                .setItems(maps.map { "${it.displayName} (${it.startCount} players)" }.toTypedArray()) { _, which ->
                    skirmishMapEntry = maps[which].entryName
                    refreshLabels()
                }
                .show()
        }
        layout.addView(humanButton)
        layout.addView(enemyButton)
        layout.addView(mapButton)
        AlertDialog.Builder(this)
            .setTitle("Skirmish setup — from scratch")
            .setView(layout)
            .setPositiveButton("Start skirmish") { _, _ ->
                val entry = skirmishMapEntry ?: maps.first().entryName
                val humanKit = Factions.byId(skirmishHumanId) ?: Factions.AMERICA
                val aiKit = Factions.byId(skirmishEnemyId) ?: Factions.GLA
                loadMatch(SkirmishChoice(entry, humanKit, aiKit))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------ original GUI screens (slice 23)

    /**
     * Show the original main menu as the front screen. The view is
     * created from [menuAssets] and reused while those assets live;
     * when a boot rebuilt the assets (the source changed) the view
     * is recreated from the new ones. The shell (folders, status, GL
     * view) stays underneath, one Back-press away.
     */
    private fun showMenu() {
        val assets = menuAssets
        if (assets == null) {
            statusView.text = "The original menu is not available — its build failed or found no WindowZH.big at boot (see the boot report). Pick the game folders first if you have not."
            return
        }
        val existing = menuView
        val view: GuiMenuView = if (existing == null || menuViewAssets !== assets) {
            existing?.let { shellContainer.removeView(it) }
            GuiMenuView(this, assets).also { v ->
                v.onControlTap = { c -> onMenuControlTap(c) }
                shellContainer.addView(
                    v,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
        } else {
            existing
        }
        menuView = view
        menuViewAssets = assets
        view.showScreen(GuiMenuView.Screen.MAIN)
        view.showPanel(GuiMenuView.PANEL_MAIN)
        refreshMenuChrome()
        view.visibility = View.VISIBLE
        view.bringToFront()
    }

    private fun hideMenu() {
        menuView?.visibility = View.GONE
    }

    @Deprecated("Shell navigation; the menu overlay consumes Back first.")
    override fun onBackPressed() {
        if (menuView?.visibility == View.VISIBLE) {
            hideMenu()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /**
     * The wiring table, applied to the view: which controls are live
     * on the current screen (everything else interactive renders in
     * its disabled look and swallows taps), plus the dynamic labels —
     * the faction picks and the chosen map, drawn into the original
     * combo/entry controls. The picks are the SAME state the slice-18
     * setup dialog edits ([skirmishHumanId], [skirmishEnemyId],
     * [skirmishMapEntry]) and START launches the same [SkirmishChoice].
     */
    private fun refreshMenuChrome() {
        val view = menuView ?: return
        when (view.screen) {
            GuiMenuView.Screen.MAIN -> {
                view.liveControls = setOf(
                    "ButtonSinglePlayer", "ButtonMultiplayer", "ButtonLoadReplay",
                    "ButtonSingleBack", "ButtonMultiBack", "ButtonLoadReplayBack",
                    "ButtonDiffBack", "ButtonSkirmish", "ButtonExit"
                )
                view.textOverrides = emptyMap()
            }
            GuiMenuView.Screen.SKIRMISH -> {
                val maps = skirmishMaps
                view.liveControls = setOfNotNull(
                    "ButtonBack",
                    "ComboBoxPlayerTemplate0", "ComboBoxPlayerTemplate1",
                    if (maps != null) "ButtonSelectMap" else null,
                    if (maps != null) "ButtonStart" else null
                )
                val humanLabel = Factions.byId(skirmishHumanId)?.label ?: skirmishHumanId
                val enemyLabel = Factions.byId(skirmishEnemyId)?.label ?: skirmishEnemyId
                val entry = skirmishMapEntry ?: maps?.firstOrNull()?.entryName
                val mapLabel = maps?.firstOrNull { it.entryName == entry }?.displayName
                view.textOverrides = buildMap {
                    put("ComboBoxPlayerTemplate0", humanLabel)
                    put("ComboBoxPlayerTemplate1", enemyLabel)
                    if (mapLabel != null) put("TextEntryMapDisplay", mapLabel)
                }
            }
        }
        view.invalidate()
    }

    private fun onMenuControlTap(c: MenuControl) {
        val view = menuView ?: return
        when (c.controlName) {
            // Main-menu panel navigation (the original shell flow).
            "ButtonSinglePlayer" -> { view.showPanel(GuiMenuView.PANEL_SINGLE); refreshMenuChrome() }
            "ButtonMultiplayer" -> { view.showPanel(GuiMenuView.PANEL_MULTI); refreshMenuChrome() }
            "ButtonLoadReplay" -> { view.showPanel(GuiMenuView.PANEL_REPLAY); refreshMenuChrome() }
            "ButtonSingleBack", "ButtonMultiBack", "ButtonLoadReplayBack", "ButtonDiffBack" -> {
                view.showPanel(GuiMenuView.PANEL_MAIN); refreshMenuChrome()
            }
            "ButtonExit" -> finish()
            "ButtonSkirmish" -> {
                // Slice 25: opening the skirmish screen is what
                // starts the lazy map census — it never runs at boot.
                ensureCensus()
                view.showScreen(GuiMenuView.Screen.SKIRMISH)
                refreshMenuChrome()
            }
            // Skirmish screen.
            "ButtonBack" -> { view.showScreen(GuiMenuView.Screen.MAIN); refreshMenuChrome() }
            "ComboBoxPlayerTemplate0" -> pickMenuFaction(human = true)
            "ComboBoxPlayerTemplate1" -> pickMenuFaction(human = false)
            "ButtonSelectMap" -> pickMenuMap()
            "ButtonStart" -> startMenuSkirmish()
        }
    }

    /** The original combo's job, backed by the slice-18 faction kits. */
    private fun pickMenuFaction(human: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(if (human) "Your faction" else "Enemy faction")
            .setItems(Factions.ALL.map { it.label }.toTypedArray()) { _, which ->
                if (human) skirmishHumanId = Factions.ALL[which].id
                else skirmishEnemyId = Factions.ALL[which].id
                refreshMenuChrome()
            }
            .show()
    }

    /** The original SELECT MAP button, backed by the device map census. */
    private fun pickMenuMap() {
        val maps = skirmishMaps
        if (maps == null) {
            Toast.makeText(this, "Map census is still building — try again in a moment.", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Map (skirmish maps only)")
            .setItems(maps.map { "${it.displayName} (${it.startCount} players)" }.toTypedArray()) { _, which ->
                skirmishMapEntry = maps[which].entryName
                refreshMenuChrome()
            }
            .show()
    }

    /** START on the original skirmish screen: load the chosen setup, then straight into the match. */
    private fun startMenuSkirmish() {
        val maps = skirmishMaps
        val entry = skirmishMapEntry ?: maps?.firstOrNull()?.entryName
        if (entry == null) {
            ensureCensus()
            Toast.makeText(this, "Map census is still building — try again in a moment.", Toast.LENGTH_SHORT).show()
            return
        }
        val humanKit = Factions.byId(skirmishHumanId) ?: Factions.AMERICA
        val aiKit = Factions.byId(skirmishEnemyId) ?: Factions.GLA
        hideMenu()
        autoPlayAfterLoad = true
        loadMatch(SkirmishChoice(entry, humanKit, aiKit))
    }

    private fun showSelfTestOnly(note: String) {
        val packet = EngineLoader.selfTestPacket()
        packets = listOf(packet)
        packetIndex = 0
        loadReport = note
        playButton.isEnabled = false
        applyCurrentPacket()
    }

    private fun reloadData() = bootShell()

    /** Seconds since [t0], in the load report's one-decimal style. */
    private fun secsSince(t0: Long): String =
        String.format(java.util.Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0)

    /**
     * The live narration both background phases share (owner's device
     * report 2026-10-24: a load sat on one line indefinitely with no
     * way to tell which step it was in — every log line used to be
     * buffered and rendered only at the very end). Now each step is
     * mirrored to the status view as it happens via [lastLoadStep],
     * and a 1-second heartbeat shows the elapsed time next to the
     * current step, so a slow or stuck phase names itself on screen.
     * [loadFinished] or a newer [loadGeneration] stops the chain.
     */
    private fun startNarration(label: String, generation: Int, startedAt: Long) {
        loadFinished = false
        lastLoadStep = "starting"
        statusView.text = "$label 0s — starting"
        val heartbeat = object : Runnable {
            override fun run() {
                if (loadFinished || generation != loadGeneration) return
                val secs = (System.currentTimeMillis() - startedAt) / 1000
                statusView.text = "$label ${secs}s — $lastLoadStep"
                statusView.postDelayed(this, 1000)
            }
        }
        statusView.postDelayed(heartbeat, 1000)
    }

    /**
     * Resolve the two game folders into the one layered archive
     * surface (runs on a background thread): ZH first, the classic
     * folder layered under it — the retail layering. Also records
     * the Community Patch presence for the setup surfaces (slice 21).
     * Returns null when neither folder is reachable, with the reason
     * in the log.
     */
    private fun resolveLayeredSource(log: (String) -> Unit): ArchiveSource? {
        val zh = folderSource(WHICH_ZH, log)
        val classic = folderSource(WHICH_CLASSIC, log)
        val source: ArchiveSource? = when {
            zh != null && classic != null -> LayeredSource(zh, classic)
            zh != null -> zh
            classic != null -> classic
            else -> null
        }
        if (source == null) {
            log("No game folder available — pick the Zero Hour folder (the Classic folder adds the base-game archives).")
        } else {
            // Slice 21: record the data layer for the setup surfaces.
            patchArchivePresent = source.bigNames().any {
                it.equals(IniPatchLayer.ARCHIVE_BASENAME, ignoreCase = true)
            }
        }
        return source
    }

    /**
     * A change fingerprint for a resolved source: the persisted
     * folder picks plus the resolved roots and the archive set. The
     * boot compares it against the previous boot's to decide what a
     * new data layer invalidates (menu assets, a loaded bundle, the
     * map census) — an unchanged source rebuilds nothing.
     */
    private fun sourceKeyOf(source: ArchiveSource): String {
        val names = try {
            source.bigNames()
        } catch (e: Exception) {
            emptyList()
        }
        return listOf(
            zhPath() ?: "", classicPath() ?: "", zhUri() ?: "", classicUri() ?: "",
            hasAllFilesAccess().toString(), source.describe(),
            names.size.toString(), names.hashCode().toString()
        ).joinToString("|")
    }

    /** PLAY is live when a match is loaded OR one can be loaded on demand. */
    private fun refreshPlayEnabled() {
        playButton.isEnabled = GameHolder.bundle != null || bootedSource != null
    }

    /**
     * Slice 25 — BOOT = SHELL ONLY, the old-port pattern. The owner's
     * verdict on the pre-slice-25 builds: he will not wait ~300 s for
     * a menu, "not even the first time" — yet the old single load
     * thread built a WHOLE MATCH (template database, map parse,
     * terrain bake, session) and only then showed the menu, whose
     * assets had been ready since the first seconds. Boot now runs
     * exactly the phases in [ShellFlow.bootPhases], iterated through
     * an exhaustive when so the plan IS the code: resolve the folder
     * sources, build the original menu's assets when the source
     * changed, show the menu. NO match build, NO map census, NO
     * default Tundra preload — a match loads only on demand
     * ([loadMatch]), the census only on first use ([ensureCensus]).
     *
     * The per-phase timings land in the boot report behind a clear
     * "Menu ready in Xs" total, so a pasted status shows what boot
     * actually cost on the device.
     */
    private fun bootShell() {
        if (bootThread?.isAlive == true || loadThread?.isAlive == true) return
        playButton.isEnabled = false
        val generation = ++loadGeneration
        val startedAt = System.currentTimeMillis()
        startNarration("Opening menu…", generation, startedAt)
        bootThread = Thread {
            val lines = mutableListOf<String>()
            val log: (String) -> Unit = { line ->
                synchronized(lines) { lines += line }
                lastLoadStep = line
                // Phase 0: the crash trap carries the last loader
                // step too — if the process dies mid-boot, the
                // report names the step it died in.
                CrashTrap.lastStep = line
            }
            fun fmt(v: Double): String = String.format(java.util.Locale.US, "%.1f", v)
            var source: ArchiveSource? = null
            var sourceChanged = false
            val phaseSecs = LinkedHashMap<ShellFlow.BootPhase, Double>()
            try {
                for (phase in ShellFlow.bootPhases) {
                    val t0 = System.currentTimeMillis()
                    when (phase) {
                        ShellFlow.BootPhase.RESOLVE_SOURCES -> {
                            source = resolveLayeredSource(log)
                            val s = source
                            if (s == null) {
                                // The data layer is gone (folder
                                // removed / access revoked): everything
                                // derived from it goes with it.
                                bootedSource = null
                                bootSourceKey = null
                                GameHolder.bundle = null
                                skirmishMaps = null
                                censusBuiltKey = null
                            } else {
                                val key = sourceKeyOf(s)
                                sourceChanged = key != bootSourceKey
                                bootSourceKey = key
                                bootedSource = s
                                if (sourceChanged) {
                                    // A new data layer invalidates
                                    // everything derived from the old
                                    // one; the menu assets rebuild in
                                    // the next phase, the census on
                                    // first use, a match on demand.
                                    GameHolder.bundle = null
                                    skirmishMaps = null
                                    censusBuiltKey = null
                                }
                            }
                        }
                        ShellFlow.BootPhase.MENU_ASSETS -> {
                            val s = source
                            if (s != null && (menuAssets == null || menuAssetsKey != bootSourceKey)) {
                                // Slice 23: the original GUI's assets —
                                // models built once from the game's own
                                // archives; failure degrades to "menu
                                // unavailable" in the report, never to
                                // a failed boot.
                                menuAssets = try {
                                    GuiMenuAssets.build(s, log)
                                } catch (e: Exception) {
                                    CrashTrap.recordNonFatal(e, "gui menu build")
                                    log("Original menu: FAILED — ${e.message}")
                                    null
                                }
                                menuAssetsKey = bootSourceKey
                            }
                        }
                        ShellFlow.BootPhase.SHOW_MENU -> {
                            // Executed in the UI completion block
                            // below — views live on the main thread.
                            // The phase belongs to the plan so the
                            // boot's contract (shell first, menu last)
                            // is data the tests pin, not a habit.
                        }
                    }
                    val secs = (System.currentTimeMillis() - t0) / 1000.0
                    phaseSecs[phase] = secs
                    if (phase != ShellFlow.BootPhase.SHOW_MENU) {
                        log("Boot phase ${phase.name}: ${fmt(secs)}s")
                    }
                }
                log(
                    if (source != null) {
                        "Menu ready in ${secsSince(startedAt)}s " +
                            "(sources ${fmt(phaseSecs[ShellFlow.BootPhase.RESOLVE_SOURCES] ?: 0.0)}s, " +
                            "menu assets ${fmt(phaseSecs[ShellFlow.BootPhase.MENU_ASSETS] ?: 0.0)}s)"
                    } else {
                        "Boot finished in ${secsSince(startedAt)}s — no game data (self-test only)"
                    }
                )
            } catch (e: Exception) {
                CrashTrap.recordNonFatal(e, "boot thread")
                synchronized(lines) { lines += "Boot failed: ${e.message}" }
            }
            val report = synchronized(lines) { lines.joinToString("\n") }
            val finalSource = source
            val changed = sourceChanged
            runOnUiThread {
                if (generation != loadGeneration) return@runOnUiThread
                loadFinished = true
                loadReport = report
                if (finalSource == null) {
                    packets = listOf(EngineLoader.selfTestPacket())
                    packetIndex = 0
                    playButton.isEnabled = false
                    applyCurrentPacket()
                } else {
                    if (changed || packets.isEmpty()) {
                        // The shell's viewer starts on the self-test
                        // packet; a match's scene packet replaces it
                        // when a match is loaded on demand.
                        packets = listOf(EngineLoader.selfTestPacket())
                        packetIndex = 0
                        applyCurrentPacket()
                    } else {
                        refreshStatusText()
                    }
                    refreshPlayEnabled()
                    // ShellFlow.BootPhase.SHOW_MENU, on the main
                    // thread: the original menu is the front screen
                    // from here — the shell stays one Back-press away.
                    if (menuAssets != null) showMenu()
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * Slice 25 — the ON-DEMAND match load, entered only from an
     * explicit Play / START: [choice] null loads the quick pre-built
     * Tundra match (the shell's Play button), a [SkirmishChoice]
     * loads a from-scratch skirmish on the chosen map/factions (the
     * original menu's START, the shell's setup dialog). This is the
     * ONLY path that calls EngineLoader.loadMatch / loadSkirmish —
     * the boot never does. The source is the one the boot resolved;
     * if the boot never landed one, it is resolved here as a
     * fallback. The Radar Van packet and the audio layer trail the
     * match (slices 13/19) — behind the match phase, never the boot.
     */
    private fun loadMatch(choice: SkirmishChoice?) {
        if (loadThread?.isAlive == true || bootThread?.isAlive == true) return
        playButton.isEnabled = false
        val extractDir = File(filesDir, "ini-extract")
        val generation = ++loadGeneration
        val startedAt = System.currentTimeMillis()
        startNarration("Loading game data…", generation, startedAt)
        loadThread = Thread {
            val lines = mutableListOf<String>()
            val log: (String) -> Unit = { line ->
                synchronized(lines) { lines += line }
                lastLoadStep = line
                // Phase 0: the crash trap carries the last loader
                // step too — if the process dies mid-load, the
                // report names the step it died in.
                CrashTrap.lastStep = line
            }
            var loaded: List<RenderPacket> = emptyList()
            var game: GameBundle? = null
            var matchSource: ArchiveSource? = null
            try {
                val source = bootedSource ?: resolveLayeredSource(log)
                if (source != null) {
                    matchSource = source
                    // Slice 13, "match first": ONE pass builds the shared
                    // pieces and derives both the playable bundle and the
                    // map viewer packet (the static scene comes from
                    // the disk cache when the game files are unchanged).
                    // PLAY goes live the moment this returns; the Radar
                    // Van packet (viewer-only) trails in the background.
                    val result = if (choice != null) {
                        EngineLoader.loadSkirmish(
                            source, File(filesDir, "scene-cache"),
                            choice.mapEntry, choice.humanKit, choice.aiKit, log
                        )
                    } else {
                        EngineLoader.loadMatch(
                            source, File(filesDir, "scene-cache"), log
                        )
                    }
                    game = result.bundle
                    loaded = listOfNotNull(result.scenePacket)
                    log(
                        if (game != null) {
                            "Ready to play in ${secsSince(startedAt)}s (cache: ${if (result.cacheHit) "hit" else "miss"})"
                        } else {
                            "Load finished in ${secsSince(startedAt)}s — match unavailable (cache: ${if (result.cacheHit) "hit" else "miss"})"
                        }
                    )
                }
            } catch (e: Exception) {
                CrashTrap.recordNonFatal(e, "match load thread")
                synchronized(lines) { lines += "Load failed: ${e.message}" }
            }
            GameHolder.bundle = game
            val all = loaded + EngineLoader.selfTestPacket()
            val report = synchronized(lines) { lines.joinToString("\n") }
            val src = matchSource
            runOnUiThread {
                loadFinished = true
                packets = all
                packetIndex = 0
                loadReport = report
                refreshPlayEnabled()
                applyCurrentPacket()
                // A load the menu's START requested (or Play with
                // nothing loaded) goes straight into the match.
                if (autoPlayAfterLoad) {
                    autoPlayAfterLoad = false
                    if (game != null) {
                        startActivity(Intent(this@MainActivity, GameActivity::class.java))
                    }
                }
                // Off the critical path: the van joins the View cycle
                // whenever it lands (see startRadarVanLoad).
                src?.let { startRadarVanLoad(it, generation) }
                // Slice 19: audio too is off the critical path — the
                // resolver build (streamed archives + the INI audio
                // layer) lands whenever it lands; a match that starts
                // before it joins the audio at its next drain once
                // GameAudioHolder is ready (see GameActivity).
                val g = game
                if (g != null && src != null) {
                    startAudioLoad(src, extractDir, g.session.human.faction, generation)
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * Slice 25 — the map census, LAZY ([ShellFlow.LazyPhase]): built
     * only when a surface that needs it first opens — the original
     * skirmish screen or the shell's setup dialog — never at boot
     * and never as part of a match load, so it can never delay "Menu
     * ready". Until it lands, both surfaces show their "still
     * building" state (the skirmish screen's map controls stay in
     * their disabled look — see [refreshMenuChrome]). The build
     * itself (slice 18) reuses the cached TSV whenever MapsZH.big is
     * unchanged, so a repeat open is a fingerprint check, not a
     * re-parse. Its report lines append to the pinned load report,
     * like the van's and audio's.
     */
    private fun ensureCensus() {
        val source = bootedSource ?: return
        val key = bootSourceKey ?: return
        if (censusBuiltKey == key && skirmishMaps != null) return
        if (censusThread?.isAlive == true && censusRunningKey == key) return
        censusRunningKey = key
        val generation = loadGeneration
        censusThread = Thread {
            val lines = mutableListOf<String>()
            val log: (String) -> Unit = { line -> synchronized(lines) { lines += line } }
            try {
                buildCensus(source, log)
                censusBuiltKey = key
            } catch (e: Exception) {
                CrashTrap.recordNonFatal(e, "map census background build")
                log("Map census: FAILED — ${e.message}")
            }
            runOnUiThread {
                if (generation != loadGeneration) return@runOnUiThread
                val extra = synchronized(lines) { lines.joinToString("\n") }
                if (extra.isNotEmpty()) {
                    loadReport = if (loadReport.isEmpty()) extra else loadReport + "\n" + extra
                    refreshStatusText()
                }
                // If the original skirmish screen is up, its map
                // controls light up the moment the census lands.
                val view = menuView
                if (view != null && view.visibility == View.VISIBLE &&
                    view.screen == GuiMenuView.Screen.SKIRMISH
                ) {
                    refreshMenuChrome()
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * Slice 13: the Radar Van is viewer-only decoration, so it loads in
     * the background AFTER the match is ready — PLAY never waits for
     * it. On completion its packet joins the View cycle and its report
     * lines are appended to the (pinned) load report. A completion from
     * a superseded load (the user re-picked a folder meanwhile) is
     * dropped by the generation check.
     */
    private fun startRadarVanLoad(source: ArchiveSource, generation: Int) {
        Thread {
            val vanLines = mutableListOf<String>()
            val vlog: (String) -> Unit = { line -> synchronized(vanLines) { vanLines += line } }
            val van = try {
                EngineLoader.loadRadarVan(source, vlog)
            } catch (e: Exception) {
                CrashTrap.recordNonFatal(e, "radar van background load")
                vlog("Radar Van: FAILED — ${e.message}")
                null
            }
            runOnUiThread {
                if (generation != loadGeneration) return@runOnUiThread
                if (van != null) packets = packets + van
                val extra = synchronized(vanLines) { vanLines.joinToString("\n") }
                if (extra.isNotEmpty()) {
                    loadReport = if (loadReport.isEmpty()) extra else loadReport + "\n" + extra
                }
                if (van != null || extra.isNotEmpty()) refreshStatusText()
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * Slice 19: build the in-game audio layer in the background,
     * after the match is ready (same pattern as the Radar Van): open
     * the seven audio archives through the layered source (streamed
     * on the files route, in-memory on SAF), parse the INI audio
     * layer from the extract dir (slice 26: populated on THIS thread
     * via EngineLoader.populateIniExtract — the match load parses
     * its templates straight from the archive and no longer
     * extracts), and resolve the human faction's music track. The result lands
     * in [GameAudioHolder]; failure or absence is reported and the
     * game simply plays silent — audio never gates PLAY.
     *
     * Device-vs-probe honesty: the extract dir holds INIZH's INI
     * only, so definitions that live solely in the base game's
     * Default-layer INI files are absent here (the JVM probe's
     * extract merges both layers). The ZH layer carries the
     * definitions the match actually references, and every cue still
     * resolves against the real archives at play time.
     */
    private fun startAudioLoad(
        source: ArchiveSource,
        extractDir: File,
        humanFaction: String?,
        generation: Int
    ) {
        Thread {
            val aLines = mutableListOf<String>()
            val alog: (String) -> Unit = { line -> synchronized(aLines) { aLines += line } }
            try {
                val names = listOf(
                    "AudioZH.big", "AudioEnglishZH.big", "SpeechZH.big", "SpeechEnglishZH.big",
                    "Audio.big", "AudioEnglish.big", "Speech.big", "SpeechEnglish.big", "Music.big"
                )
                val pairs = ArrayList<Pair<String, BigSource>>()
                for (n in names) {
                    try {
                        source.openArchive(n)?.let { pairs += n to it }
                    } catch (e: Exception) {
                        alog("Audio: $n failed to open (${e.message})")
                    }
                }
                EngineLoader.populateIniExtract(source, extractDir)
                val iniCount = extractDir.listFiles { f ->
                    f.name.endsWith(".ini", ignoreCase = true)
                }?.size ?: 0
                when {
                    pairs.isEmpty() ->
                        alog("Audio: UNAVAILABLE — no audio archives in either folder")
                    iniCount < 10 ->
                        alog("Audio: UNAVAILABLE — INI extract missing ($iniCount files)")
                    else -> {
                        val audioData = AudioData.load(extractDir)
                        val index = ArchiveIndex.ofSources(pairs)
                        val resolver = AudioResolver(audioData, index)
                        val cov = resolver.coverage()
                        // The faction game tracks from Music.ini
                        // (Track1 = USA_09, Track2 = GLA_09,
                        // Track3 = CHI_09), resolved like any other
                        // track — no hard-coded file names.
                        val trackName = when (humanFaction) {
                            "America" -> "Track1"
                            "GLA" -> "Track2"
                            "China" -> "Track3"
                            else -> null
                        }
                        var musicFile: String? = null
                        var musicEntry: String? = null
                        if (trackName != null) {
                            val r = resolver.resolveMusic(trackName)
                            if (r != null && r.second != null) {
                                musicFile = r.first
                                musicEntry = r.second!!.entry
                            }
                        }
                        val byArchive = pairs.associate { it.first.lowercase() to it.second }
                        val clipBytes = object : ClipBytes {
                            override fun bytesFor(cue: AudioCue): ByteArray? = try {
                                byArchive[cue.archive.lowercase()]?.extract(cue.entry)
                            } catch (e: Exception) {
                                null
                            }

                            override fun bytesForEntry(archive: String, entry: String): ByteArray? = try {
                                byArchive[archive.lowercase()]?.extract(entry)
                            } catch (e: Exception) {
                                null
                            }
                        }
                        GameAudioHolder.install(
                            resolver, clipBytes, musicFile, musicEntry, pairs.map { it.second }
                        )
                        alog(
                            "Audio: READY — ${pairs.size} archives, " +
                                "${cov.referencedResolved}/${cov.referencedNames} referenced events resolve" +
                                (if (musicFile != null) ", music $musicFile" else ", no music track resolved")
                        )
                    }
                }
            } catch (e: Exception) {
                CrashTrap.recordNonFatal(e, "audio background load")
                alog("Audio: FAILED — ${e.message}")
            }
            runOnUiThread {
                if (generation != loadGeneration) return@runOnUiThread
                val extra = synchronized(aLines) { aLines.joinToString("\n") }
                if (extra.isNotEmpty()) {
                    loadReport = if (loadReport.isEmpty()) extra else loadReport + "\n" + extra
                    refreshStatusText()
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
        refreshStatusText()
    }

    /** Rebuild the status text: current packet detail + the pinned load report. */
    private fun refreshStatusText() {
        val packet = packets.getOrNull(packetIndex) ?: return
        // The load report stays under the view detail permanently — the
        // View button can no longer erase a failure's reason.
        statusView.text = buildString {
            append(packet.label).append('\n').append(packet.detail)
            if (loadReport.isNotEmpty()) {
                append("\n———\n").append(loadReport)
            }
        }
    }

    companion object {
        private const val WHICH_ZH = 0
        private const val WHICH_CLASSIC = 1

        /** Archives that mark a folder as the Zero Hour data root. */
        private val ZH_MARKERS = setOf("inizh.big", "mapszh.big", "w3dzh.big", "textureszh.big")

        /** Archives that mark a folder as the classic (base Generals) data root. */
        private val CLASSIC_MARKERS = setOf("w3d.big", "textures.big", "terrain.big", "maps.big", "ini.big")

        /**
         * The owner's on-device layout (stated 2026-10-24): Zero Hour
         * files in the Steam Edition folder itself; the classic
         * base-game files in its ZH_Generals subfolder. The pickers
         * and the loader default to these paths when they exist.
         */
        private const val DEFAULT_ZH_DIR =
            "/storage/emulated/0/Generals/Command and Conquer Generals Zero Hour Steam Edition"
        private const val DEFAULT_CLASSIC_DIR =
            "/storage/emulated/0/Generals/Command and Conquer Generals Zero Hour Steam Edition/ZH_Generals"

        private const val PREFS = "zh-kotlin"
        private const val KEY_ZH_PATH = "zh_path"
        private const val KEY_CLASSIC_PATH = "classic_path"
        private const val KEY_ZH_URI = "zh_uri"
        private const val KEY_CLASSIC_URI = "classic_uri"
        // Pre-slice-12 single-folder keys — read as the ZH folder for migration.
        private const val KEY_FS_PATH = "fs_path"
        private const val KEY_TREE_URI = "tree_uri"
        private const val REQ_TREE_ZH = 9001
        private const val REQ_TREE_CLASSIC = 9003
        private const val REQ_READ_PERM = 9002
    }
}
