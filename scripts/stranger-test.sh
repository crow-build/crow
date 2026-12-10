#!/usr/bin/env bash
# End-to-end "stranger test" supporting three modes:
#   1. Local / PR CI (default): builds local staging repo + CLI archive, installs via
#      site/public/install.sh, runs crow new -> crow build -> crow test + Gradle build.crow.app.
#   2. Pre-publish Central deployment (--version <ver> --cli-dist-dir <dir> --central-deployment-url <url>):
#      installs CLI from <dir>, proxies Central's authenticated VALIDATED deployment URL over a
#      localhost HTTP proxy adding `Authorization: Bearer base64(user:pass)`, and runs crow + Gradle.
#   2b. Pre-publish maven-repo (--version <ver> --cli-dist-dir <dir> --maven-repo-dir <dir>): same,
#      but libraries come from the built Maven repository directory that will be uploaded to
#      maven.crow.build (default path for both RC and stable releases).
#   3. Post-release public smoke (--public --version <ver>):
#      installs from https://crow.build/install.sh (default latest for stable; CROW_VERSION for rc)
#      and resolves exclusively from public https://maven.crow.build + Maven Central + Google Maven
#      (unmodified crow.jsonc).

set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "$0")" && pwd)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd)"
cd "$REPO_ROOT"

VERSION=""
CLI_DIST_DIR=""
CENTRAL_DEPLOYMENT_URL=""
MAVEN_REPO_DIR=""
PUBLIC_MODE=0

while [[ $# -gt 0 ]]; do
    case "$1" in
        --version)                VERSION="${2#v}"; shift 2 ;;
        --cli-dist-dir)           CLI_DIST_DIR="$2"; shift 2 ;;
        --central-deployment-url) CENTRAL_DEPLOYMENT_URL="$2"; shift 2 ;;
        --maven-repo-dir)         MAVEN_REPO_DIR="$2"; shift 2 ;;
        --public)                 PUBLIC_MODE=1; shift ;;
        *)
            echo "Unknown argument: $1" >&2
            exit 2
            ;;
    esac
done

if [[ -z "$VERSION" ]]; then
    VERSION="$(awk -F= '$1 == "crow.version" { print $2; exit }' gradle.properties | tr -d '[:space:]')"
fi
AGP_VERSION="$(awk -F'"' '/^agp[[:space:]]*=/ { print $2; exit }' gradle/libs.versions.toml)"
if [[ -z "$VERSION" || -z "$AGP_VERSION" ]]; then
    echo "error: failed to read crow version or agp version" >&2
    exit 1
fi

case "$(uname -s)" in
    Darwin) OS="darwin" ;;
    Linux)  OS="linux" ;;
    *)      echo "error: unsupported OS $(uname -s)" >&2; exit 1 ;;
esac
case "$(uname -m)" in
    arm64|aarch64) ARCH="arm64" ;;
    x86_64|amd64)  ARCH="x64" ;;
    *)             echo "error: unsupported arch $(uname -m)" >&2; exit 1 ;;
esac
PLATFORM="${OS}-${ARCH}"

# Resolve Android SDK before overriding HOME so the stranger inherits only ANDROID_HOME.
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK_DIR" ]]; then
    for candidate in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk" "/usr/local/lib/android/sdk"; do
        if [[ -d "$candidate" ]]; then
            SDK_DIR="$candidate"
            break
        fi
    done
fi
if [[ -z "$SDK_DIR" || ! -d "$SDK_DIR" ]]; then
    echo "error: Android SDK not found (set ANDROID_HOME)" >&2
    exit 1
fi

# Short paths under /tmp keep Unix domain socket paths well under macOS's 104-byte sun_path limit.
STRANGER_CROW_HOME="$(mktemp -d /tmp/cr-XXXXXX)"
STRANGER_HOME="$(mktemp -d /tmp/ch-XXXXXX)"
WORK_DIR="$(mktemp -d /tmp/cw-XXXXXX)"
DAEMON_PID=""
PROXY_PID=""

