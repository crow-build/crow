#!/usr/bin/env bash
# Pokédex comparison harness: the same measurements for the Views, Compose and Crow apps.
# Usage: benchmarks/pokedex/measure.sh <package> <activity> [startups=10] [scroll-runs=5]
# Environment variables:
#   ANDROID_SERIAL  Target adb device serial (passed via `-s "$ANDROID_SERIAL"` everywhere).
#                   Required when more than one device is connected; auto-detected when
#                   exactly one device is connected.
#   START_ARGS      Extra `am start` arguments for every launch, such as the offline data
#                   source: `--es apiUrl http://127.0.0.1:8907/api/v2/` (see mock_server.py).
# Prints JSON lines: cold-start TTID per launch, then frame stats and memory per scroll run,
# along with per-run telemetry: refreshHz (`dumpsys display`), batteryTempC (`dumpsys battery`),
# thermalStatus (`dumpsys thermalservice`), and cpuGovernor (cpufreq scaling_governor if readable).
# Missing, unreadable or non-numeric metrics are written as JSON `null`.
# Frame stats come from `dumpsys gfxinfo` (every app renders through the same HWUI pipeline).
set -euo pipefail

if [[ $# -lt 2 || $# -gt 4 ]]; then
  echo "Usage: $0 <package> <activity> [startups=10] [scroll-runs=5]" >&2
  exit 2
fi

PKG="$1"
ACT="$2"
STARTS="${3:-10}"
RUNS="${4:-5}"

if ! [[ "$STARTS" =~ ^[0-9]+$ && "$RUNS" =~ ^[0-9]+$ ]]; then
  echo "error: startups ($STARTS) and scroll-runs ($RUNS) must be non-negative integers" >&2
  exit 2
fi

# Resolve ANDROID_SERIAL safely: never guess when multiple devices are connected.
if [[ -z "${ANDROID_SERIAL:-}" ]]; then
  DEVICES_OUT="$(adb devices | tr -d '\r')"
  CONNECTED=()
  while IFS= read -r serial; do
    [[ -n "$serial" ]] && CONNECTED+=("$serial")
  done < <(printf '%s\n' "$DEVICES_OUT" | awk 'NR > 1 && $2 == "device" {print $1}')

  if [[ ${#CONNECTED[@]} -eq 0 ]]; then
    echo "error: no adb device connected" >&2
    exit 1
  elif [[ ${#CONNECTED[@]} -gt 1 ]]; then
    echo "error: multiple adb devices connected; set ANDROID_SERIAL to choose one:" >&2
    printf '  %s\n' "${CONNECTED[@]}" >&2
    exit 1
  fi
  ANDROID_SERIAL="${CONNECTED[0]}"
fi

adb_s() {
  adb -s "$ANDROID_SERIAL" "$@"
}

# Format a numeric metric for JSON; empty or non-numeric values become null so every line is valid JSON.
json_num() {
  local val="${1:-}"
  local num_re='^-?(0|[1-9][0-9]*)(\.[0-9]+)?$'
  if [[ "$val" =~ $num_re ]]; then
    printf '%s' "$val"
  else
    printf 'null'
  fi
}

# Format a string metric for JSON; empty values become null, and backslashes/quotes are escaped.
json_str() {
  local val="${1:-}"
  val="$(printf '%s' "$val" | tr -d '\r\n' | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')"
  if [[ -z "$val" ]]; then
    printf 'null'
  else
    val="${val//\\/\\\\}"
    val="${val//\"/\\\"}"
    printf '"%s"' "$val"
  fi
}

# Sample per-run device telemetry (display refresh rate, battery temperature, thermal status,
# and CPU governor if readable). Any unavailable metric leaves its variable empty (-> JSON null).
sample_telemetry() {
  TEL_REFRESH_HZ="$(adb_s shell dumpsys display 2>/dev/null | tr -d '\r' | awk '
    !render_fps && (/DisplayDeviceInfo\{/ || /mBaseDisplayInfo=DisplayInfo\{/) {
      if (match($0, /renderFrameRate[=[:space:]]+[0-9]+(\.[0-9]+)?/)) {
        tok = substr($0, RSTART, RLENGTH)
        sub(/^renderFrameRate[=[:space:]]+/, "", tok)
        if (tok + 0 > 0) render_fps = tok + 0
      }
      if (active_mode == "" && match($0, /modeId[=[:space:]]+[0-9]+/)) {
        tok = substr($0, RSTART, RLENGTH)
        sub(/^modeId[=[:space:]]+/, "", tok)
        active_mode = tok
      }
    }
    !sf_fps && /mActiveSfDisplayMode=/ {
      if (match($0, /vsyncRate=[0-9]+(\.[0-9]+)?/)) {
        tok = substr($0, RSTART, RLENGTH)
        sub(/^vsyncRate=/, "", tok)
        if (tok + 0 > 0) sf_fps = tok + 0
      } else if (match($0, /peakRefreshRate=[0-9]+(\.[0-9]+)?/)) {
        tok = substr($0, RSTART, RLENGTH)
        sub(/^peakRefreshRate=/, "", tok)
        if (tok + 0 > 0) sf_fps = tok + 0
      } else if (match($0, /fps=[0-9]+(\.[0-9]+)?/)) {
        tok = substr($0, RSTART, RLENGTH)
        sub(/^fps=/, "", tok)
        if (tok + 0 > 0) sf_fps = tok + 0
      }
    }
    active_mode == "" && /mActiveModeId=[0-9]+/ {
      if (match($0, /mActiveModeId=[0-9]+/)) {
        tok = substr($0, RSTART, RLENGTH)
        sub(/^mActiveModeId=/, "", tok)
        active_mode = tok
      }
    }
    /\{id=[0-9]+,/ {
      rest = $0
      while (match(rest, /\{id=[0-9]+,[^}]*fps=[0-9]+(\.[0-9]+)?/)) {
        seg = substr(rest, RSTART, RLENGTH)
        rest = substr(rest, RSTART + RLENGTH)
        id = seg; sub(/^\{id=/, "", id); sub(/,.*$/, "", id)
        fps = seg; sub(/^.*fps=/, "", fps); sub(/[^0-9.].*$/, "", fps)
        if (!(id in mode_fps) && fps + 0 > 0) mode_fps[id] = fps + 0
      }
    }
    END {
      if (render_fps > 0) rate = render_fps
      else if (sf_fps > 0) rate = sf_fps
      else if (active_mode != "" && (active_mode in mode_fps)) rate = mode_fps[active_mode]
      if (rate > 0) printf "%.1f\n", rate
    }
  ' || true)"

  TEL_BATTERY_TEMP_C="$(adb_s shell dumpsys battery 2>/dev/null | tr -d '\r' | awk '
    /^[[:space:]]*temperature:[[:space:]]*-?[0-9]+/ && !found {
      printf "%.1f\n", $2 / 10.0
      found = 1
    }
  ' || true)"

  TEL_THERMAL_STATUS="$(adb_s shell dumpsys thermalservice 2>/dev/null | tr -d '\r' | awk -F": " '
    /^[[:space:]]*Thermal Status:[[:space:]]*[0-9]+/ && !found {
      gsub(/[^0-9]/, "", $2)
      print $2
      found = 1
    }
  ' || true)"

  TEL_CPU_GOVERNOR="$(adb_s shell 'found=0; for f in /sys/devices/system/cpu/cpufreq/policy*/scaling_governor; do if [ -r "$f" ]; then cat "$f" 2>/dev/null && found=1; fi; done; if [ "$found" -eq 0 ] && [ -r /sys/devices/system/cpu/cpu0/cpufreq/scaling_governor ]; then cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_governor 2>/dev/null; fi; true' 2>/dev/null | tr -d '\r' | awk '
    /^[A-Za-z0-9_-]+$/ && !seen[$0]++ {
      out = (out == "" ? $0 : out "," $0)
    }
    END {
      print out
    }
  ' || true)"
}

# Verify device is reachable before doing any work.
adb_s get-state >/dev/null

SIZE="$(adb_s shell wm size | tr -d '\r' | awk 'NF >= 3 {size=$3} END {print size}')"
if ! [[ "$SIZE" =~ ^[0-9]+x[0-9]+$ ]]; then
  echo "error: could not parse display size from 'wm size': '$SIZE'" >&2
  exit 1
fi
W="${SIZE%x*}"
H="${SIZE#*x}"
X=$((W / 2))
Y1=$((H * 80 / 100))
Y2=$((H * 25 / 100))

for ((i = 1; i <= STARTS; i++)); do
  adb_s shell am force-stop "$PKG"
  sleep 1
  t="$(adb_s shell am start -W -n "$PKG/$ACT" ${START_ARGS:-} | tr -d '\r' | awk '/TotalTime/ && !found {print $2; found=1}')"
  sample_telemetry
  printf '{"package":"%s","metric":"ttid","run":%d,"ms":%s,"refreshHz":%s,"batteryTempC":%s,"thermalStatus":%s,"cpuGovernor":%s}\n' \
    "$PKG" "$i" "$(json_num "$t")" \
    "$(json_num "$TEL_REFRESH_HZ")" \
    "$(json_num "$TEL_BATTERY_TEMP_C")" \
    "$(json_num "$TEL_THERMAL_STATUS")" \
    "$(json_str "$TEL_CPU_GOVERNOR")"
  sleep 2
done

for ((r = 1; r <= RUNS; r++)); do
  adb_s shell am force-stop "$PKG"
  sleep 1
  adb_s shell am start -W -n "$PKG/$ACT" ${START_ARGS:-} >/dev/null
  sleep 6 # first page and images loaded (warm caches after the first run)
  adb_s shell dumpsys gfxinfo "$PKG" reset >/dev/null
  for ((s = 1; s <= 12; s++)); do # fling down 8 times, back up 4
    if ((s <= 8)); then
      adb_s shell input swipe "$X" "$Y1" "$X" "$Y2" 120
    else
      adb_s shell input swipe "$X" "$Y2" "$X" "$Y1" 120
    fi
    sleep 1.2
  done
  stats="$(adb_s shell dumpsys gfxinfo "$PKG" | tr -d '\r')"
  total="$(printf '%s\n' "$stats" | awk -F': ' '/Total frames rendered/ && !found {print $2; found=1}')"
  janky="$(printf '%s\n' "$stats" | awk -F': ' '/^Janky frames:/ && !found {print $2; found=1}' | awk '{print $1}')"
  p50="$(printf '%s\n' "$stats" | awk '/^50th percentile/ && !found {print $3; found=1}' | tr -d ms)"
  p90="$(printf '%s\n' "$stats" | awk '/^90th percentile/ && !found {print $3; found=1}' | tr -d ms)"
  p95="$(printf '%s\n' "$stats" | awk '/^95th percentile/ && !found {print $3; found=1}' | tr -d ms)"
  p99="$(printf '%s\n' "$stats" | awk '/^99th percentile/ && !found {print $3; found=1}' | tr -d ms)"
  sample_telemetry
  pss="$(adb_s shell dumpsys meminfo "$PKG" | tr -d '\r' | awk '/TOTAL PSS:/ && !found {print $3; found=1}')"
  printf '{"package":"%s","metric":"scroll","run":%d,"frames":%s,"janky":%s,"p50":%s,"p90":%s,"p95":%s,"p99":%s,"pssKb":%s,"refreshHz":%s,"batteryTempC":%s,"thermalStatus":%s,"cpuGovernor":%s}\n' \
    "$PKG" "$r" \
    "$(json_num "$total")" \
    "$(json_num "$janky")" \
    "$(json_num "$p50")" \
    "$(json_num "$p90")" \
    "$(json_num "$p95")" \
    "$(json_num "$p99")" \
    "$(json_num "$pss")" \
    "$(json_num "$TEL_REFRESH_HZ")" \
    "$(json_num "$TEL_BATTERY_TEMP_C")" \
    "$(json_num "$TEL_THERMAL_STATUS")" \
    "$(json_str "$TEL_CPU_GOVERNOR")"
done
