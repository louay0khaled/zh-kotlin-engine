package probe

import zhe.big.BigArchive
import zhe.map.ZhMap
import zhe.render3d.RenderTexture
import zhe.render3d.SceneBuilder
import zhe.render3d.Skinner
import zhe.render3d.TemplateConditionStates
import zhe.render3d.TemplateModels
import zhe.render3d.TerrainHeightfield
import zhe.render3d.TextureLibrary
import zhe.render3d.W3dAnimationExtractor
import zhe.render3d.W3dGeometryExtractor
import zhe.render3d.W3dMeshGeometry
import zhe.render3d.W3dModel
import zhe.w3d.Vec3
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Slice 30 identification probe (Phase A): answers, from the retail
 * data itself, the three questions the visual audit left open —
 *
 *  D1: which meshes form the construction floodlight cones, what
 *      texture + authored blend state they carry, and what the
 *      decoded texture's alpha actually looks like.
 *  D2: the Ranger's rifle — which mesh it is, whether it carries
 *      influences, which bone it answers to, where the current
 *      skinning path puts it at bind pose and mid-idle.
 *  D6/D9: the Alpine Assault placed-object census (positions from
 *      the map itself), with per-model texture accounting
 *      (referenced / resolved-to-which-entry / missing), tree
 *      override flags, and average-color stats for the textures of
 *      base-area and disc-shaped objects.
 *
 * Args: <MapsZH.big> <extractDir> <W3DZH.big> <W3D.big>
 *       <TexturesZH.big> <Textures.big>
 * Libraries are built in the app's own order: [TexturesZH, Textures].
 */
