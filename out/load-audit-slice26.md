# Slice 26 — Load-Path Audit + Fixes

**Date:** 2026-10-27 · **Trigger:** the owner's device verdict (2026-10-27 01:54) —
even after slice 25 (shell-first boot) and the R8 non-debuggable build, loading on
his phone is still very slow; his pre-agreed decision rule fired: audit the
C++→Kotlin translation's load path against the original engine, prove the causes
with measurements, fix the proven ones. **Every claim below carries a number or
a file:line citation.**

## 0. Scope confirmation — Zero Hour data layer

All measurements and fixes target the **Zero Hour** data layer: the ZH folder is
the primary source; the Classic (base Generals) folder participates only as the
lower shared-asset layer in the retail layering order (ZH shadows Classic),
which is how `LayeredSource` resolves and how the probe's layered walk is built.
No Classic-only data was measured or changed.

## 1. Method

`probe-src/LoadTimingProbe.kt` replays the app's user-visible load sequence on
the JVM over the real retail archives (the same layered sources the probes have
always used), timing every phase separately; `probe-src/run-load-timing.sh`
runs 3 cold (fresh work dir) + 3 warm (second-launch state: extracted state,
caches populated) and reports medians. Phases: P1 source walk + archive opens;
P2 menu assets (MappedImages, texture index, CSF 6,363 labels, MainMenu +
SkirmishGameOptionsMenu .wnd models, menu texture decode); P3 map census;
P4 template layer; P5 map parse + terrain bake + scene build / scene-cache;
P6 world grid, session, match-start assets. Tournament Tundra, USA vs GLA.

**Environment caveat (applies to every cross-run comparison below):** this VM's
speed swung measurably between run sets — untouched phases (census, bake,
mapped-images) vary by ±50% between the "before" day-part and the "after"
day-part. Percentages computed within one run set are reliable; cross-set
absolute deltas are stated with that noise in mind.

## 2. Phase A — before (medians, ms)

| phase | cold | warm |
|---|---:|---:|
| P1.walk | 3.4 | 3.4 |
| P1.openArchives | 174.6 | 142.5 |
| P2.mappedImages | 409.0 | 356.2 |
| P2.textureIndex | 49.0 | 31.6 |
| P2.csf | 142.3 | 146.3 |
| P2.wndModels | 416.3 | 599.4 |
| P2.textureDecode | 259.9 | 200.0 |
| P3.censusFull / censusTsv | 2,649.0 | 183.0 |
| P4.extractIni | 127.9 | 4.2 |
| P4.patchLayer | 2,723.8 | 2,582.9 |
| P4.templateDb | 2,696.4 | 2,775.5 |
| P4.templateModels | 4,317.5 | 3,499.3 |
| P4.templateDbRepeat *(probe-only: 2nd match cost)* | 1,727.9 | 1,474.2 |
| P5.fingerprint | 203.3 | 95.2 |
| P5.mapParse | 19.0 | 84.2 |
| P5.bake | 894.4 | — |
| P5.sceneBuild | 1,195.9 | — |
| P5.sceneCacheSave | 3,757.8 | — |
| P5.sceneCacheLoad | — | 2,044.0 |
| P6.worldGrid | 57.3 | 74.9 |
| P6.session | 21.6 | 40.0 |
| P6.startAssets | 445.7 | 1,347.8 |
| **TOTAL** | **24,373.8** | **16,597.1** |

Evidence counts: 12 archives / 19,557 index entries; MappedImages 1,321 defs;
texture index 11,284 basenames; CSF 6,363 labels; census 116 maps / 62 skirmish
/ 0 failures; patch 2,269 entries / 2,189 consumed; TemplateDb 1,871 objects,
363 weapons, 53 armors, 182 locomotors; TemplateModels 2,180 families; scene
364,714 triangles (334,562 terrain), 777 placed; cache file 67 MB; scene cache
**hit in all 3 warm runs** (fingerprint stable across processes).

