//! `crow-daemon` lifecycle management: status probing, graceful shutdown, classpath discovery,
//! and locked detached auto-spawn.

use std::env;
use std::fmt;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

use crate::discovery::{
    self, DaemonInfo, DaemonLock, DiscoveryError, TransportKind,
};
use crate::error::CliError;
use crate::json::JsonObjectBuilder;
use crate::memory_profile;
use crate::progress::{self, StepSpinner};
use crate::protocol::{self, ProtocolError, RpcOutcome, StepStatus};
use crate::term::TermCaps;
use crate::transport::{self, DaemonStream};

/// Fully qualified main class for the persistent `crow-daemon` JVM.
pub const DAEMON_MAIN_CLASS: &str = "crow.daemon.CrowDaemonMain";

/// Maximum time to wait for a newly spawned `crow-daemon` to write `daemon.json` and pass `ping`.
/// Grows automatically under the `small` memory profile where throttled CPUs start JVMs slowly.
fn spawn_wait_timeout() -> Duration {
    memory_profile::detect_host_memory().profile.spawn_wait_timeout()
}

/// Maximum trailing window read from `daemon.log` to bound memory use on large logs.
const MAX_LOG_TAIL_BYTES: u64 = 256 * 1024;

/// Timeout used for short control RPCs (`HELLO`, `daemon/ping`, `daemon/shutdown`).
const CONTROL_TIMEOUT: Duration = Duration::from_secs(2);

/// How long a stopped daemon may take to exit. It stops its headless workers first, which can take
/// about 8 s when one doesn't answer (5 s to finish by itself, then 3 s after being told to exit).
pub(crate) const EXIT_TIMEOUT: Duration = Duration::from_secs(12);

/// Extended retry timeout when a live daemon is slow to answer `HELLO` under heavy load.
const SLOW_HELLO_RETRY_TIMEOUT: Duration = Duration::from_secs(5);

/// Bounded timeout for delivering `build/cancel {jobId}` on a separate connection after Ctrl-C.
const CANCEL_TIMEOUT: Duration = Duration::from_millis(1500);

/// Snapshot of `crow-daemon` health returned by [`probe_status`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DaemonStatus {
    Running {
        info: DaemonInfo,
        ping_ms: u64,
    },
    Stopped {
        reason: String,
    },
}

/// Result of attempting to stop `crow-daemon`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum StopOutcome {
    Stopped { pid: u32 },
    AlreadyStopped { reason: String },
}

/// Errors encountered while ensuring or controlling `crow-daemon`.
#[derive(Debug)]
pub enum DaemonError {
    Discovery(DiscoveryError),
    Protocol(ProtocolError),
    Interrupted,
    LockFailed(String),
    JavaNotFound(String),
    ClasspathNotFound(String),
    SpawnFailed(String),
    StartupTimeout(String),
}

impl DaemonError {
    /// Converts this daemon error into the unified CLI error model.
    pub fn to_cli_error(&self) -> CliError {
        match self {
            DaemonError::Interrupted | DaemonError::Protocol(ProtocolError::Interrupted) => {
                CliError::interrupted()
            }
            DaemonError::JavaNotFound(msg) => CliError::new("java_not_found", msg)
                .with_help("Install JDK 17+ and set JAVA_HOME or add 'java' to PATH."),
            DaemonError::ClasspathNotFound(msg) => CliError::new("classpath_not_found", msg)
                .with_help(
                    "Set CROW_DAEMON_CP or run 'gradle :crow-build:installDist' from a Crow checkout.",
                ),
            DaemonError::LockFailed(msg) => CliError::new("daemon_lock", msg),
            DaemonError::SpawnFailed(msg) => CliError::new("daemon_spawn_failed", msg),
            DaemonError::StartupTimeout(msg) => CliError::new("daemon_timeout", msg)
                .with_help("Inspect the daemon log with 'crow daemon logs'."),
            DaemonError::Discovery(e) => CliError::new("daemon_discovery", e.to_string()),
            DaemonError::Protocol(e) => CliError::new("protocol_error", e.to_string()),
        }
    }
}

impl fmt::Display for DaemonError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            DaemonError::Discovery(e) => write!(f, "{e}"),
            DaemonError::Protocol(e) => write!(f, "{e}"),
            DaemonError::Interrupted => write!(f, "Cancelled"),
            DaemonError::LockFailed(msg) => write!(f, "{msg}"),
            DaemonError::JavaNotFound(msg) => write!(f, "{msg}"),
            DaemonError::ClasspathNotFound(msg) => write!(f, "{msg}"),
            DaemonError::SpawnFailed(msg) => write!(f, "{msg}"),
            DaemonError::StartupTimeout(msg) => write!(f, "{msg}"),
        }
    }
}

impl std::error::Error for DaemonError {}

impl From<DiscoveryError> for DaemonError {
    fn from(e: DiscoveryError) -> Self {
        DaemonError::Discovery(e)
    }
}

impl From<ProtocolError> for DaemonError {
    fn from(e: ProtocolError) -> Self {
        DaemonError::Protocol(e)
    }
}

