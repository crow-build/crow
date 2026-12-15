//! Fast native `crow doctor` checks (<20 ms, zero JVM spawn for Crow).
//!
//! Verifies: `java` (version), `ANDROID_HOME`/`sdk.dir`, `aapt2`, `d8.jar`, `apksigner`, `adb`,
//! and `crow-daemon` status (`~/.crow/daemon.json`).

use std::collections::BTreeMap;
use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

use crate::daemon::{self, DaemonStatus};
use crate::error::CliError;
use crate::json::{JsonObjectBuilder, JsonValue};
use crate::memory_profile::{self, HostMemoryInfo, MemoryProfile};
use crate::setup;
use crate::style::Style;
use crate::term::TermProfile;

/// Single diagnostic check reported by `crow doctor`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DoctorCheck {
    pub name: String,
    pub ok: bool,
    pub detail: String,
    pub hint: Option<String>,
}

/// Full diagnostic report produced by [`diagnose`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DoctorReport {
    pub checks: Vec<DoctorCheck>,
}

impl DoctorReport {
    /// Returns `true` when every check passed.
    pub fn all_ok(&self) -> bool {
        self.checks.iter().all(|c| c.ok)
    }

    /// Formats a plain terminal status table (compatibility helper).
    pub fn format_table(&self) -> String {
        self.format_table_styled(TermProfile::plain(80))
    }

    /// Formats a terminal status table using [`Style`] (semantic green/red badges, UTF-8/ASCII
    /// fallbacks, honoring `NO_COLOR` and non-TTY).
    pub fn format_table_styled(&self, profile: TermProfile) -> String {
        let st = Style::new(profile);
        let mut out = format!("{}\n", st.heading("Crow Doctor"));
        let name_width = self
            .checks
            .iter()
            .map(|c| c.name.len())
            .max()
            .unwrap_or(11)
            .max(11);
        for c in &self.checks {
            let badge = if c.ok {
                st.ok_glyph()
            } else {
                st.err_glyph()
            };
            out.push_str(&format!(
                "  {badge} {:<width$}  {}\n",
                c.name,
                c.detail,
                width = name_width
            ));
            if !c.ok {
                if let Some(hint) = &c.hint {
                    out.push_str(&format!("    {} {hint}\n", st.dim("= help:")));
                }
            }
        }
        out.trim_end().to_string()
    }

    /// Serializes this report as structured JSON for `--json`.
    pub fn to_json(&self) -> JsonValue {
        let items: Vec<JsonValue> = self
            .checks
            .iter()
            .map(|c| {
                let mut b = JsonObjectBuilder::new()
                    .str_field("name", &c.name)
                    .bool_field("ok", c.ok)
                    .str_field("detail", &c.detail);
                b = match &c.hint {
                    Some(h) => b.str_field("hint", h),
                    None => b.field("hint", JsonValue::Null),
                };
                b.build()
            })
            .collect();
        let all_ok = self.all_ok();
        let mut b = JsonObjectBuilder::new()
            .bool_field("ok", all_ok)
            .field("checks", JsonValue::Array(items));
        if !all_ok {
            let failed_count = self.checks.iter().filter(|c| !c.ok).count();
            let noun = if failed_count == 1 { "check" } else { "checks" };
            let err = CliError::new("doctor_failed", format!("{failed_count} {noun} failed"))
                .with_help("Run 'crow doctor --fix' (or 'crow setup') to install missing tools, then re-run 'crow doctor'.");
            b = b.field("error", err.to_error_object());
        }
        b.build()
    }
}

/// Injectable environment for deterministic, JVM-free testing of `crow doctor`.
#[derive(Debug, Clone)]
pub struct DoctorEnv {
    pub project_dir: PathBuf,
    pub crow_home: PathBuf,
    pub env_vars: BTreeMap<String, String>,
    pub allow_java_exec_fallback: bool,
    pub scan_macos_jvm_dir: bool,
    /// Whether to run `adb devices` (off in unit tests, which must not spawn adb).
    pub probe_devices: bool,
    /// Explicit Android SDK directory override (e.g. `crow setup --sdk-dir`).
    /// When `Some`, disables fallback to `local.properties`, `ANDROID_HOME`, standard host
    /// SDK directories, and host `PATH` lookup for `adb`.
    pub sdk_dir_override: Option<PathBuf>,
    /// Explicit Android `compileSdk` API level override (e.g. `crow setup --api`).
    pub compile_sdk_override: Option<String>,
}

impl DoctorEnv {
    pub fn from_system(project_dir: PathBuf, crow_home: PathBuf) -> Self {
        let env_vars = env::vars().collect();
        Self {
            project_dir,
            crow_home,
            env_vars,
            allow_java_exec_fallback: true,
            scan_macos_jvm_dir: cfg!(target_os = "macos"),
            probe_devices: true,
            sdk_dir_override: None,
            compile_sdk_override: None,
        }
    }

    pub(crate) fn get(&self, key: &str) -> Option<&str> {
        self.env_vars
            .get(key)
            .map(String::as_str)
            .filter(|v| !v.trim().is_empty())
    }
}

/// Runs all native fast-path environment checks without spawning `crow-daemon`.
pub fn diagnose(env: &DoctorEnv) -> DoctorReport {
    let mut checks = Vec::with_capacity(7);

    checks.push(check_java(env));

    let sdk_dir = find_sdk_dir(env);
    checks.push(check_android_sdk(sdk_dir.as_deref()));

    let build_tools_dirs = sdk_dir
        .as_deref()
        .map(sorted_build_tools_dirs)
        .unwrap_or_default();

    // AndroidSdkLocator requires aapt2 and lib/d8.jar in the SAME build-tools/<ver> directory.
    let matched_bt = find_complete_build_tools_dir(&build_tools_dirs);
    checks.push(check_aapt2(&build_tools_dirs, matched_bt.as_deref()));
    checks.push(check_d8_jar(&build_tools_dirs, matched_bt.as_deref()));
    checks.push(check_apksigner(&build_tools_dirs, matched_bt.as_deref()));
    checks.push(check_android_jar(sdk_dir.as_deref(), env));
    let adb = check_adb(sdk_dir.as_deref(), env);
    let adb_path = adb.ok.then(|| PathBuf::from(&adb.detail));
    checks.push(adb);
    if let Some(route_check) = check_adb_route(adb_path.as_deref(), env) {
        checks.push(route_check);
    }
    if env.probe_devices {
        checks.push(check_devices(adb_path.as_deref()));
    }
    checks.push(check_daemon_jars(&env.crow_home));
    checks.push(check_headless_runtime(&env.crow_home));
    checks.push(check_memory(&memory_profile::detect_host_memory()));
    checks.push(check_arch(env::consts::OS, env::consts::ARCH));
    checks.push(check_disk(&env.crow_home));
    checks.push(check_licenses(sdk_dir.as_deref()));
    checks.push(check_daemon(&env.crow_home));

    DoctorReport { checks }
}

