package zhe.render3d

import zhe.w3d.Vec3

/**
 * Slice 28 (Track A) — CPU vertex skinning for the infantry/skin
 * models, built entirely from measured retail data:
 *
 * THE DATA (slice-28 census, out/fx2-census-slice28.md):
 *  - A skin model's meshes live in a *_SKN file that carries NO
 *    hierarchy; the skeleton lives in the sibling *_SKL file (a
 *    HIERARCHY chunk + PIVOT_FIXUPS), and each animation is its OWN
 *    file named after the animation (4,088 files, exactly one
 *    animation each; the INI's `Animation = AIRngr_SKL.AIRngr_ATA`
 *    names skeleton + animation). [withSkeleton] joins the two
 *    halves into one skinnable model.
 *  - VERTEX_INFLUENCES: 8 bytes per vertex, ALWAYS (167/167
 *    meshes). Retail exports are RIGID: across 22,298 vertices the
 *    second bone index is never used and both influence values are
 *    always 0 — a vertex belongs wholly to one bone. There are no
 *    weights to blend; blending would invent data the files do
 *    not contain.
 *  - VERTEX STORAGE IS BONE-LOCAL (measured, slice 28): a skin
 *    vertex is stored in the local frame of the bone it is rigid
 *    to — per-bone vertex centroids sit at the origin of their
 *    bone's frame, NOT posed as a character in root space.
 *    Composing bindWorld[bone] x v assembles the character (the
 *    tests prove it on the real Ranger: feet at z~0, head at
 *    z~13, every bone's assembled centroid within its segment).
 *  - PIVOT_FIXUPS: present in EVERY hierarchy file (6,477/6,477),
 *    always pivots x 48 bytes, stored COLUMN-major. They are NOT
 *    bind-world inverses (the earlier slice-28 reading): measured
 *    on AIRNGR_SKL, 14 of 16 records are the identity to float
 *    epsilon — including bones whose bind worlds are rotated —
 *    and only correction bones (BONE-GUN) carry a real rotation.
 *    They are per-bone CORRECTIONS between the stored bone-local
 *    frame and the bone's frame, ~identity by design.
 *
 * THE TRANSFORM: a skinned vertex v (bone-local) moves to
 *     v' = posedWorld[bone] x fixup[bone] x v
 * At the bind pose this ASSEMBLES the character (bindWorld x
 * fixup x v), which the tests prove against the hand-computed
 * assembly on the real Ranger; mid-animation it is the rigid
 * bone transform the retail engine applies. When a model has no
 * fixups (hand-built fixtures only — never in retail files),
 * the identity correction is used.
 *
 * Meshes WITHOUT influences in the same model (muzzle-flash
 * attachments, rigid props in HLOD) keep the ordinary posed
 * placement, so a whole model poses through one call.
 */
object Skinner {

    /** True when [model] carries at least one mesh with decodable influences. */
    fun hasSkinnedMeshes(model: W3dModel): Boolean =
        model.meshes.any { it.influences != null }

    /**
     * Join a skin model (meshes + influences, from a *_SKN file)
     * with its skeleton (pivots + fixups, from the *_SKL file the
     * INI's animation references name) into one model the skinning
     * and placement machinery can pose. Mesh data, HLOD links and
     * texture assignment come from the skin side; the hierarchy
     * comes from the skeleton side.
     */
    fun withSkeleton(skin: W3dModel, skeleton: W3dModel): W3dModel = W3dModel(
        sourceName = skin.sourceName,
        meshes = skin.meshes,
        pivots = skeleton.pivots,
        hierarchyName = skeleton.hierarchyName,
        pivotOfMesh = skin.pivotOfMesh,
        skinMeshes = skin.skinMeshes,
        pivotFixups = skeleton.pivotFixups,
        hasHlod = skin.hasHlod,
        hasHModel = skin.hasHModel,
        animationChunks = skin.animationChunks,
        compressedAnimationChunks = skin.compressedAnimationChunks,
        morphAnimationChunks = skin.morphAnimationChunks,
        animationChannels = skin.animationChannels
    )

    /** The per-bone skinning matrices for a pose: posedWorld[bone] x fixup[bone]. */
    fun boneMatrices(model: W3dModel, posedPivots: List<W3dPivot>): Array<Mat4> {
        val posedWorld = model.pivotWorldMatrices(posedPivots)
        return Array(posedWorld.size) { i ->
            val fixup = model.pivotFixups?.getOrNull(i) ?: Mat4.identity()
            posedWorld[i] * fixup
        }
    }

    /**
     * Skin ONE mesh's positions + normals under [boneMats] (from
     * [boneMatrices]). Returns (positions, normals) in skeleton-root
     * (model) space. A vertex whose bone index is out of range keeps
     * its bind position — visible data damage must not crash the
     * frame, and the census found no such vertex in retail files.
     */
    fun skinMesh(
        mesh: W3dMeshGeometry,
        boneMats: Array<Mat4>
    ): Pair<FloatArray, FloatArray?> {
        val influences = mesh.influences
        val pos = mesh.positions
        if (influences == null) return pos to mesh.normals
        val outPos = FloatArray(pos.size)
        val nrm = mesh.normals
        val outNrm = nrm?.let { FloatArray(it.size) }
        for (v in 0 until mesh.vertexCount) {
            val bone = influences.getOrNull(v)?.boneIndex ?: -1
            val m = if (bone in boneMats.indices) boneMats[bone] else null
            val p = Vec3(pos[v * 3], pos[v * 3 + 1], pos[v * 3 + 2])
            val tp = m?.transformPoint(p) ?: p
            outPos[v * 3] = tp.x; outPos[v * 3 + 1] = tp.y; outPos[v * 3 + 2] = tp.z
            if (nrm != null && outNrm != null) {
                val n = Vec3(nrm[v * 3], nrm[v * 3 + 1], nrm[v * 3 + 2])
                val tn = m?.transformDirection(n) ?: n
                outNrm[v * 3] = tn.x; outNrm[v * 3 + 1] = tn.y; outNrm[v * 3 + 2] = tn.z
            }
        }
        return outPos to outNrm
    }

    /**
     * Placed meshes of [model] posed at [animFrame] of [anim]:
     * influence meshes are skinned, every other mesh takes the
     * ordinary posed placement. The result feeds
     * [buildModelRenderData]'s `placedOverride`, so a skinned unit
     * renders through the same texture/material pipeline as a rigid
     * one — only its vertices moved.
     */
    fun placedMeshesSkinned(
        model: W3dModel,
        anim: W3dAnimation,
        animFrame: Float,
        loop: Boolean = true
    ): List<PlacedMesh> {
        val posed = Animator.posedPivots(model, anim, animFrame, loop)
        return placedMeshesPosed(model, posed)
    }

    /** [placedMeshesSkinned] for a caller that already composed its posed pivots. */
    fun placedMeshesPosed(model: W3dModel, posedPivots: List<W3dPivot>): List<PlacedMesh> {
        val boneMats = boneMatrices(model, posedPivots)
        val rigid = model.placedMeshes(posedPivots).associateBy { it.geometry.fullName }
        return model.meshes.map { mesh ->
            if (mesh.influences == null) {
                rigid.getValue(mesh.fullName)
            } else {
                val (pos, nrm) = skinMesh(mesh, boneMats)
                PlacedMesh(mesh, pos, nrm, model.pivotOfMesh[mesh.fullName] ?: -1)
            }
        }
    }
}
