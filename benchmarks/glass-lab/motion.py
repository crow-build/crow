#!/usr/bin/env python3
"""Counts refreshes without a new frame in motion.sh traces.

motion.py <trace_processor_shell> <out-dir> [--gaps]   prints a table; writes frames.csv and gaps.csv
A gap is 12.5-100 ms between two frames of the app on the display (120 Hz: 8.3 ms). "start" gaps begin
in the first 100 ms of an action's frames, "end" gaps in the last 80 ms, when a spring barely moves.
"""
import csv, glob, io, os, re, statistics as st, subprocess, sys
from concurrent.futures import ThreadPoolExecutor
TP, OUT = sys.argv[1], sys.argv[2]
PKG = os.environ.get("PKG", "crow.bench.glasslab.crow")
SQL = f"""select distinct d.ts + d.dur as t, a.dur as dur, a.jank_type as jank from actual_frame_timeline_slice a
join process p using(upid) join actual_frame_timeline_slice d on d.display_frame_token = a.display_frame_token
and d.surface_frame_token is null and d.dur > 0 where p.name = '{PKG}' and a.present_type != 'Dropped Frame' order by t;"""
def load(path):
    q = path + ".sql"; open(q, "w").write(SQL)
    out = subprocess.run([TP, "-q", q, path], capture_output=True, text=True).stdout; os.remove(q)
    out = out[out.index('"t",'):] if '"t",' in out else ""
    rows, last = [], 0
    for r in csv.DictReader(io.StringIO(out)):
        t = int(r["t"]) / 1e6
        if t - last > 1: rows.append((t, int(r["dur"]) / 1e6, r["jank"])); last = t
    return rows
def one(path):
    name, run = re.match(r"(.+)-(\d+)\.pftrace", os.path.basename(path)).groups()
    marks = [l.split() for l in open(path[:-8] + ".txt") if l.strip()]
    marks = [(m[0], int(m[1]), int(m[2]), float(m[3]) * 1000) for m in marks]
    frames = load(path); acts, gaps = [], []
    for (s, i, n, a), nxt in zip(marks, marks[1:]):
        f = [x for x in frames if a + 60 <= x[0] < nxt[3] + 60]
        if not f: acts.append((name, int(run), i, n, 0, 0, 0, 0, 0)); continue
        t0, t1 = f[0][0], f[-1][0]; c = {"start": 0, "middle": 0, "end": 0}
        for x, y in zip(f, f[1:]):
            g = y[0] - x[0]
            if 12.5 <= g <= 100:
                w = "start" if x[0] - t0 < 100 else "end" if t1 - y[0] < 80 else "middle"
                c[w] += 1; gaps.append((name, int(run), i, n, round(x[0] - t0), round(g, 1), w, y[2]))
        acts.append((name, int(run), i, n, len(f), round(t1 - t0), c["start"], c["middle"], c["end"]))
    return acts, gaps
with ThreadPoolExecutor(8) as ex: res = list(ex.map(one, sorted(glob.glob(OUT + "/*.pftrace"))))
acts = [a for r in res for a in r[0]]; gaps = [g for r in res for g in r[1]]
for fn, head, rows in (("actions.csv", "scenario,run,repeat,step,frames,ms,start,middle,end", acts), ("gaps.csv", "scenario,run,repeat,step,at_ms,gap_ms,where,jank", gaps)):
    with open(f"{OUT}/{fn}", "w") as f: f.write(head + "\n"); csv.writer(f, lineterminator="\n").writerows(rows)
print(f"{'action':13}{'n':>4}{'frames':>8}{'ms':>6} | gaps per action: start middle end | worst start  worst middle")
for k in sorted({(a[0], a[3]) for a in acts}):
    A = [a for a in acts if (a[0], a[3]) == k]; G = [g for g in gaps if (g[0], g[3]) == k]; n = len(A)
    w = lambda p: max([g[5] for g in G if g[6] == p], default=0)
    print(f"{k[0]+' '+str(k[1]):13}{n:>4}{st.median(a[4] for a in A):>8.0f}{st.median(a[5] for a in A):>6.0f} | {sum(a[6] for a in A)/n:>17.2f}{sum(a[7] for a in A)/n:>7.2f}{sum(a[8] for a in A)/n:>5.2f} | {w('start'):>10}{w('middle'):>13}")
if "--gaps" in sys.argv: [print(*g) for g in gaps]
