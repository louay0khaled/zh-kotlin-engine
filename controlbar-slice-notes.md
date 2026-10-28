# Parity slice (Track B) — the original in-match ControlBar + command/selection model

Device verdict that opened this slice (2026-10-27, build #59): loading
is fast now, but gameplay does not resemble the traditional game —
no original in-match ControlBar, no traditional select/order/build
flow. This slice builds the ENGINE/GUI side of that interface from
the game's own definition files (no invented HUD, nothing in
android/ yet — app wiring is a later step).

## Census (real ZH data, gated by probe-src/ControlBarProbe.kt)

**The bar — `Window\ControlBar.wnd` (WindowZH.big):**
- 98 windows (USER 31, PUSHBUTTON 44, STATICTEXT 21, ENTRYFIELD 1,
  PROGRESSBAR 1), design surface 800×600.
- ButtonCommand01..14 all present (two rows of seven 50×44 buttons
  inside CommandWindow 189,492–606,592); ButtonQueue01..09 in the
  ProductionQueueWindow; CameoWindow 622,484–713,553 inside
  WinUnitSelected 621,483–762,592; MoneyDisplay, PowerWindow,
  UnderConstructionWindow, LeftHUD/RightHUD, ButtonOptions,
  ButtonIdleWorker, ButtonPlaceBeacon, ButtonGeneral present.
- Bar art resolves 27/28 locally through the MappedImage chain.

**Schemes — `Data\INI\ControlBarScheme.ini`:**
- 15 schemes layered (Default from base Ini.big + 14 ZH: America,
  GLA, China, Observer + 10 challenge generals), each 800×600,
  9 named regions (MinMax/General/UAttack/Options/Worker/Chat/
  Beacon/PowerBar/Money), 6 RGBA border colors, 1 ImagePart
  (the faction base frame), queue-button image SCBigButton.

**Command system — CommandButton.ini / CommandSet.ini:**
- 820 CommandButton blocks; kind census: UNIT_BUILD 259,
  DOZER_CONSTRUCT 192, SPECIAL_POWER 83, PURCHASE_SCIENCE 82,
  PLAYER_UPGRADE 58, OBJECT_UPGRADE 37, FIRE_WEAPON 15, plus
  STOP/SELL/GUARD/SET_RALLY_POINT singletons and ~20 rare kinds.
  Fields: ButtonImage 808, ButtonBorderType 774, TextLabel 734,
  DescriptLabel 735, Object 462, Options 216, SpecialPower 133,
  Science 121, Upgrade 109.
- 472 CommandSet blocks, 3,107 slot references, 756 distinct
  buttons referenced. Slots are SPARSE by design — system buttons
  sit on 11/13/14 (AttackMove/Guard/Stop in the generic sets;
  rally on 13, sell on 14 in factory sets) — and exactly 7 sets
  use a slot 15 the .wnd does not draw (six science-rank sets +
  Slth_GLAArmsDealerCommandSet).
- Resolved pages (all with 0 missing buttons, labels 70/70 found
  in generals.csf, every button image defined in MappedImages):
  AmericaVehicleDozer 12 (slots 1–9,11,13,14; 11 constructs +
  FIRE_WEAPON mine-clear on 14), AmericaWarFactory 12,
  AmericaBarracks 9, AmericaCommandCenter 11 (1 build + 8
  SPECIAL_POWER + rally + sell), GLAInfantryWorker 12,
  GLAArmsDealer 14 (the only full page), AmericaTankCrusader
  sparse 1,2,3,11,13,14 (3 drone builds + system buttons).
