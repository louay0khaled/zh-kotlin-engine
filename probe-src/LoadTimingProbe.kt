package probe

import zhe.big.BigSource
import zhe.big.StreamedBigArchive
import zhe.dds.DdsImage
import zhe.game.Factions
import zhe.game.GameSession
import zhe.gui.GuiImageResolver
import zhe.gui.GuiMenuModel
import zhe.gui.GuiStringTable
import zhe.gui.MappedImages
import zhe.gui.WndParser
import zhe.map.MapCensus
import zhe.map.TgaImage
import zhe.map.ZhMap
import zhe.render3d.SceneBuilder
import zhe.render3d.SceneCache
import zhe.render3d.TemplateModels
import zhe.render3d.TerrainBaker
import zhe.render3d.TerrainHeightfield
import zhe.render3d.TerrainTextureSet
import zhe.render3d.TextureLibrary
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.buildModelRenderData
import zhe.sim.IniPatchLayer
import zhe.sim.TemplateStore
import zhe.sim.PassabilityGrid
import zhe.sim.SimWorld
import zhe.sim.TemplateDb
import java.io.File

/**
 * Slice 26 load-path timing probe: replays the app's user-visible load
 * sequence on the JVM over the real retail archives, timing every phase
 * the phone's load report names, in the phone's own order:
 *
 *   boot   — folder walks + streamed archive opens, then the slice-23
 *            menu assets (MappedImage layers, texture index, generals.csf,
 *            the two .wnd screens, first-draw texture decodes);
 *   census — the lazy map census (full parse cold; TSV cache warm);
 *   match  — template layer (TemplateStore fingerprint + binary load,
 *            or Community Patch parse + archive-bytes TemplateDb /
 *            TemplateModels on a miss), map parse, terrain bake,
 *            scene build / scene-cache load,
 *            session build, and the starting templates' model resolution.
 *
 * The Android-only classes (EngineLoader / MainActivity / GuiMenuAssets)
 * cannot run on the JVM; every step below calls the same engine classes
 * with the same arguments those classes use, over StreamedBigArchive —
 * the phone's direct-file route. The scene is Tournament Tundra, the
 * quick-match default.
 *
 * Modes: `cold` starts from an empty work dir (no extracted INIs, no
 * scene cache), `warm` reuses the work dir a cold run populated (the
 * second-launch state). Phase A (pre-fix) timed a second in-process
 * TemplateDb load as P4.templateDbRepeat — what a second match paid
 * before slice 26. The fixed probe mirrors the new EngineLoader flow:
 * the template layer goes through TemplateStore (fingerprint →
 * binary-cache load → full parse only on a miss), and
 * P4.repeatRetained times the second match's reuse check.
 *
 * Output: `PHASE\t<name>\t<ms>` lines for the runner to median, plus
 * `INFO\t...` evidence lines (counts, cache verdicts).
 *
 * Args: <cold|warm> <workDir> <userFilesDir> <dataDir>
 */
private fun phase(name: String, t0: Long) {
    println("PHASE\t$name\t${"%.1f".format((System.nanoTime() - t0) / 1e6)}")
}

private fun info(msg: String) = println("INFO\t$msg")

private fun now() = System.nanoTime()

