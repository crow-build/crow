#!/bin/bash
# Traces 10 push/pop cycles of the E1 demo with Perfetto, for per-frame main-thread costs.
# Usage: ANDROID_SERIAL=... nav-trace.sh <output.pftrace>
# Environment: PKG (default crow.bench.e1), INSTANT (default true; false plays the slide).
# Read the trace with docs/benchmarks/nav-mount-sd695-2026-12-19/frames.sql (it names the package).
S=${ANDROID_SERIAL:?set ANDROID_SERIAL to the device serial}
OUT=${1:?usage: nav-trace.sh <output.pftrace>}
PKG=${PKG:-crow.bench.e1}
REMOTE=/data/misc/perfetto-traces/crow-nav.pftrace
adb -s $S shell am force-stop $PKG
adb -s $S shell am start -W -n $PKG/crow.bench.e1.E1Activity --es framework demo \
  --ez instantTransitions ${INSTANT:-true} --ez quietHome true >/dev/null
sleep 3
adb -s $S shell uiautomator dump /sdcard/crow-ui.xml >/dev/null 2>&1
TAP=$(adb -s $S shell cat /sdcard/crow-ui.xml | tr '>' '\n' | grep 'text="Open details' |
  grep -o 'bounds="\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]"' | head -1 |
  sed -E 's/bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]"/\1 \2 \3 \4/' |
  awk '{print int(($1+$3)/2), int(($2+$4)/2)}')
[ -z "$TAP" ] && { echo "Open details not found" >&2; exit 1; }
# Warm the detail screen once, so every traced push is a repeat.
adb -s $S shell input tap $TAP; sleep 1; adb -s $S shell input keyevent KEYCODE_BACK; sleep 1
adb -s $S shell "perfetto -o $REMOTE -t 26s -b 64mb --app $PKG gfx view input sched freq" >/dev/null 2>&1 &
sleep 2
for i in $(seq 10); do
  adb -s $S shell input tap $TAP; sleep 0.9
  adb -s $S shell input keyevent KEYCODE_BACK; sleep 0.9
done
wait
adb -s $S pull $REMOTE "$OUT" >/dev/null && adb -s $S shell rm $REMOTE
