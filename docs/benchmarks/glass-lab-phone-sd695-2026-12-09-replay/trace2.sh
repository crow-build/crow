#!/usr/bin/env bash
# usage: trace2.sh <pkg> <out.pftrace>  — atrace gfx/view + sched + cpu freq + SF frame timeline
set -e
a(){ adb -s 80005de64a22 "$@"; }
PKG=$1; OUT=$2
a shell am force-stop $PKG
a shell am start -W -n "$PKG/crow.bench.glasslab.GlassLabActivity" >/dev/null
sleep 2
a shell "perfetto -c - --txt -o /data/misc/perfetto-traces/g2.pftrace" <<CFG &
buffers { size_kb: 98304 fill_policy: RING_BUFFER }
data_sources { config { name: "linux.ftrace" ftrace_config {
  ftrace_events: "sched/sched_switch" ftrace_events: "power/cpu_frequency" ftrace_events: "power/cpu_idle"
  atrace_categories: "gfx" atrace_categories: "view" atrace_categories: "input" atrace_apps: "$PKG" } } }
data_sources { config { name: "android.surfaceflinger.frametimeline" } }
data_sources { config { name: "linux.process_stats" } }
duration_ms: 12000
CFG
PID=$!
sleep 1.5
for i in 1 2 3 4 5 6 7 8; do a shell input swipe 540 1728 540 672 120; sleep 0.9; done
wait $PID
a pull /data/misc/perfetto-traces/g2.pftrace "$OUT" >/dev/null
echo saved $OUT
