#!/usr/bin/env bash
set -euo pipefail

# Run Crow verification suites cleanly without masking Gradle errors.
# Usage:
#   verify_crow.sh --fast
#   verify_crow.sh --module <module-name>
#   verify_crow.sh --full [--rerun-tasks]
#   verify_crow.sh --apks [--rerun-tasks]

MODE=""
MODULE=""
EXTRA_ARGS=()

usage() {
  cat <<'EOF'
Usage:
  verify_crow.sh --fast                   # invariants + ABI + crow-codegen/build-logic/crow-cli tests
  verify_crow.sh --module <name>          # run tests for one Crow module + invariants
  verify_crow.sh --full [--rerun-tasks]   # full AGENTS.md test + hygiene + ABI matrix
  verify_crow.sh --apks [--rerun-tasks]   # release benchmark APKs + site snippets + Dokka API docs

Examples:
  verify_crow.sh --module crow-store
  verify_crow.sh --full
  verify_crow.sh --apks --rerun-tasks
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --fast) MODE="fast"; shift ;;
    --module)
      [[ $# -ge 2 ]] || { echo "Error: --module requires a module name" >&2; usage >&2; exit 2; }
      MODE="module"; MODULE="$2"; shift 2 ;;
    --full) MODE="full"; shift ;;
    --apks) MODE="apks"; shift ;;
    --rerun-tasks) EXTRA_ARGS+=("--rerun-tasks"); shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ -z "$MODE" ]]; then
  usage >&2
  exit 2
fi

case "$MODE" in
  fast)
    gradle checkCorePurity checkCoreIndependence checkDesignSystemHygiene checkApi ${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"}
    gradle -p crow-codegen test
    gradle -p build-logic test
    (cd crow-cli && cargo test)
    ;;

  module)
    if [[ -z "$MODULE" ]]; then
      echo "Error: --module requires a module name (e.g. crow-signals, crow-ui, crow-build)" >&2
      exit 2
    fi
    case "$MODULE" in
      crow-signals|crow-runtime|crow-runtime-test|crow-image|crow-query|crow-state|crow-color|crow-schema|crow-motion|crow-inject|crow-router|crow-compiler|crow-live|crow-build)
        TASK=":${MODULE}:test"
        ;;
      crow-store|crow-ui|crow-genui|crow-agent-android|crow-agent-bridge|crow-agent-ui|crow-ui-test|crow-live-android|crow-guide|crow-markdown|crow-media|crow-material3|crow-lens|crow-lens-agent|crow-symbols|crow-system)
        TASK=":${MODULE}:testReleaseUnitTest"
        ;;
      benchmarks:e1)
        TASK=":benchmarks:e1:testGapDebugUnitTest"
        ;;
      *)
        echo "Error: unrecognized Crow module '$MODULE'." >&2
        exit 2
        ;;
    esac
    gradle "$TASK" checkCorePurity checkCoreIndependence checkDesignSystemHygiene checkApi ${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"}
    ;;

  full)
    ./scripts/check-public-tree.sh
    gradle -p crow-codegen test
    gradle -p build-logic test
    (cd crow-cli && cargo test)
    gradle \
      :crow-signals:test \
      :crow-runtime:test \
      :crow-runtime-test:test \
      :crow-router:test \
      :crow-image:test \
      :crow-query:test \
      :crow-store:testReleaseUnitTest \
      :crow-state:test \
      :crow-color:test \
      :crow-schema:test \
      :crow-inject:test \
      :crow-motion:test \
      :crow-compiler:test \
      :crow-agent:test \
      :crow-live:test \
      :crow-build:test \
      :crow-ui:testReleaseUnitTest \
      :crow-agent-android:testReleaseUnitTest \
      :crow-agent-bridge:testReleaseUnitTest \
      :crow-agent-ui:testReleaseUnitTest \
      :crow-ui-test:testReleaseUnitTest \
      :crow-live-android:testReleaseUnitTest \
      :crow-guide:testReleaseUnitTest \
      :crow-markdown:testReleaseUnitTest \
      :crow-genui:testReleaseUnitTest \
      :crow-media:testReleaseUnitTest \
      :crow-material3:testReleaseUnitTest \
      :crow-lens:testReleaseUnitTest \
      :crow-lens-agent:testReleaseUnitTest \
      :crow-symbols:testReleaseUnitTest \
      :crow-system:testReleaseUnitTest \
      :benchmarks:e1:testGapDebugUnitTest \
      checkCorePurity \
      checkCoreIndependence \
      checkDesignSystemHygiene \
      checkApi \
      ${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"}
    ;;

  apks)
    gradle \
      :benchmarks:e1:assembleGapRelease \
      :benchmarks:pokedex-crow:assembleRelease \
      :checkSiteSnippets \
      :dokkaGenerate \
      ${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"}
    ;;
esac