/// Resolved JDK installation (binary + parsed version) shared by `crow doctor` and `crow-daemon`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ResolvedJava {
    pub binary: PathBuf,
    pub version: String,
    pub major: u32,
    pub location: String,
}

/// Resolves a JDK 17+ `java` executable using the same lookup order as `crow doctor`
/// (`JAVA_HOME`, `PATH` with `../release`, macOS `/Library/Java/JavaVirtualMachines`, then
/// `java -version` fallback), skipping macOS's `/usr/bin/java` stub and JDKs older than 17.
pub fn find_java_binary_ge_17(env: &DoctorEnv) -> Option<PathBuf> {
    find_java_binary_ge_17_in(env, Path::new("/Library/Java/JavaVirtualMachines"))
}

pub(crate) fn find_java_binary_ge_17_in(env: &DoctorEnv, macos_jvm_root: &Path) -> Option<PathBuf> {
    resolve_java_in(env, macos_jvm_root, true)
        .filter(|j| j.major >= 17 && j.binary.is_file())
        .map(|j| j.binary)
}

fn resolve_java_in(
    env: &DoctorEnv,
    macos_jvm_root: &Path,
    require_binary_file: bool,
) -> Option<ResolvedJava> {
    let java_exe = if cfg!(windows) { "java.exe" } else { "java" };
    let mut fallback_old: Option<ResolvedJava> = None;

    let mut consider = |candidate: ResolvedJava| -> Option<ResolvedJava> {
        if require_binary_file && !candidate.binary.is_file() {
            return None;
        }
        if candidate.major >= 17 {
            return Some(candidate);
        }
        if fallback_old.is_none() {
            fallback_old = Some(candidate);
        }
        None
    };

    // 1. Zero-subprocess fast path: inspect `$JAVA_HOME/release`.
    // When `$JAVA_HOME` is explicitly set and `$JAVA_HOME/bin/java` exists without a `release`
    // metadata file (e.g. a custom JDK layout or wrapper script), honor `$JAVA_HOME/bin/java`
    // for daemon launch unless a `release` file proves it is older than JDK 17.
    if let Some(java_home) = env.get("JAVA_HOME") {
        let home = PathBuf::from(java_home);
        let binary = home.join("bin").join(java_exe);
        if let Some(ver) = read_jdk_release_version(&home) {
            let major = parse_java_major(&ver);
            if let Some(found) = consider(ResolvedJava {
                binary,
                version: ver,
                major,
                location: home.display().to_string(),
            }) {
                return Some(found);
            }
        } else if require_binary_file && binary.is_file() {
            return Some(ResolvedJava {
                binary,
                version: "17".into(),
                major: 17,
                location: home.display().to_string(),
            });
        }
    }

    // 2. Zero-subprocess fast path: resolve `java` on PATH and inspect `../release`.
    let path_java = find_on_path(java_exe, env);
    if let Some(ref bin) = path_java {
        if let Ok(canon) = fs::canonicalize(bin) {
            if let Some(home) = canon.parent().and_then(Path::parent) {
                if let Some(ver) = read_jdk_release_version(home) {
                    let major = parse_java_major(&ver);
                    let location = home.display().to_string();
                    if let Some(found) = consider(ResolvedJava {
                        binary: canon,
                        version: ver,
                        major,
                        location,
                    }) {
                        return Some(found);
                    }
                }
            }
        }
    }

    // 3. Crow-managed JDK installed by `crow setup` (`$CROW_HOME/jdk`).
    let managed_jdk = env.crow_home.join("jdk");
    if let Some(ver) = read_jdk_release_version(&managed_jdk) {
        let major = parse_java_major(&ver);
        let binary = managed_jdk.join("bin").join(java_exe);
        if let Some(found) = consider(ResolvedJava {
            binary,
            version: ver,
            major,
            location: managed_jdk.display().to_string(),
        }) {
            return Some(found);
        }
    }

    // 4. macOS zero-subprocess fast path: `/usr/bin/java` is a shim; inspect standard JVM bundles.
    if env.scan_macos_jvm_dir {
        if let Some((ver, home)) = scan_macos_jvms(macos_jvm_root) {
            let major = parse_java_major(&ver);
            let binary = home.join("bin").join(java_exe);
            if let Some(found) = consider(ResolvedJava {
                binary,
                version: ver,
                major,
                location: home.display().to_string(),
            }) {
                return Some(found);
            }
        }
    }

    // 4. Fallback: invoke `java -version` only when no `release` metadata file was found.
    if env.allow_java_exec_fallback {
        if let Some(ref bin) = path_java {
            if let Ok(output) = Command::new(bin).arg("-version").output() {
                if output.status.success() {
                    let text = format!(
                        "{}\n{}",
                        String::from_utf8_lossy(&output.stderr),
                        String::from_utf8_lossy(&output.stdout)
                    );
                    if let Some(ver) = parse_java_version_output(&text) {
                        let major = parse_java_major(&ver);
                        if let Some(found) = consider(ResolvedJava {
                            binary: bin.clone(),
                            version: ver,
                            major,
                            location: bin.display().to_string(),
                        }) {
                            return Some(found);
                        }
                    }
                }
            }
        }
    }

    fallback_old
}

pub(crate) fn check_java(env: &DoctorEnv) -> DoctorCheck {
    if let Some(java) = resolve_java_in(env, Path::new("/Library/Java/JavaVirtualMachines"), false) {
        return make_java_check(&java.version, &java.location);
    }

    DoctorCheck {
        name: "java".into(),
        ok: false,
        detail: "Not found in JAVA_HOME, PATH, or $CROW_HOME/jdk".into(),
        hint: Some("Run 'crow setup' (or 'crow doctor --fix') to install JDK 21 automatically.".into()),
    }
}

fn make_java_check(version: &str, location: &str) -> DoctorCheck {
    let major = parse_java_major(version);
    let ok = major >= 17;
    DoctorCheck {
        name: "java".into(),
        ok,
        detail: format!("Java {version} (major={major}) at {location}"),
        hint: if ok {
            None
        } else {
            Some("Run 'crow setup' (or 'crow doctor --fix') to install JDK 21 automatically.".into())
        },
    }
}

/// Reads `JAVA_VERSION="..."` from a JDK `release` file (sub-millisecond, zero JVM spawn).
pub fn read_jdk_release_version(jdk_home: &Path) -> Option<String> {
    let content = fs::read_to_string(jdk_home.join("release")).ok()?;
    for line in content.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("JAVA_VERSION=") {
            let cleaned = rest.trim().trim_matches('"').trim();
            if !cleaned.is_empty() {
                return Some(cleaned.to_string());
            }
        }
    }
    None
}

