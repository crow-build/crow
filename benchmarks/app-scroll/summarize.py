"""Print pooled frame timings in ms and median per-call receipt costs in microseconds."""

import json
import sys
from collections import defaultdict
from statistics import median, quantiles


def main(paths):
    frames = defaultdict(list)
    receipts = defaultdict(list)
    for path in paths:
        with open(path) as source:
            for line in source:
                row = json.loads(line)
                if "messages" in row:
                    receipts[row["messages"]].append(row)
                else:
                    group = frames[row["screen"], row["version"]]
                    group.extend(dict(zip(row["columns"], frame)) for frame in row["frames"])

    for (screen, version), samples in sorted(frames.items()):
        total = [(s["FrameCompleted"] - s["IntendedVsync"]) / 1e6 for s in samples]
        draw = [(s["SyncQueued"] - s["DrawStart"]) / 1e6 for s in samples]
        # Android sometimes emits a negative sentinel for a missing deadline.
        valid = [s for s in samples if s["IntendedVsync"] < s["FrameDeadline"] < 2**62]
        late = sum(s["FrameCompleted"] > s["FrameDeadline"] for s in valid)
        rate = f"{late/len(valid):.1%}" if valid else "unavailable"
        p95 = quantiles(total, n=100, method="inclusive")[94]
        print(f"{screen} {version} n={len(samples)} draw p50={median(draw):.3f} ms "
              f"total p50/p95={median(total):.3f}/{p95:.3f} ms late={late}/{len(valid)} ({rate})")

    for size, runs in sorted(receipts.items()):
        scan, lookup = [
            median(r[key] / r["repetitions"] for r in runs) / 1000
            for key in ("scanNs", "lookupNs")
        ]
        print(f"{size} messages n={len(runs)} scan={scan:.3f} µs "
              f"indexed={lookup:.3f} µs ratio={scan/lookup:.1f}x")


if __name__ == "__main__":
    main(sys.argv[1:])