**The warm P4 block (patch + TemplateDb + TemplateModels) = 8,858 ms ≈ 59% of
the user-visible warm total** — and every millisecond of it was repeated work.

## 3. Phase B — findings (file:line + evidence)

1. **TemplateDb rebuilt on every match, never retained** —
   `EngineLoader.kt` (pre-fix line 832) called `TemplateDb.load(...)` inside
   `loadMatchInternal`, while `TemplateModels` *was* session-cached (pre-fix
   lines 555–565) — the parse-once pattern existed in-tree but the database
   was left out of it. Cost: 2,696 ms for the first match and 1,474–1,728 ms
   for every later match in the same process (P4.templateDbRepeat).
2. **The same INI corpus parsed 2–3× per load** — `TemplateDb.load`
   (Templates.kt) parses the Object family + ~9 role files; `TemplateModels.load`
   (Scene.kt) parsed **all 135 files** for its family scan and then **re-parsed
   the 46 Object files** for the model pass. Micro-measurement: the full corpus
   is 549,372 lines ≈ 4,435 ms of parsing; the Object family's second parse
   alone is 1,276 ms of pure duplication.
3. **The Community Patch layer re-parsed on every match** —
   `IniPatchLayer.fromArchive` (IniPatchLayer.kt:85) parsed 2,269 patch INIs
   per match (2,583–2,724 ms), although the parsed documents are a pure
   function of the archives and cannot change within a source set.
4. **SceneCache warm path taxed twice** (SceneCache.kt, v2 format):
   `load()` read ~17M values one `DataInputStream` primitive at a time, then
   recomputed a full field-by-field `contentHash` over the reconstructed
   graph (every triangle + every texture pixel through SHA-256) before
   trusting the entry; `save()` did the same per-primitive writes + hash.
   Micro decomposition of a 2,506 ms load: ~1,923 ms per-primitive reads +
   583 ms content hash. Warm hit: 2,044 ms; cold save: 3,758 ms.
5. **TextureLibrary linear scans** (TextureLibrary.kt `decode()`): up to four
   `entries.firstOrNull` scans per uncached texture, each step re-deriving
   every entry's key (replace + substringAfterLast + lowercase allocations),
   although `StreamedBigArchive` already maintains a hash index this path
   never used. *Honest sizing, proven by an isolation micro:* the scan itself
   is 0.44 ms/texture (lookup only, warm JIT); the rest of the 3.58 ms/texture
   fresh-resolve figure is DDS decode, which was already cached. A real but
   minor cost — fixed cheaply (below), not oversold.
6. **IniParser hot loop built a `Regex("\\s+")` per call** —
   IniParser.kt:102 (`Line.isEnd`, evaluated for every one of ~550k lines,
   plus again via opensBlock), :262 (`keyOf`), :295/:302 (`headerBuilder`),
   and the same inline pattern at 6 sites in Templates.kt and 2 in Scene.kt.
7. **WndParser tokenization** (WndParser.kt ~line 328): measured 65–600 ms
   depending on JIT state — real but secondary (~9% of warm) and
   process-JIT-sensitive; deliberately **not** rewritten (see §7).
8. **MapCensus cold cost** (2,649 ms = full ZhMap.parse of 116 maps) already
   has a warm TSV path (183 ms) and runs lazy/background on the phone —
   documented, not a defect.

