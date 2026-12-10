#!/usr/bin/env bash
# Interleaved Raven chat-scroll A/B on the phone: two release APKs of the same package, reinstalled
# (install -r keeps the app's data, so both scroll the same open chat).
# usage: ab.sh <out.jsonl> <rounds> <labelA> <apkA> <labelB> <apkB>
# The phone serial is the one these runs used; change A= for another device.
set -u
A="adb -s 80005de64a22"; P=build.crow.raven
OUT=$1; ROUNDS=$2; shift 2
for ((r=1; r<=ROUNDS; r++)); do
  for pair in "$1:$2" "$3:$4"; do
    v=${pair%%:*}; apk=${pair#*:}
    $A install -r "$apk" >/dev/null || exit 1
    $A shell cmd package compile -m speed -f $P >/dev/null
    cool=$($A shell dumpsys thermalservice | tr -d '\r' | grep -oE 'mValue=[0-9]+, mType=2, mName=thermal-cpufreq-0' | grep -oE '[0-9]+' | head -1)
    temp=$($A shell dumpsys battery | tr -d '\r' | awk '/temperature/ {print $2}')
    $A shell am force-stop $P
    $A shell am start -W -n "$P/crow.raven.CrowMainActivity" >/dev/null; sleep 4
    $A shell dumpsys gfxinfo $P reset >/dev/null
    for i in 1 2 3 4 5 6 7 8; do $A shell input swipe 540 800 540 1400 1200; done
    for i in 1 2 3 4 5 6 7 8; do $A shell input swipe 540 1400 540 800 1200; done
    g=$($A shell dumpsys gfxinfo $P | tr -d '\r')
    n() { echo "$g" | grep -m1 "$1" | sed 's/^[^:]*: *//' | grep -oE '^[0-9]+'; }
    gp() { n "^$1 gpu percentile"; }
    echo "{\"variant\":\"$v\",\"round\":$r,\"cpufreqCooling\":${cool:-0},\"batteryTenthsC\":${temp:-0},\"frames\":$(n 'Total frames'),\"janky\":$(n 'Janky frames:'),\"jankyPct\":$(echo "$g" | grep -m1 'Janky frames:' | grep -oE '[0-9]+\.[0-9]+'),\"p50Ms\":$(n '^50th percentile'),\"p90Ms\":$(n '^90th percentile'),\"p95Ms\":$(n '^95th percentile'),\"p99Ms\":$(n '^99th percentile'),\"gpuP50Ms\":$(gp 50th),\"gpuP90Ms\":$(gp 90th),\"gpuP99Ms\":$(gp 99th)}" | tee -a "$OUT"
  done
done
