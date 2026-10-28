# Slice 28 (Track A, branch parity-fx2) — animation/FX completeness

Device verdict on the integrated parity build (#60): implemented
but "not complete or professional". This slice closes the four
pre-declared animation/FX gaps, engine-side, from real game data.
Census behind every rule: out/fx2-census-slice28.md (probe:
probe-src/Fx2CensusProbe.kt). Presentation layer only — the sim
kernel is untouched; the six standing digests are unchanged (gates
below).

## 1. Tread-scroll GL application — LIVE

What was missing: UnitPose.treadScrollUv was computed but the
triangle soup had lost which triangles are the belt, and the packed
instance format carried no scroll channel.

- Identity preserved: buildModelRenderData now flags each
  RenderTri (new `tread` field) at build time via TreadTracks —
  a per-TRIANGLE rule over the mesh's authored per-face texture
  assignment: the triangle's texture basename contains "TREAD"
  (dedicated tread textures: NVTREADS/UVTREADS/CINE_TANKTREADS).
  ModelRenderData.treadTriCount accounts for them.
- Channel carried: the packed instance grows 19 → 20 floats
  (InstanceBatchPlanner.TREAD_OFFSET = 19); UnitPose.treadScrollUv
  now actually reaches the GPU.
- GL application (ZhGlView): interleave gains a per-vertex tread
  flag (stride 11 → 12 floats, attribute 9); the instanced vertex
  shader adds the per-instance scroll (attribute 10) to U on
  flagged vertices only. U is the proven scroll axis (the
  Scorpion's tread strip wraps U ≈5.7 times, V inside [0, 0.91]).

Deliberate exclusion (measured, not an oversight): the Crusader
family's TREADS01..04 meshes sample the WHOLE vehicle atlas (their
triangle UV centroids cover the full 4x4 atlas grid), so no
per-triangle signal separates belt from hull assembly; the rule
gives them zero tread triangles rather than smearing the hull.
TRACK01..09 parts (Tomahawk Storm) likewise never qualify (parts
atlas). When such a model's belt is ever separated in the data,
the rule picks it up with no code change.

## 2. One-shot clip triggers — LIVE

- Engine: OneShotClipPlayer (zhe/render3d) — trigger(clip, mode,
  now), plays once at the clip's authored frame rate (ONCE /
  ONCE_BACKWARDS honored), frameAt() returns null when finished
  and control returns to the ambient/state clip. UnitRig exposes
  oneShotClip; one-shot (UNTRIGGERED) clip pivots now articulate
  (slice 16 excluded them because nothing posed them), and
  UnitPoseComposer.posedPivots takes a clipLoop flag so one-shots
  sample unlooped.
- Vehicles (app): an embedded one-shot (e.g. Nuke Cannon
  deployment) triggers on the entity's Fire events — the kernel
  models no deployment state, and in retail the sequence runs as
  the unit engages; the first shot is the first modeled moment it
  must have completed by. Documented as exactly that.
- Infantry (app): firing states authored ONCE (FIRING_A /
  PREATTACK_A family) trigger through the same player on each new
  shot; LOOP firing states (USING_WEAPON_A) become the ambient
  clip while the firing window lasts. Idle cycles play each
  authored IdleAnimation sub-range once, then advance (the
  authored ONCE cycle behavior).

## 3. Infantry skeletal skinning — LIVE

The data model (census §2): a *_SKN file holds meshes + rigid
VERTEX_INFLUENCES; the *_SKL file holds the hierarchy +
PIVOT_FIXUPS; each animation is its own file.

- Extractor: VERTEX_INFLUENCES decoded (8 B/vertex; a chunk that
  is not exactly vertexCount x 8 is not guessed at) and
  PIVOT_FIXUPS parsed (pivots x 48 B, present in every retail
  hierarchy file, stored column-major — proven against the
  identity records).
- The storage model, measured (this was the slice's hardest
  finding; the obvious reading is wrong): skin vertices are
  stored BONE-LOCAL — in the local frame of the bone each vertex
  is rigid to — and PIVOT_FIXUPS are per-bone CORRECTIONS
  (~identity: 14/16 of the Ranger's records are the identity to
  float epsilon; only BONE-GUN carries a real one), NOT
  bind-world inverses. Three candidate readings were tested
  against the real data and rejected with numbers (root-space
  vertices + authored fixups: bind mismatch ~18 units; computed
  bind inverses: posed skin explodes to ~23-unit displacements
  because bone origins sit 7–12 units from the bone-local
  vertices). The adopted reading is exact: bindWorld[bone] x
  fixup[bone] x v assembles a coherent standing Ranger (feet
  z~0, head z~13, per-bone centroids inside their segments),
  and the tests assert the assembly vertex-for-vertex plus a
  sane posed volume on the real attack clip.
