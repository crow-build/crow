//! `crow-daemon` discovery (`~/.crow/daemon.json`), PID liveness checks, and startup lock
//! (`~/.crow/daemon.lock`).

use std::env;
use std::fmt;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::thread;
use std::time::{Duration, Instant, SystemTime};

use crate::json::{self, JsonValue};

/// Transport advertised in `~/.crow/daemon.json`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TransportKind {
    Unix,
    Tcp,
}

impl TransportKind {
    pub fn as_str(self) -> &'static str {
        match self {
            TransportKind::Unix => "unix",
            TransportKind::Tcp => "tcp",
        }
    }
}

/// Parsed contents of `~/.crow/daemon.json`.
#[derive(Clone, PartialEq, Eq)]
pub struct DaemonInfo {
    pub protocol_version: u32,
    pub transport: TransportKind,
    pub endpoint: String,
    pub token: String,
    pub pid: u32,
    pub crow_version: Option<String>,
    pub java_home: Option<String>,
    pub started_at: Option<String>,
}

impl fmt::Debug for DaemonInfo {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("DaemonInfo")
            .field("protocol_version", &self.protocol_version)
            .field("transport", &self.transport)
            .field("endpoint", &self.endpoint)
            .field("token", &"***")
            .field("pid", &self.pid)
            .field("crow_version", &self.crow_version)
            .field("java_home", &self.java_home)
            .field("started_at", &self.started_at)
            .finish()
    }
}

/// Errors encountered while reading or validating `~/.crow/daemon.json`.
#[derive(Debug)]
pub enum DiscoveryError {
    Io(io::Error),
    InvalidJson(json::JsonError),
    InvalidSchema(String),
}

impl fmt::Display for DiscoveryError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            DiscoveryError::Io(e) => write!(f, "failed to read daemon.json: {e}"),
            DiscoveryError::InvalidJson(e) => write!(f, "invalid daemon.json: {e}"),
            DiscoveryError::InvalidSchema(msg) => write!(f, "invalid daemon.json: {msg}"),
        }
    }
}

impl std::error::Error for DiscoveryError {}

/// Release channel selected via rustup-style `+stable` / `+preview` prefix.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Channel {
    Stable,
    Preview,
}

impl Channel {
    pub fn as_str(self) -> &'static str {
        match self {
            Channel::Stable => "stable",
            Channel::Preview => "preview",
        }
    }
}

/// Parses a leading rustup-style channel selector (`+stable` or `+preview`).
/// Returns `Ok(None)` if `arg` does not start with `+`, `Ok(Some(channel))` for supported
/// channels, and `Err(arg)` for an unknown `+...` selector.
pub fn parse_channel_selector(arg: &str) -> Result<Option<Channel>, String> {
    let Some(name) = arg.strip_prefix('+') else {
        return Ok(None);
    };
    match name {
        "stable" => Ok(Some(Channel::Stable)),
        "preview" => Ok(Some(Channel::Preview)),
        _ => Err(arg.to_string()),
    }
}

fn user_home_dir() -> PathBuf {
    let home = env::var("HOME")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .or_else(|| {
            env::var("USERPROFILE")
                .ok()
                .filter(|s| !s.trim().is_empty())
        })
        .unwrap_or_else(|| ".".to_string());
    PathBuf::from(home)
}

/// Resolves the isolated `CROW_HOME` directory for a specific [`Channel`]:
/// - [`Channel::Stable`]: `CROW_STABLE_HOME` if set, else `~/.crow`
/// - [`Channel::Preview`]: `CROW_PREVIEW_HOME` if set, else `~/.crow-preview`
pub fn resolve_channel_home(channel: Channel) -> PathBuf {
    let env_key = match channel {
        Channel::Stable => "CROW_STABLE_HOME",
        Channel::Preview => "CROW_PREVIEW_HOME",
    };
    if let Ok(custom) = env::var(env_key) {
        let trimmed = custom.trim();
        if !trimmed.is_empty() {
            return PathBuf::from(trimmed);
        }
    }
    let dir_name = match channel {
        Channel::Stable => ".crow",
        Channel::Preview => ".crow-preview",
    };
    user_home_dir().join(dir_name)
}

/// Returns the expected `crow` executable path inside a channel's `CROW_HOME`.
pub fn channel_binary_path(channel_home: &Path) -> PathBuf {
    let bin = if cfg!(windows) { "crow.exe" } else { "crow" };
    channel_home.join("bin").join(bin)
}

