//! Guided environment setup (`crow setup` and `crow doctor --fix`):
//! - Adds `$CROW_HOME/bin`, `$ANDROID_HOME`, and Android CLI/SDK tool paths to the user's shell
//!   profile idempotently.
//! - Installs or updates missing Android SDK packages (`platform-tools`, `build-tools`,
//!   `platforms/android-<api>`) by installing/delegating to Google's official `android` CLI
//!   (falling back to an already-installed `sdkmanager` when present).
//! - Optionally creates and boots an Android emulator AVD (`android emulator create` / `start`).
//!
//! Zero external crates; all planning, shell-profile rendering, and output parsing are pure so
//! unit tests cover every branch without touching the network or the host's real home directory.

use std::collections::BTreeSet;
use std::env;
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

use crate::device::{self, DeviceState};
use crate::doctor::{self, DoctorEnv, DoctorReport};
use crate::error::CliError;
use crate::json::{JsonObjectBuilder, JsonValue};
use crate::prompt::{self, PromptError};
use crate::style::Style;
use crate::term::{TermCaps, TermProfile};

/// Default AVD hardware profile passed to `android emulator create`.
pub const DEFAULT_EMULATOR_PROFILE: &str = "medium_phone";

/// Supported login shells for automatic PATH and `ANDROID_HOME` updates.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ShellKind {
    Zsh,
    Bash,
    Fish,
    Sh,
}

impl ShellKind {
    /// Detects the user's shell from `$SHELL` (e.g. `/bin/zsh`, `/usr/bin/fish`).
    pub fn detect(shell_env: Option<&str>) -> Self {
        let base = shell_env
            .and_then(|s| Path::new(s.trim()).file_name())
            .and_then(|s| s.to_str())
            .unwrap_or("sh");
        match base {
            "zsh" => Self::Zsh,
            "bash" => Self::Bash,
            "fish" => Self::Fish,
            _ => Self::Sh,
        }
    }

    /// Resolves the shell profile file to update for this shell.
    pub fn profile_path(
        self,
        home: &Path,
        zdotdir: Option<&Path>,
        xdg_config_home: Option<&Path>,
        is_macos: bool,
    ) -> PathBuf {
        match self {
            Self::Zsh => zdotdir.unwrap_or(home).join(".zshrc"),
            Self::Bash => {
                let bash_profile = home.join(".bash_profile");
                let bashrc = home.join(".bashrc");
                if is_macos && (bash_profile.is_file() || !bashrc.is_file()) {
                    bash_profile
                } else {
                    bashrc
                }
            }
            Self::Fish => xdg_config_home
                .map(PathBuf::from)
                .unwrap_or_else(|| home.join(".config"))
                .join("fish")
                .join("config.fish"),
            Self::Sh => home.join(".profile"),
        }
    }

    /// Shell command to reload the updated profile in the current terminal.
    pub fn reload_command(self, profile: &Path) -> String {
        let p = escape_double_quoted_sh(&profile.display().to_string());
        match self {
            Self::Sh => format!(". \"{p}\""),
            Self::Zsh | Self::Bash | Self::Fish => format!("source \"{p}\""),
        }
    }
}

/// One missing Android SDK package required to build/run Crow apps.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SdkPackage {
    PlatformTools,
    BuildTools(String),
    Platform(String),
}

impl SdkPackage {
    /// Package identifier accepted by Google's `android sdk install`.
    pub fn android_cli_id(&self) -> String {
        match self {
            Self::PlatformTools => "platform-tools".into(),
            Self::BuildTools(v) => format!("build-tools/{v}"),
            Self::Platform(api) => format!("platforms/android-{api}"),
        }
    }

    /// Package identifier accepted by legacy `sdkmanager`.
    pub fn sdkmanager_id(&self) -> String {
        match self {
            Self::PlatformTools => "platform-tools".into(),
            Self::BuildTools(v) => format!("build-tools;{v}"),
            Self::Platform(api) => format!("platforms;android-{api}"),
        }
    }
}

/// Options controlling `crow setup` and `crow doctor --fix`.
#[derive(Debug, Clone)]
pub struct SetupOptions {
    pub project_dir: PathBuf,
    pub crow_home: PathBuf,
    pub sdk_dir: Option<PathBuf>,
    pub api: Option<String>,
    /// `Some(true)` = `--emulator`, `Some(false)` = `--no-emulator`, `None` = suggest in TTY.
    pub emulator: Option<bool>,
    /// Cloud/VM headless mode: never offer emulator, keep platform-tools, warm Robolectric/R8/bundletool + scaffold caches.
    pub headless: bool,
    pub modify_path: bool,
    pub yes: bool,
    pub json: bool,
}

/// Checks whether the host OS/architecture supports Android SDK build-tools and headless runtimes.
///
/// Linux x86_64 and macOS (arm64/x86_64) are supported. On Linux arm64 (`aarch64`), Robolectric's
/// `nativeruntime-dist-compat:1.0.20` ships `native/linux/aarch64/librobolectric-nativeruntime.so`,
/// but Google's Android SDK `build-tools` (`aapt2`) and `platform-tools` (`adb`) only publish
/// Linux x86_64 binaries — fail fast before downloading anything.
pub fn check_host_architecture(os: &str, arch: &str) -> Result<(), CliError> {
    if os == "linux" && matches!(arch, "aarch64" | "arm64") {
        return Err(CliError::new(
            "unsupported_arch",
            "Linux arm64 (aarch64) is missing official Google Android SDK build-tools ('aapt2') and platform-tools ('adb') binaries",
        )
        .with_help(
            "Use a Linux x86_64 machine (for example Fly.io x86_64 or an amd64 VM). Robolectric's native runtime ships linux/aarch64, but Google's Android SDK build-tools/aapt2 does not.",
        ));
    }
    Ok(())
}

/// Notice printed whenever `--yes` accepts Android SDK licenses non-interactively.
pub const ANDROID_SDK_LICENSE_NOTICE: &str = "Accepted Android SDK License (android-sdk-license): https://developer.android.com/studio/terms";

/// Pure, inspectable setup plan computed from the current host environment.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SetupPlan {
    pub java_ok: bool,
    pub java_detail: String,
    pub jdk_install_dir: PathBuf,
    pub needs_jdk_install: bool,
    pub crow_bin_dir: PathBuf,
    pub crow_in_path: bool,
    pub sdk_dir: PathBuf,
    pub compile_sdk: String,
    pub android_cli_path: Option<PathBuf>,
    pub sdkmanager_path: Option<PathBuf>,
    pub android_cli_install_dir: PathBuf,
    pub missing_sdk_packages: Vec<SdkPackage>,
    pub existing_avds: Vec<String>,
    pub connected_devices: usize,
    pub shell: ShellKind,
    pub profile_path: Option<PathBuf>,
    pub profile_additions: Vec<String>,
    pub install_emulator: bool,
}

impl SetupPlan {
    /// Returns `true` when `crow setup` has at least one action to perform.
    pub fn has_actions(&self) -> bool {
        self.needs_jdk_install
            || !self.missing_sdk_packages.is_empty()
            || !self.profile_additions.is_empty()
            || self.install_emulator
    }

    /// Returns `true` when Google's `android` CLI needs to be downloaded before executing.
    pub fn needs_android_cli_download(&self) -> bool {
        if self.android_cli_path.is_some() {
            return false;
        }
        if self.install_emulator {
            return true;
        }
        !self.missing_sdk_packages.is_empty() && self.sdkmanager_path.is_none()
    }

    /// Encodes the plan as structured JSON for `--json`.
    pub fn to_json(&self, dry_run: bool, actions: &[String], doctor_report: Option<&DoctorReport>) -> JsonValue {
        let report_ok = doctor_report
            .map(DoctorReport::all_ok)
            .unwrap_or(self.java_ok && !self.has_actions());
        let ok = if dry_run {
            report_ok && !self.has_actions()
        } else {
            report_ok
        };
        let mut b = JsonObjectBuilder::new()
            .bool_field("ok", ok)
            .bool_field("dryRun", dry_run)
            .bool_field("javaOk", self.java_ok)
            .str_field("javaDetail", &self.java_detail)
            .bool_field("needsJdkInstall", self.needs_jdk_install)
            .str_field("jdkInstallDir", self.jdk_install_dir.to_string_lossy())
            .str_field("sdkDir", self.sdk_dir.to_string_lossy())
            .str_field("compileSdk", &self.compile_sdk)
            .bool_field("crowInPath", self.crow_in_path)
            .bool_field("needsAndroidCliInstall", self.needs_android_cli_download())
            .field(
                "missingSdkPackages",
                JsonValue::Array(
                    self.missing_sdk_packages
                        .iter()
                        .map(|p| JsonValue::String(p.android_cli_id()))
                        .collect(),
                ),
            )
            .field(
                "existingAvds",
                JsonValue::Array(
                    self.existing_avds
                        .iter()
                        .cloned()
                        .map(JsonValue::String)
                        .collect(),
                ),
            )
            .bool_field("installEmulator", self.install_emulator)
            .field(
                "profileAdditions",
                JsonValue::Array(
                    self.profile_additions
                        .iter()
                        .cloned()
                        .map(JsonValue::String)
                        .collect(),
                ),
            )
            .field(
                "actions",
                JsonValue::Array(actions.iter().cloned().map(JsonValue::String).collect()),
            );
        if let Some(ref p) = self.android_cli_path {
            b = b.str_field("androidCli", p.to_string_lossy());
        }
        if let Some(ref p) = self.profile_path {
            b = b.str_field("profilePath", p.to_string_lossy());
        }
        if let Some(rep) = doctor_report {
            b = b.field("doctor", rep.to_json());
        }
        b.build()
    }
}

/// Computes the default Android SDK directory (`~/Library/Android/sdk` on macOS, `~/Android/Sdk`
/// on Linux).
pub fn default_sdk_dir(home: &Path, is_macos: bool) -> PathBuf {
    if is_macos {
        home.join("Library").join("Android").join("sdk")
    } else {
        home.join("Android").join("Sdk")
    }
}

/// Maps host `(os, arch)` to Google's official `android` CLI binary URL.
pub fn android_cli_download_url(os: &str, arch: &str) -> Result<String, CliError> {
    let target = match (os, arch) {
        ("macos", "aarch64") => "darwin_arm64",
        ("macos", "x86_64") => "darwin_x86_64",
        ("linux", "aarch64") => "linux_arm64",
        ("linux", "x86_64") => "linux_x86_64",
        _ => {
            return Err(CliError::new(
                "unsupported_platform",
                format!("Automatic Android CLI install is not supported on {os}/{arch}"),
            )
            .with_help(
                "Install Android SDK Command-line Tools manually from https://developer.android.com/studio#command-line-tools-only",
            ));
        }
    };
    Ok(format!(
        "https://dl.google.com/android/cli/latest/{target}/android"
    ))
}

