//! `crow upgrade [version]` (docs/proposal/CLI.md, "Upgrades"): replaces the install that
//! `install.sh` made in `$CROW_HOME` with the newest release or the given version (an rc
//! included), verified and swapped by rename so a failure leaves the old install in place.
//! Without a version, a stable install moves to the newest stable release and an rc install to
//! the newest release of either kind, so rc testers can upgrade before any stable release exists.

use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::Duration;

use crate::cli::CROW_VERSION;
use crate::daemon::{self, StopOutcome};
use crate::discovery::{self, DaemonLock};
use crate::error::CliError;
use crate::json::{self, JsonValue};
use crate::sha256;

const REPO: &str = "crow-build/crow";

/// What `crow upgrade` changed.
#[derive(Debug, PartialEq, Eq)]
pub enum Outcome {
    Upgraded { from: String, to: String },
    AlreadyCurrent { version: String },
}

/// The release archive name for this machine, as `install.sh` names it.
pub fn archive_name(version: &str) -> Result<String, CliError> {
    let os = match env::consts::OS {
        "macos" => "darwin",
        "linux" => "linux",
        other => {
            return Err(CliError::new(
                "unsupported_os",
                format!("crow upgrade doesn't support {other}"),
            ))
        }
    };
    let arch = match env::consts::ARCH {
        "aarch64" => "arm64",
        "x86_64" => "x64",
        other => {
            return Err(CliError::new(
                "unsupported_arch",
                format!("crow upgrade doesn't support {other}"),
            ))
        }
    };
    Ok(format!("crow-v{version}-{os}-{arch}.tar.gz"))
}

/// The SHA-256 that `SHA256SUMS.txt` lists for `archive` (`<hex>  <name>` or `<hex> *<name>`).
pub fn expected_sha(sums: &str, archive: &str) -> Option<String> {
    sums.lines().find_map(|line| {
        let mut parts = line.split_whitespace();
        let hex = parts.next()?;
        let name = parts.next()?.trim_start_matches('*');
        (name == archive && hex.len() == 64 && hex.chars().all(|c| c.is_ascii_hexdigit()))
            .then(|| hex.to_ascii_lowercase())
    })
}

/// Checks a `tar -tvzf` listing before anything is extracted: entries must stay inside the
/// target (no absolute paths, no `..`), and links are refused outright, because a symlink
/// entry followed by a file written through it is the classic way out of the target.
pub fn check_listing(listing: &str) -> Result<(), String> {
    for line in listing.lines().filter(|l| !l.trim().is_empty()) {
        if line.starts_with('l')
            || line.starts_with('h')
            || line.contains(" -> ")
            || line.contains(" link to ")
        {
            return Err(format!("the archive contains a link: {line}"));
        }
        // The name is the last field (both GNU tar and bsdtar print it last).
        let name = line.split_whitespace().last().unwrap_or("");
        if name.starts_with('/') || name.split('/').any(|part| part == "..") {
            return Err(format!(
                "the archive has an entry outside its folder: {name}"
            ));
        }
    }
    Ok(())
}

/// A release version ordered for upgrades: `(major, minor, patch, rc)`, with a stable release
/// (`rc` = `u64::MAX`) after every rc of the same `X.Y.Z`. Other suffixes (`-dryrun.2`) give
/// `None`: those are rehearsals, never upgrade targets.
fn version_key(version: &str) -> Option<(u64, u64, u64, u64)> {
    let (base, pre) = match version.split_once('-') {
        Some((base, pre)) => (base, Some(pre)),
        None => (version, None),
    };
    let mut parts = base.split('.').map(|p| p.parse::<u64>().ok());
    let (major, minor, patch) = (parts.next()??, parts.next()??, parts.next()??);
    if parts.next().is_some() {
        return None;
    }
    let rc = match pre {
        None => u64::MAX,
        Some(pre) => pre.strip_prefix("rc.")?.parse().ok()?,
    };
    Some((major, minor, patch, rc))
}