/// Returns `true` when `crow_home` belongs to the side-by-side preview channel.
/// An explicit `CROW_CHANNEL` (`preview` / `stable`) wins; otherwise `~/.crow-preview` counts as preview.
pub fn is_preview_home(crow_home: &Path) -> bool {
    if let Ok(val) = env::var("CROW_CHANNEL") {
        let trimmed = val.trim();
        if trimmed.eq_ignore_ascii_case("preview") {
            return true;
        }
        if trimmed.eq_ignore_ascii_case("stable") {
            return false;
        }
    }
    crow_home.file_name().and_then(|n| n.to_str()) == Some(".crow-preview")
}

/// Resolves the Crow home directory (`CROW_HOME` override, else `~/.crow`).
pub fn resolve_crow_home() -> PathBuf {
    if let Ok(custom) = env::var("CROW_HOME") {
        let trimmed = custom.trim();
        if !trimmed.is_empty() {
            return PathBuf::from(trimmed);
        }
    }
    user_home_dir().join(".crow")
}

pub fn daemon_json_path(crow_home: &Path) -> PathBuf {
    crow_home.join("daemon.json")
}

/// Advisory startup lock used by `crow-cli` to serialize parallel daemon auto-spawns without
/// conflicting with `CrowDaemonServer`'s own `daemon.lock` (on macOS, `flock` and `fcntl` share a
/// kernel lock table, so using the same file deadlocks cold starts).
pub fn daemon_spawn_lock_path(crow_home: &Path) -> PathBuf {
    crow_home.join("daemon-spawn.lock")
}

pub fn daemon_log_path(crow_home: &Path) -> PathBuf {
    crow_home.join("daemon.log")
}

/// Maximum size accepted for `daemon.json` to prevent unbounded reads.
const MAX_DAEMON_JSON_BYTES: u64 = 64 * 1024;

/// Ensures `dir` exists as a real (non-symlink) directory with owner-only (`0700`) permissions on Unix.
pub(crate) fn ensure_owner_only_dir(dir: &Path) -> io::Result<()> {
    if let Ok(meta) = fs::symlink_metadata(dir) {
        if meta.file_type().is_symlink() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!(
                    "refusing to use symlinked CROW_HOME directory: {}",
                    dir.display()
                ),
            ));
        }
        if meta.is_dir() {
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = fs::set_permissions(dir, fs::Permissions::from_mode(0o700));
            }
            return Ok(());
        }
    }
    match fs::create_dir_all(dir) {
        Ok(()) => {}
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {
            let meta = fs::symlink_metadata(dir)?;
            if meta.file_type().is_symlink() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!(
                        "refusing to use symlinked CROW_HOME directory: {}",
                        dir.display()
                    ),
                ));
            }
            if !meta.is_dir() {
                return Err(e);
            }
        }
        Err(e) => return Err(e),
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(dir, fs::Permissions::from_mode(0o700));
    }
    Ok(())
}

/// Returns the platform `O_NOFOLLOW` flag for `OpenOptionsExt::custom_flags` on Unix.
#[cfg(unix)]
pub(crate) fn unix_o_nofollow() -> i32 {
    #[cfg(any(
        target_os = "macos",
        target_os = "ios",
        target_os = "freebsd",
        target_os = "openbsd",
        target_os = "netbsd",
        target_os = "dragonfly"
    ))]
    {
        0x0100
    }
    #[cfg(all(target_os = "linux", any(target_arch = "aarch64", target_arch = "arm")))]
    {
        0o100000
    }
    #[cfg(all(
        target_os = "linux",
        not(any(target_arch = "aarch64", target_arch = "arm"))
    ))]
    {
        0o400000
    }
    #[cfg(not(any(
        target_os = "macos",
        target_os = "ios",
        target_os = "freebsd",
        target_os = "openbsd",
        target_os = "netbsd",
        target_os = "dragonfly",
        target_os = "linux"
    )))]
    {
        0
    }
}

/// Reads and parses `daemon.json`. Returns `Ok(None)` if the file does not exist.
pub fn read_daemon_info(path: &Path) -> Result<Option<DaemonInfo>, DiscoveryError> {
    use std::io::Read as _;

    let file = match File::open(path) {
        Ok(f) => f,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(DiscoveryError::Io(e)),
    };
    let mut raw = String::new();
    file.take(MAX_DAEMON_JSON_BYTES + 1)
        .read_to_string(&mut raw)
        .map_err(DiscoveryError::Io)?;
    if raw.len() as u64 > MAX_DAEMON_JSON_BYTES {
        return Err(DiscoveryError::InvalidSchema(format!(
            "daemon.json is too large (exceeds {MAX_DAEMON_JSON_BYTES} bytes)"
        )));
    }
    parse_daemon_info(&raw).map(Some)
}

