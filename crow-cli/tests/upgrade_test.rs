//! `crow upgrade` end to end against a release on disk (CROW_RELEASE_BASE_URL=file://...).

use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

fn temp(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("crow-upg-{tag}-{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

/// A release folder with the archive for this machine and its SHA256SUMS.txt.
fn release(dir: &Path, version: &str, corrupt_sum: bool) -> String {
    let content = dir.join("content");
    fs::create_dir_all(content.join("bin")).unwrap();
    fs::create_dir_all(content.join("lib")).unwrap();
    fs::create_dir_all(content.join("skills/crow-core")).unwrap();
    fs::write(content.join("bin/crow"), "#!/bin/sh\necho new crow\n").unwrap();
    fs::write(content.join("lib/crow-build-new.jar"), "jar").unwrap();
    fs::write(content.join("skills/crow-core/SKILL.md"), "new skill").unwrap();
    let archive = crow_cli::upgrade::archive_name(version).unwrap();
    let ok = Command::new("tar")
        .arg("-czf")
        .arg(dir.join(&archive))
        .arg("-C")
        .arg(&content)
        .args(["bin", "lib", "skills"])
        .status()
        .unwrap();
    assert!(ok.success());
    let sum = if corrupt_sum {
        "0".repeat(64)
    } else {
        crow_cli::sha256::file_hex(&dir.join(&archive)).unwrap()
    };
    fs::write(dir.join("SHA256SUMS.txt"), format!("{sum}  {archive}\n")).unwrap();
    format!("file://{}", dir.display())
}

/// A $CROW_HOME as install.sh leaves it, with this test build as bin/crow.
fn install(home: &Path) -> PathBuf {
    fs::create_dir_all(home.join("bin")).unwrap();
    fs::create_dir_all(home.join("lib")).unwrap();
    fs::create_dir_all(home.join("skills/crow-core")).unwrap();
    fs::write(home.join("lib/crow-build-old.jar"), "jar").unwrap();
    fs::write(home.join("skills/crow-core/SKILL.md"), "old skill").unwrap();
    let crow = home.join("bin/crow");
    fs::copy(env!("CARGO_BIN_EXE_crow"), &crow).unwrap();
    crow
}

/// crow upgrade downloads with curl (as install.sh does); bare containers may not have it.
fn have_curl() -> bool {
    let ok = Command::new("curl")
        .arg("--version")
        .output()
        .is_ok_and(|o| o.status.success());
    if !ok {
        eprintln!("note: curl isn't installed; skipping the crow upgrade end-to-end test");
    }
    ok
}

fn upgrade(crow: &Path, home: &Path, base: &str) -> std::process::Output {
    Command::new(crow)
        .args(["upgrade", "9.9.9"])
        .env("CROW_HOME", home)
        .env("CROW_RELEASE_BASE_URL", base)
        .env("NO_COLOR", "1")
        .output()
        .unwrap()
}

#[test]
fn upgrade_swaps_bin_lib_and_skills() {
    if !have_curl() {
        return;
    }
    let root = temp("ok");
    let base = release(&root.join("rel").tap_mkdir(), "9.9.9", false);
    let home = root.join("home");
    let crow = install(&home);
    let out = upgrade(&crow, &home, &base);
    let stdout = String::from_utf8_lossy(&out.stdout);
    assert!(
        out.status.success(),
        "{stdout}\n{}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert!(stdout.contains("→ 9.9.9"), "{stdout}");
    assert_eq!(
        fs::read_to_string(&crow).unwrap(),
        "#!/bin/sh\necho new crow\n"
    );
    assert!(home.join("lib/crow-build-new.jar").is_file());
    assert!(
        !home.join("lib/crow-build-old.jar").exists(),
        "old jars must not linger"
    );
    assert_eq!(
        fs::read_to_string(home.join("skills/crow-core/SKILL.md")).unwrap(),
        "new skill"
    );
    assert!(
        fs::read_dir(&home).unwrap().all(|e| !e
            .unwrap()
            .file_name()
            .to_string_lossy()
            .starts_with(".upgrade-")),
        "the staging folder is removed"
    );
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn a_checksum_mismatch_changes_nothing() {
    if !have_curl() {
        return;
    }
    let root = temp("sum");
    let base = release(&root.join("rel").tap_mkdir(), "9.9.9", true);
    let home = root.join("home");
    let crow = install(&home);
    let before = fs::read(&crow).unwrap();
    let out = upgrade(&crow, &home, &base);
    assert_eq!(out.status.code(), Some(1));
    assert!(String::from_utf8_lossy(&out.stderr).contains("doesn't match SHA256SUMS.txt"));
    assert_eq!(fs::read(&crow).unwrap(), before);
    assert!(home.join("lib/crow-build-old.jar").is_file());
    assert_eq!(
        fs::read_to_string(home.join("skills/crow-core/SKILL.md")).unwrap(),
        "old skill"
    );
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn a_crow_installed_another_way_is_left_alone() {
    let root = temp("self");
    let base = release(&root.join("rel").tap_mkdir(), "9.9.9", false);
    let home = root.join("home");
    install(&home);
    // The cargo-built binary, not $CROW_HOME/bin/crow.
    let out = upgrade(Path::new(env!("CARGO_BIN_EXE_crow")), &home, &base);
    assert_eq!(out.status.code(), Some(1));
    assert!(
        String::from_utf8_lossy(&out.stderr).contains("install.sh"),
        "{}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert!(home.join("lib/crow-build-old.jar").is_file());
    let _ = fs::remove_dir_all(&root);
}

trait TapMkdir {
    fn tap_mkdir(self) -> Self;
}

impl TapMkdir for PathBuf {
    fn tap_mkdir(self) -> Self {
        fs::create_dir_all(&self).unwrap();
        self
    }
}
