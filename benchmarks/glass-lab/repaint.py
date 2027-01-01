#!/usr/bin/env python3
"""Reads what repaint.sh recorded.

repaint.py <out-dir>                            one JSON line per build and scenario: Android's own
                                                histograms of GPU and frame time, in ms
repaint.py --table <frames.jsonl>               those as a table
repaint.py --share <trace_processor_shell> <dir>  how much of a 1080x2400 window each frame repainted,
                                                from traces made with GFX=true motion.sh
"""
import glob, json, os, re, subprocess, sys

def histogram(text, name):
    found = re.search(r"^" + name + r": (.*)", text, re.M)
    pairs = re.findall(r"(\d+)ms=(\d+)", found[1]) if found else []
    return {ms: int(n) for ms, n in pairs if n != "0"}

def read(out):
    for path in sorted(glob.glob(out + "/*/*.gfx")):
        run, build = os.path.basename(os.path.dirname(path)).split("-")
        text = open(path).read().split("Profile data")[0]
        yield {"scenario": os.path.basename(path)[:-4], "build": build, "run": int(run),
               "gpu_ms": histogram(text, "GPU HISTOGRAM"), "frame_ms": histogram(text, "HISTOGRAM")}

def summary(h):
    values = sorted((int(ms), n) for ms, n in h.items()); total = sum(n for _, n in values)
    def q(p):
        seen = 0
        for ms, n in values:
            seen += n
            if seen >= p * total: return ms
    over = 100 * sum(n for ms, n in values if ms > 8) / total
    mean = sum(ms * n for ms, n in values) / total
    return f"n {total:5} mean {mean:7.2f} p50 {q(.5):3} p90 {q(.9):3} p99 {q(.99):4} over 8 ms {over:5.1f}%"

def share(shell, out):
    query = "select name from slice where name glob 'Drawing *'"
    for path in sorted(glob.glob(out + "/*.pftrace")):
        text = subprocess.run([shell, "-Q", query, path], capture_output=True, text=True, check=True).stdout
        parts = []
        for m in re.finditer(r"Drawing +([\d.]+) +([\d.]+) +([\d.]+) +([\d.]+)", text):
            left, top, right, bottom = map(float, m.groups())
            if right <= 1080 and bottom <= 2400: parts.append(100 * (right - left) * (bottom - top) / (1080 * 2400))
        parts.sort(); n = len(parts)
        if n: print(f"{os.path.basename(path)[:-10]:10} frames {n:4} mean {sum(parts) / n:3.0f}% median {parts[n // 2]:3.0f}%")

if sys.argv[1] == "--share": share(*sys.argv[2:4])
elif sys.argv[1] == "--table":
    rows = [json.loads(l) for l in open(sys.argv[2])]
    for r in sorted(rows, key=lambda r: (r["scenario"], r["build"] == "new", r["run"])):
        print(f"{r['scenario']:10} {r['build']} {r['run']} | GPU {summary(r['gpu_ms'])} | frame {summary(r['frame_ms'])}")
else:
    for r in read(sys.argv[1]): print(json.dumps(r))
