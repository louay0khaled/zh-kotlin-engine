#!/usr/bin/env bash
# Stage-1 build + proof harness: compiles every Kotlin source with the
# standalone kotlinc (no Gradle, no Android SDK) and runs the test suite
# and the real-asset probe.
set -euo pipefail
cd "$(dirname "$0")"

export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/jdk}"
export PATH="$JAVA_HOME/bin:$PATH"
KOTLINC="${KOTLINC:-$HOME/workspace/tools/kotlinc/bin/kotlinc}"

mkdir -p out
# shellcheck disable=SC2046
"$KOTLINC" $(find src -name '*.kt' | sort) -include-runtime -d out/stage1.jar

echo "================ TESTS ================"
java -jar out/stage1.jar test

echo "================ REAL ASSET PROBE ================"
java -jar out/stage1.jar probe

echo "================ MAP PROBE ================"
"$KOTLINC" -cp out/stage1.jar probe-src/MapProbe.kt -include-runtime -d out/map-probe.jar
java -Djava.awt.headless=true -cp out/map-probe.jar:out/stage1.jar probe.MapProbeKt \
  "$HOME/workspace/user/files/MapsZH_2_7444.big" \
  "$HOME/workspace/user/files/MapCache_3_gswh.ini" \
  out | tee out/map-probe.txt

echo "================ SIM PROBE (stage 3) ================"
"$KOTLINC" -cp out/stage1.jar probe-src/SimProbe.kt -include-runtime -d out/sim-probe.jar
java -Djava.awt.headless=true -cp out/sim-probe.jar:out/stage1.jar probe.SimProbeKt \
  out/extract \
  "$HOME/workspace/user/files/MapsZH_2_7444.big" | tee out/sim-probe.txt

echo "================ GAME PROBE (stage 4 slice 12: scripted human vs AI) ================"
"$KOTLINC" -cp out/stage1.jar probe-src/GameProbe.kt -include-runtime -d out/game-probe.jar
java -Djava.awt.headless=true -cp out/game-probe.jar:out/stage1.jar probe.GameProbeKt \
  out/extract \
  "$HOME/workspace/user/files/MapsZH_2_7444.big" | tee out/game-probe.txt

echo "================ BUILD PROBE (stage 4 slice 17: AI builds from scratch + power, real data) ================"
"$KOTLINC" -cp out/stage1.jar probe-src/BuildProbe.kt -include-runtime -d out/build-probe.jar
java -Djava.awt.headless=true -cp out/build-probe.jar:out/stage1.jar probe.BuildProbeKt \
  out/extract \
  "$HOME/workspace/user/files/MapsZH_2_7444.big" | tee out/build-probe.txt

