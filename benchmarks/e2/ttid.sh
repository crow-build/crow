#!/usr/bin/env bash
# E2 cold start: time to initial display (am start -W TotalTime) of the measure builds, Crow vs
# Compose. Each app is compiled with `-m verify` (a fresh install without a cloud profile), then
# both are cold-started RUNS times, interleaved and alternating which goes first. Prints the
# median and all samples in ms.
# Usage: benchmarks/e2/ttid.sh [runs] [screen] [compile-mode]   (build the measure APKs first)
# compile-mode: verify (default: a fresh install without profiles) or speed-profile (an install
# with the baseline profiles shipped in the APK; Compose's libraries ship them, Crow doesn't yet).
set -euo pipefail
cd "$(dirname "$0")/../.."
RUNS="${1:-15}"
SCREEN="${2:-0}"
MODE="${3:-verify}"
# Install and compile both first, then let the device settle: post-install work and a just-finished
# host build distort the first launches badly (medians of 1.1 s instead of 0.4 s were seen).
for fw in crow compose; do
  adb install -r "$(ls benchmarks/e2-$fw/build/outputs/apk/measure/*.apk)" >/dev/null
  adb shell cmd package compile -m "$MODE" -f "crow.bench.e2.$fw" >/dev/null
done
sleep 20
launch() {
  adb shell am force-stop "crow.bench.e2.$1"
  sleep 1
  adb shell am start -W -n "crow.bench.e2.$1/e2.app.MainActivity" --ei screen "$SCREEN" | awk '/TotalTime/ {print $2}'
}
crow=""
compose=""
for ((r = 0; r < RUNS; r++)); do
  if ((r % 2 == 0)); then
    crow+="$(launch crow) "; compose+="$(launch compose) "
  else
    compose+="$(launch compose) "; crow+="$(launch crow) "
  fi
done
report() {
  local sorted
  sorted=$(tr ' ' '\n' <<<"$2" | grep . | sort -n)
  echo "$1 ttid_median_ms=$(awk '{a[NR]=$1} END {print a[int((NR+1)/2)]}' <<<"$sorted") samples=[$(tr '\n' ' ' <<<"$sorted")]"
}
report crow "$crow"
report compose "$compose"
