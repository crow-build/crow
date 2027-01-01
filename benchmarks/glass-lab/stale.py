#!/usr/bin/env python3
"""Compares stale.sh screenshots.

stale.py <dir>            each stop as Crow repainted it against a repaint of the whole window: a
                          difference is a pixel that should have been repainted
stale.py <dir> <other>    two builds at the same moments: a difference is a pixel drawn differently
"""
import glob, os, struct, sys, tarfile
from concurrent.futures import ThreadPoolExecutor

STATUS_BAR = 150  # its clock and icons change by themselves


def load(path):
    with tarfile.open(path) as t:
        return {m.name[:-4]: t.extractfile(m).read() for m in t.getmembers()}


def differ(a, b):
    w, h = struct.unpack("<II", a[:8])
    head = len(a) - w * h * 4
    n, worst, box = 0, 0, [w, h, 0, 0]
    for y in range(STATUS_BAR, h):
        i = head + y * w * 4
        p, q = a[i : i + w * 4], b[i : i + w * 4]
        if p == q:
            continue
        for x in range(w):
            d = max(abs(p[x * 4 + k] - q[x * 4 + k]) for k in range(3))
            if d > 3:
                n += 1
                worst = max(worst, d)
                box = [min(box[0], x), min(box[1], y), max(box[2], x), max(box[3], y)]
    return n, worst, box


def one(path):
    name = os.path.basename(path)[:-4]
    mine = load(path)
    other = load(os.path.join(sys.argv[2], name + ".tgz")) if len(sys.argv) > 2 else None
    out = []
    for k in sorted(k for k in mine if k.endswith("-part")):
        pair = other[k] if other else mine[k.replace("part", "full")]
        n, worst, box = differ(mine[k], pair)
        out.append(f"{name} {k[:-5]}: " + ("same" if n == 0 else f"{n} px differ, by up to {worst}, in {box}"))
    return out


if __name__ == "__main__":
    bad = 0
    with ThreadPoolExecutor(4) as ex:
        for lines in ex.map(one, sorted(glob.glob(sys.argv[1] + "/*.tgz"))):
            for line in lines:
                bad += not line.endswith("same")
                print(line)
    sys.exit(1 if bad else 0)