fun main(args: Array<String>) {
    require(args.size == 4) { "usage: LoadTimingProbe <cold|warm> <workDir> <userFilesDir> <dataDir>" }
    val mode = args[0]
    val workDir = File(args[1])
    val userFiles = File(args[2])
    val dataDir = File(args[3])
    val cacheDir = File(workDir, "cache").apply { mkdirs() }
    val totalT0 = now()

    // ---- layered source (the phone's ZH-over-Classic rule) ---------------
    // Canonical name -> file. The owner's uploads carry hashed suffixes;
    // data/ holds the classic set under retail names.
    val zhFiles = mapOf(
        "MapsZH.big" to File(userFiles, "MapsZH_2_7444.big"),
        "INIZH.big" to File(userFiles, "INIZH_0_awf8.big"),
        "W3DZH.big" to File(userFiles, "W3DZH.big"),
        "W3DEnglishZH.big" to File(userFiles, "W3DEnglishZH.big")
    )
    val classicNames = listOf(
        "Ini.big", "Maps.big", "W3D.big", "Textures.big", "Terrain.big",
        "TexturesZH.big", "TerrainZH.big", "WindowZH.big"
    )
    val classicFiles = classicNames.associateWith { File(dataDir, it) }
    val patchFile = File(dataDir, IniPatchLayer.ARCHIVE_BASENAME)

    fun fileOf(name: String): File? =
        zhFiles[name]?.takeIf { it.isFile } ?: classicFiles[name]?.takeIf { it.isFile }

    val arcCache = HashMap<String, StreamedBigArchive?>()
    fun arc(name: String): StreamedBigArchive? =
        arcCache.getOrPut(name) { fileOf(name)?.let { StreamedBigArchive(it) } }

    // ================= P1: source resolution + archive opens ==============
    var t = now()
    var walked = 0
    fun walk(dir: File, depth: Int) {
        if (depth > 5) return
        val children = dir.listFiles() ?: return
        for (c in children) {
            walked++
            if (c.isDirectory && !c.name.startsWith(".")) walk(c, depth + 1)
        }
    }
    walk(userFiles, 0)
    walk(dataDir, 0)
    phase("P1.walk", t)
    info("walked $walked entries across the two source folders")

    t = now()
    val openSet = listOf(
        "WindowZH.big", "Ini.big", "INIZH.big", "TexturesZH.big", "Textures.big",
        "W3DZH.big", "W3D.big", "W3DEnglishZH.big", "MapsZH.big", "TerrainZH.big", "Terrain.big"
    )
    var entries = 0
    for (n in openSet) arc(n)?.let { entries += it.entries.size }
    val patchArc = if (patchFile.isFile) StreamedBigArchive(patchFile) else null
    if (patchArc != null) entries += patchArc.entries.size
    phase("P1.openArchives", t)
    info("opened ${openSet.size + if (patchArc != null) 1 else 0} archives, $entries index entries")

    // ================= P2: menu assets (GuiMenuAssets.build mirror) =======
    val windowBig = arc("WindowZH.big")!!
    t = now()
    val mapped = MappedImages()
    for (arcName in listOf("Ini.big", "INIZH.big")) {
        val a = arc(arcName) ?: continue
        for (e in a.entries) {
            if (!e.name.lowercase().replace('/', '\\').contains("data\\ini\\mappedimages\\")) continue
            mapped.loadLayer(String(a.extract(e), Charsets.ISO_8859_1))
        }
    }
    phase("P2.mappedImages", t)
    info("MappedImage definitions: ${mapped.size}")

    t = now()
    val textureIndex = LinkedHashMap<String, String>()
    val textureSourceByEntry = HashMap<String, BigSource>()
    for (arcName in listOf("WindowZH.big", "TexturesZH.big", "Textures.big", "W3DZH.big")) {
        val a = arc(arcName) ?: continue
        for (e in a.entries) {
            val base = e.name.replace('\\', '/').substringAfterLast('/').lowercase()
            if (textureIndex.putIfAbsent(base, e.name) == null) textureSourceByEntry[e.name] = a
        }
    }
    phase("P2.textureIndex", t)
    info("texture index: ${textureIndex.size} basenames")
    val resolver = GuiImageResolver(mapped, textureIndex)

    t = now()
    var strings: GuiStringTable? = null
    for (arcName in listOf("W3DEnglishZH.big", "EnglishZH.big", "W3DEnglish.big", "English.big")) {
        if (strings != null) break
        val a = arc(arcName) ?: continue
        val e = a.entries.firstOrNull { it.name.lowercase().endsWith("generals.csf") } ?: continue
        strings = GuiStringTable.parseCsf(a.extract(e))
    }
    phase("P2.csf", t)
    info("CSF labels: ${strings?.size}")

    t = now()
    fun loadScreen(entryName: String): GuiMenuModel {
        val bytes = windowBig.extract(entryName)!!
        val file = WndParser.parseBytes(bytes, entryName)
        return GuiMenuModel.build(file, entryName, strings, resolver)
    }
    val mainMenu = loadScreen("Window\\Menus\\MainMenu.wnd")
    val skirmishMenu = loadScreen("Window\\Menus\\SkirmishGameOptionsMenu.wnd")
    phase("P2.wndModels", t)
    info(
        "screens: MainMenu ${mainMenu.controls.size} controls " +
            "(${mainMenu.imagesResolved}/${mainMenu.imagesTotal} images), " +
            "Skirmish ${skirmishMenu.controls.size} controls " +
            "(${skirmishMenu.imagesResolved}/${skirmishMenu.imagesTotal} images)"
    )

    // First-draw decode of every distinct resolved texture of both screens.
    t = now()
    val distinctEntries = LinkedHashSet<String>()
    for (m in listOf(mainMenu, skirmishMenu)) {
        for (c in m.controls) {
            for (layer in c.layersEnabled + c.layersDisabled + c.layersHilite) {
                layer.resolution?.takeIf { it.resolved }?.textureEntry?.let { distinctEntries += it }
            }
        }
    }
    var decodedPx = 0L
    var decoded = 0
    for (entryName in distinctEntries) {
        val src = textureSourceByEntry[entryName] ?: continue
        val bytes = src.extract(entryName) ?: continue
        if (entryName.lowercase().endsWith(".tga")) {
            val img = TgaImage.parse(bytes)
            decodedPx += img.width.toLong() * img.height; decoded++
        } else if (entryName.lowercase().endsWith(".dds")) {
            val img = DdsImage.decode(bytes)
            decodedPx += img.width.toLong() * img.height; decoded++
        }
    }
    phase("P2.textureDecode", t)
    info("menu textures decoded: $decoded of ${distinctEntries.size} distinct entries, $decodedPx px")

    // ================= P3: map census =====================================
    val mapsArc = arc("MapsZH.big")!!
    if (mode == "warm") {
        t = now()
        val fp = SceneCache.sourceFingerprint(listOf("MapsZH.big" to mapsArc))
        val tsvFile = File(workDir, "map-census.tsv")
        val infos = if (tsvFile.isFile) MapCensus.fromTsv(tsvFile.readText()) else emptyList()
        phase("P3.censusTsv", t)
        info("census TSV: ${infos.size} maps, ${infos.count { it.isSkirmish }} skirmish (fingerprint ${fp.take(12)}…)")
    } else {
        t = now()
        val result = MapCensus.census(mapsArc)
        File(workDir, "map-census.tsv").writeText(MapCensus.toTsv(result.infos))
        phase("P3.censusFull", t)
        info(
            "census full: ${result.infos.size} maps parsed, " +
                "${result.infos.count { it.isSkirmish }} skirmish, ${result.failures.size} failures"
        )
    }

    // ================= P4: template layer (TemplateStore / archive parse) ==
    // Slice 26 flow, mirroring EngineLoader.templates(): fingerprint
    // over the archive entry tables, then the TemplateStore binary
    // entry; on a miss the patch layer parses from its archive and
    // the INI corpus parses directly from the INIZH archive's bytes
    // (old-port adoption 3 — no extract-to-disk step exists in the
    // load path anymore; the extract dir survives only as the audio
    // layer's feed, populated on the audio thread).
    val inizhArc = arc("INIZH.big")!!
    t = now()
    val templateFingerprint = TemplateStore.fingerprint(inizhArc, patchArc)
    phase("P4.templateFingerprint", t)

    val storeFile = File(cacheDir, "templates.bin")
    var patch: IniPatchLayer? = null
    val db: TemplateDb
    val models: TemplateModels
    t = now()
    val restored = TemplateStore.load(storeFile, templateFingerprint)
    phase("P4.templateStoreLoad", t)
    if (restored != null) {
        info("template store: HIT — patch parse + TemplateDb + TemplateModels skipped")
        db = restored.db
        models = restored.models
        info(
            "patch layer (from store): ${restored.patchTotalIniEntries} INI entries, " +
                "${restored.patchConsumedIniEntries} consumed"
        )
    } else {
        info("template store: MISS — full parse")
        t = now()
        patch = patchArc?.let { IniPatchLayer.fromArchive(it) }
        phase("P4.patchLayer", t)
        info("patch layer: ${patch?.totalIniEntries} INI entries, ${patch?.consumedIniEntries} consumed")

        t = now()
        db = TemplateDb.loadFromArchive(inizhArc, patch)
        phase("P4.templateDb", t)

        t = now()
        models = TemplateModels.loadFromArchive(inizhArc, patch?.patchObjectDocs ?: emptyList())
        phase("P4.templateModels", t)

        t = now()
        TemplateStore.save(
            storeFile, templateFingerprint,
            TemplateStore.Loaded(db, models, patch?.totalIniEntries ?: 0, patch?.consumedIniEntries ?: 0)
        )
        phase("P4.templateStoreSave", t)
    }
    info(
        "TemplateDb: ${db.objects.size} objects, ${db.weapons.size} weapons, " +
            "${db.armors.size} armors, ${db.locomotors.size} locomotors"
    )
    info("TemplateModels: ${models.families.size} families")

    // The second match of a session reuses the retained layer: its
    // whole cost is the fingerprint recompute + key comparison (the
    // pre-fix P4.templateDbRepeat re-parse no longer exists).
    t = now()
    val repeatFingerprint = TemplateStore.fingerprint(inizhArc, patchArc)
    val retainedHit = repeatFingerprint == templateFingerprint
    phase("P4.repeatRetained", t)
    info("second-match template reuse: retained hit = $retainedHit")

    // ================= P5: map + scene (Tournament Tundra) ================
    val libraries = listOfNotNull(
        arc("TexturesZH.big")?.let { TextureLibrary(it) },
        arc("Textures.big")?.let { TextureLibrary(it) }
    )
    val w3dList = listOfNotNull(arc("W3DZH.big"), arc("W3D.big"))

    t = now()
    val fingerprint = SceneCache.sourceFingerprint(
        listOf(
            "MapsZH.big", "INIZH.big", "W3DZH.big", "W3D.big",
            "TexturesZH.big", "Textures.big", "TerrainZH.big", "Terrain.big"
        ).mapNotNull { n -> arc(n)?.let { a -> n to a } } +
            listOfNotNull(patchArc?.let { a -> IniPatchLayer.ARCHIVE_BASENAME to a })
    )
    phase("P5.fingerprint", t)

    t = now()
    val mapEntry = mapsArc.entries.first {
        it.name.replace('/', '\\').substringAfterLast('\\').equals("Tournament Tundra.map", ignoreCase = true)
    }
    val map = ZhMap.parse(mapsArc.extract(mapEntry))
    val heightfield = TerrainHeightfield.fromHeightMap(map.heightMap!!)
    phase("P5.mapParse", t)
    info("map: ${map.heightMap!!.width}x${map.heightMap!!.height}, ${map.objects.size} placed objects")

    val cacheFile = File(cacheDir, SceneCache.fileNameForMap("Tournament Tundra.map"))
    var sceneTris: List<zhe.render3d.RenderTri>? = null
    if (mode == "warm") {
        t = now()
        val cached = SceneCache.load(cacheFile, fingerprint)
        phase("P5.sceneCacheLoad", t)
        info("scene cache warm: ${if (cached != null) "HIT — ${cached.triangles.size} triangles" else "MISS"}")
        if (cached != null) sceneTris = cached.triangles
    }
    if (sceneTris == null) {
        val texArcs = listOfNotNull(arc("TexturesZH.big"), arc("TerrainZH.big"), arc("Terrain.big"))
        t = now()
        val texSet = TerrainTextureSet(texArcs, inizhArc)
        phase("P5.texSet", t)

        t = now()
        val bake = TerrainBaker.bake(map.blendTile!!, texSet, pixelsPerCell = 4, gutter = 1)
        val terrainTris = heightfield.buildTriangles(bake.atlas, bake.pixelsPerCell, bake.gutter)
        phase("P5.bake", t)
        info("bake: atlas ${bake.atlas.width}x${bake.atlas.height}, terrain tris ${terrainTris.size}")

        t = now()
        val scene = SceneBuilder.build(map, heightfield, terrainTris, models, w3dList, libraries)
        phase("P5.sceneBuild", t)
        info("scene: ${scene.triangles.size} tris total, ${scene.placed.size} placed")
        sceneTris = scene.triangles

        t = now()
        SceneCache.save(
            cacheFile, fingerprint,
            SceneCache.Data(scene.triangles, scene.terrainTriangleCount, scene.placed.size)
        )
        phase("P5.sceneCacheSave", t)
        info("scene cache written: ${cacheFile.length() / 1_000_000} MB")

        t = now()
        val reloaded = SceneCache.load(cacheFile, fingerprint)
        phase("P5.sceneCacheLoadAfterSave", t)
        info("scene cache reload: ${if (reloaded != null) "HIT — ${reloaded.triangles.size} triangles" else "MISS"}")
    }

    // ================= P6: match build + start assets =====================
    t = now()
    val world = SimWorld(map)
    val grid = PassabilityGrid.fromMap(world, db)
    phase("P6.worldGrid", t)

    t = now()
    val session = GameSession(
        db, world, grid,
        humanKit = Factions.AMERICA, aiKit = Factions.GLA,
        powerEnabled = true, aiSuperweapon = true,
        aiResearchList = Factions.GLA.researchList
    )
    phase("P6.session", t)
    info("session built: ${session.javaClass.simpleName}")

    t = now()
    val startTemplates = listOf(
        Factions.AMERICA.commandCenterTemplate, Factions.AMERICA.builderTemplate,
        Factions.AMERICA.supplyTemplate,
        Factions.GLA.commandCenterTemplate, Factions.GLA.builderTemplate,
        Factions.GLA.supplyTemplate
    ).distinct()
    var resolvedModels = 0
    var modelTris = 0
    for (name in startTemplates) {
        val ref = models.baseModelOf(name) ?: continue
        val found = w3dList.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, ref.modelName) } ?: continue
        val model = W3dGeometryExtractor.extract(found.first, found.second)
        val data = buildModelRenderData(model, libraries, ref.treeTextureName)
        if (data.completeMeshCount > 0) {
            resolvedModels++
            modelTris += data.trisModelSpace.size
        }
    }
    phase("P6.startAssets", t)
    info("start assets: $resolvedModels/${startTemplates.size} templates resolved, $modelTris tris")

    phase("TOTAL", totalT0)
    info("mode=$mode workDir=$workDir")
}
