#!/usr/bin/env bash
# Assembles the image build context: the pre-release CLI archive, the matching libraries as a file
# Maven repository, the installer and the harness scripts.
#
# Usage: prepare.sh <version> <context-dir>
# Before it: from the repo root,
#   gradle cleanLocalStaging && gradle validateLocalStaging :crow-build:installDist -Pcrow.version=<version>
#   a linux-x64 CLI built with CROW_VERSION=<version> (README.md has the docker command)
#   scripts/package-cli.sh <version> linux-x64 <crow-binary> crow-build/build/install/crow-daemon/lib <dist-dir>
# then set DIST=<dist-dir>.
set -euo pipefail
VERSION="$1"
CTX="$2"
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
: "${DIST:?set DIST to the directory holding crow-v$VERSION-linux-x64.tar.gz}"
rm -rf "$CTX"
mkdir -p "$CTX/dist" "$CTX/m2"
cp "$DIST/crow-v$VERSION-linux-x64.tar.gz" "$DIST/SHA256SUMS.txt" "$CTX/dist/"
cp -R "$ROOT/build/local-maven-repo/." "$CTX/m2/"
cp "$ROOT/site/public/install.sh" "$CTX/"
cp "$HERE"/{Dockerfile,agent_run.sh,bench.sh,cold.sh,newproj.sh,mcp_bench.py,memwatch.py,ballast.py,server.py} "$CTX/"
echo "context ready: $CTX ($(du -sh "$CTX" | cut -f1))"
