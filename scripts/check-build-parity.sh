#!/bin/sh
# Runs `gradle checkBuildParity` (docs/proposal/BUILD-PATHS.md §4) including the release App Bundle
# comparison. Gradle's release AAB must be signed and release signing never falls back to a debug
# key, so this signs it with a throwaway upload key made for this run: random password, private
# temporary directory, deleted on exit. Extra arguments go to Gradle.
#
# Usage: scripts/check-build-parity.sh [gradle args...]

set -eu

KEYTOOL="keytool"
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/keytool" ]; then
    KEYTOOL="$JAVA_HOME/bin/keytool"
fi

WORK=$(mktemp -d "${TMPDIR:-/tmp}/crow-parity-XXXXXX")
chmod 700 "$WORK"
trap 'rm -rf "$WORK"' EXIT INT TERM

CROW_RELEASE_STORE_PASSWORD=$(LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom | head -c 32)
CROW_RELEASE_KEY_PASSWORD="$CROW_RELEASE_STORE_PASSWORD"
CROW_RELEASE_KEY_ALIAS="parity"
CROW_RELEASE_STORE_FILE="$WORK/parity.jks"
export CROW_RELEASE_STORE_PASSWORD CROW_RELEASE_KEY_PASSWORD CROW_RELEASE_KEY_ALIAS CROW_RELEASE_STORE_FILE

"$KEYTOOL" -genkeypair -keystore "$CROW_RELEASE_STORE_FILE" -storetype PKCS12 \
    -storepass:env CROW_RELEASE_STORE_PASSWORD -keypass:env CROW_RELEASE_KEY_PASSWORD \
    -alias "$CROW_RELEASE_KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 1 \
    -dname "CN=Crow build parity (throwaway)" >/dev/null 2>&1

gradle checkBuildParity "$@"
