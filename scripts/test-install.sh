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

# 1. Clean install auto-adds bin to shell profile (idempotent) + bundled public skills
FAKE_HOME_1="$TMP_ROOT/home1"
mkdir -p "$FAKE_HOME_1"
HOME_1="$TMP_ROOT/h1"
OUT_1=$(HOME="$FAKE_HOME_1" CROW_HOME="$HOME_1" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$DIST_DIR" SHELL="/bin/zsh" \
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
test -f "$FAKE_HOME_1/.zshrc"
grep -F -q "$HOME_1/bin" "$FAKE_HOME_1/.zshrc"
printf '%s\n' "$OUT_1" | grep -q "Added .* to PATH in .*\.zshrc"

# Re-running without bin in PATH is idempotent (never duplicates the line)
OUT_1B=$(HOME="$FAKE_HOME_1" CROW_HOME="$HOME_1" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$DIST_DIR" SHELL="/bin/zsh" \
    sh "$REPO_ROOT/site/public/install.sh")
COUNT_1=$(grep -F -c "$HOME_1/bin" "$FAKE_HOME_1/.zshrc")
test "$COUNT_1" -eq 1
printf '%s\n' "$OUT_1B" | grep -q "PATH already configured"

# CROW_NO_MODIFY_PATH=1 skips editing shell profile and prints the manual hint
FAKE_HOME_NOMOD="$TMP_ROOT/home-nomod"
mkdir -p "$FAKE_HOME_NOMOD"
OUT_NOMOD=$(HOME="$FAKE_HOME_NOMOD" CROW_NO_MODIFY_PATH=1 CROW_HOME="$TMP_ROOT/h-nomod" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$DIST_DIR" SHELL="/bin/zsh" \
    sh "$REPO_ROOT/site/public/install.sh")
test ! -e "$FAKE_HOME_NOMOD/.zshrc"
printf '%s\n' "$OUT_NOMOD" | grep -q "Add Crow to your PATH"

# Fish shell writes fish_add_path into config.fish
FAKE_HOME_FISH="$TMP_ROOT/home-fish"
mkdir -p "$FAKE_HOME_FISH"
HOME="$FAKE_HOME_FISH" XDG_CONFIG_HOME="$FAKE_HOME_FISH/.config" CROW_HOME="$TMP_ROOT/h-fish" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$DIST_DIR" SHELL="/usr/bin/fish" \
    sh "$REPO_ROOT/site/public/install.sh" >/dev/null
grep -F -q "fish_add_path \"$TMP_ROOT/h-fish/bin\"" "$FAKE_HOME_FISH/.config/fish/config.fish"

# 2. Upgrade stops a running daemon, removes stale jars and stale skills, and suppresses PATH edits when bin is on PATH
printf 'stale' > "$HOME_1/lib/crow-build-0.0.9.jar"
mkdir -p "$HOME_1/skills/obsolete-skill"
printf 'obsolete\n' > "$HOME_1/skills/obsolete-skill/SKILL.md"
printf 'stale\n' > "$HOME_1/skills/crow-core/stale.md"
FAKE_HOME_2="$TMP_ROOT/home2"
mkdir -p "$FAKE_HOME_2"
OUT_2=$(HOME="$FAKE_HOME_2" PATH="$HOME_1/bin:$PATH" CROW_HOME="$HOME_1" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$DIST_DIR" SHELL="/bin/zsh" \
    sh "$REPO_ROOT/site/public/install.sh")
test -f "$HOME_1/daemon-stopped.marker"
test ! -e "$HOME_1/lib/crow-build-0.0.9.jar"
test -f "$HOME_1/lib/crow-build-0.1.0.jar"
test ! -e "$HOME_1/skills/obsolete-skill"
test ! -e "$HOME_1/skills/crow-core/stale.md"
test -f "$HOME_1/skills/crow-core/SKILL.md"
test ! -e "$FAKE_HOME_2/.zshrc"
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
HOME="$TMP_ROOT/home-rc" CROW_NO_MODIFY_PATH=1 CROW_HOME="$HOME_RC" CROW_VERSION="0.1.0-rc.1" CROW_RELEASE_BASE_URL="file://$RC_DIST" \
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

# 6. Unset HOME with CROW_NO_MODIFY_PATH=1 (and without it) must not crash under set -eu
OUT_NOHOME=$(env -u HOME CROW_NO_MODIFY_PATH=1 CROW_HOME="$TMP_ROOT/h-nohome" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$DIST_DIR" SHELL="/bin/zsh" PATH="/usr/bin:/bin" \
    sh "$REPO_ROOT/site/public/install.sh")
test -x "$TMP_ROOT/h-nohome/bin/crow"
printf '%s\n' "$OUT_NOHOME" | grep -q "Add Crow to your PATH"

OUT_NOHOME2=$(env -u HOME CROW_HOME="$TMP_ROOT/h-nohome2" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$DIST_DIR" SHELL="/bin/zsh" PATH="/usr/bin:/bin" \
    sh "$REPO_ROOT/site/public/install.sh")
test -x "$TMP_ROOT/h-nohome2/bin/crow"
printf '%s\n' "$OUT_NOHOME2" | grep -q "Add Crow to your PATH"

# 7. Special characters in CROW_HOME are escaped in shell profile and idempotent
FAKE_HOME_SPEC="$TMP_ROOT/home-spec"
mkdir -p "$FAKE_HOME_SPEC"
SPEC_CROW="$TMP_ROOT/crow \$special"
HOME="$FAKE_HOME_SPEC" CROW_HOME="$SPEC_CROW" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$DIST_DIR" SHELL="/bin/zsh" PATH="/usr/bin:/bin" \
    sh "$REPO_ROOT/site/public/install.sh" >/dev/null
grep -F -q 'export PATH="' "$FAKE_HOME_SPEC/.zshrc"
# shellcheck disable=SC2016
grep -F -q '\$special/bin' "$FAKE_HOME_SPEC/.zshrc"
OUT_SPEC2=$(HOME="$FAKE_HOME_SPEC" CROW_HOME="$SPEC_CROW" CROW_VERSION="0.1.0" CROW_RELEASE_BASE_URL="file://$DIST_DIR" SHELL="/bin/zsh" PATH="/usr/bin:/bin" \
    sh "$REPO_ROOT/site/public/install.sh")
printf '%s\n' "$OUT_SPEC2" | grep -q "PATH already configured"
COUNT_SPEC=$(grep -F -c 'special/bin' "$FAKE_HOME_SPEC/.zshrc")
test "$COUNT_SPEC" -eq 1

printf 'All install.sh and package-cli.sh tests passed.\n'
