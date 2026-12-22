#!/usr/bin/env bash
# Runs the E1 harness on the connected device: one process per run, results as JSON lines.
# Usage: benchmarks/e1/run.sh [runs-per-config] [rows] [create|update|lazy-update]
# Prerequisite: both release APKs installed and AOT-compiled:
#   adb shell cmd package compile -m speed -f crow.bench.e1
#   adb shell cmd package compile -m speed -f crow.bench.e1.link
set -euo pipefail
RUNS="${1:-3}"
ROWS="${2:-1000}"
MODE="${3:-create}"
if [[ "$MODE" == *update ]]; then ACTIVITY="UpdateActivity"; TAG="CrowE1U"; else ACTIVITY="E1Activity"; TAG="CrowE1"; fi
CONFIGS=("crow.bench.e1 crow" "crow.bench.e1 crow-compiled" "crow.bench.e1 compose" "crow.bench.e1.link compose")
EXTRAS=()
if [[ "$MODE" == "lazy-update" ]]; then
  EXTRAS=(--ez lazy true)
  CONFIGS=("${CONFIGS[@]:1}") # The hand-written feed has no lazy version.
fi

for config in "${CONFIGS[@]}"; do
  read -r pkg framework <<<"$config"
  for ((r = 1; r <= RUNS; r++)); do
    adb shell am force-stop "$pkg"
    adb logcat -c
    adb shell am start -W -n "$pkg/crow.bench.e1.$ACTIVITY" --es framework "$framework" --ei rows "$ROWS" ${EXTRAS[@]+"${EXTRAS[@]}"} >/dev/null
    line=""
    for ((t = 0; t < 600; t++)); do
      line="$(adb logcat -d -s "$TAG:I" | grep -m1 'RESULT ' || true)"
      [[ -n "$line" ]] && break
      crash="$(adb logcat -d -b crash | head -5 || true)"
      if [[ -n "$crash" ]]; then echo "CRASH ($pkg $framework): $crash" >&2; exit 1; fi
      sleep 1
    done
    [[ -z "$line" ]] && { echo "timeout ($pkg $framework)" >&2; exit 1; }
    echo "${line#*RESULT }"
  done
done
