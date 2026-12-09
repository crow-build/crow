//! Android device preflight and interactive picker for `crow run` and `crow dev`
//! (`docs/proposal/CLI.md` "Interactive moments").
//!
//! Checks manifest presence and connected ADB devices BEFORE spawning or invoking a build:
//! - Missing manifest -> fail fast (`no_manifest`, exit 1).
//! - 0 ready devices -> clear error with how to start an emulator or connect USB (exit 1),
//!   calling out any unauthorized or offline devices explicitly.
//! - 1 ready device -> auto-select it without prompting.
//! - >= 2 ready devices -> interactive `select` picker on stderr when `TermCaps::is_interactive()`
//!   (showing unauthorized/offline devices as disabled entries), otherwise a usage error (exit 2)
//!   naming `--device <serial>`.
//! - Unknown `--device <serial>` -> error listing connected serials (exit 1).

use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::Command;

use crate::doctor::{self, DoctorEnv};
use crate::error::CliError;
use crate::prompt::{self, PromptError, SelectOption};
use crate::setup;
use crate::term::TermCaps;

/// Connection state reported by `adb devices -l`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DeviceState {
    Online,
    Unauthorized,
    Offline,
    Other,
}

/// One entry parsed from `adb devices -l`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AdbDevice {
    pub serial: String,
    pub state: DeviceState,
    pub state_raw: String,
    pub model: Option<String>,
    pub product: Option<String>,
    pub device_name: Option<String>,
}

impl AdbDevice {
    /// Human-readable hardware/emulator descriptor (prefers `model`, then `device`, then `product`).
    pub fn display_detail(&self) -> Option<String> {
        let raw = self
            .model
            .as_deref()
            .or(self.device_name.as_deref())
            .or(self.product.as_deref())?;
        let cleaned = raw.replace('_', " ");
        let trimmed = cleaned.trim();
        if trimmed.is_empty() {
            None
        } else {
            Some(trimmed.to_string())
        }
    }

    /// Formats one device for error messages (e.g. `emulator-5554 (Pixel 8)` or
    /// `R5CT123 (unauthorized)`).
    pub fn format_summary(&self) -> String {
        match self.state {
            DeviceState::Online => match self.display_detail() {
                Some(detail) => format!("{} ({detail})", self.serial),
                None => self.serial.clone(),
            },
            _ => format!("{} ({})", self.serial, self.state_raw),
        }
    }
}

/// Pure outcome of device selection before any interactive prompt is run.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DeviceSelection {
    Chosen(String),
    Prompt(Vec<SelectOption>),
    Error(CliError),
}

/// Parses the output of `adb devices -l` into structured [`AdbDevice`] entries.
pub fn parse_adb_devices_long(output: &str) -> Vec<AdbDevice> {
    let mut devices = Vec::new();
    for raw_line in output.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with("List of devices") || line.starts_with('*') {
            continue;
        }
        let mut parts = line.split_whitespace();
        let Some(serial) = parts.next() else {
            continue;
        };
        let Some(state_raw) = parts.next() else {
            continue;
        };
        let state = match state_raw {
            "device" => DeviceState::Online,
            "unauthorized" => DeviceState::Unauthorized,
            "offline" => DeviceState::Offline,
            _ => DeviceState::Other,
        };
        let mut model = None;
        let mut product = None;
        let mut device_name = None;
        for token in parts {
            if let Some(v) = token.strip_prefix("model:") {
                if !v.is_empty() {
                    model = Some(v.to_string());
                }
            } else if let Some(v) = token.strip_prefix("product:") {
                if !v.is_empty() {
                    product = Some(v.to_string());
                }
            } else if let Some(v) = token.strip_prefix("device:") {
                if !v.is_empty() {
                    device_name = Some(v.to_string());
                }
            }
        }
        devices.push(AdbDevice {
            serial: serial.to_string(),
            state,
            state_raw: state_raw.to_string(),
            model,
            product,
            device_name,
        });
    }
    devices
}

/// Verifies that `crow.jsonc` or `crow.toml` exists in `project_dir` so `crow run` and `crow dev`
/// fail fast outside a Crow project instead of hanging or building nothing.
pub fn check_manifest_present(project_dir: &Path) -> Result<(), CliError> {
    if project_dir.join("crow.jsonc").is_file() || project_dir.join("crow.toml").is_file() {
        return Ok(());
    }
    Err(CliError::new(
        "no_manifest",
        format!(
            "No crow.jsonc or crow.toml found in {}",
            project_dir.display()
        ),
    )
    .with_help(
        "Run from a Crow project directory, pass -C/--project <dir>, or create one with 'crow new <name>'.",
    ))
}

