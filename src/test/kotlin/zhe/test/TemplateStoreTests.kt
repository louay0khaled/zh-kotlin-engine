package zhe.test

import zhe.big.BigArchive
import zhe.render3d.TemplateModels
import zhe.sim.IniPatchLayer
import zhe.sim.TemplateDb
import zhe.sim.TemplateStore
import java.io.File
import java.nio.file.Files

/**
 * Slice 26: the TemplateStore binary cache must restore a template
 * layer CONTENT-IDENTICAL to a fresh INI parse — the whole point of
 * the cache is that skipping the parse changes nothing. Proven on the
 * real retail corpus in both configurations (retail-only and with
 * the Community Patch layer), comparing every serialized field group:
 * the four template tables, the GameData scalars + notes, both
 * graphs, the research graph, and the model-resolution maps
 * (compared through the public resolution surface, since
 * TemplateModelRef has no structural equality).
 * Guarded on the real data being present, like the scene tests.
 */
fun testTemplateStore() {
    // $HOME, not user.home: in this sandbox the JVM's user.home is the
    // passwd home (/root) while the workspace hangs off $HOME (the
    // SceneTests/Render3dTests convention).
    val home = System.getenv("HOME") ?: System.getProperty("user.home")
    val inizhFile = File(home, "workspace/user/files/INIZH_0_awf8.big")
    val patchFile = File("data/500_900_CommunityPatch_CoreINI.big")
    val extractDir = File("out/extract")
    if (!inizhFile.exists() || !extractDir.exists()) return

    val inizh = BigArchive.parse(inizhFile.readBytes())

    fun compareAll(label: String, fresh: TemplateStore.Loaded, restored: TemplateStore.Loaded) {
        val a = fresh.db
        val b = restored.db
        Check.eq("$label objects identical", a.objects, b.objects)
        Check.eq("$label weapons identical", a.weapons, b.weapons)
        Check.eq("$label armors identical", a.armors, b.armors)
        Check.eq("$label locomotors identical", a.locomotors, b.locomotors)
        Check.eq("$label notes identical", a.notes, b.notes)
        Check.eq("$label defaultStartingCash", a.defaultStartingCash, b.defaultStartingCash)
        Check.eq("$label valuePerSupplyBox", a.valuePerSupplyBox, b.valuePerSupplyBox)
        Check.eq(
            "$label low-energy scalars",
            listOf(
                a.minLowEnergyProductionSpeedTenThousandths,
                a.maxLowEnergyProductionSpeedTenThousandths,
                a.lowEnergyPenaltyModifierTenThousandths
            ),
            listOf(
                b.minLowEnergyProductionSpeedTenThousandths,
                b.maxLowEnergyProductionSpeedTenThousandths,
                b.lowEnergyPenaltyModifierTenThousandths
            )
        )
        Check.eq(
            "$label GameData longs",
            listOf(
                a.buildSpeedMilli, a.minDistFromEdgeOfMapForBuildMilli,
                a.allowedHeightVariationForBuildingMilli, a.supplyBuildBorderMilli
            ),
            listOf(
                b.buildSpeedMilli, b.minDistFromEdgeOfMapForBuildMilli,
                b.allowedHeightVariationForBuildingMilli, b.supplyBuildBorderMilli
            )
        )
        Check.eq("$label productions productsByFactory", a.productions.productsByFactory, b.productions.productsByFactory)
        Check.eq("$label productions factoriesByProduct", a.productions.factoriesByProduct, b.productions.factoriesByProduct)
        Check.eq("$label constructions structuresByBuilder", a.constructions.structuresByBuilder, b.constructions.structuresByBuilder)
        Check.eq("$label constructions buildersByStructure", a.constructions.buildersByStructure, b.constructions.buildersByStructure)
        Check.eq("$label research upgrades", a.research.upgrades, b.research.upgrades)
        Check.eq("$label research contentsBySet", a.research.contentsBySet, b.research.contentsBySet)
        Check.eq("$label research swapsByObject", a.research.swapsByObject, b.research.swapsByObject)
        Check.eq("$label research baseSetByObject", a.research.baseSetByObject, b.research.baseSetByObject)
        Check.eq("$label sciences identical", a.sciences, b.sciences)
        Check.eq("$label specialPowers identical", a.specialPowers, b.specialPowers)
        Check.eq("$label sellPercentage", a.sellPercentageTenThousandths, b.sellPercentageTenThousandths)
        Check.eq("$label patch counts", fresh.patchTotalIniEntries to fresh.patchConsumedIniEntries,
            restored.patchTotalIniEntries to restored.patchConsumedIniEntries)

        val ma = fresh.models
        val mb = restored.models
        Check.eq("$label models families", ma.families, mb.families)
        var modelsMismatch: String? = null
        for (key in ma.families.keys) {
            val ra = ma.baseModelOf(key)
            val rb = mb.baseModelOf(key)
            val same = (ra == null && rb == null) ||
                (ra != null && rb != null && ra.modelName == rb.modelName &&
                    ra.via == rb.via && ra.treeTextureName == rb.treeTextureName)
            if (!same || ma.familyOf(key) != mb.familyOf(key) ||
                ma.firstDrawClassOf(key) != mb.firstDrawClassOf(key)
            ) {
                modelsMismatch = key
                break
            }
        }
        Check.eq("$label models resolution identical (first mismatch key)", null, modelsMismatch)
    }

    fun roundTrip(label: String, loaded: TemplateStore.Loaded, fingerprint: String) {
        val dir = Files.createTempDirectory("zhts-test").toFile()
        try {
            val file = File(dir, "templates.bin")
            TemplateStore.save(file, fingerprint, loaded)
            val restored = TemplateStore.load(file, fingerprint)
            Check.isTrue("$label cache restores", restored != null)
            if (restored != null) compareAll(label, loaded, restored)
            Check.eq("$label wrong fingerprint rejected", null, TemplateStore.load(file, "0".repeat(64)))
        } finally {
            dir.deleteRecursively()
        }
    }

    // Retail configuration.
    val retailDb = TemplateDb.load(extractDir)
    val retailModels = TemplateModels.load(extractDir)
    val retailFp = TemplateStore.fingerprint(inizh, null)
    roundTrip(
        "retail",
        TemplateStore.Loaded(retailDb, retailModels, 0, 0),
        retailFp
    )

    // Patched configuration (when the patch archive is present).
    if (patchFile.exists()) {
        val patchArc = BigArchive.parse(patchFile.readBytes())
        val layer = IniPatchLayer.fromArchive(patchArc)
        val patchedDb = TemplateDb.load(extractDir, layer)
        val patchedModels = TemplateModels.load(extractDir, layer.patchObjectDocs)
        val patchedFp = TemplateStore.fingerprint(inizh, patchArc)
        Check.isTrue("patched fingerprint differs from retail", patchedFp != retailFp)
        roundTrip(
            "patched",
            TemplateStore.Loaded(patchedDb, patchedModels, layer.totalIniEntries, layer.consumedIniEntries),
            patchedFp
        )
    }
    // Slice 26 (old-port adoption 3): the archive-bytes loads must
    // equal the directory loads over the same data. The comparison
    // extract is built here from the INIZH archive itself, so the
    // check does not depend on the provenance of out/extract.
    val tmpExtract = Files.createTempDirectory("zhts-extract").toFile()
    try {
        for (e in inizh.entries) {
            if (!e.name.endsWith(".ini", ignoreCase = true)) continue
            val flat = e.name.replace('\\', '_').replace('/', '_')
            File(tmpExtract, flat).writeBytes(inizh.extract(e))
        }
        val dirDb = TemplateDb.load(tmpExtract)
        val arcDb = TemplateDb.loadFromArchive(inizh)
        Check.eq("archive-load objects identical", dirDb.objects, arcDb.objects)
        Check.eq("archive-load weapons identical", dirDb.weapons, arcDb.weapons)
        Check.eq("archive-load armors identical", dirDb.armors, arcDb.armors)
        Check.eq("archive-load notes identical", dirDb.notes, arcDb.notes)
        Check.eq(
            "archive-load productions identical",
            dirDb.productions.productsByFactory, arcDb.productions.productsByFactory
        )
        Check.eq(
            "archive-load research identical",
            dirDb.research.contentsBySet, arcDb.research.contentsBySet
        )
        val dirModels = TemplateModels.load(tmpExtract)
        val arcModels = TemplateModels.loadFromArchive(inizh, emptyList())
        Check.eq("archive-load model families identical", dirModels.families, arcModels.families)
        var arcMismatch: String? = null
        for (key in dirModels.families.keys) {
            val ra = dirModels.baseModelOf(key)
            val rb = arcModels.baseModelOf(key)
            val same = (ra == null && rb == null) ||
                (ra != null && rb != null && ra.modelName == rb.modelName &&
                    ra.via == rb.via && ra.treeTextureName == rb.treeTextureName)
            if (!same) { arcMismatch = key; break }
        }
        Check.eq("archive-load model resolution identical (first mismatch)", null, arcMismatch)

        if (patchFile.exists()) {
            val patchArc2 = BigArchive.parse(patchFile.readBytes())
            val layer2 = IniPatchLayer.fromArchive(patchArc2)
            val dirDbP = TemplateDb.load(tmpExtract, layer2)
            val arcDbP = TemplateDb.loadFromArchive(inizh, layer2)
            Check.eq("archive-load patched objects identical", dirDbP.objects, arcDbP.objects)
            val dirModelsP = TemplateModels.load(tmpExtract, layer2.patchObjectDocs)
            val arcModelsP = TemplateModels.loadFromArchive(inizh, layer2.patchObjectDocs)
            Check.eq("archive-load patched families identical", dirModelsP.families, arcModelsP.families)
        }
    } finally {
        tmpExtract.deleteRecursively()
    }
}
