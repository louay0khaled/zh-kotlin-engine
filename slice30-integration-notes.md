# Slice 30 — integration notes (visual parity)

Branch `slice30-visual-parity` from merged main `bfebcee`.
Task list: `slice30-visual-audit.md`. Identification:
`slice30-identification.md` (all four "identify first" items proven
from retail data). Baseline gates (Slice 28/29): 2,324 checks; six
digests — Sim `3e032d92…`, Game `9fb7aa9d…`, Build `efa2e3f3…`,
Skirmish 1 `38ab6615…`, Skirmish 2 `93d2819e…`, Skirmish 3
`88a42b4e…` (full values in `slice28-integration-notes.md`).

## Phase A — D4 + identification (this commit)

- D4 FIXED: `GameActivity.refreshHud` timer now formats with
  `Locale.US` (was the HUD's only default-locale format; Arabic-Indic
  digits + bidi reversal in the device shot).
- `TextureLibrary`: entry selection factored into `selectEntry()`;
  new public `resolveEntryName(name)` shares the exact code path
  (identification tooling; `decode()` behaviour unchanged).
- Identification report written (D1/D2/D6/D9 all PROVEN):
  - D1 = missing backface culling: retail culls per mesh unless
    MESH_HEADER3 attrs & 0x2000 (TWO_SIDED); the Supply Dock's four
    Lightbeam cones are single-sided and double-blend to solid white.
  - D2 = `Animator.posedPivots` adds translation deltas in the parent
    frame; data stores them in the pivot's bind-rotated local frame.
  - D6 = the app's own selection disc (0xFF2ECC40), not a map object.
  - D9 = multi-pass meshes: extractor binds pass 0 (environment
    texture LAKEDUSK); the diffuse house texture is pass 1.
- Probes: `probe-src/Slice30Ident*Probe.kt` (15 probes, outputs under
  `out/ident*-probe.txt`, renders `out/supplydock-render.png`,
  `out/ranger-rna-frame8.png`, `out/semantics/`).

Gates (Phase A): `./build.sh` EXIT 0. Test suite: 2324/2324 checks
PASSED (the build's own early test step reported 2262 because the
fresh worktree had no `out/gui` corpus yet — the census stage creates
it later in the same build; re-running `java -jar out/stage1.jar
test` against the build-generated corpus gives the full baseline
count, all passing). Six digests bit-identical to baseline: Sim
`3e032d92…`, Game `9fb7aa9d…`, Build `efa2e3f3…`, Skirmish
`38ab6615…` / `93d2819e…` / `88a42b4e…`. Android compile (app
sources + engine packages, Main.kt excluded, android-34): 0 errors,
9 warnings — all pre-existing Pathfinding.kt. Environment note: the
worktree needs `out/extract` linked to the main worktree's extract
dir (build fails without it: 0 templates).

## Phase B — D1 culling + D2 animator frame fix

- **D2 FIXED** (`Animator.posedPivots`): translation channel deltas
  are rotated by the pivot's bind rotation (quaternion sandwich
  q·(d,0)·q⁻¹ — the exact formula identification probes 7/8 proved)
  before being added to the bind translation. Two traps documented
  in the code: `Mat4.transformDirection` normalizes (it is the
  normals helper), so it must not be used for deltas. Proof: the
  app-chain render `out/ranger-rna-phaseB.png` now shows the rifle
  held in both hands (Phase A render: floating up-left of the
  chest). New checks: `anim.localFrame.*` on a rotZ90-bind fixture.
- **D1 FIXED** (per-mesh backface culling, threaded end to end):
  `W3dMeshGeometry.twoSided` from MESH_HEADER3 attributes bit
  0x2000 (headerless fixtures default two-sided);
  `RenderTri.twoSided` carried through `buildModelRenderData`,
  `transformTris`, and the app's `EngineLoader` builder;
  `SoftwareRenderer` culls back faces of single-sided triangles
  (sign verified empirically); `ZhGlView` culls in the shared
  fragment shader (`uTwoSided` discard on `!gl_FrontFacing`;
  hardware GL_CULL_FACE stays off), with the flag in all three
  batch keys (static, dynamic, instanced template groups) and the
  uniform set per batch/group. `SceneCache` format 3 → 4
  (flags-byte bit 2 + content hash) so stale device caches cannot
  resurrect the cones. Proof: `out/supplydock-render-phaseB.png` —
  near-white pixels 5.5% → 0.6%, the four floodlight cones are now
  translucent veils and all opaque geometry is pixel-identical.
  New checks: `r3d.twoSided.*` on the real ZBSupplyDK (all
  single-sided) vs AVHUMMER.HEADLIGHT01 (0x2170, two-sided).

Gates (Phase B): test suite 2334/2334 PASSED (2324 baseline + 10
new). Sim/Game/Build digests bit-identical (3e032d92…, 9fb7aa9d…,
efa2e3f3…) with the sim/game/build probes ALL ASSERTIONS PASSED.
Android compile: 0 errors, 9 pre-existing warnings. The full
build.sh run was killed externally during skirmish match 1 (the
process vanished with no failure in its log — concurrent JVMs on
this VM); the three skirmish digests are re-proven by the final
combined-tree build below, and Phase B touches no sim code
(Animator/W3dGeometry/SoftwareRenderer/SceneCache are render-side;
the game-probe digest covers gameplay and passed).