**Original-engine contrast (from the code's own evidence):** the original
parses INI once into retained tables and streams assets on demand; the old
Android port study (`~/workspace/research_notes/old-port-study-20261027/STUDY.md`)
confirms the mechanism in detail — one merged in-memory index, archive handles
open for the process lifetime, each entry read as one seek + one full read and
parsed from memory, no threads in the load path. Findings 1–3 are exactly the
places this engine deviated from that pattern.

## 4. Phase C — fixes

**Fix 1 — INI tokenizer** (`zhe/ini/IniParser.kt`): one shared scan-based
tokenizer (`splitOnWhitespace` / `firstIniToken` / `isIniWhitespace`, using the
exact regex `\s` character set so tokenization cannot drift) replaces every
per-call `Regex("\\s+")` in IniParser, Templates.kt (6 sites) and Scene.kt
(2 sites). Micro: full-corpus parse 4,435 → ~2,700–3,300 ms (−25–35%). This
speeds every remaining parse (cold starts, patch layer); the warm path no
longer parses at all (Fix 4).

**Fix 2 — TextureLibrary first-match index** (TextureLibrary.kt): one pass
over the entry table builds basename→first-entry and stem→first-entry maps
(first-in-archive-order, so the winner of every lookup is provably the entry
the four scans used to find); `decode()` becomes four map gets. Removes
0.44 ms/texture of pure scan waste and its allocation churn.

**Fix 3 — SceneCache format v3** (SceneCache.kt): identical field order;
payload written/read in 256 KiB bulk chunks (ByteBuffer / buffered reader —
no per-primitive stream calls) and integrity changed to a SHA-256 of the
payload **bytes**, digested while streaming (save patches the fixed-width hex
into its header slot after streaming; load verifies at end-of-payload). All
v2 sanity caps preserved; `contentHash(Data)` kept for logical comparisons.
Measured: cold save 3,758 → 1,580 ms (−58%, in a *slower* run set); in-process
warmed v3 load median 1,745 ms vs the v2 decomposition's ~2,506 ms in a
*faster* environment, with the entire content-hash pass (583–1,484 ms
depending on environment) eliminated. v2 entries reject on the version check
and rebuild once per map — the format's standing flush mechanism.

**Fix 4 — TemplateStore: parse-once + persistent binary cache**
(new `zhe/sim/TemplateStore.kt`): the resolved template layer (TemplateDb +
TemplateModels + patch census counts) is serialized field-for-field to
`templates.bin`, keyed by a SHA-256 fingerprint of the INI-bearing archives'
entry tables (name + declared size + per-entry name/offset/size — the
SceneCache.sourceFingerprint rule). EngineLoader flow: session-retained per
fingerprint → binary-cache load → full parse only on a miss, which also
re-writes the binary entry. Content identity is **proven by test**
(`TemplateStoreTests`: fresh-vs-restored equality of objects / weapons /
armors / locomotors / notes / all GameData scalars / both graphs / the
research graph / model resolution, in retail **and** patched configurations;
wrong-fingerprint rejection). Warm cost of the whole layer: fingerprint
39.8 ms + store load 298.9 ms; a second match in a session pays 12.0 ms
(fingerprint recompute + key hit).

## 5. Phase D — after (medians, ms; final run set)

| phase | cold before | cold after | warm before | warm after |
|---|---:|---:|---:|---:|
| P1.walk + openArchives | 178.0 | 284.4 | 145.9 | 135.3 |
| P2 menu assets (5 phases) | 1,310.5 | 2,294.3 | 1,334.1 | 1,698.9 |
| P3.censusFull / censusTsv | 2,649.0 | 4,133.5 | 183.0 | 210.5 |
| P4.extractIni | 127.9 | *removed* | 4.2 | *removed* |
| P4 template layer total | 9,286.6 (+1,727.9 repeat) | 10,598.6 (+280.0 save) | 8,862.2 (+1,474.2 repeat) | **350.7** (+12.0 repeat) |
| P5.fingerprint + mapParse | 222.3 | 62.9 | 179.4 | 200.3 |
| P5.bake + sceneBuild | 2,090.3 | 3,122.4 | — | — |
| P5.sceneCacheSave / Load | 3,757.8 (+1,770.2 after-save) | 1,957.6 (+1,974.3) | 2,044.0 | 2,026.3 |
| P6 (grid+session+assets) | 524.8 | 694.5 | 1,462.7 | 1,047.1 |
| **TOTAL** | **24,373.8** | **24,764.6** | **16,597.1** | **6,278.3** |

Reading the table honestly:

- **Warm total: 16,597 → 6,278 ms (−62%)**, and the warm P4 block fell
  ~10,332 → ~351 ms (−97%). This is the second-launch / every-match-after
  experience, and it is the number the owner's complaint was about.
- **Cold total is flat** (24,374 → 24,765) — by design: a first-ever load
  still pays one full parse (now written to the binary cache for +280 ms so
  no later load ever pays it again), and this run set's machine was slower
  (untouched census +56%, bake +51% vs the before set). Within the cold P4
  block, the parse itself also shrank (TemplateModels 4,318 → 3,457 with the
  double-parse removed; §6 adoption 3) while patch/Db figures rose with the
  machine noise.
- P2 menu assets and P5 scene load did not regress structurally; their
  cross-set deltas track the environment swing, not the changes (menu code
  untouched except GuiImages-adjacent tokenization in engine parsers; scene
  load's in-process evidence is in Fix 3).

## 6. Old-port study adoptions — implemented vs deferred

1. **One merged global index, process-lifetime, fingerprint-keyed** —
   **implemented at the loader level, deferred as a full path→entry tree.**
   EngineLoader now keeps a process-lifetime archive session: archives open
   at most once per `ArchiveSource` instance and every later lookup is
   served from the retained `BigSource` indexes (each archive's own
   in-memory entry table). A different source instance closes the retained
   streamed handles and starts a new session. The study's full merged
   path→entry tree across archives was **not** built: engine consumers key
   on archives deliberately (per-archive fingerprints, per-archive texture
   libraries mirroring retail layering, explicit W3D/texture precedence
   lists), so a merged tree is an engine-wide refactor whose measured
   target — repeated re-open/re-index per match — is already eliminated by
   the session. Reconciled in favor of the measured outcome, per orders.
2. **Keep all archive handles open for the process lifetime** —
   **implemented for streamed (direct-file) archives**: `LoadContext.evictArc`
   no longer closes `StreamedBigArchive`s; the mid-load evictions
   (MapsZH / patch / Terrain / INIZH) are no-ops for them. Exception, kept
   deliberately: in-memory SAF archives are whole byte arrays (a 333 MB
   Textures.big parsed into memory), so eviction still drops those — the
   port has no SAF route at all; on the owner's all-files route every
   archive is streamed and retained.
3. **Parse INI directly from archive bytes; no extract-to-disk in the load
   path** — **implemented.** `TemplateDb.loadFromArchive` and
   `TemplateModels.loadFromArchive` assemble the identical document set
   from the INIZH archive's entries (extract-flattened names, same order)
   and parse from memory; identity vs the directory loads is proven by test
   in both configurations (§4). The match path no longer calls any
   extraction. The extract directory survives only as the **audio layer's**
   feed (`AudioData.load` reads files): MainActivity's audio thread now
   populates it via `EngineLoader.populateIniExtract`, off the match
   critical path. TemplateModels' internal double-parse (family scan +
   Object re-parse held separate parses of the same files) is also gone —
   each file parses once into a shared (name, doc) list.
4. **Full-path keys with ZH-first layering inside the index** — **scoped
   implementation.** Across trees, ZH-first already governed
   (`LayeredSource.ownerOf`). Inside one tree, basename collisions were
   previously decided silently by filesystem walk order — a real hazard,
   since the ZH root also contains the Classic subfolder whose same-named
   archives walked into the ZH tree's index. Both `FileTree` and `SafTree`
   now resolve collisions deterministically: shallowest file (closest to
   the game root) wins, path/URI order breaks ties. Full-path keys
   throughout the engine are deferred with adoption 1's merged tree (same
   reasoning).
