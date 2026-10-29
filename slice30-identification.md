# Slice 30 — identification report (Phase A)

Method: every claim below is measured from the retail data with the
engine's own parsers (probes in `probe-src/Slice30Ident*Probe.kt`,
outputs in `out/ident*-probe.txt`), or read from the original engine
source (Thyme / OpenSAGE reference clones under
`~/workspace/projects/zh-reference/`). The four device screenshots are
in `~/workspace/user/files/` (155571–155585).

## D1 — floodlight cones render as opaque white solids: PROVEN

**The cones are the Supply Dock's floodlights.** `ZBSupplyDK` (the
neutral Supply Dock placed 4× on Alpine Assault, two of them ~500
units from Player_1_Start) is a 92×112 concrete pad (mesh BOX01)
whose aggregate carries four beam meshes — MESH02/03/05/07, 8 tris
each, ~26–40 units long — textured `Lightbeam.tga` with the authored
beam blend `(SRC_COLOR, ONE_MINUS_SRC_ALPHA, depthWrite=false)`.
A JVM software render of the model reproduces screenshot 1 exactly:
striped pad border, centre post, four corner poles, four huge white
cones (`out/supplydock-render.png`). The pad the audit called a
"construction pad" is the dock's roof/apron seen from above.

**Why they are solid instead of veils — backface culling is missing.**
The authored material is a faint veil: `Lightbeam.dds` (the entry the
app-order library resolves) decodes to RGB ≈ (242,242,217) with alpha
in [0..50] (avg 17). One blend layer gives
`out ≈ src² + dst×(1−src.a)` — bright but translucent. Two layers
clamp to solid white. The engine draws **two layers**: neither
renderer culls backfaces (`ZhGlView.kt:376` disables `GL_CULL_FACE`
"to match the software renderer"; `SoftwareRenderer` rasterizes every
triangle). Retail W3D culls **per mesh**: a mesh renders two-sided
only when its `MESH_HEADER3` attributes carry
`W3D_MESH_FLAG_TWO_SIDED = 0x2000` (Thyme
`src/w3d/renderer/meshgeometry.cpp:913`; OpenSAGE
`W3dMeshFlags.cs:24`). Measured headers: all five ZBSupplyDK meshes
have `attributes = 0` → single-sided → retail draws one wall of each
cone; we draw both. Control case: the Humvee's HEADLIGHT01 has
`attributes = 0x2170` → genuinely two-sided, stays two-sided.

 Ruled out on the way (all verified, not assumed): the GL blend state
itself (every draw path — static batches, dynamic, instanced
two-pass, particles — applies the authored `BlendSpec`; the fragment
shader outputs the texel's real alpha); the scene cache (SceneCache
v3 round-trips pixels + blend bytes exactly); texture alpha loss
(decoded alpha [0..50] reaches the render data; all 32 beam tris are
textured with blend (2,5) in `buildModelRenderData` output); vertex
material opacity (1.0); a HideSubObject rule (the SupplyDock NONE
state hides nothing).

**Fix (Phase B):** thread the header's TWO_SIDED bit from the
extractor into the render data and cull backfaces for single-sided
meshes in both renderers (software: reject back-facing tris; GL:
enable `GL_CULL_FACE` and toggle per material batch). This also
corrects every other single-sided blend mesh (glows, light planes).

## D2 — infantry rifles detached from the soldiers: PROVEN

The Ranger's rifle is not a separate rigid mesh: `AIRngr_SKN` has one
skin mesh whose vertices include the rifle, rigidly influenced by
bone 14 `BONE-GUN` (parent: pivot 1 `DUM - MVR`; the only other mesh,
MUZZLEFX01, is FX-excluded). At bind pose the current skinning
assembles the rifle at the hands under every transform variant
(probe 2), so the defect is in the *posed* path.

Reproduced on the JVM through the app's exact call chain
(`Skinner.placedMeshesSkinned` on `AIRngr_RNA`, the MOVING animation
of the screenshot): the rifle floats up-left of the chest while the
arms pose for a two-handed carry (`out/ranger-rna-frame8.png`).

