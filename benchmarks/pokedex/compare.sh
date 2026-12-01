#!/usr/bin/env bash
# End-to-end Pokédex comparison: Views vs Compose vs Crow.
#
# Installs all three release APKs (unless --no-install is passed), AOT-compiles each
# (`cmd package compile -m speed -f`), warms each app's API and image caches with one
# scroll pass, runs measure.sh for each into <out-dir>/<app>.jsonl, and prints the
# summary markdown table via summarize.py.
#
# Usage:
#   benchmarks/pokedex/compare.sh [--no-install] <out-dir> [startups=10] [runs=5]
#
# Options:
#   --no-install    Skip APK signing and installation; verify all three packages are
#                   already installed on the target device (useful on phones that prompt
#                   to confirm every install).
#
# Environment variables (and defaults):
#   ANDROID_SERIAL  Target adb device serial (passed via `-s "$ANDROID_SERIAL"` everywhere
#                   and exported for measure.sh). Required when more than one device is
#                   connected; auto-detected when exactly one device is connected.
#   VIEWS_APK       Path to skydoves/Pokedex release APK.
#                   Default: <repo>/../Crow-bench/pokedex-views/app/build/outputs/apk/release/app-release-unsigned.apk
#   COMPOSE_APK     Path to skydoves/pokedex-compose release APK.
#                   Default: <repo>/../Crow-bench/pokedex-compose/app/build/outputs/apk/release/app-release.apk
#   CROW_APK      Path to Crow Pokédex release APK.
#                   Default: <repo>/benchmarks/pokedex-crow/build/outputs/apk/release/pokedex-crow-release.apk
#   DEBUG_KEYSTORE  Keystore used to sign a temporary copy if an APK is unsigned (such as
#                   Views' app-release-unsigned.apk). Default: $HOME/.android/debug.keystore
#
# Note: emulator runs verify the harness only; quote real-device measurements for performance.
set -euo pipefail

usage() {
  echo "Usage: $0 [--no-install] <out-dir> [startups=10] [runs=5]" >&2
}

NO_INSTALL=0
POSITIONAL=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --no-install)
      NO_INSTALL=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    --)
      shift
      while [[ $# -gt 0 ]]; do
        POSITIONAL+=("$1")
        shift
      done
      ;;
    -*)
      echo "error: unknown option: $1" >&2
      usage
      exit 2
      ;;
    *)
      POSITIONAL+=("$1")
      shift
      ;;
  esac
done