/// Parses a `daemon.json` string into [`DaemonInfo`].
pub fn parse_daemon_info(raw: &str) -> Result<DaemonInfo, DiscoveryError> {
    let val = json::parse(raw).map_err(DiscoveryError::InvalidJson)?;
    if val.as_object().is_none() {
        return Err(DiscoveryError::InvalidSchema(
            "expected top-level JSON object".into(),
        ));
    }

    let protocol_version = val
        .get("protocolVersion")
        .and_then(JsonValue::as_u64)
        .and_then(|v| u32::try_from(v).ok())
        .ok_or_else(|| {
            DiscoveryError::InvalidSchema("missing or invalid integer 'protocolVersion'".into())
        })?;

    let transport = match val.get("transport").and_then(JsonValue::as_str) {
        Some("unix") => TransportKind::Unix,
        Some("tcp") => TransportKind::Tcp,
        Some(other) => {
            return Err(DiscoveryError::InvalidSchema(format!(
                "unsupported transport '{other}' (expected 'unix' or 'tcp')"
            )));
        }
        None => {
            return Err(DiscoveryError::InvalidSchema(
                "missing string 'transport'".into(),
            ));
        }
    };

    let endpoint = val
        .get("endpoint")
        .and_then(JsonValue::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| DiscoveryError::InvalidSchema("missing non-empty string 'endpoint'".into()))?
        .to_string();

    let token = val
        .get("token")
        .and_then(JsonValue::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| DiscoveryError::InvalidSchema("missing non-empty string 'token'".into()))?
        .to_string();

    let pid = val
        .get("pid")
        .and_then(JsonValue::as_u64)
        .and_then(|v| u32::try_from(v).ok())
        .filter(|&p| p > 0)
        .ok_or_else(|| DiscoveryError::InvalidSchema("missing positive integer 'pid'".into()))?;

    let crow_version = val
        .get("crowVersion")
        .and_then(JsonValue::as_str)
        .map(ToOwned::to_owned);
    let java_home = val
        .get("javaHome")
        .and_then(JsonValue::as_str)
        .map(ToOwned::to_owned);
    let started_at = val
        .get("startedAt")
        .and_then(JsonValue::as_str)
        .map(ToOwned::to_owned);

    Ok(DaemonInfo {
        protocol_version,
        transport,
        endpoint,
        token,
        pid,
        crow_version,
        java_home,
        started_at,
    })
}

/// Checks whether a local OS process with `pid` is currently alive.
pub fn is_pid_alive(pid: u32) -> bool {
    if pid == 0 {
        return false;
    }
    #[cfg(unix)]
    {
        let Ok(pid_i32) = i32::try_from(pid) else {
            return false;
        };
        // POSIX `kill(pid, 0)` checks process existence without delivering a signal.
        extern "C" {
            fn kill(pid: i32, sig: i32) -> i32;
        }
        // SAFETY: `pid_i32 > 0` and signal 0 only probes process liveness.
        let rc = unsafe { kill(pid_i32, 0) };
        // EPERM means the PID belongs to another user (e.g. root/PID 1), never our user's crow-daemon.
        rc == 0
    }
    #[cfg(not(unix))]
    {
        // Fallback: non-Unix platforms rely on socket connection check alongside PID metadata.
        let _ = pid;
        true
    }
}

/// Advisory startup lock on `~/.crow/daemon.lock` preventing parallel double-spawn of `crow-daemon`.
///
/// On Unix, uses kernel-enforced `flock(LOCK_EX | LOCK_NB)` so locks release automatically even on
/// process crash. On non-Unix targets, uses atomic `create_new` lockfile creation with stale-lock
/// recovery.
pub struct DaemonLock {
    #[cfg(unix)]
    file: File,
    #[cfg(not(unix))]
    path: PathBuf,
}

#[cfg(unix)]
const LOCK_EX: i32 = 2;
#[cfg(unix)]
const LOCK_NB: i32 = 4;
#[cfg(unix)]
const LOCK_UN: i32 = 8;

impl DaemonLock {
    /// Acquires the exclusive daemon startup lock, polling up to `timeout`.
    pub fn acquire(lock_path: &Path, timeout: Duration) -> io::Result<Self> {
        Self::acquire_with_wait(lock_path, timeout, || {})
    }