/// The release a version-less `crow upgrade` moves `current` to: the newest of `tags` (`vX.Y.Z`
/// or `vX.Y.Z-rc.N`) that is newer than `current`, counting rcs only when `current` is an rc.
/// `None` when nothing is newer, so an upgrade never goes backwards.
pub fn pick_upgrade(tags: &[String], current: &str) -> Option<String> {
    let current_key = version_key(current)?;
    let allow_rc = current_key.3 != u64::MAX;
    pick_upgrade_for_channel(tags, current, allow_rc)
}

/// Like [`pick_upgrade`], with explicit control over whether pre-release (`-rc.N`) tags are
/// eligible (always `true` for the side-by-side `~/.crow-preview` channel).
pub fn pick_upgrade_for_channel(tags: &[String], current: &str, allow_rc: bool) -> Option<String> {
    let current_key = version_key(current)?;
    tags.iter()
        .filter_map(|tag| {
            let version = tag.strip_prefix('v')?;
            let key = version_key(version)?;
            (key > current_key && (allow_rc || key.3 == u64::MAX))
                .then(|| (key, version.to_string()))
        })
        .max()
        .map(|(_, version)| version)
}

/// `crow upgrade` only updates the copy `install.sh` put in `$CROW_HOME/bin/crow`; another
/// install (cargo, a package manager) is upgraded the way it was installed.
fn check_self(crow_home: &Path) -> Result<(), CliError> {
    let installed = crow_home.join("bin").join("crow");
    let running = env::current_exe().ok().and_then(|p| p.canonicalize().ok());
    let expected = installed.canonicalize().ok();
    if running.is_some() && running == expected {
        return Ok(());
    }
    let shown = running.map_or_else(|| "an unknown path".into(), |p| p.display().to_string());
    Err(CliError::new(
        "not_installer_managed",
        format!("This crow runs from {shown}, not {}", installed.display()),
    )
    .with_help("crow upgrade updates the install made by https://crow.build/install.sh; upgrade this one the way you installed it"))
}

struct Curl {
    allow_file: bool,
}

impl Curl {
    fn base_args(&self) -> Vec<&'static str> {
        let proto = if self.allow_file {
            "=https,file"
        } else {
            "=https"
        };
        vec!["--proto", proto, "--tlsv1.2", "-fsSL", "--max-time", "120"]
    }

    fn download(&self, url: &str, dest: &Path) -> Result<(), CliError> {
        let status = Command::new("curl")
            .args(self.base_args())
            .arg("-o")
            .arg(dest)
            .arg(url)
            .status()
            .map_err(|e| CliError::new("curl_missing", format!("Couldn't run curl: {e}")))?;
        if status.success() {
            Ok(())
        } else {
            Err(CliError::new(
                "download_failed",
                format!("Couldn't download {url}"),
            ))
        }
    }

    /// Tags of the published (non-draft) releases, newest first, from the GitHub API.
    fn release_tags(&self) -> Result<Vec<String>, CliError> {
        let unavailable = || {
            CliError::new("no_release", "Couldn't list Crow releases on GitHub").with_help(format!(
                "Name a version from https://github.com/{REPO}/releases: crow upgrade <version>"
            ))
        };
        let out = Command::new("curl")
            .args(self.base_args())
            .args(["-H", "Accept: application/vnd.github+json"])
            .arg(format!(
                "https://api.github.com/repos/{REPO}/releases?per_page=50"
            ))
            .output()
            .map_err(|e| CliError::new("curl_missing", format!("Couldn't run curl: {e}")))?;
        if !out.status.success() {
            return Err(unavailable());
        }
        let releases =
            json::parse(&String::from_utf8_lossy(&out.stdout)).map_err(|_| unavailable())?;
        let releases = releases.as_array().ok_or_else(unavailable)?;
        Ok(releases
            .iter()
            .filter(|r| r.get("draft").and_then(JsonValue::as_bool) != Some(true))
            .filter_map(|r| {
                r.get("tag_name")
                    .and_then(JsonValue::as_str)
                    .map(str::to_string)
            })
            .collect())
    }
}

/// Runs the upgrade. `log` receives one line per step (shown on stderr by the caller).
pub fn run(
    requested: Option<&str>,
    crow_home: &Path,
    log: &mut dyn FnMut(&str),
) -> Result<Outcome, CliError> {
    run_for_channel(requested, crow_home, None, log)
}