/// Fast-path probe of `crow-daemon` status (never spawns a JVM).
///
/// Reads `<crow_home>/daemon.json`, checks PID liveness, connects to the advertised socket,
/// completes the `HELLO` handshake, and calls `daemon/ping`. A live daemon that is slow to answer
/// (a busy machine) gets a second, longer chance, so it isn't reported as stopped.
pub fn probe_status(crow_home: &Path) -> DaemonStatus {
    let json_path = discovery::daemon_json_path(crow_home);
    let info = match discovery::read_daemon_info(&json_path) {
        Ok(Some(info)) => info,
        Ok(None) => {
            return DaemonStatus::Stopped {
                reason: format!("no discovery file at {}", json_path.display()),
            };
        }
        Err(e) => {
            return DaemonStatus::Stopped {
                reason: format!("unreadable discovery file: {e}"),
            };
        }
    };

    if !discovery::is_pid_alive(info.pid) {
        return DaemonStatus::Stopped {
            reason: format!("stale daemon.json (pid {} is not running)", info.pid),
        };
    }

    let mut start = Instant::now();
    let mut ping = connect_and_ping(&info);
    if matches!(&ping, Err(ProtocolError::Io(e)) if matches!(e.kind(), io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock))
    {
        start = Instant::now();
        ping = connect_and_ping_within(&info, SLOW_HELLO_RETRY_TIMEOUT);
    }
    match ping {
        Ok(_) => DaemonStatus::Running {
            info,
            ping_ms: start.elapsed().as_millis() as u64,
        },
        Err(e) => DaemonStatus::Stopped {
            reason: format!("daemon pid {} unreachable: {e}", info.pid),
        },
    }
}

/// Connects to `info`, performs `HELLO`, and executes `daemon/ping`.
pub fn connect_and_ping(info: &DaemonInfo) -> Result<DaemonStream, ProtocolError> {
    connect_and_ping_within(info, CONTROL_TIMEOUT)
}

fn connect_and_ping_within(
    info: &DaemonInfo,
    timeout: Duration,
) -> Result<DaemonStream, ProtocolError> {
    let mut stream = transport::connect_and_handshake(info, timeout)?;
    let outcome = protocol::call_rpc(
        &mut stream,
        0,
        1,
        "daemon/ping",
        JsonObjectBuilder::new().build(),
        |_, _| {},
    )?;
    match outcome {
        RpcOutcome::Success { .. } => Ok(stream),
        RpcOutcome::RpcError { code, message, .. } => Err(ProtocolError::InvalidFrame(format!(
            "daemon/ping failed ({code}): {message}"
        ))),
    }
}

/// Sends `build/cancel {jobId}` to `crow-daemon` over a separate bounded-timeout connection so
/// the running job is interrupted, child processes are killed, and the project lock is released.
///
/// Safe to call right after `SIGINT` while `term::is_interrupted()` is already `true` (a second
/// Ctrl-C still exits immediately via the signal handler).
pub fn cancel_job(info: &DaemonInfo, job_id: &str) -> bool {
    let Ok(mut stream) = transport::connect_and_handshake_uninterruptible(info, CANCEL_TIMEOUT)
    else {
        return false;
    };
    let params = JsonObjectBuilder::new().str_field("jobId", job_id).build();
    matches!(
        protocol::call_rpc_uninterruptible(&mut stream, 0, 1, "build/cancel", params),
        Ok(RpcOutcome::Success { .. })
    )
}

/// Sends `daemon/shutdown` to a running `crow-daemon` (never spawns a JVM), serialized under
/// `daemon-spawn.lock` so it cannot race a concurrent auto-spawn.
pub fn stop_daemon(crow_home: &Path) -> Result<StopOutcome, DaemonError> {
    let lock_path = discovery::daemon_spawn_lock_path(crow_home);
    let _lock = DaemonLock::acquire(&lock_path, Duration::from_secs(10)).map_err(|e| {
        if e.kind() == io::ErrorKind::Interrupted {
            DaemonError::Interrupted
        } else {
            DaemonError::LockFailed(format!("failed to acquire daemon lock: {e}"))
        }
    })?;
    stop_daemon_locked(crow_home)
}

/// Sends `daemon/shutdown` assuming the caller already holds `daemon-spawn.lock`.
pub(crate) fn stop_daemon_locked(crow_home: &Path) -> Result<StopOutcome, DaemonError> {
    let json_path = discovery::daemon_json_path(crow_home);
    let info = match discovery::read_daemon_info(&json_path) {
        Ok(Some(info)) => info,
        Ok(None) => {
            return Ok(StopOutcome::AlreadyStopped {
                reason: "crow-daemon is not running".into(),
            });
        }
        Err(e) => {
            cleanup_stale_files(crow_home, None);
            return Ok(StopOutcome::AlreadyStopped {
                reason: format!("stale or invalid daemon.json ({e})"),
            });
        }
    };

    if !discovery::is_pid_alive(info.pid) {
        cleanup_stale_files(crow_home, Some(&info));
        return Ok(StopOutcome::AlreadyStopped {
            reason: format!("crow-daemon (pid {}) is already stopped", info.pid),
        });
    }

    let mut stream = match transport::connect_and_handshake(&info, CONTROL_TIMEOUT) {
        Ok(s) => s,
        Err(ProtocolError::Io(ref e))
            if matches!(e.kind(), io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock)
                && discovery::is_pid_alive(info.pid) =>
        {
            let log_path = discovery::daemon_log_path(crow_home);
            return Err(DaemonError::StartupTimeout(format!(
                "crow-daemon (pid {}) is alive but timed out during HELLO; leaving socket intact. Check {}",
                info.pid,
                log_path.display()
            )));
        }
        Err(ProtocolError::HandshakeRejected(msg)) if discovery::is_pid_alive(info.pid) => {
            let log_path = discovery::daemon_log_path(crow_home);
            return Err(DaemonError::Protocol(ProtocolError::HandshakeRejected(
                format!(
                    "{msg} (crow-daemon pid {} is alive; leaving socket intact; check {})",
                    info.pid,
                    log_path.display()
                ),
            )));
        }
        Err(e @ ProtocolError::InvalidFrame(_)) if discovery::is_pid_alive(info.pid) => {
            return Err(DaemonError::Protocol(e));
        }
        Err(e) => {
            cleanup_stale_files(crow_home, Some(&info));
            return Ok(StopOutcome::AlreadyStopped {
                reason: format!("crow-daemon not reachable ({e})"),
            });
        }
    };

    match protocol::call_rpc(
        &mut stream,
        0,
        1,
        "daemon/shutdown",
        JsonObjectBuilder::new().build(),
        |_, _| {},
    ) {
        Ok(RpcOutcome::Success { .. }) => Ok(StopOutcome::Stopped { pid: info.pid }),
        // The server may close the connection immediately upon initiating shutdown.
        Err(ProtocolError::Io(_)) => Ok(StopOutcome::Stopped { pid: info.pid }),
        Ok(RpcOutcome::RpcError { message, .. }) => Err(DaemonError::Protocol(
            ProtocolError::InvalidFrame(format!("daemon/shutdown rejected: {message}")),
        )),
        Err(e) => Err(DaemonError::Protocol(e)),
    }
}

