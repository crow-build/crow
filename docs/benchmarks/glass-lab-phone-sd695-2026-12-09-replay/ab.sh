#!/usr/bin/env bash
# Interleaved glass-lab A/B on the phone: crow-before, crow-after (same package, reinstalled), hooshone, kyant.
# usage: APK_DIR=<dir with crow-before.apk crow-after.apk hooshone.apk kyant.apk> \
#   [VARIANTS="crow-after hooshone"] ab.sh <out.jsonl> <rounds>
# The phone serial is the one these runs used; change A= for another device.
set -u
A="adb -s 80005de64a22"
OUT=$1; ROUNDS=$2; D=${APK_DIR:-$(dirname "$0")/apk}
$A install -r $D/hooshone.apk >/dev/null; $A shell cmd package compile -m speed -f crow.bench.glasslab.hooshone >/dev/null
$A install -r $D/kyant.apk >/dev/null; $A shell cmd package compile -m speed -f crow.bench.glasslab.kyant >/dev/null
for ((r=1; r<=ROUNDS; r++)); do
  for v in ${VARIANTS:-crow-before hooshone crow-after kyant}; do
    case $v in crow-*) pkg=crow.bench.glasslab.crow; $A install -r $D/$v.apk >/dev/null; $A shell cmd package compile -m speed -f $pkg >/dev/null;; *) pkg=crow.bench.glasslab.$v;; esac
    cool=$($A shell dumpsys thermalservice | tr -d '\r' | grep -oE 'mValue=[0-9]+, mType=2, mName=thermal-cpufreq-0' | grep -oE '[0-9]+' | head -1)
    temp=$($A shell dumpsys battery | tr -d '\r' | awk '/temperature/ {print $2}')
    $A shell am force-stop $pkg; $A logcat -c
    $A shell am start -W -n "$pkg/crow.bench.glasslab.GlassLabActivity" >/dev/null; sleep 2
    $A shell am broadcast -a crow.glasslab.RESET_METRICS >/dev/null
    for i in 1 2 3 4 5 6 7 8; do $A shell input swipe 540 1728 540 672 120; sleep 0.9; done
    for i in 1 2 3 4; do $A shell input swipe 540 672 540 1728 120; sleep 0.9; done
    $A shell am broadcast -a crow.glasslab.DUMP_METRICS >/dev/null; sleep 0.5
    fm=$($A logcat -d -s GlassLabMetrics | tr -d '\r' | grep -oE '\{.*\}' | tail -n 1)
    echo "{\"variant\":\"$v\",\"round\":$r,\"cpufreqCooling\":${cool:-0},\"batteryTenthsC\":${temp:-0},\"metrics\":${fm:-{\}}}" | tee -a "$OUT"
  done
done
