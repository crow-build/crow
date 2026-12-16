#!/usr/bin/env bash
# Real coding-agent run (AGENTIC-CLOUD.md §7 steps 3 and 4): a fresh machine gets `crow`, then
# `crow setup --headless`, `crow new` and OpenCode, and OpenCode builds a feature from one prompt
# with nothing else configured. The prompt doesn't mention MCP or the headless device: finding
# them from the files `crow new` wrote is part of the test. Afterwards the harness itself runs
# `crow build` and `crow test` on what the agent left.
#
# Usage: agent_run.sh <label> [agent-timeout-seconds]
# Env:   MODEL (default opencode/big-pickle), RESULTS (default /work/results)
# Output: $RESULTS/<label>.jsonl (steps, memory, rss samples), $RESULTS/<label>.agent.jsonl
#         (OpenCode's event stream), $RESULTS/<label>-app.tar.gz (the app the agent left).

set -uo pipefail

LABEL="$1"
TIMEOUT="${2:-2700}"
MODEL="${MODEL:-opencode/big-pickle}"
P0="${CROW_P0:-/opt/p0}"
RESULTS="${RESULTS:-/work/results}"
OUT="$RESULTS/$LABEL.jsonl"
STEP_FILE="$RESULTS/.step"
CROW="$HOME/.crow/bin/crow"
APP=/work/tips
export PATH="$HOME/.crow/bin:$HOME/.opencode/bin:$PATH"
mkdir -p "$RESULTS" /work
: >"$OUT"

now_ms() { date +%s%3N; }
emit() { printf '%s\n' "$1" >>"$OUT"; printf '%s\n' "$1"; }

python3 "$P0/memwatch.py" "$STEP_FILE" "$OUT" &
MEMWATCH=$!

step() {
    local name="$1"
    shift
    printf '%s' "$name" >"$STEP_FILE"
    local t0 rc
    t0="$(now_ms)"
    "$@" >"$RESULTS/$LABEL.$name.log" 2>&1
    rc=$?
    emit "{\"kind\":\"step\",\"step\":\"$name\",\"ms\":$(($(now_ms) - t0)),\"rc\":$rc}"
    return $rc
}

rss_snapshot() {
    ps -eo rss=,args= --sort=-rss | head -8 | python3 -c '
import json, sys
procs = []
for line in sys.stdin:
    rss, args = line.strip().split(" ", 1)
    procs.append({"rss_mib": int(rss) // 1024, "cmd": args[:90]})
print(json.dumps({"kind": "rss", "at": sys.argv[1], "procs": procs}))
' "$1" >>"$OUT"
}

mem_total=$(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo)
cpu_model=$(awk -F: '/model name/ {gsub(/^ +/, "", $2); print $2; exit}' /proc/cpuinfo)
emit "{\"kind\":\"env\",\"label\":\"$LABEL\",\"nproc\":$(nproc),\"mem_total_mib\":$mem_total,\"cpu\":\"$cpu_model\",\"model\":\"$MODEL\",\"kernel\":\"$(uname -r)\"}"

step install env CROW_RELEASE_BASE_URL="file://$P0/dist" CROW_NO_MODIFY_PATH=1 sh "$P0/install.sh"
step setup "$CROW" setup --headless --yes
step opencode_install sh -c 'curl -fsSL https://opencode.ai/install | bash'
emit "{\"kind\":\"opencode\",\"version\":\"$(opencode --version 2>/dev/null | tr -d '\n')\"}"
step new "$P0/newproj.sh" "$APP"
cd "$APP" || exit 1
git init -q && git add -A && git -c user.name=bench -c user.email=bench@localhost commit -qm scaffold

PROMPT='Build a tip calculator in this Crow app. The user enters the bill amount, picks a tip of 10%, 15% or 20%, and sets how many people split the bill (at least 1). Show the tip, the total and the amount per person, updating as they type. Keep the calculation in a plain class with unit tests. When you are done, prove it works in the running app: enter a bill of 84.50, pick 20%, split it between 3 people, and check that the screen shows 33.80 per person. Save a screenshot of that screen as tip.png in the project root. crow build and crow test must pass.'

# Sample the biggest processes every 30 s while the agent works.
(while sleep 30; do rss_snapshot agent; done) &
SAMPLER=$!
step agent timeout "$TIMEOUT" opencode run --auto --format json -m "$MODEL" "$PROMPT"
kill "$SAMPLER" 2>/dev/null
cp "$RESULTS/$LABEL.agent.log" "$RESULTS/$LABEL.agent.jsonl" 2>/dev/null

step verify_build "$CROW" build
step verify_test "$CROW" test
emit "{\"kind\":\"artifact\",\"tip_png\":$([ -s tip.png ] && echo true || echo false),\"diff_files\":$(git status --porcelain | wc -l)}"
git add -A >/dev/null 2>&1
tar czf "$RESULTS/$LABEL-app.tar.gz" --exclude=.crow -C /work tips

printf '%s' __exit__ >"$STEP_FILE"
wait "$MEMWATCH" 2>/dev/null
emit "{\"kind\":\"done\",\"label\":\"$LABEL\"}"
