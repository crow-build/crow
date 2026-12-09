#!/usr/bin/env bash
set -euo pipefail

# Right-to-left text cost (docs/benchmarks/TEXT-RTL.md). Interleaved runs of each script, a fresh
# process per run: 40 single-line labels get new text on every frame for 600 frames.
#
# Usage:
#   ANDROID_SERIAL=<serial> benchmarks/text-rtl/measure.sh <out.jsonl> [runs] [--no-install]

OUT="${1:?out.jsonl}"
RUNS="${2:-5}"
INSTALL="${3:-}"
SERIAL="${ANDROID_SERIAL:-emulator-5554}"
PKG="crow.bench.textrtl"
APK="$(cd "$(dirname "$0")" && pwd)/build/outputs/apk/release/text-rtl-release.apk"
adb_cmd() { adb -s "$SERIAL" "$@"; }

if [[ "$INSTALL" != "--no-install" ]]; then adb_cmd install -r "$APK" >/dev/null; fi
adb_cmd shell cmd package compile -m speed -f "$PKG" >/dev/null 2>&1 || true

model=$(adb_cmd shell getprop ro.product.model | tr -d '\r')
sdk=$(adb_cmd shell getprop ro.build.version.sdk | tr -d '\r')
echo "{\"type\":\"device\",\"model\":\"$model\",\"sdk\":$sdk,\"build\":\"release\"}" > "$OUT"

for ((r = 1; r <= RUNS; r++)); do
  for script in latin latin-slow arabic hebrew; do
    adb_cmd shell am force-stop "$PKG"
    adb_cmd logcat -c
    adb_cmd shell am start -W -n "$PKG/.TextActivity" >/dev/null
    sleep 2.0
    # Keep the display at its peak rate while frames are counted (MIUI drops to 60 Hz when idle).
    adb_cmd shell input tap 540 2300
    adb_cmd shell am broadcast -a crow.textrtl.START --es script "$script" >/dev/null
    for _ in $(seq 1 60); do
      if adb_cmd logcat -d -s TextRtlMetrics | grep -q ' done'; then break; fi
      sleep 0.5
    done
    line=$(adb_cmd logcat -d -s TextRtlMetrics | tr -d '\r' | grep -oE '\{.*\}' | tail -1)
    echo "{\"run\":$r,${line#\{}" | tee -a "$OUT"
  done
done