    /// Acquires the exclusive daemon startup lock, invoking `on_wait` once if another process
    /// currently holds the lock.
    pub fn acquire_with_wait<F>(
        lock_path: &Path,
        timeout: Duration,
        mut on_wait: F,
    ) -> io::Result<Self>
    where
        F: FnMut(),
    {
        if let Some(parent) = lock_path.parent() {
            ensure_owner_only_dir(parent)?;
        }

        if let Ok(meta) = fs::symlink_metadata(lock_path) {
            if meta.file_type().is_symlink() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!(
                        "refusing to open symlinked lock file: {}",
                        lock_path.display()
                    ),
                ));
            }
        }

        #[cfg(unix)]
        {
            use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
            use std::os::unix::io::AsRawFd;

            extern "C" {
                fn flock(fd: i32, operation: i32) -> i32;
            }

            let deadline = Instant::now() + timeout;
            let mut opts = OpenOptions::new();
            opts.read(true)
                .write(true)
                .create(true)
                .truncate(false)
                .mode(0o600);
            let nofollow = unix_o_nofollow();
            if nofollow != 0 {
                opts.custom_flags(nofollow);
            }
            let mut file = loop {
                match opts.open(lock_path) {
                    Ok(f) => break f,
                    Err(e)
                        if matches!(
                            e.kind(),
                            io::ErrorKind::AlreadyExists | io::ErrorKind::Interrupted
                        ) && Instant::now() < deadline =>
                    {
                        thread::sleep(Duration::from_millis(10));
                    }
                    Err(e) => return Err(e),
                }
            };
            let _ = file.set_permissions(fs::Permissions::from_mode(0o600));

            let mut notified_wait = false;
            loop {
                // SAFETY: `file` is a valid open descriptor for the duration of the call.
                let rc = unsafe { flock(file.as_raw_fd(), LOCK_EX | LOCK_NB) };
                if rc == 0 {
                    let _ = file.set_len(0);
                    let _ = write!(file, "{}\n", std::process::id());
                    let _ = file.flush();
                    return Ok(Self { file });
                }
                let err = io::Error::last_os_error();
                if err.kind() == io::ErrorKind::Interrupted {
                    if crate::term::is_interrupted() {
                        return Err(io::Error::new(io::ErrorKind::Interrupted, "cancelled"));
                    }
                    continue;
                }
                if err.kind() != io::ErrorKind::WouldBlock {
                    return Err(err);
                }
                if crate::term::is_interrupted() {
                    return Err(io::Error::new(io::ErrorKind::Interrupted, "cancelled"));
                }
                if !notified_wait {
                    notified_wait = true;
                    on_wait();
                }
                if Instant::now() >= deadline {
                    return Err(io::Error::new(
                        io::ErrorKind::TimedOut,
                        format!(
                            "timed out waiting for daemon lock at {}",
                            lock_path.display()
                        ),
                    ));
                }
                thread::sleep(Duration::from_millis(25));
            }
        }

        #[cfg(not(unix))]
        {
            acquire_atomic_lockfile_with_wait(lock_path, timeout, Duration::from_secs(30), on_wait)
                .map(|path| Self { path })
        }
    }
}

impl Drop for DaemonLock {
    fn drop(&mut self) {
        #[cfg(unix)]
        {
            use std::os::unix::io::AsRawFd;
            extern "C" {
                fn flock(fd: i32, operation: i32) -> i32;
            }
            // SAFETY: `self.file` is valid and currently holds the advisory lock.
            unsafe {
                flock(self.file.as_raw_fd(), LOCK_UN);
            }
        }
        #[cfg(not(unix))]
        {
            let _ = fs::remove_file(&self.path);
        }
    }
}

/// Atomic lockfile acquisition with stale-lock recovery (used on non-Unix and directly unit-tested).
#[allow(dead_code)]
pub(crate) fn acquire_atomic_lockfile(
    lock_path: &Path,
    timeout: Duration,
    stale_after: Duration,
) -> io::Result<PathBuf> {
    acquire_atomic_lockfile_with_wait(lock_path, timeout, stale_after, || {})
}