5. **Lazy/preload split of match load on SceneCache miss** — **deferred**
   (per instructions): noted here as future work; the scene build remains
   a single upfront phase on a cache miss.

## 7. Deliberately not done

- **WndParser rewrite** (finding 7): ~9% of warm, JIT-sensitive; the risk of
  layout drift in the original-menu rendering outweighs the expected gain
  this round.
- **MapCensus cold parse** (finding 8): already lazy on device with a warm
  TSV path.
- **Scene bake cost on cache miss** (894–1,650 ms): real work, not repeated
  work; the cache-hit path is the fix, and adoption 5 (deferred) is the
  remaining lever.

## 8. Scope addition 1 — 60 FPS as the app default

Owner's order: «60 فريم افتراضي وتخطي قيود اللعبة الاصلية» (60 fps by
default, past the original game's restriction). The original locks simulation
to 30 ticks/sec; the kernel has supported a runtime 30/60 switch since
slice 10 with digests proven at both rates (the old port needs two separate
binaries for the same choice — §4 of the study; here it is one constant).

- `GameSession.APP_DEFAULT_TICKS_PER_SECOND = 60` (zhe/game/GameSession.kt)
  is the app-facing default; **both** EngineLoader session builders
  (quick match + skirmish) pass it explicitly.
- `Simulation`'s default and `GameSession`'s constructor default **stay at
  30** — every scripted JVM probe and all six standing digests are built on
  them, so the digest paths are untouched by construction. 30 remains
  selectable by passing `TICKS_PER_SECOND`.