## Phase C — D3 / D5 / D7 / D8

- **D3 FIXED (ControlBar)** — root cause proven by probe
  (Slice30Bar2Probe): the bar's .wnd draw data are state entries
  whose colors are editor placeholders; the view painted EVERY
  layer's color fill stacked, and the last is opaque white — 370
  of 882 enabled layers are color-only. Fixes:
  - `ControlBarView.drawLayer`: a NoImage layer now paints
    nothing in the bar (the menu view keeps the format fallback;
    menu windows carry real art). The white slab is gone by
    construction.
  - Scheme chrome: the named controls draw their scheme
    Enable-state art (ButtonOptions/IdleWorker/Communicator/
    PlaceBeacon/General + the faction logo in RightHUD) through
    the MappedImage chain — all resolve via
    sacontrolbar512_001.tga on the real data.
  - `ControlBarAssets.modelFor`: scheme lookup now tries the
    authored "<Side>8x6" naming before the old fallbacks (the
    bare-side lookup silently fell through to file order).
  - Cameo: drawn only when the production queue is empty (retail
    precedence — the queue grid tiles the cameo window). Content:
    the primary's Object-block `ButtonImage` art when resolvable,
    else its CSF `DisplayName` label, fitted (drawCenteredText now
    shrinks to fit instead of clipping mid-word). Queue cells:
    cameo art or CSF label — the `takeLast(9)` raw-name hack is
    deleted. GameActivity feeds labels/art from the new
    `ControlBarAssets.displayLabel/cameoImageName`, backed by an
    Object-block scan (1,454 templates carry GUI facts on the real
    corpus; 1,426 DisplayName, 665 ButtonImage).
  - Honest gaps, measured: several cameo atlas pages
    (SAUserInterface512_005.tga, the dozer's page) are ABSENT from
    the user's archives — those cameos fall back to the CSF label,
    not to a substitute image. The radar window keeps its frame
    only — no minimap exists in the engine, and none is faked.
- **D5 FIXED (terrain blends)** — per-subpixel ramp weights in
  `TerrainBaker` replace the constant 0.35/0.5 cell weight (the
  diamond checkerboard). Direction geometry DERIVED from the map
  data (Slice30BlendDirProbe: ~30k neighbour-coherence samples,
  target encroaches from the flagged side/corner; inverted flips
  it). The weight reaches 1 at the target edge (seam-continuous).
  Retail maps carry no edge-alpha tiles (Alpine: edgeTiles=0), so
  the procedural ramp is the mechanism the data supports.
  longDiagonal's distinct curve is not recoverable from the data
  (depth census: no regional difference) and is deliberately NOT
  modelled — long records use the same diagonal ramp.
- **D7 FIRST STEP (shadows)** — `ShadowBlob` (engine): a generated
  radial-gradient alpha texture + one ground quad per live
  entity, radius from the model's own bounds, at ground+0.25
  (under the selection disc), alpha-blended, no depth write.
  Checks: `r3d.blob.*`. NOT covered: neutral static props (their
  shadows would have to join the baked static scene + a
  SceneCache v5) and any directional/occlusion shading — retail's
  projected shadow system remains unbuilt by design note, not by
  oversight.
- **D8 FIXED (draw cost)** — skinned units left the per-frame
  triangle soup: each pose is now instanced geometry under a
  "skin:<template>|<anim>|<frame>|<loop>" key (bundle-resolved,
  access-ordered CPU cache cap 512; GL batches LRU-capped at 64
  with real GL object deletion). Dying poses ride the same plan.
  Per-frame traffic for infantry drops from ~22 KB/unit of
  re-uploaded triangles to the standard 80 B/instance; a new pose
  uploads once. Debris pieces (few, transient, continuously
  tumbling) stay on the soup — noted, not hidden. The overlay
  soup now carries only discs, bars, the placement ghost and
  blob shadows (all small, snapshot-cached).

Gates (Phase C, final combined tree): `./build.sh` EXIT 0 —
2341/2341 checks (2324 baseline + 10 Phase B + 7 blob), all probe
suites PASSED (sim/game/build/skirmish/GUI/scene-cache), and all
six digests bit-identical to the Slice 28 baseline: Sim
3e032d92…, Game 9fb7aa9d…, Build efa2e3f3…, Skirmish 38ab6615… /
93d2819e… / 88a42b4e…. Android compile (app sources + engine
packages, Main.kt excluded, android-34): 0 errors, 9 warnings —
all pre-existing Pathfinding.kt.

Everything visual is READY FOR DEVICE VERDICT, not proven on
device: D1 cones as translucent veils and D2 the rifle in both
hands are proven on JVM renders through the app's own code paths
(out/supplydock-render-phaseB.png, out/ranger-rna-phaseB.png);
D3/D5/D7/D8 rest on data-proven mechanisms + compile/test gates
and await the user's screenshots.

## Sequencing note

Phase B's gate build ran ~75 min on this VM; Phase C
implementation overlapped its tail in the working tree. The
Phase B gate compiled the pre-Phase-C tree state (build.sh
compiles stage1.jar first), so its verdict covers Phase B
exactly; files that carry both phases' changes (Scene.kt,
ZhGlView.kt, EngineLoader.kt, Render3dTests.kt) are committed
with Phase C, and the final tree is what the Phase C gate
verifies end to end.
