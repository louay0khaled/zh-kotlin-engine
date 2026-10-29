# Slice 29 — integration notes (branch slice29-ocl-powers, base 1190bf9)

Companion to `slice29-ocl-census.md` (the Phase-1 census + decision
table; every verdict below is argued there from the retail data).

## What is live

Command-center General's powers whose ObjectCreationList payloads the
kernel can honestly express, wired through the existing session
SpecialPower path (SelectionModel arms the button; the kernel
validates and fires):

- **DaisyCutter** (+ its SCIENCE_MOAB **MOAB** UpgradeOCL variant) —
  delivered bomb: flight derived from the transport's resolved speed
  and the CREATE_AT_EDGE_NEAR_SOURCE edge rule, then the gas
  SlowDeath schedule (flame MIDPOINT at +500 ms, detonation FINAL at
  +1000 ms, both weapons verbatim). MOAB: one impact of
  MOABDetonationWeapon at flight end.
- **Paradrop** (America 5/10/10+10 Rangers; Infa minigunners; Tank
  BattleMasters) — the payload units spawn for the firing player at
  the target after the cargo flight, in a deterministic square-ring
  formation.
- **EmergencyRepair** (levels 1/2/3 = 100/200/300) — one-burst heal of
  the firing player's VEHICLE-kind entities within radius 100, at
  launch (the marker's lifetime is 0 in the data).
- By the same generic chain rules: **AnthraxBomb** (+gamma file
  layering, see census §4), **BlackMarketNuke**, **RebelAmbush**.

Mechanics added, all data-shaped:

- `TemplateDb.specialPowers` (SpecialPower.ini catalog: reload +
  RequiredScience) and per-template `generalPowers` /
  `generalPowerRefusals` resolved in the loader by a chain resolver
  over the OCLs (DeliverPayload detonation chains gated to PROJECTILE
  payloads, spawnable-unit payloads, CreateObject markers classified
  by their behaviour modules). TemplateStore format bumped to v3.
- Per-player per-power timers on `SimPlayer` (the retail
  SharedSyncedTimer model): a power accrues only while unlocked
  (RequiredScience owned or none) and a completed carrier structure
  is alive; firing picks the first owned UpgradeOCL variant (retail
  lists them strongest-first) else the base OCL, resets the timer,
  and logs `GP_LAUNCHED` (`GP_CHARGED` on reaching full).
- The whole mechanic is gated behind `Simulation(generalPowerTemplates)`,
  empty by default — the slice-17/20/28 opt-in pattern. GameSession
  passes the real catalog.

## What still refuses, by name (and why)

- **SpectreGunship** — not an OCL power: SpectreGunshipDeploymentUpdate,
  an orbiting dual-weapon aircraft behaviour the kernel does not have.
- **A10ThunderboltMissileStrike** (and NapalmStrike, ArtilleryBarrage) —
  the delivery aircraft's own strafing fire is part of the payload;
  no aircraft strafe/formation behaviour exists.
- **LeafletDrop**, **EMPPulse** — disable-only effects; no disabled status.
- **SpyDrone**, **SpySatellite**, **RadarVanScan** — shroud/stealth-only
  sensors; the kernel has no shroud or stealth model (the drone is
  immobile and unarmed in the data: spawning its body would be a
  decorative fake).
- **ClusterMines** — GenerateMinefieldBehavior; no minefield model.
- **CarpetBomb / ChinaCarpetBomb** — multi-bomb scattered sticks
  (DropVariance); no delivery-run scatter model. **CrateDrop** — no
  crate-pickup model. **Frenzy** — no buff model. **GPSScrambler** —
  no stealth model. **SneakAttack** — tunnel-network transit unmodeled.
- Corpus census (retail extract, loader-measured): **80 powers
  resolved, 108 refused by name** across all faction command centers
  and the radar van.

## Verification found + fixed during the slice

- The BattleMaster (tank paradrop) payload carries its own death
  weapon; the first resolver cut let the detonation chain claim it
  and refused the power as a "scattered stick". Fix: detonation
  chains are gated to PROJECTILE payloads (census §4). The symmetric
  hole (a chain-less projectile falling into the spawn branch —
  NapalmMissile) was caught in the same audit and closed.

## Gates

- `./build.sh`: EXIT 0 — **2324/2324 checks** (2208 slice-28 + 116 new).
- Six probe digests, retail + patched configs: bit-identical to the
  slice-28 values (the mechanic is opt-in and fires only when invoked).
- Android compile (standing recipe: app sources + engine packages,
  Main.kt excluded, android-34): 0 errors, 9 pre-existing
  Pathfinding.kt warnings.

## Remaining deferrals this slice names but does not build

The unblocking mechanisms, in order of powers unblocked (census §6):
a shroud/vision model (SpySatellite, SpyDrone, RadarVanScan); a
disabled status (LeafletDrop, EMPPulse); an aircraft delivery
behaviour (SpectreGunship, A10, NapalmStrike, ArtilleryBarrage, and
it would retire the flight-scheduling abstraction); then buff,
stealth, minefield, crate-pickup and tunnel-transit systems. Also
unchanged from slice 28: science points have no XP/rank earning
system (session grant only), so in a real match these powers unlock
only where a scenario/session grants the sciences.