/// Polls until `pid` exits or `timeout` elapses (used by `crow daemon restart`).
/// Returns `true` when the process has exited, `false` if it is still alive.
pub(crate) fn wait_for_pid_exit(pid: u32, timeout: Duration) -> bool {
    let deadline = Instant::now() + timeout;
    while discovery::is_pid_alive(pid)
        && Instant::now() < deadline
        && !crate::term::is_interrupted()
    {
        thread::sleep(Duration::from_millis(25));
    }
    !discovery::is_pid_alive(pid)
}

/// Stops any running `crow-daemon` and starts a fresh one under a single `daemon-spawn.lock`
/// acquisition so stop and start cannot race another CLI invocation.
pub fn restart_daemon_with_caps<Err: Write>(
    crow_home: &Path,
    caps: &TermCaps,
    err: &mut Err,
) -> Result<(DaemonInfo, DaemonStream), DaemonError> {
    let json_path = discovery::daemon_json_path(crow_home);
    let cold_start = Instant::now();
    let mut spinner = StepSpinner::for_caps(caps);
    if let Some(sp) = &spinner {
        sp.set_step("Restarting crow-daemon");
    }

    let lock_path = discovery::daemon_spawn_lock_path(crow_home);
    let _lock = DaemonLock::acquire_with_wait(
        &lock_path,
        spawn_wait_timeout() + Duration::from_secs(2),
        || {
            if let Some(sp) = &spinner {
                sp.set_step("Waiting for another crow command…");
            } else if !caps.json && !caps.quiet {
                let _ = writeln!(err, "Waiting for another crow command…");
                let _ = err.flush();
            }
        },
    )
    .map_err(|e| {
        if let Some(sp) = spinner.take() {
            sp.finish();
        }
        if e.kind() == io::ErrorKind::Interrupted {
            DaemonError::Interrupted
        } else {
            DaemonError::LockFailed(format!("failed to acquire daemon lock: {e}"))
        }
    })?;

    if let Some(sp) = &spinner {
        sp.set_step("Restarting crow-daemon");
    }

    match stop_daemon_locked(crow_home) {
        Ok(StopOutcome::Stopped { pid }) => {
            if !wait_for_pid_exit(pid, EXIT_TIMEOUT) {
                if let Some(sp) = spinner.take() {
                    sp.finish();
                }
                let log_path = discovery::daemon_log_path(crow_home);
                return Err(DaemonError::StartupTimeout(format!(
                    "crow-daemon (pid {pid}) did not exit within {}s after shutdown request. Check {}",
                    EXIT_TIMEOUT.as_secs(),
                    log_path.display()
                )));
            }
        }
        Ok(StopOutcome::AlreadyStopped { .. }) => {}
        Err(e) => {
            if let Some(sp) = spinner.take() {
                sp.finish();
            }
            return Err(e);
        }
    }

    let res = spawn_and_wait_locked(crow_home, &json_path);
    match res {
        Ok((info, stream)) => {
            let elapsed_ms = cold_start.elapsed().as_millis() as u64;
            if let Some(sp) = spinner.take() {
                let line = progress::render_settled_step(
                    StepStatus::Done,
                    "Restarted crow-daemon",
                    Some(elapsed_ms),
                    false,
                    caps.stderr_profile(),
                );
                sp.print_settled(&line);
                sp.finish();
            } else if !caps.json && !caps.quiet {
                let line = progress::render_settled_step(
                    StepStatus::Done,
                    "Restarted crow-daemon",
                    Some(elapsed_ms),
                    false,
                    caps.stderr_profile(),
                );
                let _ = writeln!(err, "{line}");
                let _ = err.flush();
            }
            Ok((info, stream))
        }
        Err(e) => {
            if let Some(sp) = spinner.take() {
                sp.finish();
            }
            Err(e)
        }
    }
}

