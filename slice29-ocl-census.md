# Slice 29 — OCL General's powers: retail census + resolution decisions

Phase 1 of slice 29 (study before code). Every fact below was read from the
retail extract set in `out/extract/` (the same corpus `TemplateDb.load`
parses) on 2026-10-29. No number is from memory; file names are the
`Data_INI_*` extracts.

## 0. Why these powers refuse today

`Templates.kt` resolves a structure's superweapon only from an
`OCLSpecialPower` module whose OCL contains an `Attack` child (the SCUD
pattern) or a `FireWeapon` child (the NUKE pattern), and only when the
object carries exactly one candidate. A command center carries *many*
`OCLSpecialPower` modules whose OCLs are `DeliverPayload` / `CreateObject`
chains, so every command-center power falls through to
`PressResult.Unsupported` in `SelectionModel`. This census classifies each
such module's chain against the mechanisms the kernel already has.

## 1. Kernel mechanism inventory (what "resolvable" may use)

Verified in `zhe/sim/Simulation.kt` / `zhe/game/*` at 1190bf9:

| Mechanism | Kernel form today |
|---|---|
| Spawn a player-owned unit at a point | `Simulation.spawn(template, ownerId, x, y)` (production/probes use it) |
| Area damage of a resolved weapon at a point, on a schedule | `PendingImpact` + `applySuperweaponImpact` → `dealDamage` (armor per victim, friendlies included — the standing splash rule) |
| One-burst heal of own units | Health is `Entity.healthMilli` capped at `template.maxHealthMilli`; repair exists as builder→structure trickle (`advanceConstructionAndRepairs`). A burst heal is the same state change applied once — no new system |
| Per-player science ownership | `Simulation.scienceOwned` (slice 28) — gates sciences and `UpgradeOCL` variants |
| Timers | Per-entity `swChargeTicks` for the one structure superweapon; nothing per-player-per-power yet (see §5) |

**Absent from the kernel (grep-verified over `zhe/sim` + `zhe/game`):**

- **No shroud / fog-of-war state at all.** `visionRangeMilli` feeds only
  weapon acquisition and guard scans of *armed* units. There is nothing
  for a `DynamicShroudClearingRangeUpdate` to clear.
- **No stealth model** (no stealth flag, no detector logic).
- **No disabled/stunned status** (no entity state that suppresses orders
  or weapons for a duration).
- **No buff model** (no `WeaponBonusUpdate` equivalent).
- **No mine / minefield model** (no proximity-trigger entities).
- **No crate-pickup model**, **no tunnel-network transit**
  (`TunnelContain` unmodeled for every tunnel), **no aircraft
  orbit/strafe behaviour** (no flying delivery entity of any kind —
  slice 20 already abstracts superweapon *delivery* into scheduled
  impacts with data-anchored timing).

Resolution principle (slice-20/28 precedents applied): a power resolves
only if its **payload effect** — not its delivery — is expressible with
the mechanisms above, with every number traced to the data. Delivery may
be scheduled (the nuke/SCUD precedent); payload may never be dropped or
invented. Random retail values collapse to their deterministic authored
centre, as slices before did (`DelayBetweenShots` Min/Max, the SCUD
scientist count). Anything else refuses **by name**, with the missing
mechanism named.

## 2. The delivery-timing derivation (used by every DeliverPayload power)

The resolved `DeliverPayload` modules use `CreateLocation =
CREATE_AT_EDGE_NEAR_SOURCE`: the transport spawns at the map edge nearest
the firing structure and flies to the target at its locomotor speed.
Both transports of the resolved powers resolve a real speed through the
existing template layer:

- `AmericaJetB52` — `B52Locomotor`, `Speed = 125` (`Data_INI_Locomotor.ini`)
- `AmericaJetCargoPlane` — same `B52Locomotor`, `Speed = 125`
- `GLAJetCargoPlane` / `ChinaJetCargoPlane` — resolved per template the
  same way (the resolver reads the *transport template's* resolved
  `speedMilliPerSec`; a transport with no resolved speed refuses by name)