echo "================ TEXTURED RENDER (stage 2, real texels) ================"
if [ -f data/TexturesZH.big ] || [ -f data/TerrainZH.big ] || [ -f data/Terrain.big ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/MapTexturedRender.kt -include-runtime -d out/map-textured-render.jar
  # Texture archives in resolution order; each is optional.
  TEXARGS=()
  [ -f data/TexturesZH.big ] && TEXARGS+=(data/TexturesZH.big)
  [ -f data/TerrainZH.big ] && TEXARGS+=(data/TerrainZH.big)
  [ -f data/Terrain.big ] && TEXARGS+=(data/Terrain.big)
  for m in "Tournament Tundra.map" "Whiteout.map" "MD_USA03.map" "TheFrontline.map"; do
    java -Djava.awt.headless=true -cp out/map-textured-render.jar:out/stage1.jar probe.MapTexturedRenderKt \
      "$HOME/workspace/user/files/MapsZH_2_7444.big" \
      "$HOME/workspace/user/files/INIZH_0_awf8.big" \
      "${TEXARGS[@]}" "$m" 4
  done
else
  echo "no texture archives in data/; textured render skipped"
fi

echo "================ REPLAY VIDEO (stage 3 slice 4) ================"
if command -v ffmpeg >/dev/null 2>&1; then
  "$KOTLINC" -cp out/stage1.jar probe-src/ReplayRender.kt -include-runtime -d out/replay-render.jar
  java -Djava.awt.headless=true -cp out/replay-render.jar:out/stage1.jar probe.ReplayRenderKt \
    out/extract \
    "$HOME/workspace/user/files/MapsZH_2_7444.big" | tee out/replay-probe.txt
else
  echo "ffmpeg not found; replay video skipped"
fi

echo "================ AUDIO PROBE (stage 4 slice 5) ================"
if [ -f data/AudioZH.big ] || [ -f data/AudioEnglishZH.big ] || [ -f data/SpeechZH.big ] || [ -f data/SpeechEnglishZH.big ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/AudioProbe.kt -include-runtime -d out/audio-probe.jar
  java -Xmx3g -Djava.awt.headless=true -cp out/audio-probe.jar:out/stage1.jar probe.AudioProbeKt \
    out/extract \
    "$HOME/workspace/user/files/MapsZH_2_7444.big" \
    data | tee out/audio-probe.txt
else
  echo "no audio archives in data/; audio probe skipped"
fi

echo "================ AUDIO WIRING PROBE (stage 4 slice 19: feed + layered resolution + music) ================"
if [ -f data/AudioZH.big ] || [ -f data/AudioEnglishZH.big ] || [ -f data/SpeechZH.big ] || [ -f data/SpeechEnglishZH.big ] || [ -f data/Audio.big ] || [ -f data/Speech.big ] || [ -f data/Music.big ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/AudioWiringProbe.kt -include-runtime -d out/audio-wiring-probe.jar
  java -Xmx3g -Djava.awt.headless=true -cp out/audio-wiring-probe.jar:out/stage1.jar probe.AudioWiringProbeKt \
    out/extract \
    data | tee out/audio-wiring-probe.txt
else
  echo "no audio archives in data/; audio wiring probe skipped"
fi

echo "================ RENDER3D PROBE (stage 4 slice 6) ================"
if [ -f "$HOME/workspace/user/files/W3DZH.big" ] && [ -f data/TexturesZH.big ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/Render3dProbe.kt -include-runtime -d out/render3d-probe.jar
  java -Djava.awt.headless=true -cp out/render3d-probe.jar:out/stage1.jar probe.Render3dProbeKt \
    "$HOME/workspace/user/files/W3DZH.big" \
    data/TexturesZH.big \
    out | tee out/render3d-probe.txt
else
  echo "W3DZH.big or TexturesZH.big missing; render3d probe skipped"
fi

echo "================ ANIM PROBE (stage 4 slice 8) ================"
if [ -f out/merged/w3d-layered.big ] && [ -f out/merged/tex-layered.big ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/AnimProbe.kt -include-runtime -d out/anim-probe.jar
  java -Xmx2g -Djava.awt.headless=true -cp out/anim-probe.jar:out/stage1.jar probe.AnimProbeKt \
    out/merged/w3d-layered.big \
    out/merged/tex-layered.big \
    out | tee out/anim-probe.txt
else
  echo "merged archives missing; anim probe skipped"
fi

echo "================ SCENE RENDER (stage 4 slice 7) ================"
if [ -f "$HOME/workspace/user/files/W3DZH.big" ] && [ -f "$HOME/workspace/user/files/MapsZH_2_7444.big" ] \
   && [ -f "$HOME/workspace/user/files/INIZH_0_awf8.big" ] \
   && [ -f data/TexturesZH.big ] && [ -f data/TerrainZH.big ] && [ -f data/Terrain.big ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/SceneRenderProbe.kt -include-runtime -d out/scene-probe.jar
  java -Djava.awt.headless=true -cp out/scene-probe.jar:out/stage1.jar probe.SceneRenderProbeKt \
    "$HOME/workspace/user/files/MapsZH_2_7444.big" \
    "$HOME/workspace/user/files/INIZH_0_awf8.big" \
    out/extract \
    "$HOME/workspace/user/files/W3DZH.big" \
    data/TexturesZH.big \
    data/TerrainZH.big \
    data/Terrain.big \
    out | tee out/scene-probe.txt
else
  echo "scene archives missing; scene render skipped"
fi

echo "================ SKIRMISH PROBE (stage 4 slice 18: faction + map choice, from-scratch matches) ================"
"$KOTLINC" -cp out/stage1.jar probe-src/SkirmishProbe.kt -include-runtime -d out/skirmish-probe.jar
java -Djava.awt.headless=true -cp out/skirmish-probe.jar:out/stage1.jar probe.SkirmishProbeKt \
  out/extract \
  "$HOME/workspace/user/files/MapsZH_2_7444.big" | tee out/skirmish-probe.txt

echo "================ SCENE CACHE MAP PROBE (stage 4 slice 18: per-map cache, non-Tundra map) ================"
if [ -f "$HOME/workspace/user/files/W3DZH.big" ] && [ -f data/W3D.big ] \
   && [ -f "$HOME/workspace/user/files/MapsZH_2_7444.big" ] \
   && [ -f "$HOME/workspace/user/files/INIZH_0_awf8.big" ] \
   && [ -f data/TexturesZH.big ] && [ -f data/Textures.big ] \
   && [ -f data/TerrainZH.big ] && [ -f data/Terrain.big ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/SceneCacheMapProbe.kt -include-runtime -d out/scene-cache-map-probe.jar
  java -Djava.awt.headless=true -cp out/scene-cache-map-probe.jar:out/stage1.jar probe.SceneCacheMapProbeKt \
    "$HOME/workspace/user/files/MapsZH_2_7444.big" \
    "$HOME/workspace/user/files/INIZH_0_awf8.big" \
    out/extract \
    "$HOME/workspace/user/files/W3DZH.big" \
    data/W3D.big \
    data/TexturesZH.big \
    data/Textures.big \
    data/TerrainZH.big \
    data/Terrain.big \
    "Tournament Desert.map" \
    out/scene-cache-test | tee out/scene-cache-map-probe.txt
else
  echo "layered scene archives missing; scene cache map probe skipped"
fi

echo "================ PATCH CENSUS (stage 4 slice 21: Community Patch layer, typed diff) ================"
if [ -f data/500_900_CommunityPatch_CoreINI.big ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/PatchCensusProbe.kt -include-runtime -d out/patch-census.jar
  java -Xmx3g -Djava.awt.headless=true -cp out/patch-census.jar:out/stage1.jar probe.PatchCensusProbeKt \
    out/extract \
    data/500_900_CommunityPatch_CoreINI.big | tee out/patch-census.txt
else
  echo "community patch archive missing; patch census skipped"
fi

echo "================ PATCHED PROBES (stage 4 slice 21: the six digest scenarios, patch layer active) ================"
if [ -f data/500_900_CommunityPatch_CoreINI.big ]; then
  java -Djava.awt.headless=true -cp out/sim-probe.jar:out/stage1.jar probe.SimProbeKt \
    out/extract \
    "$HOME/workspace/user/files/MapsZH_2_7444.big" \
    data/500_900_CommunityPatch_CoreINI.big | tee out/sim-probe-patched.txt
  java -Djava.awt.headless=true -cp out/game-probe.jar:out/stage1.jar probe.GameProbeKt \
    out/extract \
    "$HOME/workspace/user/files/MapsZH_2_7444.big" \
    data/500_900_CommunityPatch_CoreINI.big | tee out/game-probe-patched.txt
  java -Djava.awt.headless=true -cp out/build-probe.jar:out/stage1.jar probe.BuildProbeKt \
    out/extract \
    "$HOME/workspace/user/files/MapsZH_2_7444.big" \
    data/500_900_CommunityPatch_CoreINI.big | tee out/build-probe-patched.txt
  java -Djava.awt.headless=true -cp out/skirmish-probe.jar:out/stage1.jar probe.SkirmishProbeKt \
    out/extract \
    "$HOME/workspace/user/files/MapsZH_2_7444.big" \
    data/500_900_CommunityPatch_CoreINI.big | tee out/skirmish-probe-patched.txt
else
  echo "community patch archive missing; patched probes skipped"
fi

echo "================ GUI CENSUS (stage 4 slice 22: original .wnd GUI foundation) ================"
if [ -f data/WindowZH.big ] && [ -f data/Ini.big ] && [ -f "$HOME/workspace/user/files/INIZH_0_awf8.big" ] \
   && [ -f data/TexturesZH.big ] && [ -f data/Textures.big ] && [ -f "$HOME/workspace/user/files/W3DZH.big" ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/GuiCensusProbe.kt -include-runtime -d out/gui-census.jar
  java -Xmx2g -Djava.awt.headless=true -cp out/gui-census.jar:out/stage1.jar probe.GuiCensusProbeKt \
    data/WindowZH.big \
    data/Ini.big \
    "$HOME/workspace/user/files/INIZH_0_awf8.big" \
    data/TexturesZH.big \
    data/Textures.big \
    "$HOME/workspace/user/files/W3DZH.big" \
    out/gui \
    out/gui-census.txt
else
  echo "GUI archives missing; gui census skipped"
fi

echo "================ GUI MENU MODELS (stage 4 slice 23: original menus in-app) ================"
if [ -f data/WindowZH.big ] && [ -f data/Ini.big ] && [ -f "$HOME/workspace/user/files/INIZH_0_awf8.big" ] \
   && [ -f data/TexturesZH.big ] && [ -f data/Textures.big ] && [ -f "$HOME/workspace/user/files/W3DZH.big" ] \
   && [ -f "$HOME/workspace/user/files/W3DEnglishZH.big" ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/GuiMenuProbe.kt -include-runtime -d out/gui-menu.jar
  java -Xmx2g -Djava.awt.headless=true -cp out/gui-menu.jar:out/stage1.jar probe.GuiMenuProbeKt \
    data/WindowZH.big \
    data/Ini.big \
    "$HOME/workspace/user/files/INIZH_0_awf8.big" \
    data/TexturesZH.big \
    data/Textures.big \
    "$HOME/workspace/user/files/W3DZH.big" \
    "$HOME/workspace/user/files/W3DEnglishZH.big" \
    out/gui-menu-census.txt
else
  echo "GUI menu archives missing; gui menu probe skipped"
fi

echo "================ GUI MOD FOUNDATION (stage 4 slice 24: UI override mod groundwork) ================"
if [ -f data/WindowZH.big ] && [ -f data/Ini.big ] && [ -f "$HOME/workspace/user/files/INIZH_0_awf8.big" ] \
   && [ -f data/TexturesZH.big ] && [ -f data/Textures.big ] && [ -f "$HOME/workspace/user/files/W3DZH.big" ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/GuiModProbe.kt -include-runtime -d out/gui-mod.jar
  java -Xmx2g -Djava.awt.headless=true -cp out/gui-mod.jar:out/stage1.jar probe.GuiModProbeKt \
    data/WindowZH.big \
    data/Ini.big \
    "$HOME/workspace/user/files/INIZH_0_awf8.big" \
    data/TexturesZH.big \
    data/Textures.big \
    "$HOME/workspace/user/files/W3DZH.big" \
    out/gui-mod-inventory.txt \
    out/zh-ui-mod-skeleton.big | tee out/gui-mod-probe.txt
else
  echo "GUI mod archives missing; gui mod probe skipped"
fi

echo "================ CONTROL BAR (parity slice Track B: original in-match bar + command sets) ================"
if [ -f data/WindowZH.big ] && [ -f data/Ini.big ] && [ -f "$HOME/workspace/user/files/INIZH_0_awf8.big" ] \
   && [ -f data/TexturesZH.big ] && [ -f data/Textures.big ] && [ -f "$HOME/workspace/user/files/W3DZH.big" ] \
   && [ -f "$HOME/workspace/user/files/W3DEnglishZH.big" ] && [ -d out/extract ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/ControlBarProbe.kt -include-runtime -d out/controlbar-probe.jar
  java -Xmx2g -Djava.awt.headless=true -cp out/controlbar-probe.jar:out/stage1.jar probe.ControlBarProbeKt \
    data/WindowZH.big \
    data/Ini.big \
    "$HOME/workspace/user/files/INIZH_0_awf8.big" \
    data/TexturesZH.big \
    data/Textures.big \
    "$HOME/workspace/user/files/W3DZH.big" \
    "$HOME/workspace/user/files/W3DEnglishZH.big" \
    out/extract \
    out/controlbar-census.txt
else
  echo "control bar archives missing; control bar probe skipped"
fi

echo "================ SCENE CACHE PROBE (stage 4 slice 13: fast start) ================"
if [ -f "$HOME/workspace/user/files/W3DZH.big" ] && [ -f data/W3D.big ] \
   && [ -f "$HOME/workspace/user/files/MapsZH_2_7444.big" ] \
   && [ -f "$HOME/workspace/user/files/INIZH_0_awf8.big" ] \
   && [ -f data/TexturesZH.big ] && [ -f data/Textures.big ] \
   && [ -f data/TerrainZH.big ] && [ -f data/Terrain.big ]; then
  "$KOTLINC" -cp out/stage1.jar probe-src/SceneCacheProbe.kt -include-runtime -d out/scene-cache-probe.jar
  java -Djava.awt.headless=true -cp out/scene-cache-probe.jar:out/stage1.jar probe.SceneCacheProbeKt \
    "$HOME/workspace/user/files/MapsZH_2_7444.big" \
    "$HOME/workspace/user/files/INIZH_0_awf8.big" \
    out/extract \
    "$HOME/workspace/user/files/W3DZH.big" \
    data/W3D.big \
    data/TexturesZH.big \
    data/Textures.big \
    data/TerrainZH.big \
    data/Terrain.big \
    out/scene-cache-probe.bin | tee out/scene-cache-probe.txt
else
  echo "layered scene archives missing; scene cache probe skipped"
fi