cleanup() {
    if [[ -n "$PROXY_PID" ]] && kill -0 "$PROXY_PID" 2>/dev/null; then
        kill "$PROXY_PID" 2>/dev/null || true
    fi
    if [[ -f "$STRANGER_CROW_HOME/daemon.json" ]]; then
        DAEMON_PID="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get("pid",""))' "$STRANGER_CROW_HOME/daemon.json" 2>/dev/null || true)"
    fi
    if [[ -x "$STRANGER_CROW_HOME/bin/crow" ]]; then
        HOME="$STRANGER_HOME" CROW_HOME="$STRANGER_CROW_HOME" "$STRANGER_CROW_HOME/bin/crow" daemon stop >/dev/null 2>&1 || true
    fi
    if [[ -n "$DAEMON_PID" ]] && kill -0 "$DAEMON_PID" 2>/dev/null; then
        kill "$DAEMON_PID" 2>/dev/null || true
        # A daemon still shutting down writes into CROW_HOME while rm walks it,
        # and the rm then fails with "Directory not empty" after a passing run.
        for _ in $(seq 1 50); do
            kill -0 "$DAEMON_PID" 2>/dev/null || break
            sleep 0.2
        done
        kill -9 "$DAEMON_PID" 2>/dev/null || true
    fi
    # Anything else still running from the stranger's CROW_HOME (a compiler
    # daemon the crow daemon spawned) would keep writing there too.
    pkill -f "$STRANGER_CROW_HOME" 2>/dev/null || true
    # Gradle and the daemon can leave late writers behind; retry instead of
    # failing a run whose checks all passed.
    for _ in 1 2 3 4 5; do
        rm -rf "$STRANGER_CROW_HOME" "$STRANGER_HOME" "$WORK_DIR" 2>/dev/null && return 0
        sleep 1
    done
    rm -rf "$STRANGER_CROW_HOME" "$STRANGER_HOME" "$WORK_DIR"
}
trap cleanup EXIT INT TERM

EXTRA_MAVEN_URI=""
ALLOW_INSECURE_GRADLE=0
# Gradle resolves Crow plugins/libraries from https://maven.crow.build in public mode (which
# `crow new --gradle` writes automatically; here we test a plain `crow new` project + Gradle).
GRADLE_EXTRA_URI=""

if [[ "$PUBLIC_MODE" -eq 1 ]]; then
    echo "=== 1. Public post-release smoke (version=$VERSION, platform=$PLATFORM) ==="
    if [[ "$VERSION" == *-* ]]; then
        INSTALL_URL="${CROW_INSTALL_URL:-https://rc.crow.build/install.sh}"
        echo "Installing pre-release v$VERSION via $INSTALL_URL (CROW_VERSION=$VERSION)..."
        curl -fsSL "$INSTALL_URL" | env -i \
            HOME="$STRANGER_HOME" \
            PATH="/usr/bin:/bin:/usr/sbin:/sbin:/opt/homebrew/bin:/usr/local/bin" \
            SHELL="/bin/sh" \
            CROW_HOME="$STRANGER_CROW_HOME" \
            CROW_VERSION="$VERSION" \
            sh
    else
        INSTALL_URL="${CROW_INSTALL_URL:-https://crow.build/install.sh}"
        echo "Installing latest stable v$VERSION via $INSTALL_URL (default latest)..."
        curl -fsSL "$INSTALL_URL" | env -i \
            HOME="$STRANGER_HOME" \
            PATH="/usr/bin:/bin:/usr/sbin:/sbin:/opt/homebrew/bin:/usr/local/bin" \
            SHELL="/bin/sh" \
            CROW_HOME="$STRANGER_CROW_HOME" \
            sh
    fi
elif [[ -n "$MAVEN_REPO_DIR" ]]; then
    if [[ -z "$CLI_DIST_DIR" || ! -d "$CLI_DIST_DIR" || ! -d "$MAVEN_REPO_DIR" ]]; then
        echo "error: --maven-repo-dir needs an existing directory and --cli-dist-dir" >&2
        exit 2
    fi
    MAVEN_REPO_DIR="$(cd "$MAVEN_REPO_DIR" && pwd)"
    EXTRA_MAVEN_URI="file://${MAVEN_REPO_DIR}"
    echo "=== 1. Install crow CLI via site/public/install.sh from draft archive dir (rc, libraries from $MAVEN_REPO_DIR) ==="
    env -i \
        HOME="$STRANGER_HOME" \
        PATH="/usr/bin:/bin:/usr/sbin:/sbin:/opt/homebrew/bin:/usr/local/bin" \
        SHELL="/bin/sh" \
        CROW_HOME="$STRANGER_CROW_HOME" \
        CROW_VERSION="$VERSION" \
        CROW_RELEASE_BASE_URL="file://$CLI_DIST_DIR" \
        sh "$REPO_ROOT/site/public/install.sh"
