#!/usr/bin/env python3
"""
Summarize Pokédex comparison JSONL logs into the markdown table in docs/benchmarks/POKEDEX.md.

Usage:
    python3 -I benchmarks/pokedex/summarize.py [--label LABEL] <out-dir>
    python3 -I benchmarks/pokedex/summarize.py [--label LABEL] <file1.jsonl> [file2.jsonl ...]

Input layout:
    - A directory containing views.jsonl, compose.jsonl and/or crow.jsonl (written by compare.sh),
      or a directory containing a single pokedex-<app>*.jsonl file per app (such as docs/benchmarks).
    - Or explicit .jsonl file paths; each file's app is detected from its "package" field (falling
      back to its filename).

Runs with missing or invalid fields (for example, a crashed scroll run where measure.sh emitted
empty JSON values or zero frames) are excluded from the medians and frame totals, and reported
below the table. Scroll runs whose p50 differs from the session median by more than 25% are
flagged below the table (along with their per-run telemetry when present).
"""

from __future__ import annotations

import argparse
import json
import math
import re
import statistics
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

APP_ORDER = ("views", "compose", "crow")
APP_DISPLAY = {"views": "Views", "compose": "Compose", "crow": "Crow"}
PACKAGE_TO_APP = {
    "com.skydoves.pokedex": "views",
    "com.skydoves.pokedex.compose": "compose",
    "crow.pokedex": "crow",
    # Legacy package ID recorded in historical docs/benchmarks/pokedex-photon-*.jsonl files.
    "crow.pokedex": "crow",
}

P50_OUTLIER_THRESHOLD = 0.25

_THERMAL_STATUS_NAMES = {
    0: "none",
    1: "light",
    2: "moderate",
    3: "severe",
    4: "critical",
    5: "emergency",
    6: "shutdown",
}

# measure.sh interpolates shell variables directly into JSON, so a crashed run produces
# empty values like `"frames":,` or `"pssKb":}`. We normalize those to `null` only after
# strict json.loads fails, so valid JSON strings are never altered.
_EMPTY_JSON_VALUE = re.compile(r'("[^"]+"\s*:\s*)(?=[,}])')

_SCROLL_FIELDS = ("frames", "janky", "p50", "p90", "p99", "pssKb")
_SCROLL_ATTRS = {
    "frames": "frames",
    "janky": "janky",
    "p50": "p50",
    "p90": "p90",
    "p99": "p99",
    "pssKb": "pss_kb",
}


@dataclass
class ScrollRun:
    run: int | str
    frames: int
    janky: int
    p50: float
    p90: float
    p99: float
    pss_kb: float
    refresh_hz: float | None = None
    battery_temp_c: float | None = None
    thermal_status: int | None = None
    cpu_governor: str | None = None

    @property
    def janky_pct(self) -> float:
        return 100.0 * self.janky / self.frames

    @property
    def has_telemetry(self) -> bool:
        return (
            self.refresh_hz is not None
            or self.battery_temp_c is not None
            or self.thermal_status is not None
            or self.cpu_governor is not None
        )


@dataclass
class AppStats:
    app: str
    path: Path
    ttid_total: int = 0
    ttid_ms: list[float] = field(default_factory=list)
    scroll_total: int = 0
    scroll_runs: list[ScrollRun] = field(default_factory=list)
    issues: list[str] = field(default_factory=list)

    @property
    def ttid_median(self) -> float | None:
        return statistics.median(self.ttid_ms) if self.ttid_ms else None

    @property
    def total_frames(self) -> int | None:
        return sum(r.frames for r in self.scroll_runs) if self.scroll_runs else None

    @property
    def total_janky(self) -> int | None:
        return sum(r.janky for r in self.scroll_runs) if self.scroll_runs else None

    @property
    def janky_pct(self) -> float | None:
        frames = self.total_frames
        janky = self.total_janky
        if not frames or janky is None:
            return None
        return 100.0 * janky / frames

    @property
    def median_janky_pct(self) -> float | None:
        if not self.scroll_runs:
            return None
        return statistics.median(r.janky_pct for r in self.scroll_runs)

    def scroll_median(self, key: str) -> float | None:
        if not self.scroll_runs:
            return None
        attr = _SCROLL_ATTRS[key]
        return float(statistics.median(getattr(r, attr) for r in self.scroll_runs))

    @property
    def pss_mb(self) -> float | None:
        kb = self.scroll_median("pssKb")
        # POKEDEX.md reports decimal MB (total PSS KB / 1,000).
        return kb / 1000.0 if kb is not None else None

    def p50_outliers(self) -> list[tuple[ScrollRun, float, float]]:
        """Return (run, session_median_p50, rel_delta) for runs whose p50 differs by > 25%."""
        med = self.scroll_median("p50")
        if med is None or med <= 0:
            return []
        out: list[tuple[ScrollRun, float, float]] = []
        for r in self.scroll_runs:
            if abs(r.p50 - med) > P50_OUTLIER_THRESHOLD * med:
                out.append((r, med, (r.p50 - med) / med))
        return out


