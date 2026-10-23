# REA Retail Reference — Zero Hour `game.dat` ground truth for the Kotlin engine

Mined 2026-10-23 from the retail binary with the REA connector (rea-agents 6.7.0,
Ghidra 12.1.4), extending the phase-1 name map (`~/workspace/projects/rea-game/`).
Target: `Game_0_qnx0.dat`, PE32 x86, image base 0x400000,
SHA-256 `420fba1dbdc4c14e2418c2b0d3010b9fac6f314eafa1f3a101805b8d98883ea1`.

**How to read this document.** Every fact is graded:

- **PROVEN (retail)** — read directly from the retail binary's bytes, its string/xref
  graph, or a Ghidra decompile of the retail function named next to the claim.
- **SOURCE** — taken from the matching open-source tree in the local clone
  (`GeneralsZH-Android-Port` git HEAD: `GeneralsMD/` + `Core/`), used where retail
  evidence is structural (record bytes) but a *name* must come from somewhere.
  Source joins were accepted only with zero unresolved conflicts (see §1.3).
- **INFERENCE** — my interpretation; treat as a hypothesis to verify, not ground truth.

**Session cost.** Offline byte mining (no session): full FieldParse sweep, string
clusters, enum tables. One REA session (seq4): 28 calls — open with the phase-1 v2
snapshot, 13 `xrefs`, 12 `procedure_pseudo_code`, close with a new snapshot
(`~/workspace/projects/rea-game/game-analysis-v3.snapshot.json`). Wall clock 643 s,
of which ~450 s was the unavoidable fresh Ghidra auto-analysis. Raw outputs:
`~/workspace/projects/rea-game/fieldparse-sweep/seq4/`.

**Machine-readable companions** (next to this file):

| File | Content |
|---|---|
| `rea-fieldparse-tables.json` | All 214 retail FieldParse tables: every record (field, parser fn address, parser name, INI type, userData, retail offset), class assignment + score |
| `rea-enum-tables.json` | Enum vocabularies: 49 userData name tables + all 40 name-pointer tables found in the binary |
| `rea-w3d-chunk-ids.json` | 143 W3D chunk IDs (name → value) from the runtime `w3d_file.h` |

---

## 1. FieldParse tables — the INI data model (item 1)

### 1.1 Record layout — PROVEN (retail)

Every INI-driven class registers a static array of 16-byte records
(phase-1 method, re-validated at scale here):

```
struct FieldParse {            // 16 bytes, little-endian dwords
  u32 namePtr;                 // -> NUL-terminated ASCII field name
  u32 parseFn;                 // -> parser function in .text (the field's TYPE)
  u32 userData;                // parser argument: enum name-table ptr, index, or 0
  u32 offset;                  // offsetof() of the destination member (x86 layout)
}
```

Arrays are NUL-record terminated (`{0,0,0,0}`) in almost all cases (207/214 found
tables are followed by a zero record). At runtime each class's `buildFieldParse`
hands its table to `MultiIniFieldParse::add` (phase-1 decompiles), so an INI block
is parsed field-by-field: token → find record by name → call `parseFn(ini, instance,
store = instance + offset, userData)`.

### 1.2 Coverage — PROVEN (retail bytes) + SOURCE (names)

A global sweep of the binary's data sections (every candidate 16-byte record whose
name pointer resolves to an identifier string and whose fn pointer lands in `.text`)
found **214 tables / 2,949 records**. The sweep reproduces all six phase-1 tables
bit-exactly (Jet 19, Chinook 16, AIUpdate 6, InGameUI 78, ControlBarScheme 68,
ShellMenu 2 — field, fnptr, offset all identical), which validates the method.

Joins against source tables extracted from the clone (222 source blocks:
172 `GeneralsMD/` + 50 `Core/`) assigned **179/214 tables** to a source class and
resolved a parser name for **2,942/2,949 records (99.8%)**, covering 207 distinct
parser functions. The 35 unassigned tables are almost all 2-record module tables
(below the ≥3-shared-field join threshold) — their records are still fully typed;
only the class label is missing. The 7 untyped records use 7 distinct single-use
parsers (incl. the two ShellMenu scheme parsers at 0x504650 / 0x5046e0).

### 1.3 The one apparent conflict — resolved as a source alias

