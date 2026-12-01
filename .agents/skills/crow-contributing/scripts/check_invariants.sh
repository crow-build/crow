#!/usr/bin/env bash
set -euo pipefail

# Run Crow architectural invariant and ABI checks.
# Usage: check_invariants.sh [--with-build-logic]

WITH_BUILD_LOGIC=0
for arg in "$@"; do
  case "$arg" in
    --with-build-logic) WITH_BUILD_LOGIC=1 ;;
    -h|--help)
      echo "Usage: check_invariants.sh [--with-build-logic]"
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 2
      ;;
  esac
done

echo "==> Running Crow invariants: checkCorePurity checkCoreIndependence checkDesignSystemHygiene checkApi"
gradle checkCorePurity checkCoreIndependence checkDesignSystemHygiene checkApi

if [[ "$WITH_BUILD_LOGIC" -eq 1 ]]; then
  echo "==> Running build-logic tests"
  gradle -p build-logic test
fi

echo "==> All Crow invariants passed."