- Skinner (zhe/render3d/Skinning.kt): withSkeleton joins skin +
  skeleton; boneMatrices = posedWorld[bone] x fixup[bone]
  (identity correction when a fixture has no chunk); vertices
  move rigidly by their one bone (the census proves retail
  influences are rigid: second bone and both influence values
  are always 0 across 22,298 vertices — there are no blend
  weights to honor).
- App: GameBundle.skinAssetsFor assembles per template (skeleton
  named by the template's own animation references, *_SKN->_SKL
  sibling as fallback; animations resolved one file per name,
  filtered to the skeleton's hierarchy). Skinned entities leave
  the instanced plan; buildSkinnedTris poses them per snapshot
  through the authored state machine (one-shot > firing > moving
  > idle cycle), with model-space render data cached per
  (template, animation, integer frame). Death spawns a dying
  entry: the DYING clip plays once at its last known position/
  facing, holds its final frame 30 frames, then releases.
- Fallbacks stay honest: a template whose skeleton or animations
  do not resolve keeps the previous bind-pose path.

## 4. FX primitives — LIVE

ParticleRenderKind (from the authored Type field) now branches
the presentation:
- STREAK (30 templates): StreakGeometry chains each emitter's
  particles in spawn order into ribbon segments — widths from the
  particles' live sizes, color/alpha from their keyframe tracks;
  the app builds camera-facing ribbon quads (side = segment
  direction x camera forward). No point billboards remain for
  streak systems.
- VOLUME_PARTICLE (4 templates, all lens flares): unrotated
  billboards scaled by the (already simulated) growing size —
  the flare's authored angleZ spin does not apply.
- DRAWABLE (1 template): FxWorld no longer spawns a point
  emitter; DebrisField spawns the named W3D model (GlassShard01)
  as tumbling debris — OUTWARD velocity, gravity, damping and
  AngularRateZ tumble all from the template's own fields, life =
  its authored Lifetime; a "drawable" hook records the spawn.
  The app draws each piece's model tumbling about +Z via the
  overlay soup.

## Observed, not changed

- buildParticleQuads passes Particle.color() values (authored
  0..255 scale) straight into the quad color attribute — pre-
  existing parity-integration behavior for billboards; streak
  segments follow the same convention for consistency. Flagged
  for the parent: if billboards look blown out on device, the
  /255 normalization belongs in one place (the provider), for
  all kinds at once.
- TransitionState blocks (TRANS_* keys) are still not parsed;
  state changes cut directly to the new state's clip instead of
  playing the authored transition clip. The state machine's
  trigger points are where transitions would slot in.
- MANUAL-mode animations (1,848 lines) are not auto-played —
  retail drives them from game logic the kernel does not model.

## Gates (all run 2026-10-28 on this branch)

- Tests: ALL PASSED, 2,076/2,076 checks under baseline
  conditions (main-repo CWD with all fixtures) — baseline was
  1,993, so the suite grew by 83 checks, all slice-28. From the
  worktree CWD the same jar reports 1,897/1,897 (sections guarded
  on data/*.big fixtures that live only in the main checkout
  skip there — same guards as at baseline).
- Digests, BOTH configs (retail + Community Patch), from the
  probe outputs in out/: Sim 3e032d929cf5..., Game
  9fb7aa9d1a49..., Build efa2e3f34211..., Skirmish 1
  38ab661592..., 2 93d2819e6f..., 3 88a42b4e3d... — bit-identical
  to the standing values; SKIRMISH PROBE: ALL ASSERTIONS PASSED
  in both configs. (build.sh's replay-render phase needs
  texture archives the worktree does not carry and exits there
  in this checkout — the digest-bearing phases were run
  individually with build.sh's own invocations.)
- Android compile (the standing recipe): 0 errors, 9 warnings
  (same as baseline), 425 classes.
- One pre-existing test updated on purpose:
  clip16.untriggered.parts — slice 16's "one-shot pivots never
  articulate" partition is superseded by the one-shot player;
  the barrel now splits into its own part, with the new
  oneShotClip assertion beside it.
