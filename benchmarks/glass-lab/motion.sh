#!/usr/bin/env bash
# Runs Lens's animations on the glass-lab Components pages and records when each frame reached the
# display. Usage: ANDROID_SERIAL=<serial> motion.sh <out-dir> <rounds> [scenario...]
# Positions are for a 1080x2400 display at 440 dpi.
set -euo pipefail
S=${ANDROID_SERIAL:?set ANDROID_SERIAL}; OUT=$1; ROUNDS=$2; shift 2
PKG=${PKG:-crow.bench.glasslab.crow}; DARK=${DARK:-false}
WARM=${WARM:-4} # untraced repeats first: an install empties the shader cache; 0 measures that
ALL=(menu popover alert sheet sheetdrag number symbol replace morph zoom tabs tabbar fling slider segmented switch pull rowswipe)
[ $# -gt 0 ] && ALL=("$@")
# GFX=true also records how much of the window each frame repaints (repaint.py). It slows frames down,
# so never compare the speed of two builds with it.
EXTRA= KB=16384
if [ "${GFX:-false}" = true ]; then
  KB=65536 SETTLE=${SETTLE:-2}
  EXTRA='data_sources { config { name: \"linux.ftrace\" ftrace_config { atrace_categories: \"view\" atrace_categories: \"gfx\" atrace_apps: \"'$PKG'\" } } } '
fi
mkdir -p "$OUT"
steps() { # page, then device commands: one "a" line per action
  case $1 in
    menu) echo "tabs 4 tap 987 162;tap 540 1700";;
    popover) echo "sheet 4 tap 540 1366;tap 540 2000";;
    alert) echo "sheet 4 tap 540 1201;tap 336 1331";;
    sheet) echo "sheet 4 tap 540 1036;tap 540 500";;
    sheetdrag) echo "sheet 3 tap 540 1036;swipe 540 1400 540 500 300;swipe 540 300 540 2200 250";;
    number) echo "motion 4 tap 316 562;tap 541 562";;
    symbol) echo "motion 6 tap 540 1047";;
    replace) echo "motion 6 tap 540 1422";;
    morph) echo "morph 4 tap 540 2223;tap 540 600";;
    
    zoom) echo "zoom 4 tap 283 1037;swipe 540 700 540 1700 200";;
    tabs) echo "tabs 3 tap 348 2217;tap 540 2217;tap 160 2217";;
    tabbar) echo "tabs 4 swipe 540 1700 540 1300 250;swipe 540 1300 540 1700 250";;
    fling) echo "tabs 3 swipe 540 1700 540 700 120;swipe 540 700 540 1700 120";;
    slider) echo "controls 3 swipe 440 508 900 508 400;swipe 900 508 440 508 400";;
    segmented) echo "controls 2 tap 420 679;tap 660 679;tap 900 679;tap 180 679";;
    switch) echo "controls 6 tap 938 184";;
    pull) echo "pull 2 swipe 540 600 540 1500 350;swipe 540 1700 540 900 200";;
    rowswipe) echo "pull 1 swipe 200 1420 900 1420 200;swipe 200 827 900 827 200;swipe 200 629 900 629 200;swipe 200 431 900 431 200";;
  esac
}
for ((r = 1; r <= ROUNDS; r++)); do
  for s in "${ALL[@]}"; do
    read -r page times acts <<<"$(steps "$s")"
    adb -s "$S" shell am start -S -W -n "$PKG/crow.bench.glasslab.ComponentsActivity" -e page "$page" --ez dark "$DARK" >/dev/null
    sleep 1
    adb -s "$S" shell dumpsys window | grep mCurrentFocus | grep -q "$PKG/" || { echo "$s: test app not in front" >&2; exit 1; }
    IFS=';' read -ra A <<<"$acts"
    { echo "front() { dumpsys window | grep mCurrentFocus | grep -q $PKG || { echo ABORT; [ -n \"\$P\" ] && kill \$P; exit 3; }; }"
      echo "w=0; while [ \$w -lt $WARM ]; do w=\$((w+1))"; for a in "${A[@]}"; do echo "front; input $a; sleep 0.6"; done; echo done
      echo 'cfg="buffers { size_kb: '"$KB"' fill_policy: RING_BUFFER } data_sources { config { name: \"android.surfaceflinger.frametimeline\" } } '"$EXTRA"'data_sources { config { name: \"linux.process_stats\" process_stats_config { scan_all_processes_on_start: true } } } duration_ms: 60000"'
      echo 'P=$(echo "$cfg" | perfetto -c - --txt --background -o /data/misc/perfetto-traces/motion.pftrace 2>/dev/null); sleep 0.4'
      echo "i=0; while [ \$i -lt $times ]; do i=\$((i+1))"
      n=0
      for a in "${A[@]}"; do n=$((n+1)); echo "front; read u x </proc/uptime; echo \"$s \$i $n \$u\"; input $a; sleep 0.75"; done
      echo 'done; read u x </proc/uptime; echo "end 0 0 $u"; kill $P; while kill -0 $P 2>/dev/null; do sleep 0.05; done; sleep ${SETTLE:-0.3}'
    } | adb -s "$S" shell sh > "$OUT/$s-$r.txt"
    grep -q ABORT "$OUT/$s-$r.txt" && { echo "$s: the test app left the front, stopped" >&2; exit 1; }
    adb -s "$S" shell cat /data/misc/perfetto-traces/motion.pftrace > "$OUT/$s-$r.pftrace"
  done
  adb -s "$S" shell dumpsys battery | awk -v r=$r '/^ *temperature:/ {print "round " r ": " $2/10 " C"}'
done
adb -s "$S" shell rm -f /data/misc/perfetto-traces/motion.pftrace
