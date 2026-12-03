//! Integration tests for `crow setup` and `crow doctor --fix`.

use std::fs;
use std::path::PathBuf;
use std::process::Command;

use crow_cli::cli::{parse_args, Command as CliCommand};
use crow_cli::completions;
use crow_cli::json::{self, JsonValue};

fn temp_dir(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "crow-setup-cli-{tag}-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn parses_setup_and_doctor_fix_flags_and_rejects_invalid_args() {
    let parsed = parse_args(&[
        "setup",
        "--sdk-dir",
        "/tmp/sdk",
        "--api",
        "35",
        "--emulator",
        "--no-path",
        "--yes",
        "--json",
    ])
    .expect("valid setup args");
    assert!(parsed.globals.yes);
    assert_eq!(
        parsed.command,
        CliCommand::Setup {
            project_dir: PathBuf::from("."),
            sdk_dir: Some(PathBuf::from("/tmp/sdk")),
            api: Some("35".into()),
            emulator: Some(true),
            modify_path: false,
            json: true,
        }
    );

    let doc_fix = parse_args(&["doctor", "--fix", "-y"]).expect("doctor --fix");
    assert!(doc_fix.globals.yes);
    assert_eq!(
        doc_fix.command,
        CliCommand::Doctor {
            project_dir: PathBuf::from("."),
            fix: true,
            json: false,
        }
    );

    let conflict = parse_args(&["setup", "--emulator", "--no-emulator"]).unwrap_err();
    assert_eq!(conflict.error.exit_code, 2);

    let bad_api = parse_args(&["setup", "--api", "abc"]).unwrap_err();
    assert_eq!(bad_api.error.exit_code, 2);

    for sh in ["bash", "zsh", "fish"] {
        let script = completions::script(sh).unwrap();
        assert!(script.contains("setup"), "{sh} completions missing setup");
        let fix_tok = if sh == "fish" { "-l fix" } else { "--fix" };
        let emu_tok = if sh == "fish" { "-l emulator" } else { "--emulator" };
        assert!(script.contains(fix_tok), "{sh} completions missing {fix_tok}");
        assert!(script.contains(emu_tok), "{sh} completions missing {emu_tok}");
    }
}

#[test]
fn setup_json_dry_run_never_mutates_profile_or_daemon_lock() {
    let tmp = temp_dir("dryrun");
    let home = tmp.join("home");
    let crow_home = tmp.join("crow-home");
    let sdk = tmp.join("sdk-empty");
    fs::create_dir_all(&home).unwrap();
    fs::create_dir_all(&crow_home).unwrap();

    let output = Command::new(env!("CARGO_BIN_EXE_crow"))
        .args(["setup", "--sdk-dir"])
        .arg(&sdk)
        .arg("--json")
        .env("HOME", &home)
        .env("CROW_HOME", &crow_home)
        .env("SHELL", "/bin/zsh")
        .env("PATH", "/usr/bin:/bin")
        .env_remove("ANDROID_HOME")
        .env_remove("ANDROID_SDK_ROOT")
        .output()
        .unwrap();

    let stdout = String::from_utf8_lossy(&output.stdout);
    let parsed = json::parse(&stdout).unwrap_or_else(|e| {
        panic!("expected valid JSON on stdout, got error {e}:\nstdout={stdout}")
    });
    assert_eq!(parsed.get("dryRun").and_then(JsonValue::as_bool), Some(true));
    let missing = parsed
        .get("missingSdkPackages")
        .and_then(JsonValue::as_array)
        .expect("missingSdkPackages array");
    assert_eq!(missing.len(), 3, "expected platform-tools, build-tools, platform: {stdout}");
    assert!(!home.join(".zshrc").exists(), "dry run must not edit .zshrc");
    assert!(
        !crow_home.join("daemon.lock").exists(),
        "crow setup must never take daemon.lock"
    );

    let _ = fs::remove_dir_all(&tmp);
}

#[cfg(unix)]
#[test]
fn setup_yes_installs_android_cli_sdk_emulator_and_updates_path_idempotently() {
    use std::os::unix::fs::PermissionsExt;

    let tmp = temp_dir("e2e");
    let home = tmp.join("home");
    let crow_home = tmp.join("crow-home");
    let sdk = tmp.join("android-sdk");
    fs::create_dir_all(&home).unwrap();
    fs::create_dir_all(crow_home.join("bin")).unwrap();
    fs::create_dir_all(crow_home.join("lib")).unwrap();
    fs::write(crow_home.join("lib/crow-build-0.1.1.jar"), b"fake").unwrap();

    // Fake JDK 21 tarball (used if host has no JDK; harmless if host has one).
    let jdk_stage = tmp.join("jdk-stage");
    fs::create_dir_all(jdk_stage.join("jdk-21/bin")).unwrap();
    fs::write(jdk_stage.join("jdk-21/release"), "JAVA_VERSION=\"21.0.13\"\n").unwrap();
    fs::write(jdk_stage.join("jdk-21/bin/java"), "#!/bin/sh\nexit 0\n").unwrap();
    let jdk_tar = tmp.join("jdk21.tar.gz");
    assert!(Command::new("tar")
        .args(["-czf"])
        .arg(&jdk_tar)
        .arg("-C")
        .arg(&jdk_stage)
        .arg("jdk-21")
        .status()
        .unwrap()
        .success());

    // Fake Google `android` CLI binary that implements `sdk install`, `emulator create`, `emulator list`.
    let fake_android = tmp.join("fake-android-cli");
    let avd_log = tmp.join("avds.txt");
    let script = format!(
        r#"#!/bin/sh
set -eu
SDK=""
while [ "$#" -gt 0 ]; do
    case "$1" in
        --sdk=*) SDK="${{1#--sdk=}}"; shift ;;
        *) break ;;
    esac
