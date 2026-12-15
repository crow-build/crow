"""Prints a Markdown summary of Phase 0 result files: summarize.py <results-dir>."""

import glob
import json
import os
import statistics
import sys

STEPS = ["setup", "build_cold", "build_warm", "build_edit", "test", "release"]
OPS = ["session_start", "snapshot", "act", "act_screenshot", "screenshot", "hot_reload_screenshot",
       "checkpoint", "act_after_checkpoint", "sustained_reload", "sustained_act"]

for path in sorted(glob.glob(os.path.join(sys.argv[1], "*.jsonl"))):
    rows = [json.loads(l) for l in open(path) if l.strip().startswith("{")]
    label = os.path.basename(path)[:-6]
    env = next((r for r in rows if r.get("kind") == "env"), {})
    steps = {r["step"]: r for r in rows if r.get("kind") == "step"}
    mem = {r["step"]: r for r in rows if r.get("kind") == "mem"}
    summ = {r["op"]: r for r in rows if r.get("kind") == "mcp_summary"}
    print(f"### {label}  (nproc {env.get('nproc')}, {env.get('mem_total_mib')} MiB, swap {env.get('swap_total_mib')} MiB)")
    for s in STEPS:
        if s in steps:
            m = mem.get(s, {})
            print(f"- {s}: {steps[s]['ms'] / 1000:.1f} s (rc {steps[s]['rc']}), peak used {m.get('peak_used_mib', '?')} MiB, swap {m.get('peak_swap_mib', '?')} MiB")
    if "headless_mcp" in mem:
        print(f"- headless phase peak used {mem["headless_mcp"]['peak_used_mib']} MiB, swap {mem["headless_mcp"]['peak_swap_mib']} MiB")
    for o in OPS:
        if o in summ:
            r = summ[o]
            print(f"- {o}: n {r['n']}, median {r['median_ms']:.0f} ms, p90 {r['p90_ms']:.0f} ms, max {r['max_ms']:.0f} ms")
    sus = [r for r in rows if r.get("kind") == "mcp" and r.get("op") == "sustained_reload" and r.get("ok")]
    if len(sus) > 20:
        t0 = sus[0]["t"]
        first = [r["ms"] for r in sus if r["t"] - t0 < 60]
        last = [r["ms"] for r in sus if r["t"] - t0 >= sus[-1]["t"] - t0 - 60]
        print(f"- sustained reload median: first minute {statistics.median(first):.0f} ms, last minute {statistics.median(last):.0f} ms")
    fails = [r for r in rows if r.get("kind") == "mcp" and not r.get("ok")]
    if fails:
        print(f"- failed MCP calls: {len(fails)} ({sorted({f['op'] for f in fails})})")
    for r in rows:
        if r.get("kind") == "rss" and r.get("at") == "headless_steady":
            print("- steady RSS: " + ", ".join(f"{p['rss_mib']} MiB {p['cmd'][:40]}" for p in r["procs"][:4]))
    print()
