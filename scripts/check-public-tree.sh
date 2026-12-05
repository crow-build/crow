#!/usr/bin/env bash
# Verifies that the tracked git tree is clean for the public crow-build/crow repository:
#   1. No local /Users/ paths
#   2. No non-noreply email addresses (outside explicit synthetic test/doc placeholders)
#   3. No tracked files over 1 MB outside the explicit allowlist
#   4. No tracked PNGs outside allowed brand, site, and Android res directories
#   5. No tracked files under docs/agents/handoffs/
#   6. No mention of the private development repository

set -euo pipefail

REPO_ROOT="$(git rev-parse --show-toplevel)"
cd "$REPO_ROOT"

python3 - <<'PY'
import os
import re
import subprocess
import sys

MAX_BYTES = 1_048_576  # 1 MiB

LARGE_FILE_ALLOWLIST = {
    "crow-symbols/data/rounded.txt.gz",
    "crow-symbols/api/crow-symbols.api",
}

ALLOWED_PNG_RE = re.compile(
    r"^(docs/brand/|site/public/|(apps|benchmarks)/[^/]+/src/main/res/)"
)

# Matches email-like tokens while avoiding Kotlin qualified labels (this@Foo.bar, return@foo.bar).
EMAIL_RE = re.compile(
    r"(?<![A-Za-z0-9._%+-])([A-Za-z0-9._%+-]+)@([A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,})(?![A-Za-z0-9-])"
)
KOTLIN_LABEL_LOCALS = {"this", "return", "super", "break", "continue"}
PLACEHOLDER_DOMAINS = {"example.com", "example.org", "example.net"}
ALLOWED_EXACT_EMAILS = {
    ("git@github.com", None),
    ("local@domain.tld", "crow-schema/src/main/kotlin/crow/schema/Schema.kt"),
    ("you@domain.com", "site/content/docs/ui/text-and-images.mdx"),
    ("a@b.co", "crow-schema/src/test/kotlin/crow/schema/CrowSchemaTest.kt"),
    ("fallback@b.co", "crow-schema/src/test/kotlin/crow/schema/CrowSchemaTest.kt"),
}

SELF_PATH = "scripts/check-public-tree.sh"

# Verbatim upstream test suites (CommonMark, GFM): their sample addresses are spec examples and the
# files must stay byte-identical to upstream, so only the email check skips them.
EMAIL_EXEMPT_VERBATIM = {
    "crow-markdown/src/test/resources/spec/commonmark-0.31.2.json",
    "crow-markdown/src/test/resources/spec/gfm-extensions.json",
}

tracked = subprocess.check_output(["git", "ls-files", "-z"]).decode("utf-8").split("\0")
tracked = [p for p in tracked if p]

errors: list[str] = []

for path in tracked:
    # 5. No tracked handoff files
    if path.startswith("docs/agents/handoffs/"):
        errors.append(f"[handoff] tracked file under docs/agents/handoffs/: {path}")

    # 4. No tracked PNGs outside allowed folders
    if path.lower().endswith(".png") and not ALLOWED_PNG_RE.match(path):
        errors.append(f"[png] tracked PNG outside allowed folders: {path}")

    if not os.path.isfile(path):
        continue

    # 3. No tracked files over 1 MB outside allowlist
    size = os.path.getsize(path)
    if size > MAX_BYTES and path not in LARGE_FILE_ALLOWLIST:
        errors.append(f"[size] file exceeds 1 MiB ({size:,} bytes): {path}")

    if path == SELF_PATH:
        continue

    try:
        raw = open(path, "rb").read()
    except OSError as exc:
        errors.append(f"[io] could not read {path}: {exc}")
        continue

    # Skip binary files for text scans
    if b"\x00" in raw[:8192]:
        continue

    text = raw.decode("utf-8", errors="ignore")
    for lineno, line in enumerate(text.splitlines(), 1):
        # 1. No /Users/ local paths
        if "/Users/" in line:
            errors.append(f"[local-path] {path}:{lineno}: {line.strip()}")

        # 6. The private development repository stays private
        if "crow-private" in line:
            errors.append(f"[private-repo] {path}:{lineno}: {line.strip()}")

        # 2. No non-noreply emails
        for match in ([] if path in EMAIL_EXEMPT_VERBATIM else EMAIL_RE.finditer(line)):
            local, domain = match.group(1), match.group(2)
            full = f"{local}@{domain}"
            local_l = local.lower()
            domain_l = domain.lower()

            if local_l in KOTLIN_LABEL_LOCALS:
                continue
            if local_l == "noreply" or local_l.endswith("+noreply") or "noreply" in domain_l:
                continue
            if domain_l in PLACEHOLDER_DOMAINS:
                continue
            if (full.lower(), None) in ALLOWED_EXACT_EMAILS or (full.lower(), path) in ALLOWED_EXACT_EMAILS:
                continue

            errors.append(f"[email] {path}:{lineno}: {full}")

if errors:
    print("Public tree check FAILED:", file=sys.stderr)
    for err in errors:
        print(f"  - {err}", file=sys.stderr)
    sys.exit(1)

print(f"Public tree check passed ({len(tracked)} tracked files checked).")
PY