fn scan_macos_jvms(jvm_root: &Path) -> Option<(String, PathBuf)> {
    let entries = fs::read_dir(jvm_root).ok()?;
    let mut best: Option<(u32, String, PathBuf)> = None;
    for entry in entries.filter_map(Result::ok) {
        let home = entry.path().join("Contents/Home");
        if let Some(ver) = read_jdk_release_version(&home) {
            let major = parse_java_major(&ver);
            let replace = match &best {
                None => true,
                Some((best_major, _, _)) => major > *best_major,
            };
            if replace {
                best = Some((major, ver, home));
            }
        }
    }
    best.map(|(_, ver, home)| (ver, home))
}

fn parse_java_version_output(text: &str) -> Option<String> {
    for line in text.lines() {
        if let Some(start) = line.find('"') {
            let rest = &line[start + 1..];
            if let Some(end) = rest.find('"') {
                let ver = rest[..end].trim();
                if !ver.is_empty() {
                    return Some(ver.to_string());
                }
            }
        }
    }
    None
}

/// Parses the major version number from a Java version string (`17.0.9`, `21.0.2`, `1.8.0_392`).
pub fn parse_java_major(version: &str) -> u32 {
    let clean = version.trim();
    if let Some(rest) = clean.strip_prefix("1.") {
        return rest
            .split('.')
            .next()
            .and_then(|s| s.parse::<u32>().ok())
            .unwrap_or(0);
    }
    let digits: String = clean.chars().take_while(char::is_ascii_digit).collect();
    digits.parse::<u32>().unwrap_or(0)
}

pub(crate) fn find_sdk_dir(env: &DoctorEnv) -> Option<PathBuf> {
    if let Some(ref override_dir) = env.sdk_dir_override {
        return override_dir.is_dir().then(|| override_dir.clone());
    }

    // 1. `local.properties` `sdk.dir=...` in project directory.
    let local_props = env.project_dir.join("local.properties");
    if let Ok(content) = fs::read_to_string(&local_props) {
        for line in content.lines() {
            let trimmed = line.trim();
            if trimmed.starts_with('#') || trimmed.starts_with('!') {
                continue;
            }
            if let Some(after_key) = trimmed.strip_prefix("sdk.dir") {
                let after_ws = after_key.trim_start();
                if let Some(raw_val) = after_ws
                    .strip_prefix('=')
                    .or_else(|| after_ws.strip_prefix(':'))
                {
                    let unescaped = unescape_properties_path(raw_val.trim());
                    if !unescaped.is_empty() {
                        let p = PathBuf::from(&unescaped);
                        if p.is_dir() {
                            return Some(p);
                        }
                    }
                }
            }
        }
    }

    // 2. `ANDROID_HOME` / `ANDROID_SDK_ROOT`.
    for key in ["ANDROID_HOME", "ANDROID_SDK_ROOT"] {
        if let Some(val) = env.get(key) {
            let p = PathBuf::from(val.trim());
            if p.is_dir() {
                return Some(p);
            }
        }
    }

    // 3. Standard user SDK locations.
    if let Some(home) = env.get("HOME").or_else(|| env.get("USERPROFILE")) {
        for rel in ["Library/Android/sdk", "Android/Sdk", "AppData/Local/Android/Sdk"] {
            let p = PathBuf::from(home).join(rel);
            if p.is_dir() {
                return Some(p);
            }
        }
    }
    None
}

fn unescape_properties_path(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut chars = raw.chars();
    while let Some(c) = chars.next() {
        if c == '\\' {
            if let Some(next) = chars.next() {
                match next {
                    '\\' => out.push('\\'),
                    ':' => out.push(':'),
                    '=' => out.push('='),
                    ' ' => out.push(' '),
                    't' => out.push('\t'),
                    'n' => out.push('\n'),
                    'r' => out.push('\r'),
                    other => out.push(other),
                }
            } else {
                out.push('\\');
            }
        } else {
            out.push(c);
        }
    }
    out
}

fn check_android_sdk(sdk_dir: Option<&Path>) -> DoctorCheck {
    match sdk_dir {
        Some(dir) => DoctorCheck {
            name: "Android SDK".into(),
            ok: true,
            detail: dir.display().to_string(),
            hint: None,
        },
        None => DoctorCheck {
            name: "Android SDK".into(),
            ok: false,
            detail: "Not found (local.properties sdk.dir / ANDROID_HOME / ANDROID_SDK_ROOT)".into(),
            hint: Some("Run 'crow setup' (or 'crow doctor --fix') to install the Android SDK, or set ANDROID_HOME.".into()),
        },
    }
}

pub(crate) fn sorted_build_tools_dirs(sdk_dir: &Path) -> Vec<PathBuf> {
    let bt_root = sdk_dir.join("build-tools");
    let Ok(entries) = fs::read_dir(bt_root) else {
        return Vec::new();
    };
    let mut dirs: Vec<PathBuf> = entries
        .filter_map(Result::ok)
        .map(|e| e.path())
        .filter(|p| p.is_dir())
        .collect();
    dirs.sort_by(|a, b| {
        let va = version_sort_key(a.file_name().and_then(|s| s.to_str()).unwrap_or(""));
        let vb = version_sort_key(b.file_name().and_then(|s| s.to_str()).unwrap_or(""));
        vb.cmp(&va)
    });
    dirs
}

/// Sort key for `build-tools/<ver>` directory names: stable releases rank ahead of prereleases
/// (`36.0.0` > `36.0.0-rc2` > `36.0.0-rc1` > `35.0.0`).
fn version_sort_key(name: &str) -> (Vec<u32>, bool, Vec<u32>, String) {
    let split_idx = name.find(|c: char| c == '-' || c.is_ascii_whitespace());
    let (base, pre) = match split_idx {
        Some(idx) => (&name[..idx], Some(&name[idx + 1..])),
        None => (name, None),
    };
    let parse_nums = |s: &str| -> Vec<u32> {
        s.split(|c: char| !c.is_ascii_digit())
            .filter(|part| !part.is_empty())
            .filter_map(|part| part.parse::<u32>().ok())
            .collect()
    };
    let base_nums = parse_nums(base);
    let is_stable = pre.is_none();
    let pre_nums = pre.map(parse_nums).unwrap_or_default();
    (base_nums, is_stable, pre_nums, name.to_string())
}

const BUILD_TOOLS_HINT: &str =
    "Run 'crow setup' (or 'crow doctor --fix'), or install manually: android sdk install build-tools/36.0.0";