/// Maps host `(os, arch)` to the official Eclipse Adoptium Temurin JDK 21 tarball URL.
pub fn temurin_jdk21_download_url(os: &str, arch: &str) -> Result<String, CliError> {
    let (os_seg, arch_seg) = match (os, arch) {
        ("macos", "aarch64") => ("mac", "aarch64"),
        ("macos", "x86_64") => ("mac", "x64"),
        ("linux", "aarch64") => ("linux", "aarch64"),
        ("linux", "x86_64") => ("linux", "x64"),
        _ => {
            return Err(CliError::new(
                "unsupported_platform",
                format!("Automatic JDK 21 install is not supported on {os}/{arch}"),
            )
            .with_help("Install JDK 21 manually from https://adoptium.net/temurin/releases/?version=21"));
        }
    };
    Ok(format!(
        "https://api.adoptium.net/v3/binary/latest/21/ga/{os_seg}/{arch_seg}/jdk/hotspot/normal/eclipse?project=jdk"
    ))
}

/// Returns `build-tools` version string corresponding to an Android API level (e.g. `"36"` ->
/// `"36.0.0"`).
pub fn build_tools_version_for_api(api: &str) -> String {
    let major = api
        .split('.')
        .next()
        .and_then(|s| s.parse::<u32>().ok())
        .unwrap_or(36);
    format!("{major}.0.0")
}

/// Escapes characters special inside double-quoted POSIX strings.
fn escape_double_quoted_sh(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for c in raw.chars() {
        match c {
            '\\' | '"' | '$' | '`' => {
                out.push('\\');
                out.push(c);
            }
            _ => out.push(c),
        }
    }
    out
}

/// Escapes characters special inside double-quoted Fish strings (`\`, `"`, `$`).
fn escape_double_quoted_fish(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for c in raw.chars() {
        match c {
            '\\' | '"' | '$' => {
                out.push('\\');
                out.push(c);
            }
            _ => out.push(c),
        }
    }
    out
}

fn escape_for_shell(shell: ShellKind, raw: &str) -> String {
    match shell {
        ShellKind::Fish => escape_double_quoted_fish(raw),
        ShellKind::Zsh | ShellKind::Bash | ShellKind::Sh => escape_double_quoted_sh(raw),
    }
}

/// Checks whether `needle` appears on any non-comment line of `profile_content`.
fn profile_contains_active_line(profile_content: &str, needle: &str) -> bool {
    profile_content.lines().any(|line| {
        let trimmed = line.trim();
        !trimmed.is_empty() && !trimmed.starts_with('#') && trimmed.contains(needle)
    })
}

/// Computes idempotent shell profile lines to add any missing `path_dirs` and `ANDROID_HOME`.
pub fn plan_profile_lines(
    shell: ShellKind,
    existing_profile: &str,
    path_dirs: &[PathBuf],
    android_home: Option<&Path>,
) -> Vec<String> {
    let mut lines = Vec::new();
    if let Some(sdk) = android_home {
        let sdk_str = escape_for_shell(shell, &sdk.display().to_string());
        if !profile_contains_active_line(existing_profile, "ANDROID_HOME") {
            match shell {
                ShellKind::Fish => lines.push(format!("set -gx ANDROID_HOME \"{sdk_str}\"")),
                ShellKind::Zsh | ShellKind::Bash | ShellKind::Sh => {
                    lines.push(format!("export ANDROID_HOME=\"{sdk_str}\""));
                }
            }
        }
    }
    let mut seen = BTreeSet::new();
    for dir in path_dirs {
        let raw = dir.display().to_string();
        if raw.is_empty() || !seen.insert(raw.clone()) {
            continue;
        }
        let escaped = escape_for_shell(shell, &raw);
        if profile_contains_active_line(existing_profile, &raw)
            || profile_contains_active_line(existing_profile, &escaped)
        {
            continue;
        }
        match shell {
            ShellKind::Fish => lines.push(format!("fish_add_path \"{escaped}\"")),
            ShellKind::Zsh | ShellKind::Bash | ShellKind::Sh => {
                lines.push(format!("export PATH=\"{escaped}:$PATH\""));
            }
        }
    }
    lines
}

/// Appends `# Crow CLI` + `lines` to `profile_path`, creating parent directories as needed.
pub fn append_profile_lines(profile_path: &Path, lines: &[String]) -> Result<(), String> {
    if lines.is_empty() {
        return Ok(());
    }
    if let Some(parent) = profile_path.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("failed to create {}: {e}", parent.display()))?;
    }
    let existing = fs::read_to_string(profile_path).unwrap_or_default();
    let mut updated = existing;
    if !updated.is_empty() && !updated.ends_with('\n') {
        updated.push('\n');
    }
    if !updated.is_empty() {
        updated.push('\n');
    }
    updated.push_str("# Crow CLI\n");
    for line in lines {
        updated.push_str(line);
        updated.push('\n');
    }
    fs::write(profile_path, updated)
        .map_err(|e| format!("failed to write {}: {e}", profile_path.display()))
}

/// Checks whether `target_dir` is already listed in a `PATH` environment string.
pub fn dir_is_in_path(path_env: Option<&str>, target_dir: &Path) -> bool {
    let Some(path_str) = path_env else {
        return false;
    };
    let target_canon = fs::canonicalize(target_dir).unwrap_or_else(|_| target_dir.to_path_buf());
    for entry in env::split_paths(path_str) {
        if entry == target_dir {
            return true;
        }
        if let Ok(c) = fs::canonicalize(&entry) {
            if c == target_canon {
                return true;
            }
        }
    }
    false
}

/// Searches for Google's official `android` CLI binary in `PATH`, `~/.local/bin`, and
/// `<sdk>/cmdline-tools/latest/bin`.
pub fn find_android_cli(sdk_dir: Option<&Path>, env: &DoctorEnv) -> Option<PathBuf> {
    let bin_name = if cfg!(windows) { "android.exe" } else { "android" };
    if let Some(path_var) = env.env_vars.get("PATH") {
        for dir in env::split_paths(path_var) {
            let p = dir.join(bin_name);
            if p.is_file() {
                return Some(p);
            }
        }
    }
    if let Some(home) = env.get("HOME").or_else(|| env.get("USERPROFILE")) {
        let local_bin = PathBuf::from(home).join(".local").join("bin").join(bin_name);
        if local_bin.is_file() {
            return Some(local_bin);
        }
    }
    if let Some(sdk) = sdk_dir {
        let bundled = sdk
            .join("cmdline-tools")
            .join("latest")
            .join("bin")
            .join(bin_name);
        if bundled.is_file() {
            return Some(bundled);
        }
    }
    None
}

/// Searches for legacy `sdkmanager` in `<sdk>/cmdline-tools/*/bin` and `PATH`.
pub fn find_sdkmanager(sdk_dir: Option<&Path>, env: &DoctorEnv) -> Option<PathBuf> {
    let bin_name = if cfg!(windows) {
        "sdkmanager.bat"
    } else {
        "sdkmanager"
    };
    if let Some(sdk) = sdk_dir {
        let latest = sdk
            .join("cmdline-tools")
            .join("latest")
            .join("bin")
            .join(bin_name);
        if latest.is_file() {
            return Some(latest);
        }
        let ct_root = sdk.join("cmdline-tools");
        if let Ok(entries) = fs::read_dir(&ct_root) {
            let mut dirs: Vec<PathBuf> = entries
                .filter_map(Result::ok)
                .map(|e| e.path())
                .filter(|p| p.is_dir())
                .collect();
            dirs.sort();
            dirs.reverse();
            for d in dirs {
                let candidate = d.join("bin").join(bin_name);
                if candidate.is_file() {
                    return Some(candidate);
                }
            }
        }
    }
    if let Some(path_var) = env.env_vars.get("PATH") {
        for dir in env::split_paths(path_var) {
            let p = dir.join(bin_name);
            if p.is_file() {
                return Some(p);
            }
        }
    }
    None
}

/// Searches for the Android `emulator` binary in `<sdk>/emulator` and `PATH`.
pub fn find_emulator_bin(sdk_dir: Option<&Path>, env: &DoctorEnv) -> Option<PathBuf> {
    let bin_name = if cfg!(windows) {
        "emulator.exe"
    } else {
        "emulator"
    };
    if let Some(sdk) = sdk_dir {
        let p = sdk.join("emulator").join(bin_name);
        if p.is_file() {
            return Some(p);
        }
    }
    if let Some(path_var) = env.env_vars.get("PATH") {
        for dir in env::split_paths(path_var) {
            let p = dir.join(bin_name);
            if p.is_file() {
                return Some(p);
            }
        }
    }
    None
}

/// Pure parser for `android emulator list` / `emulator -list-avds` output, filtering log prefixes.
pub fn parse_avd_list(output: &str) -> Vec<String> {
    let mut seen = BTreeSet::new();
    let mut avds = Vec::new();
    for raw in output.lines() {
        let line = raw.trim();
        if line.is_empty()
            || line.starts_with("INFO")
            || line.starts_with("WARNING")
            || line.starts_with("ERROR")
            || line.starts_with('*')
            || line.starts_with("---")
            || line.contains('|')
            || line.to_ascii_lowercase().starts_with("no ")
        {
            continue;
        }
        // `android emulator list` prints plain AVD names (no whitespace); skip status prose.
        let token = line.split_whitespace().next().unwrap_or("");
        if token.is_empty() || token != line {
            continue;
        }
        if seen.insert(token.to_string()) {
            avds.push(token.to_string());
        }
    }
    avds
}

/// Lists installed Android Virtual Devices (AVDs) using `android emulator list`,
/// `emulator -list-avds`, or `~/.android/avd/*.ini` fallback.
pub fn list_avds(sdk_dir: Option<&Path>, env: &DoctorEnv) -> Vec<String> {
    if let Some(android_cli) = find_android_cli(sdk_dir, env) {
        let mut cmd = Command::new(&android_cli);
        if let Some(sdk) = sdk_dir {
            cmd.arg(format!("--sdk={}", sdk.display()));
        }
        cmd.args(["emulator", "list"])
            .stdin(Stdio::null())
            .stderr(Stdio::null());
        if let Ok(out) = cmd.output() {
            if out.status.success() {
                let text = String::from_utf8_lossy(&out.stdout);
                return parse_avd_list(&text);
            }
        }
    }
    if let Some(emu) = find_emulator_bin(sdk_dir, env) {
        if let Ok(out) = Command::new(&emu)
            .arg("-list-avds")
            .stdin(Stdio::null())
            .stderr(Stdio::null())
            .output()
        {
            if out.status.success() {
                let text = String::from_utf8_lossy(&out.stdout);
                return parse_avd_list(&text);
            }
        }
    }
    // Zero-subprocess fallback: scan ~/.android/avd/*.ini.
    let avd_dir = env
        .get("ANDROID_AVD_HOME")
        .map(PathBuf::from)
        .or_else(|| {
            env.get("HOME")
                .or_else(|| env.get("USERPROFILE"))
                .map(|h| PathBuf::from(h).join(".android").join("avd"))
        });
    let Some(dir) = avd_dir else {
        return Vec::new();
    };
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut avds: Vec<String> = entries
        .filter_map(Result::ok)
        .map(|e| e.path())
        .filter(|p| p.extension().and_then(|s| s.to_str()) == Some("ini"))
        .filter_map(|p| p.file_stem().and_then(|s| s.to_str()).map(ToOwned::to_owned))
        .collect();
    avds.sort();
    avds
}