elif [[ -n "$CENTRAL_DEPLOYMENT_URL" ]]; then
    if [[ -z "$CLI_DIST_DIR" || ! -d "$CLI_DIST_DIR" ]]; then
        echo "error: --cli-dist-dir is required with --central-deployment-url" >&2
        exit 2
    fi
    if [[ -z "${MAVEN_CENTRAL_USERNAME:-}" || -z "${MAVEN_CENTRAL_PASSWORD:-}" ]]; then
        echo "error: MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD are required for Central proxy" >&2
        exit 2
    fi
    echo "=== 1. Starting authenticated localhost proxy for Central VALIDATED deployment ==="
    PORT_FILE="$WORK_DIR/proxy-port.txt"
    python3 - "$CENTRAL_DEPLOYMENT_URL" "$PORT_FILE" <<'PY' &
import base64, http.server, os, socketserver, sys, urllib.error, urllib.request

upstream = sys.argv[1].rstrip("/")
port_file = sys.argv[2]
token = base64.b64encode(
    f"{os.environ['MAVEN_CENTRAL_USERNAME']}:{os.environ['MAVEN_CENTRAL_PASSWORD']}".encode("utf-8")
).decode("ascii")

class Proxy(http.server.BaseHTTPRequestHandler):
    def _forward(self, method):
        target = f"{upstream}{self.path}"
        req = urllib.request.Request(target, method=method, headers={
            "Authorization": f"Bearer {token}",
            "User-Agent": "crow-stranger-proxy/1.0",
        })
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                data = b"" if method == "HEAD" else resp.read()
                self.send_response(resp.status)
                ct = resp.headers.get("Content-Type")
                if ct:
                    self.send_header("Content-Type", ct)
                self.send_header("Content-Length", str(len(data) if method != "HEAD" else resp.headers.get("Content-Length", "0")))
                self.end_headers()
                if method != "HEAD":
                    self.wfile.write(data)
        except urllib.error.HTTPError as e:
            self.send_response(e.code)
            self.end_headers()
        except Exception:
            self.send_response(502)
            self.end_headers()

    def do_GET(self):
        self._forward("GET")

    def do_HEAD(self):
        self._forward("HEAD")

    def log_message(self, fmt, *args):
        pass

class ThreadedHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True

srv = ThreadedHTTPServer(("127.0.0.1", 0), Proxy)
open(port_file, "w", encoding="utf-8").write(str(srv.server_address[1]))
srv.serve_forever()
PY
    PROXY_PID=$!
    for _ in $(seq 1 50); do
        if [[ -s "$PORT_FILE" ]]; then break; fi
        sleep 0.1
    done
    if [[ ! -s "$PORT_FILE" ]]; then
        echo "error: localhost Central proxy failed to start" >&2
        exit 1
    fi
    PROXY_PORT="$(cat "$PORT_FILE")"
    EXTRA_MAVEN_URI="http://127.0.0.1:${PROXY_PORT}"
    ALLOW_INSECURE_GRADLE=1
    echo "Localhost Central proxy listening on $EXTRA_MAVEN_URI (PID $PROXY_PID)"

    echo "=== 2. Install crow CLI via site/public/install.sh from draft archive dir ==="
    env -i \
        HOME="$STRANGER_HOME" \
        PATH="/usr/bin:/bin:/usr/sbin:/sbin:/opt/homebrew/bin:/usr/local/bin" \
        SHELL="/bin/sh" \
        CROW_HOME="$STRANGER_CROW_HOME" \
        CROW_VERSION="$VERSION" \
        CROW_RELEASE_BASE_URL="file://$CLI_DIST_DIR" \
        sh "$REPO_ROOT/site/public/install.sh"