/// `compileSdk` of the project in `project_dir` (crow.jsonc or crow.toml), read with a plain
/// scan so doctor works even when the manifest has other errors; 36 (what `crow new` uses)
/// outside a project.
pub(crate) fn project_compile_sdk(project_dir: &Path) -> (String, bool) {
    for name in ["crow.jsonc", "crow.toml"] {
        let Ok(text) = std::fs::read_to_string(project_dir.join(name)) else {
            continue;
        };
        if let Some(i) = text.find("compileSdk") {
            let value: String = text[i + "compileSdk".len()..]
                .chars()
                .skip_while(|c| matches!(c, '"' | ':' | '=' | ' ' | '\t'))
                .take_while(|c| c.is_ascii_digit() || *c == '.')
                .collect();
            if !value.is_empty() {
                return (value, true);
            }
        }
    }
    ("36".into(), false)
}

fn check_android_jar(sdk_dir: Option<&Path>, env: &DoctorEnv) -> DoctorCheck {
    let (sdk, label) = match env
        .compile_sdk_override
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(api) => (api.to_string(), "requested --api"),
        None => {
            let (detected, from_project) = project_compile_sdk(&env.project_dir);
            let lbl = if from_project {
                "this project's compileSdk"
            } else {
                "new projects' compileSdk"
            };
            (detected, lbl)
        }
    };
    let jar = sdk_dir.map(|d| d.join("platforms").join(format!("android-{sdk}")).join("android.jar"));
    match jar {
        Some(j) if j.is_file() => DoctorCheck {
            name: "android.jar".into(),
            ok: true,
            detail: format!("API {sdk} ({label})"),
            hint: None,
        },
        _ => DoctorCheck {
            name: "android.jar".into(),
            ok: false,
            detail: format!("API {sdk} is not installed ({label})"),
            hint: Some(format!(
                "Run 'crow setup' (or 'crow doctor --fix'), or install manually: android sdk install platforms/android-{sdk}"
            )),
        },
    }
}

/// Connected devices from `adb devices`. Informational: builds and tests don't need one, only
/// `crow run` and `crow dev` do.
fn check_devices(adb: Option<&Path>) -> DoctorCheck {
    let name = "devices".to_string();
    let Some(adb) = adb else {
        return DoctorCheck { name, ok: true, detail: "not checked (no adb)".into(), hint: None };
    };
    let output = std::process::Command::new(adb)
        .arg("devices")
        .stdin(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .output();
    let Ok(output) = output else {
        return DoctorCheck { name, ok: true, detail: "not checked (adb didn't run)".into(), hint: None };
    };
    let text = String::from_utf8_lossy(&output.stdout);
    let (mut ready, mut unauthorized, mut offline) = (0, 0, 0);
    for line in text.lines().skip(1) {
        match line.split_whitespace().nth(1) {
            Some("device") => ready += 1,
            Some("unauthorized") => unauthorized += 1,
            Some("offline") => offline += 1,
            _ => {}
        }
    }
    let mut detail = format!("{ready} connected");
    if unauthorized > 0 {
        detail.push_str(&format!(", {unauthorized} unauthorized (accept the prompt on the phone)"));
    }
    if offline > 0 {
        detail.push_str(&format!(", {offline} offline"));
    }
    if ready == 0 {
        detail.push_str(" (crow run and crow dev need a phone with USB debugging or an emulator; run 'crow setup --emulator' to create one)");
    }
    DoctorCheck { name, ok: true, detail, hint: None }
}

fn check_daemon_jars(crow_home: &Path) -> DoctorCheck {
    match crate::daemon::find_daemon_classpath(crow_home) {
        Some(cp) => {
            let jars = cp.split(if cfg!(windows) { ';' } else { ':' }).filter(|p| !p.is_empty()).count();
            DoctorCheck {
                name: "daemon jars".into(),
                ok: true,
                detail: format!("{jars} {}", if jars == 1 { "jar" } else { "jars" }),
                hint: None,
            }
        }
        None => DoctorCheck {
            name: "daemon jars".into(),
            ok: false,
            detail: format!("not found in {}", crow_home.join("lib").display()),
            hint: Some(
                "Run 'crow upgrade' or reinstall: curl -fsSL https://crow.build/install.sh | sh"
                    .into(),
            ),
        },
    }
}

/// Informational check reporting the offline Android 15 (SDK 35) headless runtime cache location
/// used by `crow test`, `crow preview --out`, and `crow dev --headless`.
fn check_headless_runtime(crow_home: &Path) -> DoctorCheck {
    let sdk_dir = crow_home.join("cache").join("robolectric").join("sdk-35");
    let sdk_jar = sdk_dir.join("android-all-instrumented-15-robolectric-14663667-2-i7.jar");
    let detail = if sdk_jar.is_file() {
        format!("cached ({})", sdk_dir.display())
    } else {
        format!(
            "not cached yet ({}; downloads on first headless session/test/preview or 'crow setup --headless')",
            sdk_dir.display()
        )
    };
    DoctorCheck {
        name: "headless".into(),
        ok: true,
        detail,
        hint: None,
    }
}

/// Checks host/container memory limit, active Crow memory profile, and swap trade-off.
pub fn check_memory(info: &HostMemoryInfo) -> DoctorCheck {
    let limit_str = match info.limit_bytes {
        Some(b) => format!("{} MiB", b / (1024 * 1024)),
        None => "undetected".into(),
    };
    let swap_str = match info.swap_total_bytes {
        Some(0) => "swap: none".into(),
        Some(s) => format!("swap: {} MiB", s / (1024 * 1024)),
        None => "swap: unknown".into(),
    };
    let note = match info.profile {
        MemoryProfile::Small1G | MemoryProfile::Small2G => {
            if info.swap_total_bytes.unwrap_or(0) > 0 {
                " — swap enabled (Fly suspend disabled; wakes are cold)"
            } else {
                " — no swap (Fly suspend ready; release builds stop any running headless session first)"
            }
        }
        MemoryProfile::Standard => "",
    };
    DoctorCheck {
        name: "memory".into(),
        ok: true,
        detail: format!("{limit_str}, profile: {}, {swap_str}{note}", info.profile.label()),
        hint: None,
    }
}

/// Checks host OS/architecture compatibility with Android SDK build-tools (`aapt2`) and
/// platform-tools (`adb`).
pub fn check_arch(os: &str, arch: &str) -> DoctorCheck {
    match setup::check_host_architecture(os, arch) {
        Ok(()) => DoctorCheck {
            name: "arch".into(),
            ok: true,
            detail: format!("{os}/{arch}"),
            hint: None,
        },
        Err(err) => DoctorCheck {
            name: "arch".into(),
            ok: false,
            detail: format!("{os}/{arch} — {}", err.message),
            hint: err.help,
        },
    }
}

/// Checks free disk space on the volume holding `CROW_HOME` (expects ≥ 2 GiB for JDK/SDK/caches).
pub fn check_disk(path: &Path) -> DoctorCheck {
    let probe = if path.exists() {
        path
    } else {
        path.parent().unwrap_or_else(|| Path::new("."))
    };
    match available_disk_bytes(probe) {
        Some(avail) => {
            const MIN_RECOMMENDED_BYTES: u64 = 2 * 1024 * 1024 * 1024;
            let gib = (avail as f64) / (1024.0 * 1024.0 * 1024.0);
            if avail >= MIN_RECOMMENDED_BYTES {
                DoctorCheck {
                    name: "disk".into(),
                    ok: true,
                    detail: format!("{gib:.1} GiB free at {}", probe.display()),
                    hint: None,
                }
            } else {
                DoctorCheck {
                    name: "disk".into(),
                    ok: false,
                    detail: format!("{gib:.1} GiB free at {} (< 2.0 GiB recommended)", probe.display()),
                    hint: Some(
                        "Free space or mount at least a 5 GB volume for CROW_HOME, ANDROID_HOME, JDK, and caches."
                            .into(),
                    ),
                }
            }
        }
        None => DoctorCheck {
            name: "disk".into(),
            ok: true,
            detail: format!("free space unavailable for {}", probe.display()),
            hint: None,
        },
    }
}

#[cfg(unix)]
fn available_disk_bytes(path: &Path) -> Option<u64> {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    // Use `df -Pk` so we avoid libc struct layout differences across Linux/macOS/glibc/musl
    // while keeping zero external crates.
    let _ = CString::new(path.as_os_str().as_bytes()).ok()?;
    let out = Command::new("df").arg("-Pk").arg(path).output().ok()?;
    if !out.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&out.stdout);
    let line = text.lines().nth(1)?;
    let cols: Vec<&str> = line.split_whitespace().collect();
    // POSIX `df -Pk`: Filesystem 1024-blocks Used Available Capacity Mounted-on
    let avail_kb = cols.get(3)?.parse::<u64>().ok()?;
    Some(avail_kb.saturating_mul(1024))
}