/// Computes a pure [`SetupPlan`] without mutating the filesystem or touching the network.
pub fn plan_setup(opts: &SetupOptions, env: &DoctorEnv, is_macos: bool) -> SetupPlan {
    let java_check = doctor::check_java(env);
    let (detected_api, _) = doctor::project_compile_sdk(&opts.project_dir);
    let compile_sdk = opts
        .api
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned)
        .unwrap_or(detected_api);

    let home = env
        .get("HOME")
        .or_else(|| env.get("USERPROFILE"))
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("."));

    let detected_sdk = doctor::find_sdk_dir(env);
    let sdk_dir = opts
        .sdk_dir
        .clone()
        .or(detected_sdk)
        .unwrap_or_else(|| default_sdk_dir(&home, is_macos));
    let sdk_exists = sdk_dir.is_dir();

    // Always inspect the exact target `sdk_dir` (even when `--sdk-dir` overrides an existing
    // host SDK) so missing packages are never masked by another SDK directory.
    let mut missing_sdk_packages = Vec::new();
    let adb_names = if cfg!(windows) {
        ["adb.exe", "adb"]
    } else {
        ["adb", "adb.exe"]
    };
    let adb_ok = adb_names
        .iter()
        .any(|name| sdk_dir.join("platform-tools").join(name).is_file())
        || (opts.sdk_dir.is_none() && doctor::find_adb_binary(env).is_some());
    if !adb_ok {
        missing_sdk_packages.push(SdkPackage::PlatformTools);
    }

    let bt_dirs = doctor::sorted_build_tools_dirs(&sdk_dir);
    let has_aapt2 = bt_dirs
        .iter()
        .any(|d| d.join("aapt2").is_file() || d.join("aapt2.exe").is_file());
    let has_d8 = bt_dirs.iter().any(|d| d.join("lib").join("d8.jar").is_file());
    let has_apksigner = bt_dirs.iter().any(|d| {
        d.join("apksigner").is_file()
            || d.join("apksigner.bat").is_file()
            || d.join("lib").join("apksigner.jar").is_file()
    });
    if !(has_aapt2 && has_d8 && has_apksigner) {
        missing_sdk_packages.push(SdkPackage::BuildTools(build_tools_version_for_api(
            &compile_sdk,
        )));
    }

    let platform_jar = sdk_dir
        .join("platforms")
        .join(format!("android-{compile_sdk}"))
        .join("android.jar");
    if !platform_jar.is_file() {
        missing_sdk_packages.push(SdkPackage::Platform(compile_sdk.clone()));
    }

    let android_cli_path = find_android_cli(Some(&sdk_dir), env);
    let sdkmanager_path = find_sdkmanager(Some(&sdk_dir), env);
    let android_cli_install_dir = home.join(".local").join("bin");

    let existing_avds = if env.probe_devices {
        list_avds(Some(&sdk_dir), env)
    } else {
        Vec::new()
    };

    let connected_devices = if env.probe_devices {
        device::list_devices(&opts.project_dir, &opts.crow_home)
            .map(|list| list.into_iter().filter(|d| d.state == DeviceState::Online).count())
            .unwrap_or(0)
    } else {
        0
    };

    let crow_bin_dir = opts.crow_home.join("bin");
    let path_env = env.env_vars.get("PATH").map(String::as_str);
    let crow_in_path = dir_is_in_path(path_env, &crow_bin_dir);

    let shell = ShellKind::detect(env.get("SHELL"));
    let zdotdir = env.get("ZDOTDIR").map(PathBuf::from);
    let xdg_config_home = env.get("XDG_CONFIG_HOME").map(PathBuf::from);
    let profile_path = if opts.modify_path {
        Some(shell.profile_path(&home, zdotdir.as_deref(), xdg_config_home.as_deref(), is_macos))
    } else {
        None
    };

    let install_emulator = opts.emulator == Some(true);
    let will_install_android_cli = android_cli_path.is_none()
        && (install_emulator || (!missing_sdk_packages.is_empty() && sdkmanager_path.is_none()));

    let mut desired_path_dirs = Vec::new();
    if !crow_in_path {
        desired_path_dirs.push(crow_bin_dir.clone());
    }
    if will_install_android_cli && !dir_is_in_path(path_env, &android_cli_install_dir) {
        desired_path_dirs.push(android_cli_install_dir.clone());
    }
    let platform_tools_dir = sdk_dir.join("platform-tools");
    if (!missing_sdk_packages.is_empty() || sdk_exists) && !dir_is_in_path(path_env, &platform_tools_dir) {
        desired_path_dirs.push(platform_tools_dir);
    }

    let need_android_home = env.env_vars.get("ANDROID_HOME").map(|s| s.trim().is_empty()).unwrap_or(true)
        && (!missing_sdk_packages.is_empty() || sdk_exists);

    let profile_additions = match &profile_path {
        Some(path) => {
            let existing = fs::read_to_string(path).unwrap_or_default();
            plan_profile_lines(
                shell,
                &existing,
                &desired_path_dirs,
                if need_android_home {
                    Some(sdk_dir.as_path())
                } else {
                    None
                },
            )
        }
        None => Vec::new(),
    };

    SetupPlan {
        java_ok: java_check.ok,
        java_detail: java_check.detail,
        jdk_install_dir: opts.crow_home.join("jdk"),
        needs_jdk_install: !java_check.ok,
        crow_bin_dir,
        crow_in_path,
        sdk_dir,
        compile_sdk,
        android_cli_path,
        sdkmanager_path,
        android_cli_install_dir,
        missing_sdk_packages,
        existing_avds,
        connected_devices,
        shell,
        profile_path,
        profile_additions,
        install_emulator,
    }
}

/// Runs a child tool command while keeping `crow`'s `stdout` strictly clean in `--json` mode.
/// Returns `(status, captured_detail)` where `captured_detail` is non-empty only when `capture`
/// is `true` and the child wrote output.
fn run_child_command(
    cmd: &mut Command,
    capture: bool,
) -> std::io::Result<(std::process::ExitStatus, String)> {
    if capture {
        let out = cmd.output()?;
        let stderr = String::from_utf8_lossy(&out.stderr);
        let stdout = String::from_utf8_lossy(&out.stdout);
        let detail = if !stderr.trim().is_empty() {
            stderr.trim().to_string()
        } else {
            stdout.trim().to_string()
        };
        Ok((out.status, detail))
    } else {
        Ok((cmd.status()?, String::new()))
    }
}

/// Applies `JAVA_HOME` (and prepends `<java_home>/bin` to `PATH`) on a child command when Crow
/// resolved a JDK (e.g. freshly installed `$CROW_HOME/jdk`) so tools like `sdkmanager` find Java.
fn apply_java_env(cmd: &mut Command, java_home: Option<&Path>, env: &DoctorEnv) {
    let Some(home) = java_home else {
        return;
    };
    cmd.env("JAVA_HOME", home);
    let bin = home.join("bin");
    let current_path = env.env_vars.get("PATH").map(String::as_str).unwrap_or("");
    let sep = if cfg!(windows) { ";" } else { ":" };
    let next_path = if current_path.is_empty() {
        bin.display().to_string()
    } else {
        format!("{}{sep}{current_path}", bin.display())
    };
    cmd.env("PATH", next_path);
}

/// Downloads and unpacks Eclipse Temurin JDK 21 into `<crow_home>/jdk` (no Homebrew or sudo).
pub fn install_jdk_21(
    crow_home: &Path,
    url_override: Option<&str>,
    quiet_json: bool,
    err: &mut dyn Write,
    profile: TermProfile,
) -> Result<PathBuf, CliError> {
    let url = match url_override {
        Some(u) if !u.trim().is_empty() => u.trim().to_string(),
        _ => temurin_jdk21_download_url(env::consts::OS, env::consts::ARCH)?,
    };
    fs::create_dir_all(crow_home).map_err(|e| {
        CliError::new(
            "setup_io",
            format!("Failed to create {}: {e}", crow_home.display()),
        )
    })?;

    let st = Style::new(profile);
    if !quiet_json {
        let _ = writeln!(
            err,
            "  {} Downloading Eclipse Temurin JDK 21 (~200 MB)...",
            st.dim("›")
        );
    }

    let pid = std::process::id();
    let stage = crow_home.join(format!("jdk-stage.{pid}"));
    let archive = crow_home.join(format!("jdk-download.{pid}.tar.gz"));
    let _ = fs::remove_dir_all(&stage);
    let _ = fs::remove_file(&archive);
    fs::create_dir_all(&stage).map_err(|e| {
        CliError::new(
            "setup_io",
            format!("Failed to create staging dir {}: {e}", stage.display()),
        )
    })?;

    let mut curl_cmd = Command::new("curl");
    curl_cmd
        .args(["-fsSL", &url, "-o"])
        .arg(&archive)
        .stdin(Stdio::null());
    let (dl, dl_detail) = run_child_command(&mut curl_cmd, quiet_json).map_err(|e| {
        let _ = fs::remove_dir_all(&stage);
        CliError::new("missing_curl", format!("Failed to run 'curl': {e}"))
            .with_help("Install curl or install JDK 21 manually from https://adoptium.net.")
    })?;
    if !dl.success() {
        let _ = fs::remove_file(&archive);
        let _ = fs::remove_dir_all(&stage);
        let suffix = if dl_detail.is_empty() {
            String::new()
        } else {
            format!(": {dl_detail}")
        };
        return Err(CliError::new(
            "jdk_download_failed",
            format!("Failed to download JDK 21 from {url} ({dl}){suffix}"),
        )
        .with_help("Check your network connection and re-run 'crow setup'."));
    }

    if !quiet_json {
        let _ = writeln!(err, "  {} Extracting JDK 21...", st.dim("›"));
    }
    let mut tar_cmd = Command::new("tar");
    tar_cmd
        .args(["-xzf"])
        .arg(&archive)
        .arg("-C")
        .arg(&stage)
        .stdin(Stdio::null());
    let (untar, untar_detail) = run_child_command(&mut tar_cmd, quiet_json).map_err(|e| {
        let _ = fs::remove_file(&archive);
        let _ = fs::remove_dir_all(&stage);
        CliError::new("missing_tar", format!("Failed to run 'tar': {e}"))
    })?;
    let _ = fs::remove_file(&archive);
    if !untar.success() {
        let _ = fs::remove_dir_all(&stage);
        let suffix = if untar_detail.is_empty() {
            String::new()
        } else {
            format!(": {untar_detail}")
        };
        return Err(CliError::new(
            "jdk_extract_failed",
            format!("Failed to extract JDK 21 archive ({untar}){suffix}"),
        ));
    }

    let Some(extracted_home) = find_extracted_jdk_home(&stage) else {
        let _ = fs::remove_dir_all(&stage);
        return Err(CliError::new(
            "jdk_layout_error",
            "Extracted JDK archive did not contain bin/java",
        ));
    };

    let target = crow_home.join("jdk");
    let backup = crow_home.join(format!("jdk-old.{pid}"));
    let _ = fs::remove_dir_all(&backup);
    if target.exists() {
        fs::rename(&target, &backup).map_err(|e| {
            let _ = fs::remove_dir_all(&stage);
            CliError::new(
                "setup_io",
                format!("Failed to rotate existing {}: {e}", target.display()),
            )
        })?;
    }
    if let Err(e) = fs::rename(&extracted_home, &target) {
        if backup.exists() {
            let _ = fs::rename(&backup, &target);
        }
        let _ = fs::remove_dir_all(&stage);
        return Err(CliError::new(
            "setup_io",
            format!("Failed to install JDK at {}: {e}", target.display()),
        ));
    }
    let _ = fs::remove_dir_all(&backup);
    let _ = fs::remove_dir_all(&stage);

    if !quiet_json {
        let _ = writeln!(
            err,
            "  {} Installed JDK 21 at {}",
            st.ok_glyph(),
            target.display()
        );
    }
    Ok(target)
}

