#!/usr/bin/env bash
# Release preflight checks (docs/proposal/RELEASES.md):
#   - Version agreement across tag, gradle.properties, Cargo.toml, crow --version, crow-build jar
#     manifest (crow new template version), and dated changelog entry (no -SNAPSHOT).
#   - Full Central Portal validation on the staged Maven repo: POM fields, no mavenLocal/project
#     deps, every build.crow dep in this release, external deps resolve on Central/Google, sources +
#     javadoc + .md5 + .sha1 + .asc (incl. .module), build.crow.{app,routes} plugin markers, and
#     crow-bom == exact set of published library modules.
#   - Verifies EVERY .asc signature with `gpg --verify` against the PRIMARY key fingerprint and
#     checks public key presence on keyserver.ubuntu.com and keys.openpgp.org (skippable with --offline).
#   - install.sh / package-cli.sh archive name parity, daemon stop on upgrade, site/public/_headers,
#     POSIX sh / shellcheck hygiene, .gitattributes LF rules, and executable bits on scripts/*.sh.

set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "$0")" && pwd)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd)"
cd "$REPO_ROOT"

VERSION=""
TAG=""
STAGING_DIR="$REPO_ROOT/build/local-maven-repo"
CROW_BIN=""
CLI_DIST_DIR=""
REQUIRE_SIGNING=0
OFFLINE=0

while [[ $# -gt 0 ]]; do
    case "$1" in
        --version)         VERSION="${2#v}"; shift 2 ;;
        --tag)             TAG="$2"; shift 2 ;;
        --staging-dir)     STAGING_DIR="$2"; shift 2 ;;
        --crow-bin)        CROW_BIN="$2"; shift 2 ;;
        --cli-dist-dir)    CLI_DIST_DIR="$2"; shift 2 ;;
        --require-signing) REQUIRE_SIGNING=1; shift ;;
        --offline)         OFFLINE=1; shift ;;
        *)
            echo "Unknown argument: $1" >&2
            exit 2
            ;;
    esac
done

GRADLE_VERSION="$(awk -F= '$1 == "crow.version" { print $2; exit }' gradle.properties | tr -d '[:space:]')"
CARGO_VERSION="$(awk -F'"' '/^version[[:space:]]*=/ { print $2; exit }' crow-cli/Cargo.toml)"
if [[ -z "$VERSION" ]]; then
    VERSION="$GRADLE_VERSION"
fi
BASE_VERSION="${VERSION%%-*}"

echo "=== Release Preflight (version=$VERSION, base=$BASE_VERSION, staging=$STAGING_DIR, offline=$OFFLINE) ==="

if [[ -z "$VERSION" || "$VERSION" == *-SNAPSHOT ]]; then
    echo "FAIL: release version must be non-empty and not a SNAPSHOT (got '$VERSION')" >&2
    exit 1
fi

if [[ -n "$TAG" && "${TAG#v}" != "$VERSION" ]]; then
    echo "FAIL: tag '$TAG' does not match release version '$VERSION'" >&2
    exit 1
fi

# Tag base version (X.Y.Z for X.Y.Z, X.Y.Z-rc.N, or X.Y.Z-dryrun.N) must match gradle.properties and Cargo.toml
# (or gradle.properties/Cargo.toml may already be stamped with the exact full version during CI builds).
if [[ "$GRADLE_VERSION" != "$BASE_VERSION" && "$GRADLE_VERSION" != "$VERSION" ]]; then
    echo "FAIL: gradle.properties crow.version='$GRADLE_VERSION' != base '$BASE_VERSION' (or '$VERSION')" >&2
    exit 1
fi
if [[ "$CARGO_VERSION" != "$BASE_VERSION" && "$CARGO_VERSION" != "$VERSION" ]]; then
    echo "FAIL: crow-cli/Cargo.toml version='$CARGO_VERSION' != base '$BASE_VERSION' (or '$VERSION')" >&2
    exit 1
fi

