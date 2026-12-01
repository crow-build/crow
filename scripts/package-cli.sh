#!/bin/sh
# Packages the native `crow` CLI binary, `crow-daemon` JARs, and public Agent Skills into a release
# archive (`crow-v<version>-<platform>.tar.gz`) and updates `SHA256SUMS.txt` in the output directory.
#
# Usage: scripts/package-cli.sh <version> <platform> <crow-binary> <daemon-lib-dir> <out-dir>

set -eu

if [ "$#" -ne 5 ]; then
    printf '%s\n' "Usage: $0 <version> <platform> <crow-binary> <daemon-lib-dir> <out-dir>" >&2
    exit 2
fi

VERSION="${1#v}"
PLATFORM="$2"
CROW_BIN="$3"
DAEMON_LIB="$4"
OUT_DIR="$5"

if [ ! -f "$CROW_BIN" ]; then
    printf '%s\n' "Error: crow binary not found: $CROW_BIN" >&2
    exit 1
fi
if [ ! -d "$DAEMON_LIB" ]; then
    printf '%s\n' "Error: daemon lib directory not found: $DAEMON_LIB" >&2
    exit 1
fi

FOUND_BUILD_JAR=0
FOUND_COMPILER_JAR=0
for jar in "$DAEMON_LIB"/*.jar; do
    if [ ! -f "$jar" ]; then
        continue
    fi
    base=$(basename "$jar")
    case "$base" in
        crow-build-*.jar|crow-build.jar) FOUND_BUILD_JAR=1 ;;
        crow-compiler-*.jar|crow-compiler.jar) FOUND_COMPILER_JAR=1 ;;
    esac
done
if [ "$FOUND_BUILD_JAR" -ne 1 ] || [ "$FOUND_COMPILER_JAR" -ne 1 ]; then
    printf '%s\n' "Error: $DAEMON_LIB is missing crow-build or crow-compiler JARs (run 'gradle :crow-build:installDist')." >&2
    exit 1
fi

SCRIPT_DIR=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
REPO_ROOT=$(CDPATH='' cd -- "$SCRIPT_DIR/.." && pwd)

STAGE_DIR=""
cleanup() {
    if [ -n "$STAGE_DIR" ] && [ -d "$STAGE_DIR" ]; then
        rm -rf "$STAGE_DIR"
    fi
}
trap cleanup EXIT INT TERM

STAGE_DIR=$(mktemp -d "${TMPDIR:-/tmp}/crow-pkg-XXXXXX")
mkdir -p "$STAGE_DIR/bin" "$STAGE_DIR/lib" "$STAGE_DIR/skills" "$OUT_DIR"

cp "$CROW_BIN" "$STAGE_DIR/bin/crow"
chmod 755 "$STAGE_DIR/bin/crow"
cp "$DAEMON_LIB"/*.jar "$STAGE_DIR/lib/"

SKILLS_SRC="$REPO_ROOT/.agents/skills"
if [ ! -d "$SKILLS_SRC" ]; then
    printf '%s\n' "Error: skills directory not found: $SKILLS_SRC" >&2
    exit 1
fi

is_internal_skill() {
    awk '
        NR == 1 {
            sub(/\r$/, "")
            if ($0 == "---") { in_fm = 1; next }
            exit 1
        }
        in_fm {
            sub(/\r$/, "")
            if ($0 == "---" || $0 == "...") { exit 1 }
            if ($0 ~ /^[[:space:]]*$/ || $0 ~ /^[[:space:]]*#/) { next }
            if ($0 ~ /^[^[:space:]]/) {
                in_meta = ($0 ~ /^metadata:[[:space:]]*(#.*)?$/) ? 1 : 0
                next
            }
            if (in_meta && $0 ~ /^[[:space:]]+internal:[[:space:]]*true([[:space:]]*(#.*)?)?$/) {
                found = 1
                exit 0
            }
        }
        END { exit (found ? 0 : 1) }
    ' "$1"
}

stamp_skill_version() {
    awk -v ver="$3" '
        NR == 1 {
            line = $0
            sub(/\r$/, "", line)
            if (line == "---") {
                in_fm = 1
                print $0
                next
            }
        }
        in_fm {
            line = $0
            sub(/\r$/, "", line)
            if (line == "---" || line == "...") {
                if (in_meta && !stamped) {
                    printf "  version: \"%s\"\n", ver
                    stamped = 1
                } else if (!saw_meta) {
                    printf "metadata:\n  version: \"%s\"\n", ver
                    stamped = 1
                }
                in_meta = 0
                in_fm = 0
                print $0
                next
            }
            if (line ~ /^[^[:space:]]/ && line !~ /^#/) {
                if (in_meta && !stamped) {
                    printf "  version: \"%s\"\n", ver
                    stamped = 1
                }
                if (line ~ /^metadata:[[:space:]]*(#.*)?$/) {
                    in_meta = 1
                    saw_meta = 1
                } else {
                    in_meta = 0
                }
                print $0
                next
            }
            if (in_meta && line ~ /^[[:space:]]+version:[[:space:]]*/) {
                match(line, /^[[:space:]]+/)
                indent = substr(line, 1, RLENGTH)
                printf "%sversion: \"%s\"\n", indent, ver
                stamped = 1
                next
            }
        }
        { print $0 }
    ' "$1" > "$2"
}

