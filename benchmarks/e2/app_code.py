#!/usr/bin/env python3
"""
App-code size of an E2 APK built with the `measure` build type (R8 on, names kept).

R8 merges classes freely: it moved Compose's top-level app functions into kotlin.ResultKt, and
in Crow it merged framework/stdlib static helpers into e2.app.ScreensKt. App code is therefore
identified by what it is, wherever R8 put it:
  - methods named Component<N>, Screen<N>, or ScreenAt (and their $default variants) anywhere;
  - methods of e2.app synthetic classes (lambdas, outlines), excluding MainActivity and non-app
    methods merged by R8 into the top-level e2.app.ScreensKt / e2.app.ComponentsKt facades.

Usage: app_code.py <apkanalyzer dex packages --defined-only output>
"""

from __future__ import annotations

import re
import sys
from collections.abc import Iterable

APP_METHOD = re.compile(r"\s(Component\d+|Screen\d+|ScreenAt)(\$default)?\(")
# Top-level generated file facades only declare Component*, Screen*, and ScreenAt; any other
# method R8 places in them is horizontally merged framework/stdlib code.
TOP_LEVEL_FACADES = frozenset({"e2.app.ScreensKt", "e2.app.ComponentsKt"})


def analyze(lines: Iterable[str]) -> tuple[dict[str, int], dict[str, int], int]:
    size = {
        "components+screens": 0,
        "app synthetics (lambdas, outlines)": 0,
        "framework+stdlib": 0,
    }
    count = dict.fromkeys(size, 0)
    app_classes = 0
    for line in lines:
        stripped = line.rstrip("\n")
        if stripped.startswith("C d"):
            cls = stripped.split("\t")[-1]
            if cls.startswith("e2.app.") and not cls.startswith("e2.app.MainActivity"):
                app_classes += 1
        parts = stripped.split("\t")
        if not parts[0].startswith("M d"):
            continue
        sig, bytes_ = parts[-1], int(parts[-2])
        owner = sig.split(" ", 1)[0]
        if APP_METHOD.search(sig):
            key = "components+screens"
        elif (
            owner.startswith("e2.app.")
            and not owner.startswith("e2.app.MainActivity")
            and owner not in TOP_LEVEL_FACADES
        ):
            key = "app synthetics (lambdas, outlines)"
        else:
            key = "framework+stdlib"
        size[key] += bytes_
        count[key] += 1
    return size, count, app_classes


def format_report(size: dict[str, int], count: dict[str, int], app_classes: int) -> str:
    out: list[str] = []
    for k in size:
        out.append(f"  {k:36s} {size[k] / 1024:8.1f} KB  {count[k]:6d} methods")
    app = size["components+screens"] + size["app synthetics (lambdas, outlines)"]
    app_methods = count["components+screens"] + count["app synthetics (lambdas, outlines)"]
    out.append(f"  {'app classes (e2.app)':36s} {app_classes:8d}")
    out.append(
        f"  {'APP CODE TOTAL':36s} {app / 1024:8.1f} KB  {app_methods:6d} methods"
    )
    return "\n".join(out)


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if len(args) != 1:
        print(
            "Usage: app_code.py <apkanalyzer dex packages --defined-only output>",
            file=sys.stderr,
        )
        return 2
    with open(args[0], encoding="utf-8") as fh:
        size, count, app_classes = analyze(fh)
    print(format_report(size, count, app_classes))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
