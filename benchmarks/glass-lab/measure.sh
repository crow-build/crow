#!/usr/bin/env bash
set -euo pipefail

# Interleaved benchmark harness for Glass Lab (docs/benchmarks/GLASS.md).
# Runs all 5 flavors (crow, hooshone, kyant, haze, cloudy) in release builds:
#   - APK size (bytes)
#   - Cold start (am start -W TotalTime)
#   - Scripted scroll (8 fixed flings down + 4 up), recording FrameMetrics (GlassLabMetrics)
#     and dumpsys gfxinfo, plus optional Perfetto trace (--perfetto) for UI/RenderThread/GPU.
#
# Usage:
#   ANDROID_SERIAL=<serial> benchmarks/glass-lab/measure.sh <out-dir> [start-runs] [scroll-runs] [--perfetto]
#   FLAVORS="crow hooshone kyant" measures only those flavors.

OUT_DIR="${1:-/tmp/glass-lab-run}"
START_RUNS="${2:-3}"
SCROLL_RUNS="${3:-2}"
CAPTURE_PERFETTO="${4:-}"
SERIAL="${ANDROID_SERIAL:-emulator-5554}"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
APK_ROOT="$SCRIPT_DIR/build/outputs/apk"
read -r -a FLAVORS <<<"${FLAVORS:-crow hooshone kyant haze cloudy}"

mkdir -p "$OUT_DIR"

adb_cmd() { adb -s "$SERIAL" "$@"; }

echo "Target device: $SERIAL"
echo "Output dir:    $OUT_DIR"
echo "Runs:          start=$START_RUNS scroll=$SCROLL_RUNS"

# Install all 5 release APKs and record APK sizes.
for flavor in "${FLAVORS[@]}"; do
  apk="$APK_ROOT/$flavor/release/glass-lab-$flavor-release.apk"
  if [[ ! -f "$apk" ]]; then
    echo "Missing APK: $apk (run gradle :benchmarks:glass-lab:assemble${flavor^}Release)" >&2
    exit 1
  fi
  bytes=$(stat -f%z "$apk" 2>/dev/null || stat -c%s "$apk")
  echo "{\"type\":\"apk\",\"flavor\":\"$flavor\",\"apkBytes\":$bytes}" > "$OUT_DIR/$flavor.jsonl"
  echo "Installing $flavor ($bytes bytes)..."
  adb_cmd install -r "$apk" >/dev/null
  adb_cmd shell cmd package compile -m speed -f "crow.bench.glasslab.$flavor" >/dev/null 2>&1 || true
done

# Screen dimensions for proportional swipe coordinates.
WM_SIZE=$(adb_cmd shell wm size | tr -d '\r' | grep -oE '[0-9]+x[0-9]+' | tail -n 1)
W="${WM_SIZE%x*}"
H="${WM_SIZE#*x}"
X=$((W / 2))
Y_BOTTOM=$((H * 72 / 100))
Y_TOP=$((H * 28 / 100))

# Interleaved cold starts.
for ((r = 1; r <= START_RUNS; r++)); do
  for flavor in "${FLAVORS[@]}"; do
    pkg="crow.bench.glasslab.$flavor"
    adb_cmd shell am force-stop "$pkg"
    sleep 0.5
    ttid=$(adb_cmd shell am start -W -n "$pkg/crow.bench.glasslab.GlassLabActivity" \
      | tr -d '\r' | awk '/^TotalTime:/ {print $2}')
    echo "{\"type\":\"startup\",\"flavor\":\"$flavor\",\"run\":$r,\"totalTimeMs\":${ttid:-0}}" >> "$OUT_DIR/$flavor.jsonl"
    echo "  startup run $r [$flavor]: ${ttid:-0} ms"
  done
done

