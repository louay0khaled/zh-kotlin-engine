# ZH Kotlin Engine — Asset-Reading Core + .map Parser + Simulation Kernel

A from-scratch engine for C&C Generals Zero Hour written in Kotlin.
Stage 1 is the asset core: pure Kotlin/JVM parsers (stdlib only, zero
dependencies) for the four formats every other stage builds on.
Stage 2 adds the .map parser (terrain incl. the full BlendTileData
decode, objects, waypoints, sides) and a real-map renderer — see the
MAP section below.
Stage 3 adds the living simulation kernel (`zhe.sim`): typed templates
resolved from the real INI data, a deterministic 30-tick/sec world on a
real map, INI-rule combat, and a production economy (slice 1); slice 2
adds real A* pathfinding over a passability model derived from the
decoded map data, and splash damage; slice 3 adds armed structures,
projectile interception, and the supply economy; slice 4 adds factory
production from real structures (producer↔product association derived
through the CommandSet→CommandButton chain) and a deterministic
skirmish AI, proven by a full AI-vs-AI match — see the STAGE 3 section
below.

## Layout

```
src/main/kotlin/zhe/io/BinReader.kt     bounds-checked endian primitives
src/main/kotlin/zhe/big/BigArchive.kt   .big archive reader
src/main/kotlin/zhe/ini/IniParser.kt    Generals INI dialect parser
src/main/kotlin/zhe/w3d/W3dParser.kt    .w3d chunk tree + mesh summary
src/main/kotlin/zhe/dds/DdsParser.kt    .dds header parser
src/main/kotlin/zhe/dds/DdsImage.kt     .dds pixel decoder (DXT1/DXT3/DXT5 + uncompressed)
src/main/kotlin/zhe/map/RefPack.kt      EA RefPack (QFS) decompressor
src/main/kotlin/zhe/map/MapParser.kt    .map parser (ZhMap)
src/main/kotlin/zhe/map/BlendTileData.kt  BlendTileData full decode (tiles/blends/cliffs)
src/main/kotlin/zhe/map/TgaImage.kt     TGA reader (raw + RLE, color-mapped/true-color/gray)
src/main/kotlin/zhe/sim/Templates.kt    stage-3 template DB (Object/Weapon/Armor/Locomotor/GameData chains)
src/main/kotlin/zhe/sim/World.kt        stage-3 world view of a .map (heights, sides, starts, statics)
src/main/kotlin/zhe/sim/Pathfinding.kt  stage-3 slice-2 passability grid + deterministic A* + LOS smoothing
src/main/kotlin/zhe/sim/Simulation.kt   stage-3 deterministic tick kernel (combat, path movement, splash, production)
src/main/kotlin/zhe/sim/Ai.kt           stage-3 slice-4 deterministic skirmish AI (economy / production / defense / offense / elimination)
src/test/kotlin/zhe/test/Fixtures.kt    byte-by-byte synthetic fixtures
src/test/kotlin/zhe/test/Stage1Tests.kt assertion suite (formats + maps)
src/test/kotlin/zhe/test/SimTests.kt    stage-3 sim assertions (resolution, math, timing, pathfinding, splash, determinism, factory production, AI)
src/test/kotlin/zhe/probe/RealAssetsProbe.kt  runs the parsers on real files
probe-src/MapProbe.kt                   .map proof harness (all 116 retail maps)
probe-src/MapRender.kt                  renders one real map to PNG (terrain + objects)
probe-src/MapTexturedRender.kt          same render with real texel sampling from the texture archive
probe-src/TextureInventory.kt           TexturesZH.big inventory + full-decode sweep of every DDS
probe-src/TextureCoverage.kt            per-map terrain-texture coverage against Terrain.ini
probe-src/BlendCheck.kt                 BlendTileData validation across all 116 maps
probe-src/SimProbe.kt                   stage-3 headless proof: real templates battle on Tournament Tundra
build.sh                                kotlinc build + tests + probes
```

Build & verify (no Gradle, no Android SDK — standalone kotlinc 2.0.20):

```
./build.sh        # compiles out/stage1.jar, runs tests, then the probes
java -jar out/stage1.jar test     # tests only
java -jar out/stage1.jar probe    # real-asset probe only
```

## What each parser covers