SKILLS_PACKAGED=0
for skill_dir in "$SKILLS_SRC"/*; do
    if [ ! -d "$skill_dir" ] || [ ! -f "$skill_dir/SKILL.md" ]; then
        continue
    fi
    if is_internal_skill "$skill_dir/SKILL.md"; then
        continue
    fi
    skill_name=$(basename "$skill_dir")
    cp -Rp "$skill_dir" "$STAGE_DIR/skills/$skill_name"
    stamp_skill_version "$skill_dir/SKILL.md" "$STAGE_DIR/skills/$skill_name/SKILL.md" "$VERSION"
    SKILLS_PACKAGED=$((SKILLS_PACKAGED + 1))
done
if [ "$SKILLS_PACKAGED" -eq 0 ]; then
    printf '%s\n' "Error: no public skills found under $SKILLS_SRC" >&2
    exit 1
fi

if [ -f "$REPO_ROOT/LICENSE" ]; then
    cp "$REPO_ROOT/LICENSE" "$STAGE_DIR/LICENSE"
fi
if [ -f "$REPO_ROOT/NOTICE" ]; then
    cp "$REPO_ROOT/NOTICE" "$STAGE_DIR/NOTICE"
fi

ARCHIVE_NAME="crow-v${VERSION}-${PLATFORM}.tar.gz"
ARCHIVE_PATH="${OUT_DIR%/}/${ARCHIVE_NAME}"

# Prevent macOS tar from adding AppleDouble (._*) metadata entries.
COPYFILE_DISABLE=1 tar -czf "$ARCHIVE_PATH" -C "$STAGE_DIR" .

sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$1" | awk '{print $1}'
    else
        printf '%s\n' "Error: neither sha256sum nor shasum found" >&2
        exit 1
    fi
}

HASH=$(sha256_of "$ARCHIVE_PATH")
SUMS_FILE="${OUT_DIR%/}/SHA256SUMS.txt"
TMP_SUMS="${STAGE_DIR}/SHA256SUMS.txt"
if [ -f "$SUMS_FILE" ]; then
    awk -v target="$ARCHIVE_NAME" '$2 != target { print }' "$SUMS_FILE" > "$TMP_SUMS"
else
    : > "$TMP_SUMS"
fi
printf '%s  %s\n' "$HASH" "$ARCHIVE_NAME" >> "$TMP_SUMS"
LC_ALL=C sort -k2,2 "$TMP_SUMS" > "$SUMS_FILE"

printf 'Packaged %s (%s)\n' "$ARCHIVE_PATH" "$HASH"