/// Removes stale `daemon.json` and (if inside `crow_home` and non-symlink) `daemon.sock`.
fn cleanup_stale_files(crow_home: &Path, info: Option<&DaemonInfo>) {
    let json_path = discovery::daemon_json_path(crow_home);
    let _ = fs::remove_file(&json_path);

    let default_sock = crow_home.join("daemon.sock");
    remove_if_regular_or_socket_inside(&default_sock, crow_home);
    if let Some(di) = info {
        if di.transport == TransportKind::Unix {
            let ep = PathBuf::from(&di.endpoint);
            if ep != default_sock {
                remove_if_regular_or_socket_inside(&ep, crow_home);
            }
        }
    }
}

fn remove_if_regular_or_socket_inside(candidate: &Path, crow_home: &Path) {
    let Ok(meta) = fs::symlink_metadata(candidate) else {
        return;
    };
    if meta.file_type().is_symlink() || meta.is_dir() {
        return;
    }
    let Ok(canon_home) = fs::canonicalize(crow_home) else {
        return;
    };
    let Some(parent) = candidate.parent() else {
        return;
    };
    let Ok(canon_parent) = fs::canonicalize(parent) else {
        return;
    };
    if canon_parent.starts_with(&canon_home) {
        let _ = fs::remove_file(candidate);
    }
}

/// Ensures `crow-daemon` is running and returns an authenticated [`DaemonStream`] with read
/// timeout cleared for streaming RPCs.
pub fn ensure_daemon_running(
    crow_home: &Path,
) -> Result<(DaemonInfo, DaemonStream), DaemonError> {
    let caps = TermCaps::non_interactive_plain(true);
    let mut sink = io::sink();
    ensure_daemon_running_with_caps(crow_home, &caps, &mut sink)
}

/// Ensures `crow-daemon` is running, showing a TTY-only cold-start spinner on stderr while waiting
/// for the JVM daemon to start (and settling into one timed line once ready, unless `--quiet` or
/// `--json`).
pub fn ensure_daemon_running_with_caps<Err: Write>(
    crow_home: &Path,
    caps: &TermCaps,
    err: &mut Err,
) -> Result<(DaemonInfo, DaemonStream), DaemonError> {
    let json_path = discovery::daemon_json_path(crow_home);
    let mut restarted = false;

    // 1. Fast path without acquiring the lock. A daemon older than the installed jars is
    // stopped first, so an update takes effect on the next command.
    if let Ok(Some(info)) = discovery::read_daemon_info(&json_path) {
        if discovery::is_pid_alive(info.pid) {
            if daemon_is_outdated(crow_home, &json_path) {
                restarted = true;
            } else if let Ok(mut stream) = transport::connect_and_handshake(&info, CONTROL_TIMEOUT) {
                let _ = stream.set_read_timeout(None);
                return Ok((info, stream));
            }
        }
    }

    let cold_start = Instant::now();
    let spinner = StepSpinner::for_caps(caps);
    let starting_label = if restarted {
        "Restarting crow-daemon"
    } else {
        "Starting crow-daemon"
    };
    if let Some(sp) = &spinner {
        sp.set_step(starting_label);
    }

    let result = ensure_daemon_running_slow(
        crow_home,
        &json_path,
        restarted,
        || {
            if let Some(sp) = &spinner {
                sp.set_step("Waiting for another crow command…");
            } else if !caps.json && !caps.quiet {
                let _ = writeln!(err, "Waiting for another crow command…");
                let _ = err.flush();
            }
        },
        || {
            if let Some(sp) = &spinner {
                sp.set_step(starting_label);
            }
        },
    );

    match result {
        Ok((info, stream, spawned)) => {
            if spawned {
                let elapsed_ms = cold_start.elapsed().as_millis() as u64;
                let settled_label = if restarted {
                    "Restarted crow-daemon"
                } else {
                    "Started crow-daemon"
                };
                if let Some(sp) = spinner {
                    let line = progress::render_settled_step(
                        StepStatus::Done,
                        settled_label,
                        Some(elapsed_ms),
                        false,
                        caps.stderr_profile(),
                    );
                    sp.print_settled(&line);
                    sp.finish();
                } else if !caps.json && !caps.quiet {
                    let line = progress::render_settled_step(
                        StepStatus::Done,
                        settled_label,
                        Some(elapsed_ms),
                        false,
                        caps.stderr_profile(),
                    );
                    let _ = writeln!(err, "{line}");
                    let _ = err.flush();
                }
            } else if let Some(sp) = spinner {
                sp.finish();
            }
            Ok((info, stream))
        }
        Err(e) => {
            if let Some(sp) = spinner {
                sp.finish();
            }
            Err(e)
        }
    }
}