def _is_number(value: Any) -> bool:
    return (
        isinstance(value, (int, float))
        and not isinstance(value, bool)
        and math.isfinite(value)
    )


def _parse_json_line(line: str) -> dict[str, Any] | None:
    try:
        parsed = json.loads(line)
    except json.JSONDecodeError:
        normalized = _EMPTY_JSON_VALUE.sub(r"\1null", line)
        try:
            parsed = json.loads(normalized)
        except json.JSONDecodeError:
            return None
    return parsed if isinstance(parsed, dict) else None


def _detect_app_from_name(path: Path) -> str | None:
    name = path.stem.lower()
    for app in APP_ORDER:
        if re.search(rf"(?:^|[^a-z]){app}(?:$|[^a-z])", name):
            return app
    if re.search(r"(?:^|[^a-z])photon(?:$|[^a-z])", name):
        return "crow"
    return None


def _detect_app(path: Path) -> str | None:
    try:
        with path.open(encoding="utf-8") as fh:
            for raw in fh:
                line = raw.strip()
                if not line:
                    continue
                obj = _parse_json_line(line)
                if obj is None:
                    continue
                pkg = obj.get("package")
                if isinstance(pkg, str) and pkg in PACKAGE_TO_APP:
                    return PACKAGE_TO_APP[pkg]
    except OSError:
        return None
    return _detect_app_from_name(path)


def parse_jsonl(app: str, path: Path) -> AppStats:
    stats = AppStats(app=app, path=path)
    saw_any_line = False
    with path.open(encoding="utf-8") as fh:
        for lineno, raw in enumerate(fh, start=1):
            line = raw.strip()
            if not line:
                continue
            saw_any_line = True
            obj = _parse_json_line(line)
            if obj is None:
                stats.issues.append(f"line {lineno}: malformed JSON")
                continue

            metric = obj.get("metric")
            run_id = obj.get("run", f"line {lineno}")

            if metric == "ttid":
                stats.ttid_total += 1
                ms = obj.get("ms")
                if _is_number(ms) and ms > 0:
                    stats.ttid_ms.append(float(ms))
                else:
                    stats.issues.append(f"ttid run {run_id}: missing or invalid ms")
            elif metric == "scroll":
                stats.scroll_total += 1
                problems: list[str] = []
                values: dict[str, float] = {}
                for key in _SCROLL_FIELDS:
                    val = obj.get(key)
                    if not _is_number(val):
                        problems.append(key)
                    else:
                        values[key] = float(val)
                if not problems:
                    if values["frames"] <= 0:
                        problems.append("frames <= 0")
                    if values["janky"] < 0:
                        problems.append("janky < 0")
                    elif values["frames"] > 0 and values["janky"] > values["frames"]:
                        problems.append("janky > frames")
                    for key in ("p50", "p90", "p99"):
                        if values[key] < 0:
                            problems.append(f"{key} < 0")
                    if values["pssKb"] <= 0:
                        problems.append("pssKb <= 0")
                if problems:
                    stats.issues.append(
                        f"scroll run {run_id}: missing/invalid {', '.join(problems)}"
                    )
                else:
                    raw_hz = obj.get("refreshHz")
                    refresh_hz = (
                        float(raw_hz) if _is_number(raw_hz) and raw_hz > 0 else None
                    )
                    raw_temp = obj.get("batteryTempC")
                    battery_temp_c = float(raw_temp) if _is_number(raw_temp) else None
                    raw_thermal = obj.get("thermalStatus")
                    thermal_status = (
                        int(raw_thermal)
                        if _is_number(raw_thermal)
                        and raw_thermal == int(raw_thermal)
                        and raw_thermal >= 0
                        else None
                    )
                    raw_gov = obj.get("cpuGovernor")
                    cpu_governor = (
                        raw_gov.strip()
                        if isinstance(raw_gov, str) and raw_gov.strip()
                        else None
                    )
                    stats.scroll_runs.append(
                        ScrollRun(
                            run=run_id,
                            frames=int(values["frames"]),
                            janky=int(values["janky"]),
                            p50=values["p50"],
                            p90=values["p90"],
                            p99=values["p99"],
                            pss_kb=values["pssKb"],
                            refresh_hz=refresh_hz,
                            battery_temp_c=battery_temp_c,
                            thermal_status=thermal_status,
                            cpu_governor=cpu_governor,
                        )
                    )
            else:
                stats.issues.append(f"line {lineno}: unknown metric {metric!r}")

    if not saw_any_line:
        stats.issues.append("empty file")
    return stats