/// Runs the upgrade with an optional explicit channel override (from `+stable` / `+preview`).
pub fn run_for_channel(
    requested: Option<&str>,
    crow_home: &Path,
    channel_override: Option<discovery::Channel>,
    log: &mut dyn FnMut(&str),
) -> Result<Outcome, CliError> {
    check_self(crow_home)?;
    let override_base = env::var("CROW_RELEASE_BASE_URL")
        .ok()
        .filter(|v| !v.trim().is_empty());
    let curl = Curl {
        allow_file: override_base
            .as_deref()
            .is_some_and(|b| b.starts_with("file://")),
    };
    let version = match requested {
        Some(v) => v.trim_start_matches('v').to_string(),
        None if override_base.is_some() => {
            return Err(
                CliError::usage("CROW_RELEASE_BASE_URL needs an explicit version")
                    .with_help("crow upgrade <version>"),
            )
        }
        None => {
            let allow_rc = match channel_override {
                Some(discovery::Channel::Preview) => true,
                Some(discovery::Channel::Stable) => false,
                None => {
                    version_key(CROW_VERSION).map_or(false, |k| k.3 != u64::MAX)
                        || discovery::is_preview_home(crow_home)
                }
            };
            match pick_upgrade_for_channel(&curl.release_tags()?, CROW_VERSION, allow_rc) {
                Some(newer) => newer,
                None => {
                    return Ok(Outcome::AlreadyCurrent {
                        version: CROW_VERSION.to_string(),
                    })
                }
            }
        }
    };
    if version == CROW_VERSION {
        return Ok(Outcome::AlreadyCurrent { version });
    }
    let base = override_base
        .unwrap_or_else(|| format!("https://github.com/{REPO}/releases/download/v{version}"));
    let base = base.trim_end_matches('/');
    let archive = archive_name(&version)?;

    // Stage inside $CROW_HOME so every swap below is a rename on one filesystem.
    let stage = crow_home.join(format!(".upgrade-{}", std::process::id()));
    let _ = fs::remove_dir_all(&stage);
    fs::create_dir_all(&stage).map_err(|e| io_error("create the staging folder", &e))?;
    let result = stage_and_swap(&curl, base, &version, &archive, crow_home, &stage, log);
    let _ = fs::remove_dir_all(&stage);
    result.map(|()| Outcome::Upgraded {
        from: CROW_VERSION.to_string(),
        to: version,
    })
}

fn stage_and_swap(
    curl: &Curl,
    base: &str,
    version: &str,
    archive: &str,
    crow_home: &Path,
    stage: &Path,
    log: &mut dyn FnMut(&str),
) -> Result<(), CliError> {
    let archive_path = stage.join(archive);
    let sums_path = stage.join("SHA256SUMS.txt");
    log(&format!("Downloading crow {version}"));
    curl.download(&format!("{base}/{archive}"), &archive_path)?;
    curl.download(&format!("{base}/SHA256SUMS.txt"), &sums_path)?;

    let sums = fs::read_to_string(&sums_path).map_err(|e| io_error("read SHA256SUMS.txt", &e))?;
    let expected = expected_sha(&sums, archive).ok_or_else(|| {
        CliError::new(
            "checksum_missing",
            format!("SHA256SUMS.txt has no entry for {archive}"),
        )
    })?;
    let actual = sha256::file_hex(&archive_path).map_err(|e| io_error("hash the archive", &e))?;
    if actual != expected {
        return Err(CliError::new(
            "checksum_mismatch",
            format!("{archive} doesn't match SHA256SUMS.txt (expected {expected}, got {actual})"),
        ));
    }
    log("Verified SHA-256");

    let listing = Command::new("tar")
        .arg("-tvzf")
        .arg(&archive_path)
        .output()
        .map_err(|e| CliError::new("tar_missing", format!("Couldn't run tar: {e}")))?;
    if !listing.status.success() {
        return Err(CliError::new(
            "bad_archive",
            format!("{archive} isn't a readable .tar.gz"),
        ));
    }
    check_listing(&String::from_utf8_lossy(&listing.stdout))
        .map_err(|why| CliError::new("unsafe_archive", format!("Refusing {archive}: {why}")))?;
    let new = stage.join("new");
    fs::create_dir_all(&new).map_err(|e| io_error("create the staging folder", &e))?;
    let status = Command::new("tar")
        .arg("-xzf")
        .arg(&archive_path)
        .arg("-C")
        .arg(&new)
        .status()
        .map_err(|e| CliError::new("tar_missing", format!("Couldn't run tar: {e}")))?;
    if !status.success()
        || !new.join("bin/crow").is_file()
        || !new.join("lib").is_dir()
        || !new.join("skills").is_dir()
    {
        return Err(CliError::new(
            "bad_archive",
            format!("{archive} doesn't have bin/crow, lib/ and skills/"),
        ));
    }

    // Nothing may start a daemon from the old jars while they're swapped.
    let _lock = DaemonLock::acquire(
        &discovery::daemon_spawn_lock_path(crow_home),
        Duration::from_secs(30),
    )
    .map_err(|e| CliError::new("lock_failed", format!("Couldn't lock the daemon: {e}")))?;
    if let Ok(StopOutcome::Stopped { pid }) = daemon::stop_daemon_locked(crow_home) {
        if !daemon::wait_for_pid_exit(pid, Duration::from_secs(10)) {
            return Err(CliError::new(
                "daemon_still_running",
                format!("crow-daemon (pid {pid}) did not exit within 10s; aborting JAR swap"),
            )
            .with_help("Stop crow-daemon first and retry `crow upgrade`."));
        }
        log("Stopped crow-daemon");
    }
    swap(crow_home, stage, &["lib", "skills", "bin/crow"])
}

