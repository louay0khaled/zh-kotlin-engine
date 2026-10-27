# Slice 27 (Track A, branch parity-fx) — FX + animation parity, ENGINE SIDE

Device verdict 2026-10-27 on build #59: loading fast, parity rejected —
no original effects, animation incomplete. This slice builds the missing
engine-side systems from the game's own data. App integration comes later;
infantry vertex skinning stays deferred (documented limit since slice 8/16).

## Census (measured 2026-10-27 over the extracted retail INI corpus, out/extract)

### ParticleSystem.ini — 61,720 lines, 1,087 templates
- EVERY template carries the same 48 base fields (uniform schema):
  Priority, IsOneShot, Shader, Type, ParticleName, AngleZ, AngularRateZ,
  AngularDamping, VelocityDamping, Gravity, Lifetime, SystemLifetime, Size,
  StartSizeRate, SizeRate, SizeRateDamping, Alpha1..8 (min max frame),
  Color1..8 (R:G:B frame), ColorScale, BurstDelay, BurstCount, InitialDelay,
  DriftVelocity, VelocityType, VolumeType, IsHollow, IsGroundAligned,
  IsEmitAboveGroundOnly, IsParticleUpTowardsEmitter, WindMotion + 6 wind fields.
- Type: PARTICLE 1052, STREAK 30, VOLUME_PARTICLE 4, DRAWABLE 1.
- Shader: ADDITIVE 589, ALPHA 470, ALPHA_TEST 26, NONE 1, MULTIPLY 1.
- VelocityType: OUTWARD 490, ORTHO 405, SPHERICAL 81, CYLINDRICAL 60,
  HEMISPHERICAL 50, NONE 1. VolumeType: CYLINDER 431, POINT 264, SPHERE 205,
  LINE 171, BOX 15, NONE 1.
- Priority: CRITICAL 396, WEAPON_EXPLOSION 240, DEATH_EXPLOSION 154,
  WEAPON_TRAIL 60, UNIT_DAMAGE_FX 59, AREA_EFFECT 52, CONSTANT 40,
  DUST_TRAIL 34, SEMI_CONSTANT 24, BUILDUP 18, DEBRIS_TRAIL 5, ALWAYS_RENDER 5.
- 81 distinct particle textures; top: EXexplo03.tga (159 templates),
  EXCloud01.tga (155), EXLnzFlar2.tga (99), EXSmokNew1.tga (58).
- Optional fields: PerParticleAttachedSystem (119 templates), SlaveSystem +
  SlavePosOffset (60) — a template can chain a second system.

### FXList.ini — 431 FXLists (FXList.ini DEFAULT file is empty of lists)
- Sub-block kinds: ParticleSystem 864, Sound 319, ViewShake 139,
  LightPulse 65, TerrainScorch 45, Tracer 18, FXListAtBonePos 5; 5 lists empty.
- 470 distinct ParticleSystems referenced from FXLists (864 refs).
- DamageFX.ini: 11 DamageFX blocks — per-damage-type Major/Minor FXLists
  with ThrottleTime (e.g. DEFAULT 300 ms) to prevent FX spam.

### Who references FXLists (value matches a real FXList name)
- Field kinds: DeathFX 1071, FireFX 253, ProjectileDetonationFX 151,
  ToppleFX 147, BounceFX 135, FX 78, FXHitGround 61, FXInitialDeath 59,
  FXSecondary 59, FXFinalBlowUp 48, IgnitionFX 23, ... (25+ kinds).
- Heaviest files: Weapon.ini (404 refs), Object_CivilianProp (252),
  Object_CivilianBuilding (250), Object_NatureProp (212), Object_CivilianUnit (200).
- Real weapon chains used by the tests: HumveeGun FireFX =
  WeaponFX_TechnicalGunFire; QuadCannonGun FireFX = WeaponFX_QuadCannonGunFire;
  TomahawkMissileWeapon ProjectileDetonationFX =
  WeaponFX_BombTruckDefaultBombDetonation.