So flight time is **derived, not invented**: distance from the
playable-area edge point nearest the source structure to the target,
divided by the transport template's resolved speed, converted with the
kernel's own `msecToTicks`. This is the same class of anchor as the
nuke's `SpecialSpeedTime` flight (slice 20). What it does *not* model,
stated plainly: the transport is not a live entity, so it cannot be shot
down en route (retail can shoot the B52/C-130 down and cancel the
delivery). That is a delivery detail of the same class the kernel
already abstracts for the nuke missile; the payload itself is exact.

## 3. The eight assigned powers — full chains and verdicts

Carrier for all eight: `AmericaCommandCenter` in
`Data_INI_Object_FactionBuilding.ini` (general variants — AirF/Infa/
Tank/Slth/Early command centers — carry the same modules with
general-specific `SpecialPower` templates and OCL names; resolution is
per module, so they inherit the verdicts below mechanically).

### 3.1 DaisyCutter — `SuperweaponDaisyCutter` → IMPLEMENT (area damage)

- Module: `OCLSpecialPower`, `OCL = SUPERWEAPON_DaisyCutter`,
  `UpgradeOCL = SCIENCE_MOAB SUPERWEAPON_MOAB`,
  `CreateLocation = CREATE_AT_EDGE_NEAR_SOURCE`.
- SpecialPower (`Data_INI_SpecialPower.ini`): `ReloadTime = 360000`,
  `RequiredScience = SCIENCE_DaisyCutter`, `RadiusCursorRadius = 170`.
- OCL (`Data_INI_ObjectCreationList.ini`): one `DeliverPayload` —
  `Transport = AmericaJetB52`, `Payload = DaisyCutterBomb`,
  `DeliveryDistance = 140`, decal radius 170.
- Payload chain (`Data_INI_Object_WeaponObjects.ini`): `DaisyCutterBomb`
  (PROJECTILE) → `HeightDieUpdate.TargetHeight = 50` → `CreateObjectDie`
  → `CreationList = OCL_DaisyCutterExplode` → `CreateObject DaisyCutterGas`
  → its `SlowDeathBehavior` (`DestructionDelay = 1000`,
  `DestructionDelayVariance = 100`): `Weapon FINAL =
  DaisyCutterDetonationWeapon`, `Weapon MIDPOINT =
  DaisyCutterFlameWeapon`.
- Weapons (`Data_INI_Weapon.ini`): `DaisyCutterDetonationWeapon` —
  2000 EXPLOSION, radius 100, `RadiusDamageAffects = ALLIES ENEMIES
  NEUTRALS`; `DaisyCutterFlameWeapon` — 5 FLAME, radius 100 (the file's
  own comment: just a flame spot).
- **Model:** two scheduled area impacts of the two resolved weapons at
  flight-time + 500 ms (MIDPOINT) and + 1000 ms (FINAL) — the
  `DestructionDelay` and its midpoint are authored numbers;
  `DestructionDelayVariance` is retail randomness and collapses to the
  authored base, per precedent.
- **MOAB upgrade variant:** player owning `SCIENCE_MOAB` fires
  `SUPERWEAPON_MOAB` instead: `Transport = AmericaJetB3`, `Payload =
  MOAB`, `DeliveryDistance = 160`; `MOAB` detonates via
  `FireWeaponWhenDeadBehavior` → `MOABDetonationWeapon` — 2000
  EXPLOSION, radius 150, `ShockWaveRadius = 200` — i.e. the kernel's
  existing death-weapon prepass resolves it directly. One impact at
  flight time (no gas delay in its data).

### 3.2 Paradrop — `SuperweaponParadropAmerica` → IMPLEMENT (spawn units)

- Module: `OCLSpecialPower`, base `OCL = SUPERWEAPON_Paradrop1`,
  `UpgradeOCL = SCIENCE_Paradrop2 SUPERWEAPON_Paradrop2`,
  `UpgradeOCL = SCIENCE_Paradrop3 SUPERWEAPON_Paradrop3` (the resolver
  takes the highest owned), `OCLAdjustPositionToPassable = Yes`,
  `CreateLocation = CREATE_AT_EDGE_NEAR_SOURCE`.
- SpecialPower: `ReloadTime = 240000`, `RequiredScience =
  SCIENCE_Paradrop1`, cursor radius 50.
- OCLs: `DeliverPayload`, `Transport = AmericaJetCargoPlane`,
  `PutInContainer = AmericaParachute`, `PreOpenDistance = 300`;
  payload `AmericaInfantryRanger 5` (L1, `DropDelay = 150`),
  `AmericaInfantryRanger 10` (L2, `DropDelay = 80`), L3 = **two**
  `DeliverPayload` children of 10 each (two planes, 20 Rangers).