**Root cause: `Animator.posedPivots` adds translation-channel deltas
in the parent frame; the data stores them in the pivot's own
bind-rotated local frame.** BONE-GUN's bind rotation is a large
arbitrary rotation (it is the skeleton's "correction bone"), so the
frame error throws the gun ~3.5 units; body bones have near-axial
bind rotations, so the same error is sub-visible on them — which is
why only the rifle visibly detaches. Brute-forced 3 translation
readings × 4 rotation readings scored by the two-hands invariant and
confirmed by renders (probe 7/8, `out/semantics/`):

- current (parent-frame delta, bind×delta rotation): rifle detached
  in both RNA and STA renders;
- **local-frame delta** (`posedT = bindT + bind.rotation × delta`,
  rotation unchanged as bind×delta): RNA render shows the rifle held
  in both hands across the chest; STA render shows it seated at the
  right shoulder. Both coherent.

**Fix (Phase B):** rotate the sampled (dx,dy,dz) delta by the pivot's
bind rotation in `Animator.posedPivots` (W3dAnimation.kt). One place,
all skinned units; MUZZLEFX01 rides pivot 15 under the same posed
pivots and inherits it.

## D6 — the solid-green "cylinder": PROVEN

It is the app's own selection disc: `GameActivity.buildOverlayTris`
draws `selectionDisc(...)` — a flat 12-gon fan at `z + 0.4`, radius
`radiusMilli/1000 + 3`, filled with `0xFF2ECC40` for own entities
(GameActivity.kt:1139, 1404). It is the only round pure-green
geometry the engine can draw (the only other `0xFF2ECC40` use is the
square placement ghost, kt:1168). In screenshot 2 the disc belongs to
a selected own unit at the supply stash; seen at the game's oblique
pitch and clipped by the screen edge it reads as a solid blob with a
curved rim — the "cylinder" impression. It is not a map object (the
Alpine census contains nothing green or round there) and not the
muted-hash texture fallback (`sceneFlatColor` channel ranges
90–153/85–148/70–101 can never be pure green). The bright-green
horizontal strip behind the trees in screenshot 4 is consistent with
the same disc mostly occluded by the houses. No render-behavior
change is proposed in this slice: the disc is deliberate UI; making
it read as a ring instead of a filled disc is a design call for the
parent/user.

## D9 — civilian houses wear one wrong "cloudy" texture: PROVEN

`CBTownHs01`, `CBTownHs02`, `CBTSchlhs` (and the same pattern in
`ABArFrcCmd.TOWER` / `.SKYLIGHTS`, `ABStrategy` skylights) are
**two-pass meshes**:

- pass 0: SHADER_IDS → shader `(ONE, ZERO, opaque, depthWrite)`,
  TEXTURE_IDS → texture 0 = **`LAKEDUSK.tga`** — a sky/reflection
  environment texture (avg RGB (130,121,121), the grey "cloudy"
  look);
- pass 1: SHADER_IDS → shader `(SRC_COLOR, ONE_MINUS_SRC_ALPHA,
  depthWrite=false)`, TEXTURE_IDS → texture 1 = the model's own
  diffuse texture (warm (179,152,128), alpha [81..255]).

`W3dGeometryExtractor` reads **only pass 0** — its texture ids, its
texcoords and its shader ids — so all 321 triangles of CBTownHs01
bind LAKEDUSK (extractor histogram {0=321}). Retail composites pass
1 over pass 0; the readable house (walls, roof, windows) is the
pass-1 layer. The washed-out white house in the same screenshot is
the same mechanism on a model whose pass-0 environment texture is a
brighter sky. Houses are not tree-override cases (treeOverride =
false) and no texture is missing — every referenced texture
resolves.

**Fix design (not in this slice's phase list; ready to implement):**
in the extractor, when a mesh carries more than one material pass,
the rendered single layer must come from the pass that carries the
diffuse texture — measured pattern: the LAST pass, whose shader is
the (SRC_COLOR, ONE_MINUS_SRC_ALPHA) modulate — with that pass's
texcoords and texture ids; the environment pass is dropped (counted
in the model census). Guard: validate against a corpus-wide
multi-pass census before shipping (single-pass meshes — e.g.
ABArFrcCmd.TARMACK with per-vertex texture ids — must be untouched).

## Also fixed in Phase A

**D4** — `GameActivity.refreshHud` formatted the match timer with the
default locale (`"%d:%02d".format(...)`), the one unlocalized format
in the HUD; Arabic-Indic digits + bidi reversal produced the
screenshot's reversed timer. Now `String.format(Locale.US, …)`.

## Evidence index

- `probe-src/Slice30IdentProbe.kt` (D6/D9 census, D1 first pass) →
  `out/ident-probe.txt`
- `probe-src/Slice30Ident2Probe.kt` (beam corpus scan, D9 passes,
  D2 bind variants) → `out/ident2-probe.txt`
- `probe-src/Slice30Ident3Probe.kt` (all 81 America base models) →
  `out/ident3-probe.txt`
- `probe-src/Slice30Ident4/5/6/7/8Probe.kt` (D2 bisect → decision) →
  `out/ident4-probe.txt`, `out/ranger-rna-frame8.png`, `out/semantics/`
- `probe-src/Slice30Ident9Probe.kt` (D9 per-pass shader/texture ids)
- `probe-src/Slice30Ident10Probe.kt` (Supply Dock / Searchlight mesh
  dumps)
- `probe-src/Slice30Ident11Probe.kt` (dock render-data accounting,
  Lightbeam alpha)
- `probe-src/Slice30Ident12/13Probe.kt` (beam shader record, vertex
  material opacity)
- `probe-src/Slice30Ident14Probe.kt` → `out/supplydock-render.png`
- `probe-src/Slice30Ident15Probe.kt` (MESH_HEADER3 two-sided flags)
