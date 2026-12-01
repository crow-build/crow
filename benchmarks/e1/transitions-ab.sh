#!/bin/bash
# A/B: 10 push/pop cycles with and without screen transitions; prints one JSON line per run.
S=${ANDROID_SERIAL:?set ANDROID_SERIAL to the device serial}
run() {
  local instant=$1
  adb -s $S shell am force-stop crow.bench.e1
  adb -s $S shell am start -W -n crow.bench.e1/.E1Activity --es framework demo --ez instantTransitions $instant >/dev/null
  sleep 3
  adb -s $S shell dumpsys activity activities | grep -q "topResumedActivity.*crow.bench.e1" || { echo "{\"error\":\"not in front\"}"; return; }
  adb -s $S shell input tap 200 446; sleep 1; adb -s $S shell input keyevent KEYCODE_BACK; sleep 1   # warm the detail screen once
  adb -s $S shell dumpsys gfxinfo crow.bench.e1 reset >/dev/null
  for i in $(seq 1 10); do adb -s $S shell input tap 200 446; sleep 0.9; adb -s $S shell input keyevent KEYCODE_BACK; sleep 0.9; done
  local d; d=$(adb -s $S shell dumpsys gfxinfo crow.bench.e1)
  local frames janky p50 p90 p99 slow
  frames=$(echo "$d" | grep -m1 "Total frames rendered" | grep -o "[0-9]*$")
  janky=$(echo "$d" | grep -m1 "^Janky frames:" | sed 's/.*: \([0-9]*\).*/\1/')
  p50=$(echo "$d" | grep -m1 "^50th percentile" | grep -o "[0-9]*ms" | tr -d ms)
  p90=$(echo "$d" | grep -m1 "^90th percentile" | grep -o "[0-9]*ms" | tr -d ms)
  p99=$(echo "$d" | grep -m1 "^99th percentile" | grep -o "[0-9]*ms" | tr -d ms)
  slow=$(echo "$d" | grep -m1 "Number Slow UI thread" | grep -o "[0-9]*$")
  echo "{\"instant\":$instant,\"frames\":$frames,\"janky\":$janky,\"p50\":$p50,\"p90\":$p90,\"p99\":$p99,\"slowUi\":$slow}"
}
for r in 1 2 3; do run false; run true; done