if [[ -n "$CROW_BIN" && -x "$CROW_BIN" ]]; then
    BIN_VER="$("$CROW_BIN" --version | tr -d '\r\n')"
    if [[ "$BIN_VER" != "crow $VERSION" ]]; then
        echo "FAIL: $CROW_BIN --version returned '$BIN_VER' (expected 'crow $VERSION')" >&2
        exit 1
    fi
    echo "  [OK] CLI binary version: $BIN_VER"
fi

# Verify crow new template has no hardcoded stale preview version or mavenLocal.
if grep -qE '0\.1\.0-preview|mavenLocal' crow-build/src/main/kotlin/crow/build/templates/ProjectScaffolder.kt; then
    echo "FAIL: ProjectScaffolder.kt contains stale preview version or mavenLocal reference" >&2
    exit 1
fi
echo "  [OK] crow new template clean (no mavenLocal or stale preview version)"

# Verify dated changelog entry exists for the base version (one entry per stable X.Y.Z; rc notes link to it).
python3 - "$BASE_VERSION" <<'PY'
import glob, re, sys
version = sys.argv[1]
matched = False
for path in sorted(glob.glob("site/content/changelog/*.mdx")):
    text = open(path, encoding="utf-8").read()
    m = re.match(r"^---\n(.*?)\n---", text, re.S)
    if not m:
        continue
    fm = m.group(1)
    has_ver = re.search(rf"^\s*version:\s*['\"]?{re.escape(version)}['\"]?\s*$", fm, re.M)
    has_date = re.search(r"^\s*date:\s*\d{4}-\d{2}-\d{2}", fm, re.M)
    if has_ver:
        if not has_date:
            raise SystemExit(f"FAIL: changelog {path} matches version {version} but has no valid date")
        print(f"  [OK] Changelog entry verified: {path} (version {version})")
        matched = True
        break
if not matched:
    raise SystemExit(f"FAIL: no dated changelog entry found in site/content/changelog/*.mdx for version {version}")
PY

# The docs show exact versions in install and project snippets; nothing rewrites them at release,
# so a release whose docs still name an older Crow or Kotlin would teach readers the wrong setup.
KOTLIN_PIN="$(awk -F'"' '/^kotlin[[:space:]]*=/ { print $2; exit }' gradle/libs.versions.toml)"
python3 - "$BASE_VERSION" "$KOTLIN_PIN" <<'PY'
import glob, re, sys
crow, kotlin = sys.argv[1], sys.argv[2]
V = r"(\d+\.\d+\.\d+(?:-[0-9A-Za-z.]+)?)"
crow_patterns = [
    rf'id\("build\.crow\.(?:app|routes)"\) version "{V}"',
    rf"build\.crow:crow-[a-z0-9-]+:{V}",
    rf'"crow": "{V}"',
    rf'"version": "{V}", "jvmTarget"',
    rf"Crow is currently at `{V}`",
    rf"under group `build\.crow`, version `{V}`",
    rf"Available Maven coordinates \(`{V}`\)",
    rf"All libraries share version `{V}`",
    rf"^\s*crow {V}\s*$",
    rf'compiler plugin version \(`"{V}"`\)',
]
kotlin_patterns = [
    rf"bundles Kotlin `{V}`",
    rf'"org\.jetbrains\.kotlin:kotlin-test-junit": "{V}"',
]
stale = []
for path in sorted(glob.glob("site/content/docs/**/*.mdx", recursive=True)):
    for n, line in enumerate(open(path, encoding="utf-8"), 1):
        for patterns, want, what in ((crow_patterns, crow, "Crow"), (kotlin_patterns, kotlin, "Kotlin")):
            for pat in patterns:
                for found in re.findall(pat, line):
                    if found != want:
                        stale.append(f"{path}:{n}: {what} {found}, expected {want}")
if stale:
    raise SystemExit("FAIL: the docs show versions other than this release's:\n  " + "\n  ".join(stale))
print(f"  [OK] Docs show Crow {crow} and Kotlin {kotlin}")
PY