else
    DIST_DIR="$WORK_DIR/dist"
    echo "=== 1. Stage published Maven artifacts & build CLI archive ($VERSION, $PLATFORM) ==="
    gradle cleanLocalStaging
    gradle validateLocalStaging :crow-build:installDist -Pcrow.version="$VERSION"
    (cd crow-cli && CROW_VERSION="$VERSION" cargo build --release)
    ./scripts/package-cli.sh \
        "$VERSION" \
        "$PLATFORM" \
        "$REPO_ROOT/crow-cli/target/release/crow" \
        "$REPO_ROOT/crow-build/build/install/crow-daemon/lib" \
        "$DIST_DIR"

    EXTRA_MAVEN_URI="file://${REPO_ROOT}/build/local-maven-repo"

    echo "=== 2. Install crow CLI via site/public/install.sh into fresh CROW_HOME ($STRANGER_CROW_HOME) ==="
    env -i \
        HOME="$STRANGER_HOME" \
        PATH="/usr/bin:/bin:/usr/sbin:/sbin:/opt/homebrew/bin:/usr/local/bin" \
        SHELL="/bin/sh" \
        CROW_HOME="$STRANGER_CROW_HOME" \
        CROW_VERSION="$VERSION" \
        CROW_RELEASE_BASE_URL="file://$DIST_DIR" \
        sh "$REPO_ROOT/site/public/install.sh"
fi

test -x "$STRANGER_CROW_HOME/bin/crow"
test ! -e "$STRANGER_HOME/.m2"
PUBLIC_SKILLS="crow-app crow-core crow-data crow-design-systems crow-navigation crow-testing"
for skill in $PUBLIC_SKILLS; do
    test -f "$STRANGER_CROW_HOME/skills/$skill/SKILL.md"
    grep -q "version: \"$VERSION\"" "$STRANGER_CROW_HOME/skills/$skill/SKILL.md"
done
test ! -e "$STRANGER_CROW_HOME/skills/crow-contributing"

STRANGER_PATH="$STRANGER_CROW_HOME/bin:$PATH"
run_stranger() {
    HOME="$STRANGER_HOME" \
    CROW_HOME="$STRANGER_CROW_HOME" \
    ANDROID_HOME="$SDK_DIR" \
    ANDROID_SDK_ROOT="$SDK_DIR" \
    ANDROID_USER_HOME="$STRANGER_HOME/.android" \
    PATH="$STRANGER_PATH" \
    "$@"
}

echo "=== 3. crow --version, crow new hello & bundled skills ==="
GOT_VER="$(run_stranger crow --version | tr -d '\r\n')"
echo "$GOT_VER"
if [[ "$GOT_VER" != "crow $VERSION" ]]; then
    echo "error: expected 'crow $VERSION', got '$GOT_VER'" >&2
    exit 1
fi

mkdir -p "$WORK_DIR/projects"
NEW_OUT="$(cd "$WORK_DIR/projects" && run_stranger crow new hello)"
printf '%s\n' "$NEW_OUT"
if ! printf '%s\n' "$NEW_OUT" | grep -q "crow skills update"; then
    echo "error: crow new output did not mention installed agent skills" >&2
    exit 1
fi

HELLO_DIR="$WORK_DIR/projects/hello"
test -f "$HELLO_DIR/crow.jsonc"
for skill in $PUBLIC_SKILLS; do
    test -f "$HELLO_DIR/.agents/skills/$skill/SKILL.md"
    test -f "$HELLO_DIR/.claude/skills/$skill/SKILL.md"
    grep -q "version: \"$VERSION\"" "$HELLO_DIR/.agents/skills/$skill/SKILL.md"
    grep -q "version: \"$VERSION\"" "$HELLO_DIR/.claude/skills/$skill/SKILL.md"
done
test ! -e "$HELLO_DIR/.agents/skills/crow-contributing"
test ! -e "$HELLO_DIR/.claude/skills/crow-contributing"

LIST_OUT="$(cd "$HELLO_DIR" && run_stranger crow skills list)"
printf '%s\n' "$LIST_OUT"
printf '%s\n' "$LIST_OUT" | grep -q "crow-core"
printf '%s\n' "$LIST_OUT" | grep -q "installed ($VERSION)"
(cd "$HELLO_DIR" && run_stranger crow skills update) | grep -q "already up to date"