#[allow(dead_code)]
pub(crate) fn acquire_atomic_lockfile_with_wait<F>(
    lock_path: &Path,
    timeout: Duration,
    stale_after: Duration,
    mut on_wait: F,
) -> io::Result<PathBuf>
where
    F: FnMut(),
{
    if let Some(parent) = lock_path.parent() {
        ensure_owner_only_dir(parent)?;
    }
    let deadline = Instant::now() + timeout;
    let mut notified_wait = false;
    loop {
        match OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(lock_path)
        {
            Ok(mut f) => {
                let _ = write!(f, "{}\n", std::process::id());
                let _ = f.flush();
                return Ok(lock_path.to_path_buf());
            }
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {
                if is_lockfile_stale(lock_path, stale_after) {
                    let _ = fs::remove_file(lock_path);
                    continue;
                }
                if crate::term::is_interrupted() {
                    return Err(io::Error::new(io::ErrorKind::Interrupted, "cancelled"));
                }
                if !notified_wait {
                    notified_wait = true;
                    on_wait();
                }
                if Instant::now() >= deadline {
                    return Err(io::Error::new(
                        io::ErrorKind::TimedOut,
                        format!("timed out waiting for lockfile {}", lock_path.display()),
                    ));
                }
                thread::sleep(Duration::from_millis(25));
            }
            Err(e) => return Err(e),
        }
    }
}

#[allow(dead_code)]
fn is_lockfile_stale(lock_path: &Path, stale_after: Duration) -> bool {
    if let Ok(content) = fs::read_to_string(lock_path) {
        if let Ok(pid) = content.trim().parse::<u32>() {
            if !is_pid_alive(pid) {
                return true;
            }
        }
    }
    if let Ok(meta) = fs::metadata(lock_path) {
        if let Ok(modified) = meta.modified() {
            if let Ok(age) = SystemTime::now().duration_since(modified) {
                if age >= stale_after {
                    return true;
                }
            }
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_valid_daemon_json() {
        let raw = r#"{
            "protocolVersion": 1,
            "transport": "unix",
            "endpoint": "/tmp/crow/daemon.sock",
            "token": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            "pid": 12345,
            "crowVersion": "0.1.0",
            "javaHome": "/opt/jdk-17",
            "startedAt": "2026-11-26T15:00:00Z"
        }"#;
        let info = parse_daemon_info(raw).expect("valid daemon.json");
        assert_eq!(info.protocol_version, 1);
        assert_eq!(info.transport, TransportKind::Unix);
        assert_eq!(info.endpoint, "/tmp/crow/daemon.sock");
        assert_eq!(info.pid, 12345);
        assert_eq!(info.crow_version.as_deref(), Some("0.1.0"));
        assert_eq!(info.java_home.as_deref(), Some("/opt/jdk-17"));
        assert_eq!(info.started_at.as_deref(), Some("2026-11-26T15:00:00Z"));
    }

    #[test]
    fn missing_and_invalid_daemon_json() {
        let missing = PathBuf::from("/tmp/crow-cli-nonexistent-daemon-json-test.json");
        assert_eq!(read_daemon_info(&missing).unwrap(), None);

        assert!(parse_daemon_info("not json").is_err());
        assert!(parse_daemon_info("{}").is_err());
        assert!(parse_daemon_info(
            r#"{"protocolVersion":1,"transport":"pipe","endpoint":"x","token":"t","pid":1}"#
        )
        .is_err());
        assert!(
            parse_daemon_info(r#"{"protocolVersion":1,"transport":"tcp","endpoint":"127.0.0.1:9999","token":"","pid":1}"#)
                .is_err()
        );
        assert!(
            parse_daemon_info(r#"{"protocolVersion":1,"transport":"tcp","endpoint":"127.0.0.1:9999","token":"abc","pid":0}"#)
                .is_err()
        );
    }

    #[test]
    fn current_pid_is_alive() {
        assert!(is_pid_alive(std::process::id()));
        assert!(!is_pid_alive(0));
    }

    #[test]
    fn lock_prevents_concurrent_double_acquire_and_recovers_stale() {
        let dir = std::env::temp_dir().join(format!("crow-lock-test-{}", std::process::id()));
        let _ = fs::create_dir_all(&dir);
        let flock_path = dir.join("daemon.lock");

        let guard = DaemonLock::acquire(&flock_path, Duration::from_secs(1)).unwrap();
        let second = DaemonLock::acquire(&flock_path, Duration::from_millis(80));
        assert!(
            second.is_err(),
            "second lock acquire must time out while held"
        );
        drop(guard);

        let third = DaemonLock::acquire(&flock_path, Duration::from_secs(1));
        assert!(third.is_ok(), "lock must be acquirable after drop");
        drop(third);

        // Verify atomic lockfile stale-lock recovery (dead PID / old lockfile).
        let atomic_path = dir.join("atomic.lock");
        fs::write(&atomic_path, "999999999\n").unwrap();
        let acquired = acquire_atomic_lockfile(
            &atomic_path,
            Duration::from_millis(200),
            Duration::from_secs(60),
        )
        .expect("should recover stale lockfile");
        let _ = fs::remove_file(acquired);
        let _ = fs::remove_dir_all(&dir);
    }
}
