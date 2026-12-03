#!/bin/sh
# Crow CLI & crow-daemon installer:
#   curl -fsSL https://crow.build/install.sh | sh
#
# Environment overrides:
#   CROW_HOME              Install directory (default: $HOME/.crow)
#   CROW_VERSION           Pin a release version, e.g. 0.1.0 (default: latest GitHub Release)
#   CROW_RELEASE_BASE_URL  Override archive base URL (mirrors / offline / local testing)
#   CROW_NO_MODIFY_PATH    Set to 1 to skip adding $CROW_HOME/bin to your shell profile

set -eu

REPO="crow-build/crow"
TMP_DIR=""

cleanup() {
    if [ -n "$TMP_DIR" ] && [ -d "$TMP_DIR" ]; then
        rm -rf "$TMP_DIR"
    fi
}
trap cleanup EXIT INT TERM

fail() {
    printf 'error: %s\n' "$1" >&2
    exit 1
}

require_cmd() {
    if ! command -v "$1" >/dev/null 2>&1; then
        fail "required command '$1' not found in PATH"
    fi
}

sha256_file() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$1" | awk '{print $1}'
    else
        fail "neither 'sha256sum' nor 'shasum' found to verify download checksum"
    fi
}

require_cmd curl
require_cmd tar
require_cmd awk
require_cmd mktemp

OS_RAW=$(uname -s)
case "$OS_RAW" in
    Darwin) OS="darwin" ;;
    Linux)  OS="linux" ;;
    *)      fail "unsupported OS '$OS_RAW' (Crow CLI supports macOS and Linux)" ;;
esac

ARCH_RAW=$(uname -m)
case "$ARCH_RAW" in
    arm64|aarch64) ARCH="arm64" ;;
    x86_64|amd64)  ARCH="x64" ;;
    *)             fail "unsupported CPU architecture '$ARCH_RAW' (supported: arm64, x64)" ;;
esac

if [ -n "${CROW_VERSION:-}" ]; then
    VERSION="${CROW_VERSION#v}"
elif [ -n "${CROW_RELEASE_BASE_URL:-}" ]; then
    fail "CROW_VERSION must be set when CROW_RELEASE_BASE_URL is overridden"
else
    LATEST_URL=$(curl -fsSL -o /dev/null -w '%{url_effective}' "https://github.com/${REPO}/releases/latest") \
        || fail "no stable Crow release found on GitHub yet; to install a pre-release, set CROW_VERSION (see https://github.com/${REPO}/releases)"
    TAG="${LATEST_URL##*/}"
    case "$TAG" in
        v?*) VERSION="${TAG#v}" ;;
        *)   fail "could not determine latest release tag from '${LATEST_URL}' (set CROW_VERSION explicitly)" ;;
    esac
fi

if [ -z "$VERSION" ]; then
    fail "resolved Crow version is empty"
fi

if [ -n "${CROW_RELEASE_BASE_URL:-}" ]; then
    BASE_URL="${CROW_RELEASE_BASE_URL%/}"
else
    BASE_URL="https://github.com/${REPO}/releases/download/v${VERSION}"
fi

ARCHIVE="crow-v${VERSION}-${OS}-${ARCH}.tar.gz"
INSTALL_ROOT="${CROW_HOME:-${HOME}/.crow}"
BIN_DIR="${INSTALL_ROOT}/bin"
LIB_DIR="${INSTALL_ROOT}/lib"
SKILLS_DIR="${INSTALL_ROOT}/skills"

TMP_DIR=$(mktemp -d "${TMPDIR:-/tmp}/crow-install-XXXXXX")

printf 'Downloading Crow v%s (%s-%s)...\n' "$VERSION" "$OS" "$ARCH"
curl -fsSL "${BASE_URL}/${ARCHIVE}" -o "${TMP_DIR}/${ARCHIVE}" \
    || fail "failed to download ${BASE_URL}/${ARCHIVE}"
curl -fsSL "${BASE_URL}/SHA256SUMS.txt" -o "${TMP_DIR}/SHA256SUMS.txt" \
    || fail "failed to download ${BASE_URL}/SHA256SUMS.txt"