fn ensure_daemon_running_slow<W, S>(
    crow_home: &Path,
    json_path: &Path,
    restarted: bool,
    on_wait_lock: W,
    mut on_spawning: S,
) -> Result<(DaemonInfo, DaemonStream, bool), DaemonError>
where
    W: FnMut(),
    S: FnMut(),
{
    // 2. Acquire advisory CLI spawn lock (`daemon-spawn.lock`) so parallel `crow` invocations
    // never double-spawn and never deadlock against `CrowDaemonServer`'s `daemon.lock`.
    let lock_path = discovery::daemon_spawn_lock_path(crow_home);
    let _lock = DaemonLock::acquire_with_wait(
        &lock_path,
        spawn_wait_timeout() + Duration::from_secs(2),
        on_wait_lock,
    )
    .map_err(|e| {
        if e.kind() == io::ErrorKind::Interrupted {
            DaemonError::Interrupted
        } else {
            DaemonError::LockFailed(format!("failed to acquire daemon lock: {e}"))
        }
    })?;

    if restarted && daemon_is_outdated(crow_home, json_path) {
        if let Ok(StopOutcome::Stopped { pid }) = stop_daemon_locked(crow_home) {
            if !wait_for_pid_exit(pid, EXIT_TIMEOUT) {
                let log_path = discovery::daemon_log_path(crow_home);
                return Err(DaemonError::StartupTimeout(format!(
                    "outdated crow-daemon (pid {pid}) did not exit within {}s; check {}",
                    EXIT_TIMEOUT.as_secs(),
                    log_path.display()
                )));
            }
        }
    }

    // 3. Double-check discovery after acquiring the lock, and clean stale files ONLY when the
    // daemon is genuinely dead or unreachable (never unlink a live daemon that is slow to HELLO).
    match discovery::read_daemon_info(json_path) {
        Ok(Some(info)) => {
            if discovery::is_pid_alive(info.pid) {
                match transport::connect_and_handshake(&info, CONTROL_TIMEOUT) {
                    Ok(mut stream) => {
                        let _ = stream.set_read_timeout(None);
                        return Ok((info, stream, false));
                    }
                    Err(ProtocolError::Io(ref e))
                        if matches!(
                            e.kind(),
                            io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock
                        ) =>
                    {
                        // Busy live daemon: retry once with a longer deadline before failing.
                        if let Ok(mut stream) =
                            transport::connect_and_handshake(&info, SLOW_HELLO_RETRY_TIMEOUT)
                        {
                            let _ = stream.set_read_timeout(None);
                            return Ok((info, stream, false));
                        }
                        if discovery::is_pid_alive(info.pid) {
                            let log_path = discovery::daemon_log_path(crow_home);
                            return Err(DaemonError::StartupTimeout(format!(
                                "crow-daemon (pid {}) is alive but timed out answering HELLO; leaving socket intact. Check {}",
                                info.pid,
                                log_path.display()
                            )));
                        }
                        cleanup_stale_files(crow_home, Some(&info));
                    }
                    Err(ProtocolError::HandshakeRejected(msg)) => {
                        if discovery::is_pid_alive(info.pid) {
                            let log_path = discovery::daemon_log_path(crow_home);
                            return Err(DaemonError::Protocol(ProtocolError::HandshakeRejected(
                                format!(
                                    "{msg} (crow-daemon pid {} is alive; leaving socket intact; check {})",
                                    info.pid,
                                    log_path.display()
                                ),
                            )));
                        }
                        cleanup_stale_files(crow_home, Some(&info));
                    }
                    Err(_) => {
                        cleanup_stale_files(crow_home, Some(&info));
                    }
                }
            } else {
                cleanup_stale_files(crow_home, Some(&info));
            }
        }
        Err(_) => {
            cleanup_stale_files(crow_home, None);
        }
        Ok(None) => {}
    }

    // 4. Spawn `crow-daemon` detached in background.
    on_spawning();
    let (info, stream) = spawn_and_wait_locked(crow_home, json_path)?;
    Ok((info, stream, true))
}

fn spawn_and_wait_locked(
    crow_home: &Path,
    json_path: &Path,
) -> Result<(DaemonInfo, DaemonStream), DaemonError> {
    let mut child = spawn_daemon_detached(crow_home)?;

    // 5. Poll `daemon.json` until `HELLO` + `daemon/ping` succeeds or the spawned child exits.
    let wait_timeout = spawn_wait_timeout();
    let deadline = Instant::now() + wait_timeout;
    let mut last_err = String::from("waiting for daemon.json to appear");
    while Instant::now() < deadline {
        if crate::term::is_interrupted() {
            let _ = child.kill();
            let _ = child.wait();
            return Err(DaemonError::Interrupted);
        }
        if let Ok(Some(info)) = discovery::read_daemon_info(json_path) {
            if discovery::is_pid_alive(info.pid) {
                match connect_and_ping(&info) {
                    Ok(mut stream) => {
                        let _ = stream.set_read_timeout(None);
                        return Ok((info, stream));
                    }
                    Err(e) => {
                        last_err = e.to_string();
                    }
                }
            }
        }
        if let Ok(Some(status)) = child.try_wait() {
            // Re-check once in case the daemon wrote daemon.json and handed off before exiting.
            if let Ok(Some(info)) = discovery::read_daemon_info(json_path) {
                if discovery::is_pid_alive(info.pid) {
                    if let Ok(mut stream) = connect_and_ping(&info) {
                        let _ = stream.set_read_timeout(None);
                        return Ok((info, stream));
                    }
                }
            }
            let log_path = discovery::daemon_log_path(crow_home);
            let tail = read_log_tail(&log_path, 12);
            let mut msg = format!(
                "crow-daemon exited early during startup ({status}). Check {}",
                log_path.display()
            );
            if !tail.is_empty() {
                msg.push_str("\n--- daemon.log ---\n");
                msg.push_str(&tail);
            }
            return Err(DaemonError::SpawnFailed(msg));
        }
        thread::sleep(Duration::from_millis(50));
    }

    // Kill and reap the timed-out child so no orphan JVM lingers and overwrites daemon.json later.
    let _ = child.kill();
    let _ = child.wait();

    let log_path = discovery::daemon_log_path(crow_home);
    let tail = read_log_tail(&log_path, 12);
    let mut msg = format!(
        "crow-daemon did not become ready within {}s ({last_err}). Check {}",
        wait_timeout.as_secs(),
        log_path.display()
    );
    if !tail.is_empty() {
        msg.push_str("\n--- daemon.log ---\n");
        msg.push_str(&tail);
    }
    Err(DaemonError::StartupTimeout(msg))
}