- Icon textures: 19/69 resolved locally, 50 MAPPED_NO_TEXTURE —
  the definitions exist but the cameo texture files
  (SAUserInterface512_*.tga family) are absent from the locally
  available archives. Data availability, not a resolution failure:
  with the full game folder the same chain resolves them (the
  bar's own SAControlBar512 art resolves locally, 27/28).

## Built

- `zhe.gui.ControlBarScheme` — typed schemes (side, creation res,
  regions, colors, image/animating parts, image fields; raw fields
  preserved).
- `zhe.gui.ControlBarModel` — the bar model over slice-23's menu
  model: 14 command slots + 9 queue slots with rects, named
  sub-windows, scheme attached.
- `zhe.gui.CommandButtonDb` + `CommandSetResolver` — the full
  button corpus (all fields, not the kernel's filtered product
  view) and per-template pages: base set via the template's
  `CommandSet` field, effective set via the existing ResearchGraph
  CommandSetUpgrade swaps; labels from generals.csf (key-tail
  fallback), icons via the MappedImage chain, sparse slots and
  missing buttons kept visible.
- `zhe.game.SelectionModel` — selection (own/alive only, additive,
  select-all-of-type, prune, primary) + order intents dispatched
  ONLY through the existing GameSession API + bar-button presses:
  immediate (UNIT_BUILD→enqueueProduction, upgrades→
  enqueueResearch, STOP→orderStop, DOZER_CONSTRUCT_CANCEL on a
  selected site→orderCancelConstruction) and armed-targeting
  (DOZER_CONSTRUCT→orderBuild, SET_RALLY_POINT→setRallyPoint,
  ATTACK_MOVE→orderAttackMove, completed by the next ground
  click). Right-click equivalents issue on the selection directly.

## Proven vs gaps

Proven by tests/probe on real data: bar census + slot rects;
scheme census; resolution of 7 real templates' pages (counts, slot
layouts, kind sequences, label coverage 70/70, 0 missing buttons,
0 undefined icons); selection transitions on a synthetic session
(produce via press — queue and cash move; rally arm→complete;
attack-move arm→complete with the session's own formation offset;
stop returns the unit to Idle).

GAPS — order types the session/kernel lacks, modeled as intents
that return Unsupported (never faked, never re-mapped):
- GUARD family: kernel `Order` is only Idle/MoveTo/AttackMoveTo.
- SELL: no structure-removal/refund path exists in the kernel.
- CANCEL_UNIT_BUILD / CANCEL_UPGRADE: the factory queue is
  read-only through GameSession.
- PURCHASE_SCIENCE + command-center SPECIAL_POWER buttons: no
  science purchase and no targeted-power launch in GameSession
  (superweapon structures DO launch via the existing API and are
  modeled as an intent).
- FIRE_WEAPON / SWITCH_WEAPON / EVACUATE and the other rare kinds:
  no corresponding kernel orders.
- SelectionModel.barPage applies PLAYER-scope upgrade swaps from
  the snapshot; OBJECT-scope swaps need per-entity upgrade state
  EntityView does not publish (declared in the class doc).
- Slot 15 (7 sets) has no .wnd rect; app wiring must decide its
  fate explicitly.
- DOZER_CONSTRUCT_CANCEL pressed on a builder (rather than on its
  site) is Unsupported: GameSession cannot look a site up by
  builder.

## Not in this slice (by brief)

Android app wiring (rendering the bar, touch input), kernel order
additions (guard/sell/queue-cancel/sciences), the generals-powers
shortcut bars (GenPowersShortcutBar*.wnd — same .wnd machinery,
later), replay/diplomacy/chat windows.

---

# Slice 28 (Track B): ControlBar session-API gaps closed

Everything below was measured from the INI corpus in `out/extract`
before implementation; no number was guessed. Kernel changes are
additive: the six standing digests stay bit-identical at the
30-rate probe paths in BOTH retail and patched configs (verified
by the sim/game/build/skirmish probes, patched == retail), because
the new order/event/science state never occurs on probe paths and
`Simulation.snapshot()` appends science state only when non-empty.

## 1. GUARD family — implemented

- New kernel order `Order.GuardTo(x, y, radius = 0, pursue,
  flyingOnly)`: a stance that never self-clears.
- Engagement: the nearest damageable enemy (the kernel's standing
  `canDamage` rule) inside the guard radius of the ANCHOR and
  inside the guarder's own VisionRange. Radius 0 in the order
  means "use the guarder's VisionRange" (template field, INI).