Fnptr **0x498e00** received two source names: `KindOfMaskType::parseFromINI`
(48 field votes) and `parseKindOfFromINI` (2 votes). Both names denote the same
parser in different generations of the source tree; retail has exactly one function
there. Use **`KindOfMaskType::parseFromINI`**; the other is a source-side alias,
not a retail distinction. Every other fnptr joined with a single unanimous name
(phase-1's zero-conflict rule held at 15× the scale).

### 1.4 Parser = type tag

The parser function *is* the field's type. The Kotlin INI layer should dispatch on
it. Most frequent parsers across all 2,949 records (name → count → semantics):

| Parser | Records | INI syntax / semantics |
|---|---|---|
| `INI::parseReal` | 493 | float |
| `INI::parseAsciiString` | 319 | bare token string |
| `INI::parseBool` | 316 | `Yes`/`No` |
| `INI::parseDurationUnsignedInt` | 199 | seconds → logic frames (decompile-proven ×0.03 ceil, phase 1) |
| `INI::parseInt` | 197 | signed int |
| `INI::parseAudioEventRTS` | 71 | audio event name reference |
| `INI::parsePercentToReal` | 65 | `NN%` → 0..1 real |
| `INI::parseRGBColor` | 60 | `R:%d G:%d B:%d` |
| `INI::parseCoord3D` | 57 | `X:%f Y:%f Z:%f` |
| `INI::parseColorInt` | 52 | color as int |
| `INI::parseFXList` | 48 | FXList name reference |
| `INI::parseMappedImage` | 47 | mapped-image name reference |
| `INI::parseAngleReal` | 39 | degrees → radians real |
| `INI::parseIndexList` | 38 | token → index into userData name table |
| `INI::parseBitString32` | 16 | `+/-NAME` list over userData name table |
| `INI::parseGameClientRandomVariable` | 25 | `min max` pair (0x41e130, source-identified) |
| `INI::parseArmorTemplate` | 1 | see §1.7 |
| `DamageTypeFlags::parseSingleBitFromINI` | — | single damage-type name → bit (names in §2.1) |
| `KindOfMaskType::parseFromINI` | — | `+/-KIND` list (names in §2.2) |

Full per-field parser/type for every table is in `rea-fieldparse-tables.json`
(`records[].parser`, `records[].type`).

### 1.5 WeaponTemplate — full retail table — PROVEN

Table base **0x948968**, 76 records, source symbol
`WeaponTemplate::TheWeaponTemplateFieldParseTable` (join score 1.0).
Sole Ghidra code xref site: 0x4c2a35.

| # | Field | Parser | Offset | userData |
|---|-------|--------|--------|----------|
| 0 | PrimaryDamage | INI::parseReal | 28 | 0x0 |
| 1 | PrimaryDamageRadius | INI::parseReal | 32 | 0x0 |
| 2 | SecondaryDamage | INI::parseReal | 36 | 0x0 |
| 3 | SecondaryDamageRadius | INI::parseReal | 40 | 0x0 |
| 4 | ShockWaveAmount | INI::parseReal | 44 | 0x0 |
| 5 | ShockWaveRadius | INI::parseReal | 48 | 0x0 |
| 6 | ShockWaveTaperOff | INI::parseReal | 52 | 0x0 |
| 7 | AttackRange | INI::parseReal | 56 | 0x0 |
| 8 | MinimumAttackRange | INI::parseReal | 60 | 0x0 |
| 9 | RequestAssistRange | INI::parseReal | 64 | 0x0 |
| 10 | AcceptableAimDelta | INI::parseAngleReal | 68 | 0x0 |
| 11 | ScatterRadius | INI::parseReal | 72 | 0x0 |
| 12 | ScatterTargetScalar | INI::parseReal | 76 | 0x0 |
| 13 | ScatterRadiusVsInfantry | INI::parseReal | 448 | 0x0 |
| 14 | DamageType | DamageTypeFlags::parseSingleBitFromINI | 92 | 0x0 |
| 15 | DamageStatusType | ObjectStatusMaskType::parseSingleBitFromINI | 452 | 0x0 |
| 16 | DeathType | INI::parseIndexList | 96 | 0x9e7db8 |
| 17 | WeaponSpeed | INI::parseVelocityReal | 100 | 0x0 |
| 18 | MinWeaponSpeed | INI::parseVelocityReal | 104 | 0x0 |
| 19 | ScaleWeaponSpeed | INI::parseBool | 108 | 0x0 |
| 20 | WeaponRecoil | INI::parseAngleReal | 112 | 0x0 |
| 21 | MinTargetPitch | INI::parseAngleReal | 116 | 0x0 |
| 22 | MaxTargetPitch | INI::parseAngleReal | 120 | 0x0 |
| 23 | RadiusDamageAngle | INI::parseAngleReal | 124 | 0x0 |
| 24 | ProjectileObject | INI::parseAsciiString | 128 | 0x0 |
| 25 | FireSound | INI::parseAudioEventRTS | 248 | 0x0 |
| 26 | FireSoundLoopTime | INI::parseDurationUnsignedInt | 348 | 0x0 |
| 27 | FireFX | parseAllVetLevelsFXList | 216 | 0x0 |
| 28 | ProjectileDetonationFX | parseAllVetLevelsFXList | 232 | 0x0 |
| 29 | FireOCL | parseAllVetLevelsAsciiString | 136 | 0x0 |
| 30 | ProjectileDetonationOCL | parseAllVetLevelsAsciiString | 152 | 0x0 |
| 31 | ProjectileExhaust | parseAllVetLevelsPSys | 168 | 0x0 |
| 32 | VeterancyFireFX | parsePerVetLevelFXList | 216 | 0x0 |
| 33 | VeterancyProjectileDetonationFX | parsePerVetLevelFXList | 232 | 0x0 |
| 34 | VeterancyFireOCL | parsePerVetLevelAsciiString | 136 | 0x0 |
| 35 | VeterancyProjectileDetonationOCL | parsePerVetLevelAsciiString | 152 | 0x0 |
| 36 | VeterancyProjectileExhaust | parsePerVetLevelPSys | 168 | 0x0 |
| 37 | ClipSize | INI::parseInt | 356 | 0x0 |
| 38 | ContinuousFireOne | INI::parseInt | 372 | 0x0 |
| 39 | ContinuousFireTwo | INI::parseInt | 376 | 0x0 |
| 40 | ContinuousFireCoast | INI::parseDurationUnsignedInt | 380 | 0x0 |
| 41 | AutoReloadWhenIdle | INI::parseDurationUnsignedInt | 384 | 0x0 |
| 42 | ClipReloadTime | INI::parseDurationUnsignedInt | 360 | 0x0 |
| 43 | DelayBetweenShots | WeaponTemplate::parseShotDelay | 0 | 0x0 |
| 44 | ShotsPerBarrel | INI::parseInt | 388 | 0x0 |
| 45 | DamageDealtAtSelfPosition | INI::parseBool | 404 | 0x0 |
| 46 | RadiusDamageAffects | INI::parseBitString32 | 396 | 0x9e7e30 |
| 47 | ProjectileCollidesWith | INI::parseBitString32 | 400 | 0x9e7e50 |
| 48 | AntiAirborneVehicle | INI::parseBitInInt32 | 392 | 0x1 |
| 49 | AntiGround | INI::parseBitInInt32 | 392 | 0x2 |
| 50 | AntiProjectile | INI::parseBitInInt32 | 392 | 0x4 |
| 51 | AntiSmallMissile | INI::parseBitInInt32 | 392 | 0x8 |
| 52 | AntiMine | INI::parseBitInInt32 | 392 | 0x10 |
| 53 | AntiParachute | INI::parseBitInInt32 | 392 | 0x80 |
| 54 | AntiAirborneInfantry | INI::parseBitInInt32 | 392 | 0x20 |
| 55 | AntiBallisticMissile | INI::parseBitInInt32 | 392 | 0x40 |
| 56 | AutoReloadsClip | INI::parseIndexList | 408 | 0x9e7e10 |
| 57 | ProjectileStreamName | INI::parseAsciiString | 16 | 0x0 |
| 58 | LaserName | INI::parseAsciiString | 20 | 0x0 |
| 59 | LaserBoneName | INI::parseAsciiString | 24 | 0x0 |
| 60 | WeaponBonus | WeaponTemplate::parseWeaponBonusSet | 0 | 0x0 |
| 61 | HistoricBonusTime | INI::parseDurationUnsignedInt | 416 | 0x0 |
| 62 | HistoricBonusRadius | INI::parseReal | 420 | 0x0 |
| 63 | HistoricBonusCount | INI::parseInt | 424 | 0x0 |
| 64 | HistoricBonusWeapon | INI::parseWeaponTemplate | 428 | 0x0 |
| 65 | LeechRangeWeapon | INI::parseBool | 432 | 0x0 |
| 66 | ScatterTarget | WeaponTemplate::parseScatterTarget | 0 | 0x0 |
| 67 | CapableOfFollowingWaypoints | INI::parseBool | 433 | 0x0 |
| 68 | ShowsAmmoPips | INI::parseBool | 434 | 0x0 |
| 69 | AllowAttackGarrisonedBldgs | INI::parseBool | 435 | 0x0 |
| 70 | PlayFXWhenStealthed | INI::parseBool | 436 | 0x0 |
| 71 | PreAttackDelay | INI::parseDurationUnsignedInt | 440 | 0x0 |
| 72 | PreAttackType | INI::parseIndexList | 412 | 0x9e7e20 |
| 73 | ContinueAttackRange | INI::parseReal | 444 | 0x0 |
| 74 | SuspendFXDelay | INI::parseDurationUnsignedInt | 456 | 0x0 |
| 75 | MissileCallsOnDie | INI::parseBool | 460 | 0x0 |

### 1.6 ThingTemplate (the `Object` block) — full retail table — PROVEN

Table base **0x94f9f0**, 110 records, source symbol
`ThingTemplate::s_objectFieldParseTable` (join score 1.0).
Ghidra code xref site: 0x4adcef. Four further physical dword
references exist at 0x58ab4c/0x58aefd/0x58afcc/0x58b01c (byte-scan evidence;
Ghidra does not register them as xrefs).

| # | Field | Parser | Offset | userData |
|---|-------|--------|--------|----------|
| 0 | DisplayName | INI::parseAndTranslateLabel | 12 | 0x0 |
| 1 | RadarPriority | INI::parseByteSizedIndexList | 560 | 0xa03ce0 |
| 2 | TransportSlotCount | INI::parseUnsignedByte | 561 | 0x0 |
| 3 | FenceWidth | INI::parseReal | 460 | 0x0 |
| 4 | FenceXOffset | INI::parseReal | 464 | 0x0 |
| 5 | IsBridge | INI::parseBool | 552 | 0x0 |
| 6 | ArmorSet | ThingTemplate::parseArmorTemplateSet | 0 | 0x0 |
| 7 | WeaponSet | ThingTemplate::parseWeaponTemplateSet | 0 | 0x0 |
| 8 | VisionRange | INI::parseReal | 468 | 0x0 |
| 9 | ShroudClearingRange | INI::parseReal | 472 | 0x0 |
| 10 | ShroudRevealToAllRange | INI::parseReal | 476 | 0x0 |
| 11 | PlacementViewAngle | INI::parseAngleReal | 480 | 0x0 |
| 12 | FactoryExitWidth | INI::parseReal | 484 | 0x0 |
| 13 | FactoryExtraBibWidth | INI::parseReal | 488 | 0x0 |
| 14 | SkillPointValue | ThingTemplate::parseIntList | 300 | 0x4 |
| 15 | ExperienceValue | ThingTemplate::parseIntList | 316 | 0x4 |
| 16 | ExperienceRequired | ThingTemplate::parseIntList | 332 | 0x4 |
| 17 | IsTrainable | INI::parseBool | 554 | 0x0 |
| 18 | EnterGuard | INI::parseBool | 555 | 0x0 |
| 19 | HijackGuard | INI::parseBool | 556 | 0x0 |
| 20 | Side | INI::parseAsciiString | 20 | 0x0 |
| 21 | Prerequisites | ThingTemplate::parsePrerequisites | 0 | 0x0 |
| 22 | Buildable | INI::parseByteSizedIndexList | 562 | 0xa03d08 |
| 23 | BuildCost | INI::parseUnsignedShort | 542 | 0x0 |
| 24 | BuildTime | INI::parseReal | 492 | 0x0 |
| 25 | RefundValue | INI::parseUnsignedShort | 544 | 0x0 |
| 26 | BuildCompletion | INI::parseByteSizedIndexList | 563 | 0xa03cf8 |
| 27 | EnergyProduction | INI::parseInt | 520 | 0x0 |
| 28 | EnergyBonus | INI::parseInt | 524 | 0x0 |
| 29 | IsForbidden | INI::parseBool | 557 | 0x0 |
| 30 | IsPrerequisite | INI::parseBool | 551 | 0x0 |
| 31 | DisplayColor | INI::parseColorInt | 528 | 0x0 |
| 32 | EditorSorting | INI::parseByteSizedIndexList | 564 | 0xa03d1c |
| 33 | KindOf | KindOfMaskType::parseFromINI | 104 | 0x0 |
| 34 | CommandSet | INI::parseAsciiString | 24 | 0x0 |
| 35 | BuildVariations | INI::parseAsciiStringVector | 360 | 0x0 |
| 36 | Behavior | ThingTemplate::parseModuleName | 264 | 0x0 |
| 37 | Body | ThingTemplate::parseModuleName | 264 | 0x3e7 |
| 38 | Draw | ThingTemplate::parseModuleName | 276 | 0x1 |
| 39 | ClientUpdate | ThingTemplate::parseModuleName | 288 | 0x2 |
| 40 | SelectPortrait | INI::parseAsciiString | 28 | 0x0 |
| 41 | ButtonImage | INI::parseAsciiString | 32 | 0x0 |
| 42 | UpgradeCameo1 | INI::parseAsciiString | 36 | 0x0 |
| 43 | UpgradeCameo2 | INI::parseAsciiString | 40 | 0x0 |
| 44 | UpgradeCameo3 | INI::parseAsciiString | 44 | 0x0 |
| 45 | UpgradeCameo4 | INI::parseAsciiString | 48 | 0x0 |
| 46 | UpgradeCameo5 | INI::parseAsciiString | 52 | 0x0 |
| 47 | VoiceSelect | INI::parseDynamicAudioEventRTS | 120 | 0x0 |
| 48 | VoiceGroupSelect | INI::parseDynamicAudioEventRTS | 124 | 0x0 |
| 49 | VoiceMove | INI::parseDynamicAudioEventRTS | 132 | 0x0 |
| 50 | VoiceAttack | INI::parseDynamicAudioEventRTS | 136 | 0x0 |
| 51 | VoiceEnter | INI::parseDynamicAudioEventRTS | 140 | 0x0 |
| 52 | VoiceFear | INI::parseDynamicAudioEventRTS | 144 | 0x0 |
| 53 | VoiceSelectElite | INI::parseDynamicAudioEventRTS | 128 | 0x0 |
| 54 | VoiceCreated | INI::parseDynamicAudioEventRTS | 148 | 0x0 |
| 55 | VoiceTaskUnable | INI::parseDynamicAudioEventRTS | 156 | 0x0 |
| 56 | VoiceTaskComplete | INI::parseDynamicAudioEventRTS | 160 | 0x0 |
| 57 | VoiceMeetEnemy | INI::parseDynamicAudioEventRTS | 164 | 0x0 |
| 58 | VoiceGarrison | INI::parseDynamicAudioEventRTS | 240 | 0x0 |
| 59 | VoiceDefect | INI::parseDynamicAudioEventRTS | 248 | 0x0 |
| 60 | VoiceAttackSpecial | INI::parseDynamicAudioEventRTS | 252 | 0x0 |
| 61 | VoiceAttackAir | INI::parseDynamicAudioEventRTS | 256 | 0x0 |
| 62 | VoiceGuard | INI::parseDynamicAudioEventRTS | 260 | 0x0 |
| 63 | SoundMoveStart | INI::parseDynamicAudioEventRTS | 168 | 0x0 |
| 64 | SoundMoveStartDamaged | INI::parseDynamicAudioEventRTS | 172 | 0x0 |
| 65 | SoundMoveLoop | INI::parseDynamicAudioEventRTS | 176 | 0x0 |
| 66 | SoundMoveLoopDamaged | INI::parseDynamicAudioEventRTS | 180 | 0x0 |
| 67 | SoundAmbient | INI::parseDynamicAudioEventRTS | 184 | 0x0 |
| 68 | SoundAmbientDamaged | INI::parseDynamicAudioEventRTS | 188 | 0x0 |
| 69 | SoundAmbientReallyDamaged | INI::parseDynamicAudioEventRTS | 192 | 0x0 |
| 70 | SoundAmbientRubble | INI::parseDynamicAudioEventRTS | 196 | 0x0 |
| 71 | SoundStealthOn | INI::parseDynamicAudioEventRTS | 200 | 0x0 |
| 72 | SoundStealthOff | INI::parseDynamicAudioEventRTS | 204 | 0x0 |
| 73 | SoundCreated | INI::parseDynamicAudioEventRTS | 208 | 0x0 |
| 74 | SoundOnDamaged | INI::parseDynamicAudioEventRTS | 212 | 0x0 |
| 75 | SoundOnReallyDamaged | INI::parseDynamicAudioEventRTS | 216 | 0x0 |
| 76 | SoundEnter | INI::parseDynamicAudioEventRTS | 220 | 0x0 |
| 77 | SoundExit | INI::parseDynamicAudioEventRTS | 224 | 0x0 |
| 78 | SoundPromotedVeteran | INI::parseDynamicAudioEventRTS | 228 | 0x0 |
| 79 | SoundPromotedElite | INI::parseDynamicAudioEventRTS | 232 | 0x0 |
| 80 | SoundPromotedHero | INI::parseDynamicAudioEventRTS | 236 | 0x0 |
| 81 | SoundFallingFromPlane | INI::parseDynamicAudioEventRTS | 244 | 0x0 |
| 82 | UnitSpecificSounds | ThingTemplate::parsePerUnitSounds | 420 | 0x0 |
| 83 | UnitSpecificFX | ThingTemplate::parsePerUnitFX | 432 | 0x0 |
| 84 | Scale | INI::parseReal | 496 | 0x0 |
| 85 | Geometry | GeometryInfo::parseGeometryType | 72 | 0x0 |
| 86 | GeometryMajorRadius | GeometryInfo::parseGeometryMajorRadius | 72 | 0x0 |
| 87 | GeometryMinorRadius | GeometryInfo::parseGeometryMinorRadius | 72 | 0x0 |
| 88 | GeometryHeight | GeometryInfo::parseGeometryHeight | 72 | 0x0 |
| 89 | GeometryIsSmall | GeometryInfo::parseGeometryIsSmall | 72 | 0x0 |
| 90 | Shadow | INI::parseBitString8 | 566 | 0xa03d58 |
| 91 | ShadowSizeX | INI::parseReal | 504 | 0x0 |
| 92 | ShadowSizeY | INI::parseReal | 508 | 0x0 |
| 93 | ShadowOffsetX | INI::parseReal | 512 | 0x0 |
| 94 | ShadowOffsetY | INI::parseReal | 516 | 0x0 |
| 95 | ShadowTexture | INI::parseAsciiString | 56 | 0x0 |
| 96 | OcclusionDelay | INI::parseDurationUnsignedInt | 532 | 0x0 |
| 97 | AddModule | ThingTemplate::parseAddModule | 0 | 0x0 |
| 98 | RemoveModule | ThingTemplate::parseRemoveModule | 0 | 0x0 |
| 99 | ReplaceModule | ThingTemplate::parseReplaceModule | 0 | 0x0 |
| 100 | InheritableModule | ThingTemplate::parseInheritableModule | 0 | 0x0 |
| 101 | OverrideableByLikeKind | ThingTemplate::OverrideableByLikeKind | 0 | 0x0 |
| 102 | Locomotor | AIUpdateModuleData::parseLocomotorSet | 0 | 0x0 |
| 103 | InstanceScaleFuzziness | INI::parseReal | 500 | 0x0 |
| 104 | StructureRubbleHeight | INI::parseUnsignedByte | 565 | 0x0 |
| 105 | ThreatValue | INI::parseUnsignedShort | 546 | 0x0 |
| 106 | MaxSimultaneousOfType | ThingTemplate::parseMaxSimultaneous | 548 | 0x0 |
| 107 | MaxSimultaneousLinkKey | NameKeyGenerator::parseStringAsNameKeyType | 536 | 0x0 |
| 108 | CrusherLevel | INI::parseUnsignedByte | 568 | 0x0 |
| 109 | CrushableLevel | INI::parseUnsignedByte | 569 | 0x0 |

### 1.7 Armor — PROVEN structure, procedural coefficients

There is **no per-damage-type field table** for armor. What retail contains:

1. The **ArmorSet** table (base **0x950200**, 3 records, inside every `Object`):

| # | Field | Parser | Offset | userData |
|---|-------|--------|--------|----------|
| 0 | Conditions | ArmorSetFlags::parseFromINI | 0 | 0x0 |
| 1 | Armor | INI::parseArmorTemplate | 4 | 0x0 |
| 2 | DamageFX | INI::parseDamageFX | 8 | 0x0 |

2. `INI::parseArmorTemplate` (**0x41d2f0**) parses the `Armor <name>` block's body
   procedurally: each line is `Armor = <DamageTypeName> <percent>` and is matched
   against the DamageType name table (§2.1). A Kotlin armor parser should do
   exactly this: an armor definition is a name → {damageType → multiplier} map,
   defaulting to 100% (1.0) for unlisted types (the `DEFAULT` alias used in INI
   files is **not** in the retail name table — special-case it).

### 1.8 GlobalData

The largest table: base **0x9441c0**, **336 records**
(`GlobalData::s_GlobalDataFieldParseTable`, join score 1.0; consumer by offline
xref approximation: site 0x4181da, inside FUN_00418130's span). This is the `GameData.ini` schema. Records are in the JSON
companion; too large to inline here.

### 1.9 All 214 tables — index

Full records for every row: `rea-fieldparse-tables.json`.

| Table base | Records | Assigned class (source symbol) | First fields |
|---|---|---|---|
| 0x9441c0 | 336 | GlobalData::s_GlobalDataFieldParseTable | Windowed, XResolution, YResolution |
| 0x94bd88 | 111 | dataFieldParse | DamageFXTypes, DamageOCLTypes, DamageParticleTypes |
| 0x94f9f0 | 110 | ThingTemplate::s_objectFieldParseTable | DisplayName, RadarPriority, TransportSlotCount |
| 0x94a4d8 | 99 | dataFieldParse | DamageFXTypes, DamageOCLTypes, DamageParticleTypes |
| 0x9542f8 | 83 | dataFieldParse | ScorchMarkSize, FXList, Blast1Enabled |
| 0x94d6d0 | 78 | InGameUI::s_fieldParseTable | MaxSelectionSize, MessageColor1, MessageColor2 |
| 0x948968 | 76 | WeaponTemplate::TheWeaponTemplateFieldParseTable | PrimaryDamage, PrimaryDamageRadius, SecondaryDamage |
| 0x949300 | 68 | ParticleSystemTemplate::m_fieldParseTable | Priority, IsOneShot, Shader |
| 0x950d68 | 68 | ControlBarSchemeManager::m_controlBarSchemeFieldParseTable | ImagePart, AnimatingPart, ScreenCreationRes |
| 0x947ef0 | 60 | TheFieldParse | Surfaces, Speed, SpeedDamaged |
| 0x947838 | 45 | TheAIFieldParseTable | StructureSeconds, TeamSeconds, Wealthy |
| 0x949818 | 45 | TheFieldParseTable | Side, BaseSide, PlayableSide |
| 0x95c7a8 | 43 | dataFieldParse | SpecialPowerTemplate, BeginChargeTime, RaiseAntennaTime |
| 0x943ad8 | 36 | audioSettingsFieldParseTable | AudioRoot, SoundsFolder, MusicFolder |
| 0x94d2f0 | 36 | MiscAudio::m_fieldParseTable | RadarNotifyUnitUnderAttackSound, RadarNotifyHarvesterUnderAttackSound, RadarNotifyStructureUnderAttackSound |
| 0x94b3e8 | 35 | dataFieldParse | SpecialPowerTemplate, StartAbilityRange, AbilityAbortRange |
| 0x943868 | 34 | TheMouseFieldParseTable | CursorText, CursorTextColor, CursorTextDropColor |
| 0x9486b0 | 30 | commonFieldParse | PutInContainer, ParticleSystem, Count |
| 0x95d088 | 28 | dataFieldParse | SpecialPowerTemplate, BombardmentPlanAnimationTime, HoldTheLinePlanAnimationTime |
| 0x94d130 | 27 | GameSpyColorFieldParse | Default, CurrentRoom, ChatRoom |
| 0x94e218 | 26 | dataFieldParse | StartsEnabled, BioNameString, BioDOBString |
| 0x954040 | 26 | dataFieldParse | SpiralOrbitTurnRate, SpiralOrbitForwardSpeed, SpiralOrbitForwardSpeedDamping |
| 0x957638 | 26 | dataFieldParse | NumRunways, NumSpacesPerRunway, Runway1Spaces |
| 0x9467f0 | 25 | TheStaticGameLODFieldParseTable | MinimumFPS, MinimumProcessorFps, SampleCount2D |
| 0x952b58 | 24 | dataFieldParse | DeliveryDistance, PreOpenDistance, MaxAttempts |
| 0x96a658 | 24 | myFieldParse | Model, Turret, TurretArtAngle |
| 0x9459e0 | 23 | TheGlobalLanguageDataFieldParseTable | UnicodeFontName, LocalFontFile, MilitaryCaptionSpeed |
| 0x94c9b8 | 22 | TerrainRoadType::m_terrainBridgeFieldParseTable | BridgeScale, ScaffoldObjectName, ScaffoldSupportObjectName |
| 0x94d540 | 22 | MapMetaDataReader::m_mapFieldParseTable | isOfficial, isMultiplayer, extentMin |
| 0x951dc0 | 22 | dataFieldParse | StealthDelay, MoveThresholdSpeed, StealthForbiddenConditions |
| 0x95a698 | 22 | dataFieldParse | DelayBetweenDamageFrames, DamageAmount, MaxHeightForDamage |
| 0x946150 | 20 | AudioEventInfo::m_audioEventInfo | Filename, Volume, VolumeShift |
| 0x96aec8 | 20 | dataFieldParse | Dust, DirtSpray, PowerslideSpray |
| 0x95b928 | 19 | dataFieldParse | OutOfAmmoDamagePerSecond, NeedsRunway, KeepsParkingSpaceWhenAirborne |
| 0x9463a8 | 18 | CommandButton::s_commandButtonFieldParseTable | Command, Options, Object |
| 0x951838 | 18 | dataFieldParse | Mass, ShockResistance, ShockMaxYaw |
| 0x966388 | 18 | dataFieldParse | TurretTurnRate, TurretPitchRate, NaturalTurretAngle |
| 0x96a528 | 18 | dataFieldParse | InitialRecoilSpeed, MaxRecoilDistance, RecoilDamping |
| 0x96b860 | 18 | dataFieldParse | Dust, DirtSpray, PowerslideSpray |
| 0x96bb30 | 18 | dataFieldParse | ModelName, TextureName, MoveOutwardTime |
| 0x94b0d8 | 17 | dataFieldParse | PathPrefixName, CrashFXTemplateName, IsLocomotive |
| 0x9581e8 | 17 | dataFieldParse | FXOnGroundDeath, OCLOnGroundDeath, FXInitialDeath |
| 0x95d378 | 17 | dataFieldParse | TryToFollowTarget, FuelLifetime, IgnitionDelay |
| 0x9594c0 | 16 | dataFieldParse | RappelSpeed, RopeDropSpeed, RopeName |
| 0x94bb58 | 15 | dataFieldParse | Lifetime, StartFadeTime, StartScale |
| 0x94e508 | 15 | myFieldParse | Map, NextMission, IntroMovie |
| 0x953e30 | 15 | dataFieldParse | SinkRate, ProbabilityModifier, ModifierBonusPerOverkillPercent |
| 0x954940 | 15 | dataFieldParse | ContainMax, EnterSound, ExitSound |
| 0x95cb98 | 15 | dataFieldParse | SpecialPowerTemplate, GattlingTemplateName, HowitzerFiringRate |
| 0x95f198 | 15 | dataFieldParse | MinToppleDelay, MaxToppleDelay, MinToppleBurstDelay |
| 0x95fc80 | 15 | dataFieldParse | WaveDelay, YSize, LinearWaveSpacing |
| 0x949190 | 14 | myFieldParse | Name, Count, Offset |
| 0x957270 | 14 | dataFieldParse | MineName, UpgradedMineName, UpgradedTriggeredBy |
| 0x95e880 | 14 | dataFieldParse | DetectionRate, DetectionRange, InitiallyDisabled |
| 0x96aa80 | 14 | dataFieldParse | NumBeams, InnerBeamWidth, OuterBeamWidth |
| 0x94cf30 | 13 | WeatherSetting::m_weatherSettingFieldParseTable | SnowTexture, SnowFrequencyScaleX, SnowFrequencyScaleY |
| 0x953af0 | 13 | dataFieldParse | MaxLifespan, TumbleRandomly, DetonateCallsKill |
| 0x95d738 | 13 | dataFieldParse | DistanceToTravelBeforeTurning, MaxTurnRate, ForwardDamping |
| 0x949d48 | 12 | dataFieldParse | StartsActive, SingleBurst, HealingAmount |
| 0x949f38 | 12 | dataFieldParse | FlareTemplateName, FlareBoneBaseName, VolleySize |
| 0x94df30 | 12 | DrawGroupInfo::s_fieldParseTable | UsePlayerColor, ColorForText, ColorForTextDropShadow |
| 0x94e3c8 | 12 | ChallengeGenerals::s_fieldParseTable | GeneralPersona0, GeneralPersona1, GeneralPersona2 |
| 0x9526c8 | 12 | WaterSetting::m_waterSettingFieldParseTable | SkyTexture, WaterTexture, Vertex00Color |
| 0x94a138 | 11 | dataFieldParse | StartsActive, ReactionWeaponPristine, ReactionWeaponDamaged |
| 0x94b218 | 11 | dataFieldParse | GuardMaxRange, GuardWanderRange, AttackRange |
| 0x94b778 | 11 | dataFieldParse | SpawnNumber, SpawnReplaceDelay, OneShot |
| 0x952798 | 11 | WaterTransparencySetting::m_waterTransparencySettingFieldParseTable | TransparentWaterDepth, TransparentWaterMinOpacity, StandingWaterColor |
| 0x957e80 | 11 | dataFieldParse | DetonationWeapon, DetonatedBy, StopsRegenAfterCreatorDies |
| 0x95f5f8 | 11 | dataFieldParse | ToppleFX, BounceFX, StumpName |
| 0x962858 | 11 | dataFieldParse | RequiredKindOf, ForbiddenKindOf, ForbidOwnerPlayer |
| 0x9484c0 | 10 | myFieldParse | Transport, StartAtPreferredHeight, StartAtMaxSpeed |
| 0x94ada8 | 10 | dataFieldParse | UnpackTime, PackTime, PackUnpackVariationFactor |
| 0x94b648 | 10 | dataFieldParse | SpecialPowerTemplate, DoorOpenTime, DoorWaitOpenTime |
| 0x9500e0 | 10 | ThingTemplate::s_objectFieldParseTable | Draw, Geometry, GeometryMajorRadius |
| 0x9555f0 | 10 | dataFieldParse | Slots, ScatterNearbyOnExit, OrientLikeContainerOnExit |
| 0x95b750 | 10 | dataFieldParse | UpdateRate, KindOf, Count |
| 0x95c600 | 10 | dataFieldParse | DefaultProximityMode, DetonationWeaponSlot, ProximityModeWeaponSlot |
| 0xa0b440 | 10 | dataFieldParse | Rider1, Rider2, Rider3 |
| 0x947b18 | 9 | myFieldParse | ResourceGatherersEasy, ResourceGatherersNormal, ResourceGatherersHard |
| 0x948610 | 9 | myFieldParse | ContainInsideSourceObject, ObjectNames, ObjectCount |
| 0x94aca8 | 9 | dataFieldParse | DoorDelay, PutInContainer, DeliveryDistance |
| 0x94ba38 | 9 | dataFieldParse | MaxBoxes, RepairHealthPercentPerSecond, BoredTime |
| 0x94e130 | 9 | CreditsManager::m_creditsFieldParseTable | ScrollRate, ScrollRateEveryFrames, ScrollDown |
| 0x95a168 | 9 | dataFieldParse | InitialDelay, InitialHeight, InitialMajorRadius |
| 0x95f020 | 9 | dataFieldParse | MinCollapseDelay, MaxCollapseDelay, MinBurstDelay |
| 0x947d28 | 8 | UpgradeTemplate::m_upgradeFieldParseTable | DisplayName, Type, BuildTime |
| 0x9488a8 | 8 | myFieldParse | ModelNames, Mass, AnimationSet |
| 0x948e90 | 8 | TheFXListFieldParse | Sound, RayEffect, Tracer |
| 0x948f50 | 8 | myFieldParse | TracerName, BoneName, Speed |
| 0x950b58 | 8 | dataFieldParse | MaxQueueEntries, NumDoorAnimations, DoorOpeningTime |
| 0x956d30 | 8 | dataFieldParse | Radius, DelayBetweenUpdates, HealPercentEachSecond |
| 0x956ec8 | 8 | dataFieldParse | UpgradeRequired, DetonationFX, CrashThroughBunkerFX |
| 0x95a2f8 | 8 | dataFieldParse | ChangeInterval, GrowInterval, ShrinkDelay |
| 0x947590 | 7 | TheMetaMapFieldParseTable | Key, Transition, Modifiers |
| 0x949b38 | 7 | myFieldParse | Name, Location, Rebuilds |
| 0x94a268 | 7 | dataFieldParse | NumRows, NumCols, ApproachHeight |
| 0x94b2d8 | 7 | dataFieldParse | RepairMinReadyTime, RepairMaxReadyTime, RepairMinWeldTime |
| 0x9529e0 | 7 | dataFieldParse | Texture, Style, OpacityMin |
| 0x956018 | 7 | dataFieldParse | Slots, ScatterNearbyOnExit, OrientLikeContainerOnExit |
| 0x956a58 | 7 | dataFieldParse | PitchRateMax, RollRateMax, LowAltitudeDamping |
| 0x958068 | 7 | dataFieldParse | FXStartUndeath, OCLStartUndeath, FXHitGround |
| 0x95aa28 | 7 | dataFieldParse | BurnedDelay, AflameDuration, AflameDamageDelay |
| 0x9476e0 | 6 | CrateTemplate::TheCrateTemplateFieldParseTable | CreationChance, VeterancyLevel, KilledByType |
| 0x9483a0 | 6 | TheObjectCreationListFieldParse | CreateObject, CreateDebris, ApplyRandomForce |
| 0x94a068 | 6 | dataFieldParse | MobileGarrison, HealObjects, TimeForFullHeal |
| 0x94a348 | 6 | dataFieldParse | TotalCrushSound, BackEndCrushSound, FrontEndCrushSound |
| 0x94ae78 | 6 | dataFieldParse | UnpackTime, PackTime, ResetTurretBeforePacking |
| 0x94cbf8 | 6 | MultiplayerSettings::m_multiplayerSettingsFieldParseTable | StartCountdownTimer, MaxBeaconsPerPlayer, UseShroud |
| 0x94e498 | 6 | CampaignManager::m_campaignFieldParseTable | Mission, FirstMission, CampaignNameLabel |
| 0x94e6a8 | 6 | Anim2DTemplate::s_anim2DFieldParseTable | NumberImages, Image, ImageSequence |
| 0x951ab8 | 6 | dataFieldParse | Turret, AltTurret, AutoAcquireEnemiesWhenIdle |
| 0x95b5e8 | 6 | dataFieldParse | TargetHeight, TargetHeightIncludesStructures, OnlyWhenMovingDown |
| 0x95bf78 | 6 | dataFieldParse | WeaponTemplate, PrimaryTargetTypes, SecondaryTargetTypes |
| 0x95d930 | 6 | dataFieldParse | OCL, FactionOCL, MinDelay |
| 0x95fe78 | 6 | dataFieldParse | RequiredAffectKindOf, ForbiddenAffectKindOf, BonusDuration |
| 0x9e6768 | 6 | SpecialPowerTemplate::m_specialPowerFieldParse | ReloadTime, RequiredScience, InitiateSound |
| 0x946ba8 | 5 | myFieldParse | PrerequisiteSciences, SciencePurchasePointCost, IsGrantable |
| 0x948588 | 5 | myFieldParse | SpinRate, MinForceMagnitude, MaxForceMagnitude |
| 0x949040 | 5 | myFieldParse | Color, Radius, RadiusAsPercentOfObjectSize |
| 0x949c78 | 5 | dataFieldParse | TriggeredBy, ConflictsWith, RemovesUpgrades |
| 0x949e38 | 5 | dataFieldParse | StartRadius, FinalRadius, RadiusGrowRate |
| 0x94ab38 | 5 | dataFieldParse | MaxBoxes, SupplyCenterActionDelay, SupplyWarehouseActionDelay |
| 0x94afd8 | 5 | dataFieldParse | DepositTiming, DepositAmount, InitialCaptureBonus |
| 0x94b058 | 5 | dataFieldParse | UnitCreatePoint, NaturalRallyPoint, ExitDelay |
| 0x94b858 | 5 | dataFieldParse | NeedsUpgrade, SelfPowered, SelfPoweredDuration |
| 0x94c748 | 5 | dataFieldParse | WeaponChance, LevelChance, MoneyChance |
| 0x94e628 | 5 | Image::m_imageFieldParseTable | Texture, TextureWidth, TextureHeight |
| 0x951268 | 5 | myFieldParse | Name, Animation, Duration |
| 0x95cdb8 | 5 | dataFieldParse | GunshipTemplateName, RequiredScience, SpecialPowerTemplate |
| 0x95edc8 | 5 | dataFieldParse | WeaponSlot, OCL, MinShotsToCreateOCL |
| 0x963b08 | 5 | dataFieldParse | MaxHealth, InitialHealth, SubdualDamageCap |
| 0x9647b0 | 5 | dataFieldParse | UpgradeOCL, OCL, CreateLocation |
| 0x964a48 | 5 | dataFieldParse | SpecialPowerTemplate, UpdateModuleStartsAttack, StartsPaused |
| 0x96ac20 | 5 | dataFieldParse | TreadDebrisLeft, TreadDebrisRight, TreadAnimationRate |
| 0x96b458 | 5 | dataFieldParse | Texture, Width, TileFactor |
| 0x945c88 | 4 | TheTemplateFieldParseTable | InternalName, UIName, UIName2 |
| 0x946c10 | 4 | myFieldParse | RankName, SkillPointsNeeded, SciencesGranted |
| 0x948448 | 4 | myFieldParse | NumberOfShots, WeaponSlot, DeliveryDecal |
| 0x94b378 | 4 | dataFieldParse | MustCatchUpRadius, CatchUpCrisisBailTime, NoNeedToCatchUpRadius |
| 0x94b8d8 | 4 | dataFieldParse | AttachToTargetBone, OffsetZ, GeometryBasedDamageWeapon |
| 0x94bc78 | 4 | dataFieldParse | Delay, DisabledDuration, AffectRadius |
| 0x94cb48 | 4 | TerrainType::m_terrainTypeFieldParseTable | Texture, BlendEdges, Class |
| 0x94d0b0 | 4 | myFieldParse | StartPosition, EndPosition, Color |
| 0x94dec0 | 4 | EvaCheckInfo::s_evaEventInfo | Priority, TimeBetweenChecksMS, ExpirationTimeMS |
| 0x94f340 | 4 | dataFieldParse | LateralScaffoldSpeed, VerticalScaffoldSpeed, BridgeDieFX |
| 0x9511c8 | 4 | myFieldParse | Position, Size, ImageName |
| 0x951218 | 4 | myFieldParse | Position, Size, ImageName |
| 0x953408 | 4 | dataFieldParse | AssistingClipSize, AssistingWeaponSlot, LaserFromAssisted |
| 0x953790 | 4 | dataFieldParse | DeathTypes, VeterancyLevels, ExemptStatus |
| 0x95a550 | 4 | dataFieldParse | OCLEmbers, MinSpreadDelay, MaxSpreadDelay |
| 0x95c238 | 4 | dataFieldParse | ScanRate, ScanRange, NeverHeal |
| 0x962628 | 4 | dataFieldParse | CollideWeapon, FireOnce, RequiredStatus |
| 0x945e60 | 3 | MusicTrack::m_musicTrackFieldParseTable | Filename, Volume, Ambient |
| 0x948ff0 | 3 | myFieldParse | Name, PrimaryOffset, SecondaryOffset |
| 0x949290 | 3 | myFieldParse | FX, BoneName, OrientToBone |
| 0x949ed8 | 3 | dataFieldParse | BlastRadius, AffectAirborne, AffectAllies |
| 0x94a3d8 | 3 | dataFieldParse | StartsActive, DeathFX, OrientToObject |
| 0x94abb8 | 3 | dataFieldParse | UnitCreatePoint, NaturalRallyPoint, UseSpawnRallyPoint |
| 0x94b9d8 | 3 | dataFieldParse | UnitCreatePoint, NaturalRallyPoint, GrantTemporaryStealth |
| 0x94c818 | 3 | dataFieldParse | EffectRange, AddsOwnerVeterancy, IsPilot |
| 0x94c978 | 3 | TerrainRoadType::m_terrainRoadFieldParseTable | Texture, RoadWidth, RoadWidthInTexture |
| 0x94cbb8 | 3 | MultiplayerColorDefinition::m_colorFieldParseTable | TooltipName, RGBColor, RGBNightColor |
| 0x94cef0 | 3 | HeaderTemplateManager::m_headerFieldParseTable | Font, Point, Bold |
| 0x94d070 | 3 | myFieldParse | Position, Size, ImageName |
| 0x94e0b0 | 3 | myFieldParse | WinName, Style, FrameDelay |
| 0x950200 | 3 | myFieldParse | Conditions, Armor, DamageFX |
| 0x953330 | 3 | dataFieldParse | MuzzleParticleSystem, TargetParticleSystem, PunchThroughScalar |
| 0x953cf8 | 3 | dataFieldParse | FX, OCL, Weapon |
| 0x9556a0 | 3 | dataFieldParse | ExitDelay, ArmedRidersUpgradeMyWeaponSet, DelayExitInAir |
| 0x957c10 | 3 | dataFieldParse | SelfHealSupression, SelfHealDelay, SelfHealAmount |
| 0x958858 | 3 | dataFieldParse | AirCreationList, GroundCreationList, InvulnerableTime |
| 0x958b40 | 3 | dataFieldParse | HoleName, HoleMaxHealth, TransferAttackers |
| 0x959c70 | 3 | dataFieldParse | RepairHealthPercentPerSecond, BoredTime, BoredRange |
| 0x95a8f8 | 3 | dataFieldParse | Weapon, InitialDelay, ExclusiveWeaponDelay |
| 0x95c100 | 3 | dataFieldParse | WeaponSlot, ScanRate, ScanRange |
| 0x95c4a8 | 3 | dataFieldParse | ScanRate, ScanRange, MinHealth |
| 0x95e040 | 3 | dataFieldParse | PullInsideDuration, PushOutsideDuration, ToleranceDistance |
| 0x960948 | 3 | dataFieldParse | CommandSet, CommandSetAlt, TriggerAlt |
| 0x964c20 | 3 | dataFieldParse | BaseDuration, BonusDurationPerCaptured, MaxDuration |
| 0x949118 | 2 | — | Type, Radius |
| 0x94a218 | 2 | — | StartsActive, DeathWeapon |
| 0x94ac18 | 2 | — | MinLifetime, MaxLifetime |
| 0x94af08 | 2 | — | MembersGetHealedAtLifeRatio, ClearRangeRequiredToContinueAttackMove |
| 0x94af58 | 2 | — | MinLifetime, MaxLifetime |
| 0x94b948 | 2 | — | AttachToTargetBone, ParachuteName |
| 0x94c528 | 2 | — | MoneyProvided, UpgradedBoost |
| 0x94c7c8 | 2 | — | UnitCount, UnitName |
| 0x94c888 | 2 | — | PropagateDamageTypesToSlavesWhenExisting, SwallowDamageTypesIfSlavesNotExisting |
| 0x94d040 | 2 | — | ImagePart, LinePart |
| 0x94d100 | 2 | — | Value, Default |
| 0x94de90 | 2 | — | Side, Sounds |
| 0x94e080 | 2 | — | Window, FireOnce |
| 0x94e1e8 | 2 | — | AltPosition, AltSize |
| 0x94e750 | 2 | — | Filename, Comment |
| 0x950190 | 2 | — | Object, Science |
| 0x951300 | 2 | — | WorkerObjectName, WorkerRespawnDelay |
| 0x954ff0 | 2 | — | HealthPercentToDrainPerSecond, NotAllowedWhenHealthBelowPercent |
| 0x956538 | 2 | — | PayloadTemplateName, ExperienceSinkForRider |
| 0x9567c8 | 2 | — | PayloadTemplateName, ShouldDrawPips |
| 0x957ae8 | 2 | — | PoisonDamageInterval, PoisonDuration |
| 0x957d58 | 2 | — | PulseFX, PulseFXRate |
| 0x9584d0 | 2 | — | CreationList, TransferPreviousHealth |
| 0x95acc8 | 2 | — | Enabled, CrackSound |
| 0x95c380 | 2 | — | ScanRate, ScanRange |
| 0x95f488 | 2 | — | StartingBoxes, DeleteWhenEmpty |
| 0x961358 | 2 | — | StatusToSet, StatusToClear |
| 0x961488 | 2 | — | ShowSubObjects, HideSubObjects |
| 0x9619e8 | 2 | — | EffectKindOf, Percentage |
| 0x961c78 | 2 | — | AddMaxHealth, ChangeType |
| 0x962090 | 2 | — | UpgradeToGrant, ExemptStatus |
| 0x962348 | 2 | — | StartingLevel, ScienceRequired |
| 0x9644f8 | 2 | — | UpgradeMoneyAmount, MoneyAmount |
| 0x9651e0 | 2 | — | RadarPulseFrequency, RadarPulseDuration |
| 0x966988 | 2 | — | NumberApproachPositions, AllowsPassthrough |

---

## 2. Enum vocabularies — PROVEN (retail pointer tables)

For `parseIndexList` / `parseBitString*` fields, `userData` points at a
NULL-terminated array of name pointers; a token's value is its index (bit position
for bitstrings). 49 such tables were recovered from record userData alone, plus a
full inventory of 40 name-pointer tables in the binary (both in
`rea-enum-tables.json`). The load-bearing ones:

### 2.1 DamageType — table @0x9e3890, 38 names, NULL-terminated

Index: 0 EXPLOSION, 1 CRUSH, 2 ARMOR_PIERCING, 3 SMALL_ARMS, 4 GATTLING,
5 RADIATION, 6 FLAME, 7 LASER, 8 SNIPER, 9 POISON, 10 HEALING, 11 UNRESISTABLE,
12 WATER, 13 DEPLOY, 14 SURRENDER, 15 HACK, 16 KILL_PILOT, 17 PENALTY, 18 FALLING,
19 MELEE, 20 DISARM, 21 HAZARD_CLEANUP, 22 PARTICLE_BEAM, 23 TOPPLING,
24 INFANTRY_MISSILE, 25 AURORA_BOMB, 26 LAND_MINE, 27 JET_MISSILES,
28 STEALTHJET_MISSILES, 29 MOLOTOV_COCKTAIL, 30 COMANCHE_VULCAN, 31 SUBDUAL_MISSILE,
32 SUBDUAL_VEHICLE, 33 SUBDUAL_BUILDING, 34 SUBDUAL_UNRESISTABLE, 35 MICROWAVE,
36 KILL_GARRISONED, 37 STATUS. (Used by `DamageTypeFlags::parseSingleBitFromINI`
@0x4c6970 with userData=0 — the table is a global, not passed per-field.)

### 2.2 KindOf — table @0x9e3c4c, 116 names

OBSTACLE, SELECTABLE, IMMOBILE, CAN_ATTACK, STICK_TO_TERRAIN_SLOPE, … (full list in
`rea-enum-tables.json` → `all_name_pointer_tables["0x9e3c4c"]`). Index = bit index
in the KindOf mask parsed by `KindOfMaskType::parseFromINI` @0x498e00.

### 2.3 Others worth pinning

| Table | @ | Names | Meaning |
|---|---|---|---|
| ModelCondition | 0xa06934 | 117 | TOPPLED, FRONTCRUSHED, DAMAGED, REALLYDAMAGED, RUBBLE, FIRING_A, … — model-state flags |
| ObjectStatus | 0xa022e8 | 45 | NONE, DESTROYED, CAN_ATTACK, UNDER_CONSTRUCTION, UNSELECTABLE, STEALTHED, … |
| DisabledMask | 0x9e3b0c | 13 | DEFAULT, DISABLED_HACKED, DISABLED_EMP, DISABLED_HELD, DISABLED_PARALYZED, DISABLED_UNMANNED, DISABLED_UNDERPOWERED, DISABLED_FREEFALL, DISABLED_AWESTRUCK, DISABLED_BRAINWASHED, DISABLED_SUBDUED, DISABLED_SCRIPT_DISABLED, DISABLED_SCRIPT_UNDERPOWERED |
| SpecialPower | 0x9e6658 | 67 | SPECIAL_INVALID, SPECIAL_DAISY_CUTTER, SPECIAL_PARADROP_AMERICA, … |
| DeathType | 0x9e7db8 (+copies) | 21 | NORMAL, NONE, CRUSHED, BURNED, EXPLODED, … |
| LocomotorSet | 0xa06404 (+copies) | 8 | SET_NORMAL, SET_NORMAL_UPGRADED, SET_FREEFALL, SET_WANDER, SET_PANIC, … |
| WeaponSlot | 0xa1dabc | 3 | PRIMARY, SECONDARY, TERTIARY (userData of the W3D bone parser, §3.3) |

---

## 3. W3D loading (item 2)

### 3.1 Chunk IDs — SOURCE (runtime `w3d_file.h`), retail-consistent

Chunk framing (public spec, and the only framing compatible with the retail
loader): each chunk = `u32 chunkId`, `u32 sizeAndFlag` where the low 31 bits are
the content size and the top bit (0x80000000) marks a container chunk whose
content is sub-chunks. Unknown chunks are skipped by size — a Kotlin loader needs
the ID table below plus that skip rule, not a per-ID switch.

The complete ID table (143 entries) is in `rea-w3d-chunk-ids.json`; it comes from
the runtime library header `GeneralsMD/Code/Libraries/Source/WWVegas/WW3D2/w3d_file.h`
in the local clone — **not** from the similarly-named tools header
(`Core/Tools/WW3D/pluglib/w3d_file.h`), whose numbering is a *different, older*
scheme (tools MESH=0 sequential vs runtime values below). The load-bearing IDs:

| ID | Chunk | ID | Chunk |
|---|---|---|---|
| 0x00000000 | W3D_CHUNK_MESH | 0x00000028 | W3D_CHUNK_MATERIAL_INFO |
| — | *(0x1 unassigned in runtime enum)* | 0x00000029 | W3D_CHUNK_SHADERS |
| 0x00000002 | W3D_CHUNK_VERTICES | 0x0000002A | W3D_CHUNK_VERTEX_MATERIALS |
| 0x00000003 | W3D_CHUNK_VERTEX_NORMALS | 0x00000030 | W3D_CHUNK_TEXTURES |
| 0x0000000C | W3D_CHUNK_MESH_USER_TEXT | 0x00000031 | W3D_CHUNK_TEXTURE |
| 0x0000000E | W3D_CHUNK_VERTEX_INFLUENCES | 0x00000038 | W3D_CHUNK_MATERIAL_PASS |
| 0x0000001F | W3D_CHUNK_MESH_HEADER3 | 0x00000090 | W3D_CHUNK_AABTREE |
| 0x00000020 | W3D_CHUNK_TRIANGLES | 0x00000100 | W3D_CHUNK_HIERARCHY |
| 0x00000022 | W3D_CHUNK_VERTEX_SHADE_INDICES | 0x00000101 | W3D_CHUNK_HIERARCHY_HEADER |
| 0x00000102 | W3D_CHUNK_PIVOTS | 0x00000103 | W3D_CHUNK_PIVOT_FIXUPS |
| 0x00000200 | W3D_CHUNK_ANIMATION | 0x00000201 | W3D_CHUNK_ANIMATION_HEADER |
| 0x00000202 | W3D_CHUNK_ANIMATION_CHANNEL | 0x00000203 | W3D_CHUNK_BIT_CHANNEL |
| 0x00000300 | W3D_CHUNK_HMODEL | 0x00000301 | W3D_CHUNK_HMODEL_HEADER |
| 0x00000302 | W3D_CHUNK_NODE | 0x00000303 | W3D_CHUNK_COLLISION_NODE |
| 0x00000304 | W3D_CHUNK_SKIN_NODE | 0x00000400 | W3D_CHUNK_LODMODEL |

**Honest gap:** the session decompiled the retail *asset-manager* layer (§3.2),
not the per-chunk loader switch, so the subset of IDs the retail mesh/hierarchy/
animation loaders branch on was not enumerated from retail code. No retail
evidence contradicts the source table; the two must not be conflated in grade.

Note: `W3D_CHUNK_MESH_HEADER` (the v1 mesh header, would-be 0x1) and
`W3D_CHUNK_TILEMAP` appear in the runtime header only in its history comments —
they are **not** in the runtime enum (TILEMAP's 0x600 value exists only in the
tools header). The JSON companion correctly omits both.

### 3.2 Retail loader behavior — PROVEN (decompiles FUN_00764ce0, FUN_0084a090)

The W3D prototype manager (`W3DPrototypeClass` name key created at 0x764ce0 via
`FUN_004141d0(s_W3DPrototypeClass_009f1ae0, 0x14, …)`):

1. **Names are lowercased before use** (`_strlwr` in FUN_00764ce0) and compared
   **case-insensitively** (`_stricmp`) in a **4096-bucket hash table**
   (hash & 0xFFF, FUN_00834cd0) in FUN_0084a090.
2. **Extension forcing:** a requested model name without `.` becomes `<name>.w3d`;
   with an extension, the extension is stripped and `.w3d` appended
   (format string `"%s.w3d"` @0xa1b4e8 — Ghidra xrefs 0x740cbd, 0x764e8e, 0x84a16e,
   0x84a627, 0x84a82c).
3. **Fallback path:** if the direct load fails, the manager retries with the name
   prefixed by `..\` (string @0xa1c504) — i.e. one directory up.
4. **Cache key format:** prototypes are cached under
   `sprintf("#%d!%g!%s#%s", flags, scale, subName, lowercasedName)`
   (format @0xa1c508). Names beginning with `#` are generated/procedural: a cache
   miss for them is **not** counted/reported as an error (FUN_0084a090).
5. **Prototype type codes:** the loaded prototype's type query (vtable +0xC)
   returns 0 or 0x19 (25), selecting post-load processing paths
   (FUN_007658e0/FUN_00763770 vs FUN_00765860/FUN_007636c0).
6. **Art search directories** (strings, in path order as stored):
   `Data/%s/Art/W3D/`, `Art/W3D/`, `%sW3D/`, `../TestArt/` and for textures
   `Data/%s/Art/Textures/`, `Art/Textures/`, `%sTextures/` (@0xa1c480–0xa1c4f0).

### 3.3 INI-side W3D facts — PROVEN

`W3DModelDraw`'s INI table (base **0x96a658**, fields `Model`, `Turret`,
`TurretArtAngle`, …) parses weapon-bone fields (`WeaponFireFXBone`,
`WeaponRecoilBone`, `WeaponMuzzleFlash`, `WeaponLaunchBone`, …) with a dedicated
parser at **0x7b0bc0** — source name `parseWeaponBoneName` (file-static in
`W3DModelDraw.cpp`). Its decompile shows it reads a slot token, indexes it against
the name table @0xa1dabc (`PRIMARY`, `SECONDARY`, `TERTIARY`), and stores the bone
name into `store + slot*4` — i.e. these fields are *slot-keyed bone-name arrays*,
not plain strings.