/// Discovers the JVM classpath for `crow.daemon.CrowDaemonMain`:
/// 1. `CROW_DAEMON_CP` env var
/// 2. `<crow_home>/lib/crow-daemon-all.jar` (or all jars in `<crow_home>/lib/`)
/// 3. Adjacent release-archive `<exe_dir>/../lib/` (only when it contains a `crow-build*.jar`)
/// 4. Local repository `crow-build/build/install/crow-daemon/lib/*` (walking up from the
///    canonicalized `crow` binary path — never from `cwd` ancestors)
pub fn find_daemon_classpath(crow_home: &Path) -> Option<String> {
    if let Ok(cp) = env::var("CROW_DAEMON_CP") {
        let trimmed = cp.trim();
        if !trimmed.is_empty() {
            return Some(trimmed.to_string());
        }
    }

    let exe = env::current_exe().ok();
    find_daemon_classpath_with_exe(crow_home, exe.as_deref())
}

pub(crate) fn find_daemon_classpath_with_exe(
    crow_home: &Path,
    exe: Option<&Path>,
) -> Option<String> {
    let fat_jar = crow_home.join("lib").join("crow-daemon-all.jar");
    if fat_jar.is_file() {
        return Some(fat_jar.to_string_lossy().into_owned());
    }

    if let Some(cp) = collect_jar_classpath(&crow_home.join("lib")) {
        return Some(cp);
    }

    // Check only paths anchored at the canonicalized `crow` binary location so running `crow`
    // inside an untrusted repository can never load JARs from `cwd` ancestors.
    if let Some(exe_path) = exe {
        let canonical_exe = fs::canonicalize(exe_path).unwrap_or_else(|_| exe_path.to_path_buf());
        if let Some(bin_dir) = canonical_exe.parent() {
            if let Some(prefix_dir) = bin_dir.parent() {
                let sibling_lib = prefix_dir.join("lib");
                if has_crow_build_jar(&sibling_lib) {
                    if let Some(cp) = collect_jar_classpath(&sibling_lib) {
                        return Some(cp);
                    }
                }
            }
        }
        let mut cursor = canonical_exe.parent();
        while let Some(dir) = cursor {
            let install_lib = dir.join("crow-build/build/install/crow-daemon/lib");
            if let Some(cp) = collect_jar_classpath(&install_lib) {
                return Some(cp);
            }
            cursor = dir.parent();
        }
    }

    None
}

fn has_crow_build_jar(dir: &Path) -> bool {
    let Ok(entries) = fs::read_dir(dir) else {
        return false;
    };
    entries.filter_map(Result::ok).any(|e| {
        let p = e.path();
        p.is_file()
            && p.file_name()
                .and_then(|n| n.to_str())
                .map_or(false, |n| n.starts_with("crow-build") && n.ends_with(".jar"))
    })
}

/// Whether a daemon jar changed after the running daemon started (it writes `daemon.json` when it
/// starts): the daemon would keep serving the old build logic until it idles out.
pub(crate) fn daemon_is_outdated(crow_home: &Path, json_path: &Path) -> bool {
    let Ok(started) = fs::metadata(json_path).and_then(|m| m.modified()) else {
        return false;
    };
    let Some(cp) = find_daemon_classpath(crow_home) else {
        return false;
    };
    env::split_paths(&cp)
        .filter_map(|p| fs::metadata(p).and_then(|m| m.modified()).ok())
        .any(|changed| changed > started)
}

fn collect_jar_classpath(dir: &Path) -> Option<String> {
    let entries = fs::read_dir(dir).ok()?;
    let mut jars: Vec<PathBuf> = entries
        .filter_map(Result::ok)
        .map(|e| e.path())
        .filter(|p| {
            p.is_file()
                && p.extension()
                    .and_then(|e| e.to_str())
                    .map_or(false, |e| e.eq_ignore_ascii_case("jar"))
        })
        .collect();
    if jars.is_empty() {
        return None;
    }
    jars.sort();
    let sep = if cfg!(windows) { ";" } else { ":" };
    let joined = jars
        .into_iter()
        .map(|p| p.to_string_lossy().into_owned())
        .collect::<Vec<_>>()
        .join(sep);
    Some(joined)
}

/// Locates a JDK 17+ `java` executable using the same lookup as `crow doctor`
/// (`JAVA_HOME`, `PATH` with `../release`, `$CROW_HOME/jdk`, macOS `/Library/Java/JavaVirtualMachines`,
/// then `java -version` fallback), skipping macOS's `/usr/bin/java` stub and older JDKs.
pub fn find_java_binary() -> Option<PathBuf> {
    let crow_home = discovery::resolve_crow_home();
    find_java_binary_for(&crow_home)
}

/// Locates a JDK 17+ `java` executable for a specific `CROW_HOME`, including the
/// Crow-managed JDK installed at `<crow_home>/jdk` by `crow setup`.
pub fn find_java_binary_for(crow_home: &Path) -> Option<PathBuf> {
    let env = crate::doctor::DoctorEnv::from_system(PathBuf::from("."), crow_home.to_path_buf());
    crate::doctor::find_java_binary_ge_17(&env)
}

