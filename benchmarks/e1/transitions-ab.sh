#!/bin/bash
# A/B: 10 push/pop cycles with and without screen transitions; prints one JSON line per run.
# Environment: ANDROID_SERIAL (required), PKG (default crow.bench.e1), QUIET_HOME (default true:
# the home screen's animated AGSL card draws its static fallback, so a GPU-bound shader on every
# frame doesn't hide what the slide itself costs; set false to measure the demo as it ships).
S=${ANDROID_SERIAL:?set ANDROID_SERIAL to the device serial}
PKG=${PKG:-crow.bench.e1}
QUIET_HOME=${QUIET_HOME:-true}

# The center of the "Open details" button, found by text (its position moves as the demo grows).
find_open_details() {
  adb -s $S shell uiautomator dump /sdcard/crow-ui.xml >/dev/null 2>&1
  adb -s $S shell cat /sdcard/crow-ui.xml | tr '>' '\n' | grep 'text="Open details' |
    grep -o 'bounds="\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]"' | head -1 |
    sed -E 's/bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]"/\1 \2 \3 \4/' |
    awk '{print int(($1+$3)/2), int(($2+$4)/2)}'
}

run() {
  local instant=$1
  adb -s $S shell am force-stop $PKG
  adb -s $S shell am start -W -n $PKG/crow.bench.e1.E1Activity --es framework demo \
    --ez instantTransitions $instant --ez quietHome $QUIET_HOME >/dev/null
  sleep 3
  adb -s $S shell dumpsys activity activities | grep -q "topResumedActivity.*$PKG" || { echo "{\"error\":\"not in front\"}"; return; }
  local tap; tap=$(find_open_details)
  [ -z "$tap" ] && { echo "{\"error\":\"Open details not found\"}"; return; }
  adb -s $S shell input tap $tap; sleep 1; adb -s $S shell input keyevent KEYCODE_BACK; sleep 1   # warm the detail screen once
  adb -s $S shell dumpsys gfxinfo $PKG reset >/dev/null
  for i in $(seq 1 10); do adb -s $S shell input tap $tap; sleep 0.9; adb -s $S shell input keyevent KEYCODE_BACK; sleep 0.9; done
  local d; d=$(adb -s $S shell dumpsys gfxinfo $PKG)
  local frames janky p50 p90 p99 slow
  frames=$(echo "$d" | grep -m1 "Total frames rendered" | grep -o "[0-9]*$")
  janky=$(echo "$d" | grep -m1 "^Janky frames:" | sed 's/.*: \([0-9]*\).*/\1/')
  p50=$(echo "$d" | grep -m1 "^50th percentile" | grep -o "[0-9]*ms" | tr -d ms)
  p90=$(echo "$d" | grep -m1 "^90th percentile" | grep -o "[0-9]*ms" | tr -d ms)
  p99=$(echo "$d" | grep -m1 "^99th percentile" | grep -o "[0-9]*ms" | tr -d ms)
  slow=$(echo "$d" | grep -m1 "Number Slow UI thread" | grep -o "[0-9]*$")
  echo "{\"instant\":$instant,\"quietHome\":$QUIET_HOME,\"frames\":$frames,\"janky\":$janky,\"p50\":$p50,\"p90\":$p90,\"p99\":$p99,\"slowUi\":$slow}"
}
for r in 1 2 3; do run false; run true; done