EXPECTED_SHA=$(awk -v target="$ARCHIVE" '$2 == target || $2 == ("*" target) { print $1; exit }' "${TMP_DIR}/SHA256SUMS.txt")
if [ -z "$EXPECTED_SHA" ]; then
    fail "no SHA-256 entry for '${ARCHIVE}' in SHA256SUMS.txt"
fi

ACTUAL_SHA=$(sha256_file "${TMP_DIR}/${ARCHIVE}")
if [ "$ACTUAL_SHA" != "$EXPECTED_SHA" ]; then
    fail "SHA-256 mismatch for ${ARCHIVE} (expected ${EXPECTED_SHA}, got ${ACTUAL_SHA})"
fi
printf 'Verified SHA-256 (%s)\n' "$ACTUAL_SHA"

EXTRACT_DIR="${TMP_DIR}/extract"
mkdir -p "$EXTRACT_DIR"
tar -xzf "${TMP_DIR}/${ARCHIVE}" -C "$EXTRACT_DIR"

if [ ! -f "${EXTRACT_DIR}/bin/crow" ] || [ ! -d "${EXTRACT_DIR}/lib" ] || [ ! -d "${EXTRACT_DIR}/skills" ]; then
    fail "archive ${ARCHIVE} is missing expected bin/crow, lib/, or skills/ layout"
fi

mkdir -p "$BIN_DIR"

# Stop any running daemon for this CROW_HOME before swapping lib/ JARs underneath it.
if [ -x "${BIN_DIR}/crow" ]; then
    CROW_HOME="$INSTALL_ROOT" "${BIN_DIR}/crow" daemon stop >/dev/null 2>&1 || true
fi