fn find_extracted_jdk_home(stage: &Path) -> Option<PathBuf> {
    let java_exe = if cfg!(windows) { "java.exe" } else { "java" };
    if stage.join("bin").join(java_exe).is_file() {
        return Some(stage.to_path_buf());
    }
    let entries = fs::read_dir(stage).ok()?;
    for entry in entries.filter_map(Result::ok) {
        let p = entry.path();
        if !p.is_dir() {
            continue;
        }
        let macos_home = p.join("Contents").join("Home");
        if macos_home.join("bin").join(java_exe).is_file() {
            return Some(macos_home);
        }
        if p.join("bin").join(java_exe).is_file() {
            return Some(p);
        }
    }
    None
}

/// Downloads Google's official `android` CLI binary into `install_dir/android`.
pub fn install_android_cli(
    install_dir: &Path,
    url_override: Option<&str>,
    quiet_json: bool,
    err: &mut dyn Write,
    profile: TermProfile,
) -> Result<PathBuf, CliError> {
    let url = match url_override {
        Some(u) if !u.trim().is_empty() => u.trim().to_string(),
        _ => android_cli_download_url(env::consts::OS, env::consts::ARCH)?,
    };
    fs::create_dir_all(install_dir).map_err(|e| {
        CliError::new(
            "setup_io",
            format!("Failed to create {}: {e}", install_dir.display()),
        )
    })?;

    let st = Style::new(profile);
    if !quiet_json {
        let _ = writeln!(
            err,
            "  {} Downloading Google Android CLI ({})...",
            st.dim("›"),
            url
        );
    }

    let bin_name = if cfg!(windows) { "android.exe" } else { "android" };
    let target = install_dir.join(bin_name);
    let tmp = install_dir.join(format!("{bin_name}.tmp.{}", std::process::id()));

    let mut curl_cmd = Command::new("curl");
    curl_cmd
        .args(["-fsSL", &url, "-o"])
        .arg(&tmp)
        .stdin(Stdio::null());
    let (status, detail) = run_child_command(&mut curl_cmd, quiet_json).map_err(|e| {
        CliError::new("missing_curl", format!("Failed to run 'curl': {e}"))
            .with_help("Install curl or download the Android CLI manually.")
    })?;
    if !status.success() {
        let _ = fs::remove_file(&tmp);
        let suffix = if detail.is_empty() {
            String::new()
        } else {
            format!(": {detail}")
        };
        return Err(CliError::new(
            "download_failed",
            format!("Failed to download Android CLI from {url} ({status}){suffix}"),
        )
        .with_help("Check your network connection and re-run 'crow setup'."));
    }

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(0o755));
    }

    fs::rename(&tmp, &target).map_err(|e| {
        let _ = fs::remove_file(&tmp);
        CliError::new(
            "setup_io",
            format!("Failed to install Android CLI at {}: {e}", target.display()),
        )
    })?;

    if !quiet_json {
        let _ = writeln!(
            err,
            "  {} Installed Android CLI at {}",
            st.ok_glyph(),
            target.display()
        );
    }
    Ok(target)
}

/// Installs missing Android SDK packages using Google's `android` CLI (preferred) or legacy
/// `sdkmanager` (fallback).
#[allow(clippy::too_many_arguments)]
pub fn install_sdk_packages(
    sdk_dir: &Path,
    packages: &[SdkPackage],
    android_cli: Option<&Path>,
    sdkmanager: Option<&Path>,
    java_home: Option<&Path>,
    env: &DoctorEnv,
    quiet_json: bool,
    err: &mut dyn Write,
    profile: TermProfile,
) -> Result<(), CliError> {
    if packages.is_empty() {
        return Ok(());
    }
    fs::create_dir_all(sdk_dir).map_err(|e| {
        CliError::new(
            "setup_io",
            format!("Failed to create Android SDK directory {}: {e}", sdk_dir.display()),
        )
    })?;
    let st = Style::new(profile);

    if let Some(android) = android_cli {
        if !quiet_json {
            let _ = writeln!(err, "  {} {}", st.dim("›"), ANDROID_SDK_LICENSE_NOTICE);
        }
        for pkg in packages {
            let id = pkg.android_cli_id();
            if !quiet_json {
                let _ = writeln!(
                    err,
                    "  {} Installing Android SDK package '{}'...",
                    st.dim("›"),
                    id
                );
            }
            let mut cmd = Command::new(android);
            apply_java_env(&mut cmd, java_home, env);
            cmd.arg(format!("--sdk={}", sdk_dir.display()))
                .args(["sdk", "install", "--accept-licenses", &id]);
            let (status, detail) = run_child_command(&mut cmd, quiet_json).map_err(|e| {
                CliError::new(
                    "android_cli_error",
                    format!("Failed to run '{} sdk install {id}': {e}", android.display()),
                )
            })?;
            if !status.success() {
                // Retry without `--accept-licenses` if an older android CLI release rejects it.
                let mut fallback = Command::new(android);
                apply_java_env(&mut fallback, java_home, env);
                fallback
                    .arg(format!("--sdk={}", sdk_dir.display()))
                    .args(["sdk", "install", &id]);
                let (fb_status, fb_detail) =
                    run_child_command(&mut fallback, quiet_json).map_err(|e| {
                        CliError::new(
                            "android_cli_error",
                            format!("Failed to run '{} sdk install {id}': {e}", android.display()),
                        )
                    })?;
                if !fb_status.success() {
                    let chosen = if !fb_detail.is_empty() { fb_detail } else { detail };
                    let suffix = if chosen.is_empty() {
                        String::new()
                    } else {
                        format!(": {chosen}")
                    };
                    return Err(CliError::new(
                        "sdk_install_failed",
                        format!("'android sdk install {id}' failed ({fb_status}){suffix}"),
                    )
                    .with_help(format!(
                        "Try running '{} --sdk={} sdk install {id}' directly to inspect the output.",
                        android.display(),
                        sdk_dir.display()
                    )));
                }
            }
            if !quiet_json {
                let _ = writeln!(err, "  {} Installed {}", st.ok_glyph(), id);
            }
        }
        return Ok(());
    }

    if let Some(sdkman) = sdkmanager {
        let ids: Vec<String> = packages.iter().map(SdkPackage::sdkmanager_id).collect();
        if !quiet_json {
            let _ = writeln!(err, "  {} {}", st.dim("›"), ANDROID_SDK_LICENSE_NOTICE);
            let _ = writeln!(
                err,
                "  {} Installing Android SDK packages via sdkmanager: {}...",
                st.dim("›"),
                ids.join(", ")
            );
        }
        let mut cmd = Command::new(sdkman);
        apply_java_env(&mut cmd, java_home, env);
        cmd.arg(format!("--sdk_root={}", sdk_dir.display()))
            .args(&ids)
            .stdin(Stdio::piped());
        if quiet_json {
            cmd.stdout(Stdio::piped()).stderr(Stdio::piped());
        }
        let mut child = cmd.spawn().map_err(|e| {
            CliError::new(
                "sdkmanager_error",
                format!("Failed to run '{}': {e}", sdkman.display()),
            )
        })?;
        if let Some(mut stdin) = child.stdin.take() {
            let _ = stdin.write_all("y\n".repeat(32).as_bytes());
        }
        let (status, detail) = if quiet_json {
            let out = child.wait_with_output().map_err(|e| {
                CliError::new(
                    "sdkmanager_error",
                    format!("Failed waiting for sdkmanager: {e}"),
                )
            })?;
            let stderr = String::from_utf8_lossy(&out.stderr);
            let stdout = String::from_utf8_lossy(&out.stdout);
            let d = if !stderr.trim().is_empty() {
                stderr.trim().to_string()
            } else {
                stdout.trim().to_string()
            };
            (out.status, d)
        } else {
            let st_res = child.wait().map_err(|e| {
                CliError::new(
                    "sdkmanager_error",
                    format!("Failed waiting for sdkmanager: {e}"),
                )
            })?;
            (st_res, String::new())
        };
        if !status.success() {
            let suffix = if detail.is_empty() {
                String::new()
            } else {
                format!(": {detail}")
            };
            return Err(CliError::new(
                "sdk_install_failed",
                format!("sdkmanager failed ({status}){suffix}"),
            )
            .with_help(format!(
                "Run '{} --licenses' and retry 'crow setup'.",
                sdkman.display()
            )));
        }
        if !quiet_json {
            let _ = writeln!(
                err,
                "  {} Installed {}",
                st.ok_glyph(),
                ids.join(", ")
            );
        }
        return Ok(());
    }

    Err(CliError::new(
        "missing_sdk_installer",
        "Neither Google's 'android' CLI nor 'sdkmanager' is available to install Android SDK packages",
    )
    .with_help("Run 'crow setup' to install Google's Android CLI automatically."))
}

/// Creates a new default Android Virtual Device via Google's `android emulator create`.
pub fn create_emulator(
    android_cli: &Path,
    sdk_dir: &Path,
    profile_name: &str,
    env: &DoctorEnv,
    quiet_json: bool,
    err: &mut dyn Write,
    term: TermProfile,
) -> Result<Option<String>, CliError> {
    let before: BTreeSet<String> = list_avds(Some(sdk_dir), env).into_iter().collect();
    let st = Style::new(term);
    if !quiet_json {
        let _ = writeln!(
            err,
            "  {} Creating Android emulator ({profile_name}) via Android CLI...",
            st.dim("›")
        );
    }
    let mut cmd = Command::new(android_cli);
    cmd.arg(format!("--sdk={}", sdk_dir.display()))
        .args(["emulator", "create", profile_name]);
    let (status, detail) = run_child_command(&mut cmd, quiet_json).map_err(|e| {
        CliError::new(
            "emulator_create_failed",
            format!(
                "Failed to run '{} emulator create {profile_name}': {e}",
                android_cli.display()
            ),
        )
    })?;
    if !status.success() {
        let suffix = if detail.is_empty() {
            String::new()
        } else {
            format!(": {detail}")
        };
        return Err(CliError::new(
            "emulator_create_failed",
            format!("'android emulator create {profile_name}' failed ({status}){suffix}"),
        )
        .with_help(format!(
            "Run '{} emulator create --list-profiles' to inspect available device profiles.",
            android_cli.display()
        )));
    }
    let after = list_avds(Some(sdk_dir), env);
    let created = after
        .iter()
        .find(|name| !before.contains(*name))
        .cloned()
        .or_else(|| after.into_iter().next());
    if !quiet_json {
        if let Some(ref name) = created {
            let _ = writeln!(err, "  {} Created emulator '{name}'", st.ok_glyph());
        } else {
            let _ = writeln!(err, "  {} Emulator created", st.ok_glyph());
        }
    }
    Ok(created)
}