---

## 4. .map loading (item 3)

### 4.1 Container model — PROVEN (decompiles FUN_00743b70, FUN_00481390)

A `.map` file is loaded into a **name-keyed dictionary** (Dict) by FUN_00572bc0,
and every section is then fetched **by ASCII name** via FUN_00572d10(dict, name,
handler). Sections are therefore self-describing named blobs; a Kotlin parser
should model the file as an ordered name→bytes map. The one gap: the Dict's own
byte framing lives in FUN_00572bc0, which was not decompiled this session —
framing must be taken from real `.map` files/source until then.

### 4.2 Section names and handlers — PROVEN

Full load — `FUN_00743b70` (WorldHeightMap load; Ghidra xrefs for 'HeightMapData'
at 0x743cdc/0x743cf0/0x743cfa/0x743f65/0x743f79/0x743f83, 'BlendTileData' at
0x743fda/0x743fee/0x743ff8):

| Section | Handler | Present in |
|---|---|---|
| `HeightMapData` | LAB_00744c80 | both modes |
| `WorldInfo` | FUN_007444a0 | full only |
| `ObjectsList` | LAB_00744930 | full only |
| `PolygonTriggers` | FUN_00571620 | full only |
| `SidesList` | LAB_004d28a0 | full only |
| `BlendTileData` | LAB_00744eb0 | terrain-only mode |
| `GlobalLighting` | LAB_00744530 | terrain-only mode |
| `HeightMapData` (terrain variant) | LAB_007449f0 | terrain-only mode |

