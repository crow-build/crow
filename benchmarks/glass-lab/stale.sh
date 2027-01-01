#!/usr/bin/env bash
# Screenshots of Lens's animations held in the middle (StepClock), each twice: as Crow repainted
# it, and after a forced repaint of the whole window. Compare with stale.py.
# An emulator repaints everything unless it uses Vulkan: setprop debug.hwui.renderer skiavk first.
# Usage: ANDROID_SERIAL=<serial> stale.sh <out-dir> [scenario...]   (1080x2400 at 440 dpi)
set -euo pipefail
S=${ANDROID_SERIAL:?set ANDROID_SERIAL}; OUT=$1; shift
PKG=crow.bench.glasslab.crow; DARK=${DARK:-false}; STOPS=${STOPS:-5}
ALL=(menu menuclose popover alert sheet sheetclose sheetgrow number symbol replace morph zoom tabs slider segmented switch)
[ $# -gt 0 ] && ALL=("$@")
mkdir -p "$OUT"
drag() { # from y, over y...
  printf 'motionevent DOWN 540 %s;' "$1"; shift
  for y in "$@"; do printf ' input motionevent MOVE 540 %s;' "$y"; done
  printf ' sleep 0.5; input motionevent UP 540 %s' "$y"
}
steps() { # page; what opens the scene; what is held
  case $1 in
    menu) echo "tabs;;tap 987 162";;
    menuclose) echo "tabs;tap 987 162;tap 540 1700";;
    popover) echo "sheet;;tap 540 1366";;
    alert) echo "sheet;;tap 540 1201";;
    sheet) echo "sheet;;tap 540 1036";;
    sheetclose) echo "sheet;tap 540 1036;tap 540 500";;
    # Held before it's lifted, a finger has no speed: each run ends alike.
    sheetgrow) echo "sheet;tap 540 1036;$(drag 1400 1300 1000 700)";;
    number) echo "motion;;tap 316 562";;
    symbol) echo "motion;;tap 540 1047";;
    replace) echo "motion;;tap 540 1422";;
    morph) echo "morph;;tap 540 2223";;
    zoom) echo "zoom;;tap 283 1037";;
    tabs) echo "tabs;;tap 348 2217";;
    slider) echo "controls;;tap 800 508";;
    segmented) echo "controls;;tap 660 679";;
    switch) echo "controls;;tap 938 184";;
  esac
}
for s in "${ALL[@]}"; do
  IFS=';' read -r page before act <<<"$(steps "$s")"
  adb -s "$S" shell am start -S -W -n "$PKG/crow.bench.glasslab.ComponentsActivity" -e page "$page" --ez dark "$DARK" --ez steps true >/dev/null
  sleep 1.5
  { echo "front() { dumpsys window | grep mCurrentFocus | grep -q $PKG || { echo ABORT; exit 3; }; }"
    # A slow device may still be drawing the frames it was given: until two pictures are equal.
    echo 'still() { screencap $1; for n in 1 2 3 4 5 6 7 8; do sleep 0.3; screencap next.raw; cmp -s $1 next.raw && break; mv next.raw $1; done; rm -f next.raw; }'
    # Asks every view to redraw, as a change of this developer option does.
    echo 'full() { for v in true false; do setprop debug.layout $v; service call activity 1599295570 >/dev/null; sleep 0.25; done; }'
    echo "mkdir -p /data/local/tmp/stale; cd /data/local/tmp/stale; rm -f *; front"
    # The clock counts frames, so a slower build needs longer until all is at rest.
    [ -n "$before" ] && echo "input $before; sleep 4"
    echo "input keyevent 132; front; input $act; sleep 0.3"
    echo "i=0; while [ \$i -lt $STOPS ]; do i=\$((i+1)); input keyevent 131; sleep 0.4; still \$i-part.raw; full; screencap \$i-full.raw; done; echo ok"
  } | adb -s "$S" shell sh | grep -q ok || { echo "$s: the test app left the front, stopped" >&2; exit 1; }
  adb -s "$S" exec-out "cd /data/local/tmp/stale; tar cz *.raw" >"$OUT/$s.tgz"
done
adb -s "$S" shell rm -rf /data/local/tmp/stale
