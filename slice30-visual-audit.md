# Slice 30 — visual defect audit (device screenshots, 2026-10-29)

Source: 3 screenshots from the user on the post-hotfix build (remote main
02a1585): Alpine Assault skirmish, America. **The hotfix works** — the
skirmish loads and plays (selection, orders, economy, construction all
live). What follows is everything visibly wrong, in fix order.

## D1 — Floodlight beams render as opaque white solids (worst offender)
Construction-site / building floodlight cones are huge, hard-edged,
fully opaque white-yellow triangles. In retail they are faint additive
gradient glows. Candidates: the GL path (ZhGlView) not applying the
per-mesh blend spec / alpha the data carries (Materials.kt models it
for the software path), or the beam gradient texture unresolved →
white. Affects every lit structure + construction site.

## D2 — Infantry weapons detached
Rangers' rifles render as dark flat slabs floating beside / below the
soldiers, unposed. Soldiers are skinned; the rifle is a rigid mesh
with NO vertex influences, so it must ride its parent bone's matrix —
the skinning path (Skinning.kt notes cover no-influence meshes) is not
applying the bone transform to it. Poses also read stiff; hands empty.

## D3 — ControlBar unskinned + portrait overflow
In-match sidebar is a white slab with black bars and empty white
command cells; the selection info panel is flat blue with the raw
template name clipped ("mericaVehicleDozer" — starts off-panel); only
one cameo renders; the bottom build row overflows the right screen
edge ("AMERIC…" cut). Original skin textures/portraits are not being
drawn, and the landscape-designed layout is not fitted to portrait.

## D4 — Match timer digits localized + reversed
HUD clock shows reversed Arabic-Indic digits. PROVEN in code:
GameActivity.refreshHud uses `"%d:%02d".format(...)` with the default
locale (Arabic device → localized digits + RTL bidi flip). Every other
HUD number goes through Int.toString (Latin, fine). Fix: Locale.US.

## D5 — Terrain blend checkerboard
Grass/terrain transitions show a coarse diamond checker — the known
deferral: per-pixel blend alpha masks not applied, so tile blends are
hard-edged. (From the stage-3 remaining list; now visibly dominant at
playing zoom.)

## D6 — Unidentified solid-green cylinder
A large flat pure-green low-poly disc/cylinder sits by the supply
containers near the dozer (screenshot 2). NOT the placement ghost
(that is a square quad, GameActivity 0xFF2ECC40 — itself too opaque vs
retail's translucent ghost) and NOT the muted-hash texture fallback
(Scene.kt:845). To identify: match the Alpine scene object census
against the position (start-base supply area) before fixing.

## D7 — No shadows anywhere
Units and buildings cast nothing — everything floats on the terrain.
Retail has blob/contact grounding at minimum. Needs a shadow pass
(blob shadows from bounds are the cheap honest first step).

## D8 — Draw cost: ~390 KB re-uploaded per frame, 32–41 fps
HUD counters from his screenshots: 340k tris, ~303–323 draws,
328–394 KB upload/frame, draw 22–39 ms of a 24–43 ms frame; sim is
healthy (1.1–1.3 ms). The 60 fps directive fails on the render side:
static geometry must not re-upload per frame.

## Working correctly (for the record)
Skirmish load (hotfix), building textures/models (Strategy Center,
Barracks, Power Plant all detailed), dozer model, trees, chainlink
alpha, selection + orders + build flow, economy/power HUD, sim speed.

## D9 — Civilian house textures don't match their geometry (added 01:47)
Device screenshot (Alpine town area): house roofs AND walls wear one
soft mottled grey-pink "cloudy" texture that flows across geometry
edges; dormers float on it; one house renders washed-out/white. The
user's words: «جلد المنازل غير مطابق للهيكل». Two candidate
mechanisms, both checkable from data the engine already collects:
(a) a single texture replacing every mesh texture of the model (the
treeTextureName override path in buildModelRenderData does exactly
this when a name resolves — a misclassified prop would wear one
texture whole); (b) a stem collision in TextureLibrary.resolve
(first library / first stem match wins across archives). Identification:
buildModelRenderData already records referenced/resolved/missing per
model — surface that report for the Alpine civilian-house templates
and compare against the W3D's own texture names before fixing.
Also in the same shot: an unidentified bright-green horizontal bar
behind the trees (cf. D6 — same family, unidentified).

## Note — shaders (user question, 01:47)
The engine does NOT run the game's original shaders and cannot: they
are DirectX-era programs for the PC W3D renderer (ShadersZH.big);
Android renders through OpenGL ES. Like every reimplementation
(OpenSAGE included), the material/shader SETTINGS in the W3D data
must be translated into the engine's own pipeline. Current state:
the GL path applies only part of the authored material state (D1 is
the visible proof), W3D per-material lighting/specular settings are
not translated yet, and dynamic shadows do not exist (D7). The goal
is reproducing the shaders' EFFECT, not executing their code.
