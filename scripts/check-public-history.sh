#!/usr/bin/env bash
# The public repository starts from one commit (docs/proposal/RELEASES.md, "The public repo starts
# from one commit"). Merging any branch made from the private development history would bring that
# whole history along, and with it a second root commit. Fail when there is more than one root.
# Needs the full history: run after `actions/checkout` with `fetch-depth: 0`.

set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

if [[ "$(git rev-parse --is-shallow-repository)" == "true" ]]; then
    echo "error: shallow clone; fetch the full history (fetch-depth: 0) to check it" >&2
    exit 1
fi

roots="$(git rev-list --max-parents=0 HEAD)"
count="$(printf '%s\n' "$roots" | grep -c .)"
if [[ "$count" -ne 1 ]]; then
    echo "Public history check FAILED: $count root commits (expected 1)." >&2
    echo "A branch from the private history was merged; remove that merge before it spreads." >&2
    printf '%s\n' "$roots" | sed 's/^/  root /' >&2
    exit 1
fi
echo "Public history check passed (one root commit: ${roots:0:12})."
