#!/usr/bin/env bash
# raven-trace.sh <out.pftrace> : cold-start Raven (primary chat), trace 8 slow swipes up + 8 down
set -e
a(){ adb -s 80005de64a22 "$@"; }
PKG=build.crow.raven; OUT=$1
a shell am force-stop $PKG
a shell am start -W -n "$PKG/crow.raven.CrowMainActivity" >/dev/null
sleep 3
a shell "perfetto -c - --txt -o /data/misc/perfetto-traces/raven.pftrace" <<CFG &
buffers { size_kb: 131072 fill_policy: RING_BUFFER }
data_sources { config { name: "linux.ftrace" ftrace_config {
  ftrace_events: "sched/sched_switch" ftrace_events: "power/cpu_frequency"
  atrace_categories: "gfx" atrace_categories: "view" atrace_categories: "input" atrace_categories: "dalvik" atrace_apps: "$PKG" } } }
data_sources { config { name: "android.surfaceflinger.frametimeline" } }
data_sources { config { name: "linux.process_stats" } }
duration_ms: 24000
CFG
PID=$!
sleep 1.5
for i in 1 2 3 4 5 6 7 8; do a shell input swipe 540 800 540 1400 1200; done
for i in 1 2 3 4 5 6 7 8; do a shell input swipe 540 1400 540 800 1200; done
wait $PID
a pull /data/misc/perfetto-traces/raven.pftrace "$OUT" >/dev/null
echo saved $OUT