- Proven by `testAppDefaults`: the constant is 60; the shared defaults are
  still 30 (asserted on both `Simulation` and a constructed `GameSession`);
  two identical 60-rate from-scratch skirmish sessions on real retail data
  run 600 ticks to **identical digests**.

### §4.7 derived-constant audit (per family)

| # | family (study §4.7) | verdict | evidence |
|---|---|---|---|
| 1 | INI durations stored in frames, divided by FRAME_MULTIPLIER at consumption | **Covered** by `durationTicks`/`rescaleTicks` at every consumption site: Simulation.kt:956 (research build time), :968/:974 + :1653 (superweapon reload/charge), :1018/:1026/:1033 (payload delays), :1107/:1257/:1551 (production/construction build times), :1721–1726 (weapon cooldown incl. clip reload), :1830–1832 (chase windows), :2153/:2168 (supply dwells), :2319 (arrival stall), :650 (replan interval); GameSession.kt:735–736, :780 (queue progress). `DeployStyleAIUpdate` analogue: **not applicable** — no deploy/unpack mechanics exist in the engine (grep: zero hits). `FXList` frame delays: **not applicable** — FX data is presentation-only, never consumed by the simulation. |
| 2 | Legacy 30-scale counters (m_frameLegacy analogues) coexisting with current-rate counters | **Covered / no analogue.** The engine keeps no legacy-rate compat/display counter. The one hard-30 default found — `GameAudioFeed.ticksPerSecond = 30` (2-second alert throttle) — is explicitly overridden by the app wiring with the live session rate (GameActivity.kt:297 `ticksPerSecond = session.ticksPerSecond`), so the throttle stays 2 s of game time at 60. JVM audio probes run 30-rate sessions, consistent with the default. |
| 3 | Direct LPS derivatives: flash period LPS/2, floating-text timeout LPS/3, ENEMY_SCAN_RATE = LPS | **Covered where applicable.** ENEMY_SCAN_RATE analogue = the AI decision interval: `Ai.kt:51` `decisionIntervalTicks = DECISION_INTERVAL_TICKS * sim.ticksPerSecond / TICKS_PER_SECOND` (base 15 ticks = 0.5 s at any rate; TickRateTests pin the cadence at both rates). Drawable flash period: **not applicable** — no drawable flash/blink system exists in the Kotlin render path. Floating-text timeout: **not applicable** — no floating-text system; HUD messages are wall-clock Android UI. |
| 4 | FPS ceilings scaled by the multiplier | **Covered.** The app sim loop derives its step from the session rate (GameActivity.kt:385 `stepNs = 1_000_000_000L / session.ticksPerSecond`); the render loop is display-refresh driven and has no 30 cap to scale. |
| 5 | WW3D physics step + locomotion + projectile path subdivision per tick | **Covered by the kernel's single mechanism.** Movement and projectile travel both integrate per-second speeds through remainder accumulators divided by `ticksPerSecond` (Simulation.kt:1871–1873 projectiles, :2044–2046 movement), so per-tick steps subdivide exactly at 60. No separate WW3D physics step exists in the kernel. Parity is test-proven (TickRateTests: movement half/arrival ticks, projectile damage tick 15@30 vs 30@60 for the same 0.5 s flight, full-battle determinism at 60). The C++ `DumbProjectileBehavior` path-point recount has no analogue — trajectories here are analytic, not waypoint-subdivided. |

