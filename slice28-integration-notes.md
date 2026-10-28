# Slice 28 integration — parity completeness, both tracks in main

Integration of the two slice-28 tracks into main (local only, NOT
pushed). Base: main @ 5cd223d (slice-27 parity integration).

## Merges

- Track A (`parity-fx2` @ e409b5c): fast-forward, 5cd223d ->
  e409b5c (its parent was main itself). 18 files.
- Track B (`parity-control2` @ 5af997d): merge commit 027fd54.
  12 files.
- The ONLY file both tracks touched is
  `android/.../GameActivity.kt` (A: +350, B: +50 on the base).
  Git's ort strategy auto-merged it with no conflict markers
  because the hunks are disjoint; the result was verified
  semantically, not just textually — Track A's FX/skinning/
  dying-entry code and Track B's real queue-tap cancel
  (`onBarQueueTapped` -> `CancelQueueItem`) and press-result
  detail reporting are ALL present in the merged file. No
  mechanism from either track was dropped to resolve anything.
  Test files did not overlap at all (A: Fx2/InstanceBatching/
  UnitAnimation/Stage1; B: ControlBar/Sim/TemplateStore).
- This integration commit adds only the color fix below plus
  these notes.

## What is live from Track A (animation/FX completeness)

- Tread-scroll in GL: per-triangle tread identity preserved at
  geometry build (`RenderTri.tread`, texture-basename rule),
  scroll carried in the packed instance (19 -> 20 floats) and
  applied in the instanced vertex shader to flagged vertices
  only, on the proven U axis.
- One-shot clips: `OneShotClipPlayer` + unlooped sampling in
  the pose composer; vehicle deployment one-shots and infantry
  ONCE firing states trigger on Fire events; idle cycles play
  each authored sub-range once, then advance.
- Infantry skeletal skinning: `VERTEX_INFLUENCES` + `PIVOT_FIXUPS`
  decoded; the measured storage model (bone-local vertices,
  fixups as per-bone corrections) assembles and poses the skin
  rigidly per bone; skinned entities pose per snapshot through
  the state machine, DYING clips play out after kernel removal
  (final frame held 30 frames). Templates whose skeleton or
  animations do not resolve keep the bind-pose path.
- FX primitives by authored kind: STREAK systems render as
  camera-facing ribbon chains (no point billboards), VOLUME
  particles as unrotated expanding billboards (lens flares),
  DRAWABLE as tumbling W3D debris (`DebrisField`, GlassShard01)
  with the template's own motion fields.

## What is live from Track B (ControlBar session-API gaps)

- GUARD family: kernel `Order.GuardTo` (pursue / no-pursuit /
  flying-only), armed from the three retail Guard buttons and
  completed by the next ground tap.
- SELL: refund from the data (GameData `SellPercentage = 50%`,
  per-object `RefundValue` overrides), full unwind through
  existing kernel paths, `Sold` event, refusals never faked.
- CANCEL_UNIT_BUILD / CANCEL_UPGRADE: session
  `cancelQueueItem` with the declared tick-fraction refund
  principle; the bar's queue-slot tap now cancels for real.
- PURCHASE_SCIENCE: Science.ini parsed (96 sciences), ownership
  state real and persistent, all refusal cases named; points
  enter only via the session grant API (see deferrals).
- Targeted SPECIAL_POWER for superweapon structures: the press
  arms only when the button's named power equals the selected
  structure's power; the ground tap completes through the
  existing charge-gated launch.

## Color-scale defect — verdict: REAL, fixed here

Track A flagged that `buildParticleQuads` passed
`Particle.color()` values straight into the GL quad color
attribute. The full data flow was verified in the merged tree:

- `FxColorKey` stores the INI `ColorN` keys as authored ints
  (0..255); `Particle.color()` returns them as floats ON THAT
  SAME 0..255 scale (its KDoc says so), times the ~1.0
  ColorScale sample. `StreakGeometry.segments` averages the
  same values, so streak segments carry 0..255 too.
- `Particle.alpha()` is on the correct 0..1 scale — only color
  was mismatched.
- `ZhGlView.drawParticles` copies `ParticleQuad.r/g/b/a`
  verbatim into a GL_FLOAT attribute (normalized=false) and
  the particle fragment shader is `texture(uTex, vUv) * vColor`
  with NO /255 anywhere. So every authored channel above 1
  saturated, and additive blending (SRC_ALPHA, ONE) piled the
  overshoot into white — a concrete mechanism for the device
  verdict "FX implemented but not professional / blown out".

