#!/usr/bin/env bash
set -euo pipefail

# Splash measurement (docs/benchmarks/SPLASH.md): benchmarks/splash-crow (Crow's splash) against
# benchmarks/splash-androidx (AndroidX core-splashscreen), the same app holding its splash for the
# same 400 ms. Interleaved cold starts; TTID is `am start -W` TotalTime (the first frame after the
# hold), TTFD the system's "Fully drawn" line (reportFullyDrawn after the first frame past the hold).
#
# Usage:
#   ANDROID_SERIAL=<serial> benchmarks/splash-lab/measure.sh <out.jsonl> [runs]
# Build first (Crow's release build needs a key; a local run can use the debug keystore):
#   CROW_RELEASE_STORE_FILE=~/.android/debug.keystore CROW_RELEASE_STORE_PASSWORD=android \
#   CROW_RELEASE_KEY_ALIAS=androiddebugkey CROW_RELEASE_KEY_PASSWORD=android \
#     gradle :benchmarks:splash-crow:assembleRelease :benchmarks:splash-androidx:assembleRelease

OUT="${1:?out.jsonl}"
RUNS="${2:-20}"
SERIAL="${ANDROID_SERIAL:-emulator-5554}"
adb_cmd() { adb -s "$SERIAL" "$@"; }
component() {
  case "$1" in
    crow) echo "crow.bench.splash.crow/crow.bench.splash.CrowMainActivity" ;;
    androidx) echo "crow.bench.splash.androidx/crow.bench.splash.MainActivity" ;;
  esac
}

for app in crow androidx; do
  adb_cmd shell cmd package compile -m speed -f "$(component $app | cut -d/ -f1)" >/dev/null 2>&1 || true
done
model=$(adb_cmd shell getprop ro.product.model | tr -d '\r')
sdk=$(adb_cmd shell getprop ro.build.version.sdk | tr -d '\r')
echo "{\"type\":\"device\",\"model\":\"$model\",\"sdk\":$sdk,\"build\":\"release\",\"holdMs\":400}" > "$OUT"

for ((r = 1; r <= RUNS; r++)); do
  for app in crow androidx; do
    comp="$(component $app)"
    pkg="${comp%%/*}"
    adb_cmd shell am force-stop "$pkg"
    sleep 1.0
    adb_cmd logcat -c
    ttid=$(adb_cmd shell am start -W -n "$comp" | tr -d '\r' | awk '/TotalTime/ {print $2}')
    ttfd=""
    for _ in $(seq 1 20); do
      ttfd=$(adb_cmd logcat -d | tr -d '\r' | grep "Fully drawn $pkg" | grep -oE '\+([0-9]+s)?[0-9]+ms' | tail -1 || true)
      [[ -n "$ttfd" ]] && break
      sleep 0.25
    done
    # "+1s23ms" -> 1023
    ms=$(echo "$ttfd" | sed -E 's/^\+//; s/ms$//' | awk -F's' '{ if (NF == 2) print $1 * 1000 + $2; else print $1 }')
    echo "{\"run\":$r,\"app\":\"$app\",\"ttidMs\":${ttid:-null},\"ttfdMs\":${ms:-null}}" | tee -a "$OUT"
    sleep 1.5
  done
done
adb_cmd shell input keyevent KEYCODE_HOME