/// Starts `avd_name` and waits until it is booted and ready in `adb devices -l`, returning its
/// ADB serial (e.g. `emulator-5554`).
pub fn start_emulator_and_wait(
    project_dir: &Path,
    crow_home: &Path,
    sdk_dir: Option<&Path>,
    env: &DoctorEnv,
    avd_name: &str,
    err: &mut dyn Write,
    term: TermProfile,
) -> Result<String, CliError> {
    let st = Style::new(term);
    let before_online: BTreeSet<String> = device::list_devices(project_dir, crow_home)
        .unwrap_or_default()
        .into_iter()
        .filter(|d| d.state == DeviceState::Online)
        .map(|d| d.serial)
        .collect();

    if let Some(android_cli) = find_android_cli(sdk_dir, env) {
        let _ = writeln!(
            err,
            "  {} Starting emulator '{avd_name}' (waiting for boot)...",
            st.dim("›")
        );
        let mut cmd = Command::new(&android_cli);
        if let Some(sdk) = sdk_dir {
            cmd.arg(format!("--sdk={}", sdk.display()));
        }
        let status = cmd
            .args(["emulator", "start", avd_name])
            .stdin(Stdio::null())
            .status()
            .map_err(|e| {
                CliError::new(
                    "emulator_start_failed",
                    format!(
                        "Failed to run '{} emulator start {avd_name}': {e}",
                        android_cli.display()
                    ),
                )
            })?;
        if !status.success() {
            return Err(CliError::new(
                "emulator_start_failed",
                format!("'android emulator start {avd_name}' failed ({status})"),
            )
            .with_help(format!(
                "Try starting it manually: '{} emulator start {avd_name}'.",
                android_cli.display()
            )));
        }
        let poll_deadline = Instant::now() + Duration::from_secs(30);
        while Instant::now() < poll_deadline {
            if let Ok(devices) = device::list_devices(project_dir, crow_home) {
                if let Some(new_dev) = devices
                    .iter()
                    .find(|d| d.state == DeviceState::Online && !before_online.contains(&d.serial))
                    .or_else(|| {
                        devices.iter().find(|d| {
                            d.state == DeviceState::Online && d.serial.starts_with("emulator-")
                        })
                    })
                {
                    let _ = writeln!(
                        err,
                        "  {} Emulator ready ({})",
                        st.ok_glyph(),
                        new_dev.format_summary()
                    );
                    return Ok(new_dev.serial.clone());
                }
            }
            thread::sleep(Duration::from_secs(1));
        }
        return Err(CliError::new(
            "emulator_boot_timeout",
            format!("Emulator '{avd_name}' started via android CLI but did not become online in adb within 30s"),
        )
        .with_help("Run 'adb devices' to check emulator state and retry."));
    }

    let Some(emu_bin) = find_emulator_bin(sdk_dir, env) else {
        return Err(CliError::new(
            "missing_emulator",
            "Could not find 'android' CLI or Android 'emulator' binary",
        )
        .with_help("Run 'crow setup --emulator' to install the Android emulator."));
    };
    let Some(adb) = doctor::find_adb_binary(env) else {
        return Err(CliError::new(
            "missing_adb",
            "Could not find 'adb' to wait for the emulator to boot",
        )
        .with_help("Run 'crow setup' to install Android platform-tools."));
    };

    let _ = writeln!(
        err,
        "  {} Starting emulator '{avd_name}'...",
        st.dim("›")
    );
    let mut child = Command::new(&emu_bin)
        .args(["-avd", avd_name])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|e| {
            CliError::new(
                "emulator_start_failed",
                format!("Failed to launch '{} -avd {avd_name}': {e}", emu_bin.display()),
            )
        })?;

    let deadline = Instant::now() + Duration::from_secs(120);
    while Instant::now() < deadline {
        if let Ok(Some(exit_status)) = child.try_wait() {
            return Err(CliError::new(
                "emulator_start_failed",
                format!("Emulator process for '{avd_name}' exited early ({exit_status})"),
            )
            .with_help(format!(
                "Run '{} -avd {avd_name}' directly to inspect emulator diagnostics.",
                emu_bin.display()
            )));
        }
        if let Ok(devices) = device::list_devices(project_dir, crow_home) {
            if let Some(dev) = devices
                .iter()
                .find(|d| d.state == DeviceState::Online && !before_online.contains(&d.serial))
                .or_else(|| {
                    devices.iter().find(|d| {
                        d.state == DeviceState::Online && d.serial.starts_with("emulator-")
                    })
                })
            {
                let booted = Command::new(&adb)
                    .args(["-s", &dev.serial, "shell", "getprop", "sys.boot_completed"])
                    .stdin(Stdio::null())
                    .stderr(Stdio::null())
                    .output()
                    .ok()
                    .map(|o| String::from_utf8_lossy(&o.stdout).trim() == "1")
                    .unwrap_or(false);
                if booted {
                    let _ = writeln!(
                        err,
                        "  {} Emulator ready ({})",
                        st.ok_glyph(),
                        dev.format_summary()
                    );
                    return Ok(dev.serial.clone());
                }
            }
        }
        thread::sleep(Duration::from_secs(1));
    }

    Err(CliError::new(
        "emulator_boot_timeout",
        format!("Timed out waiting for emulator '{avd_name}' to finish booting"),
    )
    .with_help("Check the emulator window and re-run once it finishes booting."))
}