# Replace lib/ cleanly so stale JARs from earlier versions never linger on the daemon classpath.
LIB_NEW="${INSTALL_ROOT}/lib.new.$$"
LIB_OLD="${INSTALL_ROOT}/lib.old.$$"
rm -rf "$LIB_NEW" "$LIB_OLD"
mkdir -p "$LIB_NEW"
cp "${EXTRACT_DIR}/lib"/*.jar "$LIB_NEW/"
if [ -d "$LIB_DIR" ]; then
    mv "$LIB_DIR" "$LIB_OLD"
fi
mv "$LIB_NEW" "$LIB_DIR"
rm -rf "$LIB_OLD"

# Replace skills/ cleanly so removed skills or files from earlier versions never linger.
SKILLS_NEW="${INSTALL_ROOT}/skills.new.$$"
SKILLS_OLD="${INSTALL_ROOT}/skills.old.$$"
rm -rf "$SKILLS_NEW" "$SKILLS_OLD"
cp -Rp "${EXTRACT_DIR}/skills" "$SKILLS_NEW"
if [ -d "$SKILLS_DIR" ]; then
    mv "$SKILLS_DIR" "$SKILLS_OLD"
fi
mv "$SKILLS_NEW" "$SKILLS_DIR"
rm -rf "$SKILLS_OLD"

BIN_NEW="${BIN_DIR}/crow.new.$$"
cp "${EXTRACT_DIR}/bin/crow" "$BIN_NEW"
chmod 755 "$BIN_NEW"
mv "$BIN_NEW" "${BIN_DIR}/crow"

if [ -f "${EXTRACT_DIR}/LICENSE" ]; then
    cp "${EXTRACT_DIR}/LICENSE" "${INSTALL_ROOT}/LICENSE"
fi
if [ -f "${EXTRACT_DIR}/NOTICE" ]; then
    cp "${EXTRACT_DIR}/NOTICE" "${INSTALL_ROOT}/NOTICE"
fi

printf 'Installed crow v%s to %s\n' "$VERSION" "$INSTALL_ROOT"

escape_posix_dq() {
    # shellcheck disable=SC2016
    printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g; s/\$/\\$/g; s/`/\\`/g'
}

escape_fish_dq() {
    printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g; s/\$/\\$/g'
}

add_to_path_profile() {
    shell_name=$(basename "${SHELL:-sh}")
    case "$shell_name" in
        fish)
            escaped_bin=$(escape_fish_dq "$BIN_DIR")
            path_line="fish_add_path \"${escaped_bin}\""
            ;;
        *)
            escaped_bin=$(escape_posix_dq "$BIN_DIR")
            path_line="export PATH=\"${escaped_bin}:\$PATH\""
            ;;
    esac

    if [ "${CROW_NO_MODIFY_PATH:-0}" = "1" ]; then
        printf '\nAdd Crow to your PATH:\n  %s\n' "$path_line"
        return 0
    fi

    home_dir="${HOME:-}"
    case "$shell_name" in
        zsh)
            base_dir="${ZDOTDIR:-$home_dir}"
            if [ -z "$base_dir" ]; then
                printf '\nAdd Crow to your PATH:\n  %s\n' "$path_line"
                return 0
            fi
            profile_file="${base_dir}/.zshrc"
            escaped_profile=$(escape_posix_dq "$profile_file")
            reload_cmd="source \"${escaped_profile}\""
            ;;
        bash)
            if [ -z "$home_dir" ]; then
                printf '\nAdd Crow to your PATH:\n  %s\n' "$path_line"
                return 0
            fi
            if [ "$OS" = "darwin" ] && [ -f "${home_dir}/.bash_profile" ]; then
                profile_file="${home_dir}/.bash_profile"
            elif [ "$OS" = "darwin" ] && [ ! -f "${home_dir}/.bashrc" ]; then
                profile_file="${home_dir}/.bash_profile"
            else
                profile_file="${home_dir}/.bashrc"
            fi
            escaped_profile=$(escape_posix_dq "$profile_file")
            reload_cmd="source \"${escaped_profile}\""
            ;;
        fish)
            if [ -n "${XDG_CONFIG_HOME:-}" ]; then
                config_base="$XDG_CONFIG_HOME"
            elif [ -n "$home_dir" ]; then
                config_base="${home_dir}/.config"
            else
                printf '\nAdd Crow to your PATH:\n  %s\n' "$path_line"
                return 0
            fi
            profile_file="${config_base}/fish/config.fish"
            escaped_profile=$(escape_fish_dq "$profile_file")
            reload_cmd="source \"${escaped_profile}\""
            ;;
        *)
            if [ -z "$home_dir" ]; then
                printf '\nAdd Crow to your PATH:\n  %s\n' "$path_line"
                return 0
            fi
            profile_file="${home_dir}/.profile"
            escaped_profile=$(escape_posix_dq "$profile_file")
            reload_cmd=". \"${escaped_profile}\""
            ;;
    esac

    if [ -f "$profile_file" ] && {
        grep -v '^[[:space:]]*#' "$profile_file" 2>/dev/null | grep -F -q -- "$BIN_DIR" ||
        grep -v '^[[:space:]]*#' "$profile_file" 2>/dev/null | grep -F -q -- "$escaped_bin"
    }; then
        printf '\nPATH already configured in %s.\n' "$profile_file"
        printf 'Start a new terminal or run: %s\n' "$reload_cmd"
        return 0
    fi

    profile_dir=$(dirname "$profile_file")
    if mkdir -p "$profile_dir" 2>/dev/null && {
        printf '\n# Crow CLI\n%s\n' "$path_line" >> "$profile_file"
    } 2>/dev/null; then
        printf '\nAdded %s to PATH in %s.\n' "$BIN_DIR" "$profile_file"
        printf 'Start a new terminal or run: %s\n' "$reload_cmd"
    else
        printf '\nCould not update %s automatically. Add Crow to your PATH:\n  %s\n' "$profile_file" "$path_line"
    fi
}

case ":${PATH:-}:" in
    *":${BIN_DIR}:"*)
        ;;
    *)
        add_to_path_profile
        ;;
esac

printf '\nNext: run '\''crow setup'\'' to install or verify the Android SDK, or '\''crow doctor'\'' to inspect your environment.\n'
printf 'Tab completion: '\''crow completions --help'\'' shows how to install it for bash, zsh or fish.\n'