- **Model:** at flight time, spawn the payload infantry for the firing
  player at the target, in a deterministic formation: rings around the
  target at each unit's own body diameter (retail scatters them by
  parachute with `DropVariance`-class randomness; the kernel collapses
  placement to a formation, the same determinism precedent). The
  parachute container and descent are delivery/presentation; the
  payload — armed Rangers on the ground, fighting with their kernel
  weapons from that tick — is exact.
- Same pattern resolves the China variants mechanically:
  `Infa_SuperweaponInfantryParadrop` (`ChinaInfantryInfantry` —
  actually `ChinaInfantryRedguard` per its OCL payload — resolved from
  data, not assumed) and `Tank_SuperweaponTankParadrop` (a vehicle
  payload — spawn does
...[truncated 11485 chars] not care).

### 3.3 EmergencyRepair — `SuperweaponEmergencyRepair` → IMPLEMENT (area heal)

- Module: `OCLSpecialPower`, base `OCL = SUPERWEAPON_RepairVehicles1`,
  `UpgradeOCL` → L2 under `SCIENCE_EmergencyRepair2`, L3 under
  `SCIENCE_EmergencyRepair3`, `CreateLocation = CREATE_AT_LOCATION`.
- SpecialPower: `ReloadTime = 240000`, `RequiredScience =
  SCIENCE_EmergencyRepair1`, cursor radius 100.
- OCLs: one `CreateObject` of `RepairVehiclesInArea_InvisibleMarker_Level{1,2,3}`,
  Count 1.
- Markers (`Data_INI_Object_System.ini`): `AutoHealBehavior` —
  `HealingAmount = 100 / 200 / 300`, `HealingDelay = 1`,
  `Radius = 100.0`, `KindOf = VEHICLE`, `SingleBurst = Yes`,
  `StartsActive = Yes`; `DeletionUpdate` Min/MaxLifetime = 0 (one pulse,
  then gone). The marker belongs to the firing player; retail
  `AutoHealBehavior` heals friendly objects, and the kernel models no
  alliances beyond ownership — so: **the firing player's** `VEHICLE`
  entities within 100 of the target, +amount, capped at max health.
- **Model:** immediate one-burst heal at launch (no transport, lifetime
  0 — delay 0 is the data). The invisible marker object itself is never
  spawned (INERT/visual bookkeeping; spawning it would add a fake entity).

### 3.4 SpyDrone — `SpecialPowerSpyDrone` → REFUSE BY NAME

- Module: `OCLSpecialPower`, `OCL = SUPERWEAPON_SpyDrone`,
  `CreateLocation = CREATE_ABOVE_LOCATION`. SpecialPower:
  `ReloadTime = 90000`, `RequiredScience = SCIENCE_SpyDrone`.
- OCL: `CreateObject AmericaVehicleSpyDrone`, Count 1.
- The drone (`Data_INI_Object_AmericaVehicle.ini`): real body (200 HP,
  `AirplaneArmor`), but `SpyDroneLocomtor` has **Speed = 0**, it carries
  **no weapon**, and its entire behaviour set beyond existing is
  `DynamicShroudClearingRangeUpdate` (FinalVision 250) +
  `StealthDetectorUpdate` + `StealthUpdate` (itself stealthed).
- Verdict logic: `spawn` exists, but a spawned drone would be an
  immobile, unarmed entity that performs **no** kernel function — its
  vision feeds nothing (kernel vision serves armed units only), and the
  two systems it exists for (shroud, stealth) do not exist in the
  kernel. Spawning the body would be a decorative fake success.
  **Refused by name** until a shroud/vision model exists (§6).

### 3.5 SpySatellite — `SpecialPowerSpySatellite` → REFUSE BY NAME

- Module: `OCLSpecialPower`, `OCL = SUPERWEAPON_SpySatellite`,
  `CreateLocation = CREATE_AT_LOCATION`. SpecialPower: `ReloadTime =
  60000`, **no RequiredScience**, cursor radius 300.