if [[ ${#POSITIONAL[@]} -lt 1 || ${#POSITIONAL[@]} -gt 3 ]]; then
  usage
  exit 2
fi

OUT_DIR="${POSITIONAL[0]}"
STARTS="${POSITIONAL[1]:-10}"
RUNS="${POSITIONAL[2]:-5}"

if ! [[ "$STARTS" =~ ^[0-9]+$ && "$RUNS" =~ ^[0-9]+$ ]]; then
  echo "error: startups ($STARTS) and runs ($RUNS) must be non-negative integers" >&2
  exit 2
fi

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

VIEWS_APK="${VIEWS_APK:-$REPO_ROOT/../Crow-bench/pokedex-views/app/build/outputs/apk/release/app-release-unsigned.apk}"
COMPOSE_APK="${COMPOSE_APK:-$REPO_ROOT/../Crow-bench/pokedex-compose/app/build/outputs/apk/release/app-release.apk}"
CROW_APK="${CROW_APK:-$REPO_ROOT/benchmarks/pokedex-crow/build/outputs/apk/release/pokedex-crow-release.apk}"
DEBUG_KEYSTORE="${DEBUG_KEYSTORE:-$HOME/.android/debug.keystore}"

APPS=(views compose crow)
PKGS=(com.skydoves.pokedex com.skydoves.pokedex.compose crow.pokedex)
ACTS=(com.skydoves.pokedex.ui.main.MainActivity com.skydoves.pokedex.compose.MainActivity crow.pokedex.MainActivity)
APKS=("$VIEWS_APK" "$COMPOSE_APK" "$CROW_APK")

# Resolve ANDROID_SERIAL safely: never guess when multiple devices are connected.
if [[ -z "${ANDROID_SERIAL:-}" ]]; then
  DEVICES_OUT="$(adb devices | tr -d '\r')"
  CONNECTED=()
  while IFS= read -r serial; do
    [[ -n "$serial" ]] && CONNECTED+=("$serial")
  done < <(printf '%s\n' "$DEVICES_OUT" | awk 'NR > 1 && $2 == "device" {print $1}')

  if [[ ${#CONNECTED[@]} -eq 0 ]]; then
    echo "error: no adb device connected" >&2
    exit 1
  elif [[ ${#CONNECTED[@]} -gt 1 ]]; then
    echo "error: multiple adb devices connected; set ANDROID_SERIAL to choose one:" >&2
    printf '  %s\n' "${CONNECTED[@]}" >&2
    exit 1
  fi
  ANDROID_SERIAL="${CONNECTED[0]}"
fi
export ANDROID_SERIAL

adb_s() {
  adb -s "$ANDROID_SERIAL" "$@"
}

# Verify device is reachable before doing any work.
adb_s get-state >/dev/null

if [[ "$NO_INSTALL" -eq 0 ]]; then
  # Verify all three APKs exist before touching the device.
  for idx in 0 1 2; do
    if [[ ! -f "${APKS[$idx]}" ]]; then
      echo "error: ${APPS[$idx]} APK not found: ${APKS[$idx]}" >&2
      exit 1
    fi
  done
else
  # Verify all three packages are already installed on the target device.
  for idx in 0 1 2; do
    app="${APPS[$idx]}"
    pkg="${PKGS[$idx]}"
    pkg_path="$(adb_s shell pm path "$pkg" 2>/dev/null | tr -d '\r' || true)"
    if [[ -z "$pkg_path" ]]; then
      echo "error: --no-install specified, but $app ($pkg) is not installed on $ANDROID_SERIAL" >&2
      exit 1
    fi
  done
fi

find_apksigner() {
  if command -v apksigner >/dev/null 2>&1; then
    command -v apksigner
    return 0
  fi
  local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
  if [[ -d "$sdk/build-tools" ]]; then
    local latest
    latest="$(ls -1 "$sdk/build-tools" | sort -V | tail -1 || true)"
    if [[ -n "$latest" && -x "$sdk/build-tools/$latest/apksigner" ]]; then
      echo "$sdk/build-tools/$latest/apksigner"
      return 0
    fi
  fi
  return 1
}

APKSIGNER=""
TMP_DIR=""
if [[ "$NO_INSTALL" -eq 0 ]]; then
  APKSIGNER="$(find_apksigner || true)"
  TMP_DIR="$(mktemp -d)"
  trap 'rm -rf "$TMP_DIR"' EXIT
fi

# Sign unsigned APKs into a temporary copy using the debug keystore so the input stays untouched.
prepare_apk() {
  local app="$1"
  local apk="$2"
  local needs_sign=0
  if [[ -n "$APKSIGNER" ]]; then
    if ! "$APKSIGNER" verify "$apk" >/dev/null 2>&1; then
      needs_sign=1
    fi
  elif [[ "$apk" == *-unsigned.apk ]]; then
    needs_sign=1
  fi

  if [[ "$needs_sign" -eq 0 ]]; then
    echo "$apk"
    return 0
  fi

  if [[ -z "$APKSIGNER" ]]; then
    echo "error: $app APK appears unsigned ($apk) and apksigner was not found" >&2
    exit 1
  fi
  if [[ ! -f "$DEBUG_KEYSTORE" ]]; then
    echo "error: $app APK is unsigned ($apk) and DEBUG_KEYSTORE not found: $DEBUG_KEYSTORE" >&2
    exit 1
  fi

  local signed="$TMP_DIR/${app}-signed.apk"
  echo "[compare] signing unsigned $app APK with $DEBUG_KEYSTORE" >&2
  "$APKSIGNER" sign \
    --ks "$DEBUG_KEYSTORE" \
    --ks-pass pass:android \
    --key-pass pass:android \
    --out "$signed" \
    "$apk"
  echo "$signed"
}

echo "[compare] target device: $ANDROID_SERIAL" >&2

# 1. Install all three APKs (unless --no-install was passed).
if [[ "$NO_INSTALL" -eq 0 ]]; then
  for idx in 0 1 2; do
    app="${APPS[$idx]}"
    install_apk="$(prepare_apk "$app" "${APKS[$idx]}")"
    echo "[compare] installing $app ($install_apk)" >&2
    adb_s install -r "$install_apk" >&2
  done
else
  echo "[compare] skipping APK install (--no-install)" >&2
fi

# 2. AOT-compile each app so baseline profiles do not skew comparisons.
for idx in 0 1 2; do
  app="${APPS[$idx]}"
  pkg="${PKGS[$idx]}"
  echo "[compare] compiling $app ($pkg) with -m speed -f" >&2
  adb_s shell cmd package compile -m speed -f "$pkg" >&2
done

# 3. Warm each app's network/disk/image caches with one scroll pass matching measure.sh.
SIZE="$(adb_s shell wm size | tr -d '\r' | awk 'NF >= 3 {size=$3} END {print size}')"
if ! [[ "$SIZE" =~ ^[0-9]+x[0-9]+$ ]]; then
  echo "error: could not parse display size from 'wm size': '$SIZE'" >&2
  exit 1
fi
W="${SIZE%x*}"
H="${SIZE#*x}"
X=$((W / 2))
Y1=$((H * 80 / 100))
Y2=$((H * 25 / 100))

for idx in 0 1 2; do
  app="${APPS[$idx]}"
  pkg="${PKGS[$idx]}"
  act="${ACTS[$idx]}"
  echo "[compare] warming $app caches (1 scroll pass)" >&2
  adb_s shell am force-stop "$pkg"
  sleep 1
  adb_s shell am start -W -n "$pkg/$act" >/dev/null
  sleep 6
  for ((s = 1; s <= 12; s++)); do
    if ((s <= 8)); then
      adb_s shell input swipe "$X" "$Y1" "$X" "$Y2" 120
    else
      adb_s shell input swipe "$X" "$Y2" "$X" "$Y1" 120
    fi
    sleep 1.2
  done
  adb_s shell am force-stop "$pkg"
done

sleep 3

# 4. Run measure.sh for each app into <out-dir>/<app>.jsonl.
mkdir -p "$OUT_DIR"
for idx in 0 1 2; do
  app="${APPS[$idx]}"
  pkg="${PKGS[$idx]}"
  act="${ACTS[$idx]}"
  out_file="$OUT_DIR/$app.jsonl"
  echo "[compare] measuring $app ($STARTS startups, $RUNS scroll runs) -> $out_file" >&2
  ANDROID_SERIAL="$ANDROID_SERIAL" "$SCRIPT_DIR/measure.sh" "$pkg" "$act" "$STARTS" "$RUNS" > "$out_file"
done

# 5. Print the markdown summary table.
python3 -I "$SCRIPT_DIR/summarize.py" "$OUT_DIR"
