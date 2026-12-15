#!/usr/bin/env bash
# Cold path for a host whose disk starts empty (a fresh Cloudflare container): scaffold the app,
# start a headless session (which compiles it) and take the first screenshot.
# Usage: cold.sh <label>
set -uo pipefail
LABEL="$1"
P0="${CROW_P0:-/opt/p0}"
RESULTS="${RESULTS:-/work/results}"
OUT="$RESULTS/$LABEL.jsonl"
mkdir -p "$RESULTS"
t0=$(date +%s%3N)
"$P0/newproj.sh" /work/cold >"$RESULTS/$LABEL.new.log" 2>&1
echo "{\"kind\":\"step\",\"step\":\"cold_new\",\"ms\":$(($(date +%s%3N) - t0)),\"rc\":$?}" >>"$OUT"
python3 "$P0/mcp_bench.py" "$HOME/.crow/bin/crow" /work/cold "$OUT" 0 --cold >"$RESULTS/$LABEL.mcp.log" 2>&1
echo "{\"kind\":\"step\",\"step\":\"cold_total\",\"ms\":$(($(date +%s%3N) - t0)),\"rc\":$?}" >>"$OUT"
cat "$OUT"
