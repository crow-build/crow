//! Tests for side-by-side preview CLI channel resolution (`crow +preview`, `crow +stable`).

use std::fs;
use std::path::PathBuf;
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};

use crow_cli::discovery::{self, Channel};
use crow_cli::json::{self, JsonValue};
use crow_cli::upgrade;

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(tag: &str) -> PathBuf {
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!("crow-chan-{tag}-{}-{n}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn parses_supported_and_unknown_channel_selectors() {
    assert_eq!(discovery::parse_channel_selector("build"), Ok(None));
    assert_eq!(discovery::parse_channel_selector("--version"), Ok(None));
    assert_eq!(
        discovery::parse_channel_selector("+preview"),
        Ok(Some(Channel::Preview))
    );
    assert_eq!(
        discovery::parse_channel_selector("+stable"),
        Ok(Some(Channel::Stable))
    );
    assert_eq!(
        discovery::parse_channel_selector("+nightly"),
        Err("+nightly".to_string())
    );
    assert_eq!(discovery::parse_channel_selector("+"), Err("+".to_string()));
}

#[test]
fn preview_channel_upgrade_picks_newer_rc_even_from_stable_version() {
    let tags: Vec<String> = ["v0.1.1", "v0.1.2-rc.1", "v0.1.2-rc.2"]
        .iter()
        .map(|s| s.to_string())
        .collect();
    assert_eq!(
        upgrade::pick_upgrade_for_channel(&tags, "0.1.1", false),
        None,
        "stable channel must not jump to an rc"
    );
    assert_eq!(
        upgrade::pick_upgrade_for_channel(&tags, "0.1.1", true),
        Some("0.1.2-rc.2".into()),
        "preview channel must upgrade from 0.1.1 to newest rc"
    );
}

#[cfg(unix)]
#[test]
fn plus_preview_and_plus_stable_delegate_to_isolated_channel_homes() {
    use std::os::unix::fs::PermissionsExt;

    let home = temp_dir("delegate");
    let stable_bin = home.join(".crow/bin/crow");
    let preview_bin = home.join(".crow-preview/bin/crow");
    fs::create_dir_all(stable_bin.parent().unwrap()).unwrap();
    fs::create_dir_all(preview_bin.parent().unwrap()).unwrap();

    fs::write(
        &stable_bin,
        "#!/bin/sh\nprintf 'STABLE home=%s chan=%s args=%s\\n' \"$CROW_HOME\" \"$CROW_CHANNEL\" \"$*\"\n",
    )
    .unwrap();
    fs::set_permissions(&stable_bin, fs::Permissions::from_mode(0o755)).unwrap();

    fs::write(
        &preview_bin,
        "#!/bin/sh\nprintf 'PREVIEW home=%s chan=%s args=%s\\n' \"$CROW_HOME\" \"$CROW_CHANNEL\" \"$*\"\nexit 7\n",
    )
    .unwrap();
    fs::set_permissions(&preview_bin, fs::Permissions::from_mode(0o755)).unwrap();

    let out_preview = Command::new(env!("CARGO_BIN_EXE_crow"))
        .args(["+preview", "build", "--release"])
        .env("HOME", &home)
        .env("CROW_HOME", home.join(".crow"))
        .env("CROW_CHANNEL", "stable")
        .env_remove("CROW_PREVIEW_HOME")
        .env_remove("CROW_STABLE_HOME")
        .output()
        .unwrap();
    assert_eq!(out_preview.status.code(), Some(7));
    let expected_preview_home = home.join(".crow-preview");
    assert_eq!(
        String::from_utf8_lossy(&out_preview.stdout).trim(),
        format!(
            "PREVIEW home={} chan=preview args=build --release",
            expected_preview_home.display()
        )
    );

    // Even when CROW_CHANNEL=preview is set in the caller env, +stable must override it to stable.
    let out_stable = Command::new(env!("CARGO_BIN_EXE_crow"))
        .args(["+stable", "doctor"])
        .env("HOME", &home)
        .env("CROW_HOME", &expected_preview_home)
        .env("CROW_CHANNEL", "preview")
        .env_remove("CROW_PREVIEW_HOME")
        .env_remove("CROW_STABLE_HOME")
        .output()
        .unwrap();
    assert!(out_stable.status.success());
    assert_eq!(
        String::from_utf8_lossy(&out_stable.stdout).trim(),
        format!(
            "STABLE home={} chan=stable args=doctor",
            home.join(".crow").display()
        )
    );

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn missing_channel_and_unknown_channel_report_clear_errors_and_json() {
    let home = temp_dir("missing");

    // +preview not installed -> exit 1 with install hint
    let out = Command::new(env!("CARGO_BIN_EXE_crow"))
        .args(["+preview", "--version"])
        .env("HOME", &home)
        .env_remove("CROW_PREVIEW_HOME")
        .output()
        .unwrap();
    assert_eq!(out.status.code(), Some(1));
    let stderr = String::from_utf8_lossy(&out.stderr);
    assert!(
        stderr.contains("CROW_CHANNEL=preview"),
        "expected install hint in stderr, got: {stderr}"
    );

    // +preview not installed with --json -> valid JSON envelope on stdout
    let out_json = Command::new(env!("CARGO_BIN_EXE_crow"))
        .args(["+preview", "--version", "--json"])
        .env("HOME", &home)
        .env_remove("CROW_PREVIEW_HOME")
        .output()
        .unwrap();
    assert_eq!(out_json.status.code(), Some(1));
    let parsed = json::parse(String::from_utf8_lossy(&out_json.stdout).trim()).unwrap();
    assert_eq!(parsed.get("ok").and_then(JsonValue::as_bool), Some(false));
    assert_eq!(
        parsed
            .get("error")
            .and_then(|e| e.get("kind"))
            .and_then(JsonValue::as_str),
        Some("channel_not_installed")
    );

    // Unknown +nightly -> exit 2 with JSON support
    let out_unknown = Command::new(env!("CARGO_BIN_EXE_crow"))
        .args(["+nightly", "--json", "build"])
        .env("HOME", &home)
        .output()
        .unwrap();
    assert_eq!(out_unknown.status.code(), Some(2));
    let parsed_unknown = json::parse(String::from_utf8_lossy(&out_unknown.stdout).trim()).unwrap();
    assert_eq!(
        parsed_unknown.get("ok").and_then(JsonValue::as_bool),
        Some(false)
    );
    assert_eq!(
        parsed_unknown
            .get("error")
            .and_then(|e| e.get("kind"))
            .and_then(JsonValue::as_str),
        Some("usage")
    );

    let _ = fs::remove_dir_all(&home);
}