fun main(args: Array<String>) {
    val mapsArc = BigArchive.parse(File(args[0]).readBytes())
    val extractDir = File(args[1])
    val w3dZh = BigArchive.parse(File(args[2]).readBytes())
    val w3dBase = BigArchive.parse(File(args[3]).readBytes())
    val texZh = BigArchive.parse(File(args[4]).readBytes())
    val texBase = BigArchive.parse(File(args[5]).readBytes())
    val w3dArchives = listOf(w3dZh, w3dBase)
    val libraries = listOf(TextureLibrary(texZh), TextureLibrary(texBase))
    val libNames = listOf("TexturesZH.big", "Textures.big")
    val models = TemplateModels.load(extractDir)
    val states = TemplateConditionStates.load(extractDir)

    fun resolveReport(textureName: String): String {
        for ((i, lib) in libraries.withIndex()) {
            val entry = lib.resolveEntryName(textureName)
            if (entry != null) return "lib[$i]=${libNames[i]} entry=$entry"
        }
        return "UNRESOLVED in all libraries"
    }

    fun texStats(tex: RenderTexture): String {
        var n = 0; var sr = 0L; var sg = 0L; var sb = 0L; var sa = 0L
        var aMin = 255; var aMax = 0; var aLow = 0
        var rMin = 255; var rMax = 0; var gMin = 255; var gMax = 0; var bMin = 255; var bMax = 0
        var i = 0
        while (i < tex.argb.size) {
            val c = tex.argb[i]
            val a = (c ushr 24) and 0xFF; val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF; val b = c and 0xFF
            sr += r; sg += g; sb += b; sa += a; n++
            if (a < aMin) aMin = a; if (a > aMax) aMax = a; if (a < 128) aLow++
            if (r < rMin) rMin = r; if (r > rMax) rMax = r
            if (g < gMin) gMin = g; if (g > gMax) gMax = g
            if (b < bMin) bMin = b; if (b > bMax) bMax = b
            i += 7 // prime stride sample (~1/7 of texels)
        }
        return "avgRGBA=(${sr / n},${sg / n},${sb / n},${sa / n}) alpha[$aMin..$aMax] " +
            "alpha<128: ${100 * aLow / n}% RGB ranges r[$rMin..$rMax] g[$gMin..$gMax] b[$bMin..$bMax] " +
            "size=${tex.width}x${tex.height}"
    }

    fun meshDump(model: W3dModel, onlyInteresting: Boolean) {
        for (mesh in model.meshes) {
            val blends = (0 until mesh.triCount).map { mesh.blendForTriangle(it) }.toSet()
            val blendStr = blends.joinToString(";")
            val interesting = !onlyInteresting ||
                blends.any { it.needsBlendPass || it.alphaTest } ||
                mesh.meshName.contains("LIGHT", true) || mesh.meshName.contains("BEAM", true) ||
                mesh.meshName.contains("CONE", true) || mesh.meshName.contains("GLOW", true) ||
                mesh.meshName.contains("SPOT", true) || mesh.meshName.contains("LAMP", true)
            if (!interesting) continue
            println("    MESH ${mesh.fullName} tris=${mesh.triCount} complete=${mesh.isComplete} " +
                "influences=${mesh.influences != null} blends=[$blendStr]")
            for (name in mesh.textureNames) {
                println("      TEX $name -> ${resolveReport(name)}")
            }
        }
    }

    fun extractModel(modelName: String): W3dModel? {
        val found = w3dArchives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, modelName) }
            ?: return null
        return try {
            W3dGeometryExtractor.extract(found.first, found.second)
        } catch (e: Exception) {
            println("    (extract failed for $modelName: ${e.message})")
            null
        }
    }

    // ================================================================ D1
    println("================ D1: construction floodlights / beam meshes ================")
    val americaBuildings = listOf(
        "AmericaCommandCenter", "AmericaWarFactory", "AmericaStrategyCenter",
        "AmericaAirfield", "AmericaSupplyCenter", "AmericaPowerPlant",
        "AmericaBarracks", "AmericaPatriotBattery", "AmericaDetentionCamp",
        "AmericaBattleBunker", "AmericaSupplyDropZone", "AmericaParticleCannon"
    )
    val dumpedModels = HashSet<String>()
    for (tpl in americaBuildings) {
        val base = models.baseModelOf(tpl)
        println("TEMPLATE $tpl base=${base?.modelName} via=${base?.via}")
        for (st in states.statesOf(tpl)) {
            println("  STATE conditions=${st.conditions} model=${st.modelName} anim=${st.animationName}" +
                (if (st.showSubObjects.isNotEmpty()) " SHOW=${st.showSubObjects}" else "") +
                (if (st.hideSubObjects.isNotEmpty()) " HIDE=${st.hideSubObjects}" else ""))
            val mn = st.modelName
            if (mn != null && dumpedModels.add(mn.lowercase())) {
                val m = extractModel(mn)
                if (m != null) meshDump(m, onlyInteresting = true)
            }
        }
        val bm = base?.modelName
        if (bm != null && dumpedModels.add(bm.lowercase())) {
            println("  BASE MODEL MESHES (interesting only):")
            extractModel(bm)?.let { meshDump(it, onlyInteresting = true) }
        }
    }

    // ================================================================ D2
    println("================ D2: the Ranger skin ================")
    val ranger = "AmericaInfantryRanger"
    val rBase = models.baseModelOf(ranger)
    println("RANGER base=${rBase?.modelName} via=${rBase?.via} treeTex=${rBase?.treeTextureName}")
    val rStates = states.statesOf(ranger)
    for (st in rStates) {
        println("  STATE conditions=${st.conditions} model=${st.modelName} anim=${st.animationName} " +
            "idles=${st.idleAnimations.map { it.animationName }}")
    }
    val skinName = rBase?.modelName
    if (skinName != null) {
        val skin = extractModel(skinName)
        val skeletonName = rStates.flatMap { listOfNotNull(it.animationName) + it.idleAnimations.map { i -> i.animationName } }
            .firstOrNull()?.substringBeforeLast('.')
            ?: skinName.replace(Regex("(?i)_SKN$"), "_SKL")
        println("SKELETON name=$skeletonName")
        val skel = extractModel(skeletonName)
        if (skin != null && skel != null) {
            val joined = Skinner.withSkeleton(skin, skel)
            println("PIVOTS (${joined.pivots.size}):")
            for ((i, p) in joined.pivots.withIndex()) {
                val fx = joined.pivotFixups?.getOrNull(i)
                println("  [$i] ${p.name} parent=${p.parent}" + (if (fx != null && !fx.isIdentityApprox()) " FIXUP=non-identity" else ""))
            }
            println("MESHES (${joined.meshes.size}):")
            for (mesh in joined.meshes) {
                val bones = mesh.influences?.map { it.boneIndex }?.toSet()
                val raw = centroid(mesh.positions)
                println("  ${mesh.fullName} tris=${mesh.triCount} influences=${if (mesh.influences == null) "NULL" else "bones=$bones"} " +
                    "inSkinMeshes=${mesh.fullName in joined.skinMeshes} pivotOfMesh=${joined.pivotOfMesh[mesh.fullName]} " +
                    "rawCentroid=${fmtV(raw)} textures=${mesh.textureNames}")
            }
            // What the current path produces at bind pose and at an idle frame:
            val idleRef = rStates.firstOrNull { it.conditions.isEmpty() }?.idleAnimations?.firstOrNull()?.animationName
                ?: rStates.firstOrNull()?.animationName
            val animName = idleRef?.substringAfterLast('.')
            println("IDLE anim ref=$idleRef")
            if (animName != null) {
                val found = w3dArchives.firstNotNullOfOrNull { SceneBuilder.findModelBytes(it, animName) }
                val anim = found?.let {
                    try { W3dAnimationExtractor.extract(it.first, it.second) } catch (e: Exception) { emptyList() }
                }?.firstOrNull { it.name.equals(animName, ignoreCase = true) }
                if (anim != null) {
                    for (frame in listOf(0f, (anim.numFrames / 2).toFloat())) {
                        val placed = Skinner.placedMeshesSkinned(joined, anim, frame)
                        println("  POSE frame=$frame/${anim.numFrames}:")
                        for (pm in placed) {
                            println("    ${pm.geometry.fullName} placedCentroid=${fmtV(centroid(pm.positions))}")
                        }
                    }
                } else println("  (idle animation $animName did not decode)")
            }
        }
    }

    // ================================================================ Alpine census (D6 + D9)
    println("================ ALPINE CENSUS (D6/D9) ================")
    val entry = mapsArc.entries.first {
        it.name.substringAfterLast('\\').substringAfterLast('/')
            .equals("Alpine Assault.map", ignoreCase = true)
    }
    val map = ZhMap.parse(mapsArc.extract(entry))
    val hm = map.heightMap!!
    val heightfield = TerrainHeightfield.fromHeightMap(hm)
    val scene = SceneBuilder.build(map, heightfield, emptyList(), models, w3dArchives, libraries)
    println("ALPINE: objects=${map.objects.count { !it.isWaypoint }} placed=${scene.placed.size} skips=${scene.skipCauses}")
    val starts = map.waypoints.mapNotNull { wp ->
        val nm = (wp.property("waypointName") as? String) ?: return@mapNotNull null
        if (!nm.contains("Start")) return@mapNotNull null
        nm to Vec3(
            wp.x + hm.borderSize * TerrainHeightfield.CELL_WORLD,
            wp.y + hm.borderSize * TerrainHeightfield.CELL_WORLD, 0f
        )
    }
    println("STARTS: " + starts.joinToString("; ") { "${it.first} @ (${fmt(it.second.x)},${fmt(it.second.y)})" })

    fun distToNearestStart(p: Vec3): Float =
        starts.minOfOrNull { (_, s) -> val a = p.x - s.x; val b = p.y - s.y; sqrt(a * a + b * b) } ?: Float.MAX_VALUE

    for (p in scene.placed) {
        val d = p.data
        val dx = d.boundsMax.x - d.boundsMin.x
        val dy = d.boundsMax.y - d.boundsMin.y
        val dz = d.boundsMax.z - d.boundsMin.z
        val nearStart = distToNearestStart(p.worldPos)
        val discLike = dx >= 10f && dy >= 10f && dz <= 5f
        println("PLACED ${p.templateName} -> ${p.modelName} @ (${fmt(p.worldPos.x)},${fmt(p.worldPos.y)},${fmt(p.worldPos.z)}) " +
            "size=${fmt(dx)}x${fmt(dy)}x${fmt(dz)} tris=${d.trisModelSpace.size} textured=${d.texturedTris} flat=${d.flatTris} " +
            "treeOverride=${d.treeTextureOverrideApplied} distToStart=${fmt(nearStart)}" +
            (if (discLike) " DISC-LIKE" else "") +
            (if (d.missingTextures.isNotEmpty()) " MISSING=${d.missingTextures}" else ""))
    }

    // D9 detail: mesh-level dump for every distinct placed model whose
    // template smells civilian/house, plus every disc-like or near-start
    // model (D6 candidates), with texture stats for their textures.
    println("-------- D9/D6 model detail --------")
    val detailModels = LinkedHashMap<String, String>() // modelName -> why
    for (p in scene.placed) {
        val d = p.data
        val dx = d.boundsMax.x - d.boundsMin.x
        val dy = d.boundsMax.y - d.boundsMin.y
        val dz = d.boundsMax.z - d.boundsMin.z
        val why = when {
            p.templateName.contains("House", true) || p.templateName.contains("Civilian", true) ||
                p.templateName.contains("Building", true) -> "house/civilian template"
            dx >= 10f && dy >= 10f && dz <= 5f -> "disc-like bounds"
            distToNearestStart(p.worldPos) <= 500f -> "near a start"
            else -> null
        }
        if (why != null) detailModels.putIfAbsent(p.modelName.lowercase(), "${p.modelName} (${p.templateName}: $why)")
    }
    val statsSeen = HashSet<String>()
    for ((_, label) in detailModels) {
        val modelName = label.substringBefore(" (")
        println("MODEL $label")
        val m = extractModel(modelName) ?: continue
        meshDump(m, onlyInteresting = false)
        // Texture stats for every texture this model references.
        for (mesh in m.meshes) {
            for (name in mesh.textureNames) {
                if (!statsSeen.add(name.lowercase())) continue
                val tex = libraries.firstNotNullOfOrNull { it.resolve(name) }
                if (tex != null) println("    STATS $name -> ${resolveReport(name)} :: ${texStats(tex)}")
                else println("    STATS $name -> UNRESOLVED")
            }
        }
    }
    println("================ IDENT PROBE DONE ================")
}

private fun centroid(pos: FloatArray): Vec3 {
    if (pos.isEmpty()) return Vec3(0f, 0f, 0f)
    var x = 0.0; var y = 0.0; var z = 0.0
    for (i in pos.indices step 3) { x += pos[i]; y += pos[i + 1]; z += pos[i + 2] }
    val n = pos.size / 3
    return Vec3((x / n).toFloat(), (y / n).toFloat(), (z / n).toFloat())
}

private fun fmt(v: Float): String = "%.1f".format(v)
private fun fmtV(v: Vec3): String = "(${fmt(v.x)},${fmt(v.y)},${fmt(v.z)})"

private fun zhe.render3d.Mat4.isIdentityApprox(): Boolean {
    // Mat4 stores its 16 floats in m; identity check with epsilon.
    val eps = 1e-4f
    for (i in 0 until 16) {
        val want = if (i % 5 == 0) 1f else 0f
        if (abs(m[i] - want) > eps) return false
    }
    return true
}