(cd "$WORK_DIR/projects" && run_stranger crow new hello-noskills --no-skills) >/dev/null
NOSKILLS_DIR="$WORK_DIR/projects/hello-noskills"
test ! -e "$NOSKILLS_DIR/.agents/skills"
test ! -e "$NOSKILLS_DIR/.claude/skills"
(cd "$NOSKILLS_DIR" && run_stranger crow skills add crow-core) >/dev/null
test -f "$NOSKILLS_DIR/.agents/skills/crow-core/SKILL.md"
test -f "$NOSKILLS_DIR/.claude/skills/crow-core/SKILL.md"
test ! -e "$NOSKILLS_DIR/.agents/skills/crow-data"
if grep -qi "mavenLocal" "$HELLO_DIR/crow.jsonc"; then
    echo "error: crow new generated crow.jsonc referencing mavenLocal" >&2
    cat "$HELLO_DIR/crow.jsonc" >&2
    exit 1
fi
if ! grep -q "\"crow\": \"$VERSION\"" "$HELLO_DIR/crow.jsonc"; then
    echo "error: crow new generated crow.jsonc without expected crow version '$VERSION'" >&2
    cat "$HELLO_DIR/crow.jsonc" >&2
    exit 1
fi

GRADLE_DIR="$WORK_DIR/projects/hello-gradle"
cp -R "$HELLO_DIR" "$GRADLE_DIR"

if [[ "$PUBLIC_MODE" -eq 1 ]]; then
    GRADLE_EXTRA_URI="https://maven.crow.build"
fi

if [[ -n "$EXTRA_MAVEN_URI" ]]; then
    GRADLE_EXTRA_URI="$EXTRA_MAVEN_URI"
    python3 - "$HELLO_DIR/crow.jsonc" "$EXTRA_MAVEN_URI" <<'PY'
import re, sys
path, repo = sys.argv[1], sys.argv[2]
text = open(path, encoding="utf-8").read()
line = f'"repositories": ["{repo}", "mavenCentral", "google"],'
# A pre-release crow new already lists repositories (maven.crow.build): replace that line.
new, n = re.subn(r'"repositories"\s*:\s*\[[^\]]*\],?', line, text, count=1)
if n == 0:
    idx = text.rfind("}")
    assert idx != -1
    new = text[:idx] + "\n  " + line + "\n" + text[idx:]
open(path, "w", encoding="utf-8").write(new)
PY
fi

verify_apk() {
    local apk="$1"
    local label="$2"
    test -s "$apk"
    python3 - "$apk" "$label" <<'PY'
import sys, zipfile
apk, label = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk) as zf:
    names = set(zf.namelist())
for req in ("AndroidManifest.xml", "classes.dex"):
    if req not in names:
        raise SystemExit(f"error: {label} ({apk}) missing {req}")
print(f"Verified {label}: {apk} ({len(names)} entries)")
PY
}

echo "=== 4. crow build & crow test (zero mavenLocal, fresh CROW_HOME) ==="
(cd "$HELLO_DIR" && run_stranger crow build)
CLI_APK="$HELLO_DIR/.crow/build/android/debug/hello-debug.apk"
verify_apk "$CLI_APK" "CLI APK"

(cd "$HELLO_DIR" && run_stranger crow test)
test ! -e "$STRANGER_HOME/.m2"

echo "=== 5. Gradle build applying published build.crow.app:$VERSION ==="
mkdir -p "$STRANGER_HOME/.gradle"
if [[ -n "${JAVA_HOME_17_X64:-}" || -n "${JAVA_HOME_21_X64:-}" ]]; then
    echo "org.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_21_X64" > "$STRANGER_HOME/.gradle/gradle.properties"
fi

EXTRA_REPO_KTS=""
if [[ -n "$GRADLE_EXTRA_URI" ]]; then
    # It only ever holds build.crow artifacts: filter it the way generated projects do.
    if [[ "$ALLOW_INSECURE_GRADLE" -eq 1 ]]; then
        EXTRA_REPO_KTS="        maven { url = uri(\"$GRADLE_EXTRA_URI\"); isAllowInsecureProtocol = true; content { includeGroupAndSubgroups(\"build.crow\") } }"
    else
        EXTRA_REPO_KTS="        maven { url = uri(\"$GRADLE_EXTRA_URI\"); content { includeGroupAndSubgroups(\"build.crow\") } }"
    fi
