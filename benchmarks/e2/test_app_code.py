#!/usr/bin/env python3
"""Unit tests for benchmarks/e2/app_code.py (stdlib unittest, run with python3 -I)."""

from __future__ import annotations

import importlib.util
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent


def _load_app_code():
    sys.dont_write_bytecode = True
    spec = importlib.util.spec_from_file_location("app_code", HERE / "app_code.py")
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.modules["app_code"] = module
    spec.loader.exec_module(module)
    return module


app_code = _load_app_code()


class AppCodeTests(unittest.TestCase):
    def test_excludes_r8_merged_framework_methods_in_screens_kt_and_components_kt(self) -> None:
        lines = [
            "P d 200\t200\t200000\te2.app",
            "C d 10\t10\t50000\te2.app.ScreensKt",
            "C d 2\t2\t2000\te2.app.ComponentsKt",
            "C d 2\t2\t1024\te2.app.ScreensKt$$ExternalSyntheticLambda0",
            "C d 2\t2\t1024\te2.app.ComponentsKt$$ExternalSyntheticLambda0",
            "C d 1\t1\t512\te2.app.ScreensKt$$ExternalSyntheticOutline0",
            "C d 2\t2\t381\te2.app.MainActivity",
            "C d 1\t1\t100\te2.app.MainActivity$Companion",
            # True app component/screen methods in ScreensKt and kotlin.ResultKt (Compose R8 merge)
            "M d 1\t1\t1024\te2.app.ScreensKt void Component0$default(java.lang.String,crow.ui.UiNodeScope)",
            "M d 1\t1\t512\te2.app.ScreensKt void Component1(int,crow.ui.UiNodeScope)",
            "M d 1\t1\t2048\te2.app.ScreensKt void Screen0(crow.signals.Signal)",
            "M d 1\t1\t512\te2.app.ScreensKt void ScreenAt(int,crow.signals.Signal)",
            "M d 1\t1\t1024\tkotlin.ResultKt void Component2(androidx.compose.runtime.Composer,int)",
            # R8-merged framework and stdlib methods inside e2.app.ScreensKt / ComponentsKt
            "M d 1\t1\t1252\te2.app.ScreensKt void flush()",
            "M d 1\t1\t173\te2.app.ScreensKt void trackRead(crow.signals.Source)",
            "M d 1\t1\t203\te2.app.ScreensKt void fuseClickable(crow.ui.node.LNode,crow.ui.UiEnv,kotlin.jvm.functions.Function0)",
            "M d 1\t1\t57\te2.app.ScreensKt int readIntProp(crow.signals.IntSlot,int)",
            "M d 1\t1\t280\te2.app.ScreensKt void Text$default(java.lang.String,crow.signals.Prop,crow.ui.UiNodeScope)",
            "M d 1\t1\t55\te2.app.ComponentsKt boolean areEqual(java.lang.Object,java.lang.Object)",
            # App synthetic classes (thunk tables, Prop.get() lambdas, outlines)
            "M d 1\t1\t1024\te2.app.ScreensKt$$ExternalSyntheticLambda0 int int(int)",
            "M d 1\t1\t512\te2.app.ComponentsKt$$ExternalSyntheticLambda0 java.lang.Object get()",
            "M d 1\t1\t512\te2.app.ScreensKt$$ExternalSyntheticOutline0 int m(int,int)",
            # MainActivity (excluded)
            "M d 1\t1\t300\te2.app.MainActivity void onCreate(android.os.Bundle)",
            "M d 1\t1\t81\te2.app.MainActivity$Companion void foo()",
            # Unmerged framework class
            "M d 1\t1\t600\tcrow.ui.node.LNode void measure(long)",
        ]

        size, count, app_classes = app_code.analyze(lines)

        # 5 app methods: Component0$default (1024) + Component1 (512) + Screen0 (2048) + ScreenAt (512) + Component2 (1024) = 5120 B
        self.assertEqual(count["components+screens"], 5)
        self.assertEqual(size["components+screens"], 5120)

        # 3 synthetic methods: 1024 + 512 + 512 = 2048 B
        self.assertEqual(count["app synthetics (lambdas, outlines)"], 3)
        self.assertEqual(size["app synthetics (lambdas, outlines)"], 2048)

        # 6 R8-merged framework methods in ScreensKt/ComponentsKt + 2 MainActivity + 1 LNode = 9 methods
        self.assertEqual(count["framework+stdlib"], 9)
        self.assertEqual(
            size["framework+stdlib"],
            1252 + 173 + 203 + 57 + 280 + 55 + 300 + 81 + 600,
        )

        # 5 app classes: ScreensKt, ComponentsKt, 2 lambdas, 1 outline (MainActivity & MainActivity$Companion excluded)
        self.assertEqual(app_classes, 5)

    def test_cli_output_format(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tsv = Path(tmp) / "dex.tsv"
            tsv.write_text(
                "\n".join(
                    [
                        "C d 2\t2\t3072\te2.app.ScreensKt",
                        "C d 1\t1\t1024\te2.app.ScreensKt$$ExternalSyntheticLambda0",
                        "M d 1\t1\t2048\te2.app.ScreensKt void Screen0(crow.signals.Signal)",
                        "M d 1\t1\t1024\te2.app.ScreensKt void flush()",
                        "M d 1\t1\t1024\te2.app.ScreensKt$$ExternalSyntheticLambda0 int int(int)",
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            proc = subprocess.run(
                [sys.executable, "-I", str(HERE / "app_code.py"), str(tsv)],
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.returncode, 0, msg=proc.stderr)
            self.assertIn("components+screens                        2.0 KB       1 methods", proc.stdout)
            self.assertIn("app synthetics (lambdas, outlines)        1.0 KB       1 methods", proc.stdout)
            self.assertIn("framework+stdlib                          1.0 KB       1 methods", proc.stdout)
            self.assertIn("app classes (e2.app)                        2", proc.stdout)
            self.assertIn("APP CODE TOTAL                            3.0 KB       2 methods", proc.stdout)


if __name__ == "__main__":
    unittest.main()