fn spawn_daemon_detached(crow_home: &Path) -> Result<Child, DaemonError> {
    discovery::ensure_owner_only_dir(crow_home).map_err(|e| {
        DaemonError::SpawnFailed(format!(
            "failed to create {}: {e}",
            crow_home.display()
        ))
    })?;

    let java = find_java_binary_for(crow_home).ok_or_else(|| {
        DaemonError::JavaNotFound(
            "Could not find JDK 17+ in JAVA_HOME, PATH, or $CROW_HOME/jdk. Run 'crow setup' or install JDK 17+ to run crow-daemon."
                .into(),
        )
    })?;

    let classpath = find_daemon_classpath(crow_home).ok_or_else(|| {
        DaemonError::ClasspathNotFound(format!(
            "Could not locate crow-daemon classpath. Set CROW_DAEMON_CP, install {}/lib/crow-daemon-all.jar, or run 'gradle :crow-build:installDist'.",
            crow_home.display()
        ))
    })?;

    let log_path = discovery::daemon_log_path(crow_home);
    if let Ok(meta) = fs::symlink_metadata(&log_path) {
        if meta.file_type().is_symlink() {
            return Err(DaemonError::SpawnFailed(format!(
                "refusing to write symlinked log file {}",
                log_path.display()
            )));
        }
    }
    let mut log_opts = OpenOptions::new();
    log_opts.create(true).append(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        log_opts.mode(0o600);
        let nofollow = discovery::unix_o_nofollow();
        if nofollow != 0 {
            log_opts.custom_flags(nofollow);
        }
    }
    let stdout_file = log_opts.open(&log_path).map_err(|e| {
        DaemonError::SpawnFailed(format!("failed to open {}: {e}", log_path.display()))
    })?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = stdout_file.set_permissions(fs::Permissions::from_mode(0o600));
    }
    let stderr_file = stdout_file.try_clone().map_err(|e| {
        DaemonError::SpawnFailed(format!("failed to clone log handle: {e}"))
    })?;

    let mem_info = memory_profile::detect_host_memory();
    let mut cmd = Command::new(&java);
    for flag in mem_info.profile.daemon_jvm_flags() {
        cmd.arg(flag);
    }
    cmd.arg("-cp")
        .arg(&classpath)
        .arg(DAEMON_MAIN_CLASS)
        .env("CROW_HOME", crow_home)
        .env("CROW_MEMORY_PROFILE", mem_info.profile.env_value())
        .stdin(Stdio::null())
        .stdout(Stdio::from(stdout_file))
        .stderr(Stdio::from(stderr_file));
    if let Some(limit) = mem_info.limit_bytes {
        cmd.env("CROW_MEMORY_BYTES", limit.to_string());
    }

    // Detach into its own session on Unix so Ctrl-C in a CLI command does not terminate the shared daemon.
    #[cfg(unix)]
    {
        use std::os::unix::process::CommandExt;
        extern "C" {
            fn setsid() -> i32;
        }
        // SAFETY: `setsid()` is async-signal-safe per POSIX and detaches the spawned child.
        unsafe {
            cmd.pre_exec(|| {
                let _ = setsid();
                Ok(())
            });
        }
    }

    let child = cmd
        .spawn()
        .map_err(|e| DaemonError::SpawnFailed(format!("failed to spawn crow-daemon: {e}")))?;

    Ok(child)
}

/// Reads the trailing `max_lines` lines of `<crow_home>/daemon.log` without loading huge logs
/// completely into memory.
pub fn read_log_tail(log_path: &Path, max_lines: usize) -> String {
    read_log_tail_for_project(log_path, max_lines, None)
}

/// Extracts a leading `[<project>] ` tag from a daemon log line, or `None` for global lines.
pub fn parse_project_log_tag(line: &str) -> Option<&str> {
    let rest = line.strip_prefix('[')?;
    let close = rest.find("] ")?;
    let tag = &rest[..close];
    if !tag.is_empty()
        && tag
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-'))
    {
        Some(tag)
    } else {
        None
    }
}

/// Reads the trailing `max_lines` lines of `<crow_home>/daemon.log`, optionally keeping only
/// lines tagged with `[<project_name>] ` plus global (untagged) lines.
pub fn read_log_tail_for_project(
    log_path: &Path,
    max_lines: usize,
    project_name: Option<&str>,
) -> String {
    if max_lines == 0 {
        return String::new();
    }
    let Ok(mut file) = File::open(log_path) else {
        return String::new();
    };
    let Ok(len) = file.metadata().map(|m| m.len()) else {
        return String::new();
    };
    let start_offset = len.saturating_sub(MAX_LOG_TAIL_BYTES);
    if start_offset > 0 && file.seek(SeekFrom::Start(start_offset)).is_err() {
        return String::new();
    }
    let mut buf = Vec::new();
    if file.take(MAX_LOG_TAIL_BYTES).read_to_end(&mut buf).is_err() {
        return String::new();
    }
    let text = String::from_utf8_lossy(&buf);
    // If we sought mid-file, drop the likely partial first line.
    let slice = if start_offset > 0 {
        text.find('\n').map_or(text.as_ref(), |idx| &text[idx + 1..])
    } else {
        text.as_ref()
    };
    let lines: Vec<&str> = match project_name {
        Some(target) => slice
            .lines()
            .filter(|line| match parse_project_log_tag(line) {
                Some(tag) => tag == target,
                None => true,
            })
            .collect(),
        None => slice.lines().collect(),
    };
    let start = lines.len().saturating_sub(max_lines);
    lines[start..].join("\n")
}