done
CMD="${{1:-}}"
SUB="${{2:-}}"
ARG="${{3:-}}"
if [ "$CMD" = "sdk" ] && [ "$SUB" = "install" ]; then
    echo "Installing $ARG (100%)"
    case "$ARG" in
        platform-tools)
            mkdir -p "$SDK/platform-tools"
            printf '#!/bin/sh\necho "List of devices attached"\n' > "$SDK/platform-tools/adb"
            chmod 755 "$SDK/platform-tools/adb"
            ;;
        build-tools/*)
            VER="${{ARG#build-tools/}}"
            mkdir -p "$SDK/build-tools/$VER/lib"
            printf '#!/bin/sh\nexit 0\n' > "$SDK/build-tools/$VER/aapt2"
            printf '#!/bin/sh\nexit 0\n' > "$SDK/build-tools/$VER/apksigner"
            printf 'jar' > "$SDK/build-tools/$VER/lib/d8.jar"
            chmod 755 "$SDK/build-tools/$VER/aapt2" "$SDK/build-tools/$VER/apksigner"
            ;;
        platforms/android-*)
            API="${{ARG#platforms/android-}}"
            mkdir -p "$SDK/platforms/android-$API"
            printf 'jar' > "$SDK/platforms/android-$API/android.jar"
            ;;
    esac
    exit 0
fi
if [ "$CMD" = "emulator" ] && [ "$SUB" = "create" ]; then
    echo "Created AVD Medium_Phone_API_36"
    printf 'Medium_Phone_API_36\n' >> "{avd_log}"
    exit 0
fi
if [ "$CMD" = "emulator" ] && [ "$SUB" = "list" ]; then
    if [ -f "{avd_log}" ]; then cat "{avd_log}"; fi
    exit 0
fi
exit 0
"#,
        avd_log = avd_log.display()
    );
    fs::write(&fake_android, script).unwrap();
    fs::set_permissions(&fake_android, fs::Permissions::from_mode(0o755)).unwrap();

    // First run: installs android CLI, SDK packages, creates emulator, and updates ~/.zshrc.
    let out1 = Command::new(env!("CARGO_BIN_EXE_crow"))
        .args(["setup", "--sdk-dir"])
        .arg(&sdk)
        .args(["--emulator", "--yes", "--json"])
        .env("HOME", &home)
        .env("CROW_HOME", &crow_home)
        .env("SHELL", "/bin/zsh")
        .env("PATH", "/usr/bin:/bin")
        .env_remove("ANDROID_HOME")
        .env_remove("ANDROID_SDK_ROOT")
        .env("CROW_ANDROID_CLI_URL", format!("file://{}", fake_android.display()))
        .env("CROW_JDK_URL", format!("file://{}", jdk_tar.display()))
        .output()
        .unwrap();

    let stdout1 = String::from_utf8_lossy(&out1.stdout);
    let stderr1 = String::from_utf8_lossy(&out1.stderr);
    assert!(
        out1.status.success(),
        "crow setup --yes failed:\nstdout={stdout1}\nstderr={stderr1}"
    );
    let json1 = json::parse(&stdout1).unwrap();
    assert_eq!(json1.get("ok").and_then(JsonValue::as_bool), Some(true));
    assert!(home.join(".local/bin/android").is_file());
    assert!(sdk.join("platform-tools/adb").is_file());
    assert!(sdk.join("build-tools/36.0.0/aapt2").is_file());
    assert!(sdk.join("platforms/android-36/android.jar").is_file());
    assert_eq!(
        fs::read_to_string(&avd_log).unwrap().trim(),
        "Medium_Phone_API_36"
    );

    let zshrc = fs::read_to_string(home.join(".zshrc")).unwrap();
    assert!(zshrc.contains(&crow_home.join("bin").display().to_string()), "{zshrc}");
    assert!(zshrc.contains(&sdk.display().to_string()), "{zshrc}");
    assert!(zshrc.contains("ANDROID_HOME"), "{zshrc}");

    // Second run: completely idempotent (no duplicate PATH entries).
    let out2 = Command::new(env!("CARGO_BIN_EXE_crow"))
        .args(["setup", "--sdk-dir"])
        .arg(&sdk)
        .args(["--yes", "--json"])
        .env("HOME", &home)
        .env("CROW_HOME", &crow_home)
        .env("SHELL", "/bin/zsh")
        .env("PATH", "/usr/bin:/bin")
        .env_remove("ANDROID_HOME")
        .env_remove("ANDROID_SDK_ROOT")
        .output()
        .unwrap();
    assert!(out2.status.success());
    let zshrc2 = fs::read_to_string(home.join(".zshrc")).unwrap();
    assert_eq!(zshrc, zshrc2, "second crow setup run must be idempotent");

    let _ = fs::remove_dir_all(&tmp);
}
