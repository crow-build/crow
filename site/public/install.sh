#!/bin/sh
# Crow CLI & crow-daemon installer:
#   curl -fsSL https://crow.build/install.sh | sh
#
# Environment overrides:
#   CROW_CHANNEL           Release channel: 'stable' (default) or 'preview' (newest stable or rc)
#   CROW_HOME              Install directory (default: $HOME/.crow, or $HOME/.crow-preview for preview)
#   CROW_VERSION           Pin a release version, e.g. 0.1.0 (default: latest for selected channel)
#   CROW_RELEASE_BASE_URL  Override archive base URL (mirrors / offline / local testing)
#   CROW_RELEASES_API_URL  Override GitHub Releases API URL (testing preview channel resolution)
#   CROW_NO_MODIFY_PATH    Set to 1 to skip adding the bin directory to your shell profile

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

CHANNEL="${CROW_CHANNEL:-stable}"
case "$CHANNEL" in
    stable|preview) ;;
    *) fail "unsupported CROW_CHANNEL '${CHANNEL}' (expected 'stable' or 'preview')" ;;
esac

# Picks the newest non-draft vX.Y.Z or vX.Y.Z-rc.N release version from GitHub Releases JSON.
pick_newest_preview_version() {
    awk '
    function is_better(maj, min, pat, stab, rc) {
        if (!have_best) return 1
        if (maj != best_maj) return maj > best_maj
        if (min != best_min) return min > best_min
        if (pat != best_pat) return pat > best_pat
        if (stab != best_stab) return stab > best_stab
        return rc > best_rc
    }
    function consider_obj(obj,   tag, ver, base, pre, n, parts, maj, min, pat, stab, rc) {
        if (obj ~ /"draft"[[:space:]]*:[[:space:]]*true/) return
        if (!match(obj, /"tag_name"[[:space:]]*:[[:space:]]*"[^"]*"/)) return
        tag = substr(obj, RSTART, RLENGTH)
        sub(/^"tag_name"[[:space:]]*:[[:space:]]*"/, "", tag)
        sub(/"$/, "", tag)
        if (tag !~ /^v[0-9]+\.[0-9]+\.[0-9]+(-rc\.[0-9]+)?$/) return
        ver = substr(tag, 2)
        if (index(ver, "-rc.") > 0) {
            base = ver
            sub(/-rc\.[0-9]+$/, "", base)
            pre = ver
            sub(/^.*-rc\./, "", pre)
            stab = 0
            rc = pre + 0
        } else {
            base = ver
            stab = 1
            rc = 0
        }
        n = split(base, parts, ".")
        if (n != 3) return
        maj = parts[1] + 0
        min = parts[2] + 0
        pat = parts[3] + 0
        if (is_better(maj, min, pat, stab, rc)) {
            have_best = 1
            best_maj = maj
            best_min = min
            best_pat = pat
            best_stab = stab
            best_rc = rc
            best_ver = ver
        }
    }
    BEGIN {
        have_best = 0
        depth = 0
        in_str = 0
        esc = 0
        buf = ""
    }
    {
        line = $0
        len = length(line)
        for (i = 1; i <= len; i++) {
            c = substr(line, i, 1)
            if (depth == 1) {
                buf = buf c
            }
            if (in_str) {
                if (esc) {
                    esc = 0
                } else if (c == "\\") {
                    esc = 1
                } else if (c == "\"") {
                    in_str = 0
                }
            } else {
                if (c == "\"") {
                    in_str = 1
                } else if (c == "{") {
                    depth++
                    if (depth == 1) buf = "{"
                } else if (c == "}") {
                    if (depth == 1) {
                        consider_obj(buf)
                        buf = ""
                    }
                    if (depth > 0) depth--
                }
            }
        }
        if (depth == 1) buf = buf "\n"
    }
    END {
        if (have_best) print best_ver
    }
    '
}

if [ -n "${CROW_VERSION:-}" ]; then
    VERSION="${CROW_VERSION#v}"
elif [ "$CHANNEL" = "preview" ] && { [ -z "${CROW_RELEASE_BASE_URL:-}" ] || [ -n "${CROW_RELEASES_API_URL:-}" ]; }; then
    RELEASES_API_URL="${CROW_RELEASES_API_URL:-https://api.github.com/repos/${REPO}/releases?per_page=50}"
    RELEASES_JSON=$(curl -fsSL -H 'Accept: application/vnd.github+json' "$RELEASES_API_URL") \
        || fail "could not query Crow releases from ${RELEASES_API_URL} (set CROW_VERSION explicitly)"
    VERSION=$(printf '%s\n' "$RELEASES_JSON" | pick_newest_preview_version)
    if [ -z "$VERSION" ]; then
        fail "no Crow stable or rc release found at ${RELEASES_API_URL} (set CROW_VERSION explicitly)"
    fi
elif [ -n "${CROW_RELEASE_BASE_URL:-}" ]; then
    fail "CROW_VERSION must be set when CROW_RELEASE_BASE_URL is overridden"
else
    LATEST_URL=$(curl -fsSL -o /dev/null -w '%{url_effective}' "https://github.com/${REPO}/releases/latest") \
        || fail "no stable Crow release found on GitHub yet; to install a pre-release, set CROW_CHANNEL=preview or CROW_VERSION (see https://github.com/${REPO}/releases)"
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
EXPLICIT_CROW_HOME=0
if [ -n "${CROW_HOME:-}" ]; then
    EXPLICIT_CROW_HOME=1
    INSTALL_ROOT="$CROW_HOME"
elif [ "$CHANNEL" = "preview" ]; then
    INSTALL_ROOT="${HOME}/.crow-preview"
else
    INSTALL_ROOT="${HOME}/.crow"
fi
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

# On Linux servers, link crow into /usr/local/bin when writable (typically root in a container or
# VM) so non-login shells (SSH commands, MCP clients, CI) find it on PATH. Never on macOS, where a
# writable /usr/local/bin is Homebrew's, and never over a file that isn't already a crow link.
if [ "$CHANNEL" = "stable" ] && [ "${CROW_NO_MODIFY_PATH:-0}" != "1" ] && [ "$(uname -s)" = "Linux" ]; then
    SYSTEM_BIN_DIR="${CROW_SYSTEM_BIN_DIR:-/usr/local/bin}"
    SYSTEM_CROW="${SYSTEM_BIN_DIR}/crow"
    if [ "$SYSTEM_BIN_DIR" != "$BIN_DIR" ] && [ -d "$SYSTEM_BIN_DIR" ] && [ -w "$SYSTEM_BIN_DIR" ]; then
        if [ ! -e "$SYSTEM_CROW" ] && [ ! -L "$SYSTEM_CROW" ]; then
            CAN_LINK=1
        else
            # Replace only a link into a Crow home (<home>/bin/crow next to <home>/lib/crow-build-*.jar).
            CAN_LINK=0
            LINK_TARGET=$(readlink "$SYSTEM_CROW" 2>/dev/null || true)
            case "$LINK_TARGET" in
                */bin/crow)
                    for jar in "${LINK_TARGET%/bin/crow}"/lib/crow-build-*.jar; do
                        if [ -f "$jar" ]; then CAN_LINK=1; fi
                        break
                    done
                    ;;
            esac
        fi
        if [ "$CAN_LINK" = "1" ] && ln -sf "${BIN_DIR}/crow" "$SYSTEM_CROW" 2>/dev/null; then
            printf 'Linked %s -> %s\n' "$SYSTEM_CROW" "${BIN_DIR}/crow"
        fi
    fi
fi

escape_posix_sq() {
    printf '%s' "$1" | sed "s/'/'\\\\''/g"
}

write_preview_launcher() {
    launcher_target="$1"
    launcher_dir=$(dirname "$launcher_target")
    mkdir -p "$launcher_dir"
    escaped_root=$(escape_posix_sq "$INSTALL_ROOT")
    escaped_bin=$(escape_posix_sq "${BIN_DIR}/crow")
    launcher_tmp="${launcher_target}.new.$$"
    cat > "$launcher_tmp" <<EOF
#!/bin/sh
# Launcher for the side-by-side Crow preview channel (CROW_CHANNEL=preview).
export CROW_CHANNEL='preview'
export CROW_HOME='${escaped_root}'
exec '${escaped_bin}' "\$@"
EOF
    chmod 755 "$launcher_tmp"
    mv "$launcher_tmp" "$launcher_target"
}

PATH_BIN_DIR="$BIN_DIR"
if [ "$CHANNEL" = "preview" ]; then
    write_preview_launcher "${BIN_DIR}/crow-preview"
    if [ "$EXPLICIT_CROW_HOME" = "0" ] && [ -n "${HOME:-}" ]; then
        STABLE_BIN_DIR="${HOME}/.crow/bin"
        if [ "$STABLE_BIN_DIR" != "$BIN_DIR" ]; then
            write_preview_launcher "${STABLE_BIN_DIR}/crow-preview"
            # Expose crow-preview via ~/.crow/bin so ~/.crow-preview/bin/crow never shadows stable crow.
            PATH_BIN_DIR="$STABLE_BIN_DIR"
        fi
    fi
fi

if [ -f "${EXTRACT_DIR}/LICENSE" ]; then
    cp "${EXTRACT_DIR}/LICENSE" "${INSTALL_ROOT}/LICENSE"
fi
if [ -f "${EXTRACT_DIR}/NOTICE" ]; then
    cp "${EXTRACT_DIR}/NOTICE" "${INSTALL_ROOT}/NOTICE"
fi

if [ "$CHANNEL" = "preview" ]; then
    printf 'Installed crow preview v%s to %s\n' "$VERSION" "$INSTALL_ROOT"
else
    printf 'Installed crow v%s to %s\n' "$VERSION" "$INSTALL_ROOT"
fi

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
            escaped_bin=$(escape_fish_dq "$PATH_BIN_DIR")
            path_line="fish_add_path \"${escaped_bin}\""
            ;;
        *)
            escaped_bin=$(escape_posix_dq "$PATH_BIN_DIR")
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
        grep -v '^[[:space:]]*#' "$profile_file" 2>/dev/null | grep -F -q -- "$PATH_BIN_DIR" ||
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
        printf '\nAdded %s to PATH in %s.\n' "$PATH_BIN_DIR" "$profile_file"
        printf 'Start a new terminal or run: %s\n' "$reload_cmd"
    else
        printf '\nCould not update %s automatically. Add Crow to your PATH:\n  %s\n' "$profile_file" "$path_line"
    fi
}

case ":${PATH:-}:" in
    *":${PATH_BIN_DIR}:"*)
        ;;
    *)
        add_to_path_profile
        ;;
esac

if [ "$CHANNEL" = "preview" ]; then
    printf '\nNext: run '\''crow-preview setup'\'' (or '\''crow +preview setup'\'') to verify the Android SDK, or '\''crow-preview doctor'\''.\n'
    printf 'Your stable '\''crow'\'' install (~/.crow) is untouched; daemons, lib/, skills, and caches stay separate.\n'
else
    printf '\nNext: run '\''crow setup'\'' to install or verify the Android SDK, or '\''crow doctor'\'' to inspect your environment.\n'
    printf 'Tab completion: '\''crow completions --help'\'' shows how to install it for bash, zsh or fish.\n'
fi
