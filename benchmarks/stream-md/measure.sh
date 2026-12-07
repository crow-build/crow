#!/usr/bin/env bash
set -euo pipefail

# Streaming markdown benchmark (docs/benchmarks/STREAM.md). For each speed, N runs of the same long
# reply streaming into a Lens chat list; records FrameMetrics (StreamMdMetrics) and gfxinfo.
#
# Usage:
#   ANDROID_SERIAL=<serial> benchmarks/stream-md/measure.sh <out.jsonl> [runs] [--no-install]
# Speeds: 400 chars/s in 32 ms bursts (a typical model) and 1500 chars/s in 16 ms bursts (a fast one),
# plus the same reply as plain Text at 400 chars/s, which separates the list's cost from markdown's.

OUT="${1:?out.jsonl}"
RUNS="${2:-5}"
INSTALL="${3:-}"
SERIAL="${ANDROID_SERIAL:-emulator-5554}"
PKG="crow.bench.streammd"
APK="$(cd "$(dirname "$0")" && pwd)/build/outputs/apk/release/stream-md-release.apk"
adb_cmd() { adb -s "$SERIAL" "$@"; }

if [[ "$INSTALL" != "--no-install" ]]; then adb_cmd install -r "$APK" >/dev/null; fi
adb_cmd shell cmd package compile -m speed -f "$PKG" >/dev/null 2>&1 || true

model=$(adb_cmd shell getprop ro.product.model | tr -d '\r')
sdk=$(adb_cmd shell getprop ro.build.version.sdk | tr -d '\r')
refresh=$(adb_cmd shell dumpsys SurfaceFlinger | tr -d '\r' | awk '/refresh-rate/ {print $3; exit}' || true)
apk_bytes=$(stat -f%z "$APK" 2>/dev/null || stat -c%s "$APK")
echo "{\"type\":\"device\",\"model\":\"$model\",\"sdk\":$sdk,\"refreshHz\":${refresh:-0},\"apkBytes\":$apk_bytes,\"build\":\"release\"}" > "$OUT"

for ((r = 1; r <= RUNS; r++)); do
  for speed in "400 32 false" "1500 16 false" "400 32 true"; do
    set -- $speed
    cps=$1; tick=$2; plain=$3
    adb_cmd shell am force-stop "$PKG"
    adb_cmd logcat -c
    adb_cmd shell am start -W -n "$PKG/.StreamActivity" >/dev/null
    sleep 2.0
    adb_cmd shell dumpsys gfxinfo "$PKG" reset >/dev/null
    adb_cmd shell am broadcast -a crow.streammd.START --ei cps "$cps" --ei tick "$tick" --ez plain "$plain" >/dev/null
    for _ in $(seq 1 120); do
      if adb_cmd logcat -d -s StreamMdMetrics | grep -q ' done'; then break; fi
      sleep 0.5
    done
    fm=$(adb_cmd logcat -d -s StreamMdMetrics | tr -d '\r' | grep -oE '\{.*\}' | tail -n 1 || echo '{}')
    gfx=$(adb_cmd shell dumpsys gfxinfo "$PKG" | tr -d '\r')
    janky=$(echo "$gfx" | awk '/Janky frames:/ {print $3; exit}' || true)
    total=$(echo "$gfx" | awk '/Total frames rendered:/ {print $4; exit}' || true)
    echo "{\"type\":\"stream\",\"run\":$r,\"frameMetrics\":$fm,\"gfxFrames\":${total:-0},\"gfxJanky\":${janky:-0}}" >> "$OUT"
    echo "run $r cps=$cps plain=$plain: $fm"
  done
done
adb_cmd shell am force-stop "$PKG"