No gaps found; no simulation code changed for this item, so the six digests
are unaffected by it as well as by construction.

## 9. Scope addition 2 — memory headroom (owner's ~2 GB per load)

Owner's order: «خليه ياخذ 2 جيجا ذاكرة لكل تحميل» (let it take 2 GB of memory
per load), replacing the earlier interim doubling.

- `android:largeHeap="true"` was **already** in the manifest (line 24) —
  verified and kept. Note: largeHeap requests the maximum heap the device
  grants; the ceilings below are ours, the actual grant is the system's —
  the app may use up to ~2 GB when the device allows it.
- The binding limits were our own conservative caps. Raised, as **ceilings
  that fill only as needed** (nothing preallocates), stated in one named
  constants block in EngineLoader.kt with the owner's order cited:
  - GL texture LRU (`ZhGlView.TEXTURE_CACHE_BYTE_CAP`): 128 MiB → **1 GiB**;
  - GameBundle model cache (`MODEL_CACHE_CAP`): 256 → **2,048 entries**;
  - GameBundle part cache (`PART_CACHE_CAP`): 512 → **4,096 entries**.
- Pressure safety unchanged: the GL LRU still evicts with
  `glDeleteTextures` (ZhGlView.kt), the bundle caches still evict LRU, and
  bundles are discarded whole when a match ends — a device that grants less
  heap degrades instead of dying.

## 10. Gates

- `./build.sh`: **green** — full test suite + all probes (retail + patched).
- Tests: **1,830 / 1,830** (was 1,769; +61 from the TemplateStore identity
  suite, the archive-load identity checks, and the app-defaults suite).
- Six standing digests, bit-identical in both configurations:
  Sim `3e032d92…`, Game `9fb7aa9d…`, Build `efa2e3f3…`,
  Skirmish1 `38ab6615…`, Skirmish2 `93d2819e6…`, Skirmish3 `88a42b4e…`
  (verified from the build.sh probe outputs).
- Android compile (app sources + all 11 engine package dirs vs
  android-34/android.jar): **0 errors** in app sources (only the 9
  pre-existing Pathfinding.kt warnings).

## 11. Honest limits

- JVM timings are not phone timings. What transfers is the structure: the
  warm path's repeated-parse block (~59% of warm) is eliminated, not
  shaved; per-phase shares and the before/after ratio are the evidence.
- Cross-run-set absolute numbers carry this VM's ±50% environment swing
  (§1); within-set comparisons and the in-process micros are the tighter
  evidence.
- The archive-session retention (adoption 1/2) pays off from the **second
  match in a process** onward; the JVM probe is one load per process, so
  its tables cannot show that saving — the per-load cost it removes is
  P1.openArchives + P5.fingerprint-scale work (~150–350 ms per subsequent
  match) plus all re-resolution.
- SceneCache v2 entries on a device rebuild once per map under v3.
- The phone remains the final arbiter: the next device build should be
  judged on menu-ready time, first-match load, and — newly — second-match
  load, where this slice's retention changes concentrate.