/// Moves each live path aside and the staged one into place; on any failure, puts every
/// earlier swap back so the old install keeps working.
fn swap(crow_home: &Path, stage: &Path, items: &[&str]) -> Result<(), CliError> {
    let old = stage.join("old");
    let mut done: Vec<(PathBuf, PathBuf, bool)> = Vec::new();
    for item in items {
        let live = crow_home.join(item);
        let backup = old.join(item);
        let staged = stage.join("new").join(item);
        let step = (|| -> std::io::Result<bool> {
            if let Some(parent) = backup.parent() {
                fs::create_dir_all(parent)?;
            }
            if let Some(parent) = live.parent() {
                fs::create_dir_all(parent)?;
            }
            let had = live.exists();
            if had {
                fs::rename(&live, &backup)?;
            }
            if let Err(e) = fs::rename(&staged, &live) {
                if had {
                    let _ = fs::rename(&backup, &live);
                }
                return Err(e);
            }
            Ok(had)
        })();
        match step {
            Ok(had) => done.push((live, backup, had)),
            Err(e) => {
                for (live, backup, had) in done.into_iter().rev() {
                    let _ = if live.is_dir() {
                        fs::remove_dir_all(&live)
                    } else {
                        fs::remove_file(&live)
                    };
                    if had {
                        let _ = fs::rename(&backup, &live);
                    }
                }
                return Err(io_error(
                    &format!("replace {item} (the previous install is back in place)"),
                    &e,
                ));
            }
        }
    }
    Ok(())
}

