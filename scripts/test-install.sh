#!/bin/sh
# Self-contained tests for scripts/package-cli.sh and site/public/install.sh.
# Exercises syntax, clean install, PATH messaging, checksum rejection, and stale-JAR cleanup on upgrade.

set -eu

SCRIPT_DIR=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
REPO_ROOT=$(CDPATH='' cd -- "$SCRIPT_DIR/.." && pwd)

sh -n "$REPO_ROOT/scripts/package-cli.sh"
sh -n "$REPO_ROOT/site/public/install.sh"

TMP_ROOT=""
cleanup() {
    if [ -n "$TMP_ROOT" ] && [ -d "$TMP_ROOT" ]; then
        rm -rf "$TMP_ROOT"
    fi
}
trap cleanup EXIT INT TERM

TMP_ROOT=$(mktemp -d "${TMPDIR:-/tmp}/crow-inst-test-XXXXXX")

OS_RAW=$(uname -s)
case "$OS_RAW" in
    Darwin) OS="darwin" ;;
    Linux)  OS="linux" ;;
    *)      printf 'Unsupported OS %s\n' "$OS_RAW" >&2; exit 1 ;;
esac
ARCH_RAW=$(uname -m)
case "$ARCH_RAW" in
    arm64|aarch64) ARCH="arm64" ;;
    x86_64|amd64)  ARCH="x64" ;;
    *)             printf 'Unsupported arch %s\n' "$ARCH_RAW" >&2; exit 1 ;;
esac
PLATFORM="${OS}-${ARCH}"

FAKE_BIN="$TMP_ROOT/fake-crow"
cat > "$FAKE_BIN" <<'EOF'
#!/bin/sh
if [ "${1:-}" = "daemon" ] && [ "${2:-}" = "stop" ]; then
    printf 'stopped\n' > "${CROW_HOME}/daemon-stopped.marker"
    exit 0
fi
printf 'crow 0.1.0\n'
EOF
chmod 755 "$FAKE_BIN"

FAKE_LIB="$TMP_ROOT/fake-lib"
mkdir -p "$FAKE_LIB"
printf 'build' > "$FAKE_LIB/crow-build-0.1.0.jar"
printf 'compiler' > "$FAKE_LIB/crow-compiler-0.1.0.jar"

DIST_DIR="$TMP_ROOT/dist"
"$REPO_ROOT/scripts/package-cli.sh" 0.1.0 "$PLATFORM" "$FAKE_BIN" "$FAKE_LIB" "$DIST_DIR"

ARCHIVE="$DIST_DIR/crow-v0.1.0-${PLATFORM}.tar.gz"
test -f "$ARCHIVE"
test -f "$DIST_DIR/SHA256SUMS.txt"