def resolve_inputs(paths: list[Path]) -> dict[str, Path]:
    if len(paths) == 1 and paths[0].is_dir():
        directory = paths[0]
        resolved: dict[str, Path] = {}
        for app in APP_ORDER:
            direct = directory / f"{app}.jsonl"
            if direct.is_file():
                resolved[app] = direct
        if resolved:
            return resolved

        for app in APP_ORDER:
            matches = sorted(directory.glob(f"pokedex-{app}*.jsonl"))
            if not matches and app == "crow":
                matches = sorted(directory.glob("pokedex-photon*.jsonl"))
            if len(matches) == 1:
                resolved[app] = matches[0]
            elif len(matches) > 1:
                names = ", ".join(m.name for m in matches)
                raise ValueError(
                    f"multiple files for {app} in {directory}: {names}; pass explicit file paths"
                )
        if not resolved:
            raise ValueError(
                f"no views.jsonl/compose.jsonl/crow.jsonl (or pokedex-<app>*.jsonl) in {directory}"
            )
        return resolved

    resolved = {}
    for p in paths:
        if not p.is_file():
            raise ValueError(f"input file not found: {p}")
        app = _detect_app(p)
        if app is None:
            raise ValueError(f"could not determine app (views/compose/crow) for {p}")
        if app in resolved:
            raise ValueError(f"duplicate input for {app}: {resolved[app]} and {p}")
        resolved[app] = p
    return resolved


def _fmt_ms(value: float | None) -> str:
    if value is None:
        return "—"
    if value == int(value):
        return f"{int(value):,} ms"
    return f"{value:,.1f} ms"


def _fmt_janky(stats: AppStats | None) -> str:
    if stats is None or stats.janky_pct is None or stats.total_janky is None:
        return "—"
    return f"{stats.janky_pct:.2f}% ({stats.total_janky:,})"


def _fmt_pct(value: float | None) -> str:
    if value is None:
        return "—"
    return f"{value:.2f}%"


def _fmt_mb(value: float | None) -> str:
    if value is None:
        return "—"
    return f"{value:.1f} MB"


def _fmt_ratio(crow_val: float | None, compose_val: float | None) -> str:
    if crow_val is None or compose_val is None or compose_val == 0:
        return "—"
    return f"{crow_val / compose_val:.2f}×"


def _bold(text: str) -> str:
    return text if text == "—" else f"**{text}**"


def _fmt_thermal_status(status: int) -> str:
    name = _THERMAL_STATUS_NAMES.get(status)
    return f"{status} ({name})" if name is not None else str(status)


