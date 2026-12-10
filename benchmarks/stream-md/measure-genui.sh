#!/usr/bin/env bash
set -euo pipefail

# Real-phone 120 Hz GenUI benchmark (docs/benchmarks/GENUI.md, RAVEN-R10.md §7.2).
# Measures (warm process, median of N interleaved runs):
#   1. genui (400 chars/s, 32 ms ticks): mixed Markdown + 30-node Lens crow-ui card
#   2. genui_interact (60 updates @ 16 ms): Slider drag, Switch toggle & Tabs switch inside the card
#   3. markdown (400 chars/s, 32 ms ticks): same-device Markdown control in the same warm runs
#   4. genui_parse (200 iterations of an 80-node JSONL spec): per-line parser latency on-device
#
# Usage:
#   ANDROID_SERIAL=<serial> benchmarks/stream-md/measure-genui.sh <out.jsonl> [runs] [--no-install]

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
echo "{\"type\":\"device\",\"model\":\"$model\",\"sdk\":$sdk,\"refreshHz\":${refresh:-0},\"apkBytes\":$apk_bytes,\"build\":\"release\",\"warm\":true}" > "$OUT"

run_mode() {
  local mode="$1"; shift
  adb_cmd logcat -c
  adb_cmd shell am broadcast -a crow.streammd.START --es mode "$mode" "$@" >/dev/null
  for _ in $(seq 1 180); do
    if adb_cmd logcat -d -s StreamMdMetrics | grep -q ' done'; then return; fi
    sleep 0.5
  done
}

last_metric() {
  adb_cmd logcat -d -s StreamMdMetrics | tr -d '\r' | grep -oE '\{.*\}' | tail -n 1 || echo '{}'
}

for ((r = 1; r <= RUNS; r++)); do
  # Alternate order each run to cancel thermal drift between genui and the markdown control.
  if (( r % 2 )); then order="genui markdown"; else order="markdown genui"; fi
  for m in $order; do
    adb_cmd shell am force-stop "$PKG"
    adb_cmd shell am start -W -n "$PKG/.StreamActivity" >/dev/null
    sleep 2.0
    # Warm-up stream in the same process (matches RAVEN-R10.md §7.2 "warm process").
    run_mode "$m" --ei cps 1500 --ei tick 16
    sleep 0.8
    adb_cmd shell dumpsys gfxinfo "$PKG" reset >/dev/null
    run_mode "$m" --ei cps 400 --ei tick 32
    fm=$(last_metric)
    gfx=$(adb_cmd shell dumpsys gfxinfo "$PKG" | tr -d '\r')
    janky=$(echo "$gfx" | awk '/Janky frames:/ {print $3; exit}' || true)
    total=$(echo "$gfx" | awk '/Total frames rendered:/ {print $4; exit}' || true)
    echo "{\"type\":\"stream\",\"run\":$r,\"frameMetrics\":$fm,\"gfxFrames\":${total:-0},\"gfxJanky\":${janky:-0}}" >> "$OUT"
    echo "run $r $m: $fm"

    if [[ "$m" == "genui" ]]; then
      sleep 0.5
      adb_cmd shell dumpsys gfxinfo "$PKG" reset >/dev/null
      run_mode genui_interact --ei steps 60 --ei tick 16
      ifm=$(last_metric)
      igfx=$(adb_cmd shell dumpsys gfxinfo "$PKG" | tr -d '\r')
      ijanky=$(echo "$igfx" | awk '/Janky frames:/ {print $3; exit}' || true)
      itotal=$(echo "$igfx" | awk '/Total frames rendered:/ {print $4; exit}' || true)
      echo "{\"type\":\"interact\",\"run\":$r,\"frameMetrics\":$ifm,\"gfxFrames\":${itotal:-0},\"gfxJanky\":${ijanky:-0}}" >> "$OUT"
      echo "run $r genui_interact: $ifm"
    fi
  done
done

# Per-line parse microbenchmark on the 80-node spec (5 runs of 200 iterations each).
adb_cmd shell am force-stop "$PKG"
adb_cmd shell am start -W -n "$PKG/.StreamActivity" >/dev/null
sleep 1.5
for ((r = 1; r <= RUNS; r++)); do
  run_mode genui_parse --ei iters 200
  pm=$(last_metric)
  echo "{\"type\":\"parse\",\"run\":$r,\"metrics\":$pm}" >> "$OUT"
  echo "run $r genui_parse: $pm"
done

adb_cmd shell am force-stop "$PKG"
