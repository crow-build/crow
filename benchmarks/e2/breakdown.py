#!/usr/bin/env python3
"""
Detailed DEX code-size breakdown for E2 APKs (Crow or Compose, `measure` or `release`).

Uses `apkanalyzer dex packages --defined-only` for package/class/method attribution and
(optionally, with `--disassemble`) `dexdump -d` to break down Crow's `Screen*` and thunk-table
instruction bytes.

Usage:
    python3 benchmarks/e2/breakdown.py <apk> [--disassemble]
"""
import glob
import os
import re
import subprocess
import sys
import tempfile
import zipfile
from collections import defaultdict


def find_sdk_tool(rel_glob):
    android_home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not android_home:
        raise SystemExit("ANDROID_HOME (or ANDROID_SDK_ROOT) is not set")
    matches = sorted(glob.glob(os.path.join(android_home, rel_glob)))
    if not matches:
        raise SystemExit(f"Could not find {rel_glob} under {android_home}")
    return matches[-1]


def parse_apkanalyzer(tsv_text):
    classes = []
    methods = []
    fields = []
    for line in tsv_text.splitlines():
        parts = line.split("\t")
        if len(parts) < 4:
            continue
        col0 = parts[0].split()
        if len(col0) < 3:
            continue
        kind = col0[0]
        defined = int(col0[2])
        size = int(parts[2])
        name = parts[3]
        if kind == "C":
            classes.append((size, defined, name))
        elif kind == "M":
            methods.append((size, name))
        elif kind == "F":
            fields.append((size, name))
    return classes, methods, fields


def print_apk_summary(apk):
    apk_size = os.path.getsize(apk)
    with zipfile.ZipFile(apk) as z:
        dex = z.getinfo("classes.dex")
        print(f"APK: {apk}")
        print(f"  APK size:            {apk_size:9d} B ({apk_size / 1024:6.1f} KB)")
        print(f"  classes.dex (raw):   {dex.file_size:9d} B ({dex.file_size / 1024:6.1f} KB)")
        print(f"  classes.dex (zip):   {dex.compress_size:9d} B ({dex.compress_size / 1024:6.1f} KB)")


def print_packages(classes, methods, fields, limit=15):
    by_pkg = defaultdict(lambda: [0, 0, 0])
    for sz, mcnt, cls in classes:
        pkg = cls.rsplit(".", 1)[0] if "." in cls else "<default>"
        by_pkg[pkg][0] += sz
        by_pkg[pkg][1] += mcnt
        by_pkg[pkg][2] += 1
    print(f"\nPackages (top {limit} by class-level bytes):")
    for pkg, (sz, mcnt, ccnt) in sorted(by_pkg.items(), key=lambda x: -x[1][0])[:limit]:
        print(f"  {pkg:46s} {sz / 1024:7.1f} KB  {mcnt:5d} methods  {ccnt:4d} classes")
    print(
        f"  {'TOTAL':46s} {sum(c[0] for c in classes) / 1024:7.1f} KB"
        f"  {len(methods):5d} methods  {len(classes):4d} classes  {len(fields):5d} fields"
    )


def print_app_roles(classes, methods):
    # Identify classes that hold thunk table methods (ref/int/float/boolean/long)
    cls_mnames = defaultdict(set)
    for _, sig in methods:
        owner, rest = sig.split(" ", 1)
        if owner.startswith("e2.app."):
            mname = rest.split("(", 1)[0].split()[-1]
            cls_mnames[owner].add(mname)

    thunk_classes = {
        c for c, ms in cls_mnames.items()
        if ms & {"boolean", "long", "float", "int", "ref"}
    }
    prop_get_classes = {c for c, ms in cls_mnames.items() if "get" in ms}
    is_crow = bool(thunk_classes) or any("crow." in s for _, s in methods)
    cls_sigs = defaultdict(list)
    for _, sig in methods:
        owner = sig.split(" ", 1)[0]
        if owner.startswith("e2.app."):
            cls_sigs[owner].append(sig)
    app_method_re = re.compile(r"\s(Component\d+|Screen\d+|ScreenAt)(\$default)?\(")

    roles = defaultdict(lambda: {"bytes": 0, "methods": 0, "classes": set()})
    merged_fw = []

    for sz, sig in methods:
        owner, rest = sig.split(" ", 1)
        mname = rest.split("(", 1)[0].split()[-1]
        m = app_method_re.search(sig)
        if m:
            base, is_def = m.group(1), m.group(2) is not None
            if base.startswith("Component"):
                cat = "Component*$default bodies" if is_def else "Component* bodies"
            elif base == "ScreenAt":
                cat = "ScreenAt"
            else:
                cat = "Screen* bodies"
        elif owner.startswith("e2.app.MainActivity"):
            cat = "MainActivity (excluded by app_code.py)"
        elif not owner.startswith("e2.app."):
            continue
        elif owner == "e2.app.ScreensKt":
            cat = "R8-merged framework methods in ScreensKt (!)"
            merged_fw.append((sz, rest))
        elif "ExternalSyntheticOutline" in owner:
            cat = "R8 ExternalSyntheticOutline"
        elif not is_crow:
            if any("invoke(java.lang.Object,java.lang.Object)" in s for s in cls_sigs[owner]):
                cat = "Component restart lambdas (invoke(Composer, Int))"
            elif any("invoke()" in s for s in cls_sigs[owner]):
                cat = "onClick = { state.intValue++ } lambdas"
            else:
                cat = f"Other e2.app ({owner.split('.')[-1]}.{mname})"
        elif owner in thunk_classes:
            if mname in ("boolean", "long", "float", "int", "ref"):
                cat = "Thunk tables (boolean/long/float/int/ref)"
            elif mname == "<init>":
                cat = "Thunk tables (<init>)"
            elif mname == "invoke" and "UiNodeScope)" in rest:
                cat = "ScreenAt + inlined Screen* (uiSwitch branch)"
            else:
                cat = f"Thunk class other ({mname})"
        elif owner in prop_get_classes:
            cat = "Component lone Prop.get() lambdas (get + <init>)"
        elif owner.startswith("e2.app.ComponentsKt$$ExternalSyntheticLambda"):
            if any("UiNodeScope)" in s for s in cls_sigs[owner]):
                cat = "Component uiSwitch branch content"
            else:
                cat = "Component uiSwitch selectors"
        elif owner.startswith("e2.app.ScreensKt$$ExternalSyntheticLambda"):
            if not any("SignalNode" in s for s in cls_sigs[owner]):
                cat = "ScreenAt uiSwitch selector"
            else:
                cat = "onClick = { state.value++ } lambdas"
        else:
            cat = f"Other e2.app ({owner.split('.')[-1]}.{mname})"

        roles[cat]["bytes"] += sz
        roles[cat]["methods"] += 1
        roles[cat]["classes"].add(owner)

    print("\nApp-code method breakdown (by semantic role):")
    total_reported = 0
    total_methods = 0
    for cat, d in sorted(roles.items(), key=lambda x: -x[1]["bytes"]):
        if "MainActivity" not in cat:
            total_reported += d["bytes"]
            total_methods += d["methods"]
        print(
            f"  {cat:52s} {d['bytes'] / 1024:7.2f} KB"
            f"  {d['methods']:4d} methods  {len(d['classes']):3d} cls"
        )
    fw_bytes = sum(sz for sz, _ in merged_fw)
    print(f"  {'REPORTED APP CODE (matches app_code.py)':52s} {total_reported / 1024:7.2f} KB  {total_methods:4d} methods")
    if merged_fw:
        true_bytes = total_reported - fw_bytes
        true_methods = total_methods - len(merged_fw)
        print(
            f"  {'TRUE APP CODE (excl. R8-merged framework)':52s}"
            f" {true_bytes / 1024:7.2f} KB  {true_methods:4d} methods"
        )