def _fmt_run_telemetry(run: ScrollRun) -> str:
    parts: list[str] = []
    if run.refresh_hz is not None:
        parts.append(f"{run.refresh_hz:.1f} Hz")
    if run.battery_temp_c is not None:
        parts.append(f"{run.battery_temp_c:.1f} °C")
    if run.thermal_status is not None:
        parts.append(f"thermal {_fmt_thermal_status(run.thermal_status)}")
    if run.cpu_governor is not None:
        parts.append(f"gov {run.cpu_governor}")
    return f" [{', '.join(parts)}]" if parts else ""


def _fmt_app_telemetry(stats: AppStats) -> str | None:
    if not any(r.has_telemetry for r in stats.scroll_runs):
        return None
    parts: list[str] = []
    hz_vals = [r.refresh_hz for r in stats.scroll_runs if r.refresh_hz is not None]
    if hz_vals:
        lo, hi = min(hz_vals), max(hz_vals)
        parts.append(f"{lo:.1f} Hz" if lo == hi else f"{lo:.1f}–{hi:.1f} Hz")
    temp_vals = [
        r.battery_temp_c for r in stats.scroll_runs if r.battery_temp_c is not None
    ]
    if temp_vals:
        lo, hi = min(temp_vals), max(temp_vals)
        parts.append(
            f"battery {lo:.1f} °C"
            if lo == hi
            else f"battery {lo:.1f}–{hi:.1f} °C"
        )
    thermal_vals = [
        r.thermal_status for r in stats.scroll_runs if r.thermal_status is not None
    ]
    if thermal_vals:
        lo, hi = min(thermal_vals), max(thermal_vals)
        parts.append(
            f"thermal {_fmt_thermal_status(lo)}"
            if lo == hi
            else f"thermal {_fmt_thermal_status(lo)}–{_fmt_thermal_status(hi)}"
        )
    gov_vals: list[str] = []
    for r in stats.scroll_runs:
        if r.cpu_governor is not None and r.cpu_governor not in gov_vals:
            gov_vals.append(r.cpu_governor)
    if gov_vals:
        parts.append(f"gov {', '.join(gov_vals)}")
    else:
        parts.append("gov n/a")
    return ", ".join(parts)


def _janky_row_label(results: dict[str, AppStats]) -> str:
    frame_totals = [
        results[app].total_frames
        for app in APP_ORDER
        if app in results and results[app].total_frames is not None
    ]
    if not frame_totals:
        return "Janky frames"
    mean = sum(frame_totals) / len(frame_totals)
    if len(frame_totals) >= 2 and (max(frame_totals) - min(frame_totals)) <= 0.15 * mean:
        if mean >= 1000:
            approx = int(round(mean, -2))
        elif mean >= 100:
            approx = int(round(mean, -1))
        else:
            approx = int(round(mean))
        return f"Janky frames (all runs, ~{approx:,} frames each)"
    return "Janky frames (all valid runs)"