fi

cat > "$GRADLE_DIR/settings.gradle.kts" <<EOF
pluginManagement {
    repositories {
$EXTRA_REPO_KTS
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
$EXTRA_REPO_KTS
        google()
        mavenCentral()
    }
}

rootProject.name = "hello-gradle"
EOF

cat > "$GRADLE_DIR/build.gradle.kts" <<EOF
plugins {
    id("com.android.application") version "$AGP_VERSION"
    id("build.crow.app") version "$VERSION"
}
EOF

(
    cd "$GRADLE_DIR" && \
    HOME="$STRANGER_HOME" \
    GRADLE_USER_HOME="$STRANGER_HOME/.gradle" \
    ANDROID_HOME="$SDK_DIR" \
    ANDROID_SDK_ROOT="$SDK_DIR" \
    ANDROID_USER_HOME="$STRANGER_HOME/.android" \
    gradle --no-daemon assembleDebug
)

GRADLE_APK="$GRADLE_DIR/build/outputs/apk/debug/hello-gradle-debug.apk"
verify_apk "$GRADLE_APK" "Gradle APK"

echo "=== 6. Plain Gradle (no crow.jsonc), as docs/start/installation.mdx shows ==="
# build.crow.app without a manifest must wire crow-compiler itself, and the BOM on
# `implementation` must reach test dependencies: a headless crow-ui-test test that renders the
# starter and taps it proves both (it only renders if Crow's compiler ran).
PLAIN_DIR="$WORK_DIR/projects/hello-plain"
mkdir -p "$PLAIN_DIR"
cp -R "$HELLO_DIR/src" "$PLAIN_DIR/src"
sed 's/rootProject.name = "hello-gradle"/rootProject.name = "hello-plain"/' \
    "$GRADLE_DIR/settings.gradle.kts" > "$PLAIN_DIR/settings.gradle.kts"
cat > "$PLAIN_DIR/build.gradle.kts" <<EOF
plugins {
    id("com.android.application") version "$AGP_VERSION"
    id("build.crow.app") version "$VERSION"
}

android {
    namespace = "com.example.hello"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.hello"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform("build.crow:crow-bom:$VERSION"))
    implementation("build.crow:crow-ui")
    implementation("build.crow:crow-material3")

    testImplementation(kotlin("test-junit"))
    testImplementation("build.crow:crow-ui-test")
}
EOF
mkdir -p "$PLAIN_DIR/src/test/resources" "$PLAIN_DIR/src/test/kotlin/com/example/hello/home"
printf 'sdk=34\ngraphicsMode=NATIVE\n' > "$PLAIN_DIR/src/test/resources/robolectric.properties"
cat > "$PLAIN_DIR/src/test/kotlin/com/example/hello/home/HomeScreenUiTest.kt" <<'EOF'
package com.example.hello.home

import crow.ui.test.headless
import kotlin.test.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HomeScreenUiTest {
    @Test
    fun tappingTheButtonCounts() {
        headless { HomeScreen() }.use { app ->
            app.settle()
            app.tap("Increment")
            app.settle()
            assertNotNull(app.findOrNull("Count: 1"), app.dump())
        }
    }
}
EOF
(
    cd "$PLAIN_DIR" && \
    HOME="$STRANGER_HOME" \
    GRADLE_USER_HOME="$STRANGER_HOME/.gradle" \
    ANDROID_HOME="$SDK_DIR" \
    ANDROID_SDK_ROOT="$SDK_DIR" \
    ANDROID_USER_HOME="$STRANGER_HOME/.android" \
    gradle --no-daemon assembleDebug testDebugUnitTest
)
PLAIN_APK="$PLAIN_DIR/build/outputs/apk/debug/hello-plain-debug.apk"
verify_apk "$PLAIN_APK" "plain Gradle APK"
PLAIN_MANIFEST="$(find "$PLAIN_DIR/build/intermediates" -path '*debug*' -path '*merged*' -name AndroidManifest.xml | head -1)"
if ! grep -q "android.intent.action.MAIN" "$PLAIN_MANIFEST"; then
    echo "error: the plain Gradle app has no launcher activity ($PLAIN_MANIFEST)" >&2
    exit 1
fi

echo "=== Stranger test PASSED ==="