# Interleaved scripted scrolls + screenshots (on run 1).
for ((r = 1; r <= SCROLL_RUNS; r++)); do
  for flavor in "${FLAVORS[@]}"; do
    pkg="crow.bench.glasslab.$flavor"
    adb_cmd shell am force-stop "$pkg"
    adb_cmd logcat -c
    adb_cmd shell am start -W -n "$pkg/crow.bench.glasslab.GlassLabActivity" >/dev/null
    sleep 2.0

    if [[ "$r" -eq 1 ]]; then
      adb_cmd exec-out screencap -p > "$OUT_DIR/$flavor.png"
    fi

    adb_cmd shell am broadcast -a crow.glasslab.RESET_METRICS >/dev/null
    adb_cmd shell dumpsys gfxinfo "$pkg" reset >/dev/null

    PERFETTO_PID=""
    if [[ "$CAPTURE_PERFETTO" == "--perfetto" && "$r" -eq 1 ]]; then
      adb_cmd shell "perfetto -c - --txt -o /data/misc/perfetto-traces/glasslab-$flavor.perfetto-trace" <<'EOF' &
buffers: { size_kb: 32768 fill_policy: RING_BUFFER }
data_sources: {
  config {
    name: "linux.ftrace"
    ftrace_config {
      ftrace_events: "sched/sched_switch"
      atrace_categories: "gfx"
      atrace_categories: "view"
      atrace_categories: "wm"
      atrace_categories: "am"
    }
  }
}
duration_ms: 14000
EOF
      PERFETTO_PID=$!
    fi

    # 8 fixed flings down, 4 up (120 ms swipes, 0.9 s apart).
    for _ in 1 2 3 4 5 6 7 8; do
      adb_cmd shell input swipe "$X" "$Y_BOTTOM" "$X" "$Y_TOP" 120
      sleep 0.9
    done
    for _ in 1 2 3 4; do
      adb_cmd shell input swipe "$X" "$Y_TOP" "$X" "$Y_BOTTOM" 120
      sleep 0.9
    done

    if [[ -n "$PERFETTO_PID" ]]; then
      wait "$PERFETTO_PID" || true
      adb_cmd pull "/data/misc/perfetto-traces/glasslab-$flavor.perfetto-trace" "$OUT_DIR/$flavor.perfetto-trace" >/dev/null 2>&1 || true
    fi

    adb_cmd shell am broadcast -a crow.glasslab.DUMP_METRICS >/dev/null
    sleep 0.5
    fm_line=$(adb_cmd logcat -d -s GlassLabMetrics | tr -d '\r' | grep -oE '\{.*\}' | tail -n 1 || echo '{}')
    gfx=$(adb_cmd shell dumpsys gfxinfo "$pkg" | tr -d '\r')
    gfx_total=$(echo "$gfx" | awk '/Total frames rendered:/ {print $4; exit}')
    gfx_janky=$(echo "$gfx" | awk '/Janky frames:/ {print $3; exit}')
    gfx_p50=$(echo "$gfx" | awk '/50th percentile:/ {gsub("ms","",$3); print $3; exit}')
    gfx_p90=$(echo "$gfx" | awk '/90th percentile:/ {gsub("ms","",$3); print $3; exit}')
    gfx_p99=$(echo "$gfx" | awk '/99th percentile:/ {gsub("ms","",$3); print $3; exit}')

    temp=$(adb_cmd shell dumpsys battery | awk '/^ *temperature:/ {printf "%.1f", $2 / 10; exit}')

    echo "{\"type\":\"scroll\",\"flavor\":\"$flavor\",\"run\":$r,\"batteryTempC\":${temp:-null},\"frameMetrics\":$fm_line,\"gfxFrames\":${gfx_total:-0},\"gfxJanky\":${gfx_janky:-0},\"gfxP50Ms\":${gfx_p50:-0},\"gfxP90Ms\":${gfx_p90:-0},\"gfxP99Ms\":${gfx_p99:-0}}" >> "$OUT_DIR/$flavor.jsonl"
    echo "  scroll run $r [$flavor]: gfx p50=${gfx_p50:-0}ms p90=${gfx_p90:-0}ms p99=${gfx_p99:-0}ms janky=${gfx_janky:-0}/${gfx_total:-0}"
  done
done

python3 -I "$SCRIPT_DIR/summarize.py" "$OUT_DIR"