def print_disassembly_breakdown(apk):
    dexdump = find_sdk_tool("build-tools/*/dexdump")
    with tempfile.TemporaryDirectory() as tmp:
        with zipfile.ZipFile(apk) as z:
            dex_path = z.extract("classes.dex", tmp)
        dex = subprocess.check_output([dexdump, "-d", dex_path], text=True)

    # 1. Screen* instructions
    in_sk = False
    cur_m = None
    screen_cats = defaultdict(lambda: [0, 0])
    for line in dex.splitlines():
        s = line.strip()
        if s.startswith("Class descriptor"):
            in_sk = "Le2/app/ScreensKt;" in s
            cur_m = None
        elif in_sk and s.startswith("name") and "'Screen" in s:
            m = re.search(r"'(Screen\d+)'", s)
            cur_m = m.group(1) if m else None
        elif in_sk and cur_m:
            if (s.startswith("#") and "(in L" in s) or line.startswith("Class #"):
                cur_m = None
            elif "|" in line and ": " in line.split("|", 1)[1]:
                hex_part = line.split("|", 1)[0].split(":", 1)[1].strip()
                nb = len(hex_part.split()) * 2
                insn = line.split("|", 1)[1].split(": ", 1)[1]
                op = insn.split()[0]
                if op.startswith("invoke-static") and ".Component" in insn:
                    k = "Component* calls (invoke-static / range)"
                elif op in ("new-instance", "invoke-direct") and "Lcrow/signals/IntSlot;" in insn:
                    k = "IntSlot alloc (new-instance + invoke-direct)"
                elif op in ("new-instance", "invoke-direct") and "ExternalSyntheticLambda" in insn:
                    k = "Lambda / table alloc (new-instance + invoke-direct)"
                elif op.startswith("move"):
                    k = "Register moves (move/from16, move-object/from16, ...)"
                elif op == "const-wide":
                    k = "const-wide (static Long args)"
                elif op == "const/high16":
                    k = "const/high16 (static Float args)"
                elif op == "const-string":
                    k = "const-string (static String args)"
                elif op in ("const/4", "const/16", "const") and "#int 0 " in insn:
                    k = "Zero/null constants (const/4 or const/16 #0)"
                elif op.startswith("const"):
                    k = "Non-zero int constants (slot ids, default masks, static)"
                else:
                    k = f"Other ({op})"
                screen_cats[k][0] += nb
                screen_cats[k][1] += 1

    if screen_cats:
        tot = sum(v[0] for v in screen_cats.values())
        print("\nCrow Screen* instruction breakdown:")
        for k, (b, c) in sorted(screen_cats.items(), key=lambda x: -x[1][0]):
            print(f"  {k:60s} {b / 1024:6.2f} KB ({100 * b / tot:5.1f}%)  {c:5d} insns")
        print(f"  {'TOTAL Screen* insn bytes':60s} {tot / 1024:6.2f} KB")


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    flags = {a for a in sys.argv[1:] if a.startswith("--")}
    if len(args) != 1:
        raise SystemExit("Usage: breakdown.py <apk> [--disassemble]")
    apk = args[0]
    aa = find_sdk_tool("cmdline-tools/latest/bin/apkanalyzer")
    tsv = subprocess.check_output(
        [aa, "dex", "packages", "--defined-only", apk],
        text=True,
        stderr=subprocess.DEVNULL,
    )
    classes, methods, fields = parse_apkanalyzer(tsv)
    print_apk_summary(apk)
    print_packages(classes, methods, fields)
    print_app_roles(classes, methods)
    if "--disassemble" in flags:
        print_disassembly_breakdown(apk)


if __name__ == "__main__":
    main()