- OCL: `CreateObject SpySatellitePing`, Count 1.
- The ping (`Data_INI_Object_System.ini`): `KindOf = NO_COLLIDE
  IMMOBILE UNATTACKABLE INERT`, `ImmortalBody`, MaxHealth 1; behaviours
  are only `DynamicShroudClearingRangeUpdate` (FinalVision grows to 300
  over 1000 ms, holds ~10000 ms, shrinks 5000 ms), `StealthDetectorUpdate`,
  and `DeletionUpdate` (lifetime 13000 ms).
- Its *only* effects are temporary reveal + stealth detection. No shroud
  model → nothing to express. **Refused by name** (§6).

### 3.6 A10ThunderboltMissileStrike — REFUSE BY NAME

- Module: `OCLSpecialPower`, base `OCL =
  SUPERWEAPON_A10ThunderboltMissileStrike1`, `UpgradeOCL` → L2/L3
  under `SCIENCE_A10ThunderboltMissileStrike2/3`,
  `CreateLocation = CREATE_AT_EDGE_NEAR_SOURCE`. SpecialPower:
  `ReloadTime = 240000`, `RequiredScience =
  SCIENCE_A10ThunderboltMissileStrike1`, cursor radius 50.
- OCLs differ only by `FormationSize = 1 / 2 / 3`: `DeliverPayload`,
  `Transport = AmericaJetA10Thunderbolt`, `FormationSpacing = 35.0`,
  `DropDelay = 500`, `DeliveryDistance = 450`,
  `VisibleItemsDroppedPerInterval = 2`, `VisibleNumBones = 6`,
  `VisiblePayloadTemplateName = A10ThunderboltMissile`,
  `VisiblePayloadWeaponTemplate = A10ThunderboltMissileWeapon`,
  `DiveStartDistance = 500`, `DiveEndDistance = 300`,
  `StrafingWeaponSlot = PRIMARY`, `StrafeLength = 450`.
- The missile weapon resolves cleanly (`A10ThunderboltMissileWeapon`:
  200 EXPLOSION, radius 50). But the power's delivery platform is itself
  a weapon: the A10 (600 HP, locomotor speed 120) **strafes** the
  target with its PRIMARY `A10ThunderboltVulcan` (10 SMALL_ARMS,
  radius 4, `DelayBetweenShots = 60`, range 450) along the 450-long
  strafe while diving 500→300 and dropping its missiles at targets in
  the area. Missile count/placement and vulcan damage both depend on
  the aircraft's flown path and per-target engagement — and the vulcan
  is roughly a third of the power's damage. Resolving "missiles only"
  would silently drop payload (§1 principle); scheduling the strafe as
  invented area ticks would fabricate numbers no file contains.
  **Refused by name**: needs an aircraft strafe/delivery behaviour (§6).
  (Same class: `SuperweaponNapalmStrike` — `FireWeapon = Yes`, its
  `NapalmMissile` object carries no detonation weapon at all; and
  `SuperweaponArtilleryBarrage` — `Transport = ChinaArtilleryCannon`,
  `FormationSize = 12/24/36` visible shells, `WeaponErrorRadius = 100`.)

### 3.7 LeafletDrop — `SuperweaponLeafletDrop` → REFUSE BY NAME

- Module: `OCLSpecialPower`, `OCL = SUPERWEAPON_LeafletDrop`,
  `CreateLocation = CREATE_AT_EDGE_NEAR_SOURCE`. SpecialPower:
  `ReloadTime = 300000`, `RequiredScience = SCIENCE_LeafletDrop`.
- OCL: `DeliverPayload`, `Transport = AmericaJetB52`, `Payload =
  LeafletContainer`, `DeliveryDistance = 160`.
- `LeafletContainer` → `HeightDieUpdate.TargetHeight = 5` →
  `LeafletDropBehavior`: `DisabledDuration = 20000`, `Delay = 2500`,
  `AffectRadius = 110.0`. Its only effect is disabling enemy units in
  the radius for 20 s. **The kernel has no disabled status.**
  **Refused by name** (§6).

### 3.8 SpectreGunship — `SuperweaponSpectreGunship` → REFUSE BY NAME