Fix, at the single provider point: `GameActivity.
buildParticleQuads` — the one function that builds every
ParticleQuad — now divides color by 255f at BOTH construction
sites (the billboard site, which also serves VOLUME flares,
and the streak-ribbon site), with the convention documented
at the function and on `ParticleQuad` itself (ZhGlView) as
0..1 GL floats. DRAWABLE debris does not pass through
ParticleQuad and carries no particle tint (its tris keep
their model texture colors), so it needed no change. The
engine's `Particle.color()` contract (authored 0..255) is
unchanged; normalization lives exactly where engine values
become GL values.

## Gates (main repo, full-fixture conditions, 2026-10-28)

- `./build.sh` EXIT 0. Tests: **ALL PASSED, 2,208/2,208
  checks**, zero FAIL lines. Expected ~2,206 (1,993 baseline
  + 83 Track A + 130 Track B); the +2 is explained exactly:
  Track B's +130 was measured in its worktree, where the
  TemplateStore round-trip `compareAll` runs ONCE (retail
  only — the patch archive is absent there). Its 2 new checks
  (`sciences identical`, `sellPercentage`) sit inside
  `compareAll`, which in main runs TWICE (retail + patched),
  so they contribute +4 here instead of +2: 1,993 + 83 + 132
  = 2,208.
- All probes pass: SIM / GAME / BUILD / SKIRMISH "ALL
  ASSERTIONS PASSED" in BOTH configs (x2 each in the log),
  SCENE CACHE "ALL VERDICTS OK", REPLAY RENDER "ALL OK".
- Six digests bit-identical in BOTH retail and patched
  configs (probe outputs in out/):
  Sim        3e032d929cf577f67db6e33de8d1696109b19a1f422063c13a6a4f383e4268bd
  Game       9fb7aa9d1a497b9ab18cbd7aeeb30c504d0974642470d938ffb3d4ecee8c12df
  Build      efa2e3f34211c8faf940165f6b1789b585fd4097a85463a29a4a2dc29fdbb32e
  Skirmish 1 38ab6615925c4e6977bca924f5c64990c3e689f2fbc7b588be051f3218321cc1
  Skirmish 2 93d2819e6f3aa2ba690bb003cb236b26de86d708f24e58718c814a8df4ddb253
  Skirmish 3 88a42b4e3d69ad47896974b29416efefd6ceb75f249d776ee0ed118ba4253997
- Android compile (standing recipe: app sources + all 12
  engine package dirs, android-34 jar): EXIT 0, **0 errors**,
  9 warnings — all pre-existing in zhe/sim/Pathfinding.kt,
  same as baseline. (The color fix is app-side and is covered
  by this compile; it cannot affect the JVM digests.)

## Remaining documented deferrals

- Crusader-family atlas treads: TREADS01..04 meshes sample the
  whole vehicle atlas, so no per-triangle signal separates
  belt from hull; the rule gives them zero tread triangles
  rather than smearing the hull (TRACK01..09 parts likewise).
- TransitionState blocks (TRANS_* keys) are not parsed; state
  changes cut directly to the new state's clip. MANUAL-mode
  animations (1,848 lines) are not auto-played — retail drives
  them from game logic the kernel does not model.
- Command-center General's powers (SpectreGunship, LeafletDrop,
  A10ThunderboltMissileStrike, Paradrop, SpyDrone,
  EmergencyRepair, DaisyCutter, SpySatellite) still return
  Unsupported by name: their payloads are ObjectCreationList
  effects the kernel never resolved into specs.
- Science POINTS enter only via the session grant API
  (`grantSciencePoints` / `grantScience`): there is no XP/rank
  progression system in the kernel, so rank sciences arrive by
  grant, as a scenario or a future XP system would award them.
  Ownership state itself is real.
- Guard-a-specific-OBJECT variant: the retail data ships the
  point form only (its own INI comment calls the object form
  "legal (thought currently not desired)"), so only the point
  form exists here.
- NEED_SPECIAL_POWER_SCIENCE gating is not applied to
  structure launches — the built structure + its charge is
  the gate, per the slice-20 model.