fn io_error(what: &str, e: &std::io::Error) -> CliError {
    CliError::new("upgrade_failed", format!("Couldn't {what}: {e}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tags(names: &[&str]) -> Vec<String> {
        names.iter().map(|n| n.to_string()).collect()
    }

    #[test]
    fn an_rc_install_upgrades_to_the_newest_release_of_either_kind() {
        let rcs = tags(&[
            "v0.1.0-rc.2",
            "v0.1.0-rc.10",
            "v0.1.0-rc.1",
            "v0.1.0-dryrun.2",
        ]);
        assert_eq!(pick_upgrade(&rcs, "0.1.0-rc.1"), Some("0.1.0-rc.10".into()));
        let with_stable = tags(&["v0.1.0", "v0.1.0-rc.3", "v0.2.0-rc.1"]);
        assert_eq!(
            pick_upgrade(&with_stable, "0.1.0-rc.2"),
            Some("0.2.0-rc.1".into())
        );
        assert_eq!(
            pick_upgrade(&tags(&["v0.1.0", "v0.1.0-rc.3"]), "0.1.0-rc.2"),
            Some("0.1.0".into())
        );
    }

    #[test]
    fn a_stable_install_takes_only_stable_releases_and_never_goes_backwards() {
        let all = tags(&["v0.2.0-rc.1", "v0.1.1", "v0.1.0", "v0.1.0-rc.9"]);
        assert_eq!(pick_upgrade(&all, "0.1.0"), Some("0.1.1".into()));
        assert_eq!(pick_upgrade(&all, "0.1.1"), None);
        assert_eq!(pick_upgrade(&tags(&["v0.1.0-rc.1"]), "0.1.0-rc.1"), None);
        assert_eq!(pick_upgrade(&tags(&["v0.1.0-rc.1"]), "0.1.0-rc.2"), None);
        assert_eq!(pick_upgrade(&tags(&["v0.1.0"]), "0.1.0-dryrun.2"), None);
        assert_eq!(
            pick_upgrade(&tags(&["0.2.0", "vbad", "v1.2"]), "0.1.0"),
            None
        );
    }

    #[test]
    fn finds_the_checksum_line_for_the_archive() {
        let sums = format!(
            "{}  crow-v0.2.0-darwin-arm64.tar.gz\n{} *crow-v0.2.0-linux-x64.tar.gz\n",
            "a".repeat(64),
            "B".repeat(64)
        );
        assert_eq!(
            expected_sha(&sums, "crow-v0.2.0-darwin-arm64.tar.gz"),
            Some("a".repeat(64))
        );
        assert_eq!(
            expected_sha(&sums, "crow-v0.2.0-linux-x64.tar.gz"),
            Some("b".repeat(64))
        );
        assert_eq!(expected_sha(&sums, "crow-v0.2.0-linux-arm64.tar.gz"), None);
        assert_eq!(expected_sha("short  crow.tar.gz", "crow.tar.gz"), None);
    }

    #[test]
    fn refuses_entries_that_could_leave_the_target() {
        let ok = "drwxr-xr-x  0 0 0 0 Dec  1 12:00 bin/\n-rwxr-xr-x  0 0 0 9 Dec  1 12:00 bin/crow\n-rw-r--r--  0 0 0 9 Dec  1 12:00 lib/crow-build-0.2.0.jar\n";
        assert!(check_listing(ok).is_ok());
        for bad in [
            "-rw-r--r--  0 0 0 9 Dec  1 12:00 ../evil\n",
            "-rw-r--r--  0 0 0 9 Dec  1 12:00 /etc/evil\n",
            "-rw-r--r--  0 0 0 9 Dec  1 12:00 lib/../../evil\n",
            "lrwxr-xr-x  0 0 0 0 Dec  1 12:00 bin -> /usr/local/bin\n",
            "hrw-r--r--  0 0 0 0 Dec  1 12:00 lib/a.jar link to /etc/passwd\n",
        ] {
            assert!(check_listing(bad).is_err(), "must refuse: {bad}");
        }
    }

    #[test]
    fn a_failed_swap_puts_the_old_install_back() {
        let home = std::env::temp_dir().join(format!("crow-upg-swap-{}", std::process::id()));
        let _ = fs::remove_dir_all(&home);
        let stage = home.join(".upgrade-test");
        for (path, text) in [
            ("lib/old.jar", "old"),
            ("skills/s/SKILL.md", "old"),
            ("bin/crow", "old"),
        ] {
            let p = home.join(path);
            fs::create_dir_all(p.parent().unwrap()).unwrap();
            fs::write(p, text).unwrap();
        }
        // New lib and skills are staged, but bin/crow is missing, so the third swap fails.
        for path in ["new/lib/new.jar", "new/skills/s/SKILL.md"] {
            let p = stage.join(path);
            fs::create_dir_all(p.parent().unwrap()).unwrap();
            fs::write(p, "new").unwrap();
        }
        assert!(swap(&home, &stage, &["lib", "skills", "bin/crow"]).is_err());
        assert!(home.join("lib/old.jar").is_file() && !home.join("lib/new.jar").exists());
        assert_eq!(
            fs::read_to_string(home.join("skills/s/SKILL.md")).unwrap(),
            "old"
        );
        assert_eq!(fs::read_to_string(home.join("bin/crow")).unwrap(), "old");
        let _ = fs::remove_dir_all(&home);
    }
}
