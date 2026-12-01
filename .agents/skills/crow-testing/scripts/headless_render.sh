#!/usr/bin/env bash
set -euo pipefail

# Render a Crow e1 demo screen headlessly to PNG + tree dump, or run a targeted unit test.
# Usage:
#   headless_render.sh --screen gallery [--width 411] [--height 891] [--outDir path]
#   headless_render.sh --test :benchmarks:e1:testGapDebugUnitTest [--filter DemoTest]

SCREEN=""
WIDTH=""
HEIGHT=""
DENSITY=""
FRAMES=""
OUT_DIR=""
TEST_TASK=""
TEST_FILTER=""

usage() {
  cat <<'EOF'
Usage:
  headless_render.sh --screen <name> [--width <dp>] [--height <dp>] [--density <f>] [--frames <n>] [--outDir <dir>]
  headless_render.sh --test <gradle-test-task> [--filter <TestClassOrMethod>]

Examples:
  headless_render.sh --screen gallery
  headless_render.sh --screen form --width 360 --height 800
  headless_render.sh --test :benchmarks:e1:testGapDebugUnitTest --filter crow.bench.e1.DemoTest
EOF
}

require_arg() {
  if [[ "$2" -lt 2 ]]; then
    echo "Error: $1 requires a value." >&2
    usage >&2
    exit 2
  fi
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --screen) require_arg "$1" "$#"; SCREEN="$2"; shift 2 ;;
    --width) require_arg "$1" "$#"; WIDTH="$2"; shift 2 ;;
    --height) require_arg "$1" "$#"; HEIGHT="$2"; shift 2 ;;
    --density) require_arg "$1" "$#"; DENSITY="$2"; shift 2 ;;
    --frames) require_arg "$1" "$#"; FRAMES="$2"; shift 2 ;;
    --outDir) require_arg "$1" "$#"; OUT_DIR="$2"; shift 2 ;;
    --test) require_arg "$1" "$#"; TEST_TASK="$2"; shift 2 ;;
    --filter) require_arg "$1" "$#"; TEST_FILTER="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ -z "$SCREEN" && -z "$TEST_TASK" ]]; then
  echo "Error: provide either --screen <name> or --test <gradle-task>." >&2
  usage >&2
  exit 2
fi

if [[ -n "$SCREEN" ]]; then
  ARGS=(":benchmarks:e1:headlessRender" "-Pscreen=${SCREEN}")
  [[ -n "$WIDTH" ]] && ARGS+=("-PwidthDp=${WIDTH}")
  [[ -n "$HEIGHT" ]] && ARGS+=("-PheightDp=${HEIGHT}")
  [[ -n "$DENSITY" ]] && ARGS+=("-Pdensity=${DENSITY}")
  [[ -n "$FRAMES" ]] && ARGS+=("-Pframes=${FRAMES}")
  [[ -n "$OUT_DIR" ]] && ARGS+=("-PoutDir=${OUT_DIR}")

  echo "Running: gradle ${ARGS[*]}"
  gradle "${ARGS[@]}"

  TARGET_DIR="${OUT_DIR:-benchmarks/e1/build/headless}"
  echo "Artifacts:"
  ls -la "${TARGET_DIR}/${SCREEN}.png" "${TARGET_DIR}/${SCREEN}.txt" 2>/dev/null || ls -la "$TARGET_DIR"
else
  ARGS=("$TEST_TASK")
  [[ -n "$TEST_FILTER" ]] && ARGS+=("--tests" "$TEST_FILTER")
  echo "Running: gradle ${ARGS[*]}"
  gradle "${ARGS[@]}"
fi