#[cfg(not(unix))]
fn available_disk_bytes(_path: &Path) -> Option<u64> {
    None
}

/// Checks whether Android SDK licenses have been accepted under `<sdk>/licenses/`.
pub fn check_licenses(sdk_dir: Option<&Path>) -> DoctorCheck {
    let Some(sdk) = sdk_dir else {
        return DoctorCheck {
            name: "licenses".into(),
            ok: false,
            detail: "Android SDK not found".into(),
            hint: Some("Run 'crow setup --headless --yes' to install the Android SDK and accept licenses.".into()),
        };
    };
    let license_file = sdk.join("licenses").join("android-sdk-license");
    if license_file.is_file()
        && fs::metadata(&license_file)
            .map(|m| m.len() > 0)
            .unwrap_or(false)
    {
        DoctorCheck {
            name: "licenses".into(),
            ok: true,
            detail: format!("accepted ({})", license_file.display()),
            hint: None,
        }
    } else {
        DoctorCheck {
            name: "licenses".into(),
            ok: false,
            detail: format!("android-sdk-license missing under {}", sdk.join("licenses").display()),
            hint: Some(
                "Run 'crow setup --headless --yes' or 'sdkmanager --licenses' to accept the Android SDK license."
                    .into(),
            ),
        }
    }
}

fn aapt2_in_dir(dir: &Path) -> Option<PathBuf> {
    for name in ["aapt2", "aapt2.exe"] {
        let p = dir.join(name);
        if p.is_file() {
            return Some(p);
        }
    }
    None
}

fn d8_jar_in_dir(dir: &Path) -> Option<PathBuf> {
    let p = dir.join("lib").join("d8.jar");
    p.is_file().then_some(p)
}

/// Returns the newest build-tools directory containing BOTH `aapt2` and `lib/d8.jar`, matching
/// `AndroidSdkLocator`.
fn find_complete_build_tools_dir(build_tools: &[PathBuf]) -> Option<PathBuf> {
    build_tools
        .iter()
        .find(|dir| aapt2_in_dir(dir).is_some() && d8_jar_in_dir(dir).is_some())
        .cloned()
}

fn check_aapt2(build_tools: &[PathBuf], matched_bt: Option<&Path>) -> DoctorCheck {
    let found = matched_bt
        .and_then(aapt2_in_dir)
        .or_else(|| build_tools.iter().find_map(|dir| aapt2_in_dir(dir)));
    match found {
        Some(p) => DoctorCheck {
            name: "aapt2".into(),
            ok: true,
            detail: p.display().to_string(),
            hint: None,
        },
        None => DoctorCheck {
            name: "aapt2".into(),
            ok: false,
            detail: "Not found under Android SDK build-tools".into(),
            hint: Some(BUILD_TOOLS_HINT.into()),
        },
    }
}

fn check_d8_jar(build_tools: &[PathBuf], matched_bt: Option<&Path>) -> DoctorCheck {
    if let Some(dir) = matched_bt {
        if let Some(p) = d8_jar_in_dir(dir) {
            return DoctorCheck {
                name: "d8.jar".into(),
                ok: true,
                detail: p.display().to_string(),
                hint: None,
            };
        }
    }
    let any_aapt2 = build_tools.iter().find(|dir| aapt2_in_dir(dir).is_some());
    let any_d8 = build_tools.iter().find_map(|dir| d8_jar_in_dir(dir));
    match (any_aapt2, any_d8) {
        (Some(aapt2_dir), Some(d8_path)) => DoctorCheck {
            name: "d8.jar".into(),
            ok: false,
            detail: format!(
                "Found at {}, but no single build-tools directory has both aapt2 (in {}) and lib/d8.jar",
                d8_path.display(),
                aapt2_dir.display()
            ),
            hint: Some(BUILD_TOOLS_HINT.into()),
        },
        (None, Some(d8_path)) => DoctorCheck {
            name: "d8.jar".into(),
            ok: true,
            detail: d8_path.display().to_string(),
            hint: None,
        },
        (_, None) => DoctorCheck {
            name: "d8.jar".into(),
            ok: false,
            detail: "Not found at build-tools/<ver>/lib/d8.jar".into(),
            hint: Some(BUILD_TOOLS_HINT.into()),
        },
    }
}

fn check_apksigner(build_tools: &[PathBuf], matched_bt: Option<&Path>) -> DoctorCheck {
    let find_in = |dir: &Path| -> Option<PathBuf> {
        for rel in ["apksigner", "apksigner.bat", "lib/apksigner.jar"] {
            let p = dir.join(rel);
            if p.is_file() {
                return Some(p);
            }
        }
        None
    };
    let found = matched_bt
        .and_then(find_in)
        .or_else(|| build_tools.iter().find_map(|dir| find_in(dir)));
    match found {
        Some(p) => DoctorCheck {
            name: "apksigner".into(),
            ok: true,
            detail: p.display().to_string(),
            hint: None,
        },
        None => DoctorCheck {
            name: "apksigner".into(),
            ok: false,
            detail: "Not found under Android SDK build-tools".into(),
            hint: Some(BUILD_TOOLS_HINT.into()),
        },
    }
}

