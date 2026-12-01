#!/usr/bin/env python3
"""Unit tests for benchmarks/pokedex/summarize.py (stdlib unittest, run with python3 -I)."""

from __future__ import annotations

import importlib.util
import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parent.parent


def _load_summarize():
    sys.dont_write_bytecode = True
    spec = importlib.util.spec_from_file_location("summarize", HERE / "summarize.py")
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    # Register in sys.modules so @dataclass + from __future__ import annotations resolves cleanly.
    sys.modules["summarize"] = module
    spec.loader.exec_module(module)
    return module


summarize = _load_summarize()


class SummarizeTests(unittest.TestCase):
    def test_reproduces_committed_2026_11_21_pokedex_table_exactly(self) -> None:
        docs_dir = REPO_ROOT / "docs" / "benchmarks"
        files = [
            docs_dir / "pokedex-views-phone-sd695-2026-11-21.jsonl",
            docs_dir / "pokedex-compose-phone-sd695-2026-11-21.jsonl",
            docs_dir / "pokedex-photon-phone-sd695-2026-11-21.jsonl",
        ]
        file_map = summarize.resolve_inputs(files)
        self.assertEqual(set(file_map.keys()), {"views", "compose", "crow"})

        results = {app: summarize.parse_jsonl(app, p) for app, p in file_map.items()}
        for st in results.values():
            self.assertEqual(st.issues, [])

        actual = summarize.format_summary(results, label="Phone, medians")
        expected = "\n".join(
            [
                "| Phone, medians | Views | Compose | **Crow** | Crow / Compose |",
                "|---|---|---|---|---|",
                "| Cold start (TTID) | 1,825.5 ms | 499.5 ms | **402.5 ms** | **0.81×** |",
                "| Janky frames (all runs, ~5,200 frames each) | 2.05% (106) | 0.44% (23) | **0.27% (14)** | 0.61× |",
                "| Janky frames (per-run median) | 1.73% | 0.48% | **0.29%** | 0.60× |",
                "| Frame time p50 | 14 ms | 14 ms | **11 ms** | 0.79× |",
                "| Frame time p90 | 23 ms | 18 ms | **14 ms** | 0.78× |",
                "| Frame time p99 | 31 ms | 24 ms | **18 ms** | 0.75× |",
                "| Memory after scrolling (PSS) | 172.7 MB | 161.6 MB | **154.6 MB** | 0.96× |",
            ]
        )
        self.assertEqual(actual, expected)

    def test_reproduces_committed_2026_11_22_pokedex_table_and_flags_outliers(self) -> None:
        docs_dir = REPO_ROOT / "docs" / "benchmarks"
        files = [
            docs_dir / "pokedex-views-phone-sd695-2026-11-22.jsonl",
            docs_dir / "pokedex-compose-phone-sd695-2026-11-22.jsonl",
            docs_dir / "pokedex-photon-phone-sd695-2026-11-22.jsonl",
        ]
        file_map = summarize.resolve_inputs(files)
        self.assertEqual(set(file_map.keys()), {"views", "compose", "crow"})

        results = {app: summarize.parse_jsonl(app, p) for app, p in file_map.items()}
        for st in results.values():
            self.assertEqual(st.issues, [])

        actual = summarize.format_summary(results, label="Phone, medians")
        expected = "\n".join(
            [
                "| Phone, medians | Views | Compose | **Crow** | Crow / Compose |",
                "|---|---|---|---|---|",
                "| Cold start (TTID) | 1,817 ms | 479 ms | **364.5 ms** | **0.76×** |",
                "| Janky frames (all runs, ~5,100 frames each) | 3.56% (175) | 0.60% (31) | **1.55% (80)** | 2.58× |",
                "| Janky frames (per-run median) | 2.82% | 0.68% | **0.48%** | 0.71× |",
                "| Frame time p50 | 13 ms | 14 ms | **10 ms** | 0.71× |",
                "| Frame time p90 | 21 ms | 18 ms | **14 ms** | 0.78× |",
                "| Frame time p99 | 36 ms | 24 ms | **18 ms** | 0.75× |",
                "| Memory after scrolling (PSS) | 181.9 MB | 166.1 MB | **156.3 MB** | 0.94× |",
                "",
                "Outlier scroll runs (p50 differs from session median by >25%; kept in medians):",
                "- Views run 2: p50 21 ms vs median 13 ms (+61.5%), janky 7.56% (78/1,032)",
                "- Compose run 1: p50 25 ms vs median 14 ms (+78.6%), janky 0.96% (10/1,040)",
                "- Crow run 1: p50 22 ms vs median 10 ms (+120.0%), janky 4.14% (43/1,039)",
                "- Crow run 4: p50 13 ms vs median 10 ms (+30.0%), janky 2.32% (24/1,033)",
            ]
        )
        self.assertEqual(actual, expected)

    def test_single_session_directory_auto_discovery_matches_explicit_files(self) -> None:
        docs_dir = REPO_ROOT / "docs" / "benchmarks"
        files = [
            docs_dir / "pokedex-photon-phone-sd695-2026-11-21.jsonl",
            docs_dir / "pokedex-views-phone-sd695-2026-11-21.jsonl",
            docs_dir / "pokedex-compose-phone-sd695-2026-11-21.jsonl",
        ]
        file_map = summarize.resolve_inputs(files)
        self.assertEqual(file_map["views"], files[1])
        self.assertEqual(file_map["compose"], files[2])
        self.assertEqual(file_map["crow"], files[0])

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            for f in files:
                shutil.copy2(f, tmp_dir / f.name)
            dir_map = summarize.resolve_inputs([tmp_dir])
            self.assertEqual(set(dir_map.keys()), {"views", "compose", "crow"})

    def test_p50_outlier_threshold_is_strict_25_percent_and_includes_telemetry(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            # Median p50 = 12 ms. +/- 25% is 9.0 ms and 15.0 ms (not outliers);
            # 16 ms (+33.3%) and 8 ms (-33.3%) ARE outliers.
            (out / "crow.jsonl").write_text(
                "\n".join(
                    [
                        '{"package":"crow.pokedex","metric":"scroll","run":1,"frames":1000,"janky":4,"p50":12,"p90":14,"p95":15,"p99":18,"pssKb":150000,"refreshHz":120.0,"batteryTempC":31.5,"thermalStatus":0,"cpuGovernor":"schedutil"}',
                        '{"package":"crow.pokedex","metric":"scroll","run":2,"frames":1000,"janky":5,"p50":15,"p90":17,"p95":18,"p99":20,"pssKb":150000,"refreshHz":120.0,"batteryTempC":32.0,"thermalStatus":0,"cpuGovernor":"schedutil"}',
                        '{"package":"crow.pokedex","metric":"scroll","run":3,"frames":1000,"janky":3,"p50":9,"p90":13,"p95":14,"p99":16,"pssKb":150000,"refreshHz":120.0,"batteryTempC":32.2,"thermalStatus":0,"cpuGovernor":"schedutil"}',
                        '{"package":"crow.pokedex","metric":"scroll","run":4,"frames":1000,"janky":40,"p50":16,"p90":24,"p95":26,"p99":30,"pssKb":150000,"refreshHz":60.0,"batteryTempC":39.2,"thermalStatus":2,"cpuGovernor":null}',
                        '{"package":"crow.pokedex","metric":"scroll","run":5,"frames":1000,"janky":2,"p50":8,"p90":12,"p95":13,"p99":15,"pssKb":150000,"refreshHz":120.0,"batteryTempC":31.0,"thermalStatus":0,"cpuGovernor":"schedutil"}',
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            stats = summarize.parse_jsonl("crow", out / "crow.jsonl")
            self.assertEqual(stats.scroll_median("p50"), 12.0)
            outliers = stats.p50_outliers()
            self.assertEqual([r.run for r, _, _ in outliers], [4, 5])

            summary = summarize.format_summary({"crow": stats})
            self.assertIn(
                "- Crow run 4: p50 16 ms vs median 12 ms (+33.3%), janky 4.00% (40/1,000) "
                "[60.0 Hz, 39.2 °C, thermal 2 (moderate)]",
                summary,
            )
            self.assertIn(
                "- Crow run 5: p50 8 ms vs median 12 ms (-33.3%), janky 0.20% (2/1,000) "
                "[120.0 Hz, 31.0 °C, thermal 0 (none), gov schedutil]",
                summary,
            )
            self.assertIn(
                "- Crow: 60.0–120.0 Hz, battery 31.0–39.2 °C, thermal 0 (none)–2 (moderate), gov schedutil",
                summary,
            )

    def test_tolerates_and_reports_crashed_runs_from_measure_sh(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            (out / "views.jsonl").write_text(
                "\n".join(
                    [
                        '{"package":"com.skydoves.pokedex","metric":"ttid","run":1,"ms":1000}',
                        '{"package":"com.skydoves.pokedex","metric":"scroll","run":1,"frames":1000,"janky":20,"p50":14,"p90":22,"p95":25,"p99":30,"pssKb":170000}',
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            (out / "compose.jsonl").write_text(
                "\n".join(
                    [
                        '{"package":"com.skydoves.pokedex.compose","metric":"ttid","run":1,"ms":500}',
                        '{"package":"com.skydoves.pokedex.compose","metric":"ttid","run":2,"ms":}',
                        '{"package":"com.skydoves.pokedex.compose","metric":"scroll","run":1,"frames":1000,"janky":10,"p50":14,"p90":18,"p95":20,"p99":24,"pssKb":160000}',
                        # Completely crashed scroll run as measure.sh emits it (empty values)
                        '{"package":"com.skydoves.pokedex.compose","metric":"scroll","run":2,"frames":,"janky":,"p50":,"p90":,"p95":,"p99":,"pssKb":}',
                        # Partial crash: frames rendered, then died before meminfo
                        '{"package":"com.skydoves.pokedex.compose","metric":"scroll","run":3,"frames":200,"janky":50,"p50":30,"p90":40,"p95":45,"p99":50,"pssKb":}',
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            (out / "crow.jsonl").write_text(
                "\n".join(
                    [
                        '{"package":"crow.pokedex","metric":"ttid","run":1,"ms":400}',
                        '{"package":"crow.pokedex","metric":"scroll","run":1,"frames":1000,"janky":5,"p50":10,"p90":14,"p95":15,"p99":18,"pssKb":150000}',
                        # Zero-frame run (never drew)
                        '{"package":"crow.pokedex","metric":"scroll","run":2,"frames":0,"janky":0,"p50":0,"p90":0,"p95":0,"p99":0,"pssKb":150000}',
                        # Totally corrupt line
                        "not json at all",
                    ]
                )
                + "\n",
                encoding="utf-8",
            )

            file_map = summarize.resolve_inputs([out])
            results = {app: summarize.parse_jsonl(app, p) for app, p in file_map.items()}

            # Crashed runs must NOT contaminate medians or janky frame counts.
            self.assertEqual(results["compose"].ttid_median, 500.0)
            self.assertEqual(results["compose"].total_frames, 1000)
            self.assertEqual(results["compose"].total_janky, 10)
            self.assertEqual(results["compose"].scroll_median("p50"), 14.0)
            self.assertEqual(results["crow"].total_frames, 1000)
            self.assertEqual(results["crow"].total_janky, 5)

            summary = summarize.format_summary(results)
            self.assertIn("| Cold start (TTID) | 1,000 ms | 500 ms | **400 ms** | **0.80×** |", summary)
            self.assertIn("| Janky frames (per-run median) | 2.00% | 1.00% | **0.50%** | 0.50× |", summary)
            self.assertIn("Skipped/missing data (excluded from medians):", summary)
            self.assertIn("Compose (compose.jsonl): kept 1/2 TTID runs, 1/3 scroll runs", summary)
            self.assertIn("ttid run 2: missing or invalid ms", summary)
            self.assertIn("scroll run 2: missing/invalid frames, janky, p50, p90, p99, pssKb", summary)
            self.assertIn("scroll run 3: missing/invalid pssKb", summary)
            self.assertIn("Crow (crow.jsonl): kept 1/1 TTID runs, 1/2 scroll runs", summary)
            self.assertIn("scroll run 2: missing/invalid frames <= 0", summary)
            self.assertIn("line 4: malformed JSON", summary)

    def test_zero_compose_janky_and_all_runs_crashed_do_not_divide_by_zero(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            (out / "compose.jsonl").write_text(
                "\n".join(
                    [
                        '{"package":"com.skydoves.pokedex.compose","metric":"ttid","run":1,"ms":500}',
                        '{"package":"com.skydoves.pokedex.compose","metric":"scroll","run":1,"frames":1000,"janky":0,"p50":12,"p90":16,"p95":18,"p99":20,"pssKb":160000}',
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            (out / "crow.jsonl").write_text(
                "\n".join(
                    [
                        '{"package":"crow.pokedex","metric":"ttid","run":1,"ms":}',
                        '{"package":"crow.pokedex","metric":"scroll","run":1,"frames":1000,"janky":2,"p50":10,"p90":14,"p95":15,"p99":18,"pssKb":150000}',
                    ]
                )
                + "\n",
                encoding="utf-8",
            )

            file_map = summarize.resolve_inputs([out])
            results = {app: summarize.parse_jsonl(app, p) for app, p in file_map.items()}
            summary = summarize.format_summary(results)
            self.assertIn("| Cold start (TTID) | — | 500 ms | — | — |", summary)
            self.assertIn("| Janky frames (all runs, ~1,000 frames each) | — | 0.00% (0) | **0.20% (2)** | — |", summary)
            self.assertIn("| Janky frames (per-run median) | — | 0.00% | **0.20%** | — |", summary)
            self.assertIn("- Views: no input file", summary)

    def test_divergent_frame_counts_do_not_claim_equal_frames_each(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            (out / "views.jsonl").write_text(
                '{"package":"com.skydoves.pokedex","metric":"scroll","run":1,"frames":5000,"janky":50,"p50":14,"p90":22,"p95":25,"p99":30,"pssKb":170000}\n',
                encoding="utf-8",
            )
            (out / "compose.jsonl").write_text(
                '{"package":"com.skydoves.pokedex.compose","metric":"scroll","run":1,"frames":2000,"janky":10,"p50":14,"p90":18,"p95":20,"p99":24,"pssKb":160000}\n',
                encoding="utf-8",
            )
            (out / "crow.jsonl").write_text(
                '{"package":"crow.pokedex","metric":"scroll","run":1,"frames":5000,"janky":15,"p50":11,"p90":14,"p95":15,"p99":18,"pssKb":150000}\n',
                encoding="utf-8",
            )
            file_map = summarize.resolve_inputs([out])
            results = {app: summarize.parse_jsonl(app, p) for app, p in file_map.items()}
            summary = summarize.format_summary(results)
            self.assertIn("| Janky frames (all valid runs) |", summary)

    def test_rejects_booleans_negative_and_inconsistent_counts_and_empty_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            (out / "views.jsonl").write_text("", encoding="utf-8")
            (out / "compose.jsonl").write_text(
                "\n".join(
                    [
                        '{"package":"com.skydoves.pokedex.compose","metric":"ttid","run":1,"ms":true}',
                        '{"package":"com.skydoves.pokedex.compose","metric":"ttid","run":2,"ms":-5}',
                        '{"package":"com.skydoves.pokedex.compose","metric":"ttid","run":3,"ms":500}',
                        '{"package":"com.skydoves.pokedex.compose","metric":"scroll","run":1,"frames":100,"janky":120,"p50":10,"p90":15,"p99":20,"pssKb":150000}',
                        '{"package":"com.skydoves.pokedex.compose","metric":"scroll","run":2,"frames":100,"janky":5,"p50":10,"p90":15,"p99":20,"pssKb":0}',
                        '{"package":"com.skydoves.pokedex.compose","metric":"scroll","run":3,"frames":100,"janky":5,"p50":10,"p90":15,"p99":20,"pssKb":150000}',
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            (out / "crow.jsonl").write_text(
                "\n".join(
                    [
                        '{"package":"crow.pokedex","metric":"ttid","run":1,"ms":400}',
                        '{"package":"crow.pokedex","metric":"scroll","run":1,"frames":100,"janky":2,"p50":8,"p90":12,"p99":16,"pssKb":140000}',
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            file_map = summarize.resolve_inputs([out])
            results = {app: summarize.parse_jsonl(app, p) for app, p in file_map.items()}
            self.assertEqual(results["views"].issues, ["empty file"])
            self.assertEqual(results["compose"].ttid_median, 500.0)
            self.assertEqual(len(results["compose"].scroll_runs), 1)
            self.assertTrue(any("janky > frames" in i for i in results["compose"].issues))
            self.assertTrue(any("pssKb <= 0" in i for i in results["compose"].issues))

    def test_ambiguous_directory_returns_error(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            (out / "pokedex-crow-2026-11-20.jsonl").write_text("", encoding="utf-8")
            (out / "pokedex-crow-2026-11-21.jsonl").write_text("", encoding="utf-8")
            with self.assertRaises(ValueError):
                summarize.resolve_inputs([out])

    def test_null_json_values_from_fixed_measure_sh(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            lines = [
                '{"package":"crow.pokedex","metric":"ttid","run":1,"ms":410}',
                '{"package":"crow.pokedex","metric":"ttid","run":2,"ms":null}',
                '{"package":"crow.pokedex","metric":"scroll","run":1,"frames":1020,"janky":4,"p50":11,"p90":14,"p95":15,"p99":18,"pssKb":152000}',
                '{"package":"crow.pokedex","metric":"scroll","run":2,"frames":null,"janky":null,"p50":null,"p90":null,"p95":null,"p99":null,"pssKb":null}',
                '{"package":"crow.pokedex","metric":"scroll","run":3,"frames":300,"janky":12,"p50":15,"p90":20,"p95":22,"p99":28,"pssKb":null}',
            ]
            for line in lines:
                # Every line emitted by the fixed measure.sh must be strict valid JSON.
                self.assertIsInstance(json.loads(line), dict)

            crow_file = out / "crow.jsonl"
            crow_file.write_text("\n".join(lines) + "\n", encoding="utf-8")
            stats = summarize.parse_jsonl("crow", crow_file)
            self.assertEqual(stats.ttid_median, 410.0)
            self.assertEqual(stats.total_frames, 1020)
            self.assertEqual(stats.total_janky, 4)
            self.assertIn("ttid run 2: missing or invalid ms", stats.issues)
            self.assertIn(
                "scroll run 2: missing/invalid frames, janky, p50, p90, p99, pssKb",
                stats.issues,
            )
            self.assertIn("scroll run 3: missing/invalid pssKb", stats.issues)


class HarnessScriptTests(unittest.TestCase):
    def _make_mock_bin(self, tmp_dir: Path) -> tuple[Path, Path]:
        bin_dir = tmp_dir / "bin"
        bin_dir.mkdir()
        log_file = tmp_dir / "adb.log"
        state_dir = tmp_dir / "state"
        state_dir.mkdir()

        sleep_bin = bin_dir / "sleep"
        sleep_bin.write_text("#!/usr/bin/env bash\nexit 0\n", encoding="utf-8")
        sleep_bin.chmod(sleep_bin.stat().st_mode | stat.S_IXUSR)

        adb_bin = bin_dir / "adb"
        adb_bin.write_text(
            f"""#!/usr/bin/env python3
import os
import sys
from pathlib import Path

log_file = Path({str(log_file)!r})
state_dir = Path({str(state_dir)!r})
args = sys.argv[1:]
with log_file.open("a", encoding="utf-8") as fh:
    fh.write(" ".join(args) + "\\n")

if args == ["devices"]:
    mode = os.environ.get("MOCK_ADB_DEVICES", "single")
    sys.stdout.write("List of devices attached\\r\\n")
    if mode == "none":
        pass
    elif mode == "multi":
        sys.stdout.write("80005de64a22\\tdevice\\r\\nemulator-5554\\tdevice\\r\\n")
    else:
        sys.stdout.write("emulator-5554\\tdevice\\r\\n")
    sys.exit(0)

if len(args) < 2 or args[0] != "-s":
    sys.stderr.write(f"mock adb error: expected -s <serial>, got {{args!r}}\\n")
    sys.exit(99)

serial = args[1]
cmd = args[2:]

if cmd == ["get-state"]:
    sys.stdout.write("device\\r\\n")
    sys.exit(0)

if cmd[:2] == ["install", "-r"]:
    sys.stdout.write("Success\\r\\n")
    sys.exit(0)

if cmd[:2] == ["shell", "wm"] and cmd[2:] == ["size"]:
    sys.stdout.write("Physical size: 1080x2400\\r\\n")
    sys.exit(0)

if cmd[:3] == ["shell", "pm", "path"]:
    pkg = cmd[3]
    missing = os.environ.get("MOCK_MISSING_PKG", "")
    if pkg == missing:
        sys.exit(1)
    sys.stdout.write(f"package:/data/app/{{pkg}}/base.apk\\r\\n")
    sys.exit(0)

if cmd[:4] == ["shell", "cmd", "package", "compile"]:
    sys.stdout.write("Success\\r\\n")
    sys.exit(0)

if cmd[:3] == ["shell", "am", "force-stop"]:
    sys.exit(0)

if cmd[:3] == ["shell", "am", "start"]:
    count_file = state_dir / "am_start_count"
    n = int(count_file.read_text()) + 1 if count_file.exists() else 1
    count_file.write_text(str(n))
    if os.environ.get("MOCK_CRASH_SECOND") == "1" and n == 2:
        sys.stdout.write("Starting: Intent {{ ... }}\\r\\nStatus: ok\\r\\n")
    else:
        sys.stdout.write("Starting: Intent {{ ... }}\\r\\nTotalTime: 412\\r\\nWaitTime: 418\\r\\n")
    sys.exit(0)

if cmd[:3] == ["shell", "input", "swipe"]:
    sys.exit(0)

if cmd[:3] == ["shell", "dumpsys", "gfxinfo"]:
    if len(cmd) >= 5 and cmd[4] == "reset":
        sys.exit(0)
    count_file = state_dir / "gfx_count"
    n = int(count_file.read_text()) + 1 if count_file.exists() else 1
    count_file.write_text(str(n))
    if os.environ.get("MOCK_CRASH_SECOND") == "1" and n == 2:
        sys.stdout.write("No process found for: " + cmd[3] + "\\r\\n")
    else:
        sys.stdout.write(
            "Total frames rendered: 1040\\r\\n"
            "Janky frames: 4 (0.38%)\\r\\n"
            "50th percentile: 11ms\\r\\n"
            "90th percentile: 14ms\\r\\n"
            "95th percentile: 15ms\\r\\n"
            "99th percentile: 18ms\\r\\n"
        )
    sys.exit(0)

if cmd[:3] == ["shell", "dumpsys", "meminfo"]:
    count_file = state_dir / "mem_count"
    n = int(count_file.read_text()) + 1 if count_file.exists() else 1
    count_file.write_text(str(n))
    if os.environ.get("MOCK_CRASH_SECOND") == "1" and n == 2:
        sys.stdout.write("No process found for: " + cmd[3] + "\\r\\n")
    else:
        sys.stdout.write("        TOTAL PSS:   154575            TOTAL RSS:   210000\\r\\n")
    sys.exit(0)

if cmd[:3] == ["shell", "dumpsys", "display"]:
    disp_mode = os.environ.get("MOCK_DISPLAY_MODE", "android17")
    if disp_mode == "android17":
        sys.stdout.write(
            '  DisplayDeviceInfo{{"Built-in Screen": uniqueId="local:0", 1280 x 2856, '
            "modeId 1, renderFrameRate 60.000004, supportedModes [{{id=1, fps=60.000004}}]}}\\r\\n"
        )
    elif disp_mode == "android12_sf":
        sys.stdout.write(
            "    mActiveSfDisplayMode=DisplayMode{{id=0, width=1080, height=2400, "
            "peakRefreshRate=120.00001, vsyncRate=120.00001}}\\r\\n"
        )
    elif disp_mode == "android11_mode":
        sys.stdout.write(
            "    mActiveModeId=2\\r\\n"
            "      DisplayModeRecord{{mMode={{id=1, width=1080, height=2400, fps=120.00001}}}}\\r\\n"
            "      DisplayModeRecord{{mMode={{id=2, width=1080, height=2400, fps=90.00001}}}}\\r\\n"
        )
    sys.exit(0)

if cmd[:3] == ["shell", "dumpsys", "battery"]:
    if os.environ.get("MOCK_TELEMETRY_EMPTY") != "1":
        sys.stdout.write("Current Battery Service state:\\r\\n  level: 100\\r\\n  temperature: 250\\r\\n")
    sys.exit(0)

if cmd[:3] == ["shell", "dumpsys", "thermalservice"]:
    if os.environ.get("MOCK_TELEMETRY_EMPTY") != "1":
        sys.stdout.write("IsStatusOverride: false\\r\\nThermal Status: 0\\r\\n")
    sys.exit(0)

if cmd[:1] == ["shell"] and len(cmd) == 2 and "scaling_governor" in cmd[1]:
    gov_mode = os.environ.get("MOCK_CPU_GOV", "schedutil")
    if gov_mode == "schedutil":
        sys.stdout.write("schedutil\\r\\nschedutil\\r\\n")
    elif gov_mode == "multi":
        sys.stdout.write("schedutil\\r\\nperformance\\r\\nschedutil\\r\\n")
    elif gov_mode == "unreadable":
        pass
    sys.exit(0)

sys.exit(0)
""",
            encoding="utf-8",
        )
        adb_bin.chmod(adb_bin.stat().st_mode | stat.S_IXUSR)
        return bin_dir, log_file

    def test_measure_sh_refuses_zero_or_multiple_devices_without_serial(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            bin_dir, log_file = self._make_mock_bin(tmp_path)
            base_env = os.environ.copy()
            base_env["PATH"] = f"{bin_dir}:{base_env.get('PATH', '')}"
            base_env.pop("ANDROID_SERIAL", None)

            # 0 devices connected
            env_none = {**base_env, "MOCK_ADB_DEVICES": "none"}
            proc_none = subprocess.run(
                [str(HERE / "measure.sh"), "crow.pokedex", "crow.pokedex.MainActivity", "1", "1"],
                env=env_none,
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc_none.returncode, 1)
            self.assertIn("no adb device connected", proc_none.stderr)

            # 2 devices connected
            env_multi = {**base_env, "MOCK_ADB_DEVICES": "multi"}
            proc_multi = subprocess.run(
                [str(HERE / "measure.sh"), "crow.pokedex", "crow.pokedex.MainActivity", "1", "1"],
                env=env_multi,
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc_multi.returncode, 1)
            self.assertIn("multiple adb devices connected", proc_multi.stderr)
            self.assertIn("80005de64a22", proc_multi.stderr)
            self.assertIn("emulator-5554", proc_multi.stderr)
            # Only `adb devices` may have been called.
            calls = [c for c in log_file.read_text(encoding="utf-8").splitlines() if c]
            self.assertEqual(calls, ["devices", "devices"])

    def test_measure_sh_uses_serial_everywhere_and_writes_null_for_empty_metrics(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            bin_dir, log_file = self._make_mock_bin(tmp_path)
            env = os.environ.copy()
            env["PATH"] = f"{bin_dir}:{env.get('PATH', '')}"
            env.pop("ANDROID_SERIAL", None)
            env["MOCK_ADB_DEVICES"] = "single"
            env["MOCK_CRASH_SECOND"] = "1"

            proc = subprocess.run(
                [str(HERE / "measure.sh"), "crow.pokedex", "crow.pokedex.MainActivity", "2", "2"],
                env=env,
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.returncode, 0, msg=proc.stderr)

            calls = [c for c in log_file.read_text(encoding="utf-8").splitlines() if c]
            self.assertEqual(calls[0], "devices")
            for call in calls[1:]:
                self.assertTrue(
                    call.startswith("-s emulator-5554 "),
                    msg=f"adb call did not use -s emulator-5554: {call!r}",
                )

            out_lines = [line for line in proc.stdout.splitlines() if line]
            self.assertEqual(len(out_lines), 4)
            parsed = [json.loads(line) for line in out_lines]

            self.assertEqual(
                parsed[0],
                {
                    "package": "crow.pokedex",
                    "metric": "ttid",
                    "run": 1,
                    "ms": 412,
                    "refreshHz": 60.0,
                    "batteryTempC": 25.0,
                    "thermalStatus": 0,
                    "cpuGovernor": "schedutil",
                },
            )
            self.assertEqual(
                parsed[1],
                {
                    "package": "crow.pokedex",
                    "metric": "ttid",
                    "run": 2,
                    "ms": None,
                    "refreshHz": 60.0,
                    "batteryTempC": 25.0,
                    "thermalStatus": 0,
                    "cpuGovernor": "schedutil",
                },
            )
            self.assertEqual(
                parsed[2],
                {
                    "package": "crow.pokedex",
                    "metric": "scroll",
                    "run": 1,
                    "frames": 1040,
                    "janky": 4,
                    "p50": 11,
                    "p90": 14,
                    "p95": 15,
                    "p99": 18,
                    "pssKb": 154575,
                    "refreshHz": 60.0,
                    "batteryTempC": 25.0,
                    "thermalStatus": 0,
                    "cpuGovernor": "schedutil",
                },
            )
            self.assertEqual(
                parsed[3],
                {
                    "package": "crow.pokedex",
                    "metric": "scroll",
                    "run": 2,
                    "frames": None,
                    "janky": None,
                    "p50": None,
                    "p90": None,
                    "p95": None,
                    "p99": None,
                    "pssKb": None,
                    "refreshHz": 60.0,
                    "batteryTempC": 25.0,
                    "thermalStatus": 0,
                    "cpuGovernor": "schedutil",
                },
            )

    def test_measure_sh_telemetry_fallbacks_and_unreadable_governor(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            bin_dir, _ = self._make_mock_bin(tmp_path)
            base_env = os.environ.copy()
            base_env["PATH"] = f"{bin_dir}:{base_env.get('PATH', '')}"
            base_env["ANDROID_SERIAL"] = "emulator-5554"

            # Android 12 mActiveSfDisplayMode + multi-cluster governor
            proc_a12 = subprocess.run(
                [str(HERE / "measure.sh"), "crow.pokedex", "crow.pokedex.MainActivity", "0", "1"],
                env={**base_env, "MOCK_DISPLAY_MODE": "android12_sf", "MOCK_CPU_GOV": "multi"},
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc_a12.returncode, 0, msg=proc_a12.stderr)
            obj_a12 = json.loads(proc_a12.stdout.strip())
            self.assertEqual(obj_a12["refreshHz"], 120.0)
            self.assertEqual(obj_a12["cpuGovernor"], "schedutil,performance")

            # Android 11 mActiveModeId + unreadable governor + missing battery/thermal
            proc_a11 = subprocess.run(
                [str(HERE / "measure.sh"), "crow.pokedex", "crow.pokedex.MainActivity", "0", "1"],
                env={
                    **base_env,
                    "MOCK_DISPLAY_MODE": "android11_mode",
                    "MOCK_CPU_GOV": "unreadable",
                    "MOCK_TELEMETRY_EMPTY": "1",
                },
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc_a11.returncode, 0, msg=proc_a11.stderr)
            obj_a11 = json.loads(proc_a11.stdout.strip())
            self.assertEqual(obj_a11["refreshHz"], 90.0)
            self.assertIsNone(obj_a11["batteryTempC"])
            self.assertIsNone(obj_a11["thermalStatus"])
            self.assertIsNone(obj_a11["cpuGovernor"])

    def test_compare_sh_no_install_skips_install_and_verifies_packages(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            bin_dir, log_file = self._make_mock_bin(tmp_path)
            out_dir = tmp_path / "out"
            env = os.environ.copy()
            env["PATH"] = f"{bin_dir}:{env.get('PATH', '')}"
            env["ANDROID_SERIAL"] = "emulator-5554"
            # Point APK paths at non-existent files to verify --no-install does not need local APKs.
            env["VIEWS_APK"] = str(tmp_path / "missing-views.apk")
            env["COMPOSE_APK"] = str(tmp_path / "missing-compose.apk")
            env["CROW_APK"] = str(tmp_path / "missing-crow.apk")

            proc = subprocess.run(
                [str(HERE / "compare.sh"), "--no-install", str(out_dir), "1", "1"],
                env=env,
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.returncode, 0, msg=proc.stderr)
            self.assertIn("| Medians | Views | Compose | **Crow** | Crow / Compose |", proc.stdout)

            calls = [c for c in log_file.read_text(encoding="utf-8").splitlines() if c]
            self.assertFalse(any("install" in c for c in calls))
            self.assertIn("-s emulator-5554 shell pm path com.skydoves.pokedex", calls)
            self.assertIn("-s emulator-5554 shell pm path com.skydoves.pokedex.compose", calls)
            self.assertIn("-s emulator-5554 shell pm path crow.pokedex", calls)

            # When a package is not installed, --no-install must fail early.
            env_missing = {**env, "MOCK_MISSING_PKG": "com.skydoves.pokedex.compose"}
            proc_missing = subprocess.run(
                [str(HERE / "compare.sh"), "--no-install", str(out_dir), "1", "1"],
                env=env_missing,
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc_missing.returncode, 1)
            self.assertIn(
                "--no-install specified, but compose (com.skydoves.pokedex.compose) is not installed on emulator-5554",
                proc_missing.stderr,
            )


if __name__ == "__main__":
    unittest.main()