- Pursue (retail `Command_Guard`): close to weapon AttackRange,
  then the loop's normal in-range auto-fire takes over.
  `GUARD_WITHOUT_PURSUIT`: never moves; fires only when a foe
  steps into weapon range (same order-agnostic in-range path).
  `GUARD_FLYING_UNITS_ONLY`: foe set restricted to AIRCRAFT
  kindOf templates. When the area is clear the guarder walks back
  to its anchor and holds within body radius + 5,000 milli
  (declared kernel margin constant, not a data value).
- Bar flow: all three retail buttons carry
  `Options = OK_FOR_MULTI_SELECT NEED_TARGET_POS` in
  CommandButton.ini — the press ARMS, the next ground tap anchors
  (same arm/complete machinery as attack-move).
- Not modeled (documented): guard-a-specific-OBJECT. The retail
  Guard button's own INI comment says the NEED_TARGET_OBJECT
  variant is "legal (thought currently not desired)" — the data
  ships the point form only, so only the point form exists here.
- Proof: kernel-level hermetic tests (SimTests `testSimGuard`:
  chase+engage, beyond-radius ignored, no-pursuit hold) plus
  session-level press/settle/return/no-pursuit/flying scenarios.
  The chase is proven at kernel level because a session world is
  never hermetic for it: a 250-unit guard radius contains a base
  from most of the map and the opponent economy keeps moving
  units through it.

## 2. SELL — implemented

- Refund rule, from GameData.ini: the file declares
  `SellPercentage = 50%` with its own comment "You get this
  percentage back of the cost to build" (a second constant,
  `RefundPercent = 50.0%`, agrees). Per-object override:
  `RefundValue` in the object block ("Sell value (0 = use
  default)" per Default_Object.ini). Corpus census: RefundValue
  is declared ONLY on supply centers and tunnel networks —
  AmericaSupplyCenter BuildCost 2000 / RefundValue 400,
  GLASupplyStash 1500 / 650, ChinaSupplyCenter 1500 / 450,
  GLATunnelNetwork 800 / 100 (plus general-variant copies).
  Everything else refunds BuildCost x SellPercentage.
- Unwind on sale (all through existing kernel paths): the
  factory queue is dropped WITHOUT refund (the slice-4
  destruction rule), builders repairing the structure are
  released, supply haulers depositing at it leave the loop, the
  footprint is unblocked, and power follows automatically
  (production/usage are live-derived every tick). A `Sold`
  event records tick/id/refund.
- Refusals (Rejected, never faked): not the human's structure,
  a mobile unit, a dead structure, a construction site.
- App: SELL press applies immediately on the selected structure;
  the refund is reported in the bar message ("refund N").

## 3. CANCEL_UNIT_BUILD / CANCEL_UPGRADE — implemented

- Session API `cancelQueueItem(factoryId, queueIndex)`; the bar
  presses cancel the primary factory's first queued item OF THAT
  KIND (the retail buttons are kind-specific:
  `Command_CancelUnitCreate` / `Command_CancelUpgradeCreate` in
  the CommandSet data). No item of that kind -> Rejected; the
  model never substitutes the other kind.
- Refund rule: there is NO production-cancel refund field
  anywhere in the INI corpus (GameData's only refund constants
  are the sell rule above), so the kernel's standing
  tick-fraction principle — the same one construction cancel
  uses since slice 17 — is applied and declared as a principle,
  not a data quote: an item that never started refunds its FULL
  cost; the in-progress head refunds
  cost x remainingTicks / totalTicks. This required
  `ProductionItem.totalTicks`, now recorded at enqueue.
