#!/usr/bin/env bash
# session.sh <long|card> <session number> <candidate name> <apk and trace directory>
# Supply base.apk and <candidate>.apk, both signed R8 releases. Start on the seeded chat.
set -euo pipefail
scene=$1
session=$2
candidate=$3
dir=$4
pkg=build.crow.raven.crowperf
a(){ adb -s 80005de64a22 "$@"; }
run=0
for variant in base "$candidate" "$candidate" base; do
  run=$((run + 1))
  out="$dir/$scene-$session-$run"
  apk="$dir/$variant.apk"
  adb devices -l
  [[ $("$ANDROID_HOME/build-tools/36.0.0/aapt2" dump packagename "$apk") == "$pkg" ]]
  a shell "dumpsys power | grep 'mWakefulness=Awake' >/dev/null &&
    dumpsys window policy | grep 'showing=false' >/dev/null &&
    dumpsys activity activities | grep topResumedActivity | grep -F '$pkg/'"
  a install -r -g "$apk"
  a shell cmd package compile -m speed -f "$pkg"
  a shell am force-stop "$pkg"
  a shell am start -W -n "$pkg/crow.raven.CrowMainActivity"
  sleep 3
  a shell "dumpsys activity activities | grep topResumedActivity | grep -F '$pkg/'"
  a exec-out screencap -p > "$out.png"
  bash "$(dirname "$0")/trace.sh" "$out.pftrace" "$variant" "$scene" "$session" "$run" > "$out.jsonl"
  a shell dumpsys gfxinfo "$pkg" | grep 'gpu percentile' > "$out.gpu"
done