/// Locates the `adb` binary using the same lookup order as `crow doctor`
/// (`local.properties` `sdk.dir` -> `ANDROID_HOME` -> `ANDROID_SDK_ROOT` -> standard SDK dirs -> `PATH`).
pub fn find_adb_binary(env: &DoctorEnv) -> Option<PathBuf> {
    let sdk_dir = find_sdk_dir(env);
    resolve_adb_binary(sdk_dir.as_deref(), env)
}

fn resolve_adb_binary(sdk_dir: Option<&Path>, env: &DoctorEnv) -> Option<PathBuf> {
    let from_sdk = sdk_dir.and_then(|sdk| {
        for rel in ["platform-tools/adb", "platform-tools/adb.exe"] {
            let p = sdk.join(rel);
            if p.is_file() {
                return Some(p);
            }
        }
        None
    });
    if env.sdk_dir_override.is_some() {
        return from_sdk;
    }
    from_sdk
        .or_else(|| find_on_path("adb", env))
        .or_else(|| find_on_path("adb.exe", env))
}

fn check_adb(sdk_dir: Option<&Path>, env: &DoctorEnv) -> DoctorCheck {
    let found = resolve_adb_binary(sdk_dir, env);
    match found {
        Some(p) => DoctorCheck {
            name: "adb".into(),
            ok: true,
            detail: p.display().to_string(),
            hint: None,
        },
        None => DoctorCheck {
            name: "adb".into(),
            ok: false,
            detail: "Not found under Android SDK platform-tools or PATH".into(),
            hint: Some(
                "Run 'crow setup' (or 'crow doctor --fix'), or install manually: android sdk install platform-tools"
                    .into(),
            ),
        },
    }
}

/// Checks remote/local ADB route (`ADB_SERVER_SOCKET` / `ANDROID_ADB_SERVER_*`), protocol version
/// skew against the local `adb` binary, and round-trip latency (`AGENTIC-CLOUD.md §5.3`).
pub(crate) fn check_adb_route(adb_path: Option<&Path>, env: &DoctorEnv) -> Option<DoctorCheck> {
    let raw_socket = env
        .env_vars
        .get("ADB_SERVER_SOCKET")
        .map(|s| s.trim())
        .filter(|s| !s.is_empty());
    let raw_addr = env
        .env_vars
        .get("ANDROID_ADB_SERVER_ADDRESS")
        .map(|s| s.trim())
        .filter(|s| !s.is_empty());
    let raw_port = env
        .env_vars
        .get("ANDROID_ADB_SERVER_PORT")
        .map(|s| s.trim())
        .filter(|s| !s.is_empty());

    let is_remote = raw_socket.is_some()
        || raw_addr.is_some()
        || raw_port.map(|p| p != "5037").unwrap_or(false);

    if !is_remote && !env.probe_devices {
        return None;
    }

    let (route_label, tcp_addr) = if let Some(spec) = raw_socket {
        if let Some(rest) = spec.strip_prefix("tcp:") {
            let addr = if rest.chars().all(|c| c.is_ascii_digit()) {
                format!("127.0.0.1:{rest}")
            } else if rest.contains(':') {
                rest.to_string()
            } else {
                format!("{rest}:5037")
            };
            (format!("remote ({spec})"), Some(addr))
        } else {
            (format!("remote ({spec})"), None)
        }
    } else if is_remote {
        let host = raw_addr.unwrap_or("127.0.0.1");
        let port = raw_port.unwrap_or("5037");
        (format!("remote (tcp:{host}:{port})"), Some(format!("{host}:{port}")))
    } else {
        ("local (127.0.0.1:5037)".to_string(), Some("127.0.0.1:5037".to_string()))
    };

    let Some(addr) = tcp_addr else {
        return Some(DoctorCheck {
            name: "adb route".into(),
            ok: true,
            detail: route_label,
            hint: None,
        });
    };

    if !env.probe_devices {
        return Some(DoctorCheck {
            name: "adb route".into(),
            ok: true,
            detail: route_label,
            hint: None,
        });
    }

    match probe_adb_tcp_version(&addr) {
        Ok((server_ver, rtt_ms)) => {
            let client_ver = adb_path.and_then(read_local_adb_protocol_version);
            if let Some(cv) = client_ver {
                if cv != server_ver {
                    return Some(DoctorCheck {
                        name: "adb route".into(),
                        ok: false,
                        detail: format!(
                            "{route_label} — protocol skew: local adb 1.0.{cv} vs server 1.0.{server_ver} ({rtt_ms} ms RTT)"
                        ),
                        hint: Some(
                            "Update platform-tools on the host and remote machine so both run matching adb protocol versions."
                                .into(),
                        ),
                    });
                }
            }
            Some(DoctorCheck {
                name: "adb route".into(),
                ok: true,
                detail: format!("{route_label}, protocol 1.0.{server_ver}, {rtt_ms} ms RTT"),
                hint: None,
            })
        }
        Err(err) => {
            if is_remote {
                Some(DoctorCheck {
                    name: "adb route".into(),
                    ok: false,
                    detail: format!("{route_label} unreachable: {err}"),
                    hint: Some(
                        "Ensure the remote adb server is running (e.g. 'adb -a nodaemon server') and the SSH -R tunnel or Tailscale route is active."
                            .into(),
                    ),
                })
            } else {
                Some(DoctorCheck {
                    name: "adb route".into(),
                    ok: true,
                    detail: format!("{route_label} (adb server not started yet)"),
                    hint: None,
                })
            }
        }
    }
}

pub(crate) fn probe_adb_tcp_version(addr: &str) -> Result<(u32, u128), String> {
    use std::io::{Read, Write};
    use std::net::{TcpStream, ToSocketAddrs};
    use std::time::{Duration, Instant};

    let sock_addr = addr
        .to_socket_addrs()
        .map_err(|e| e.to_string())?
        .next()
        .ok_or_else(|| format!("could not resolve '{addr}'"))?;
    let started = Instant::now();
    let mut stream =
        TcpStream::connect_timeout(&sock_addr, Duration::from_secs(2)).map_err(|e| e.to_string())?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(2)));
    stream
        .write_all(b"000chost:version")
        .map_err(|e| e.to_string())?;
    let mut status = [0u8; 4];
    stream.read_exact(&mut status).map_err(|e| e.to_string())?;
    if &status != b"OKAY" {
        return Err(format!("unexpected adb status '{}'", String::from_utf8_lossy(&status)));
    }
    let mut len_hex = [0u8; 4];
    stream.read_exact(&mut len_hex).map_err(|e| e.to_string())?;
    let len = usize::from_str_radix(std::str::from_utf8(&len_hex).unwrap_or(""), 16)
        .map_err(|_| "invalid adb version length".to_string())?;
    if len > 64 {
        return Err(format!("unexpected adb version payload length {len}"));
    }
    let mut payload = vec![0u8; len];
    stream.read_exact(&mut payload).map_err(|e| e.to_string())?;
    let ver_str = std::str::from_utf8(&payload).unwrap_or("").trim();
    let version = u32::from_str_radix(ver_str, 16)
        .map_err(|_| format!("invalid adb hex version '{ver_str}'"))?;
    Ok((version, started.elapsed().as_millis()))
}

