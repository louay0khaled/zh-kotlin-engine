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