/// Executes `crow setup` (or `crow doctor --fix`) end-to-end.
pub fn run_setup<Out: Write, Err: Write>(
    opts: &SetupOptions,
    caps: &TermCaps,
    out: &mut Out,
    err: &mut Err,
) -> i32 {
    if let Err(arch_err) = check_host_architecture(env::consts::OS, env::consts::ARCH) {
        return emit_setup_error(&arch_err, opts.json, caps.stderr_profile(), out, err);
    }
    let mut env = DoctorEnv::from_system(opts.project_dir.clone(), opts.crow_home.clone());
    env.sdk_dir_override = opts.sdk_dir.clone();
    env.compile_sdk_override = opts
        .api
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned);
    let mut plan = plan_setup(opts, &env, cfg!(target_os = "macos"));
    let st_out = Style::new(caps.stdout_profile());
    let st_err = Style::new(caps.stderr_profile());

    // `--json` without `--yes`: emit the dry-run plan without mutating disk.
    if opts.json && !opts.yes {
        let report = doctor::diagnose(&env);
        let payload = plan.to_json(true, &[], Some(&report));
        let _ = writeln!(out, "{}", payload.to_json_string());
        return if report.all_ok() && !plan.has_actions() { 0 } else { 1 };
    }

    let interactive = caps.is_interactive() && !opts.yes && !opts.json;
    let should_suggest_emulator = !opts.headless
        && opts.emulator.is_none()
        && plan.existing_avds.is_empty()
        && plan.connected_devices == 0;

    if !plan.has_actions() && !opts.headless && !(interactive && should_suggest_emulator) {
        let report = doctor::diagnose(&env);
        if opts.json {
            let payload = plan.to_json(false, &[], Some(&report));
            let _ = writeln!(out, "{}", payload.to_json_string());
        } else if report.all_ok() {
            let _ = writeln!(
                out,
                "  {} Environment is already set up (Android SDK at {}).",
                st_out.ok_glyph(),
                plan.sdk_dir.display()
            );
        } else {
            let _ = writeln!(out, "{}", report.format_table_styled(caps.stdout_profile()));
        }
        return if report.all_ok() { 0 } else { 1 };
    }

    if !opts.yes && !interactive {
        let err_obj = CliError::new(
            "setup_requires_confirmation",
            "Environment setup needs confirmation in non-interactive mode",
        )
        .with_help("Re-run with 'crow setup --yes' (or 'crow doctor --fix --yes'), or run interactively in a terminal.");
        let _ = writeln!(err, "{}", st_err.render_error(&err_obj));
        return err_obj.exit_code;
    }

    if !opts.json {
        let _ = writeln!(err, "{}", st_err.heading("Crow Setup"));
    }

    let mut do_jdk = plan.needs_jdk_install;
    let mut do_path = !plan.profile_additions.is_empty();
    let mut do_sdk = !plan.missing_sdk_packages.is_empty();
    let mut do_emulator = plan.install_emulator;

    if interactive {
        if do_jdk {
            let q = format!(
                "Install Eclipse Temurin JDK 21 into {} (~200 MB)?",
                plan.jdk_install_dir.display()
            );
            match prompt::prompt_confirm(&q, true, caps, err) {
                Ok(ans) => do_jdk = ans,
                Err(PromptError::Cancelled) => return 130,
                Err(e) => {
                    let _ = writeln!(err, "Prompt failed: {e}");
                    return 1;
                }
            }
        }

        if do_sdk {
            let pkgs: Vec<String> = plan
                .missing_sdk_packages
                .iter()
                .map(SdkPackage::android_cli_id)
                .collect();
            let cli_note = if plan.android_cli_path.is_none() && plan.sdkmanager_path.is_none() {
                " (installs Google's 'android' CLI first)"
            } else {
                ""
            };
            let q = format!(
                "Install missing Android SDK packages ({}) into {}{cli_note}?",
                pkgs.join(", "),
                plan.sdk_dir.display()
            );
            match prompt::prompt_confirm(&q, true, caps, err) {
                Ok(ans) => do_sdk = ans,
                Err(PromptError::Cancelled) => return 130,
                Err(e) => {
                    let _ = writeln!(err, "Prompt failed: {e}");
                    return 1;
                }
            }
        }

        if !do_emulator && should_suggest_emulator {
            match prompt::prompt_confirm(
                "No Android device or emulator found. Install and create a Pixel emulator now?",
                false,
                caps,
                err,
            ) {
                Ok(ans) => {
                    do_emulator = ans;
                    plan.install_emulator = ans;
                }
                Err(PromptError::Cancelled) => return 130,
                Err(e) => {
                    let _ = writeln!(err, "Prompt failed: {e}");
                    return 1;
                }
            }
        }

        // Recompute PATH eligibility after interactive SDK/emulator answers (e.g. opting into
        // the emulator may install `~/.local/bin/android` for the first time).
        if opts.modify_path && !do_path && (do_sdk || do_emulator) {
            if let Some(ref prof) = plan.profile_path {
                let existing = fs::read_to_string(prof).unwrap_or_default();
                let will_install_cli =
                    plan.android_cli_path.is_none() && (do_emulator || plan.sdkmanager_path.is_none());
                let mut extra_dirs = Vec::new();
                if will_install_cli
                    && !dir_is_in_path(
                        env.env_vars.get("PATH").map(String::as_str),
                        &plan.android_cli_install_dir,
                    )
                {
                    extra_dirs.push(plan.android_cli_install_dir.clone());
                }
                if !plan_profile_lines(plan.shell, &existing, &extra_dirs, None).is_empty() {
                    do_path = true;
                }
            }
        }

        if do_path {
            if let Some(ref prof) = plan.profile_path {
                let q = format!("Add Crow / Android paths to {}?", prof.display());
                match prompt::prompt_confirm(&q, true, caps, err) {
                    Ok(ans) => do_path = ans,
                    Err(PromptError::Cancelled) => return 130,
                    Err(e) => {
                        let _ = writeln!(err, "Prompt failed: {e}");
                        return 1;
                    }
                }
            }
        }
    }

    let mut actions = Vec::new();
    let mut android_cli = plan.android_cli_path.clone();
    let mut resolved_java_home: Option<PathBuf> = None;

    if do_jdk {
        let url_override = env.env_vars.get("CROW_JDK_URL").map(String::as_str);
        match install_jdk_21(
            &opts.crow_home,
            url_override,
            opts.json,
            err,
            caps.stderr_profile(),
        ) {
            Ok(jdk_home) => {
                actions.push(format!("Installed JDK 21 at {}", jdk_home.display()));
                resolved_java_home = Some(jdk_home);
            }
            Err(cli_err) => {
                return emit_setup_error(&cli_err, opts.json, caps.stderr_profile(), out, err);
            }
        }
    } else if let Some(java_bin) = doctor::find_java_binary_ge_17(&env) {
        resolved_java_home = java_bin
            .parent()
            .and_then(Path::parent)
            .map(PathBuf::from);
    }

    if do_sdk || do_emulator {
        let need_android_cli = android_cli.is_none() && (do_emulator || plan.sdkmanager_path.is_none());
        if need_android_cli {
            let url_override = env.env_vars.get("CROW_ANDROID_CLI_URL").map(String::as_str);
            match install_android_cli(
                &plan.android_cli_install_dir,
                url_override,
                opts.json,
                err,
                caps.stderr_profile(),
            ) {
                Ok(path) => {
                    actions.push(format!("Installed Android CLI at {}", path.display()));
                    android_cli = Some(path);
                }
                Err(cli_err) => {
                    return emit_setup_error(&cli_err, opts.json, caps.stderr_profile(), out, err);
                }
            }
        }
    }

    if do_sdk {
        if let Err(cli_err) = install_sdk_packages(
            &plan.sdk_dir,
            &plan.missing_sdk_packages,
            android_cli.as_deref(),
            plan.sdkmanager_path.as_deref(),
            resolved_java_home.as_deref(),
            &env,
            opts.json,
            err,
            caps.stderr_profile(),
        ) {
            return emit_setup_error(&cli_err, opts.json, caps.stderr_profile(), out, err);
        }
        let ids: Vec<String> = plan
            .missing_sdk_packages
            .iter()
            .map(SdkPackage::android_cli_id)
            .collect();
        actions.push(format!("Installed Android SDK packages: {}", ids.join(", ")));
    }

    if do_emulator {
        let Some(ref cli_path) = android_cli else {
            let cli_err = CliError::new(
                "missing_android_cli",
                "Google's Android CLI is required to create an emulator automatically",
            );
            return emit_setup_error(&cli_err, opts.json, caps.stderr_profile(), out, err);
        };
        match create_emulator(
            cli_path,
            &plan.sdk_dir,
            DEFAULT_EMULATOR_PROFILE,
            &env,
            opts.json,
            err,
            caps.stderr_profile(),
        ) {
            Ok(created) => {
                let label = created.unwrap_or_else(|| DEFAULT_EMULATOR_PROFILE.into());
                actions.push(format!("Created Android emulator '{label}'"));
            }
            Err(cli_err) => {
                return emit_setup_error(&cli_err, opts.json, caps.stderr_profile(), out, err);
            }
        }
    }

    if opts.headless {
        if !opts.json {
            let _ = writeln!(
                err,
                "  {} Pre-fetching headless runtimes (Robolectric SDK 35, R8, bundletool) and warming scaffold caches...",
                st_err.dim("›")
            );
        }
        match warm_headless_then_stop_daemon(&opts.crow_home, caps, err) {
            Ok((warmed, warnings)) => {
                actions.push(format!("Warmed headless runtimes: {}", warmed.join(", ")));
                // A template that couldn't be resolved or pre-built leaves the first `crow build`
                // of a new app cold; say so instead of reporting success alone.
                for w in &warnings {
                    actions.push(format!("Warning: {w}"));
                }
                if !opts.json {
                    write_warm_summary(err, &st_err, &warmed, &warnings);
                }
            }
            Err(cli_err) => {
                return emit_setup_error(&cli_err, opts.json, caps.stderr_profile(), out, err);
            }
        }
    }

    if do_path {
        if let Some(ref prof) = plan.profile_path {
            // Recompute profile lines in case `android` CLI was installed during this run.
            let existing = fs::read_to_string(prof).unwrap_or_default();
            let mut desired_dirs = Vec::new();
            if !plan.crow_in_path {
                desired_dirs.push(plan.crow_bin_dir.clone());
            }
            if android_cli.is_some()
                && !dir_is_in_path(
                    env.env_vars.get("PATH").map(String::as_str),
                    &plan.android_cli_install_dir,
                )
                && plan.android_cli_install_dir.is_dir()
            {
                desired_dirs.push(plan.android_cli_install_dir.clone());
            }
            let pt = plan.sdk_dir.join("platform-tools");
            if pt.is_dir() && !dir_is_in_path(env.env_vars.get("PATH").map(String::as_str), &pt) {
                desired_dirs.push(pt);
            }
            let need_ah = env
                .env_vars
                .get("ANDROID_HOME")
                .map(|s| s.trim().is_empty())
                .unwrap_or(true)
                && plan.sdk_dir.is_dir();
            let final_lines = plan_profile_lines(
                plan.shell,
                &existing,
                &desired_dirs,
                if need_ah {
                    Some(plan.sdk_dir.as_path())
                } else {
                    None
                },
            );
            if !final_lines.is_empty() {
                match append_profile_lines(prof, &final_lines) {
                    Ok(()) => {
                        actions.push(format!("Updated {}", prof.display()));
                        if !opts.json {
                            let _ = writeln!(
                                err,
                                "  {} Updated {} (run '{}' or open a new terminal)",
                                st_err.ok_glyph(),
                                prof.display(),
                                plan.shell.reload_command(prof)
                            );
                        }
                    }
                    Err(msg) => {
                        if !opts.json {
                            let _ = writeln!(
                                err,
                                "  {} Could not update {}: {msg}",
                                st_err.err_glyph(),
                                prof.display()
                            );
                        }
                    }
                }
            }
        }
    }

    // Re-diagnose with the target SDK root and requested API level visible.
    if env.sdk_dir_override.is_none() && plan.sdk_dir.is_dir() {
        env.sdk_dir_override = Some(plan.sdk_dir.clone());
    }
    if env.compile_sdk_override.is_none() {
        env.compile_sdk_override = Some(plan.compile_sdk.clone());
    }
    let final_report = doctor::diagnose(&env);
    if opts.json {
        let mut final_plan = plan_setup(opts, &env, cfg!(target_os = "macos"));
        final_plan.install_emulator = false;
        let payload = final_plan.to_json(false, &actions, Some(&final_report));
        let _ = writeln!(out, "{}", payload.to_json_string());
    } else {
        let _ = writeln!(out);
        let _ = writeln!(
            out,
            "{}",
            final_report.format_table_styled(caps.stdout_profile())
        );
    }
    if final_report.all_ok() { 0 } else { 1 }
}

/// Returns `true` when `report` has at least one missing tool (`java`, Android SDK, build tools,
/// platform jar, `adb`) that `crow setup` / `crow doctor --fix` can install automatically.
pub fn has_fixable_issues(report: &DoctorReport) -> bool {
    report.checks.iter().any(|c| {
        !c.ok
            && matches!(
                c.name.as_str(),
                "java" | "Android SDK" | "aapt2" | "d8.jar" | "apksigner" | "android.jar" | "adb"
            )
    })
}

/// The human lines for `setup/warmHeadless`'s result: what was warmed, then one line per warning.
fn write_warm_summary<Err: Write>(err: &mut Err, st: &Style, warmed: &[String], warnings: &[String]) {
    let _ = writeln!(err, "  {} Warmed headless runtimes ({})", st.ok_glyph(), warmed.join(", "));
    for w in warnings {
        let _ = writeln!(err, "  {} {}", st.warn_glyph(), w);
    }
}

/// [warm_headless_runtimes], then stops the daemon. Pre-building the templates leaves the
/// long-lived daemon holding their compiler and build state, which crowds a small machine's 512 MiB
/// heap (a release build's in-process R8 ran 49% slower afterwards on Fly performance-1x). What
/// setup warms is on disk, so the next command starts a fresh daemon instead.
fn warm_headless_then_stop_daemon<Err: Write>(
    crow_home: &Path,
    caps: &TermCaps,
    err: &mut Err,
) -> Result<(Vec<String>, Vec<String>), CliError> {
    let warmed = warm_headless_runtimes(crow_home, caps, err)?;
    let _ = crate::daemon::stop_daemon(crow_home);
    Ok(warmed)
}

/// Runs the daemon's `setup/warmHeadless`: what it warmed, and a warning for each part it couldn't.
fn warm_headless_runtimes<Err: Write>(
    crow_home: &Path,
    caps: &TermCaps,
    err: &mut Err,
) -> Result<(Vec<String>, Vec<String>), CliError> {
    let (_info, mut stream) = crate::daemon::ensure_daemon_running_with_caps(crow_home, caps, err)
        .map_err(|e| e.to_cli_error())?;
    let params = JsonObjectBuilder::new()
        .bool_field("warmScaffolds", true)
        .build();
    let outcome = crate::protocol::call_rpc(
        &mut stream,
        1,
        1,
        "setup/warmHeadless",
        params,
        |_, _| {},
    )
    .map_err(|e| CliError::new("setup_warm_failed", format!("Failed warming headless runtimes: {e}")))?;
    match outcome {
        crate::protocol::RpcOutcome::Success { result, .. } => {
            let strings = |key: &str| -> Vec<String> {
                result
                    .get(key)
                    .and_then(JsonValue::as_array)
                    .map(|arr| {
                        arr.iter()
                            .filter_map(JsonValue::as_str)
                            .map(ToOwned::to_owned)
                            .collect()
                    })
                    .unwrap_or_default()
            };
            Ok((strings("warmed"), strings("warnings")))
        }
        crate::protocol::RpcOutcome::RpcError { message, .. } => Err(CliError::new(
            "setup_warm_failed",
            format!("setup/warmHeadless failed: {message}"),
        )),
    }
}