/// Queries connected Android devices via `adb devices -l`.
pub fn list_devices(project_dir: &Path, crow_home: &Path) -> Result<Vec<AdbDevice>, CliError> {
    let env = DoctorEnv::from_system(project_dir.to_path_buf(), crow_home.to_path_buf());
    let Some(adb) = doctor::find_adb_binary(&env) else {
        return Err(CliError::new(
            "missing_adb",
            "Could not find 'adb' in Android SDK platform-tools or PATH",
        )
        .with_help(
            "Run 'crow setup' (or 'crow doctor --fix') to install Android SDK Platform-Tools automatically.",
        ));
    };
    let out = Command::new(&adb)
        .args(["devices", "-l"])
        .output()
        .map_err(|e| {
            CliError::new(
                "adb_error",
                format!("Failed to run '{} devices -l': {e}", adb.display()),
            )
            .with_help("Run 'crow doctor' to verify your Android SDK Platform-Tools installation.")
        })?;
    if !out.status.success() {
        let stderr = String::from_utf8_lossy(&out.stderr);
        let stdout = String::from_utf8_lossy(&out.stdout);
        let detail = stderr.trim().if_empty_or(stdout.trim());
        return Err(CliError::new(
            "adb_error",
            if detail.is_empty() {
                format!("'adb devices -l' failed with {}", out.status)
            } else {
                format!("'adb devices -l' failed: {detail}")
            },
        )
        .with_help("Try 'adb kill-server && adb start-server' and re-run."));
    }
    let text = String::from_utf8_lossy(&out.stdout);
    Ok(parse_adb_devices_long(&text))
}

trait StrExt {
    fn if_empty_or<'a>(&'a self, fallback: &'a str) -> &'a str;
}

impl StrExt for str {
    fn if_empty_or<'a>(&'a self, fallback: &'a str) -> &'a str {
        if self.is_empty() {
            fallback
        } else {
            self
        }
    }
}

fn format_device_list(devices: &[AdbDevice]) -> String {
    devices
        .iter()
        .map(AdbDevice::format_summary)
        .collect::<Vec<_>>()
        .join(", ")
}

fn multiple_devices_error(devices: &[AdbDevice]) -> CliError {
    let list = format_device_list(devices);
    CliError::usage("Multiple Android devices connected; pass --device <serial> to choose one")
        .with_help(format!(
            "Connected devices: {list}. Re-run with --device <serial> (or -s <serial>)."
        ))
}