def format_summary(results: dict[str, AppStats], label: str = "Medians") -> str:
    views = results.get("views")
    compose = results.get("compose")
    crow = results.get("crow")

    rows = [
        (
            "Cold start (TTID)",
            _fmt_ms(views.ttid_median if views else None),
            _fmt_ms(compose.ttid_median if compose else None),
            _bold(_fmt_ms(crow.ttid_median if crow else None)),
            _bold(
                _fmt_ratio(
                    crow.ttid_median if crow else None,
                    compose.ttid_median if compose else None,
                )
            ),
        ),
        (
            _janky_row_label(results),
            _fmt_janky(views),
            _fmt_janky(compose),
            _bold(_fmt_janky(crow)),
            _fmt_ratio(
                crow.janky_pct if crow else None,
                compose.janky_pct if compose else None,
            ),
        ),
        (
            "Janky frames (per-run median)",
            _fmt_pct(views.median_janky_pct if views else None),
            _fmt_pct(compose.median_janky_pct if compose else None),
            _bold(_fmt_pct(crow.median_janky_pct if crow else None)),
            _fmt_ratio(
                crow.median_janky_pct if crow else None,
                compose.median_janky_pct if compose else None,
            ),
        ),
        (
            "Frame time p50",
            _fmt_ms(views.scroll_median("p50") if views else None),
            _fmt_ms(compose.scroll_median("p50") if compose else None),
            _bold(_fmt_ms(crow.scroll_median("p50") if crow else None)),
            _fmt_ratio(
                crow.scroll_median("p50") if crow else None,
                compose.scroll_median("p50") if compose else None,
            ),
        ),
        (
            "Frame time p90",
            _fmt_ms(views.scroll_median("p90") if views else None),
            _fmt_ms(compose.scroll_median("p90") if compose else None),
            _bold(_fmt_ms(crow.scroll_median("p90") if crow else None)),
            _fmt_ratio(
                crow.scroll_median("p90") if crow else None,
                compose.scroll_median("p90") if compose else None,
            ),
        ),
        (
            "Frame time p99",
            _fmt_ms(views.scroll_median("p99") if views else None),
            _fmt_ms(compose.scroll_median("p99") if compose else None),
            _bold(_fmt_ms(crow.scroll_median("p99") if crow else None)),
            _fmt_ratio(
                crow.scroll_median("p99") if crow else None,
                compose.scroll_median("p99") if compose else None,
            ),
        ),
        (
            "Memory after scrolling (PSS)",
            _fmt_mb(views.pss_mb if views else None),
            _fmt_mb(compose.pss_mb if compose else None),
            _bold(_fmt_mb(crow.pss_mb if crow else None)),
            _fmt_ratio(
                crow.scroll_median("pssKb") if crow else None,
                compose.scroll_median("pssKb") if compose else None,
            ),
        ),
    ]

    lines = [
        f"| {label} | Views | Compose | **Crow** | Crow / Compose |",
        "|---|---|---|---|---|",
    ]
    for metric_label, v_cell, c_cell, p_cell, r_cell in rows:
        lines.append(f"| {metric_label} | {v_cell} | {c_cell} | {p_cell} | {r_cell} |")

    outliers: list[str] = []
    for app in APP_ORDER:
        if app not in results:
            continue
        display = APP_DISPLAY[app]
        for run, med, rel in results[app].p50_outliers():
            outliers.append(
                f"- {display} run {run.run}: p50 {_fmt_ms(run.p50)} vs median {_fmt_ms(med)} "
                f"({rel * 100:+.1f}%), janky {run.janky_pct:.2f}% ({run.janky:,}/{run.frames:,})"
                f"{_fmt_run_telemetry(run)}"
            )

    if outliers:
        lines.append("")
        lines.append(
            "Outlier scroll runs (p50 differs from session median by >25%; kept in medians):"
        )
        lines.extend(outliers)

    telemetry_lines: list[str] = []
    for app in APP_ORDER:
        if app not in results:
            continue
        summary_line = _fmt_app_telemetry(results[app])
        if summary_line is not None:
            telemetry_lines.append(f"- {APP_DISPLAY[app]}: {summary_line}")

    if telemetry_lines:
        lines.append("")
        lines.append("Telemetry (scroll runs):")
        lines.extend(telemetry_lines)

    warnings: list[str] = []
    for app in APP_ORDER:
        display = APP_DISPLAY[app]
        if app not in results:
            warnings.append(f"- {display}: no input file")
            continue
        st = results[app]
        if st.issues:
            counts = (
                f"kept {len(st.ttid_ms)}/{st.ttid_total} TTID runs, "
                f"{len(st.scroll_runs)}/{st.scroll_total} scroll runs"
            )
            warnings.append(f"- {display} ({st.path.name}): {counts}")
            for issue in st.issues:
                warnings.append(f"  - {issue}")

    if warnings:
        lines.append("")
        lines.append("Skipped/missing data (excluded from medians):")
        lines.extend(warnings)

    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Summarize Pokédex comparison JSONL files into a markdown table."
    )
    parser.add_argument(
        "--label",
        default="Medians",
        help="Header text for the first column (default: %(default)s).",
    )
    parser.add_argument(
        "inputs",
        nargs="+",
        type=Path,
        help="Output directory from compare.sh, or explicit .jsonl files.",
    )
    args = parser.parse_args(argv)

    try:
        file_map = resolve_inputs(args.inputs)
    except ValueError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2

    results = {app: parse_jsonl(app, path) for app, path in file_map.items()}
    print(format_summary(results, label=args.label))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
