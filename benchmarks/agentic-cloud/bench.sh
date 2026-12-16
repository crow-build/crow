#!/usr/bin/env bash
# Phase 0 run on one machine: setup, scaffold, builds, tests, a headless session driven over
# `crow mcp`, and a minified release build, with a coding-agent stand-in resident the whole time.
#
# Usage: bench.sh <label> [sustain-seconds]
# Env:   AGENT_MIB (default 300; 0 disables the stand-in), RESULTS (default /work/results),
#        PREWARM=1 (after setup, build each crow new template once and delete it: what
#        `crow setup --headless` does for a published version, which a pre-release image can't
#        resolve from maven.crow.build)
# Output: $RESULTS/<label>.jsonl, one JSON object per line ("step", "mem", "mcp", "env", ...).

set -uo pipefail

LABEL="$1"
SUSTAIN="${2:-0}"
P0="${CROW_P0:-/opt/p0}"
RESULTS="${RESULTS:-/work/results}"
AGENT_MIB="${AGENT_MIB:-300}"
OUT="$RESULTS/$LABEL.jsonl"
STEP_FILE="$RESULTS/.step"
CROW="$HOME/.crow/bin/crow"
mkdir -p "$RESULTS" /work
: >"$OUT"

now_ms() { date +%s%3N; }
emit() { printf '%s\n' "$1" >>"$OUT"; printf '%s\n' "$1"; }

python3 "$P0/memwatch.py" "$STEP_FILE" "$OUT" &
MEMWATCH=$!
AGENT=""
if [ "$AGENT_MIB" -gt 0 ]; then
    python3 "$P0/ballast.py" "$AGENT_MIB" &
    AGENT=$!
fi

# "<busy> <steal>" jiffies from /proc/stat: steal is CPU time the hypervisor withheld (Fly's
# shared-CPU quota shows up here once a machine's burst balance runs out).
cpu_jiffies() { awk '/^cpu / {print $2+$3+$4+$7+$8, $9}' /proc/stat; }

# step <name> <command...>: times a command, records exit code and the share of CPU time stolen,
# and tags memory samples.
step() {
    local name="$1"
    shift
    printf '%s' "$name" >"$STEP_FILE"
    local t0 rc b0 s0 b1 s1 steal_pct
    read -r b0 s0 <<<"$(cpu_jiffies)"
    t0="$(now_ms)"
    "$@" >"$RESULTS/$LABEL.$name.log" 2>&1
    rc=$?
    read -r b1 s1 <<<"$(cpu_jiffies)"
    steal_pct=$(awk -v b=$((b1 - b0)) -v s=$((s1 - s0)) 'BEGIN { t = b + s; printf "%.0f", (t > 0 ? 100 * s / t : 0) }')
    emit "{\"kind\":\"step\",\"step\":\"$name\",\"ms\":$(($(now_ms) - t0)),\"rc\":$rc,\"steal_pct\":$steal_pct}"
    return $rc
}

rss_snapshot() {
    local name="$1"
    ps -eo rss=,args= --sort=-rss | head -8 | python3 -c '
import json, sys
procs = []
for line in sys.stdin:
    rss, args = line.strip().split(" ", 1)
    procs.append({"rss_mib": int(rss) // 1024, "cmd": args[:90]})
print(json.dumps({"kind": "rss", "at": sys.argv[1], "procs": procs}))
' "$name" >>"$OUT"
}

mem_total=$(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo)
swap_total=$(awk '/SwapTotal/ {print int($2/1024)}' /proc/meminfo)
cpu_model=$(awk -F: '/model name/ {gsub(/^ +/, "", $2); print $2; exit}' /proc/cpuinfo)
emit "{\"kind\":\"env\",\"label\":\"$LABEL\",\"nproc\":$(nproc),\"mem_total_mib\":$mem_total,\"swap_total_mib\":$swap_total,\"cpu\":\"$cpu_model\",\"agent_mib\":$AGENT_MIB,\"kernel\":\"$(uname -r)\"}"

if [ ! -x "$CROW" ]; then
    step install env CROW_RELEASE_BASE_URL="file://$P0/dist" CROW_NO_MODIFY_PATH=1 sh "$P0/install.sh"
fi
# Idempotent: on an image that baked setup in, this measures the already-set-up check.
step setup "$CROW" setup --headless --yes
if [ "${PREWARM:-0}" = "1" ]; then
    prewarm() {
        for ds in none material3 lens; do
            "$P0/newproj.sh" "/work/warm-$ds" "$ds" && (cd "/work/warm-$ds" && "$CROW" build) || return 1
            rm -rf "/work/warm-$ds"
        done
        "$CROW" daemon stop   # as crow setup --headless does after warming
    }
    step prewarm prewarm
fi
step doctor "$CROW" doctor --json
emit "{\"kind\":\"disk\",\"after\":\"setup\",\"crow_home_mib\":$(du -sm "$HOME/.crow" | cut -f1)}"

step new "$P0/newproj.sh" /work/bench
cd /work/bench || exit 1

step build_cold "$CROW" build
step build_warm "$CROW" build
screen=$(find src/main/kotlin -name HomeScreen.kt | head -1)
sed -i 's/Welcome to/Hello from/' "$screen"
step build_edit "$CROW" build
step test "$CROW" test
# The hot-reload edits in mcp_bench.py rewrite the scaffold title, so put it back first.
sed -i 's/Hello from/Welcome to/' "$screen"
rss_snapshot after_test

step headless_mcp python3 "$P0/mcp_bench.py" "$CROW" /work/bench "$OUT" "$SUSTAIN"
rss_snapshot headless_steady

step keys "$CROW" keys new
step release "$CROW" build --release --minify
rss_snapshot after_release
emit "{\"kind\":\"disk\",\"after\":\"all\",\"crow_home_mib\":$(du -sm "$HOME/.crow" | cut -f1),\"project_mib\":$(du -sm /work/bench | cut -f1)}"

printf '%s' __exit__ >"$STEP_FILE"
wait "$MEMWATCH" 2>/dev/null
[ -n "$AGENT" ] && kill "$AGENT" 2>/dev/null
emit "{\"kind\":\"done\",\"label\":\"$LABEL\"}"