The function's second parameter selects the mode: nonzero = full load;
zero = terrain-only (heightmap + blend tiles + lighting, for previews).
Preview/info reader **FUN_00481390** uses the same Dict with its own handlers:
`HeightMapData` → LAB_00481bd0, `WorldInfo` → LAB_00481b70,
`ObjectsList` → LAB_00481710 (xrefs 0x481518…, 0x481584…, 0x4815e5…).

### 4.3 Terrain internals — PROVEN (FUN_00743b70 body)

- Map width/height are the object's fields at +0xC/+0x10 (in_ECX[3]/[4]).
- Three parallel **int16 tile-index arrays** (at +0x48/+0x4C/+0x50) are validated
  after load: entries out of range (`<0` or `>=` the tile-count fields at
  +0x5C and +0x187A0) are reset to 0 — a parser may rely on indices being int16
  and must tolerate (or replicate) this clamping.
- The "half-size" border fields default to 0x81 (129) and drop to 0x41 (65) when
  the `UseHalfHeightMap`-style global flag (DAT_00a381bc +0x3D) is set.

### 4.4 Object/property key vocabulary — PROVEN (string cluster)

`ObjectsList` entries are property dictionaries. The key strings physically
clustered at 0xa1b7c0–0xa1be3c (WorldBuilder/map property store) include:
`objectName`, `objectInitialHealth`, `objectMaxHPs`, `objectEnabled`,
`objectIndestructible`, `objectUnsellable`, `objectTargetable`, `objectPowered`,
`objectScriptAttachment`, `objectAggressiveness`, `objectVisualRange`,
`objectShroudClearingDistance`, `objectGroupNumber`, `objectRecruitableAI`,
`objectSelectable`, `objectVeterancy`, `objectTime`, `objectWeather`,
`objectRadius`, `objectStoppingDistance`, `objectLayer`, `objectGrantUpgrade`,
`objectSoundAmbient*` (8 keys), `uniqueID`; waypoint keys `waypointName`,
`waypointID`, `waypointPathLabel1..3`, `waypointPathBiDirectional`; team keys
`team*` (28 keys, 0xa1b77c+); player keys `playerName`, `playerIsHuman`,
`playerFaction`, `playerStartMoney`, `playerColor`, …; and map-level keys
`mapName`, `weather`, `compression`, `GlobalLighting` (@0xa1be3c–0xa1be60).