fn read_local_adb_protocol_version(adb_path: &Path) -> Option<u32> {
    let out = Command::new(adb_path).arg("version").output().ok()?;
    let text = String::from_utf8_lossy(&out.stdout);
    // Format: "Android Debug Bridge version 1.0.41"
    for line in text.lines() {
        if let Some(idx) = line.find("1.0.") {
            let digits: String = line[idx + 4..]
                .chars()
                .take_while(|c| c.is_ascii_digit())
                .collect();
            if let Ok(v) = digits.parse::<u32>() {
                return Some(v);
            }
        }
    }
    None
}

fn check_daemon(crow_home: &Path) -> DoctorCheck {
    match daemon::probe_status(crow_home) {
        DaemonStatus::Running { info, ping_ms } => DoctorCheck {
            name: "crow-daemon".into(),
            ok: true,
            detail: format!(
                "running (pid {}, {}:{}, ping {} ms)",
                info.pid,
                info.transport.as_str(),
                info.endpoint,
                ping_ms
            ),
            hint: None,
        },
        DaemonStatus::Stopped { reason } => DoctorCheck {
            name: "crow-daemon".into(),
            ok: true,
            detail: format!("stopped ({reason}; auto-starts on demand)"),
            hint: None,
        },
    }
}

fn find_on_path(exe: &str, env: &DoctorEnv) -> Option<PathBuf> {
    let path_var = env.get("PATH")?;
    for dir in env::split_paths(path_var) {
        let candidate = dir.join(exe);
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    #[test]
    fn parses_java_major_versions() {
        assert_eq!(parse_java_major("17.0.9"), 17);
        assert_eq!(parse_java_major("21"), 21);
        assert_eq!(parse_java_major("21.0.2+13-LTS"), 21);
        assert_eq!(parse_java_major("1.8.0_392"), 8);
        assert_eq!(parse_java_major(""), 0);
    }

    #[test]
    fn fast_path_doctor_runs_without_spawning_jvm() {
        let base = env::temp_dir().join(format!("crow-doctor-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);

        let jdk_home = base.join("jdk-17");
        let sdk_dir = base.join("sdk");
        let bt = sdk_dir.join("build-tools/36.0.0");
        let pt = sdk_dir.join("platform-tools");
        let crow_home = base.join("crow-home");
        let project_dir = base.join("project");

        fs::create_dir_all(&jdk_home).unwrap();
        fs::create_dir_all(bt.join("lib")).unwrap();
        fs::create_dir_all(&pt).unwrap();
        fs::create_dir_all(&crow_home).unwrap();
        fs::create_dir_all(&project_dir).unwrap();

        fs::write(jdk_home.join("release"), "JAVA_VERSION=\"17.0.12\"\n").unwrap();
        fs::write(bt.join("aapt2"), b"").unwrap();
        fs::write(bt.join("lib/d8.jar"), b"").unwrap();
        fs::write(bt.join("apksigner"), b"").unwrap();
        fs::write(pt.join("adb"), b"").unwrap();
        fs::create_dir_all(sdk_dir.join("platforms/android-36")).unwrap();
        fs::write(sdk_dir.join("platforms/android-36/android.jar"), b"").unwrap();
        fs::create_dir_all(sdk_dir.join("licenses")).unwrap();
        fs::write(
            sdk_dir.join("licenses/android-sdk-license"),
            "24333f8a63b6825ea9c5514f83c2829b004d1fee\n",
        )
        .unwrap();
        fs::create_dir_all(crow_home.join("lib")).unwrap();
        fs::write(crow_home.join("lib/crow-build-0.1.0.jar"), b"").unwrap();
        fs::write(
            project_dir.join("local.properties"),
            format!("sdk.dir={}\n", sdk_dir.display()),
        )
        .unwrap();

        let mut env_vars = BTreeMap::new();
        env_vars.insert("JAVA_HOME".into(), jdk_home.display().to_string());

        let env = DoctorEnv {
            project_dir,
            crow_home,
            env_vars,
            allow_java_exec_fallback: false,
            scan_macos_jvm_dir: false,
            probe_devices: false,
            sdk_dir_override: None,
            compile_sdk_override: None,
        };

        let start = Instant::now();
        let report = diagnose(&env);
        let elapsed = start.elapsed();

        assert!(report.all_ok(), "expected all checks ok, got:\n{}", report.format_table());
        let names: Vec<&str> = report.checks.iter().map(|c| c.name.as_str()).collect();
        assert_eq!(
            names,
            [
                "java",
                "Android SDK",
                "aapt2",
                "d8.jar",
                "apksigner",
                "android.jar",
                "adb",
                "daemon jars",
                "headless",
                "memory",
                "arch",
                "disk",
                "licenses",
                "crow-daemon",
            ]
        );
        assert!(report.checks[0].detail.contains("17.0.12"));
        assert!(report.checks[2].detail.contains("aapt2"));
        assert!(report.checks[3].detail.contains("d8.jar"));
        assert!(report.checks[4].detail.contains("apksigner"));
        assert!(report.checks[5].detail.contains("API 36"));
        assert!(report.checks[6].detail.contains("adb"));
        assert!(report.checks[8].detail.contains("robolectric/sdk-35"));
        assert!(report.checks[12].detail.contains("accepted"));
        assert!(report.checks[13].detail.contains("stopped"));

        // The project's compileSdk decides which android.jar is needed; a missing one says
        // exactly what to install.
        fs::write(
            env.project_dir.join("crow.jsonc"),
            r#"{ "android": { "compileSdk": 35 } }"#,
        )
        .unwrap();
        let missing = diagnose(&env);
        let jar = missing.checks.iter().find(|c| c.name == "android.jar").unwrap();
        assert!(!jar.ok);
        assert!(jar.detail.contains("API 35") && jar.detail.contains("this project"), "{}", jar.detail);
        assert_eq!(
            jar.hint.as_deref(),
            Some("Run 'crow setup' (or 'crow doctor --fix'), or install manually: android sdk install platforms/android-35")
        );
        assert!(
            elapsed.as_millis() < 200,
            "doctor fast path took unexpectedly long: {elapsed:?}"
        );

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn shared_java_lookup_skips_old_jdk_and_macos_stub_to_find_jdk_17_plus() {
        let base = std::env::temp_dir().join(format!("crow-java-lookup-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let java_exe = if cfg!(windows) { "java.exe" } else { "java" };

        // Old JDK 11 in JAVA_HOME + shim-like stub on PATH (no release file) + JDK 21 in macOS JVMs.
        let jdk11 = base.join("jdk11");
        let stub_bin = base.join("stub-bin");
        let jvm_root = base.join("jvms");
        let jdk21 = jvm_root.join("zulu-21.jdk/Contents/Home");
        fs::create_dir_all(jdk11.join("bin")).unwrap();
        fs::create_dir_all(&stub_bin).unwrap();
        fs::create_dir_all(jdk21.join("bin")).unwrap();

        fs::write(jdk11.join("release"), "JAVA_VERSION=\"11.0.22\"\n").unwrap();
        fs::write(jdk11.join("bin").join(java_exe), b"").unwrap();
        fs::write(stub_bin.join(java_exe), b"").unwrap();
        fs::write(jdk21.join("release"), "JAVA_VERSION=\"21.0.2\"\n").unwrap();
        fs::write(jdk21.join("bin").join(java_exe), b"").unwrap();

        let mut env_vars = BTreeMap::new();
        env_vars.insert("JAVA_HOME".into(), jdk11.display().to_string());
        env_vars.insert("PATH".into(), stub_bin.display().to_string());

        let env = DoctorEnv {
            project_dir: base.clone(),
            crow_home: base.clone(),
            env_vars: env_vars.clone(),
            allow_java_exec_fallback: false,
            scan_macos_jvm_dir: true,
            probe_devices: false,
            sdk_dir_override: None,
            compile_sdk_override: None,
        };

        let found = find_java_binary_ge_17_in(&env, &jvm_root)
            .expect("should skip JDK 11 and PATH stub and pick JDK 21 from JVM bundles");
        assert_eq!(found, jdk21.join("bin").join(java_exe));

        // Without macOS JVM scan, JDK 11 alone must NOT be accepted for daemon launch.
        let env_only_11 = DoctorEnv {
            project_dir: base.clone(),
            crow_home: base.clone(),
            env_vars,
            allow_java_exec_fallback: false,
            scan_macos_jvm_dir: false,
            probe_devices: false,
            sdk_dir_override: None,
            compile_sdk_override: None,
        };
        assert_eq!(find_java_binary_ge_17_in(&env_only_11, &jvm_root), None);

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn sdk_dir_and_compile_sdk_overrides_isolate_from_host_sdk_and_path_adb() {
        let base = std::env::temp_dir().join(format!("crow-doctor-overrides-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);

        let host_sdk = base.join("host-sdk");
        let override_sdk = base.join("override-sdk");
        let missing_override = base.join("missing-override-sdk");
        let path_bin = base.join("path-bin");
        let project_dir = base.join("proj");
        fs::create_dir_all(host_sdk.join("platform-tools")).unwrap();
        fs::create_dir_all(host_sdk.join("platforms/android-36")).unwrap();
        fs::create_dir_all(&override_sdk).unwrap();
        fs::create_dir_all(override_sdk.join("platforms/android-35")).unwrap();
        fs::create_dir_all(&path_bin).unwrap();
        fs::create_dir_all(&project_dir).unwrap();

        fs::write(host_sdk.join("platform-tools/adb"), b"").unwrap();
        fs::write(host_sdk.join("platforms/android-36/android.jar"), b"").unwrap();
        fs::write(override_sdk.join("platforms/android-35/android.jar"), b"").unwrap();
        fs::write(path_bin.join("adb"), b"").unwrap();
        fs::write(
            project_dir.join("local.properties"),
            format!("sdk.dir={}\n", host_sdk.display()),
        )
        .unwrap();

        let mut env_vars = BTreeMap::new();
        env_vars.insert("ANDROID_HOME".into(), host_sdk.display().to_string());
        env_vars.insert("PATH".into(), path_bin.display().to_string());

        // Non-existent override must return None rather than leaking local.properties / ANDROID_HOME.
        let env_missing = DoctorEnv {
            project_dir: project_dir.clone(),
            crow_home: base.join("crow"),
            env_vars: env_vars.clone(),
            allow_java_exec_fallback: false,
            scan_macos_jvm_dir: false,
            probe_devices: false,
            sdk_dir_override: Some(missing_override),
            compile_sdk_override: None,
        };
        assert_eq!(find_sdk_dir(&env_missing), None);
        assert_eq!(find_adb_binary(&env_missing), None);

        // Existing override with no platform-tools must NOT fall back to PATH adb, and
        // compile_sdk_override must check API 35 instead of default 36.
        let env_override = DoctorEnv {
            project_dir,
            crow_home: base.join("crow"),
            env_vars,
            allow_java_exec_fallback: false,
            scan_macos_jvm_dir: false,
            probe_devices: false,
            sdk_dir_override: Some(override_sdk.clone()),
            compile_sdk_override: Some("35".into()),
        };
        assert_eq!(find_sdk_dir(&env_override), Some(override_sdk));
        assert_eq!(find_adb_binary(&env_override), None);
        let report = diagnose(&env_override);
        let jar = report.checks.iter().find(|c| c.name == "android.jar").unwrap();
        assert!(jar.ok, "expected API 35 android.jar ok: {jar:?}");
        assert!(jar.detail.contains("API 35"), "{}", jar.detail);
        let adb = report.checks.iter().find(|c| c.name == "adb").unwrap();
        assert!(!adb.ok, "expected PATH adb to be skipped under sdk_dir_override");

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn check_adb_route_detects_remote_version_and_latency() {
        use std::io::{Read, Write};
        use std::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = std::thread::spawn(move || {
            let (mut sock, _) = listener.accept().unwrap();
            let mut req = [0u8; 16];
            sock.read_exact(&mut req).unwrap();
            assert_eq!(&req, b"000chost:version");
            sock.write_all(b"OKAY00040029").unwrap();
        });

        let mut env_vars = BTreeMap::new();
        env_vars.insert("ADB_SERVER_SOCKET".into(), format!("tcp:127.0.0.1:{port}"));
        let env = DoctorEnv {
            project_dir: PathBuf::from("."),
            crow_home: PathBuf::from("/tmp/crow-adb-route-test"),
            env_vars,
            allow_java_exec_fallback: false,
            scan_macos_jvm_dir: false,
            probe_devices: true,
            sdk_dir_override: None,
            compile_sdk_override: None,
        };
        let check = check_adb_route(None, &env).expect("expected adb route check");
        assert!(check.ok, "{check:?}");
        assert!(check.detail.contains("remote"), "{}", check.detail);
        assert!(check.detail.contains("1.0.41"), "{}", check.detail);
        assert!(check.detail.contains("ms RTT"), "{}", check.detail);
        handle.join().unwrap();
    }
}