- The app's ControlBar queue-slot tap now cancels for real
  through this path (it previously only showed a "queue is
  read-only" message): the tap enqueues a pending command, the
  loop thread issues CancelQueueItem through the SelectionModel,
  and the refund is surfaced in the bar message.

## 4. PURCHASE_SCIENCE — implemented (state), payloads bounded

- Science.ini is parsed into `TemplateDb.sciences`: 96 blocks —
  78 at `SciencePurchasePointCost = 1`, 18 at 0. The file's own
  comment states cost 0 means "not purchasable", NOT free; the
  parser follows the data (cost 0 = cannot be bought).
  Prerequisites are the whitespace-split `PrerequisiteSciences`
  list; `IsGrantable = Yes` gates the grant path.
- `purchaseScience` semantics: rejects unknown science, cost-0
  science, non-grantable science, already-owned science, unmet
  prerequisites (the refusal NAMES the first missing one), and
  insufficient points; on success it deducts the cost, records
  ownership, and logs `SciencePurchased`. The faction-intrinsic
  science (`SCIENCE_<faction>`) counts as owned, per the data's
  prerequisite chains (every purchasable science lists it first).
- Corpus shape: the 82 PURCHASE_SCIENCE buttons live ONLY in
  `SCIENCE_<FACTION>_CommandSetRank1/3/8` sets (plus challenge
  variants) — they resolve through the same CommandSetResolver
  as every other set (proven against the real corpus in tests).
- Documented boundary: science POINTS enter only via the session
  grant API (`grantSciencePoints` / `grantScience`). The kernel
  models no experience/rank progression, so rank sciences arrive
  by grant, exactly as a scenario or a future XP system would
  award them. Science OWNERSHIP state is real and persistent in
  the sim; the payload effects of General's powers are NOT
  modeled (see gap 6). The app has no Generals-powers screen;
  the purchase performs the real state change through any
  resolved page containing such a button.

## 5. TARGETED SPECIAL_POWER — implemented for superweapons

- Measured: the retail superweapon launch buttons ARE
  SPECIAL_POWER buttons naming exactly their structure's
  SpecialPowerTemplate — `Command_FireParticleUplinkCannon` ->
  `SuperpowerParticleUplinkCannon` (ParticleUplinkCannon),
  `Command_ScudStorm` -> ScudStorm, `Command_NeutronMissile` ->
  NeutronMissile; their Options include NEED_TARGET_POS +
  NEED_SPECIAL_POWER_SCIENCE.
- Bar flow: the press ARMS only when the button's named power
  equals the selected structure's resolved superweapon power;
  the next ground tap completes through the EXISTING
  superweapon-targeting flow (`LaunchSuperweapon` intent -> the
  slice-20 charge-gated launch). An uncharged structure rejects
  the launch; the charge is the gate.
- Still Unsupported, by name: the command-center General's
  powers on that same page (SpectreGunship, LeafletDrop,
  A10ThunderboltMissileStrike, Paradrop, SpyDrone,
  EmergencyRepair, DaisyCutter, SpySatellite). Their payloads
  are ObjectCreationList effects the kernel never resolved into
  specs, so there is no honest effect to execute; the model
  returns Unsupported naming this gap instead of arming a
  launch that would do nothing.
- Declared simplification: NEED_SPECIAL_POWER_SCIENCE gating is
  not applied to structure launches — per the slice-20 model the
  built structure + its charge is the gate.

## Cross-cutting

- New events `Sold`, `QueueCancelled`, `SciencePurchased`,
  `ScienceGranted`. AudioDirector counts all four as unmapped
  (no cue for them is named anywhere in the loaded audio data),
  following the slice-19/20 precedent: counted, never faked.
- TemplateStore binary cache FORMAT_VERSION 1 -> 2 (per-object
  RefundValue; sciences + SellPercentage in the db section);
  round-trip equality tests extended to cover both.
- Tests: 1,940/1,940 checks pass in this worktree's
  configuration (+130 over the pre-change code in the identical
  configuration; sections guarded on out/merged + data/*.big
  skip here exactly as they did before). All six digests
  verified bit-identical, retail and patched.
- Known pre-existing worktree-only failure, unrelated: the
  build.sh REPLAY VIDEO stage reads
  `out/Tournament Tundra-textured.png`, which the TEXTURED
  RENDER stage generates only when data/ texture archives
  exist; they don't in this worktree, so that stage skips and
  the replay stage throws. It touches no slice-28 path.