### Condition states (Object family)
- State key sets are SETS of conditions, e.g. {DAMAGED} 836 draws,
  {REALLYDAMAGED} 740, {RUBBLE} 576, {NIGHT} 923, {SNOW} 833, {NIGHT,SNOW} 805,
  construction sets {AWAITING_CONSTRUCTION, PARTIALLY_CONSTRUCTED,
  ACTIVELY_BEING_CONSTRUCTED, ...} ~460 draws (194 distinct templates,
  parser-measured), plus combinations with DAMAGED/NIGHT/SNOW.
- Inside states: Model (18,970), ParticleSysBone (19,770), Animation (12,668),
  AliasConditionState (12,681), AnimationMode (12,318), Flags, TransitionKey,
  WeaponFireFXBone / WeaponLaunchBone / WeaponMuzzleFlash.

## What was built
- zhe/fx/ParticleSystem.kt — template model + loader over the parsed INI
  corpus (all 48 base fields + velocity/volume parameter groups + slave /
  per-particle attached names), deterministic FxRng (SplitMix64, separate
  from the sim — presentation state only, sim digests untouched).
- zhe/fx/FxList.kt — FXList model + loader (ParticleSystem / Sound /
  ViewShake / LightPulse / TerrainScorch / Tracer / FXListAtBonePos entries)
  and FxReferences: recursive scan of a Weapon/Object block for *FX fields
  whose values resolve in the FXList db (handles "HEROIC <name>" prefixes).
- zhe/fx/ParticleSim.kt — fixed-step deterministic particle simulation
  (burst emission, volume spawn, velocity models, damping, gravity, size
  growth + damping, alpha/color keyframe tracks sampled per particle) and
  FxWorld: the event-queue API (fire(FxEvent.Muzzle/Explosion/Damage/Death)
  or by FXList name) that spawns emitters + records sound/light/shake hooks.
- zhe/render3d/ConditionStates.kt — TemplateConditionStates: per-template
  condition-state tables from the same Object documents TemplateModels
  uses; stateFor(template, conditions) with exact match, best-subset
  fallback (retail picks the most specific state whose conditions are all
  satisfied), AliasConditionState following, reskin inheritance.
- zhe/render3d/UnitAnimation.kt — wheel support: TIREnn/WHEEL pivots join
  the rig's articulated set (wheelJoints + per-joint radius measured from
  subtree mesh extents), the pose composer takes wheelAngleRad and rotates
  wheel joints about the world axle (+Y, model space) through the same
  bind-conjugation machinery as turret pitch; tread scroll channel:
  UnitPose.treadScrollUv + UnitPoseComposer.treadOffset (distance/repeat
  wrapped to [0,1)) — the packed instance format is unchanged; the GL
  layer consumes the channel when app integration lands.

## Proven vs assumed
- PROVEN from data: template/FXList censuses above (parser-verified counts
  in tests); wheel axle: rotation about world +Y through the joint via bind
  conjugation is correct for ANY bind orientation (same math the turret
  pitch path already proves vertex-for-vertex); TIREnn pivots exist on 30+
  models (slice-16 census).
- ASSUMED (documented, presentation-only): Gravity sign (positive Gravity
  accelerates particles toward -Z/ground); VelOutwardOther treated as the
  outward speed's second sample axis (radial plane component); one-shot
  systems emit a single burst cycle; STREAK/VOLUME_PARTICLE/DRAWABLE types
  simulate as point particles (their ribbon/volume rendering is a GL-layer
  concern); wind fields are parsed and stored but not applied (no global
  wind state exists in the engine yet).
- DEFERRED, unchanged: infantry vertex skinning (bind pose), one-shot
  UNTRIGGERED clips still held at bind pose (their triggers — deployment
  etc. — are sim states the kernel does not model yet).
