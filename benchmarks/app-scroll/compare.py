"""Check paired measure.py blocks for frame-time regressions, one screen at a time."""

import argparse
import json
import math
from collections import defaultdict
from statistics import median, quantiles


def within_budget(times, hz):
    return sum(ns * hz <= 10**9 for ns in times) / len(times)


def compare(rows, tolerance):
    if not math.isfinite(tolerance) or tolerance < 0:
        raise ValueError("Tolerance must be finite and nonnegative")
    groups = defaultdict(lambda: defaultdict(list))
    runs = defaultdict(set)
    targets = set()
    for row in rows:
        targets.add((row["device"], row["build"]))
        screen, version = row["screen"], row["version"]
        key = screen, version, row["block"]
        if row["run"] in runs[key] or len(row["frames"]) <= 30:
            raise ValueError(f"Duplicate run or insufficient frames in {key}")
        runs[key].add(row["run"])
        start = row["columns"].index("IntendedVsync")
        end = row["columns"].index("FrameCompleted")
        for frame in row["frames"]:
            if not 0 <= frame[start] < frame[end] < 2**62:
                raise ValueError(f"Invalid frame in {key}")
            groups[screen][version].append(frame[end] - frame[start])

    if len(targets) != 1 or any(ids != {1, 2, 3, 4} for ids in runs.values()):
        raise ValueError("Use complete four-run blocks from one device model and build type")
    failed = False
    lines = []
    for screen, versions in sorted(groups.items()):
        counts = [sum(key[:2] == (screen, v) for key in runs) for v in ("before", "after")]
        if set(versions) != {"before", "after"} or counts[0] != counts[1]:
            raise ValueError(f"{screen} needs equal before and after block counts")
        metrics = []
        for version in ("before", "after"):
            times = versions[version]
            p95 = quantiles(times, n=100, method="inclusive")[94]
            metrics.append((median(times), p95))
            coverage = " ".join(f"{hz}Hz={within_budget(times, hz):.1%}" for hz in (60, 90, 120))
            lines.append(f"{screen} {version} n={len(times)} p50/p95="
                         f"{metrics[-1][0]/1e6:.3f}/{p95/1e6:.3f} ms within {coverage}")
        for name, old, new in zip(("p50", "p95"), *metrics):
            if (new - old) * 100 > tolerance * old:
                lines.append(f"REGRESSION {screen} {name} +{new/old - 1:.1%}")
                failed = True
    return failed, lines


def read_rows(paths):
    for path in paths:
        with open(path) as source:
            for line in source:
                yield json.loads(line)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("paths", nargs="+")
    parser.add_argument("--tolerance", type=float, default=10, help="Allowed increase in percent")
    args = parser.parse_args()
    try:
        failed, lines = compare(read_rows(args.paths), args.tolerance)
    except (KeyError, IndexError, TypeError, ValueError, OSError) as error:
        parser.error(str(error))
    print(*lines, sep="\n")
    raise SystemExit(int(failed))
