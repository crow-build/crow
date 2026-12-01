#!/usr/bin/env bash
# E2 sweep: app-code DEX size and method count, Crow vs Compose, at several dynamic-argument ratios.
# Usage: benchmarks/e2/sweep.sh [ratios...]   (default 0.1 0.35 0.6). Needs the Android SDK.
set -euo pipefail
cd "$(dirname "$0")/../.."
AA="$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer"
OUT="$(mktemp -d)"
RATIOS=("$@")
[[ ${#RATIOS[@]} -eq 0 ]] && RATIOS=(0.1 0.35 0.6)
for ratio in "${RATIOS[@]}"; do
  python3 -I benchmarks/e2/generate.py "$ratio" >/dev/null
  gradle :benchmarks:e2-crow:assembleMeasure :benchmarks:e2-compose:assembleMeasure -q --console=plain >/dev/null
  for fw in crow compose; do
    apk=$(ls benchmarks/e2-$fw/build/outputs/apk/measure/*.apk)
    "$AA" dex packages --defined-only "$apk" > "$OUT/$fw-$ratio.tsv" 2>/dev/null
    echo "ratio=$ratio framework=$fw"
    python3 -I benchmarks/e2/app_code.py "$OUT/$fw-$ratio.tsv"
  done
done
python3 -I benchmarks/e2/generate.py >/dev/null # restore the default catalog