# 1. Clean install + PATH hint when bin is not on PATH + bundled public skills
HOME_1="$TMP_ROOT/h1"
OUT_1=$(CROW_HOME="$HOME_1" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$DIST_DIR" SHELL="/bin/zsh" \
    sh "$REPO_ROOT/site/public/install.sh")
test -x "$HOME_1/bin/crow"
test -f "$HOME_1/lib/crow-build-0.1.0.jar"
test -f "$HOME_1/lib/crow-compiler-0.1.0.jar"
for skill in crow-app crow-core crow-data crow-design-systems crow-navigation crow-testing; do
    test -f "$HOME_1/skills/$skill/SKILL.md"
    grep -q 'version: "0\.1\.0"' "$HOME_1/skills/$skill/SKILL.md"
done
test ! -e "$HOME_1/skills/crow-contributing"
test -x "$HOME_1/skills/crow-testing/scripts/headless_render.sh"
printf '%s\n' "$OUT_1" | grep -q "Add Crow to your PATH"
printf '%s\n' "$OUT_1" | grep -q "\.zshrc"

# 2. Upgrade stops a running daemon, removes stale jars and stale skills, and suppresses PATH hint when bin is on PATH
printf 'stale' > "$HOME_1/lib/crow-build-0.0.9.jar"
mkdir -p "$HOME_1/skills/obsolete-skill"
printf 'obsolete\n' > "$HOME_1/skills/obsolete-skill/SKILL.md"
printf 'stale\n' > "$HOME_1/skills/crow-core/stale.md"
OUT_2=$(PATH="$HOME_1/bin:$PATH" CROW_HOME="$HOME_1" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$DIST_DIR" \
    sh "$REPO_ROOT/site/public/install.sh")
test -f "$HOME_1/daemon-stopped.marker"
test ! -e "$HOME_1/lib/crow-build-0.0.9.jar"
test -f "$HOME_1/lib/crow-build-0.1.0.jar"
test ! -e "$HOME_1/skills/obsolete-skill"
test ! -e "$HOME_1/skills/crow-core/stale.md"
test -f "$HOME_1/skills/crow-core/SKILL.md"
if printf '%s\n' "$OUT_2" | grep -q "Add Crow to your PATH"; then
    printf 'FAIL: PATH hint should be omitted when bin is already in PATH\n' >&2
    exit 1
fi

# 3. Corrupted checksum must fail loudly without modifying CROW_HOME
BAD_DIST="$TMP_ROOT/bad-dist"
mkdir -p "$BAD_DIST"
cp "$ARCHIVE" "$BAD_DIST/"
printf '0000000000000000000000000000000000000000000000000000000000000000  crow-v0.1.0-%s.tar.gz\n' "$PLATFORM" \
    > "$BAD_DIST/SHA256SUMS.txt"

HOME_BAD="$TMP_ROOT/h-bad"
if CROW_HOME="$HOME_BAD" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$BAD_DIST" \
    sh "$REPO_ROOT/site/public/install.sh" >/dev/null 2>"$TMP_ROOT/bad.err"; then
    printf 'FAIL: install.sh succeeded despite bad checksum\n' >&2
    exit 1
fi
grep -q "SHA-256 mismatch" "$TMP_ROOT/bad.err"
test ! -e "$HOME_BAD/bin/crow"

# 4. Pre-release RC version install via CROW_VERSION=0.1.0-rc.1 stamps skills with the RC version
RC_DIST="$TMP_ROOT/rc-dist"
"$REPO_ROOT/scripts/package-cli.sh" 0.1.0-rc.1 "$PLATFORM" "$FAKE_BIN" "$FAKE_LIB" "$RC_DIST"
HOME_RC="$TMP_ROOT/h-rc"
CROW_HOME="$HOME_RC" CROW_VERSION="0.1.0-rc.1" CROW_RELEASE_BASE_URL="file://$RC_DIST" \
    sh "$REPO_ROOT/site/public/install.sh" >/dev/null
test -x "$HOME_RC/bin/crow"
test -f "$HOME_RC/lib/crow-build-0.1.0.jar"
for skill in crow-app crow-core crow-data crow-design-systems crow-navigation crow-testing; do
    test -f "$HOME_RC/skills/$skill/SKILL.md"
    grep -q 'version: "0\.1\.0-rc\.1"' "$HOME_RC/skills/$skill/SKILL.md"
done
test ! -e "$HOME_RC/skills/crow-contributing"

# 5. Archive missing skills/ must be rejected cleanly
NOSKILLS_STAGE="$TMP_ROOT/noskills-stage"
NOSKILLS_DIST="$TMP_ROOT/noskills-dist"
mkdir -p "$NOSKILLS_STAGE/bin" "$NOSKILLS_STAGE/lib" "$NOSKILLS_DIST"
cp "$FAKE_BIN" "$NOSKILLS_STAGE/bin/crow"
cp "$FAKE_LIB"/*.jar "$NOSKILLS_STAGE/lib/"
NOSKILLS_ARCHIVE="crow-v0.1.0-${PLATFORM}.tar.gz"
COPYFILE_DISABLE=1 tar -czf "$NOSKILLS_DIST/$NOSKILLS_ARCHIVE" -C "$NOSKILLS_STAGE" .
if command -v sha256sum >/dev/null 2>&1; then
    NS_SHA=$(sha256sum "$NOSKILLS_DIST/$NOSKILLS_ARCHIVE" | awk '{print $1}')
else
    NS_SHA=$(shasum -a 256 "$NOSKILLS_DIST/$NOSKILLS_ARCHIVE" | awk '{print $1}')
fi
printf '%s  %s\n' "$NS_SHA" "$NOSKILLS_ARCHIVE" > "$NOSKILLS_DIST/SHA256SUMS.txt"
HOME_NS="$TMP_ROOT/h-noskills"
if CROW_HOME="$HOME_NS" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$NOSKILLS_DIST" \
    sh "$REPO_ROOT/site/public/install.sh" >/dev/null 2>"$TMP_ROOT/noskills.err"; then
    printf 'FAIL: install.sh succeeded despite archive missing skills/\n' >&2
    exit 1
fi
grep -q "skills/" "$TMP_ROOT/noskills.err"
test ! -e "$HOME_NS/bin/crow"

printf 'All install.sh and package-cli.sh tests passed.\n'
