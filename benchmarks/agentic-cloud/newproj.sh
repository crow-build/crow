#!/usr/bin/env bash
# Scaffolds the benchmark app with `crow new` and points it at the image's pre-release libraries.
# Usage: newproj.sh <dir> [design-system, default lens]
set -euo pipefail
DIR="$1"
DS="${2:-lens}"
P0="${CROW_P0:-/opt/p0}"
rm -rf "$DIR"
mkdir -p "$(dirname "$DIR")"
cd "$(dirname "$DIR")"
"$HOME/.crow/bin/crow" new "$(basename "$DIR")" --design-system "$DS"
cd "$DIR"
python3 - crow.jsonc "file://$P0/m2" <<'PY'
import re, sys
path, repo = sys.argv[1], sys.argv[2]
text = open(path).read()
line = f'"repositories": ["{repo}", "mavenCentral", "google"],'
text, n = re.subn(r'"repositories"\s*:\s*\[[^\]]*\],?', line, text, count=1)
if n == 0:
    i = text.rfind("}")
    text = text[:i] + "\n  " + line + "\n" + text[i:]
open(path, "w").write(text)
PY