### BIG (`zhe.big.BigArchive`)
EA's archive format (`INI.big`, `W3D.big`, mod archives, ...). Parses the
`BIGF`/`BIG4` header and the full index; lists entries; extracts bytes by
name with case-insensitive lookup ('/' and '\' treated alike).
Verified quirk of the format: the archive-size field is little-endian while
the file count, first-data offset and every index field are big-endian.

### INI (`zhe.ini.IniParser` / `IniDocument` / `IniBlock`)
The Generals data dialect: top-level blocks (`Object`, `Weapon`, `Armor`,
`MappedImage`, `ControlBarScheme`, ...), `;` comments (quote-aware), `End`
terminators, nested module blocks (`Body = ActiveBody ModuleTag_01`) and
bare nested blocks (`DefaultConditionState`). Query API:
`doc.find("Object", "AmericaTankLeopard")`, `doc.blocks("Weapon")`,
`block.field("MaxHealth")`, `block.child("Body")`, `block.children(kind)`.
A `key = value` line is a module header vs a scalar field by structure
(followed by a more-indented body, or by its own aligned `End`).
The UI family (ControlBarScheme etc.) writes fields WITHOUT '=' —
`Side America`, `Position X:1 Y:2` — the same structural rule separates
those bare fields from bare block headers (`RadiusCursor` blocks).

### W3D (`zhe.w3d.W3dFile`)
The chunked Westwood 3D hierarchy: u32 type + u32 size per chunk, top size
bit = container flag, low 31 bits = payload length. The whole tree is
walked and can be printed; `W3D_CHUNK_MESH_HEADER3` is decoded and
cross-checked against the VERTICES/TRIANGLES chunk sizes (12 B per vertex,
32 B per `W3dTriStruct`) into per-mesh vertex/face counts.

The header layout is the runtime `W3dMeshHeader3Struct` from the
GeneralsZH source (`WW3D2/w3d_file.h`), **116 bytes**: Version u32,
**Attributes u32**, MeshName char[16], ContainerName char[16], NumTris,
NumVertices, NumMaterials, NumDamageStages, SortLevel s32, PrelitVersion,
FutureCounts[1], VertexChannels, FaceChannels, then Min/Max/SphCenter
(3×f32 each) and SphRadius f32. W3D meshes are triangle-only — there are
no quad/poly/normal-count fields.

**Fixture trap (fixed 2026-10-23):** the first version of this parser read
Attributes as a *u16*, shifting every later field by 2 bytes, and invented
NumQuads/NumPolys/NumNormals fields that do not exist. The synthetic test
fixture encoded the same fictional layout, so all W3D tests passed while
real files decoded as garbage (vertexCount=0, face counts ~1.6e8, mesh
name "\u0002"). The fixture is now assembled byte-by-byte from the real
struct, and the decode is proven on all 4,429 real models in W3DZH.big
(see real-file proof below): every mesh's header counts agree with its
chunk sizes, 37,735/37,735. Two more constants from the same wrong source
were corrected against the runtime header's chunk enum (148 entries):
BIT_CHANNEL is 0x203 (was 0x205), NODE/COLLISION_NODE/SKIN_NODE are
0x302/0x303/0x304 (were shifted by one), and 0x23 is PRELIT_UNLIT, not a
"vertex colors" chunk.

### DDS (`zhe.dds.DdsParser`, `zhe.dds.DdsImage`)
The 128-byte DDS header: dimensions, mip count, pitch/linear size, pixel
format (FourCC such as DXT1/DXT3/DXT5, or RGB bit count + channel masks for
uncompressed), caps. `formatName` resolves "DXT5", "ARGB32", etc.
`DdsImage.decode` goes further and produces the mip-0 pixels: DXT1
(including its c0≤c1 three-color + transparent mode), DXT3 (explicit 4-bit
alphas), DXT5 (interpolated alphas), and uncompressed mask formats.
Proven two ways: synthetic byte-built blocks whose pixels are known
exactly (28 checks in the suite), and a full decode sweep over every real
file in TexturesZH.big — **3,496/3,496 decoded, 0 failures, 192,396,864
pixels** (probe-src/TextureInventory.kt, log in out/textures-inventory.txt).

### MAP (`zhe.map.ZhMap`, `zhe.map.RefPack`) — stage 2

The Zero Hour map format. The framing below was pinned by iterating on the
bytes of all 116 retail maps in `MapsZH.big`; the walk ends **exactly at
EOF on every one of them**, which is the framing proof.

**Container.** The stored file is an EAR wrapper around a RefPack stream:

```
0  "EAR\0"                magic
4  u32le                  decompressed size
8  RefPack stream         0x10, 0xFB, u24be decompressed size, then the
                          command stream (literal runs + back-reference
                          copies; see RefPack.kt for the command table)
```

(A bare `CkMp` stream with no wrapper is also accepted.)

**Decompressed stream** — a name-keyed dictionary:

```
0  "CkMp"
4  u32le N                name-table size
   N x [u8 len][ASCII name][u32le id]     ids count DOWN N..1 in real
                                          files; the table holds every
                                          section name + property key
   sections until EOF:
   [u32le nameId][u16le typeTag][u32le valueSize][value bytes]
```

Observed sections (every retail map carries all eight): `HeightMapData`
(type 4), `BlendTileData` (8), `WorldInfo` (1), `SidesList` (3),
`ObjectsList` (3), `PolygonTriggers` (4), `GlobalLighting` (3),
`WaypointsList` (1).

**Property dictionaries** (WorldInfo, object records, sides) share one
grammar: `u16le entryCount`, then per entry `[u8 valueType][u16le keyId]
[u8 reserved = 0][payload]`, where payload is: type 0 → u8, 1 → i32le,
2 → f32le, 3 → `u16le` char count + ASCII bytes, 4 → `u16le` char count
+ UTF-16LE bytes.

**Decoded in full:**
- `HeightMapData`: `[u32 width][u32 height][u32 border][u32 numAreas]`,
  numAreas × (i32, i32) area pairs, `[u32 sampleCount]`, then sampleCount
  unsigned-byte height samples, row-major. sampleCount == width×height on
  116/116 maps. The first area pair equals the playable extent
  (width − 2·border, height − 2·border) on most maps; the pairs'
  full semantics are not pinned yet.
- `WorldInfo`: the property dictionary (`mapName`, `weather`,
  `compression`). Many mission maps store only `weather`/`compression`
  and an empty or absent `mapName`.
- `ObjectsList`: a sequence of object records with no global count —
  `[u32 declaredPropertyCount][u16 fieldA = 3][u32 fieldB][f32 x][f32 y]
  [f32 z][f32 angle][u32 fieldC][u16 nameLen][ASCII template name]` then a
  property dictionary. Every placed object is recovered with its INI
  template name, position, angle and properties (`objectInitialHealth`,
  `originalOwner`, `uniqueID` = the editor instance name, `objectName`,
  `objectSoundAmbient*`, ...). Two header fields stay uninterpreted:
  fieldB clusters per map (~100..190, constant per object family) and
  fieldC is 0 for most objects (small value set otherwise);
  `declaredPropertyCount` is always ≥ the stored dictionary size
  (delta 2..258 — it appears to count the object's full editor property
  set, most of which sits at defaults and is not stored).
- **Waypoints, two halves.** The named waypoints with positions are
  objects whose template is `*Waypoints/Waypoint` (their dictionary
  carries `waypointID` and `waypointName` — e.g. BUG's single waypoint is
  `InitialCameraPosition`). `WaypointsList` itself is
  `[u32 count][count × (u32, u32)]`: values that join the objects'
  `waypointID`s — the waypoint link/path table. Verified on Tournament
  Tundra (all 159 distinct link values are live waypoint IDs 1..163);
  MD_ShellMap has a few link values with no matching live waypoint,
  likely stale links left by editor deletions.
- `SidesList` player sides: `[u32 sideCount]`, then per side a player
  dictionary (`playerName`, `playerIsHuman`, `playerDisplayName`,
  `playerFaction`, `playerAllies`, `playerEnemies`) followed by two
  usually-empty auxiliary dictionaries. Decoded across all maps:
  1,243 sides. The section's remainder — team dictionaries
  (`teamName = "team"`, matching objects' `originalOwner`) and the
  PlayerScriptsList structures — is size-accounted, grammar not yet
  pinned (a different, script-tree encoding).

- `BlendTileData` — **fully decoded** (`zhe.map.BlendTileData`). The
  layout below is pinned by the original loader source
  (`WorldHeightMap::ParseBlendTileData`, Core/GameEngineDevice) and the
  WorldBuilder writer, and independently proven on the real files: the
  parse walks to the exact section end on 116/116 maps and every stored
  blend record's sentinel verifies. The section's Dict type tag IS the
  chunk version — 8 on every retail map (the GeneralsMD WorldBuilder
  writes `K_BLEND_TILE_VERSION_8`):

  ```
  i32 tileCount                       == width*height (checked)
  i16 tileIndices[tileCount]          base tile per cell, "x4 space"
  i16 blendIndices[tileCount]         -> blend table; 0 = no blend
  i16 extraBlendIndices[tileCount]    (v>=6) second blend layer; 0 = none
  i16 cliffIndices[tileCount]         (v>=5) -> cliff table; 0 = none
  u8  cellCliffState[h * ceil(w/8)]   (v>=7) painted cliff/passability
                                      bits, LSB-first per byte
  i32 numBitmapTiles                  == total source tiles (checked)
  i32 numBlendedTiles, i32 numCliffInfo (v>=5)
  i32 numTextureClasses, per class: i32 firstTile, i32 numTiles,
      i32 tilesPerRow, i32 legacy, u16-length-prefixed ASCII name
  (v>=4) i32 numEdgeTiles, i32 numEdgeTextureClasses, per edge class:
      i32 firstTile, i32 numTiles, i32 tilesPerRow, name
  (numBlendedTiles-1) blend records of 18 B (v>=4): i32 tileIndex,
      u8 horiz/vert/rightDiagonal/leftDiagonal/inverted,
      u8 longDiagonal (v>=3), i32 customBlendEdgeClass (v>=4),
      i32 sentinel == 0x7ADA0000
  (v>=5) (numCliffInfo-1) cliff records of 38 B: i32 tileIndex,
      8 x f32 UV (four corner pairs into the packed texture),
      u8 flip, u8 mutant
  ```

  Tile indices are in "×4 space": a cell's terrain is a 32×32 quadrant
  of a 64×64 source tile — `index >> 2` is the source tile, `index & 3`
  the quadrant (bit 0 = right half in U, bit 1 = lower half in V;
  loader `getUVForNdx`). Texture classes are ranged in source-tile
  units, and `numTiles == tilesPerRow²` in every observed class (a
  "Medium" texture is a 4×4 grid in a 256×256 image, "Large" 6×6 in
  384×384). Cross-check with REA §4.3: its "three parallel int16
  tile-index arrays" are three of the four arrays here (tile/blend/
  cliff, with the loader's two clamp bounds — texture-tile count and
  table sizes — matching); the fourth (extraBlend, the 3-way blend
  layer added in v6) is the one REA did not list separately. One loader
  quirk: 7 retail maps store `numCliffInfo == 0` — the loader's `> 0`
  check is a debug-only assert, and those maps decode cleanly with an
  empty cliff table. Aggregate over the archive: 25,595,590 cells,
  2,937,973 blended (11.5%), 54,748 extra-blended, 43,292 cliff cells,
  7,716,093 cliff-state bits set; **every base tile falls inside a
  covering texture class, and all 2,920 texture classes across the
  archive resolve by name in Terrain.ini**.

**Tile → texture resolution chain** (loader `readTexClass`): a texture
class **name** (e.g. `SnowType6`) → `Terrain.ini` block `Terrain
SnowType6` → its `Texture = TMSnow02a.tga` field → the file at
`Art/Terrain/TMSnow02a.tga`. A source tile's position inside its class
image: `local = sourceTile − firstTile`, grid `(local % tilesPerRow,
local / tilesPerRow)` in 64×64-pixel subtiles. Terrain.ini itself
holds 292 `Terrain` blocks (248 distinct names; 44 blocks redefine an
earlier name and win, standard INI override semantics), each naming a
`Texture` file and a semantic `Class` (SNOW_FLAT, Desert_1, FIELD,
MOUNTAIN_RUGGED, TRANSITION, CONCRETE, …). **The chain's last link —
an update (2026-10-23):** the expected archive has now been provided
(`data/TexturesZH.big`, 222,753,036 B), but it is NOT the terrain-tile
archive the README previously assumed. Its 3,546 entries all live
under `Art\Textures\` — 3,496 DDS (DXT1/DXT5, a handful of DXT3) and
50 TGA (UI screens + cameo portraits) — i.e. the Zero Hour
unit/building/UI texture archive. Terrain tiles are present only as
same-stem DDS: of the 247 distinct files Terrain.ini names, exactly
**3 resolve** — `TRTAsflt.tga` → `trtasflt.dds` (64×64 asphalt),
`TMDirt15a.tga` → `tmdirt15a.dds` (256×256 snow-dirt),
`TLCliff01b.tga` → `tlcliff01b.dds` (256×256 cliff). The other 244
(the TM/TL/TX snow/grass/sand tile sets) are vanilla Generals terrain
textures, which ship in the base game's `Textures.big` — that archive
has since been provided too (see the third update below). Full
inventory in
out/textures-inventory.txt; per-file missing lists per map are printed
by the textured-render probe (out/textures-coverage.txt has the
archive-wide ranking).

**Second archive update (2026-10-23):** a further archive has been
provided — `data/TerrainZH.big` (8,660,429 B, 149 entries, ALL
`Art\Terrain\*.tga`, every one decoded by the TGA reader): 131 are
`PT*` prop/vegetation dressing textures and 18 are ground tiles, of
which 15 are exact-name matches for Terrain.ini files missing from
TexturesZH.big (`TGCobble01`, `TGGrass02`, `TGGrcSand01`,
`TLCobble02/03/04`, the `TMGras37a–g` set, `TMGras38`, `TXConc07a`).
The textured renderer now resolves across BOTH archives (order:
TexturesZH.big, then TerrainZH.big; exact name before same-stem
variants — see the probe's header), bringing the resolvable total to
**18 of 247** Terrain.ini texture files, with **229 still missing** —
Tournament Tundra's 20 snow/rock textures among them (0/20; they are
presumed to live in the vanilla `Textures.big` like the rest). Maps
with any real-texel coverage rose from 27/116 to **58/116**.

**Third archive update (2026-10-23):** the vanilla archive itself has
now been provided — `data/Terrain.big` (48,342,855 B, 233 entries,
ALL `Art\Terrain\*.tga` ground tiles, every one decoded by the TGA
reader, 15,953,920 pixels). It resolves 219 Terrain.ini names by stem,
216 of them new, bringing the combined total across the three
archives to **234 of 247**. The 13 remaining stragglers
(`NoTexture.tga`, `T_desert_A_01–04`, `TMSand06a/c`, `TTGrasRock01a`,
`TTSandRoad01a`, `TTGrasSand01a`, `TXGras02a`, `TLRock01.tga`,
`TMCliff24a`) have no same-stem entry in any provided archive —
near-miss size variants exist (e.g. `TLSand06a`/`TXSand06a` for
`TMSand06a`) but are different files. Crucially, **no retail map
references any of the 13**: the refreshed coverage ranking
(out/textures-coverage.txt) shows **all 116 maps at 100.0% textured
cells with every texture file they need present**.

**Rendered map** (`probe-src/MapRender.kt` →
`out/Tournament Tundra-render.png`, 1640×1640 at 4 px/cell): per-cell
terrain color from the resolved texture class's Terrain.ini `Class`
palette + deterministic per-tile brightness jitter (standing in for
the missing texels), blend and extra-blend layers mixed toward their
target class by the records' direction flags, cliff cells darkened
toward their cliff tile, hillshading from the decoded heightmap, and
object markers on top — buildings (INI `KindOf` contains STRUCTURE)
as squares, other objects as owner-colored dots (civilian tan,
editor-team gray), natural props (trees/rocks) as green dots, and the
four `Player_N_Start` waypoints as player-colored rings. The render
reproduces Tundra's designed layout — central ruins complex, cliff
rings, the four start positions — and matches the map's own preview
thumbnail feature-for-feature (decoded to
`out/Tournament Tundra-preview.png` with the new TGA reader).
Display orientation is world +y up; data placement uses sample row =
cell y directly, validated against placed-object heights on the
cinematic maps that store real z values (mean |z − height| 34.7
direct vs 95.1 flipped, weighted over the 4 testable maps).

**Textured render** (`probe-src/MapTexturedRender.kt`, run by
`build.sh`; outputs `out/<Map>-textured.png` at 4 px/cell): the same
pipeline with the palette step replaced by real texel sampling
wherever the class's texture resolves in the texture archive —
cell → base tile → class → Terrain.ini file → decoded image (TGA via
`TgaImage`, DDS via `DdsImage`) → the cell's 32×32 quadrant of the
64×64 subtile, box-averaged per output pixel (U west→east, V from the
cell's north edge). Blend/extra-blend layers mix toward the target
tile's texels with the same flag-derived constant weights as the
palette render (the real per-pixel blend alpha masks remain a later
refinement — see Honest gaps); cliff cells sample their cliff tile's
texture darkened; hillshading and the object overlay are unchanged.
Cells whose texture is one of the 13 still-missing files fall back to
the palette color (no retail map's class set includes any of them),
and every run prints its exact texel coverage. Current state — all
four build.sh renders at 100%:

- **Tournament Tundra**: **168,100/168,100 cells (100.0%) real texels**
  — all 20 of its texture files (TMSnow*, TMRock*, TLCliff06b, …)
  resolve as exact-name TGA in Terrain.big — plus 202,480 blend texel
  mixes and zero grid-overflow cells (every class grid matches its
  TGA's dimensions). Verification against the game's own 128×128
  preview: downsampled MAE of the textured render is 40.93 (per-cell
  averages; center-sample quadrant variants 41.05–41.12, row-flipped
  controls 41.08–41.16) — a statistical tie at thumbnail resolution,
  expected on this near-symmetric map whose preview is dominated by
  flat snow fields; visually the render reproduces the thumbnail's
  layout feature-for-feature (central ruins with grass rings, the four
  oval clearings, diagonal dirt paths, corner structures), now with
  real snow/rock/grass grain below thumbnail resolution.
- **Whiteout** (540×540): **291,600/291,600 cells (100.0%) real
  texels** plus 395,952 blend texel mixes (at the earlier 70.1%
  coverage from TexturesZH alone it was 204,353 cells and 6,000
  mixes). Verification against the game's own 128×128 preview: the
  textured render's downsampled MAE improved to 30.21 (center-sample
  variant) / 30.79 (per-cell averages) from 36.85 / 37.44 at partial
  coverage, and its features (central cross lake, the radiating ridge
  shapes, the edge squiggles) land in the same places as the
  thumbnail's. The four quadrant-bit variants score 30.21–30.22 —
  indistinguishable at thumbnail resolution (a preview pixel covers
  ≈4.2 cells, far coarser than a 32×32 quadrant), so the sampling keeps
  the loader-documented bit meanings; the row-flipped control is worse
  (30.50–30.51), consistent with the established display orientation.
- **MD_USA03** (390×540, urban/snow mission terrain): **210,600/
  210,600 cells (100.0%) real texels** and 542,160 blend texel mixes.
  The data mismatch seen at partial coverage is resolved by the third
  archive: CliffLargeType1snow is a "Large" class (36 subtiles on a
  384×384 grid) and TexturesZH's same-stem tlcliff01b.dds is only
  256×256 (13,416 cells were edge-clamped then); Terrain.big's
  exact-name TLCliff01b.tga is 384×384, so grid-overflow is now 0.
- **TheFrontline** (the best map newly enabled by TerrainZH.big, now
  also at full coverage): **203,040/203,040 cells (100.0%) real
  texels** plus 528,272 blend texel mixes. Verification against the
  game's own 128×128 preview (same method as Whiteout): downsampled
  MAE improved to 38.44–38.48 (quadrant variants) / 39.01 (per-cell
  averages) from 40.23 / 40.68 at 69.8% coverage, and the layout
  (rocky bands on both flanks, twin airfields, central structure)
  lands feature-for-feature on the thumbnail; the row-flipped
  controls score the same 38.43–38.48 band, indistinguishable at
  thumbnail resolution on this map.

With Terrain.big integrated, the coverage ranking
(out/textures-coverage.txt) shows every one of the 116 retail maps at
100.0% textured cells; the textured pipeline's remaining work is
rendering refinement only (per-pixel blend alpha masks, cliff
custom-UV stretch — see Honest gaps), not missing data.

**Identified + size-accounted, not yet decoded:** `PolygonTriggers`
(leading u32 = trigger count; bodies not decoded), `GlobalLighting`
(leading u32 + 217 f32 parameters on every observed map; values not
interpreted).

**Agreement with the REA retail reference** (`rea-reference.md` §4):
the reference proved from the binary that the file is a name-keyed Dict
(FUN_00572bc0) whose sections are fetched by ASCII name (FUN_00572d10),
but could not decompile the Dict's own byte framing — the `CkMp` name
table + id-referenced sections above are exactly that framing,
recovered from the files. The section names/handlers (§4.2) and the
object/waypoint/team/player property-key vocabulary (§4.4) match the
decoded data key-for-key. One emphasis differs: §4.2 lists
BlendTileData/GlobalLighting under "terrain-only mode", but all 116
retail files physically carry the full eight-section union; the loader
modes just choose which handlers run.

## Test results (executed 2026-10-23, kotlinc 2.0.20 / JDK 21)

Synthetic fixtures are assembled byte-by-byte from the format specs and
every parsed value is asserted exactly:

```
ALL TESTS PASSED: 334/334 checks
```

(Stage-1 formats 80 — including bad-magic/truncation rejection and
case-insensitive BIG lookup — plus 28 DDS pixel-decoder checks:
byte-built DXT1 four-color and transparent modes, DXT5 interpolated
alphas, DXT3 explicit alphas, uncompressed ARGB32 masks, non-multiple-
of-4 clipping, truncation rejection — plus 87 MAP/TGA checks: RefPack literal
and back-reference vectors, a synthetic EAR+RefPack `CkMp` map parsed
field-by-field both wrapped and bare, a synthetic BlendTileData v8
section asserted field-by-field including sentinel-corruption
rejection, and TGA raw/RLE/grayscale round-trips — plus 193 stage-3
SIM checks: fixed-point parsing, the retail ms→tick conversion,
template resolution through the INI chains, damage×armor math, cooldown
timing, production cash/time/rejection, death, movement, a two-run
determinism digest equality — plus slice-2: A* on synthetic grids
(shortest cost, corner-cut rejection, unreachable goals, determinism,
blocked-origin escape), passability layer derivation on the synthetic
map fixture, splash falloff math incl. armor and friendly fire,
PATH_FAILED + goal adjustment, dynamic-obstacle repath, and a
sim-walked maze staying on legal cells — plus slice-3: armed-static
acquisition/fire/kill through the normal combat path, static death
clearing exactly the STRUCTURE footprint bits (other reason bits
preserved), projectile interception of an ally on the segment vs the
clear-path control, supply-spec parsing (MaxBoxes/delays from
SupplyTruckAIUpdate, ValuePerSupplyBox from GameData), an exact
300-cash round trip, and a killed truck delivering nothing — plus
slice-4: production-graph resolution (CommandSet slot order, UNIT_BUILD
filtering, ghost entries dropped), the harvester-AI spec generalized
to all three retail module classes, factory queue accounting (deduct
at enqueue, unaffordable rejected with cash untouched, spawn at
exactly BuildTime onto a passable door cell, rally orders), and the
skirmish AI (production gate rich vs poor, hauler replacement after a
kill, wave threshold at 6 but not 5, defense inside a structure's
VisionRange, elimination + winner + idempotence).)

## Real-file proof (same run — full log in out/probe-output.txt)

Real retail-era files found on this machine parsed end-to-end:

- `340_ControlBarPro1640x720ZH_1_z8nk.big` (6,510,183 B): BIGF,
  83 entries (45 .wnd + 38 .ini), **83/83 extracted at exact declared
  size**; 38 real INIs parsed (localized HeaderTemplate/Language files
  for Brazilian, Chinese, ...).
- `340_ControlBarProArt1080ZH_2_k3ea.big` (9,702,796 B): 14 entries
  (13 .dds + 1 .tga), 14/14 extracted; all 13 textures are DXT5
  (e.g. `AmericaCommandBarPro_4096_1024.dds` → header 2048x512, 0 mips,
  1,048,704 B entry — see surprises below).
- `340_ControlBarProZH_3_tq38.big` (376 B): 2 entries, 2/2 extracted.
- 8 standalone real INIs parsed, incl. `ControlBarScheme.ini`
  (14 schemes x ~66 fields + 3 child blocks each), `InGameUI.ini`
  (43 fields + 29 RadiusCursor child blocks), `GXSelectPanel.ini`
  (82 MappedImage blocks).
- Extracted INIs inside the archives chain through the INI parser, and
  extracted DDS payloads through the DDS parser — the full
  archive → content pipeline works on genuine data.
- `TexturesZH.big` (222,753,036 B, in `data/`): 3,546 entries, all
  `Art\Textures\` (3,496 DDS + 50 TGA); every header parses and every
  DDS fully decodes to pixels — 3,496/3,496, 192,396,864 pixels, 0
  failures (probe-src/TextureInventory.kt, out/textures-inventory.txt).
  Only 3 of its files are terrain textures (see the MAP section).

### W3D proof (probe-src/W3dProbe.kt — full logs in out/w3dzh-probe.txt, out/w3denglishzh-probe.txt)

- `W3DZH.big` (189,735,169 B): all **4,429 real .w3d files** — 4,424
  parse strictly end-to-end; the remaining 5 (`UISabotr_*.w3d`) are
  CRLF-corrupted source data and are restored byte-exactly by the
  probe's de-expansion recovery (see surprise 4) — **0 unrecovered**.
  Totals: **37,735 meshes, 2,065,100 vertices, 1,212,896 faces**;
  largest mesh 1,014 faces (a cinematic hand). Every mesh's
  MESH_HEADER3 NumVertices/NumTris agrees with its VERTICES/TRIANGLES
  chunk sizes: **37,735 checked, 0 mismatches**. 56 distinct chunk IDs
  occur; all are in the runtime header's enum, and exactly one (0x50B,
  EMITTER_FRAME_KEYFRAMES, 2 occurrences) is missing from the REA table
  — the REA extraction dropped the three OBSOLETE emitter keyframe
  entries, shifting its emitter tail by −3 (10 disagreements total,
  all in that family plus the two other OBSOLETE entries it skipped).
- `W3DEnglishZH.big` (2,696,855 B): 7/7 .w3d strict-ok, 2 meshes,
  414 vertices, 340 faces, 0 cross-check mismatches.

### .map proof (probe-src/MapProbe.kt — full log in out/map-probe.txt)

All **116 retail maps** in `MapsZH.big` (39,749,045 B) parse end-to-end:
the EAR/RefPack unwrap reproduces the declared decompressed size, and
the `CkMp` section walk ends exactly at EOF on 116/116. Totals across
the archive: **206,073 placed objects** and 1,243 player sides decoded;
`HeightMapData` sampleCount == width×height on 116/116. (An independent
byte-level prototype walk produced the identical object total.)

| Map | Stored | Grid | Border | Heights | Objects | Waypoints (objects/links) |
|---|---|---|---|---|---|---|
| BUG_SavedGameandEnabledFolders | 2,403 B | 160×160 | 30 | 16..16 | 3 | 1 / 0 |
| MD_ShellMap | 82,311 B | 315×315 | 70 | 0..255 | 752 | 129 / 110 |
| Tournament Tundra | 114,428 B | 410×410 | 70 | 43..215 | 1,163 | 163 / 163 |
| MD_GLA05 (largest) | 910,681 B | 710×710 | 120 | 0..255 | 6,660 | 847 / 531 |

Spot checks land where they should: Tundra's WorldInfo reads
`weather=1, mapName=MAP:TTourney, compression=1`; its first object is
`TreeBamboo01Snow` at (1901.90, 2644.31) with angle −0.3718 and
`uniqueID = "TreeBamboo01Snow 1162"`; MD_GLA05's first object carries
the full sound property family (`objectSoundAmbientMaxRange = 600.0`
as an f32 entry).

**BlendTileData proof** (`probe-src/BlendCheck.kt`): all 116 sections
decode with exact end-of-section landing and verified record
sentinels; version 8 on 116/116; all 2,920 texture classes resolve in
Terrain.ini; 0 base tiles outside class coverage. Per-map spot lines
are in `out/map-probe.txt` (e.g. Tundra: 20 classes, 344 source tiles,
5,289 blend records, 12,149 blended cells; MD_GLA05: 49 classes,
14,704 cliff records).

**Visual proof:** `out/Tournament Tundra-heightmap.png` — the Tundra
heightmap rendered as grayscale relief (min–max normalized, light
west-slope shading; sample row 0 at the top — alignment to in-game
north is not pinned). It shows the map's designed symmetry directly:
a bright central plateau with four elevated base areas around it.
`out/Tournament Tundra-render.png` is the full render (terrain
classes + blends + cliffs + height shading + objects) described in
the MAP section above, and `out/Tournament Tundra-preview.png` is
the game's own 128×128 preview TGA decoded by the new TGA reader —
the two agree feature-for-feature.

**MapCache cross-check — honest negative.** `MapCache_3_gswh.ini`
(48 entries) keys its blocks by URL-escaped Android paths
(`_2F` = '/', `_20` = ' ', ...) into the phone's user-map folder
(`/storage/emulated/0/generals/.../maps/[rank] ... zh v1/...`) — the
**[rank] community map set**, not the retail set. After unescaping,
**0 of the 48 basenames occur among the archive's 116 maps**, so no
fileSize/fileCRC pair could be tested against an extracted map. The
harness does implement the check (basename match → CRC32 over the
stored bytes → compare with `fileCRC`) and would report any match;
with zero shared maps the CRC hypothesis itself remains untested.

## Format surprises hit on real data

1. **DDS filenames lie; headers don't.** The mod's textures are named
   `..._4096_1024.dds` but the headers say 2048x512 — exactly half.
   The header is provably the truth: a 2048x512 DXT5 image is
   (2048/4)*(512/4)*16 + 128 = 1,048,704 bytes, matching the BIG entry
   size to the byte (same for the "2048_2048"→1024x1024 and
   "512_512"→256x256 files).
2. **The equals-less INI dialect.** ControlBarScheme files write fields
   as bare `Key Value` lines with no '=' at all (`Side America`,
   `ScreenCreationRes X:1640 Y:720`). A first version of the parser read
   them all as block headers and mangled the file (1 block instead of
   14). The structural header/field rule now covers both dialects;
   validated by the real file (14 schemes, 66 fields each).
3. BIG `declaredSize` matched the physical file size exactly in all
   three real archives, and index order is not sorted — lookup must be
   by scan/map, never by position.
4. **Five retail .w3d files are CRLF-corrupted.** The
   `Art\W3D\UISabotr_*.w3d` animation files inside W3DZH.big had every
   0x0A byte expanded to 0x0D 0x0A somewhere in their history (a
   text-mode transfer/conversion): they contain ZERO lone 0x0A bytes,
   while clean models have many (float data) and no CRLF pairs at all.
   Their declared chunk sizes still describe the pure format exactly —
   e.g. UISabotr_idel.w3d is 82,268 B stored, and its ANIMATION chunk
   declares a span of 82,132 B = 82,268 − 136 CRLF pairs. Removing the
   inserted CRs restores 3 of the 5 byte-exactly; Jump and Left each
   contain genuine CR+LF pairs inside float values (bytes of a
   quaternion/keyframe) that a non-doubling converter left untouched,
   so the probe's recovery keeps candidate CRs (1 in Jump, 2 in Left)
   and accepts a restoration only when the strict chunk walk tiles the
   result exactly — unique solution in both cases. The strict parser
   stays strict; the recovery lives in the probe, not in parser
   leniency. (The engine's own loader, `ChunkLoadClass` in WWLib's
   chunkio.cpp, also trusts ChunkSize absolutely — these files would
   misload in any faithful reader; the corruption predates the archive.)

## Format references used

- BIG archive layout: the long-documented EA BIG format (modding
  community spec, cross-checked against the OpenSAGE project's archive
  reader behaviour) — and verified byte-for-byte against the three
  real archives above.
- W3D: the **runtime header** `GeneralsMD/Code/Libraries/Source/WWVegas/
  WW3D2/w3d_file.h` from the GeneralsZH source (fetched head d26492a) —
  `W3dMeshHeader3Struct` (116 B), `W3dTriStruct` (32 B) and the full
  148-entry chunk enum are the ground truth; container-bit size framing
  confirmed against WWLib `chunkio.cpp` (`ChunkLoadClass`). The
  REA-extracted table (`rea-w3d-chunk-ids.json`, from the retail binary)
  cross-checks it with 10 known disagreements: it omits the OBSOLETE
  entries (0x305, 0x306, 0x506–0x508), which shifts its emitter tail by
  −3 — so the header wins wherever they differ (notably 0x50B =
  EMITTER_FRAME_KEYFRAMES). The older Renegade mod SDK documentation
  was the source of the original wrong layout and is no longer used.
- DDS: Microsoft's DDS_HEADER / DDS_PIXELFORMAT reference layout.
- INI: the shipped Generals/Zero Hour data files themselves (dialect
  rules inferred from, and validated against, real retail + mod INIs).
- RefPack: the canonical EA/QFS command encoding as documented by the
  `refpack` crate (docs.rs) and the DBPFSharp QfsCompression source —
  then verified byte-for-byte against all 116 retail maps.
- .map: the framing was pinned from the retail files themselves;
  `rea-reference.md` §4 in this folder (REA/Ghidra analysis of the
  retail binary) independently proves the name-keyed Dict model, the
  section set, the property-key vocabulary and the int16 terrain
  arrays — its one named gap (the Dict's own framing, FUN_00572bc0)
  is what the byte iteration here supplies.

## Stage 3 — simulation kernel (slices 1–4)

`zhe.sim` turns the parsed data into a living, deterministic world.

**Template layer** (`Templates.kt`). Every stat is resolved from the real
INI data through the retail reference chains — nothing is hardcoded:
Object → Body module (`MaxHealth`), Object fields (`BuildCost`,
`BuildTime`, `VisionRange`, `KindOf`, `GeometryMajorRadius`),
Object → WeaponSet (`Conditions = None`, PRIMARY slot) → Weapon template
(`PrimaryDamage`, `DamageType`, `AttackRange`, `DelayBetweenShots`,
`WeaponSpeed`, `ClipSize`/`ClipReloadTime`), Object → ArmorSet
(`Conditions = None`) → Armor template (per-DamageType percents; an
unlisted type falls back to the template's `DEFAULT` entry, else 100% —
e.g. TankArmor takes ARMOR_PIERCING at 100% because it lists neither),
Object → `Locomotor = SET_NORMAL` → Locomotor template (`Speed`), and
GameData → `DefaultStartingCash` (10000). Over the real extract set the
DB holds 1,869 object templates, 363 weapons, 53 armors, 182
locomotors. All quantities are integers: milli-units for
distance/health/damage, ten-thousandths for armor, logic ticks for
time (30/sec — the retail frame rate, via the REA-proven
`parseDurationUnsignedInt` ms→frames ×0.03 ceiling conversion:
`DelayBetweenShots = 2000` ms → 60 ticks, `BuildTime = 10.0` s → 300).

**World** (`World.kt`). A parsed .map as sim terrain: ground height
from the heightmap (1 tile = 10 world units; the byte→world height
factor is unpinned by any artifact here, so height is reported as
1 sample = 1 world unit — cosmetic only, combat is 2D), the map's
player sides, `Player_N_Start` waypoint positions, and placed STRUCTURE
objects instantiated as static entities with template health (21 on
Tournament Tundra: WoodTowers, SupplyDocks, SupplyPiles, a TechOilDerrick).
All world (object-space) positions are relative to the PLAYABLE area's
corner — proven in slice 2 on real files: placed-object ranges span
exactly the 2700-unit playable extent of Tundra (not the 4100-unit full
grid), and only with the border offset do its four player starts land
on symmetric open plateau cells (objects on painted-cliff cells drop
511 → 21; a y-flip is decisively worse on MD_USA03).

**Kernel** (`Simulation.kt`). Fixed-step ticks; entities and
projectiles always update in id order. Combat: nearest enemy in weapon
range (ties → lower id), fire on the weapon's real converted cooldown
(with clip / clip-reload handling), a projectile travels at the weapon's
real `WeaponSpeed` and on arrival applies `PrimaryDamage × Armor
multiplier` for its `DamageType`; death at 0 health removes the entity
and is logged. Economy: a production order deducts the full `BuildCost`
immediately (rejected, never negative, when unaffordable) and the unit
spawns at the player's start anchor after `BuildTime` ticks.
Everything is recorded in a structured event log; `digest()` is a
SHA-256 over the log plus the final snapshot. Movement is A*-routed
when a passability grid is attached (below), with a pairwise separation
pass using each template's `GeometryMajorRadius` (separation shoves
are clamped to passable cells when a grid is attached); without a grid
the kernel keeps the slice-1 straight-line movement.

**Passability + pathfinding** (`Pathfinding.kt`, slice 2). A layered
per-cell grid over the full tile space; every blocked cell records its
reason(s), and every layer is derived from decoded real data only:
the HeightMapData border frame; the BlendTileData painted cliff-state
bits — THE painted passability signal (Tundra: the whole frame, 94,498
cells, plus 1,639 interior cells at median height gradient 22); cells
naming a cliff record (`cliffIndices != 0` — unused on Tundra, but
43,292 cells across 20 of the 116 retail maps, so the two cliff signals
are complementary and both block); a slope safety net (gradient
≥ 30 samples/cell — above the non-cliff distribution's p99.9 of 27,
since the painted bits are the authority that deliberately leaves the
maps' ramps passable; exactly 30 slope-only cells on Tundra); and
structure footprints (702 cells from Tundra's 21 statics). Tundra
totals: 97,571 blocked / 70,529 passable of 168,100 cells; all six
player-start pairs are A*-connected (159–186 cells). NO water rule:
the decoded data carries no water level, so water is not modelled
rather than invented. A* is 8-directional with integer costs
(10/14), a no-corner-cutting rule for diagonals, and a total order on
the open set (f, h, index) — identical inputs give identical paths.
Paths are smoothed by greedy farthest-visible shortcut using a
quarter-cell sampling line-of-sight under the same legality rule, so
a smoothed segment never crosses a blocked cell. Movement orders
(move / attack-move) follow the waypoints at template speed;
attack-move replans (throttled) when its chase goal changes cells,
and any unit replans around cells other entities occupy when they
block its next segment. A blocked goal is adjusted to the nearest
passable cell within 2 cells; when no route exists the unit stops,
its order is cleared, and a `PATH_FAILED` event is logged.

**Splash** (slice 2). On projectile impact, bystanders inside the
weapon's `PrimaryDamageRadius` take damage scaled linearly from 100%
at the impact centre to 0 at the radius edge (the parsed weapon data
carries no falloff floor field, so linear-to-0 is the documented
rule), each through its own armor multiplier. The parsed data also
carries no friendly-fire exemption — matching ZH, splash hits friend,
foe, and the shooter itself, and since slice 3 it hits statics too;
the primary target is never double-counted (it takes the direct 100%
hit).

**Armed structures + targetable statics** (slice 3). A static whose
template resolves a PRIMARY weapon (104 such templates in the extract
set, e.g. `AmericaPatriotBattery` → `PatriotMissileWeapon`) acquires
targets and fires with the same cooldown/damage/armor path as mobiles.
Every static is targetable: mobiles and armed statics may select them,
they take damage through the armor path, and on death their
`REASON_STRUCTURE` footprint bits are cleared in place (other reason
bits on those cells — cliff, slope — are preserved). The `Simulation`
defensively copies the passability grid at construction, so one
scenario's battle damage never leaks into the next run's terrain.

**Projectile interception** (slice 3). An in-flight projectile no
longer passes through third parties: when its travel segment
intersects another alive targetable entity — either side, shooter
excluded, intended target left to the arrival rule — the first
intersected entity along the segment (ties to the lower id) takes the
full impact, the splash then centres on it, and an `INTERCEPT` event is
logged. (The retail data even names this rule: several weapons carry
`ProjectileCollidesWith = STRUCTURES`; the kernel generalizes it to
all combatants, labeled.) The homing arrival and fizzle-on-target-death
rules are unchanged when the path is clear.

**Projectile speed via ProjectileObject** (slice 3). Some weapons
declare `WeaponSpeed = 1` with the retail comment "locomotor specifies
speed" (e.g. `PatriotMissileWeapon`); the template layer now resolves
the real chain `Weapon → ProjectileObject → Object → Locomotor Speed`
(e.g. `PatriotMissile` → `PatriotMissileLocomotor`, Speed = 400
dist/sec) instead of letting the missile crawl at 1 unit/sec.

**Supply economy** (slice 3; generalized in slice 4). Trucks whose
template carries a harvester-AI behavior module run a haul state
machine. The retail game has three such module classes sharing one
field schema (`MaxBoxes`, `SupplyCenterActionDelay`,
`SupplyWarehouseActionDelay`), and the template layer recognizes all
three: `SupplyTruckAIUpdate` (China's `ChinaVehicleSupplyTruck`,
4 boxes), `ChinookAIUpdate` (America's `AmericaVehicleChinook`,
8 boxes) and `WorkerAIUpdate` (GLA's `GLAInfantryWorker`, 1 box):
nearest `SupplyDock`/`SupplyPile`/`SupplyPileSmall`/`SupplyWarehouse`
→ load dwell (`SupplyWarehouseActionDelay` per box) → return to the
player's SupplyCenter → unload dwell (`SupplyCenterActionDelay`, one
transaction) → repeat, all movement through the same A* pathfinding.
Each delivered load pays `MaxBoxes × ValuePerSupplyBox` cash —
`4 × 75 = 300` for the real templates (`ChinaVehicleSupplyTruck`,
`GameData.ini` line 248 `ValuePerSupplyBox = 75`) — logged as
`SUPPLY_DELIVERED`. Sources are treated as inexhaustible (the extract
set models them without box counts); a killed truck's cargo is lost
(the death modules carry only FX/debris — no cargo-drop rule exists
in the data).

**Proof** (`probe-src/SimProbe.kt`, run by `build.sh`; log in
`out/sim-probe.txt`). On Tournament Tundra: 4 America Crusaders vs
4 GLA Scorpions + 2 GLA Quad Cannons, attack-moving from their player
starts, plus one Crusader production order — routed through A* over
the derived passability grid, with splash live. Executed result:
battle decided in 2,674 ticks — 568 shots, 6,102.5 damage, 9 deaths
(8 mobiles + 1 neutral static caught in the fighting — statics are
targetable since slice 3), GLA force wiped out, America cash exactly
10000 − 900 = 9100 with the produced Crusader on the field; the Quad
Cannons' SMALL_ARMS fire went through TankArmor's 25% multiplier —
the ≠100% armor path on real data, now including splash spread.
Pathfinding proof, same probe: player starts #1 (129, 284)
and #2 (125, 125) are separated by painted-cliff bands — the straight
line between them crosses 19 blocked cells, the A* route (160 cells,
cost 1622) crosses 0; a Crusader walked it in 1,604 ticks (budget
3,844) occupying a blocked cell on 0 ticks. Two runs of both scenarios
produce identical outcomes; the skirmish digest is
`bb6a465238c5bf51519891741ad4e026bbedb1c135e36b8efbaeede7f37e4316`.

**Slice-3 proofs, same probe.** None of Tundra's 21 placed statics is
armed (verified at runtime), so the armed-static scenario places an
`AmericaPatriotBattery` (owner America) at the America start —
labeled scenario setup on the real map — and orders 3 GLA Scorpions at
it: the battery fired 40 real `PatriotMissileWeapon` shots (delay 8
ticks, missiles at the resolved 400 dist/sec), dealt 1,170.0 damage
and killed all 3 attackers in 3,778 ticks; two runs identical, digest
`34d75590bdb19a3522d78bbc0592292512f62071fcbb33b8be777cce65fac8f5`.
The supply scenario places a `ChinaSupplyCenter` at a third start and
runs a `ChinaVehicleSupplyTruck` against Tundra's real neutral
SupplyDocks: one full round trip in 135 ticks paid exactly
4 × 75 = 300 (cash 5000 → 5300); two runs identical, digest
`b54e074406b0afa1143387444fa7fc631e68bbeef98af8863561d770b4658758`.

**Factory production** (slice 4). Production now happens at a real
structure entity, not at the player anchor: a factory keeps a build
queue — each item costs its real `BuildCost` (deducted at enqueue;
the order is rejected, logged `FACTORY_PRODUCE …` /
`PRODUCE_REJECTED`, when unaffordable or not in the factory's
catalog), takes its real `BuildTime`, then spawns at the factory's
edge onto a passable cell (Chebyshev ring search outward from the
factory's cell) with a move order to the rally point (settable;
default: factory radius + 25 units toward the map's playable centre).

*How the producer↔product association is grounded.* The
`ProductionUpdate` behavior modules on factory objects carry only
door-animation timings — no product lists — so they cannot ground
it. The association **is** fully INI-derivable through the chain the
retail UI itself uses: `Object.CommandSet` → the CommandSet block's
numeric slots (ascending) → each slot's CommandButton block →
buttons with `Command = UNIT_BUILD` contribute their `Object` field
as a product. `TemplateDb` resolves exactly that chain
(`ProductionGraph`, last-wins button definitions, slots in numeric
order, duplicates and unresolvable buttons/objects dropped) — over
the real extract set: **71 producer templates, 245 distinct
products** (e.g. `AmericaWarFactory` → Crusader, Tomahawk, Humvee,
Medic, Paladin, SentryDrone, Avenger, Microwave — slots 1–8 of
`AmericaWarFactoryCommandSet`; `GLAArmsDealer` → 11 products incl.
Scorpion and QuadCannon; `AmericaSupplyCenter` → Chinook;
`GLASupplyStash` → Worker). Two labeled limits: `CommandSetUpgrade`
swaps (a dozer-built upgrade replacing the set) are not followed —
the base CommandSet only — and production ignores power (the kernel
has no power mechanic, so match setups place no power structures).

**Skirmish AI** (slice 4, `zhe.sim.SkirmishAi`). A deterministic
controller per player; decisions on a fixed cadence (every 15 ticks),
every choice by stable rule + entity-id order — no randomness at all.
(a) *Economy*: factory-produced haulers are started on the haul loop
at the supply center; while alive + queued haulers < **2**
(`DESIRED_HAULERS`, labeled sim constant), the cheapest hauler
product is enqueued once (dead haulers are replaced this way).
(b) *Production*: while cash ≥ cheapest combat product + **300**
reserve (`ARMY_RESERVE_CASH`) and pending combat items < **4**
(`ARMY_QUEUE_CAP`), enqueue combat products cycling in
(factory-id, CommandSet-slot) order; combat = armed, mobile,
non-hauler templates. (c) *Defense*: an enemy that can fight within
a structure's own `VisionRange` (from the template) pulls all idle
combat units onto it via attack-move. (d) *Offense*: when the idle
combat army reaches **6** (`WAVE_THRESHOLD`), the whole wave
attack-moves the nearest enemy structure (ties by id); with no
structure left it mops up the lowest-id surviving enemy, else
marches on the enemy start; waves rebuild and repeat. (e) *Loss*: a
player with no structures and no entities is eliminated
(`ELIMINATED` event, idempotent); the match ends when exactly one
registered player remains.

**Slice-4 proof — the AI-vs-AI match, same probe.** America vs GLA
on Tournament Tundra at the first two real player starts; each side
scenario-given its own faction's structures — America:
`AmericaCommandCenter` + `AmericaWarFactory` + `AmericaSupplyCenter`
with a `AmericaVehicleChinook`; GLA: `GLACommandCenter` +
`GLAArmsDealer` + `GLASupplyStash` with a `GLAInfantryWorker` — plus
the real `DefaultStartingCash` (10,000). After setup the match is
fully AI-driven. Result: **America eliminated GLA at tick 6,715**
(cap 60,000) — combat units produced 22 (America) vs 13 (GLA),
supply deliveries 33 vs 18, 31 deaths; final state America cash
5,800, army 8, all 3 structures standing; GLA cash 150, army 0,
structures 0. Two runs identical, match digest
`4c1560ffcfdb39ccc691299fec26ea413a841e050a8aaa4e78ab0c233a071303`;
the slice 1–3 scenario digests are unchanged (no shared mechanics
moved).

**Simplified so far** (labeled, not hidden): projectiles home on
their target when the travel path is clear and fizzle if it dies
first; projectile flight is a straight segment (no ballistic arcs);
supply sources are inexhaustible; attack-move uses vision-range
chasing and holds position while a target is in range; ground height
remains cosmetic (combat is 2D); no water passability (no water level
exists in the decoded data); no experience or veterancy WeaponSets;
a destroyed factory loses its build queue without refund; the
Chinook (an aircraft in retail) and the GLA Worker pathfind on the
ground grid like every other unit; production uses each factory's
base CommandSet only (no `CommandSetUpgrade` swaps) and no power
model; no upgrades, superweapons, map script trees or campaign
logic yet.

**Next**: map script trees / campaign logic and superweapons +
upgrades (Stage 4: progressive completeness) — then per-pixel blend
refinement stays a render-side task.

## Stage 4 — audio core (slice 5)

The game's four ZH audio archives are inventoried, every WAV in them
decodes, the INI audio layer resolves against the archives, and the
simulation's event stream drives a deterministic sound-cue list
(`zhe.audio`: `WavDecoder`, `AudioData`/`AudioResolver`,
`AudioDirector`; proof: `probe-src/AudioProbe.kt`, artifacts
`out/audio-inventory.txt` + `out/audio-cues.txt`).

**Inventory** (entry paths classify by segment: `\Sounds\` = SFX,
`\Speech\` = speech; no music files exist in these archives):

| archive | entries | payload | class |
|---|---|---|---|
| AudioZH.big | 287 | 23,954,022 B | SFX |
| AudioEnglishZH.big | 794 | 58,289,036 B | SFX (English) |
| SpeechZH.big | 12 | 6,174,042 B | speech |
| SpeechEnglishZH.big | 2,430 | 254,156,818 B | speech (English) |
| **total** | **3,523** | **342,573,918 B** | all `.wav` |

**WAV decoder**: RIFF/WAVE with PCM 8/16/24/32-bit and IMA-ADPCM
(4-bit, mono + interleaved stereo) decoded to 16-bit samples.
Sweep over all 3,523 files: **3,523 decoded, 0 failures, 0
decoded-vs-header frame mismatches**; census IMA-ADPCM mono 2,544 /
stereo 28, PCM16 mono 914 / stereo 37; total 552,791,949 frames =
**223 minutes** of audio.

**Event resolution**: the INI layer defines 1,410 AudioEvents
(SoundEffects.ini 743 + Voice.ini 666 + the Default layer), 2,568
DialogEvents (Speech.ini, explicit `Filename`), 68 MusicTracks
(Music.ini, MP3 filenames), and 1,071 FXListDie death modules across
the Object templates. Of the 1,410 AudioEvents, 307 resolve to at
least one file in the four archives; of the 746 distinct event names
the Weapon/Object/MiscAudio data actually references, 744 are defined
and 152 resolve. DialogEvents resolve 2,436/2,568. MusicTracks
resolve 0/68 — their MP3s ship in a music archive that is not among
the four provided (inventory-only). The unresolved mass is one
coherent story: a retail install layers these ZH archives over the
base-Generals audio archives (`Audio.big`, `SpeechEnglish.big`, …),
which were not provided — e.g. the Eva victory/defeat lines
(`EvaUSA_Victory` → `euplvic.wav`, `EvaGLA_Defeat` → `egpldef.wav`)
are defined in Speech.ini but their files are in none of the four
archives. Only 2 referenced names are defined nowhere
(`MisGLA07Convoy16`, `UI_AllCheerSound`).

**Sim hook proof**: the slice-4 AI-vs-AI match (digest
`4c1560ff…1303`, 6,715 ticks — reproduced exactly) fed through the
AudioDirector yields **130 cues** (FIRE 126, CREATE 4), all 130
verified to point at real archive entries; the first cue is the GLA
Scorpion's first shot at t=2098 (`ScorpionTankWeapon` →
`vscoweab.wav`). Mapping rules are the game's own data: Weapon
`FireSound`, template `SoundOnDamaged`/`SoundOnReallyDamaged` (fired
on crossing the 1/2 / 1/4 health states), FXListDie `DeathTypes` →
FXList `Sound`, `VoiceCreate`, MiscAudio money sounds, and the Eva
victory/defeat dialogs. Everything the provided data cannot sound is
counted, never faked: in this match FIRE_UNRESOLVED 1,071 (weapon
sounds whose files live in the missing base archives),
DAMAGE_NO_FIELD 46, DEATH_NO_MATCH 19, SUPPLY_UNRESOLVED 51,
PRODUCE_UNRESOLVED 38, MATCH_END_UNRESOLVED 2.

**What's next**: real-time mixing/playback is a front-end concern
(this core stops at the timed cue list by design); music stays
inventory-only until a music archive is provided; resolution coverage
jumps the day the base-Generals audio archives are supplied.

## Stage 4 — 3D model rendering core (slice 6)

Stage 1 counted W3D meshes; this slice decodes their actual geometry
and renders real Zero Hour models, textured, in 3D (`zhe.render3d`:
`W3dGeometryExtractor`, `Mat4`, `TextureLibrary`, `SoftwareRenderer`;
proof: `probe-src/Render3dProbe.kt`, log `out/render3d-probe.txt`,
renders `out/render3d-<model>-<angle>.png`).

**Extraction**: per MESH chunk — VERTICES, VERTEX_NORMALS, TRIANGLES
indices, TEXTURES names, and material pass 0 / stage 0 STAGE_TEXCOORDS
+ TEXTURE_IDS. Placement comes from the file's own skeleton:
HIERARCHY pivots (60-byte W3dPivotStruct: translation + quaternion,
composed parent-first) linked to meshes by HLOD sub-objects (LOD
array 0) or HMODEL nodes. ZH models use HLOD exclusively (3,398 of
4,429 files; HMODEL occurs in none). Animation chunks are censused,
not decoded (33,079 channels in 1,878 files) — playback is a later
slice.

**Sweep over W3DZH.big** (4,429 files): the extractor reproduces the
stage-1 census exactly — 37,735 meshes, 2,065,100 vertices,
1,212,896 triangles — and **36,356 meshes (96.3%) extract complete**
(positions + indices + per-vertex UVs, header counts agreeing with
chunk payloads, all indices in range). The entire incomplete
remainder is 1,379 meshes with no stage-0 texcoords. Every mesh has
normals; zero meshes have out-of-range indices or header mismatches.
The only 5 file failures are the known CRLF-corrupted `UISabotr_*`
files (stage 1). 45 meshes carry vertex influences; no mesh in the
archive is skin-attached (all placement is rigid HLOD links).

**Rasterizer**: perspective projection + z-buffer, perspective-correct
UV/normal interpolation, bilinear texture sampling, one fixed
directional light (Lambert + ambient), two-sided shading. Pure
Kotlin stdlib, deterministic, 512×512.

**Proof renders** (bind pose, two angles each, read back and verified
recognizable):

| model | file | meshes | verts | tris | textures resolved |
|---|---|---|---|---|---|
| USA Crusader tank | avcrusader.W3D (43,382 B) | 13 | 676 | 348 | 1/2 (324/348 tris textured) |
| USA Detention Camp | ABDetCamp.W3D (47,850 B) | 2 | 877 | 467 | 1/2 (333/467 tris textured) |
| GLA Scorpion tank | UVScorpion.W3D (32,998 B) | 12 | 466 | 263 | 1/5 (137/263 tris textured) |

Model choice is archive-driven: the INI's War Factory model
(`ABWarFact`) is **not in W3DZH.big** — only its animation files
(`_A2E`, `_A9`) and rubble state (`_E`) are; the intact model ships
in the vanilla `W3D.big`. The Detention Camp substitutes as the USA
structure whose main texture is present (the Firebase was rejected
on the same evidence: 0/6 textures present). Texture coverage is
bounded by the same layering as audio (slice 5): ZH models whose
textures shipped in the base game's `Textures.big` (Humvee, most
`Housecolor*` panels, `UVTreads`, muzzle-flash sprites) resolve only
when that archive is provided; missing textures fall back to a flat
per-mesh color and are listed in the probe log. Muzzle-flash FX
placeholder meshes (pivots named `*FX*`) are excluded from the still
renders — in-game they are additive sprites visible only at the
firing instant. The Crusader's measured UV in-range fraction is
0.941 (the rest address repeat-wrapped regions; the sampler clamps
at edges for now).

**What's next**: 3D terrain (heightmap mesh + the stage-2 textured
tiles) with models placed on it, then animation playback (pivot
channels), skinning for the 45 influenced meshes, and an Android
front-end prototype.

(The sampling sentence above — "the sampler clamps at edges for
now" — is superseded by slice 7 step 0 below: sampling wraps, and
model textures are row-flipped into W3D UV order.)

## Stage 4 — the 3D scene (slice 7), and the step-0 skin fix

### Step 0 — the skin did not fit the hull (user-reported; root-caused before any scene work)

The user inspected slice 6's renders and reported the models'
textures sat wrong on the geometry. A diagnostic pass over the
three proof models separated what was sound from what was not:

**Cleared, with numbers.** Auto-framing is a single uniform factor
(no per-axis normalization); the axis convention is W3D Z-up end to
end; projection is square-frame consistent. The HLOD transform
chain is exact: for **every mesh of all three models, the file's
own declared header bounds equal the computed vertex bounds
(Δ = 0.00)**, an independent re-parse of the HLOD sub-object
records (u32 bone index + 32-char name) reproduces the extractor's
links exactly, every pivot quaternion is unit length, and nested
placements check out to the centimeter (the Crusader's barrel
house-color panel lands at pivot-arithmetic x = 17.63; the
Scorpion's missile stands upright under its −90° pivot). Every
mesh in the three models has exactly 1 material pass, 1 texture
stage, 1 texture; texcoord counts equal vertex counts everywhere.
The only non-identity material mapper args in all three models are
the Scorpion treads' `UPerSec=0.1` (the scrolling-tread mapper —
identity at t = 0, so irrelevant to stills).

**The actual defects were all in the texture layer:**

1. **V orientation.** Top-facing-triangle audits showed the
   Crusader's turret deck sampling the atlas's running-gear strip
   (mean sampled rgb(55, 47, 35) where the deck art is tan). A
   labeled-checker render proved UV interpolation itself is even
   and sound; an A/B render with v flipped put decks, treads and
   road wheels on their authored regions on both tanks. Fix:
   `TextureLibrary` flips decoded rows into W3D UV order (v = 0 is
   the displayed image's bottom row) — at the W3D boundary only,
   because the shared DDS/TGA decoders also feed stage 2's
   preview-verified map pipeline.
2. **Clamp → wrap.** Retail meshes address tiled UV regions far
   outside [0, 1] (Detention Camp ground/building mesh: v 0..55.6;
   Scorpion treads: u −2.4..3.3). The slice-6 sampler clamped,
   smearing edge texels across those faces (the camp's streaky
   gray ground). `RenderTexture.sample` now wraps (repeat) in both
   axes, taps included.
3. **House-color shells are geometry, correctly placed — their
   texture is simply absent.** The Crusader's "diagonal plate" is
   `HOUSECOLOR01` (its placed bounds coincide with the chassis it
   wraps; z-range identical), the barrel "cube" is `HOUSECOLOR03`,
   the camp's "roof cubes" are its shell's post caps.
   `Housecolor.tga`/`Housecolor2.tga` exist in **no** archive on
   this machine (they ship in the vanilla `Textures.big`; only a
   different file, `housecolor3.dds`, is present).

**Second review (the flat fallback verdict was rejected):** drawn
opaque in ANY flat color, those shells fabricate slabs, bands and
crates the retail game never shows — in retail their visibility is
gated by the missing texture's alpha channel. The pipeline now
EXCLUDES a house-color mesh while none of its textures resolve
(`HouseColor.excludesFromRender`), with one measured exception:
a mesh that is LOAD-BEARING surface stays, rendered flat
(`HouseColor.isLoadBearing` — it must bridge a > 0.5 coverage gap
in its parent part's longest axis at ≥ 80% coverage, be contained
in the part's cross-extents, and sit ≤ 1.0 mean centroid distance
from the part). The Crusader's `HOUSECOLOR03` is that exception:
BARREL01's triangles span local x [−9.44..3.54] ∪ [5.55..9.42] —
a 2.01-unit hole that HOUSECOLOR03 (span 3.46..5.66, seam vertices
shared, 16/16 vertices bit-identical to the barrel surface) plugs;
excluding it tore the barrel open. Per-exhibit verdicts, all case
(a) overlays with transforms proven exact (three of four chains
are pure identity; the fourth is vertex-identical to its part):
the glacis slab = `AVCRUSADER.HOUSECOLOR01` tris 0–1, a chord quad
floating 0.04–0.66 above the STEPPED chassis glacis beneath it;
the Scorpion's side box and grille cube are both
`UVSCORPION.HOUSECOLOR01` (tris 12–19 / 0–11), a shell standing
0.08 proud of a CLOSED hull (0 chassis triangles inside its
footprint). No exhibit is a pivot error and none is a hidden-state
part.

**Skin-page coverage is the headline limitation** (parent-verified
region-by-region against the extracted atlases — main pages land
on the right parts: wheel-strips on tracks, hatch on the Scorpion
deck, grille on its front): Crusader holds **1 of 2** pages
(`avcrusader.tga` ✓, `Housecolor.tga` ✗), Scorpion **1 of 4**
(`UVScorpion.tga` ✓; `Housecolor2`, `UVScorpion_m`, `UVTreads` ✗),
Detention Camp **1 of 2** (`ABDetCamp.tga` ✓, `Housecolor.tga` ✗).
Every missing page ships in the vanilla `Textures.big` (not
provided); nothing here can fully fit until it arrives, and no
code change will be needed when it does. Mirror check: NO U/V
mirroring defect — the sampler's u path contains no inversion,
the single v inversion is the validated row flip, and targeted
glyph renders (turret cheek, hull side) show stencils, hatches
and the Scorpion's sloped-plate highlight reading in their
authored orientation; per-face mirroring in the data is authored
(symmetric parts share texture space), not a pipeline fault.

BEFORE renders are kept (`out/render3d-<model>-<view>-BEFORE.png`);
the standard renders were regenerated with the fixed core and read
back: with the shells excluded (and the barrel segment kept), both
tanks and the camp read as their retail models on every page we
hold. One slice-6 test relied on clamp plateaus and was rewritten
to assert the hand-computed bilinear blend under wrap semantics.
Suite: **565/565** (487 at slice 6).

### The scene: Tournament Tundra in 3D

`zhe.render3d.Scene` + `probe-src/SceneRenderProbe.kt` (log
`out/scene-probe.txt`, renders `out/scene3d-tundra-{close,wide}.png`).

**Terrain mesh** — the FULL 410×410 grid (border included: the
border is real decoded terrain the retail camera can see; playable
area alone would crop the map's rim mesas). 168,100 lattice
vertices, 334,562 triangles; vertex heights are the raw heightmap
samples under the engine-wide convention 1 sample = 1 world unit
(stage 3 documents that no retail artifact pins the vertical
scale). Ground sampling (`heightAtWorld`) is exact barycentric
interpolation over the mesh's own two triangles per cell (SW–NE
diagonal) — stated here because "bilinear" would be a different,
smoother surface than the one rendered. Texturing reuses stage 2's
decoded tile/blend data through the stage-2 baker verbatim
(albedo only; relief comes from the rasterizer's Lambert term):
atlas 1640×1640 at 4 texels/cell, **texel-resolved cells
168,100/168,100 (100.0%), palette fallbacks 0**, blend mixes
194,384 + extra-blend 8,096, cliff-record cells 0 on this map,
overflow 0. The bake's inherited simplification is resolution
(stage 2's quadrant thumbnails at 4 texels/cell vs retail's
per-pixel blend at full texture resolution) — no blend case is
dropped. The map's WorldInfo carries no water level — terrain
only, nothing invented.

**Placement census** (every non-waypoint object; no subsetting was
needed — the rasterizer draws the full 335,130-triangle scene in
0.6 s): 1,000 objects → **placed 1**, skipped 999 by cause:

| cause | count | examples |
|---|---|---|
| model file absent from W3DZH.big (base model in vanilla W3D.big) | 776 | 754 trees (PT*), SupplyDock → ZBSupplyDK, WoodTower → CBTower, SupplyPileSmall → ZBSmalPile |
| road object (Road INI family — retail draws terrain-conforming ribbons, not W3D) | 164 | DirtRoadSnow |
| no base model in template (invisible ambient/sound objects) | 59 | Amb_* (W3DDefaultDraw) |
| **placed** | **1** | **TechOilDerrick → ZBODerrick** |

The template→model chain is the data's own: per template, the
first Draw (file order) that yields a model — `W3DTreeDraw`'s
`ModelName` (+ `TextureName` override), else
`DefaultConditionState.Model`, else the `ConditionState` named
NONE, else Draw-level `Model`; `ObjectReskin` blocks contribute
their own Draw first, then inherit their base template's. It
resolves 1,841 of 2,115 templates archive-wide; on this map the
sparsity is a property of the DATA (ZH's prop models ship in the
vanilla archive), not of the chain.

**The placed derrick**: full-grid world (2047.8, 2052.7, 213.3) —
its map position plus the 70-cell border offset — grounded by
`heightAtWorld`, rotated by its real −45°. 8/8 meshes complete,
45.7 × 43.9 × 58.3 world units. Its 5 textures (`ZTOiltower`,
`ZTOilPump`, `ZTSlab01`, `CTCrateBoxes`, `Housecolor2`) are absent
from every archive on this machine — TexturesZH holds only the
damage-state variants (`_e`/`_es`/`_n`) — so it renders in the
flat fallback (562 tris), with its house-color shell
`ZBODERRICK.HOUSECOLOR01` excluded under the same rule as the
proof models (measured: not load-bearing — its parent part has
no coverage gap): geometry and UVs are fully decoded, and it
textures itself the moment the vanilla `Textures.big` is
provided, exactly like the audio resolver in slice 5.

**Cameras** (Generals-like oblique, from due south as the game
faces Player 1): close — elevation 36°, distance 240, on the
derrick; wide — elevation 44°, distance 1650, aimed midway between
Player_1_Start and the derrick. Both 1280×960, read back and
verified: textured relief terrain, the derrick standing on its
map-painted concrete pad on the mesa.

**Honest limits**: bind pose only (no animation, no skinning);
muzzle-flash FX placeholder meshes excluded as in slice 6;
house-color overlays with unresolved textures excluded (the one
load-bearing exception renders flat — see the step-0 second
review above); no fog, shadows, or team-color gameplay tinting;
roads are not drawn (ribbon system is a future slice);
the height scale is the documented sim convention. If the vanilla
`W3D.big` + `Textures.big` are ever provided, this same census
places the trees, towers and supply props with no code change.

## Stage 4 — W3D animation decoding and playback (slice 8)

`zhe.render3d.W3dAnimationExtractor` + `zhe.render3d.Animator`
(`src/main/kotlin/zhe/render3d/W3dAnimation.kt`). The structure
below was documented from the retail data itself — full census of
the merged archive (ZH layered over vanilla: 8,889 W3D files,
4,093 carrying animation chunks; the 5 files the stage-1 chunk
parser itself rejects are the same 5 the slice-6 sweep fails on,
and their 16 channels stay unreachable until that parser gap is
closed). Every parseable file decodes with ZERO failures.

**ANIMATION (0x0200, plain) — 4,072 files, 78,397 channels decoded:**

- Header (0x0201) is exactly 44 bytes in every file: u32 version,
  char[16] name, char[16] hierarchyName, u32 numFrames, u32
  frameRate — 30 in every file.
- Channel (0x0202): 12-byte header (u16 firstFrame, u16 lastFrame,
  u16 vectorLen, u16 type, u16 pivot, u16 pad) + f32 keys. Types:
  0/1/2 = X/Y/Z translation (vectorLen 1), 6 = quaternion
  (vectorLen 4, xyzw). No other type occurs. Across plain +
  compressed channels the census counts type 0 → 14,797,
  1 → 12,873, 2 → 16,224, 6 → 36,937; 10,498,914 keys in total.
- **The key count is always lastFrame−firstFrame+1**, keyed to
  frames firstFrame..lastFrame. Proof: all 36,216 plain quaternion
  channels have unit-norm keys at EVERY in-range key (the shipped
  decoder norm-checked 4,636,035 quaternion keys across both
  formats: 0 violations at |norm − 1| > 0.01).
- **Exporter padding**: a channel chunk may carry extra trailing
  slots beyond the keyed range, up to numFrames slots in total —
  21,490 channels carry 1,121,225 surplus slots corpus-wide. The
  surplus is uninitialized exporter memory, NOT keys: in
  ABBarracks_AC.W3D the two slots past each channel's range hold
  the identical ASCII bytes `" Width:80 Height:25 Align:#Cente…"`
  in all three channels. The decoder reads only the keyed range;
  reading the padding as keys manufactures artifacts (e.g. fake π
  flips at the tail of an otherwise uniform spin channel).
- Bit channel (0x0203, visibility): 8-byte header + bit payload of
  ceil(frames/8)+1 bytes in all 1,042 channels; type always 0.
  Bits are read LSB-first (the format's convention; the corpus
  carries no ground truth that could arbitrate bit order).

**COMPRESSED_ANIMATION (0x0280) — only 21 files** (mostly
infantry), 2,434 channels: header (0x0281) has the same 44-byte
layout; channel (0x0282) is time-coded — u32 numKeys, u16 pivot,
u8 vectorLen, u8 type, then numKeys × (u32 timeCode + vectorLen
f32). The size identity `8 + numKeys×(4 + vectorLen×4)` holds for
all 2,434 channels; every time code is monotone inside
[0, numFrames); the type set is the same 0/1/2/6.

**Playback semantics — channels are DELTAS over the bind pose**,
measured, not assumed: across the 12,575 quaternion channels of
self-contained files, frame-0 keys sit a median 0.026 rad from
the IDENTITY quaternion but 0.56 rad from the bind quaternion;
translation frame-0 values sit a median 0.26 from ZERO but 20.3
from the bind component. Decisive case: UVRadarVan's LIGHT02
pivot (bind translation (−12.28, −1.35, 23.33)) has channel
values in [0, 0.01] / [0, 1.03] — absurd as absolute positions,
exact as deltas. So `Animator.posedPivots` composes:
translation = bind + delta (componentwise); rotation =
bind.rotation × delta (delta in the pivot's own local space, so a
mounted part spins about its own axle). Sampling interpolates by
quaternion slerp (type 6) or componentwise lerp; looping wraps
the frame and interpolates the seam for sparse time-coded
channels and for plain channels spanning the full frame range,
while a plain channel outside its keyed range HOLDS its edge key
(the unkeyed frames were never stored — and the chunk padding
past them is garbage, above). `Animator.visibilityAt` applies
the bit channels per pivot.

**Proof — UVRadarVan.W3D** (probe-src/AnimProbe.kt, outputs
`out/anim-radarvan-frame<f>.png` ×6 + `out/anim-radarvan-strip.png`,
log `out/anim-probe.txt`). Pick rationale, from the numbers: the
file is self-contained (31 pivots, model + animation in one
file), its animation has only 5 channels, and its RADAR pivot
channel is a textbook constant-velocity spin — 79 keys over
frames 1..79 stepping exactly 0.0785 rad (4.5°) per frame about
the fixed axis (0.866, −0.433, −0.250). The six strip frames
[0, 13, 27, 40, 54, 67] sample the delta at cumulative
4.5° / 58.5° / 121.5° / 180° / 243° / 301.5° (the probe prints
the [0, 180°] folded form past the half-turn, where the
quaternion double cover flips the axis sign — the same
rotation), and the dish meshes' placed centroid orbits a fixed
centre at constant height (z = 17.18) with radius ≈ 0.63. The
strip was read back and zoom-verified: the dish faces the camera
at frame 0 and shows its dark back at frame 40, exactly a
half-turn apart; everything else on the van is static, matching
the channel list (only RADAR rotates; LIGHT02/03 carry ≤ 1.03-unit
translation deltas). Real-file unit tests pin ABBarracks_AC
(plain: 3 quaternion channels × 89 keys, frames 1..89 — the two
trailing chunk slots are the ASCII padding above) and
NICNSC_ATA2 (compressed: 52 channels, 13 per type). Test suite:
656/656 checks green (the 565 pre-slice checks unbroken + 91 new
animation checks: quaternion math, synthetic fixtures for both
formats + padding, sampling/loop/hold semantics, the two real
files, and a whole-archive decode census).

**Honest limits**: MORPH_ANIMATION (0x02C0) has ZERO occurrences
in the corpus and is not decoded; COMPRESSED_BIT_CHANNEL
(0x0283) likewise never occurs — if met it is counted as
unsupported, never guessed at. Animation is pivot-level (rigid
per pivot): vertex-influence skinning is still not animated (the
45 influence-carrying meshes pose as in slice 6) and PIVOT_FIXUPS
bind matrices are still not applied. Bit order is
convention-based (above). The exporter padding is ignored by
design, on the strength of the corpus evidence.

## Stage 4 — Android prototype (slice 9)

The engine now has a phone runtime: an Android app module in
`android/` (`com.louay.zhkotlin`, minSdk 26 / targetSdk 34) that
compiles the SAME `zhe.*` sources as the JVM build — the app
module's sourceSets point at `../../src/main/kotlin`, so there is
one engine tree with two runtimes, and `./build.sh` plus its
656-check suite are unaffected. No AndroidX, no third-party
libraries: framework APIs + Kotlin stdlib only, and deliberately
no INTERNET or storage permission.

**Renderer** (`ZhGlView.kt`): OpenGL ES 3.0 over a GLSurfaceView.
ES 3.0 was chosen over 2.0 for two concrete reasons — VAOs, and
NPOT textures with mipmaps + repeat wrap (the baked terrain atlas
is 1640x1640; ES 2.0 cannot mip/repeat NPOT). The engine's
`RenderTri` lists upload as interleaved VBOs grouped by texture;
shading mirrors the software rasterizer exactly (one fixed
directional light, Lambert with the same 0.38 ambient floor,
two-sided normal flip, house-color tint multiply), and UVs pass
through unchanged because `RenderTexture` rows are already stored
in W3D UV order. The animated model re-poses through the slice-8
`Animator` every frame (models here are hundreds of triangles, so
per-frame regroup + re-upload is the simplest correct path); the
scene's static soup uploads once. Camera: one-finger drag orbits,
pinch zooms, two-finger drag pans.

**Content** (`EngineLoader.kt`): on first launch the user picks a
folder with the system SAF tree picker (persisted URI grant); the
app reads the retail archives from there — game data NEVER ships
in the APK and NEVER enters this git repo (the same distribution
model as the original port). Recognized content, each attempted
independently with a logged skip reason on failure: the GLA Radar
Van (animated, from `W3DZH.big` + `TexturesZH.big`, layered over
`Textures.big` when present) and the Tournament Tundra 3D scene
(`MapsZH.big` + `INIZH.big` — whose .ini entries are flattened
into the app's private `ini-extract` dir for `TemplateModels` —
plus the layered W3D archives and terrain/texture set; scene
placement now searches the W3D archives in order via a new
layered `SceneBuilder.build` overload). With NO folder picked,
the app runs a **self-test**: `SelfTestArchive.kt` builds a tiny
BIG + W3D + DDS entirely from code (a checkerboard radar truck:
hull/mast on ROOT, spinning dish on DISH, 80 frames of quaternion
spin + Z-bob) and feeds it through the engine's real decoders, so
the APK is verifiable on a phone with zero game files. The
self-test bytes are also verified on the JVM (round-trip through
`BigArchive`/`W3dGeometryExtractor`/`W3dAnimationExtractor`/
`Animator` with numeric pose assertions and software renders).

**Build**: local Gradle does not survive this machine's memory
limits (single-use daemons are killed), so the APK is built by
GitHub Actions (`.github/workflows/android.yml`: JDK 17 + Gradle
8.7, `:app:assembleDebug`, artifact `zh-kotlin-debug-apk`). The
app's Kotlin sources additionally pass a kotlinc compile check
against `android.jar` (API 34) + the JVM engine jar.

**How to try it on a phone**: install the debug APK from the
Actions artifact, launch "ZH Kotlin Engine" — the self-test truck
spins immediately. Then tap "Game data folder" and choose the
folder holding the game's `.big` archives (W3DZH.big,
TexturesZH.big, MapsZH.big, INIZH.big, Terrain.big, TerrainZH.big,
and optionally W3D.big / Textures.big for the base layer). Cycle
views with the View button; drag to orbit, pinch to zoom,
two-finger drag to pan.

**Honest limits**: this is a viewing prototype, not a game yet —
no simulation, no audio, no command UI. Memory profile is the
JVM harness's: archives are held as whole byte arrays
(largeHeap is requested), so the Tundra packet needs a few
hundred MB free and is skipped with a logged reason on
out-of-memory instead of crashing; a streaming/random-access
BIG reader is the known next engineering step. The Radar Van
packet requires the ZH archives (the van is ZH content). Scene
placement degrades gracefully to whichever archives the picked
folder actually contains.

## Stage 4 — switchable simulation tick rate, 30/60 (slice 10)

The logic rate is now a parameter: `Simulation(..., ticksPerSecond
= 30)` by default — the retail rate, bit-identical behaviour — and
60 runs a scenario the way the Generals Online 60 FPS patch runs
retail (twice the logic steps, every per-step duration rescaled).
This is the structural prerequisite for any future networked play
at 60: lockstep needs every client on the same rate with the same
rescaling, and now the kernel has exactly one place where rate
enters.

**The rule**: template durations stay stored in base ticks
(30/s) in `Templates.kt`; the kernel converts each one with
`rescaleTicks(base, rate) = ceil(base * rate / 30)` — the retail
ceiling philosophy of `msecToTicks` — at exactly the point it is
consumed: production queue items (player + factory), weapon
delay/clip-reload cooldowns, supply load/unload dwells, and the
pathfinding replan throttle. Per-second speeds (locomotor,
projectile) needed no table changes: the existing remainder
accumulators now divide by the sim's own rate, so average speed
is exact at any rate. The AI's decision cadence is 0.5 s of game
time at any rate (its constructor default rescales
`DECISION_INTERVAL_TICKS`; an explicit interval still means sim
ticks). Spatial quantities — damage, radii, ranges, costs — are
never rescaled.

**The one mechanism with no duration**: the separation pass pushes
overlapping units fully apart per application — a geometric
correction, not a time. Run every fine tick at 60 it silently
doubled the correction speed per second, and the Tundra match ran
**0.61×** the 30-rate seconds. Its cadence is therefore normalized
(once per base-rate step; every tick at 30, every 2nd at 60),
which is a no-op at the default rate and brought the 60-rate match
to **1.05×**. What remains rate-coupled by construction is only
sampling granularity: projectile interception tests a half-length
segment per step at 60 (finer, if anything more accurate), and
arrival checks quantize to ±1 fine tick.

**Proof** (suite 656 → **712 checks**, `TickRateTests.kt`, all
tick numbers derived by hand beforehand): conversion identity at
30 / exact doubling at 60; movement halfway/arrival at identical
seconds; fire ticks 1/31/61 @30 vs 1/61/121 @60; production spawn
at tick 300 vs 600; first projectile damage at tick 15 vs 30
(exactly 0.5 s of flight at both rates); supply round trip
delivered at tick 433 @30 vs 865 @60 (2×433−1 — the one
order-issuing tick does not double), same 4 boxes / 300 cash; a
synthetic battle at 60 is digest-stable with 18 vs 18 shots and
first death at tick 197 vs 393 over the same 20 s. On real data
(`probe-src/TickRateProbe.kt`): the 30-rate Tundra match digest is
unchanged — `4c1560ff…` (also re-asserted by SimProbe /
ReplayRender / AudioProbe in `./build.sh`) — and at 60 the same
match is deterministic across runs (digest `b42c9f3c…`), America
still eliminates GLA, at tick 14087 = 234.8 s vs 223.8 s,
produced 23/13 vs 22/13, deliveries 34/25 vs 33/18, deaths 30 vs
31. Only rates 30 and 60 are acceptance-tested; other rates run
through the same formulas (durations ceiling to the next fine
tick) but carry no parity measurements yet.

## Stage 4 — streaming BIG reader (slice 11)

The phone verdict on slice 9's viewer was split: the Radar Van
played, but building the Tundra scene ran out of memory — the loader
held every archive's bytes at once (W3DZH 190 MB + W3D 185 MB +
Textures 333 MB + TexturesZH 223 MB + terrain archives ≈ 1.1 GB
before the first triangle existed). Slice 11 removes the bytes, not
the scene:

- **`zhe.big.BigSource`** — the unified archive surface (header
  fields, `entries`, `find`/`contains`, `extract(entry)`,
  `extract(name)`), with one shared name normalization.
  `BigArchive` (in-memory) implements it unchanged; the render
  stack (`TextureLibrary`, `TerrainTextureSet`, `SceneBuilder`
  incl. `findModelBytes`) now programs against the interface, and
  every existing constructor call with a `BigArchive` keeps working
  (Kotlin's `List` covariance covers the archive lists).
- **`zhe.big.StreamedBigArchive`** — a `RandomAccessFile` reader:
  construction reads the 16-byte header + the index region only
  (146 KB for W3DZH's 4,432 entries; under 1 MB for every retail
  archive here), and each `extract` seeks and reads exactly one
  entry's bytes. The index parse mirrors `BigArchive.parse`
  field-for-field — same endianness quirk, same count guard, last
  duplicate wins — and `extract` is synchronized around the shared
  file cursor. It is `Closeable`; owners close what they open.
- **Tests** (`StreamedBigTests.kt`, +232 checks, suite 944): full
  index equality (names/offsets/sizes/order) and byte-exact sampled
  extraction, streamed vs in-memory, on the fixture and on eight
  real archives (W3DZH, INIZH, MapsZH, TexturesZH, TerrainZH,
  Terrain, W3D, Textures), plus a `TextureLibrary` over a streamed
  archive resolving `avcrusader.tga` pixel-identically.
- **Scene proof** (`probe-src/StreamedSceneProbe.kt`, log
  `out/streamed-scene-probe.txt`): the full Tundra build with every
  archive streamed, under **`-Xmx192m`** — the census reproduces
  the slice-7 layered reference exactly: **777 of 1000 objects
  placed** (skips 164 roads + 59 model-less, nothing else),
  **334,562 terrain triangles, 364,714 total**, atlas **168,100 /
  168,100 texel cells (100.0%)**. Post-GC live set after the build:
  **104 MB** (checkpoints: 7 MB after the map parse, 82 MB after
  the atlas bake, 94 MB after the terrain mesh).
- **Android**: `ArchiveSource.openArchive` returns the unified
  `BigSource`; `FileTree` overrides it with `StreamedBigArchive`
  over the real file (archives are never read whole again), the
  SAF tree keeps the in-memory default (content streams cannot
  seek), `arc()` in the loader returns the interface, and evicted
  one-shot archives are closed. Compile-verified against
  android-34 as in the previous slices.

Remaining limits, honestly: a streamed archive keeps its file open
for its lifetime (the loader's cache holds a handful); extraction
is one synchronized cursor, so parallel entry reads serialize;
and the SAF route — only used when all-files access is declined —
still pays the whole-archive memory cost it always did.

## Stage 4 — playable prototype v1 (slice 12)

The viewer is now a game: a human player (touch) against the
deterministic SkirmishAi in a real skirmish on Tournament Tundra,
over the unchanged slices 1–11 kernel.

**Controller** (`zhe.game.GameSession`, new package — registered in
the Android module's srcDirs): setup mirrors the proven slice-4
match exactly (map statics neutral; each side scenario-given its
faction's CommandCenter + vehicle factory + supply structure at its
real player start, one hauler, DefaultStartingCash; factory rally
points toward the enemy). The AI side is a `SkirmishAi` registered
for that player only. The human side gets ONE assist — the join half
of the AI's economy step (an idle human hauler joins the supply
loop) — plus its elimination check; every other human decision goes
through the public API: `orderMove` / `orderAttackMove` (3-wide
formation offsets, id order), `orderAttack` (an attack-move onto the
target's CURRENT position — the kernel has no focus-fire order, and
none was invented), `orderStop` (a hauling truck leaves the loop;
two small kernel additions serve this: `Simulation.cancelSupplyHaul`
and `Simulation.factoryQueueItems`), `enqueueProduction` /
`factoryQueue` / `productsOf` / `setRallyPoint` (delegating to the
kernel's factory production), and an immutable `GameSnapshot`
(tick, outcome, per-player cash/army/structures, per-entity
position/health-permille/presentation facing). Facing is derived
from movement deltas in the snapshot layer only — it never feeds
the kernel, so the determinism contract is untouched: the class
adds no randomness and reads no wall clock, and it is documented
single-threaded (owner serializes step/orders/snapshot).

**Proof**: `GameTests.kt` (+60 checks; suite 944 → **1004**) pins
the API semantics synthetically, including a scripted match to a
real elimination (HUMAN_WON, digests identical ×2). On real data,
`probe-src/GameProbe.kt` (wired into build.sh) drives a scripted
human through GameSession ONLY (SkirmishAi's production numbers,
6-unit attack-move waves, no defense/economy script) against the
GLA AI on the real Tundra + grid: **the script won at tick 4,177 —
15 combat units produced, 11 supply deliveries, 23 deaths** —
digest `b9ca283d…` identical across both runs. The slice-4 match
digest is unchanged (`4c1560ff…`).

**Phone screen** (`GameActivity` + renderer/input extensions):
the Tundra packet's scene is the static board; units/structures
render dynamically from the latest snapshot (per-template
`ModelRenderData` resolved lazily through the same INI→W3D chain,
transformed by position + snapshot facing, with flat health bars
and selection discs). The sim runs on its own thread at the
session rate; UI commands travel through a lock-free queue the sim
thread drains (the session's single-thread contract holds); the GL
thread reads only the published snapshot and rebuilds dynamic
triangles only when the snapshot changes. Camera: fixed RTS tilt
(50°), two-finger pan, pinch zoom, starting over the human base.
Controls: tap own = select, drag = box select, tap ground = move,
tap enemy = attack, tap ground with a factory selected = rally
point, production panel built from the selected factory's real
catalog (cost + queue counts), Stop button, HUD with cash / units
/ structures / match clock / outcome banner. Ground picking
ray-marches the heightfield mesh through the renderer's inverse
VP matrix.

**Two game folders (owner's order, 2026-10-24)**: Zero Hour and
the classic base game live in SEPARATE folders on his phone, so
each has its own picker (in-app browser or per-folder SAF),
persisted independently (`zh_path`/`classic_path`,
`zh_uri`/`classic_uri`; the pre-slice-12 single path migrates to
the ZH slot). `LayeredSource` presents the union with retail
layering — ZH shadows a same-named base archive; the per-type
search orders (W3DZH → W3D → W3DEnglishZH, ...) run across both
folders. His stated layout is the built-in default when it exists
on the device: ZH = the "Command and Conquer Generals Zero Hour
Steam Edition" folder itself, Classic = its `ZH_Generals`
subfolder. Separately, if a picked folder holds none of a game's
marker archives but a child does, the child becomes that game's
root and the status says "(child of selected folder)". The status
names each game's resolved root and, for every archive opened,
which folder served it — a pasted status is now a complete
diagnosis.

**Build-#26 audit — "only the Radar Van appears"** (his device
report): what code inspection PROVES, and what changed —
(1) The old Tundra failure output was a single log line, and the
View button overwrote the status with the current packet's detail:
the reason vanished exactly when he went looking. The full load
report is now pinned under every view. (2) Missing prerequisites
were one lumped sentence naming nothing; they are now enumerated
by archive. (3) The map-entry lookup used `first{}`, whose bare
exception has a null message — indistinguishable from silence; it
is now an explicit "FAILED at parse map" reason, and every packet /
match failure carries its step (open archives / parse map / bake
terrain / extract INI / build scene / build match). (4) A real
memory aggravator: the Radar Van and Tundra blocks each built
their own pair of texture libraries, and `TextureLibrary` caches
decoded textures per instance — every shared texture was decoded
twice and both copies lived through the scene build's peak. One
shared pair is now built per load. REFUTED as framed: the old
single-root FileTree walk (recursive, depth 5) DID reach the
`ZH_Generals` child's archives by basename — indexing depth was
not the failure line (the van itself, a base-game model, loaded).
Still UNPROVEN (needs his status paste from the new build): which
handled path build #26 took on his phone (named missing archive
vs OOM at a named step vs an exception) — the old status predates
the report format that can answer this; and whether a same-named
mod archive shadowed a retail one under the old single-root
`putIfAbsent` scan — the two-root layering removes that class for
game archives, and the origin lines expose it if it ever recurs.

**Honest v1 limits**: no construction/dozer building and no
power mechanic (the kernel models neither — bases are
scenario-given, as in slice 4); no upgrades, superweapons, map
scripts, saves, multiplayer, or faction/map choice (America human
vs GLA AI on Tundra only). Neutral map statics destroyed in the
sim keep rendering (their triangles are baked into the board);
player-owned entities are dynamic and disappear correctly.
Dynamic triangles are rebuilt per snapshot and re-uploaded per
frame (the slice-9 dynamic path) — per-template GPU VBOs with a
matrix uniform are the known next optimization. Unit models
render in bind pose (no per-unit animation playback yet), health
bars are flat world-space quads (not billboards), and picking
intersects the terrain mesh only. The SAF route still pays
whole-archive memory, so on SAF the match build can run out of
memory where the direct-file route fits — the status will name
the step if it happens.

## Stage 4 — fast start (slice 13)

The owner's verdict on the slice-12 app (2026-10-24): "annoying —
on the old port I opened the game directly and nothing loaded in
the background." Slice 12 made him watch a full foreground load —
terrain bake, a 777-object scene build, the INI database, match
setup — before PLAY lit up, and its structure did part of that work
twice: the viewer load and the match load were separate passes, so
every archive was opened twice, the map was parsed twice, and the
texture libraries were built twice (on the SAF route the second
pass re-read whole archives). Slice 13 restructures the start
around the match and caches the one part that is pure derived data.

**One pass, match first** (`EngineLoader.loadMatch`, a single
`LoadContext`): archives open once, the map parses once, the INI
data loads once; the `GameBundle` and the Tundra viewer packet are
both derived from that single pass — the packet shares the bundle's
static triangle list. PLAY is enabled the moment the bundle exists.
The Radar Van packet — viewer-only decoration — no longer blocks
anything: `MainActivity` builds it in a background thread once the
load lands (`loadRadarVan`, its own context), and it joins the View
cycle whenever it finishes, its report lines appended to the pinned
load report (a generation check drops a stale completion if the
user re-picked a folder meanwhile).

**The scene cache** (`zhe.render3d.SceneCache`): the static scene —
baked terrain triangles plus placed-object triangles, with their
textures — is serialized to `filesDir/scene-cache/
tundra-static-scene.bin` after the first build and reloaded on
later launches, skipping the bake and the scene build entirely.
The texture census behind the design (measured, real Tundra): the
364,714 static triangles reference only **24 distinct textures,
3.32M pixels in total** (the 1640×1640 terrain atlas alone is
2.69M), so the whole derived scene serializes to **53 MB**. A cache
entry is trusted only when all three checks hold: the format
version (`FORMAT_VERSION`, bumped whenever a parameter that shapes
the soup changes), the **source fingerprint** — a SHA-256 over the
name + declared size + full entry table of every archive the scene
derives from (MapsZH, INIZH, W3DZH, W3D, TexturesZH, Textures,
TerrainZH, Terrain), computed from the archives the layered source
actually opened, streamed archives contributing their index only —
and the payload's **content hash**, recomputed after load. Counts
in the header are sanity-capped before any allocation; any
corruption, truncation, or mismatch loads as null and the scene
simply rebuilds. The write is atomic (temp file + rename). The
cache holds render data ONLY: TemplateDb, the heightfield, and the
GameSession are rebuilt from the real archives on every launch, so
determinism is structurally untouched — the slice-4 match digest
(`4c1560ff…`) is unchanged, and the scripted-match digest
(`b9ca283d…`) is identical across runs.

**Numbers** (JVM, this machine, streamed archives, from the
`SCENE CACHE PROBE` section of build.sh — the phone's bottleneck is
the same CPU work, so its ratio should be at least as good):

| phase | before (every launch) | after (cache hit) |
|---|---|---|
| parse map | 0.10 s | 0.10 s (still needed: heightfield + sim) |
| bake terrain | 0.62 s | — skipped |
| terrain mesh | 0.33 s | — skipped |
| build scene (777 objects) | 5.03 s | — skipped |
| **static scene total** | **6.11 s** | **1.16 s load (5.3×)** |
| first-launch extra | — | cache write 2.01 s, 53 MB |

Every load now ends with the total in the status the owner reads:
`Ready to play in Xs (cache: hit|miss)`, next to the per-phase
timings the silent-load fix already narrated.

**Proof**: tests **1030/1030** (26 new for the cache: a full round
trip over shared-texture / untextured / UV-less triangles with
texture sharing preserved by identity, byte-identical
re-serialization, corrupt + truncated + garbage +
wrong-fingerprint rejection, fingerprint stability and
order-independence); `probe-src/SceneCacheProbe.kt` repeats the
round trip over the real scene (364,714 triangles, content hash
identical) and prints the before/after above; the Android sources
compile against android-34 with the restructured loader.

**Honest limits**: the FIRST launch still pays the full build
(now narrated step by step) plus a ~2 s cache write; the win is
every launch after that. The cache invalidates when any feeding
archive changes — swapping game files means one slow launch, by
design. The serialized scene costs 53 MB of app-private storage.
On the SAF route the fingerprint still requires opening every
feeding archive (whole-file reads — SAF offers no cheaper
metadata), though the duplicate second pass is gone there too.
TemplateDb and the GameSession build are deliberately not cached:
they are simulation inputs, rebuilt from source data every launch.

## Honest gaps — what is NOT parsed yet

- **Terrain texture pixels**: the sampling pipeline is implemented
  end-to-end (see the MAP section's textured render) and the data is
  now effectively complete: 234 of the 247 texture files Terrain.ini
  names are present on this machine (3 as same-stem DDS in
  TexturesZH.big, 15 as exact-name TGA in TerrainZH.big, 219 by stem
  in the vanilla Terrain.big — 216 of them new), and **every one of
  the 116 retail maps renders at 100.0% real texels**, since none of
  them references any of the 13 still-missing names (NoTexture and
  assorted desert/transition tiles with no same-stem file anywhere). Two refinements also remain: blends mix with a
  constant flag-derived weight rather than the records' per-pixel
  alpha masks, and cliff cells sample their tile's quadrant darkened
  instead of applying the cliff records' custom-UV stretch.
- **.map PolygonTriggers bodies** (only the leading trigger count is
  read), **SidesList teams + PlayerScriptsList** (player sides are
  decoded; the team dictionaries and script trees after them are not),
  and **GlobalLighting values** (counted, not interpreted).
- **.map field semantics still unpinned**: the HeightMapData area pairs
  beyond the playable extent, object header fields B and C, and the
  exact meaning of `declaredPropertyCount` (all kept raw in the model).
- **.wnd window definitions** — 45 of them sit in the mod archive;
  not parsed.
- **W3D depth**: geometry is now fully decoded and rendered
  (stage 4 slice 6: indices, normals, UVs, texture names, HIERARCHY
  pivots, HLOD/HMODEL placement — 96.3% of W3DZH.big's 37,735 meshes
  extract complete), and animation is decoded and played back
  (stage 4 slice 8: plain + compressed channels, delta-over-bind
  posing). Still not decoded: MORPH_ANIMATION and
  COMPRESSED_BIT_CHANNEL (zero occurrences in the corpus),
  PIVOT_FIXUPS bind matrices and vertex-influence skinning
  (45 meshes carry influences), and multi-pass materials beyond
  pass 0 / stage 0.
- **DDS payload**: DXT1/DXT3/DXT5 decompression to pixels **is**
  implemented (`zhe.dds.DdsImage`, mip 0 only; DX10 extended headers
  rejected — none occur in the provided archives). TGA **is**
  implemented (`zhe.map.TgaImage`) for the map pipeline.
- **INI semantics**: values stay raw strings (no numeric typing), no
  cross-file `include` resolution, no macro/template expansion, field
  vs module disambiguation is structural (indentation-based) rather
  than schema-based like the original engine's data-driven parser.
- **Audio** (.wav/.mp3 banks), **.csf** string tables, **saves/replays**
  — untouched.
