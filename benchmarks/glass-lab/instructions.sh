#!/usr/bin/env bash
# What the render thread does for one frame, in instructions and cycles: unlike times, they don't
# follow the clocks. Usage: ANDROID_SERIAL=<serial> instructions.sh <page> <rounds> [am extras]...
# Each argument after the rounds is one variant; the page has to redraw by itself (page "corners").
# Or, for the sheet, DRAG=true drags it while counting. Prints one JSON line per run.
set -euo pipefail
S=${ANDROID_SERIAL:?set ANDROID_SERIAL}; PAGE=$1; ROUNDS=$2; shift 2
PKG=crow.bench.glasslab.crow; BUILD=${BUILD:-}; [ $# -gt 0 ] || set -- ""
FRONT="dumpsys window | grep mCurrentFocus | grep -q $PKG/ || { echo ABORT; exit; }"
for ((r = 1; r <= ROUNDS; r++)); do
  for extras in "$@"; do
    # shellcheck disable=SC2086
    adb -s "$S" shell am start -S -W -n $PKG/crow.bench.glasslab.ComponentsActivity -e page "$PAGE" $extras >/dev/null
    sleep 1.5
    DRAGS=:
    [ "${DRAG:-false}" = true ] && DRAGS="$FRONT; input tap 540 1036; sleep 1; (i=0; while [ \$i -lt 5 ]; do i=\$((i+1)); input swipe 540 1400 540 600 300; input swipe 540 600 540 1400 300; done) &"
    adb -s "$S" shell "$FRONT; $DRAGS
      tid=\$(ps -T -p \$(pidof $PKG) -o TID,CMD | grep RenderThread | head -1 | awk '{print \$1}')
      dumpsys gfxinfo $PKG reset >/dev/null
      simpleperf stat --app $PKG -t \$tid -e instructions:u,cpu-cycles:u --duration 3 2>&1 | cat # prints nothing but to a pipe
      dumpsys gfxinfo $PKG | grep 'Total frames rendered'" |
      awk -v b="$BUILD" -v p="$PAGE" -v x="$extras" -v r="$r" '
        /ABORT/ { print "the test app is not in front" >"/dev/stderr"; bad = 1 }
        /instructions:u/ { gsub(",", "", $1); i = $1 }
        /cpu-cycles:u/ { gsub(",", "", $1); c = $1 }
        /Total frames/ { f = $4 }
        END { if (bad || !f || !i) { print "nothing counted" >"/dev/stderr"; exit 1 }
          printf "{\"build\": \"%s\", \"page\": \"%s\", \"extras\": \"%s\", \"run\": %d, \"frames\": %d, \"instructions\": %d, \"cycles\": %d}\n", b, p, x, r, f, i / f, c / f }'
  done
done