- **Not an OCL power at all.** The command center carries
  `Behavior = SpectreGunshipDeploymentUpdate`: `SpecialPowerTemplate =
  SuperweaponSpectreGunship`, `GunshipTemplateName =
  AmericaJetSpectreGunship`, `AttackAreaRadius = 200`,
  `CreateLocation = CREATE_AT_EDGE_FARTHEST_FROM_TARGET` (plus a
  `SpecialAbility` module naming the same template). SpecialPower:
  `ReloadTime = 240000`, `RequiredScience = SCIENCE_SpectreGunshipSolo`
  (AirF variant: `AirF_SuperweaponSpectreGunship`, 180000,
  `SCIENCE_SpectreGunship1`).
- The gunship's own `SpectreGunshipUpdate`
  (`Data_INI_Object_AmericaAir.ini`): `GunshipOrbitRadius = 250`,
  `OrbitTime = 15000`, `AttackAreaRadius = 200`,
  `HowitzerWeaponTemplate = SpectreHowitzerGun`,
  `HowitzerFiringRate = 300`, `GattlingTemplateName =
  SpectreGunshipGattlingCannon`, plus targeting-reticle and strafing
  parameters: a persistent aircraft that enters, **orbits the target
  for 15 s firing two weapon systems at targets inside the area**, then
  leaves.
- Spawning the gunship template would produce a static, silent aircraft
  — the power in name only. **Refused by name**: needs an orbit +
  attack-area aircraft behaviour (§6).

## 4. The rest of the corpus — same rules, mechanical verdicts

The resolver is generic over `OCLSpecialPower` modules (every faction's
command centers, plus the radar van), so every other General's power is
classified by the same chain rules. Spot-verified chains:

| Power | Chain pattern | Verdict |
|---|---|---|
| AnthraxBomb (+Gamma OCL) | DeliverPayload, count 1, payload `FireWeaponWhenDead` → `AnthraxBombWeapon` / `AnthraxGammaBombWeapon` | **IMPLEMENTED** (bomb pattern) |
| BlackMarketNuke | DeliverPayload, count 1, death weapon `BlackMarketNukeWeapon` | **IMPLEMENTED** (bomb pattern) |
| ScudStorm / NeutronMissile / CruiseMissile | Their `OCLSpecialPower` modules sit on their own **structures and missiles** (GLAScudStorm, ChinaNuclearMissileLauncher, SupW launchers, the missile objects) — never on a command center (carrier census verified) | NOT General's powers: the slice-20 structure path owns them. The slice-29 general pass skips any module whose power the carrier already resolves as its structure superweapon, and refuses `Attack`/`FireWeapon`-pattern OCLs by name if one ever appears on a carrier without a structure spec — one owner per pattern, no double semantics |
| RebelAmbush 1/2/3 | `CreateObject GLAInfantryRebel` × 4/8/16, `SpreadFormation` | **IMPLEMENTED** (spawn pattern; formation per §3.2) |
| EMPPulse | Payload `EMPPulseBomb` → `CreateObjectDie` → `OCL_EMPPulseEffectSpheroids` (visual spheroid only); effect = EMP disable | REFUSE — no disabled status |
| ClusterMines | Payload `ClusterMinesBomb` carries `GenerateMinefieldBehavior` | REFUSE — no minefield model |
| CarpetBomb / ChinaCarpetBomb | Payload resolves a death weapon but count is 15 / 10 with `DropVariance` | REFUSE — scattered stick along the delivery run; no delivery-run scatter model (count-1 bombs resolve; multi-bomb sticks do not) |
| CrateDrop | `Payload = 200DollarCrate 10` | REFUSE — no crate-pickup model (+ scatter) |
| Frenzy 1/2/3 | `CreateObject Frenzy_InvisibleMarker_Level{1,2,3}` → `WeaponBonusUpdate` (DAMAGE/ROF buff) | REFUSE — no buff model |
| GPSScrambler | `CreateObject GPSScrambler_InvisibleMarker` → `GrantStealthBehavior` | REFUSE — no stealth model |
| RadarVanScan (radar van, not a CC) | `CreateObject RadarVanPing` — INERT/IMMOBILE/UNATTACKABLE marker, shroud-only | REFUSE — no shroud model |
| SneakAttack | `CreateObject GLASneakAttackTunnelNetwork` (`TunnelContain`) | REFUSE — tunnel-network transit unmodeled |
| DetonateDirtyNuke and other non-CC special modules | Not `OCLSpecialPower` deliveries from a command center | Out of scope; unchanged behaviour |