### 4.5 Do not confuse: save-game chunks

The `CHUNK_*` strings @0x9e46e4+ (`CHUNK_GhostObject`, `CHUNK_TerrainVisual`,
`CHUNK_ParticleSystem`, `CHUNK_Partition`, `CHUNK_InGameUI`, `CHUNK_GameClient`,
`CHUNK_TacticalView`, `CHUNK_SidesList`, `CHUNK_ScriptEngine`, `CHUNK_Radar`,
`CHUNK_GameLogic`, `CHUNK_Players`, `CHUNK_TeamFactory`, …) belong to the
save-game/XFER system, **not** the `.map` Dict sections of §4.2.

---

## 5. BIG archives (item 4)

### 5.1 Retail loader behavior — PROVEN

- The archive file system object (vtable @0x9691dc) is constructed by
  **FUN_007777c0**; the singleton lives at DAT_00a37a8c ("TheArchiveFileSystem").
- Directory scan: one function (Ghidra xref sites 0x7778b6, 0x77796b for `"*.big"`
  @0x9ee5b4 and 0x777931 for `"Patch*.big"` @0xa1ccc0 — the function immediately
  following the ctor) opens **every `*.big` in the game directory plus every
  `Patch*.big`**. Patch archives therefore override base archives by load order.
- **Music.big special case** — PROVEN (decompile FUN_00777dc0): closing/releasing
  an archive whose name `_stricmp`-equals `"Music.big"` first invokes the audio
  subsystem (DAT_00a37a8c vtable +0x18) — the engine stops music streaming tied
  to that archive. Archive names are compared case-insensitively.