/// Runs Crow's stdio Model Context Protocol (MCP) server (`CrowDaemonMain --mcp`) in the foreground,
/// inheriting stdin/stdout/stderr directly for AI coding-agent clients.
pub fn run_mcp_stdio(
    crow_home: &Path,
    project_dir: &str,
    host: &str,
    port: u16,
) -> Result<i32, DaemonError> {
    let java = find_java_binary_for(crow_home).ok_or_else(|| {
        DaemonError::JavaNotFound(
            "Could not find JDK 17+ in JAVA_HOME, PATH, or $CROW_HOME/jdk. Run 'crow setup' or install JDK 17+ to run crow mcp.".into(),
        )
    })?;

    let classpath = find_daemon_classpath(crow_home).ok_or_else(|| {
        DaemonError::ClasspathNotFound(format!(
            "Could not locate crow-daemon classpath. Set CROW_DAEMON_CP, install {}/lib/crow-daemon-all.jar, or run 'gradle :crow-build:installDist'.",
            crow_home.display()
        ))
    })?;

    let status = Command::new(&java)
        .arg("-cp")
        .arg(&classpath)
        .arg(DAEMON_MAIN_CLASS)
        .arg("--mcp")
        .arg("--project")
        .arg(project_dir)
        .arg("--host")
        .arg(host)
        .arg("--port")
        .arg(port.to_string())
        .env("CROW_HOME", crow_home)
        .stdin(Stdio::inherit())
        .stdout(Stdio::inherit())
        .stderr(Stdio::inherit())
        .status()
        .map_err(|e| DaemonError::SpawnFailed(format!("failed to launch crow mcp: {e}")))?;

    Ok(status.code().unwrap_or(1))
}

/// Runs Crow's stdio Language Server Protocol server (`CrowDaemonMain --lsp`) in the foreground,
/// inheriting stdin/stdout/stderr directly for IDEs and editors.
pub fn run_lsp_stdio(
    crow_home: &Path,
    project_dir: &str,
) -> Result<i32, DaemonError> {
    let java = find_java_binary_for(crow_home).ok_or_else(|| {
        DaemonError::JavaNotFound(
            "Could not find JDK 17+ in JAVA_HOME, PATH, or $CROW_HOME/jdk. Run 'crow setup' or install JDK 17+ to run crow lsp.".into(),
        )
    })?;

    let classpath = find_daemon_classpath(crow_home).ok_or_else(|| {
        DaemonError::ClasspathNotFound(format!(
            "Could not locate crow-daemon classpath. Set CROW_DAEMON_CP, install {}/lib/crow-daemon-all.jar, or run 'gradle :crow-build:installDist'.",
            crow_home.display()
        ))
    })?;

    let status = Command::new(&java)
        .arg("-cp")
        .arg(&classpath)
        .arg(DAEMON_MAIN_CLASS)
        .arg("--lsp")
        .arg("--project")
        .arg(project_dir)
        .env("CROW_HOME", crow_home)
        .stdin(Stdio::inherit())
        .stdout(Stdio::inherit())
        .stderr(Stdio::inherit())
        .status()
        .map_err(|e| DaemonError::SpawnFailed(format!("failed to launch crow lsp: {e}")))?;

    Ok(status.code().unwrap_or(1))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::SystemTime;

    #[test]
    fn a_daemon_older_than_its_installed_jars_is_outdated() {
        let home = env::temp_dir().join(format!("crow-outdated-{}", std::process::id()));
        let lib = home.join("lib");
        fs::create_dir_all(&lib).unwrap();
        let json = home.join("daemon.json");
        let jar = lib.join("crow-build.jar");
        fs::write(&json, "{}").unwrap();
        fs::write(&jar, "jar").unwrap();
        let now = SystemTime::now();
        let set = |p: &Path, t: SystemTime| fs::File::options().write(true).open(p).unwrap().set_modified(t).unwrap();

        set(&jar, now - Duration::from_secs(60));
        set(&json, now);
        assert!(!daemon_is_outdated(&home, &json), "jars installed before the daemon started");

        set(&jar, now + Duration::from_secs(60));
        assert!(daemon_is_outdated(&home, &json), "a jar replaced after the daemon started");

        assert!(!daemon_is_outdated(&home, &home.join("missing.json")), "no daemon.json: nothing to compare");
        let _ = fs::remove_dir_all(&home);
    }

    #[test]
    fn finds_daemon_jars_next_to_binary_when_crow_home_has_no_lib() {
        let base = env::temp_dir().join(format!("crow-sibling-lib-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let empty_home = base.join("home");
        let prefix = base.join("install");
        let bin = prefix.join("bin");
        let lib = prefix.join("lib");
        fs::create_dir_all(&empty_home).unwrap();
        fs::create_dir_all(&bin).unwrap();
        fs::create_dir_all(&lib).unwrap();
        let exe = bin.join("crow");
        fs::write(&exe, "bin").unwrap();

        // A sibling lib without crow-build*.jar must be ignored (e.g. /usr/local/lib).
        fs::write(lib.join("unrelated.jar"), "jar").unwrap();
        assert_eq!(
            find_daemon_classpath_with_exe(&empty_home, Some(&exe)),
            None,
            "unrelated sibling lib must not be picked up"
        );

        // Once crow-build*.jar is present, the release-archive sibling lib is discovered.
        let crow_jar = lib.join("crow-build-0.1.0.jar");
        fs::write(&crow_jar, "jar").unwrap();
        let cp = find_daemon_classpath_with_exe(&empty_home, Some(&exe))
            .expect("should discover sibling release lib");
        assert!(cp.contains("crow-build-0.1.0.jar"), "unexpected cp: {cp}");

        let _ = fs::remove_dir_all(&base);
    }
}
