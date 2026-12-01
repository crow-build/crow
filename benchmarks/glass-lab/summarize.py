#!/usr/bin/env python3
"""Summarizes Glass Lab raw .jsonl files into a Markdown comparison table."""

import json
import statistics
import sys
from pathlib import Path

FLAVORS = ["crow", "hooshone", "kyant", "haze", "cloudy"]


def med(values):
    return statistics.median(values) if values else 0.0


def summarize_flavor(path: Path):
    apk_bytes = 0
    startups = []
    fm_p50, fm_p90, fm_p99, fm_ui, fm_rt = [], [], [], [], []
    gfx_p50, gfx_p90, gfx_p99 = [], [], []
    gfx_frames, gfx_janky = 0, 0

    for line in path.read_text().splitlines():
        line = line.strip()
        if not line:
            continue
        rec = json.loads(line)
        t = rec.get("type")
        if t == "apk":
            apk_bytes = rec.get("apkBytes", 0)
        elif t == "startup":
            if rec.get("totalTimeMs", 0) > 0:
                startups.append(rec["totalTimeMs"])
        elif t == "scroll":
            fm = rec.get("frameMetrics") or {}
            if fm.get("frames", 0) > 0:
                fm_p50.append(float(fm["totalP50Ms"]))
                fm_p90.append(float(fm["totalP90Ms"]))
                fm_p99.append(float(fm["totalP99Ms"]))
                fm_ui.append(float(fm["uiP50Ms"]))
                fm_rt.append(float(fm["rtP50Ms"]))
            if rec.get("gfxFrames", 0) > 0:
                gfx_frames += int(rec["gfxFrames"])
                gfx_janky += int(rec["gfxJanky"])
                gfx_p50.append(float(rec["gfxP50Ms"]))
                gfx_p90.append(float(rec["gfxP90Ms"]))
                gfx_p99.append(float(rec["gfxP99Ms"]))

    jank_pct = (100.0 * gfx_janky / gfx_frames) if gfx_frames else 0.0
    return {
        "apkKb": apk_bytes / 1024.0,
        "startupMs": med(startups),
        "fmP50": med(fm_p50),
        "fmP90": med(fm_p90),
        "fmP99": med(fm_p99),
        "fmUi": med(fm_ui),
        "fmRt": med(fm_rt),
        "gfxP50": med(gfx_p50),
        "gfxP90": med(gfx_p90),
        "gfxP99": med(gfx_p99),
        "gfxJankPct": jank_pct,
        "gfxFrames": gfx_frames,
    }


def main():
    if len(sys.argv) < 2:
        print("Usage: summarize.py <results-dir>", file=sys.stderr)
        sys.exit(1)
    out_dir = Path(sys.argv[1])
    print("| Flavor | APK (KB) | Startup med (ms) | FM p50 / p90 / p99 (ms) | FM UI / RT p50 (ms) | gfxinfo p50 / p90 / p99 (ms) | gfxinfo jank |")
    print("|---|---:|---:|---:|---:|---:|---:|")
    for flavor in FLAVORS:
        p = out_dir / f"{flavor}.jsonl"
        if not p.is_file():
            continue
        s = summarize_flavor(p)
        print(
            f"| `{flavor}` | {s['apkKb']:.1f} | {s['startupMs']:.1f} | "
            f"{s['fmP50']:.2f} / {s['fmP90']:.2f} / {s['fmP99']:.2f} | "
            f"{s['fmUi']:.2f} / {s['fmRt']:.2f} | "
            f"{s['gfxP50']:.0f} / {s['gfxP90']:.0f} / {s['gfxP99']:.0f} | "
            f"{s['gfxJankPct']:.1f}% ({s['gfxFrames']} f) |"
        )


if __name__ == "__main__":
    main()