- At engine init, `DeleteFileA("Data\INI\INIZH.big")` runs (FUN_0040e7e0) — a
  loose INIZH.big in Data\INI is *deleted at startup*, i.e. the engine does not
  read INI data from that loose file; the real INI archive is the one in the
  game root scanned via `*.big`. (Mod tools that drop INIZH.big into Data\INI
  are working around a different loader path.)

### 5.2 Byte format — PROVEN on real retail archives; contradicts common specs

Format as verified against 4 real retail archives on this machine (234 entries
extracted at exact declared sizes by the stage-1 Kotlin probe, incl. the
18,764,481-byte INIZH archive: 135/135 INIs):

```
offset 0:  char[4]  "BIGF"            (a "BIG4" variant exists in the wild)
offset 4:  u32 LE   archive size      <-- LITTLE-endian
offset 8:  u32 BE   number of files   <-- BIG-endian
offset 12: u32 BE   first file offset <-- BIG-endian
then per file: u32 BE data offset, u32 BE data size, char name[] NUL-terminated
```

**Contradiction (gold):** most public BIG documentation states the header is
uniformly big-endian (or, in other write-ups, uniformly little-endian). The
retail format **mixes** them: size is LE, count and offsets are BE. A parser
that picks one endianness for the whole header fails on real archives.
Index entry names use backslash path separators (e.g. `Data\INI\Weapon.ini`),
and lookups are case-insensitive (the file system canonicalizes names to
lowercase with backslashes — SOURCE: ArchiveFileSystem in the clone, corroborated
by the `_stricmp` comparisons and the W3D manager's `_strlwr` in retail code).

**Honest gap:** the retail BIG *index-parse* function itself was not decompiled
(the session's decompile slot landed on the adjacent ctor FUN_007777c0; the
parser is the neighbouring function containing xref sites 0x7778b6/0x77796b).
The byte layout above rests on real-archive extraction + source, both of which
agree with each other and with the retail scan behavior in §5.1.

---

## 6. Asset load order & Data\INI layout (item 5)

### 6.1 Engine init — PROVEN (decompile FUN_0040e7e0, 88 string xrefs)

`GameEngine::init` creates subsystems and loads their INI files in a fixed
sequence. The subsystem-name/INI strings are stored in one physical table
(0x9d0324–0x9d0a28) and consumed in order; the Default-then-override pairing is
visible in code (e.g. GameData pair passed together at init lines for
`Data\INI\Default\GameData.ini` + `Data\INI\GameData.ini`; same pattern for
Weather and Science). The sequence (subsystem → INI, `D\` = `Data\INI\Default\`):

1. CommandMap (`Data\%s\CommandMap.ini` per-language + `D\..\CommandMap.ini`)
2. TheVictoryConditions, TheRadar, TheRecorder, ThePlayerList (no INI)
3. TheCrateSystem → `D\Crate.ini`, `Data\INI\Crate.ini`
4. TheTeamFactory, TheGameLogic (no INI)
5. TheAI → `D\AIData.ini`, `Data\INI\AIData.ini`
6. TheGameClient (no INI)
7. TheUpgradeCenter → `D\Upgrade.ini`, `Data\INI\Upgrade.ini`
8. TheThingFactory → `D\Object.ini`, `Data\INI\Object` (directory of Object INIs)
9. TheBuildAssistant (no INI)
10. TheArmorStore → `Data\INI\Armor.ini` (no Default pair stored)
11. TheDamageFXStore → `Data\INI\DamageFX.ini`
12. TheSpecialPowerStore → `D\SpecialPower.ini`, `Data\INI\SpecialPower.ini`
13. TheLocomotorStore → `Data\INI\Locomotor.ini`
14. TheObjectCreationListStore → `D\…`, `Data\INI\ObjectCreationList.ini`
15. TheWeaponStore → `Data\INI\Weapon.ini`
16. TheFXListStore → `D\FXList.ini`, `Data\INI\FXList.ini`
17. TheParticleSystemManager, ThePlayerTemplateStore → `D\PlayerTemplate.ini`, `Data\INI\PlayerTemplate.ini`
18. TheRankInfoStore → `Data\INI\Rank.ini`
19. TheCaveSystem, TheSidesList, TheMessageStream, TheModuleFactory,
    TheFunctionLexicon (no INI)
20. TheAudio → audio INIs (from the second string cluster @0x9ce778+:
    `MiscAudio.ini`, `Voice.ini`, `Speech.ini`, `SoundEffects.ini`, `Music.ini`,
    `AudioSettings.ini` — each with a `Data\INI\Default\` pair)
21. TheCDManager, TheGlobalLanguageData (no INI in table)
22. TheTerrainRoads → `D\Roads.ini`, `Data\INI\Roads.ini`
23. TheTerrainTypes → `D\Terrain.ini`, `Data\INI\Terrain.ini`
24. TheMultiplayerSettings → `D\Multiplayer.ini`, `Data\INI\Multiplayer.ini`
25. TheScienceStore → `D\Science.ini`, `Data\INI\Science.ini`
26. TheGameText; Weather → `Data\INI\Weather.ini` **before** `D\Weather.ini`
    (note: this pair is stored reversed vs. the usual pattern); Water →
    `Data\INI\Water.ini`, `D\Water.ini`
27. TheWritableGlobalData → `D\GameData.ini`, `Data\INI\GameData.ini`
28. TheArchiveFileSystem, TheLocalFileSystem — created last in the table;
    `lightCRC` and the `Data\INI\INIZH.big` deletion (§5.1) belong to this step.

**Load-order rule for a reimplementation (INFERENCE from the pairing):** for each
data file, the `Default\` copy is parsed first and the root copy second, so root
definitions override defaults field-by-field (the INI system's standard
merge). Across archives, later-scanned `Patch*.big` files override earlier ones
(§5.1). Within the Object set, `Data\INI\Object` is a *directory prefix*: object
INIs are the files under it inside the archives.

### 6.2 What the Kotlin layer can now validate against

- Any parsed INI block's fields/types: §1 tables (JSON companion).
- Enum tokens: §2 tables.
- Archive integrity: §5.2 layout (declared size == actual size on all 4 real
  archives; entry sizes exact).
- Map sections: §4.2 names; terrain arrays int16 (§4.3).

---

## 7. Contradictions, divergences, and tooling warnings

1. **BIG header endianness is mixed** (size LE; count/offsets/index BE) —
   contradicts both common public spec variants. See §5.2.
2. **DamageType has no `DEFAULT` entry** in the retail name table (38 names,
   §2.1), although INI files use `DEFAULT` as an armor/damage alias — parsers
   must special-case it rather than look it up.
3. **Two different `w3d_file.h` numberings exist** in the same source lineage:
   the tools/pluglib header (sequential, MESH=0) vs the runtime WW3D2 header
   (§3.1). Only the runtime one matches the game.
4. **Ghidra function-discovery gap (phase-1 finding, re-confirmed):** several
   proven parser functions (0x41d2f0 parseArmorTemplate, 0x41e130, 0x420fb0,
   0x517570, 0x4ce280) are real function starts — proven by FieldParse record
   pointers — but have **no Ghidra procedure entry**. Worse, REA's
   `procedure_pseudo_code` for a non-entry address in this session silently
   returned the decompile of the *RVA+imagebase namesake* (e.g. asking for
   0x41d2f0 returned FUN_0081cc10's body). Those five parsers are therefore
   identified here by **record evidence + source grep** (each field's source
   table names the parser), not by decompile:
   0x41e130 = `INI::parseGameClientRandomVariable`,
   0x420fb0 = `GlobalLanguage::parseFontDesc`,
   0x517570 = `ChallengeGenerals::parseGeneralPersona`,
   0x4ce280 = `ParticleSystemTemplate::parseRandomKeyframe`,
   0x4ce2e0 = `ParticleSystemTemplate::parseRGBColorKeyframe` (join-resolved).
   Never trust a decompile whose returned function name doesn't match the
   requested address.
5. **Retail/source divergences carried over from phase 1:** AIUpdate's 7th
   source field `SurrenderDuration` is compiled out of retail
   (`ALLOW_SURRENDER` off — offsets prove it); `AIUpdateModuleData::
   buildFieldParse` shows no parent call in retail; Chinook's SupplyTruck
   parent table is inlined into its own buildFieldParse.
6. **ThingTemplate table consumers:** Ghidra registers exactly one code xref
   (0x4adcef), but four more physical dword references exist in `.text`
   (0x58ab4c, 0x58aefd, 0x58afcc, 0x58b01c). Byte-level evidence wins for
   "is this address referenced", per phase-1 doctrine.

## 8. What was NOT extracted (honest remainder)

- The per-chunk W3D loader switch (which of the 143 IDs each retail loader
  branches on) — §3.1 gap.
- The BIG index-parse function's own decompile — §5.2 gap (format itself proven
  on real archives).
- The `.map` Dict container's byte framing (FUN_00572bc0) — §4.1 gap.
- `parseArmorTemplate`'s body decompile (blocked by the §7.4 tooling gap) —
  its contract is nevertheless pinned by §1.7 + §2.1.
Each gap names the exact function/address a future single-purpose session
should decompile first.