fn emit_setup_error<Out: Write, Err: Write>(
    cli_err: &CliError,
    json: bool,
    profile: TermProfile,
    out: &mut Out,
    err: &mut Err,
) -> i32 {
    if json {
        let _ = writeln!(out, "{}", cli_err.to_json_envelope().to_json_string());
    } else {
        let _ = writeln!(err, "{}", Style::new(profile).render_error(cli_err));
    }
    cli_err.exit_code
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;


    /// After warming, setup stops the daemon so the next command doesn't inherit the template
    /// builds' heap: a fake daemon must see `setup/warmHeadless`, then `daemon/shutdown`.
    #[test]
    fn headless_warm_stops_the_daemon_afterwards() {
        use crate::json::JsonObjectBuilder;
        use crate::protocol::{self, Frame, CHANNEL_HELLO, CHANNEL_RPC, PROTOCOL_VERSION};
        use std::net::TcpListener;

        let home = env::temp_dir().join(format!("crow-warm-stop-{}", std::process::id()));
        let _ = fs::remove_dir_all(&home);
        fs::create_dir_all(&home).unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let doc = JsonObjectBuilder::new()
            .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
            .str_field("transport", "tcp")
            .str_field("endpoint", listener.local_addr().unwrap().to_string())
            .str_field("token", "7".repeat(64))
            .int_field("pid", i64::from(std::process::id()))
            .build();
        fs::write(home.join("daemon.json"), doc.to_json_string()).unwrap();
        let server = std::thread::spawn(move || {
            let mut methods = Vec::new();
            // A missing request fails the assertion below instead of hanging the test.
            listener.set_nonblocking(true).unwrap();
            let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
            for _ in 0..2 {
                let accepted = loop {
                    match listener.accept() {
                        Ok((conn, _)) => break Some(conn),
                        Err(_) if std::time::Instant::now() < deadline => {
                            std::thread::sleep(std::time::Duration::from_millis(10))
                        }
                        Err(_) => break None,
                    }
                };
                let Some(mut conn) = accepted else { break };
                conn.set_nonblocking(false).unwrap();
                let _ = protocol::read_frame(&mut conn).unwrap();
                protocol::write_frame(
                    &mut conn,
                    &Frame {
                        channel_kind: CHANNEL_HELLO,
                        stream_id: 0,
                        payload: PROTOCOL_VERSION.to_be_bytes().to_vec(),
                    },
                )
                .unwrap();
                let req = protocol::read_frame(&mut conn).unwrap();
                let parsed = crate::json::parse(std::str::from_utf8(&req.payload).unwrap()).unwrap();
                let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
                methods.push(parsed.get("method").and_then(JsonValue::as_str).unwrap().to_string());
                let result = JsonObjectBuilder::new()
                    .bool_field("ok", true)
                    .field("warmed", JsonValue::Array(vec![JsonValue::String("build-lens".into())]))
                    .field("warnings", JsonValue::Array(vec![]))
                    .build();
                let resp = JsonObjectBuilder::new()
                    .str_field("jsonrpc", "2.0")
                    .int_field("id", id)
                    .field("result", result)
                    .build();
                protocol::write_frame(
                    &mut conn,
                    &Frame {
                        channel_kind: CHANNEL_RPC,
                        stream_id: 1,
                        payload: resp.to_json_string().into_bytes(),
                    },
                )
                .unwrap();
            }
            methods
        });

        let caps = TermCaps::non_interactive_plain(false);
        let mut err = Vec::new();
        let (warmed, warnings) = warm_headless_then_stop_daemon(&home, &caps, &mut err).unwrap();
        assert_eq!(warmed, vec!["build-lens".to_string()]);
        assert!(warnings.is_empty());
        assert_eq!(server.join().unwrap(), vec!["setup/warmHeadless", "daemon/shutdown"]);
        let _ = fs::remove_dir_all(&home);
    }

    #[test]
    fn warm_summary_prints_each_warning_after_what_was_warmed() {
        let st = Style::new(TermProfile::plain(80));
        let mut err = Vec::new();
        write_warm_summary(
            &mut err,
            &st,
            &["r8-9.5.29".to_string(), "build-lens".to_string()],
            &["Could not pre-build 'none' template: offline".to_string()],
        );
        let text = String::from_utf8(err).unwrap();
        let lines: Vec<&str> = text.lines().collect();
        assert_eq!(lines.len(), 2, "{text}");
        assert!(lines[0].contains("Warmed headless runtimes (r8-9.5.29, build-lens)"), "{text}");
        assert!(lines[1].contains("Could not pre-build 'none' template: offline"), "{text}");
    }

    #[test]
    fn detects_shells_and_profile_paths() {
        let home = PathBuf::from("/tmp/fakehome");
        assert_eq!(ShellKind::detect(Some("/bin/zsh")), ShellKind::Zsh);
        assert_eq!(ShellKind::detect(Some("/usr/local/bin/fish")), ShellKind::Fish);
        assert_eq!(ShellKind::detect(Some("/bin/bash")), ShellKind::Bash);
        assert_eq!(ShellKind::detect(None), ShellKind::Sh);

        assert_eq!(
            ShellKind::Zsh.profile_path(&home, None, None, true),
            home.join(".zshrc")
        );
        assert_eq!(
            ShellKind::Zsh.profile_path(&home, Some(Path::new("/tmp/zdot")), None, true),
            PathBuf::from("/tmp/zdot/.zshrc")
        );
        assert_eq!(
            ShellKind::Fish.profile_path(&home, None, Some(Path::new("/tmp/xdg")), false),
            PathBuf::from("/tmp/xdg/fish/config.fish")
        );
        assert_eq!(
            ShellKind::Bash.profile_path(&home, None, None, false),
            home.join(".bashrc")
        );
    }

    #[test]
    fn host_architecture_fails_fast_on_linux_arm64_and_allows_linux_x86_64() {
        assert!(check_host_architecture("linux", "x86_64").is_ok());
        assert!(check_host_architecture("macos", "aarch64").is_ok());
        let err = check_host_architecture("linux", "aarch64").unwrap_err();
        assert_eq!(err.kind, "unsupported_arch");
        assert!(err.message.contains("aapt2"));
        assert!(err.message.contains("adb"));
    }

    #[test]
    fn headless_setup_never_suggests_emulator() {
        let base = env::temp_dir().join(format!("crow-headless-plan-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        fs::create_dir_all(&base).unwrap();
        let env = DoctorEnv {
            project_dir: base.clone(),
            crow_home: base.join(".crow"),
            env_vars: BTreeMap::new(),
            allow_java_exec_fallback: false,
            scan_macos_jvm_dir: false,
            probe_devices: false,
            sdk_dir_override: Some(base.join("sdk")),
            compile_sdk_override: Some("35".into()),
        };
        let opts = SetupOptions {
            project_dir: base.clone(),
            crow_home: base.join(".crow"),
            sdk_dir: Some(base.join("sdk")),
            api: Some("35".into()),
            emulator: Some(false),
            headless: true,
            modify_path: false,
            yes: true,
            json: false,
        };
        let plan = plan_setup(&opts, &env, false);
        assert!(!plan.install_emulator);
        assert!(plan.missing_sdk_packages.contains(&SdkPackage::PlatformTools));
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn plans_idempotent_profile_lines_for_posix_and_fish() {
        let crow_bin = PathBuf::from("/home/u/.crow/bin");
        let sdk = PathBuf::from("/home/u/Android/Sdk");
        let pt = sdk.join("platform-tools");

        let zsh_lines =
            plan_profile_lines(ShellKind::Zsh, "", &[crow_bin.clone(), pt.clone()], Some(&sdk));
        assert_eq!(
            zsh_lines,
            vec![
                "export ANDROID_HOME=\"/home/u/Android/Sdk\"",
                "export PATH=\"/home/u/.crow/bin:$PATH\"",
                "export PATH=\"/home/u/Android/Sdk/platform-tools:$PATH\"",
            ]
        );

        // Re-planning against the already-updated profile produces zero lines.
        let existing = zsh_lines.join("\n");
        assert!(
            plan_profile_lines(ShellKind::Zsh, &existing, &[crow_bin.clone(), pt.clone()], Some(&sdk))
                .is_empty()
        );

        let fish_lines =
            plan_profile_lines(ShellKind::Fish, "", &[crow_bin, pt], Some(&sdk));
        assert_eq!(
            fish_lines,
            vec![
                "set -gx ANDROID_HOME \"/home/u/Android/Sdk\"",
                "fish_add_path \"/home/u/.crow/bin\"",
                "fish_add_path \"/home/u/Android/Sdk/platform-tools\"",
            ]
        );
    }

    #[test]
    fn parses_avd_list_and_ignores_log_lines() {
        let sample = "\
INFO    | Storing crashdata in: /tmp/android
WARNING | Running on a system with less than 6 logical cores
Pixel_10_Pro
Medium_Phone_API_36
Pixel_10_Pro
";
        assert_eq!(
            parse_avd_list(sample),
            vec!["Pixel_10_Pro", "Medium_Phone_API_36"]
        );
        assert!(parse_avd_list("No virtual devices found.\n").is_empty());
    }

    #[test]
    fn maps_android_cli_urls_and_package_ids() {
        assert_eq!(
            android_cli_download_url("macos", "aarch64").unwrap(),
            "https://dl.google.com/android/cli/latest/darwin_arm64/android"
        );
        assert_eq!(
            android_cli_download_url("linux", "x86_64").unwrap(),
            "https://dl.google.com/android/cli/latest/linux_x86_64/android"
        );
        assert!(android_cli_download_url("freebsd", "x86_64").is_err());

        assert_eq!(
            temurin_jdk21_download_url("macos", "aarch64").unwrap(),
            "https://api.adoptium.net/v3/binary/latest/21/ga/mac/aarch64/jdk/hotspot/normal/eclipse?project=jdk"
        );
        assert_eq!(
            temurin_jdk21_download_url("linux", "x86_64").unwrap(),
            "https://api.adoptium.net/v3/binary/latest/21/ga/linux/x64/jdk/hotspot/normal/eclipse?project=jdk"
        );
        assert!(temurin_jdk21_download_url("freebsd", "x86_64").is_err());

        assert_eq!(SdkPackage::PlatformTools.android_cli_id(), "platform-tools");
        assert_eq!(
            SdkPackage::BuildTools("36.0.0".into()).android_cli_id(),
            "build-tools/36.0.0"
        );
        assert_eq!(
            SdkPackage::BuildTools("36.0.0".into()).sdkmanager_id(),
            "build-tools;36.0.0"
        );
        assert_eq!(
            SdkPackage::Platform("36".into()).android_cli_id(),
            "platforms/android-36"
        );
        assert_eq!(
            SdkPackage::Platform("36".into()).sdkmanager_id(),
            "platforms;android-36"
        );
    }

    #[test]
    fn plan_setup_detects_missing_sdk_and_avoids_reinstall_when_present() {
        let base = env::temp_dir().join(format!("crow-setup-plan-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let home = base.join("home");
        let proj = base.join("proj");
        let crow_home = home.join(".crow");
        fs::create_dir_all(&home).unwrap();
        fs::create_dir_all(&proj).unwrap();

        let mut vars = BTreeMap::new();
        vars.insert("HOME".into(), home.display().to_string());
        vars.insert("SHELL".into(), "/bin/zsh".into());
        vars.insert("PATH".into(), "/usr/bin:/bin".into());

        let env = DoctorEnv {
            project_dir: proj.clone(),
            crow_home: crow_home.clone(),
            env_vars: vars.clone(),
            allow_java_exec_fallback: false,
            scan_macos_jvm_dir: false,
            probe_devices: false,
            sdk_dir_override: None,
            compile_sdk_override: None,
        };
        let opts = SetupOptions {
            project_dir: proj.clone(),
            crow_home: crow_home.clone(),
            sdk_dir: None,
            api: None,
            emulator: None,
            headless: false,
            modify_path: true,
            yes: false,
            json: false,
        };

        let plan = plan_setup(&opts, &env, true);
        assert_eq!(plan.sdk_dir, home.join("Library/Android/sdk"));
        assert_eq!(
            plan.missing_sdk_packages,
            vec![
                SdkPackage::PlatformTools,
                SdkPackage::BuildTools("36.0.0".into()),
                SdkPackage::Platform("36".into()),
            ]
        );
        assert!(plan.needs_android_cli_download());
        assert!(!plan.crow_in_path);
        assert!(
            plan.profile_additions
                .iter()
                .any(|l| l.contains(&crow_home.join("bin").display().to_string()))
        );

        // Populate a complete SDK + add crow bin and platform-tools to PATH -> zero actions.
        let sdk = home.join("Library/Android/sdk");
        fs::create_dir_all(sdk.join("build-tools/36.0.0/lib")).unwrap();
        fs::create_dir_all(sdk.join("platforms/android-36")).unwrap();
        fs::create_dir_all(sdk.join("platform-tools")).unwrap();
        fs::write(sdk.join("build-tools/36.0.0/aapt2"), b"").unwrap();
        fs::write(sdk.join("build-tools/36.0.0/lib/d8.jar"), b"").unwrap();
        fs::write(sdk.join("build-tools/36.0.0/apksigner"), b"").unwrap();
        fs::write(sdk.join("platforms/android-36/android.jar"), b"").unwrap();
        fs::write(sdk.join("platform-tools/adb"), b"").unwrap();
        fs::create_dir_all(crow_home.join("bin")).unwrap();
        fs::create_dir_all(crow_home.join("jdk/bin")).unwrap();
        fs::write(crow_home.join("jdk/release"), "JAVA_VERSION=\"21.0.13\"\n").unwrap();
        fs::write(crow_home.join("jdk/bin/java"), b"").unwrap();

        let mut complete_vars = vars;
        complete_vars.insert("ANDROID_HOME".into(), sdk.display().to_string());
        complete_vars.insert(
            "PATH".into(),
            format!(
                "{}:{}",
                crow_home.join("bin").display(),
                sdk.join("platform-tools").display()
            ),
        );
        let env2 = DoctorEnv {
            env_vars: complete_vars,
            ..env
        };
        let plan2 = plan_setup(&opts, &env2, true);
        assert!(plan2.missing_sdk_packages.is_empty(), "{:?}", plan2.missing_sdk_packages);
        assert!(plan2.profile_additions.is_empty(), "{:?}", plan2.profile_additions);
        assert!(!plan2.has_actions());

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn install_jdk_21_unpacks_macos_and_linux_tarball_layouts_and_doctor_finds_it() {
        let base = env::temp_dir().join(format!("crow-jdk-inst-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let stage = base.join("src");
        let jdk_root = stage.join("jdk-21.0.13+2/Contents/Home");
        fs::create_dir_all(jdk_root.join("bin")).unwrap();
        fs::write(jdk_root.join("release"), "JAVA_VERSION=\"21.0.13\"\n").unwrap();
        fs::write(jdk_root.join("bin/java"), "#!/bin/sh\necho ok\n").unwrap();

        let archive = base.join("temurin21.tar.gz");
        let status = Command::new("tar")
            .args(["-czf"])
            .arg(&archive)
            .arg("-C")
            .arg(&stage)
            .arg("jdk-21.0.13+2")
            .status()
            .unwrap();
        assert!(status.success());

        let crow_home = base.join("crow-home");
        let url = format!("file://{}", archive.display());
        let mut err = Vec::new();
        let installed = install_jdk_21(
            &crow_home,
            Some(&url),
            false,
            &mut err,
            TermProfile::plain(80),
        )
        .unwrap();
        assert_eq!(installed, crow_home.join("jdk"));
        assert!(installed.join("bin/java").is_file());
        assert!(installed.join("release").is_file());

        // `crow doctor` must automatically discover `$CROW_HOME/jdk` with zero env vars.
        let env = DoctorEnv {
            project_dir: base.clone(),
            crow_home: crow_home.clone(),
            env_vars: BTreeMap::new(),
            allow_java_exec_fallback: false,
            scan_macos_jvm_dir: false,
            probe_devices: false,
            sdk_dir_override: None,
            compile_sdk_override: None,
        };
        let java_bin = doctor::find_java_binary_ge_17_in(&env, &base.join("no-jvms")).unwrap();
        assert_eq!(java_bin, crow_home.join("jdk/bin/java"));
        let check = doctor::check_java(&env);
        assert!(check.ok, "{}", check.detail);
        assert!(check.detail.contains("21.0.13"), "{}", check.detail);

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn plan_setup_respects_explicit_sdk_dir_over_existing_host_sdk() {
        let base = env::temp_dir().join(format!("crow-setup-sdk-override-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let home = base.join("home");
        let sdk_a = base.join("sdk-a");
        let sdk_b = base.join("sdk-b");
        fs::create_dir_all(&home).unwrap();
        fs::create_dir_all(sdk_a.join("build-tools/36.0.0/lib")).unwrap();
        fs::create_dir_all(sdk_a.join("platforms/android-36")).unwrap();
        fs::create_dir_all(sdk_a.join("platform-tools")).unwrap();
        fs::write(sdk_a.join("build-tools/36.0.0/aapt2"), b"").unwrap();
        fs::write(sdk_a.join("build-tools/36.0.0/lib/d8.jar"), b"").unwrap();
        fs::write(sdk_a.join("build-tools/36.0.0/apksigner"), b"").unwrap();
        fs::write(sdk_a.join("platforms/android-36/android.jar"), b"").unwrap();
        fs::write(sdk_a.join("platform-tools/adb"), b"").unwrap();

        let mut vars = BTreeMap::new();
        vars.insert("HOME".into(), home.display().to_string());
        vars.insert("ANDROID_HOME".into(), sdk_a.display().to_string());
        vars.insert("PATH".into(), "/usr/bin:/bin".into());

        let env = DoctorEnv {
            project_dir: base.clone(),
            crow_home: home.join(".crow"),
            env_vars: vars,
            allow_java_exec_fallback: false,
            scan_macos_jvm_dir: false,
            probe_devices: false,
            sdk_dir_override: None,
            compile_sdk_override: None,
        };
        let opts = SetupOptions {
            project_dir: base.clone(),
            crow_home: home.join(".crow"),
            sdk_dir: Some(sdk_b.clone()),
            api: None,
            emulator: None,
            headless: false,
            modify_path: false,
            yes: false,
            json: false,
        };

        let plan = plan_setup(&opts, &env, true);
        assert_eq!(plan.sdk_dir, sdk_b);
        assert_eq!(
            plan.missing_sdk_packages,
            vec![
                SdkPackage::PlatformTools,
                SdkPackage::BuildTools("36.0.0".into()),
                SdkPackage::Platform("36".into()),
            ],
            "explicit --sdk-dir must not inherit build-tools/adb from ANDROID_HOME"
        );

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn profile_planning_ignores_commented_lines_and_escapes_special_chars() {
        let crow_bin = PathBuf::from("/home/u/.crow/bin");
        let sdk = PathBuf::from("/home/u/My $SDK");
        let commented = "# export ANDROID_HOME=\"/old\"\n# export PATH=\"/home/u/.crow/bin:$PATH\"\n";
        let lines = plan_profile_lines(ShellKind::Zsh, commented, &[crow_bin.clone()], Some(&sdk));
        assert_eq!(
            lines,
            vec![
                "export ANDROID_HOME=\"/home/u/My \\$SDK\"",
                "export PATH=\"/home/u/.crow/bin:$PATH\"",
            ]
        );

        // Idempotency with special chars: re-running against the already-escaped line emits nothing.
        let special_bin = PathBuf::from("/home/u/My $Crow/bin");
        let first = plan_profile_lines(ShellKind::Zsh, "", &[special_bin.clone()], None);
        assert_eq!(first, vec!["export PATH=\"/home/u/My \\$Crow/bin:$PATH\""]);
        let second = plan_profile_lines(ShellKind::Zsh, &first.join("\n"), &[special_bin], None);
        assert!(second.is_empty(), "special-char PATH must be idempotent: {second:?}");

        // Fish double quotes must NOT backslash-escape backticks.
        let fish_bin = PathBuf::from("/home/u/a`b$c/bin");
        let fish_lines = plan_profile_lines(ShellKind::Fish, "", &[fish_bin], None);
        assert_eq!(fish_lines, vec!["fish_add_path \"/home/u/a`b\\$c/bin\""]);
    }

    #[test]
    fn empty_zdotdir_and_xdg_config_home_fall_back_to_home() {
        let base = env::temp_dir().join(format!("crow-empty-env-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let home = base.join("home");
        fs::create_dir_all(&home).unwrap();
        let mut vars = BTreeMap::new();
        vars.insert("HOME".into(), home.display().to_string());
        vars.insert("SHELL".into(), "/bin/zsh".into());
        vars.insert("ZDOTDIR".into(), "   ".into());
        vars.insert("XDG_CONFIG_HOME".into(), "".into());
        let env = DoctorEnv {
            project_dir: base.clone(),
            crow_home: home.join(".crow"),
            env_vars: vars,
            allow_java_exec_fallback: false,
            scan_macos_jvm_dir: false,
            probe_devices: false,
            sdk_dir_override: None,
            compile_sdk_override: None,
        };
        let opts = SetupOptions {
            project_dir: base.clone(),
            crow_home: home.join(".crow"),
            sdk_dir: None,
            api: None,
            emulator: None,
            headless: false,
            modify_path: true,
            yes: false,
            json: false,
        };
        let plan = plan_setup(&opts, &env, true);
        assert_eq!(plan.profile_path, Some(home.join(".zshrc")));
        let _ = fs::remove_dir_all(&base);
    }

    #[cfg(unix)]
    #[test]
    fn sdkmanager_fallback_receives_managed_java_home_and_captures_stdout_in_json_mode() {
        use std::os::unix::fs::PermissionsExt;

        let base = env::temp_dir().join(format!("crow-sdkman-java-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let sdk = base.join("sdk");
        let jdk = base.join("crow-home/jdk");
        fs::create_dir_all(&sdk).unwrap();
        fs::create_dir_all(jdk.join("bin")).unwrap();

        let marker = base.join("seen-java-home.txt");
        let fake_sdkman = base.join("sdkmanager");
        fs::write(
            &fake_sdkman,
            format!(
                "#!/bin/sh\necho \"noisy stdout line\"\nprintf '%s' \"${{JAVA_HOME:-}}\" > \"{}\"\n",
                marker.display()
            ),
        )
        .unwrap();
        fs::set_permissions(&fake_sdkman, fs::Permissions::from_mode(0o755)).unwrap();

        let env = DoctorEnv {
            project_dir: base.clone(),
            crow_home: base.join("crow-home"),
            env_vars: BTreeMap::new(),
            allow_java_exec_fallback: false,
            scan_macos_jvm_dir: false,
            probe_devices: false,
            sdk_dir_override: None,
            compile_sdk_override: None,
        };
        let mut err = Vec::new();
        install_sdk_packages(
            &sdk,
            &[SdkPackage::PlatformTools],
            None,
            Some(&fake_sdkman),
            Some(&jdk),
            &env,
            true,
            &mut err,
            TermProfile::plain(80),
        )
        .unwrap();

        assert_eq!(
            fs::read_to_string(&marker).unwrap(),
            jdk.display().to_string()
        );
        assert!(err.is_empty(), "quiet_json mode must not emit progress lines");
        let _ = fs::remove_dir_all(&base);
    }
}