/// Pure device selection logic for unit-testing every case without spawning `adb`.
pub fn resolve_device_selection(
    requested: Option<&str>,
    devices: &[AdbDevice],
    interactive: bool,
) -> DeviceSelection {
    if let Some(serial) = requested.map(str::trim).filter(|s| !s.is_empty()) {
        return match devices.iter().find(|d| d.serial == serial) {
            Some(d) if d.state == DeviceState::Online => DeviceSelection::Chosen(d.serial.clone()),
            Some(d) if d.state == DeviceState::Unauthorized => DeviceSelection::Error(
                CliError::new(
                    "device_unauthorized",
                    format!("Device '{serial}' is unauthorized"),
                )
                .with_help(
                    "Unlock the device and accept the 'Allow USB debugging' prompt, then retry.",
                ),
            ),
            Some(d) if d.state == DeviceState::Offline => DeviceSelection::Error(
                CliError::new("device_offline", format!("Device '{serial}' is offline"))
                    .with_help(
                        "Reconnect the device or restart the emulator (or run 'adb kill-server && adb start-server').",
                    ),
            ),
            Some(d) => DeviceSelection::Error(
                CliError::new(
                    "device_unavailable",
                    format!("Device '{serial}' is not ready ({})", d.state_raw),
                )
                .with_help("Wait for the device to finish booting or reconnect it, then retry."),
            ),
            None => {
                if devices.is_empty() {
                    DeviceSelection::Error(
                        CliError::new(
                            "device_not_found",
                            format!("Device '{serial}' not found (no Android devices connected)"),
                        )
                        .with_help(
                            "Start an emulator (emulator -avd <name>) or connect a phone with USB debugging enabled, then run 'adb devices'.",
                        ),
                    )
                } else {
                    let list = format_device_list(devices);
                    DeviceSelection::Error(
                        CliError::new("device_not_found", format!("Device '{serial}' not found"))
                            .with_help(format!(
                                "Connected devices: {list}. Pass one with --device <serial> (or -s <serial>)."
                            )),
                    )
                }
            }
        };
    }

    if devices.is_empty() {
        return DeviceSelection::Error(
            CliError::new("no_device", "No Android devices or emulators connected").with_help(
                "Start an emulator ('android emulator start <name>' or 'emulator -avd <name>'), run 'crow setup --emulator' to create one, or connect a phone via USB with USB debugging enabled.",
            ),
        );
    }

    let online: Vec<&AdbDevice> = devices
        .iter()
        .filter(|d| d.state == DeviceState::Online)
        .collect();
    if online.is_empty() {
        let summary = format_device_list(devices);
        let help = if devices.iter().any(|d| d.state == DeviceState::Unauthorized) {
            "Unlock the device and accept the 'Allow USB debugging' prompt, or restart any offline emulator, then retry."
        } else {
            "Reconnect the offline device or restart the emulator (or run 'adb kill-server && adb start-server')."
        };
        return DeviceSelection::Error(
            CliError::new(
                "no_ready_device",
                format!("No ready Android devices connected ({summary})"),
            )
            .with_help(help),
        );
    }

    if online.len() == 1 {
        return DeviceSelection::Chosen(online[0].serial.clone());
    }

    if !interactive {
        return DeviceSelection::Error(multiple_devices_error(devices));
    }

    // Show online devices first (selectable), followed by unauthorized/offline devices (disabled).
    let mut options = Vec::with_capacity(devices.len());
    for d in &online {
        let mut opt = SelectOption::new(&d.serial, &d.serial);
        if let Some(detail) = d.display_detail() {
            opt = opt.with_hint(detail);
        }
        options.push(opt);
    }
    for d in devices.iter().filter(|d| d.state != DeviceState::Online) {
        options.push(SelectOption::new(&d.serial, &d.serial).with_disabled(&d.state_raw));
    }
    DeviceSelection::Prompt(options)
}

/// Runs full manifest + device preflight for `crow run` / `crow dev`, prompting on stderr when
/// multiple devices are connected in an interactive terminal.
pub fn preflight_device(
    project_dir: &Path,
    requested: Option<&str>,
    crow_home: &Path,
    caps: &TermCaps,
    err: &mut dyn Write,
) -> Result<String, CliError> {
    check_manifest_present(project_dir)?;
    let devices = list_devices(project_dir, crow_home)?;
    if requested.is_none() && devices.is_empty() && caps.is_interactive() {
        if let Some(serial) = offer_emulator_boot_or_setup(project_dir, crow_home, caps, err)? {
            return Ok(serial);
        }
    }
    match resolve_device_selection(requested, &devices, caps.is_interactive()) {
        DeviceSelection::Chosen(serial) => Ok(serial),
        DeviceSelection::Error(e) => Err(e),
        DeviceSelection::Prompt(options) => {
            match prompt::prompt_select("Select a target device", &options, 0, caps, err) {
                Ok(idx) => Ok(options[idx].value.clone()),
                Err(PromptError::Cancelled) => Err(CliError::interrupted()),
                Err(PromptError::NonInteractive) => Err(multiple_devices_error(&devices)),
                Err(e) => Err(CliError::new("prompt_error", e.to_string())),
            }
        }
    }
}

