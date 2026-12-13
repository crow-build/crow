#!/usr/bin/env bash
# trace.sh OUT.pftrace VARIANT SCENE SESSION RUN > run.jsonl
# Start with the speed-compiled isolated release in front, on the seeded chat.
set -euo pipefail
adb devices -l >&2
a(){ adb -s 80005de64a22 "$@"; }
PKG=build.crow.raven.crowperf; OUT=$1
guard(){
  a shell "dumpsys power | grep 'mWakefulness=Awake' >/dev/null &&
    dumpsys window policy | grep 'showing=false' >/dev/null &&
    dumpsys activity activities | grep topResumedActivity | grep -F '$PKG/' >/dev/null &&
    dumpsys window | grep mCurrentFocus | grep -F '$PKG/' >/dev/null"
}
guard
cooling=$(a shell dumpsys thermalservice | sed -nE 's/.*mValue=([0-9]+),.*mName=thermal-cpufreq-.*/\1/p' | sort -nr | head -1)
battery=$(a shell dumpsys battery | awk '/temperature:/ {print $2}')
a shell am force-stop $PKG
a shell am start -W -n "$PKG/crow.raven.CrowMainActivity" >/dev/null
sleep 3
a shell "perfetto -c - --txt -o /data/misc/perfetto-traces/crowperf3.pftrace" <<CFG &
buffers { size_kb: 131072 fill_policy: RING_BUFFER }
data_sources { config { name: "linux.ftrace" ftrace_config {
  ftrace_events: "sched/sched_switch" ftrace_events: "power/cpu_frequency"
  atrace_categories: "gfx" atrace_categories: "view" atrace_categories: "input" atrace_categories: "dalvik" atrace_apps: "$PKG" } } }
data_sources { config { name: "android.surfaceflinger.frametimeline" } }
data_sources { config { name: "linux.process_stats" } }
duration_ms: 30000
CFG
PID=$!
sleep 1.5
for i in 1 2 3 4 5 6 7 8; do guard; a shell input swipe 540 800 540 1400 1200; done
for i in 1 2 3 4 5 6 7 8; do guard; a shell input swipe 540 1400 540 800 1200; done
wait $PID
a pull /data/misc/perfetto-traces/crowperf3.pftrace "$OUT" >/dev/null
python3 "$(dirname "$0")/summarize-trace.py" "$@" "$cooling" "$battery"