**Resolver rule pinned by the corpus:** the detonation chains apply
only to PROJECTILE payloads. A delivered live unit may carry its own
death weapon (the BattleMaster's death explosion) — that is the unit
dying, not the delivery's effect, and must never reclassify a paradrop
as a bomb. (Found in slice-29 verification: the tank paradrop was
initially refused through exactly this confusion; the gate fixed it.
The symmetric error — a projectile with no detonation chain falling
into the spawn branch — was caught in the same audit: spawn requires a
non-projectile body.)

One observed layering artifact, inherited from the slice-20 pre-pass
and deliberately not re-litigated here: `objectDeathWeapon` takes an
object's FIRST `FireWeaponWhenDeadBehavior` across the layered object
files, so on the Chemical general's carriers the base AnthraxBomb
power resolves the gamma death weapon (his file redefines the bomb
with the gamma module first — matching that general's stronger
anthrax). Changing the shared pre-pass is out of slice 29's scope.

## 5. Charge/timer design (the one architectural gap)

Retail power timers are **per player per power** (`SharedSyncedTimer =
Yes` in every template above): the timer belongs to the science, not to
a structure; the command center is the delivery module's home. The
kernel has only the per-structure `swChargeTicks`.

Slice 29 model (minimal, data-shaped):

- `ObjectTemplate` gains `generalPowers: List<GeneralPowerSpec>` —
  resolved modules (power name, required science, reload from the
  `SpecialPower` template, create location, variants base +
  `UpgradeOCL` pairs, and the resolved effect) — and
  `generalPowerRefusals: Map<String, String>` (power name → the named
  reason from §3/§4). The existing single `superweapon` spec is
  untouched.
- Charge state lives on `SimPlayer`: power name → ticks charged. A
  power accrues charge only while **unlocked** (its `RequiredScience`
  owned, or none declared) **and** a carrier structure (alive,
  completed, template carries the power) exists — the delivery module
  lives on the carrier, per the data. Firing resets that power's
  charge to 0. This matches retail closely enough to state honestly:
  retail starts the timer at science acquisition; the kernel's
  unlock-and-carrier gate is the same condition from the other side.
- **Digest safety:** the whole mechanic is gated behind a new
  `Simulation` constructor parameter (`generalPowerTemplates`, the
  `TemplateDb.specialPowers` catalog) that defaults to EMPTY — the
  slice-17/20/28 opt-in pattern. Probes construct `Simulation` without
  it, so no charge accrues, no event logs, no entity spawns there:
  standard digests cannot move. `GameSession` passes the real catalog,
  exactly as it passes `scienceCatalog`.

Firing path (session): `SelectionModel` SPECIAL_POWER buttons on a
structure whose template carries the named power as a resolved general
power arm and dispatch a new `OrderIntent.GeneralPower`; refusal cases
(unresolved power, resolved power on the wrong structure, charge not
full, science missing) return `Unsupported`/`Rejected` **naming the
power and the reason** — never a substitute order. `Simulation`
re-validates everything (owner, carrier alive/completed, unlock,
charge) before applying the effect.

## 6. Smallest unblocking mechanisms for the refused powers (design note)

In order of powers unblocked per mechanism:

1. **Shroud/vision model** (unblocks SpySatellite, SpyDrone,
   RadarVanScan): a per-player revealed-cell grid over the map +
   per-entity vision contribution. The kernel has no hidden-information
   concept anywhere (AI and snapshot both see everything), so this is a
   presentation/AI-visibility feature, not a small kernel patch — it
   should be its own slice with its own honesty review.
2. **Disabled status** (unblocks LeafletDrop, EMPPulse): one entity
   field (`disabledUntilTick`) honoured by the order/weapon paths and
   the AI. Small and self-contained.
3. **Aircraft delivery behaviour** (unblocks SpectreGunship, A10,
   NapalmStrike, ArtilleryBarrage; also removes the §2 transport
   abstraction): a live transport entity that flies edge→target,
   performs its delivery action (drop payload items / strafe slot /
   orbit-and-fire), and exits. The biggest of the three; Spectre
   additionally needs the orbit + dual-weapon attack-area update.
4. Buff markers (Frenzy), stealth (GPSScrambler), minefields
   (ClusterMines), crate pickup (CrateDrop), tunnel transit
   (SneakAttack): each is a standalone system; none is a prerequisite
   for the others.
