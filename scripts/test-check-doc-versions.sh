#!/usr/bin/env bash
# Tests scripts/check-doc-versions.sh on small fixture trees: current versions pass, and each kind
# of stale version (README heading, README Maven line, docs snippet, skill metadata, Kotlin) fails.

set -euo pipefail

CHECK="$(cd "$(dirname "$0")" && pwd)/check-doc-versions.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

fixture() {
    local dir="$WORK/$1"
    mkdir -p "$dir/gradle" "$dir/site/content/docs/start" "$dir/.agents/skills/crow-core"
    echo "crow.version=1.2.3" >"$dir/gradle.properties"
    echo 'kotlin = "2.5.0"' >"$dir/gradle/libs.versions.toml"
    printf '## Install\n\nversion `1.2.3` (aligned via `build.crow:crow-bom:1.2.3`).\n' >"$dir/README.md"
    printf 'id("build.crow.app") version "1.2.3"\nThe Gradle plugin bundles Kotlin `2.5.0`.\n' \
        >"$dir/site/content/docs/start/installation.mdx"
    printf -- '---\nmetadata:\n  version: "1.2.3"\n---\n' >"$dir/.agents/skills/crow-core/SKILL.md"
    echo "$dir"
}

expect() {
    local want="$1" name="$2" dir="$3" out
    if out="$(CROW_DOC_ROOT="$dir" "$CHECK" 2>&1)"; then got=pass; else got=fail; fi
    if [[ "$got" != "$want" ]]; then
        echo "FAIL: $name: expected $want, got $got" >&2
        echo "$out" >&2
        exit 1
    fi
    echo "  [OK] $name ($want)"
}

expect pass "current versions" "$(fixture ok)"

d="$(fixture heading)"; printf '## Install (`1.2.2`)\n' >>"$d/README.md"
expect fail "stale README heading" "$d"

d="$(fixture readme)"; printf 'under group `build.crow`, version `1.2.2`\n' >>"$d/README.md"
expect fail "stale README Maven line" "$d"

d="$(fixture docs)"; printf 'implementation(platform("build.crow:crow-bom:1.2.2"))\n' \
    >>"$d/site/content/docs/start/installation.mdx"
expect fail "stale docs snippet" "$d"

d="$(fixture published)"; printf 'The following published libraries share version `1.2.2`\n' \
    >>"$d/site/content/docs/start/installation.mdx"
expect fail "stale library version" "$d"

d="$(fixture skill)"; printf -- '---\nmetadata:\n  version: "1.2.2"\n---\n' \
    >"$d/.agents/skills/crow-core/SKILL.md"
expect fail "stale skill metadata" "$d"

d="$(fixture kotlin)"; printf 'bundles Kotlin `2.4.21`\n' >>"$d/site/content/docs/start/installation.mdx"
expect fail "stale Kotlin" "$d"

d="$(fixture app)"; mkdir -p "$d/apps/demo"
printf '{\n  "android": { "version": "1.2.2" },\n  "crow": {\n    "version": "1.2.2"\n  }\n}\n' >"$d/apps/demo/crow.jsonc"
expect fail "stale sample app" "$d"

d="$(fixture other)"; printf 'targets Android Gradle Plugin `9.5.3` and SDK `36.0.0`.\n' >>"$d/README.md"
expect pass "unrelated versions" "$d"

echo "check-doc-versions: all tests passed"