# Verify executable bits on scripts/*.sh (and gradlew if present) and .gitattributes LF rules.
for s in scripts/*.sh; do
    if [[ ! -x "$s" ]]; then
        echo "FAIL: $s is not executable (+x)" >&2
        exit 1
    fi
done
if [[ -f gradlew && ! -x gradlew ]]; then
    echo "FAIL: gradlew is not executable (+x)" >&2
    exit 1
fi
if [[ ! -f .gitattributes ]] || ! grep -q '^\*\.sh text eol=lf' .gitattributes || ! grep -q '^gradlew text eol=lf' .gitattributes; then
    echo "FAIL: .gitattributes must enforce eol=lf for *.sh and gradlew" >&2
    exit 1
fi
echo "  [OK] Executable bits on scripts/*.sh and .gitattributes LF rules verified"

# Verify site/public/_headers serves /install.sh as text/plain with no-cache.
if [[ ! -f site/public/_headers ]] || \
   ! grep -q '^/install\.sh$' site/public/_headers || \
   ! grep -q 'Content-Type: text/plain; charset=utf-8' site/public/_headers || \
   ! grep -q 'Cache-Control: no-cache' site/public/_headers; then
    echo "FAIL: site/public/_headers must configure text/plain; charset=utf-8 and Cache-Control: no-cache for /install.sh" >&2
    exit 1
fi
echo "  [OK] site/public/_headers verified for /install.sh"

# Verify install.sh & package-cli.sh archive naming parity, daemon stop on upgrade, and shell syntax.
sh -n site/public/install.sh
sh -n scripts/package-cli.sh
sh -n scripts/test-install.sh
if command -v shellcheck >/dev/null 2>&1; then
    shellcheck -s sh site/public/install.sh scripts/package-cli.sh scripts/test-install.sh
    echo "  [OK] shellcheck -s sh clean"
else
    echo "  [OK] POSIX sh -n clean (shellcheck not installed locally)"
fi
# shellcheck disable=SC2016
grep -q 'ARCHIVE="crow-v${VERSION}-${OS}-${ARCH}.tar.gz"' site/public/install.sh
# shellcheck disable=SC2016
grep -q 'ARCHIVE_NAME="crow-v${VERSION}-${PLATFORM}.tar.gz"' scripts/package-cli.sh
grep -q 'SHA256SUMS.txt' site/public/install.sh
grep -q 'SHA256SUMS.txt' scripts/package-cli.sh
grep -q 'daemon stop' site/public/install.sh
# shellcheck disable=SC2016
grep -q '${EXTRACT_DIR}/skills' site/public/install.sh
# shellcheck disable=SC2016
grep -q '$STAGE_DIR/skills' scripts/package-cli.sh
echo "  [OK] install.sh and package-cli.sh parity, daemon-stop, and skills layout verified"

# Verify CLI release archives (when provided via --cli-dist-dir) contain bin/crow, lib/, and stamped public skills/.
if [[ -n "$CLI_DIST_DIR" ]]; then
    python3 - "$CLI_DIST_DIR" "$VERSION" <<'PY'
import glob, os, re, sys, tarfile

dist_dir, version = sys.argv[1], sys.argv[2]
archives = sorted(glob.glob(os.path.join(dist_dir, f"crow-v{version}-*.tar.gz")))
if not archives:
    raise SystemExit(f"FAIL: no crow-v{version}-*.tar.gz archives found in {dist_dir}")

def parse_meta(text):
    lines = text.splitlines()
    if not lines or lines[0].strip() != "---":
        return {}
    in_meta = False
    meta = {}
    for line in lines[1:]:
        s = line.strip()
        if s in ("---", "..."):
            break
        if not s or s.startswith("#"):
            continue
        if not line[0].isspace():
            in_meta = bool(re.match(r"^metadata:\s*(#.*)?$", line))
            continue
        if in_meta and ":" in line:
            k, v = line.split(":", 1)
            meta[k.strip()] = v.split("#", 1)[0].strip().strip("\"'")
    return meta

expected_public = set()
expected_internal = set()
skills_root = ".agents/skills"
for entry in sorted(os.listdir(skills_root)):
    md = os.path.join(skills_root, entry, "SKILL.md")
    if not os.path.isfile(md):
        continue
    meta = parse_meta(open(md, encoding="utf-8").read())
    if meta.get("internal", "").lower() == "true":
        expected_internal.add(entry)
    else:
        expected_public.add(entry)

if not expected_public:
    raise SystemExit("FAIL: no public skills found under .agents/skills")

for archive in archives:
    with tarfile.open(archive, "r:gz") as tf:
        members = {m.name.lstrip("./"): m for m in tf.getmembers()}
        if "bin/crow" not in members:
            raise SystemExit(f"FAIL: {archive} missing bin/crow")
        jars = [n for n in members if n.startswith("lib/") and n.endswith(".jar")]
        if not any(os.path.basename(j).startswith("crow-build") for j in jars):
            raise SystemExit(f"FAIL: {archive} missing lib/crow-build*.jar")
        if not any(os.path.basename(j).startswith("crow-compiler") for j in jars):
            raise SystemExit(f"FAIL: {archive} missing lib/crow-compiler*.jar")

        bundled_skills = {}
        for name, member in members.items():
            parts = name.split("/")
            if len(parts) == 3 and parts[0] == "skills" and parts[2] == "SKILL.md" and member.isfile():
                bundled_skills[parts[1]] = tf.extractfile(member).read().decode("utf-8")

        if set(bundled_skills.keys()) != expected_public:
            raise SystemExit(
                f"FAIL: {archive} skills {sorted(bundled_skills.keys())} != expected public {sorted(expected_public)}"
            )
        leaked = expected_internal & set(bundled_skills.keys())
        if leaked:
            raise SystemExit(f"FAIL: {archive} bundled internal skill(s): {sorted(leaked)}")
        for sname, text in sorted(bundled_skills.items()):
            meta = parse_meta(text)
            if meta.get("framework") != "crow":
                raise SystemExit(f"FAIL: {archive} skills/{sname}/SKILL.md missing metadata.framework: crow")
            if meta.get("version") != version:
                raise SystemExit(
                    f"FAIL: {archive} skills/{sname}/SKILL.md has metadata.version={meta.get('version')!r}, expected {version!r}"
                )

print(f"  [OK] Verified {len(archives)} CLI archive(s) in {dist_dir} (bin/crow, lib/, {len(expected_public)} stamped public skills)")
PY
fi

# Deep Maven staging validation (POMs, deps, BOM parity, markers, checksums, signatures, crow-build manifest).
python3 - "$STAGING_DIR" "$VERSION" "$REQUIRE_SIGNING" "$OFFLINE" <<'PY'
import hashlib, os, subprocess, sys, time, xml.etree.ElementTree as ET, zipfile

staging_dir, version, require_signing_s, offline_s = sys.argv[1:5]
require_signing = require_signing_s == "1"
offline = offline_s == "1"

if not os.path.isdir(staging_dir):
    raise SystemExit(f"FAIL: staging directory does not exist: {staging_dir}")

NS = "{http://maven.apache.org/POM/4.0.0}"
PRIMARY_EXTS = (".pom", ".module", ".jar", ".aar")
CHECKSUM_EXTS = (".md5", ".sha1", ".sha256", ".sha512")

def text_of(el, tag):
    child = el.find(f"{NS}{tag}")
    return child.text.strip() if child is not None and child.text else ""

def is_primary(name):
    if name.startswith("maven-metadata.xml") or name.endswith(".asc") or name.endswith(CHECKSUM_EXTS):
        return False
    return name.endswith(PRIMARY_EXTS)

def digest_hex(path, algo):
    h = hashlib.new(algo)
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()

errors = []
poms = []
any_asc = False
for root, _, files in os.walk(staging_dir):
    for fn in sorted(files):
        full = os.path.join(root, fn)
        if fn.endswith(".asc"):
            any_asc = True
        if fn.endswith(".pom"):
            poms.append(full)

if not poms:
    raise SystemExit(f"FAIL: no .pom files found under {staging_dir}")

check_sigs = require_signing or any_asc
published = {}  # (group, artifact) -> (version, packaging, pom_root)
external_deps = set()  # (group, artifact, version)
crow_deps = []  # (owner, group, artifact, version)
bom_constraints = set()

for pom_path in sorted(poms):
    vdir = os.path.dirname(pom_path)
    rel = os.path.relpath(vdir, staging_dir).replace(os.sep, "/")
    parts = rel.split("/")
    if len(parts) < 3:
        errors.append(f"Unexpected Maven layout: {rel}")
        continue
    dver, dart, dgrp = parts[-1], parts[-2], ".".join(parts[:-2])
    coord = f"{dgrp}:{dart}:{dver}"

    if dgrp != "build.crow" and not dgrp.startswith("build.crow."):
        errors.append(f"{coord}: groupId outside verified namespace 'build.crow'")
    if dver != version:
        errors.append(f"{coord}: version != expected '{version}'")

    raw_pom = open(pom_path, encoding="utf-8").read()
    if "mavenLocal" in raw_pom or "project(" in raw_pom or "file:/" in raw_pom:
        errors.append(f"{coord}: POM references forbidden mavenLocal/project/file path")

    tree = ET.fromstring(raw_pom)
    packaging = text_of(tree, "packaging") or "jar"
    published[(dgrp, dart)] = (dver, packaging, tree)

    for field in ("groupId", "artifactId", "version", "name", "description", "url"):
        if not text_of(tree, field):
            errors.append(f"{coord}: POM missing <{field}>")
    if text_of(tree, "groupId") != dgrp or text_of(tree, "artifactId") != dart or text_of(tree, "version") != dver:
        errors.append(f"{coord}: POM coordinates mismatch directory layout")

    licenses = tree.findall(f"{NS}licenses/{NS}license")
    if not licenses or any(not text_of(l, "name") or not text_of(l, "url") for l in licenses):
        errors.append(f"{coord}: POM missing valid <licenses>/<license>")
    devs = tree.findall(f"{NS}developers/{NS}developer")
    if not devs or any(not text_of(d, "name") and not text_of(d, "id") for d in devs):
        errors.append(f"{coord}: POM missing valid <developers>/<developer>")
    scm = tree.find(f"{NS}scm")
    if scm is None or not all(text_of(scm, t) for t in ("url", "connection", "developerConnection")):
        errors.append(f"{coord}: POM missing complete <scm>")

    if packaging != "pom":
        for fname in (f"{dart}-{dver}.{packaging}", f"{dart}-{dver}-sources.jar", f"{dart}-{dver}-javadoc.jar"):
            fp = os.path.join(vdir, fname)
            if not os.path.isfile(fp) or os.path.getsize(fp) == 0:
                errors.append(f"{coord}: missing or empty {fname}")

    for fn in sorted(os.listdir(vdir)):
        fp = os.path.join(vdir, fn)
        if not os.path.isfile(fp) or not is_primary(fn):
            continue
        if fn.endswith(".module"):
            mod_text = open(fp, encoding="utf-8").read()
            if "mavenLocal" in mod_text or "file:/" in mod_text:
                errors.append(f"{coord}: .module references mavenLocal or file:/")
        for algo, suf in (("md5", ".md5"), ("sha1", ".sha1")):
            cf = fp + suf
            if not os.path.isfile(cf):
                errors.append(f"{coord}: missing {fn}{suf}")
            elif open(cf, encoding="utf-8").read().strip().lower() != digest_hex(fp, algo):
                errors.append(f"{coord}: {algo.upper()} mismatch for {fn}")
        if check_sigs:
            asc = fp + ".asc"
            if not os.path.isfile(asc) or os.path.getsize(asc) == 0:
                errors.append(f"{coord}: missing PGP signature {fn}.asc")
            elif not open(asc, encoding="utf-8").read().lstrip().startswith("-----BEGIN PGP SIGNATURE-----"):
                errors.append(f"{coord}: invalid PGP signature header in {fn}.asc")

    for dep in tree.findall(f"{NS}dependencies/{NS}dependency"):
        dg, da, dv = text_of(dep, "groupId"), text_of(dep, "artifactId"), text_of(dep, "version")
        if dg == "build.crow" or dg.startswith("build.crow."):
            crow_deps.append((coord, dg, da, dv))
        elif dg and da and dv:
            external_deps.add((dg, da, dv))

    if (dgrp, dart) == ("build.crow", "crow-bom"):
        for dep in tree.findall(f"{NS}dependencyManagement/{NS}dependencies/{NS}dependency"):
            dg, da, dv = text_of(dep, "groupId"), text_of(dep, "artifactId"), text_of(dep, "version")
            if dv != version:
                errors.append(f"crow-bom constraint {dg}:{da} has version '{dv}' != '{version}'")
            bom_constraints.add((dg, da))

# Check crow-build JAR manifest Implementation-Version matches version (drives crow new template).
cb_jar = os.path.join(staging_dir, "build", "crow", "crow-build", version, f"crow-build-{version}.jar")
if os.path.isfile(cb_jar):
    with zipfile.ZipFile(cb_jar) as zf:
        mf = zf.read("META-INF/MANIFEST.MF").decode("utf-8", errors="replace")
    if f"Implementation-Version: {version}" not in mf:
        errors.append(f"crow-build-{version}.jar MANIFEST.MF missing Implementation-Version: {version}")
else:
    errors.append(f"Missing crow-build jar at {cb_jar}")

# Check every build.crow dependency is in this release at this version.
for owner, dg, da, dv in crow_deps:
    if (dg, da) not in published:
        errors.append(f"{owner}: depends on unpublished Crow artifact {dg}:{da}:{dv}")
    elif dv and dv != version:
        errors.append(f"{owner}: depends on {dg}:{da}:{dv} (expected version {version})")

# Check plugin markers under build.crow.
for pid in ("build.crow.app", "build.crow.routes"):
    key = (pid, f"{pid}.gradle.plugin")
    if key not in published:
        errors.append(f"Missing Gradle plugin marker {pid}:{pid}.gradle.plugin:{version}")

# Check BOM lists exactly the published library modules (build.crow:* excluding crow-bom and crow-gradle-plugin).
expected_bom = {
    (g, a) for (g, a) in published.keys()
    if g == "build.crow" and a not in ("crow-bom", "crow-gradle-plugin")
}
missing_from_bom = expected_bom - bom_constraints
extra_in_bom = bom_constraints - expected_bom
if missing_from_bom:
    errors.append(f"crow-bom missing published module(s): {sorted(f'{g}:{a}' for g, a in missing_from_bom)}")
if extra_in_bom:
    errors.append(f"crow-bom contains unexpected module(s): {sorted(f'{g}:{a}' for g, a in extra_in_bom)}")

# Check external dependencies resolve on Maven Central or Google Maven.
if not offline:
    repos = (
        "https://repo1.maven.org/maven2",
        "https://dl.google.com/dl/android/maven2",
    )
    for dg, da, dv in sorted(external_deps):
        rel_pom = f"{dg.replace('.', '/')}/{da}/{dv}/{da}-{dv}.pom"
        found = False
        last_status = ""
        # Two rounds: a CDN can answer a one-off 404 for an artifact that exists, and a false
        # "missing dependency" would fail a release for nothing.
        for lookup_round in range(2):
          if found:
            break
          if lookup_round:
            time.sleep(5)
          for repo in repos:
              url = f"{repo}/{rel_pom}"
              for attempt in range(3):
                  res = subprocess.run(
                      ["curl", "-sS", "-o", os.devnull, "-w", "%{http_code}", "-I",
                       "--connect-timeout", "10", "--max-time", "20", url],
                      capture_output=True, text=True, check=False,
                  )
                  code = res.stdout.strip()
                  last_status = code or res.stderr.strip() or f"exit={res.returncode}"
                  if code == "200":
                      found = True
                      break
                  if code == "404":
                      break
                  time.sleep(0.5 * (attempt + 1))
              if found:
                  break
        if not found:
            errors.append(f"External dependency {dg}:{da}:{dv} did not resolve on Maven Central or Google Maven (last: {last_status})")

if errors:
    print(f"Preflight FAILED with {len(errors)} issue(s):", file=sys.stderr)
    for e in errors:
        print(f"  - {e}", file=sys.stderr)
    sys.exit(1)

print(f"  [OK] Validated {len(published)} staged publications, {len(bom_constraints)} BOM entries, and {len(external_deps)} external deps (offline={offline})")
PY

# Verify EVERY .asc signature against the PRIMARY GPG key fingerprint + keyserver check.
if [[ "$REQUIRE_SIGNING" -eq 1 || -n "${SIGNING_KEY:-}" ]]; then
    if [[ -z "${SIGNING_KEY:-}" ]]; then
        echo "FAIL: --require-signing specified but SIGNING_KEY is not set" >&2
        exit 1
    fi
    TMP_GPG="$(mktemp -d /tmp/crow-pf-gpg-XXXXXX)"
    chmod 700 "$TMP_GPG"
    trap 'rm -rf "$TMP_GPG"' EXIT
    export GNUPGHOME="$TMP_GPG"
    printf '%s\n' "$SIGNING_KEY" | gpg --batch --import >/dev/null 2>&1

    PRIMARY_FPR=""
    VERIFIED_COUNT=0
    while IFS= read -r -d '' asc_file; do
        target_file="${asc_file%.asc}"
        if [[ ! -f "$target_file" ]]; then
            echo "FAIL: orphan signature without target file: $asc_file" >&2
            exit 1
        fi
        STATUS_OUT="$(gpg --batch --status-fd 1 --verify "$asc_file" "$target_file" 2>/dev/null || true)"
        VALIDSIG_LINE="$(printf '%s\n' "$STATUS_OUT" | awk '$2 == "VALIDSIG" { print; exit }')"
        if [[ -z "$VALIDSIG_LINE" ]]; then
            echo "FAIL: gpg --verify failed on $asc_file" >&2
            exit 1
        fi
        SIG_FPR="$(printf '%s\n' "$VALIDSIG_LINE" | awk '{print $3}')"
        KEY_PRIMARY_FPR="$(printf '%s\n' "$VALIDSIG_LINE" | awk '{print $12}')"
        if [[ -z "$SIG_FPR" || "$SIG_FPR" != "$KEY_PRIMARY_FPR" ]]; then
            echo "FAIL: $asc_file was signed by subkey $SIG_FPR instead of primary key $KEY_PRIMARY_FPR" >&2
            exit 1
        fi
        if [[ -z "$PRIMARY_FPR" ]]; then
            PRIMARY_FPR="$KEY_PRIMARY_FPR"
        elif [[ "$PRIMARY_FPR" != "$KEY_PRIMARY_FPR" ]]; then
            echo "FAIL: inconsistent signing key on $asc_file ($KEY_PRIMARY_FPR != $PRIMARY_FPR)" >&2
            exit 1
        fi
        VERIFIED_COUNT=$((VERIFIED_COUNT + 1))
    done < <(find "$STAGING_DIR" -type f -name '*.asc' -print0)

    if [[ "$VERIFIED_COUNT" -eq 0 ]]; then
        echo "FAIL: no .asc signatures found under $STAGING_DIR" >&2
        exit 1
    fi
    echo "  [OK] Verified all $VERIFIED_COUNT .asc signatures with primary GPG key $PRIMARY_FPR"

    if [[ "$OFFLINE" -eq 0 ]]; then
        for url in \
            "https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x${PRIMARY_FPR}" \
            "https://keys.openpgp.org/vks/v1/by-fingerprint/${PRIMARY_FPR}"; do
            code="$(curl -fsSL -o /dev/null -w '%{http_code}' "$url" || true)"
            if [[ "$code" != "200" ]]; then
                echo "FAIL: public key $PRIMARY_FPR not found at $url (HTTP ${code:-err})" >&2
                exit 1
            fi
        done
        echo "  [OK] Public key $PRIMARY_FPR present on keyserver.ubuntu.com and keys.openpgp.org"
    else
        echo "  [SKIP] Keyserver check skipped (--offline)"
    fi
fi

echo "=== Release Preflight PASSED ==="
