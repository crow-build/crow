#!/usr/bin/env bash
set -euo pipefail

# Interleaved A/B of two stream-md builds on one device (docs/benchmarks/STREAM.md). Each run installs
# A and B in turn (the order alternates per run) and streams markdown at 400 and 1500 chars/s.
# With --warm, each recorded stream follows a throwaway one in the same process, so one-time costs
# (shader compiles, class loading) stay out of the numbers.
#
# Usage:
#   ANDROID_SERIAL=<serial> benchmarks/stream-md/measure-ab.sh <a.apk> <b.apk> <out.jsonl> [runs] [--warm]

A_APK="${1:?a.apk}"; B_APK="${2:?b.apk}"; OUT="${3:?out.jsonl}"; RUNS="${4:-5}"; WARM="${5:-}"
SERIAL="${ANDROID_SERIAL:-emulator-5554}"
PKG="crow.bench.streammd"
adb_cmd() { adb -s "$SERIAL" "$@"; }

stream() { # cps tick: starts a stream and waits for its metrics
  adb_cmd logcat -c
  adb_cmd shell am broadcast -a crow.streammd.START --ei cps "$1" --ei tick "$2" --ez plain false >/dev/null
  for _ in $(seq 1 120); do
    if adb_cmd logcat -d -s StreamMdMetrics | grep -q ' done'; then return; fi
    sleep 0.5
  done
}

model=$(adb_cmd shell getprop ro.product.model | tr -d '\r')
sdk=$(adb_cmd shell getprop ro.build.version.sdk | tr -d '\r')
echo "{\"type\":\"device\",\"model\":\"$model\",\"sdk\":$sdk,\"build\":\"release\",\"warm\":$([[ "$WARM" == "--warm" ]] && echo true || echo false)}" > "$OUT"

for ((r = 1; r <= RUNS; r++)); do
  if (( r % 2 )); then order="a b"; else order="b a"; fi
  for v in $order; do
    apk="$A_APK"; [[ $v == b ]] && apk="$B_APK"
    adb_cmd install -r "$apk" >/dev/null
    adb_cmd shell cmd package compile -m speed -f "$PKG" >/dev/null 2>&1 || true
    for speed in "400 32" "1500 16"; do
      set -- $speed
      adb_cmd shell am force-stop "$PKG"
      adb_cmd shell am start -W -n "$PKG/.StreamActivity" >/dev/null
      sleep 2.0
      if [[ "$WARM" == "--warm" ]]; then stream "$1" "$2"; sleep 0.5; fi
      adb_cmd shell dumpsys gfxinfo "$PKG" reset >/dev/null
      stream "$1" "$2"
      fm=$(adb_cmd logcat -d -s StreamMdMetrics | tr -d '\r' | grep -oE '\{.*\}' | tail -n 1 || echo '{}')
      echo "{\"type\":\"stream\",\"run\":$r,\"variant\":\"$v\",\"frameMetrics\":$fm}" >> "$OUT"
      echo "run $r $v cps=$1: $fm"
    done
  done
done
adb_cmd shell am force-stop "$PKG"
