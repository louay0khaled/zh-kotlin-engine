package probe

import zhe.big.BigArchive
import zhe.render3d.TemplateModels
import zhe.sim.IniPatchLayer
import zhe.sim.ObjectTemplate
import zhe.sim.TemplateDb
import java.io.File

/**
 * Stage-4 slice 21 proof: the Community Patch layer measured against
 * retail on REAL data. Loads both TemplateDbs (patch absent / patch
 * present) and diffs what the SIMULATION actually sees — typed
 * template/weapon/armor/locomotor fields, the production /
 * construction / research graphs, GameData scalars, and the render
 * model resolution (the SceneCache-safety evidence: the patch is INI
 * only, and this census counts how many templates resolve to a
 * different base model under it). Raw-text diffs are NOT used:
 * the patch reformats freely (`300` vs `300.0`), so only parsed
 * values count.
 *
 * Usage: PatchCensusProbeKt <extractDir> <patch.big>
 */
fun main(args: Array<String>) {
    val extractDir = File(args[0])
    val patchArc = BigArchive.parse(File(args[1]).readBytes())
    val layer = IniPatchLayer.fromArchive(patchArc)

    println("== COMMUNITY PATCH CENSUS (slice 21) ==")
    println("archive entries total: ${patchArc.entries.size} (all .ini: ${layer.totalIniEntries})")
    println("consumed by the sim roles: ${layer.consumedIniEntries}")
    val byRole = layer.consumedEntries.groupBy { p ->
        when {
            p == "data\\ini\\default\\object.ini" -> "object (Default)"
            p.startsWith("data\\ini\\object\\") -> "object"
            p.startsWith("data\\ini\\commandset") -> "command set"
            p.startsWith("data\\ini\\commandbutton") -> "command button"
            else -> p.substringAfterLast('\\')
        }
    }
    for ((role, paths) in byRole.toSortedMap()) println("  consumed[$role] = ${paths.size}")
    println("NOT consumed by the sim (${layer.unconsumedEntries.size}):")
    val unconsumedTop = layer.unconsumedEntries.filter { it.count { c -> c == '\\' } == 2 }
    val unconsumedDeep = layer.unconsumedEntries.size - unconsumedTop.size
    for (p in unconsumedTop.sorted()) println("  inert: $p")
    println("  inert: + $unconsumedDeep files under Default/ and other subtrees (Default variants of roles the retail loader also reads only in their top-level form, plus non-sim data)")

    val retail = TemplateDb.load(extractDir)
    val patched = TemplateDb.load(extractDir, layer)

    // ---------------- templates (typed, sim-visible) ----------------
    println("== TEMPLATES ==")
    println("retail objects=${retail.objects.size} patched objects=${patched.objects.size}")
    val onlyPatched = (patched.objects.keys - retail.objects.keys).sorted()
    val onlyRetail = (retail.objects.keys - patched.objects.keys).sorted()
    println("templates only in patched: ${onlyPatched.size} ${onlyPatched.take(10)}")
    println("templates only in retail: ${onlyRetail.size} ${onlyRetail.take(10)}")

    val templateFields: List<Pair<String, (ObjectTemplate) -> Any?>> = listOf(
        "side" to { it.side },
        "buildCost" to { it.buildCost },
        "buildTimeTicks" to { it.buildTimeTicks },
        "energyProduction" to { it.energyProduction },
        "energyBonus" to { it.energyBonus },
        "maxHealthMilli" to { it.maxHealthMilli },
        "visionRangeMilli" to { it.visionRangeMilli },
        "weaponName" to { it.weaponName },
        "armorName" to { it.armorName },
        "speedMilliPerSec" to { it.speedMilliPerSec },
        "commandSetName" to { it.commandSetName },
        "geometryMajorRadiusMilli" to { it.geometryMajorRadiusMilli },
        "superweapon" to { it.superweapon != null }
    )
    var changedTemplates = 0
    val templateExamples = mutableListOf<String>()
    for (name in (retail.objects.keys intersect patched.objects.keys).sorted()) {
        val r = retail.objects.getValue(name)
        val p = patched.objects.getValue(name)
        var changed = false
        for ((label, get) in templateFields) {
            val rv = get(r)
            val pv = get(p)
            if (rv != pv) {
                changed = true
                if (templateExamples.size < 14) {
                    templateExamples += "  ${r.name}.$label: $rv -> $pv"
                }
            }
        }
        if (changed) changedTemplates++
    }
    println("common templates with >=1 typed field changed: $changedTemplates")
    templateExamples.forEach { println(it) }

    // ---------------- weapons ----------------
    println("== WEAPONS ==")
    println("retail weapons=${retail.weapons.size} patched weapons=${patched.weapons.size}")
    var changedWeapons = 0
    val weaponExamples = mutableListOf<String>()
    for (name in (retail.weapons.keys intersect patched.weapons.keys).sorted()) {
        val r = retail.weapons.getValue(name)
        val p = patched.weapons.getValue(name)
        val diffs = mutableListOf<String>()
        if (r.damageMilli != p.damageMilli) diffs += "damageMilli ${r.damageMilli} -> ${p.damageMilli}"
        if (r.damageRadiusMilli != p.damageRadiusMilli) diffs += "damageRadiusMilli ${r.damageRadiusMilli} -> ${p.damageRadiusMilli}"
        if (r.attackRangeMilli != p.attackRangeMilli) diffs += "attackRangeMilli ${r.attackRangeMilli} -> ${p.attackRangeMilli}"
        if (r.delayTicks != p.delayTicks) diffs += "delayTicks ${r.delayTicks} -> ${p.delayTicks}"
        if (r.clipSize != p.clipSize) diffs += "clipSize ${r.clipSize} -> ${p.clipSize}"
        if (r.damageType != p.damageType) diffs += "damageType ${r.damageType} -> ${p.damageType}"
        if (r.weaponSpeedMilliPerSec != p.weaponSpeedMilliPerSec) diffs += "weaponSpeed ${r.weaponSpeedMilliPerSec} -> ${p.weaponSpeedMilliPerSec}"
        if (diffs.isNotEmpty()) {
            changedWeapons++
            if (weaponExamples.size < 10) weaponExamples += "  ${r.name}: ${diffs.joinToString("; ")}"
        }
    }
    println("common weapons with >=1 typed field changed: $changedWeapons")
    weaponExamples.forEach { println(it) }

    // ---------------- armors ----------------
    println("== ARMORS ==")
    println("retail armors=${retail.armors.size} patched armors=${patched.armors.size}")
    var changedArmors = 0
    val armorExamples = mutableListOf<String>()
    for (name in (retail.armors.keys intersect patched.armors.keys).sorted()) {
        val r = retail.armors.getValue(name)
        val p = patched.armors.getValue(name)
        val types = (r.byType.keys + p.byType.keys).sorted()
        val diffs = mutableListOf<String>()
        if (r.defaultMult != p.defaultMult) diffs += "DEFAULT ${r.defaultMult} -> ${p.defaultMult}"
        for (t in types) {
            val rv = r.multiplierFor(t)
            val pv = p.multiplierFor(t)
            if (rv != pv) diffs += "$t $rv -> $pv"
        }
        if (diffs.isNotEmpty()) {
            changedArmors++
            if (armorExamples.size < 6) armorExamples += "  ${r.name}: ${diffs.take(4).joinToString("; ")}"
        }
    }
    println("common armors with >=1 coefficient changed: $changedArmors")
    armorExamples.forEach { println(it) }

    // ---------------- locomotors + GameData ----------------
    println("== LOCOMOTORS / GAMEDATA ==")
    var changedLocos = 0
    val locoExamples = mutableListOf<String>()
    for (name in (retail.locomotors.keys intersect patched.locomotors.keys).sorted()) {
        val rv = retail.locomotors.getValue(name)
        val pv = patched.locomotors.getValue(name)
        if (rv != pv) {
            changedLocos++
            if (locoExamples.size < 5) locoExamples += "  $name: $rv -> $pv"
        }
    }
    println("locomotors retail=${retail.locomotors.size} patched=${patched.locomotors.size} changed=$changedLocos")
    locoExamples.forEach { println(it) }
    println("  DefaultStartingCash: ${retail.defaultStartingCash} -> ${patched.defaultStartingCash}")
    println("  ValuePerSupplyBox: ${retail.valuePerSupplyBox} -> ${patched.valuePerSupplyBox}")
    println("  low-power speed min/max: ${retail.minLowEnergyProductionSpeedTenThousandths}/${retail.maxLowEnergyProductionSpeedTenThousandths} -> ${patched.minLowEnergyProductionSpeedTenThousandths}/${patched.maxLowEnergyProductionSpeedTenThousandths}")
    println("  buildSpeedMilli: ${retail.buildSpeedMilli} -> ${patched.buildSpeedMilli}")

    // ---------------- graphs ----------------
    println("== GRAPHS ==")
    var changedFactories = 0
    val factoryExamples = mutableListOf<String>()
    for (name in (retail.productions.productsByFactory.keys + patched.productions.productsByFactory.keys)) {
        val rv = retail.productions.productsOf(name)
        val pv = patched.productions.productsOf(name)
        if (rv != pv) {
            changedFactories++
            if (factoryExamples.size < 6) factoryExamples += "  $name: $rv -> $pv"
        }
    }
    println("factories with changed product lists: $changedFactories (retail producers=${retail.productions.productsByFactory.size}, patched=${patched.productions.productsByFactory.size})")
    factoryExamples.forEach { println(it) }
    var changedBuilders = 0
    val builderExamples = mutableListOf<String>()
    for (name in (retail.constructions.structuresByBuilder.keys + patched.constructions.structuresByBuilder.keys)) {
        val rv = retail.constructions.structuresOf(name)
        val pv = patched.constructions.structuresOf(name)
        if (rv != pv) {
            changedBuilders++
            if (builderExamples.size < 6) builderExamples += "  $name: $rv -> $pv"
        }
    }
    println("builders with changed palettes: $changedBuilders (retail builders=${retail.constructions.structuresByBuilder.size}, patched=${patched.constructions.structuresByBuilder.size})")
    builderExamples.forEach { println(it) }
    println("upgrades catalog: ${retail.research.upgrades.size} -> ${patched.research.upgrades.size}; command sets with contents: ${retail.research.contentsBySet.size} -> ${patched.research.contentsBySet.size}")
    var changedUpgrades = 0
    for (name in (retail.research.upgrades.keys intersect patched.research.upgrades.keys)) {
        val r = retail.research.upgrades.getValue(name)
        val p = patched.research.upgrades.getValue(name)
        if (r.buildCost != p.buildCost || r.buildTimeTicks != p.buildTimeTicks) changedUpgrades++
    }
    println("upgrades with changed cost/time: $changedUpgrades")
    val swRetail = retail.objects.values.count { it.superweapon != null }
    val swPatched = patched.objects.values.count { it.superweapon != null }
    println("superweapon structures resolved: $swRetail -> $swPatched")

    // ---------------- render models (SceneCache safety) ----------------
    println("== TEMPLATE MODELS (render resolution) ==")
    val retailModels = TemplateModels.load(extractDir)
    val patchedModels = TemplateModels.load(extractDir, layer.patchObjectDocs)
    var changedModels = 0
    val modelExamples = mutableListOf<String>()
    for (name in retail.objects.keys.sorted()) {
        val rv = retailModels.baseModelOf(name)?.modelName
        val pv = patchedModels.baseModelOf(name)?.modelName
        if (rv != pv) {
            changedModels++
            if (modelExamples.size < 10) modelExamples += "  $name: $rv -> $pv"
        }
    }
    println("retail templates resolving to a DIFFERENT base model under the patch: $changedModels")
    modelExamples.forEach { println(it) }
    println("== CENSUS DONE ==")
}
