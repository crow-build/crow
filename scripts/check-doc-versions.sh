#!/usr/bin/env bash
# Fails when the README, the docs site, the Agent Skills or the sample apps show a Crow or Kotlin version other than
# the repository's. Nothing rewrites these at release, and a stale one teaches readers the wrong
# setup (the README said 0.1.1 through 0.1.2 and 0.1.3). CI runs this on every push, and release
# preflight runs it with the release's version, so a version bump must update them in the same commit.
#
# Usage: scripts/check-doc-versions.sh [crow-version] [kotlin-version]
#   Defaults: crow.version from gradle.properties, kotlin from gradle/libs.versions.toml.
#   CROW_DOC_ROOT overrides the tree to scan (tests).

set -euo pipefail

ROOT="${CROW_DOC_ROOT:-$(git rev-parse --show-toplevel)}"
cd "$ROOT"

CROW="${1:-$(awk -F= '$1 == "crow.version" { print $2; exit }' gradle.properties | tr -d '[:space:]')}"
KOTLIN="${2:-$(awk -F'"' '/^kotlin[[:space:]]*=/ { print $2; exit }' gradle/libs.versions.toml)}"

python3 - "$CROW" "$KOTLIN" <<'PY'
import glob, re, sys
crow, kotlin = sys.argv[1], sys.argv[2]
if not crow or not kotlin:
    raise SystemExit(f"FAIL: could not read the Crow ('{crow}') or Kotlin ('{kotlin}') version")
V = r"(\d+\.\d+\.\d+(?:-[0-9A-Za-z.]+)?)"
crow_patterns = [
    rf'id\("build\.crow\.(?:app|routes)"\) version "{V}"',
    rf"build\.crow:crow-[a-z0-9-]+:{V}",
    rf'"crow": "{V}"',
    rf'"version": "{V}", "jvmTarget"',
    rf"Crow is currently at `{V}`",
    rf"under group `build\.crow`, version `{V}`",
    rf"Available Maven coordinates \(`{V}`\)",
    rf"(?:All|The following published) libraries share version `{V}`",
    rf"^\s*crow {V}\s*$",
    rf'compiler plugin version \(`"{V}"`\)',
    rf"^#+ .*`{V}`",  # a version in a heading, like "## Install (`0.1.1`)"
]
kotlin_patterns = [
    rf"bundles Kotlin `{V}`",
    rf'"org\.jetbrains\.kotlin:kotlin-test-junit": "{V}"',
]
skill_meta = re.compile(rf'^\s+version: "{V}"\s*$')

files = ["README.md"]
files += sorted(glob.glob("site/content/docs/**/*.mdx", recursive=True))
files += sorted(glob.glob(".agents/skills/**/*.md", recursive=True))

stale, seen = [], 0
for path in files:
    try:
        lines = open(path, encoding="utf-8").read().splitlines()
    except FileNotFoundError:
        continue
    seen += 1
    for n, line in enumerate(lines, 1):
        checks = [(crow_patterns, crow, "Crow"), (kotlin_patterns, kotlin, "Kotlin")]
        for patterns, want, what in checks:
            for pat in patterns:
                for found in re.findall(pat, line):
                    if found != want:
                        stale.append(f"{path}:{n}: {what} {found}, expected {want}")
        if path.endswith("/SKILL.md"):
            m = skill_meta.match(line)
            if m and m.group(1) != crow:
                stale.append(f"{path}:{n}: skill metadata version {m.group(1)}, expected {crow}")
# The sample apps pin the Crow version crow-build resolves; a stale pin breaks `crow build` on them
# and the Gradle parity check (the showcase stayed on 0.1.3 through 0.1.4).
app_pin = re.compile(rf'"crow"\s*:\s*\{{[^}}]*?"version"\s*:\s*"{V}"')
for path in sorted(glob.glob("apps/*/crow.jsonc")):
    text = open(path, encoding="utf-8").read()
    for m in app_pin.finditer(text):
        if m.group(1) != crow:
            n = text.count("\n", 0, m.start(1)) + 1
            stale.append(f"{path}:{n}: Crow {m.group(1)}, expected {crow}")
if seen == 0:
    raise SystemExit("FAIL: found no README or docs to check")
if stale:
    raise SystemExit("FAIL: the docs show versions other than this release's:\n  " + "\n  ".join(stale))
print(f"  [OK] README, docs, skills and sample apps show Crow {crow} and Kotlin {kotlin}")
PY
