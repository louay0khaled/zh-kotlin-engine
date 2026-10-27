#!/usr/bin/env bash
# Slice 26: run the load-timing probe 3x cold + 3x warm and print
# per-phase medians. Cold = fresh work dir per run; warm = the first
# cold run's work dir reused (extracted INIs + scene cache + census
# TSV all in place, the second-launch state).
set -euo pipefail
cd "$(dirname "$0")/.."

export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/jdk}"
export PATH="$JAVA_HOME/bin:$PATH"
KOTLINC="${KOTLINC:-$HOME/workspace/tools/kotlinc/bin/kotlinc}"

USER_FILES="$HOME/workspace/user/files"
DATA_DIR="$PWD/data"
BASE="${1:-out/load-timing}"
mkdir -p "$BASE"

"$KOTLINC" -cp out/stage1.jar probe-src/LoadTimingProbe.kt -include-runtime -d out/load-timing-probe.jar

for i in 1 2 3; do
  rm -rf "$BASE/cold$i"
  echo "--- cold run $i ---"
  java -Xmx3g -Djava.awt.headless=true -cp out/load-timing-probe.jar:out/stage1.jar probe.LoadTimingProbeKt \
    cold "$BASE/cold$i" "$USER_FILES" "$DATA_DIR" | tee "$BASE/cold$i.log"
done
for i in 1 2 3; do
  echo "--- warm run $i (workdir of cold run 1) ---"
  java -Xmx3g -Djava.awt.headless=true -cp out/load-timing-probe.jar:out/stage1.jar probe.LoadTimingProbeKt \
    warm "$BASE/cold1" "$USER_FILES" "$DATA_DIR" | tee "$BASE/warm$i.log"
done

python3 - "$BASE" <<'EOF'
import glob, statistics, sys
base = sys.argv[1]
def phases(pattern):
    runs = []
    for f in sorted(glob.glob(pattern)):
        d = {}
        for line in open(f, encoding="utf-8", errors="replace"):
            p = line.rstrip("\n").split("\t")
            if len(p) == 3 and p[0] == "PHASE":
                d[p[1]] = float(p[2])
        if d: runs.append(d)
    names = []
    for r in runs:
        for k in r:
            if k not in names: names.append(k)
    return {k: statistics.median([r[k] for r in runs if k in r]) for k in names}, len(runs)
cold, nc = phases(f"{base}/cold*.log")
warm, nw = phases(f"{base}/warm*.log")
names = list(cold) + [k for k in warm if k not in cold]
print(f"\n===== LOAD TIMING MEDIANS (cold n={nc}, warm n={nw}) =====")
print(f"{'phase':28s} {'cold ms':>10s} {'warm ms':>10s}")
for k in names:
    c = cold.get(k); w = warm.get(k)
    print(f"{k:28s} {('%10.1f' % c) if c is not None else '         -'} {('%10.1f' % w) if w is not None else '         -'}")
EOF
