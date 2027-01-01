#!/usr/bin/env bash
# Compares the frames of two glass-lab builds in the order old, new, new, old, without tracing what
# the GPU does. Usage: ANDROID_SERIAL=<serial> repaint.sh <old.apk> <new.apk> <out-dir> [scenario...]
# Then: repaint.py <out-dir> > frames.jsonl
set -euo pipefail
S=${ANDROID_SERIAL:?set ANDROID_SERIAL}; OLD=$1; NEW=$2; OUT=$3; shift 3
PKG=crow.bench.glasslab.crow; HERE=$(cd "$(dirname "$0")" && pwd)
ALL=(switch slider segmented menu popover tabs sheetdrag)
[ $# -gt 0 ] && ALL=("$@")
n=0
for build in old new new old; do
  n=$((n + 1)); dir=$OUT/$n-$build; mkdir -p "$dir"
  [ $build = old ] && apk=$OLD || apk=$NEW
  adb -s "$S" install -r "$apk" >/dev/null
  adb -s "$S" shell cmd package compile -m speed -f $PKG >/dev/null
  # The first start after an install opens the default page whatever it is asked for.
  adb -s "$S" shell am start -S -W -n $PKG/crow.bench.glasslab.ComponentsActivity >/dev/null; sleep 2
  for s in "${ALL[@]}"; do
    WARM=${WARM:-3} "$HERE/motion.sh" "$dir" 1 "$s"
    adb -s "$S" shell dumpsys gfxinfo $PKG >"$dir/$s.gfx"
  done
done
