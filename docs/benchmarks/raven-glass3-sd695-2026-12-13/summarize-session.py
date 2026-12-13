"""Pass session.sh output directory. Write combined JSONL to stdout, medians to stderr."""

import json
import statistics as st
import sys
from pathlib import Path


def collect(files):
    for path in sorted(files):
        if not path.stat().st_size:
            continue
        row = json.loads(path.read_text())
        gpu = path.with_suffix(".gpu")
        if gpu.exists():
            row["gpuPercentilesMs"] = [
                int(line.split()[-1][:-2]) for line in gpu.read_text().splitlines()
            ]
        yield row


def tables(rows):
    for s in sorted(set(r["session"] for r in rows)):
        for v in dict.fromkeys(r["variant"] for r in rows if r["session"] == s):
            group = [r for r in rows if r["session"] == s and r["variant"] == v]

            def med(k):
                return st.median(x[k] for x in group)

            print(
                s,
                group[0]["scene"],
                v,
                len(group),
                *(
                    round(med(k), 3)
                    for k in (
                        "drawFramesP50Ms",
                        "drawFramesP90Ms",
                        "renderLayersMsPerFrame",
                        "prepareTreeMsPerFrame",
                        "opsTasksPerFrame",
                        "hitches25Ms",
                        "flushLayersMsPerFrame",
                    )
                ),
                [x["cpufreqCooling"] for x in group],
                [x.get("gpuPercentilesMs", [])[:1] for x in group],
            )


if __name__ == "__main__":
    rows = list(collect(Path(sys.argv[1]).glob("*-*-?.jsonl")))
    for row in rows:
        print(json.dumps(row))
    sys.stdout = sys.stderr
    tables(rows)