fn offer_emulator_boot_or_setup(
    project_dir: &Path,
    crow_home: &Path,
    caps: &TermCaps,
    err: &mut dyn Write,
) -> Result<Option<String>, CliError> {
    let env = DoctorEnv::from_system(project_dir.to_path_buf(), crow_home.to_path_buf());
    let sdk_dir = doctor::find_sdk_dir(&env);
    let avds = setup::list_avds(sdk_dir.as_deref(), &env);
    if !avds.is_empty() {
        let mut options: Vec<SelectOption> = avds
            .iter()
            .map(|name| SelectOption::new(name, name).with_hint("Android emulator"))
            .collect();
        options.push(SelectOption::new("__cancel__", "Cancel"));
        return match prompt::prompt_select(
            "No Android device connected. Start an emulator?",
            &options,
            0,
            caps,
            err,
        ) {
            Ok(idx) if options[idx].value == "__cancel__" => Ok(None),
            Ok(idx) => {
                let chosen = options[idx].value.clone();
                let serial = setup::start_emulator_and_wait(
                    project_dir,
                    crow_home,
                    sdk_dir.as_deref(),
                    &env,
                    &chosen,
                    err,
                    caps.stderr_profile(),
                )?;
                Ok(Some(serial))
            }
            Err(PromptError::Cancelled) => Err(CliError::interrupted()),
            Err(_) => Ok(None),
        };
    }

    match prompt::prompt_confirm(
        "No Android device or emulator found. Create and start a Pixel emulator now?",
        false,
        caps,
        err,
    ) {
        Ok(true) => {
            let home = env
                .get("HOME")
                .or_else(|| env.get("USERPROFILE"))
                .map(PathBuf::from)
                .unwrap_or_else(|| PathBuf::from("."));
            let target_sdk =
                sdk_dir.unwrap_or_else(|| setup::default_sdk_dir(&home, cfg!(target_os = "macos")));
            let android_cli = match setup::find_android_cli(Some(&target_sdk), &env) {
                Some(p) => p,
                None => {
                    let url_override = env.env_vars.get("CROW_ANDROID_CLI_URL").map(String::as_str);
                    setup::install_android_cli(
                        &home.join(".local").join("bin"),
                        url_override,
                        false,
                        err,
                        caps.stderr_profile(),
                    )?
                }
            };
            let Some(avd_name) = setup::create_emulator(
                &android_cli,
                &target_sdk,
                setup::DEFAULT_EMULATOR_PROFILE,
                &env,
                false,
                err,
                caps.stderr_profile(),
            )?
            else {
                return Err(CliError::new(
                    "emulator_create_failed",
                    "Emulator was created but could not be listed; run 'android emulator list' to inspect",
                ));
            };
            let serial = setup::start_emulator_and_wait(
                project_dir,
                crow_home,
                Some(&target_sdk),
                &env,
                &avd_name,
                err,
                caps.stderr_profile(),
            )?;
            Ok(Some(serial))
        }
        Ok(false) => Ok(None),
        Err(PromptError::Cancelled) => Err(CliError::interrupted()),
        Err(_) => Ok(None),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::term::{EXIT_FAILED, EXIT_USAGE};

    #[test]
    fn parses_adb_devices_long_with_online_unauthorized_and_offline_entries() {
        let raw = "\
* daemon not running; starting now at tcp:5037
* daemon started successfully
List of devices attached
emulator-5554          device product:sdk_gphone64_arm64 model:sdk_gphone64_arm64 device:emu64a transport_id:1
R5CT1234567            device usb:1-1 product:cheetah model:Pixel_7_Pro device:cheetah transport_id:2
192.168.1.42:5555      offline transport_id:3
ZY22345678             unauthorized usb:1-2 transport_id:4
";
        let list = parse_adb_devices_long(raw);
        assert_eq!(list.len(), 4);
        assert_eq!(list[0].serial, "emulator-5554");
        assert_eq!(list[0].state, DeviceState::Online);
        assert_eq!(
            list[0].display_detail().as_deref(),
            Some("sdk gphone64 arm64")
        );
        assert_eq!(list[1].serial, "R5CT1234567");
        assert_eq!(list[1].display_detail().as_deref(), Some("Pixel 7 Pro"));
        assert_eq!(list[2].serial, "192.168.1.42:5555");
        assert_eq!(list[2].state, DeviceState::Offline);
        assert_eq!(list[3].serial, "ZY22345678");
        assert_eq!(list[3].state, DeviceState::Unauthorized);
    }

    #[test]
    fn device_selection_handles_zero_one_many_unknown_unauthorized_and_offline() {
        let emu1 = AdbDevice {
            serial: "emulator-5554".into(),
            state: DeviceState::Online,
            state_raw: "device".into(),
            model: Some("Pixel_8".into()),
            product: None,
            device_name: None,
        };
        let emu2 = AdbDevice {
            serial: "emulator-5556".into(),
            state: DeviceState::Online,
            state_raw: "device".into(),
            model: Some("Pixel_7".into()),
            product: None,
            device_name: None,
        };
        let unauth = AdbDevice {
            serial: "R5CT999".into(),
            state: DeviceState::Unauthorized,
            state_raw: "unauthorized".into(),
            model: None,
            product: None,
            device_name: None,
        };
        let offline = AdbDevice {
            serial: "192.168.1.9:5555".into(),
            state: DeviceState::Offline,
            state_raw: "offline".into(),
            model: None,
            product: None,
            device_name: None,
        };

        // 0 devices -> exit 1 with how to connect.
        match resolve_device_selection(None, &[], true) {
            DeviceSelection::Error(e) => {
                assert_eq!(e.kind, "no_device");
                assert_eq!(e.exit_code, EXIT_FAILED);
                assert!(e.help.as_deref().unwrap_or("").contains("emulator"));
            }
            other => panic!("expected no_device error, got {other:?}"),
        }

        // Only unauthorized/offline -> exit 1 naming them explicitly.
        match resolve_device_selection(None, &[unauth.clone(), offline.clone()], true) {
            DeviceSelection::Error(e) => {
                assert_eq!(e.kind, "no_ready_device");
                assert_eq!(e.exit_code, EXIT_FAILED);
                assert!(
                    e.message.contains("R5CT999 (unauthorized)"),
                    "{}",
                    e.message
                );
                assert!(
                    e.message.contains("192.168.1.9:5555 (offline)"),
                    "{}",
                    e.message
                );
            }
            other => panic!("expected no_ready_device error, got {other:?}"),
        }

        // Exactly 1 online device -> auto-chosen without prompting.
        assert_eq!(
            resolve_device_selection(None, &[emu1.clone()], true),
            DeviceSelection::Chosen("emulator-5554".into())
        );

        // Multiple online devices + interactive -> Prompt with disabled unauthorized/offline entries.
        match resolve_device_selection(
            None,
            &[emu1.clone(), unauth.clone(), emu2.clone(), offline.clone()],
            true,
        ) {
            DeviceSelection::Prompt(opts) => {
                assert_eq!(opts.len(), 4);
                assert_eq!(opts[0].value, "emulator-5554");
                assert!(opts[0].is_enabled());
                assert_eq!(opts[1].value, "emulator-5556");
                assert!(opts[1].is_enabled());
                assert_eq!(opts[2].value, "R5CT999");
                assert_eq!(opts[2].disabled.as_deref(), Some("unauthorized"));
                assert_eq!(opts[3].value, "192.168.1.9:5555");
                assert_eq!(opts[3].disabled.as_deref(), Some("offline"));
            }
            other => panic!("expected Prompt, got {other:?}"),
        }

        // Multiple online devices + non-interactive -> usage error (exit 2) naming `--device <serial>`.
        match resolve_device_selection(None, &[emu1.clone(), emu2.clone(), unauth.clone()], false) {
            DeviceSelection::Error(e) => {
                assert_eq!(e.kind, "usage");
                assert_eq!(e.exit_code, EXIT_USAGE);
                assert!(e.message.contains("--device <serial>"), "{}", e.message);
                let help = e.help.as_deref().unwrap_or("");
                assert!(help.contains("emulator-5554"), "{help}");
                assert!(help.contains("emulator-5556"), "{help}");
                assert!(help.contains("R5CT999 (unauthorized)"), "{help}");
            }
            other => panic!("expected usage error, got {other:?}"),
        }

        // Unknown explicit `-s` lists connected serials.
        match resolve_device_selection(Some("missing-999"), &[emu1.clone(), unauth.clone()], false)
        {
            DeviceSelection::Error(e) => {
                assert_eq!(e.kind, "device_not_found");
                assert_eq!(e.exit_code, EXIT_FAILED);
                let help = e.help.as_deref().unwrap_or("");
                assert!(help.contains("emulator-5554"), "{help}");
                assert!(help.contains("R5CT999 (unauthorized)"), "{help}");
            }
            other => panic!("expected device_not_found, got {other:?}"),
        }

        // Explicit unauthorized / offline serial gives targeted error.
        match resolve_device_selection(Some("R5CT999"), &[emu1.clone(), unauth], false) {
            DeviceSelection::Error(e) => assert_eq!(e.kind, "device_unauthorized"),
            other => panic!("expected device_unauthorized, got {other:?}"),
        }
        match resolve_device_selection(Some("192.168.1.9:5555"), &[emu1, offline], false) {
            DeviceSelection::Error(e) => assert_eq!(e.kind, "device_offline"),
            other => panic!("expected device_offline, got {other:?}"),
        }
    }
}
