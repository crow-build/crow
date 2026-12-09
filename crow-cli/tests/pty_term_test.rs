//! PTY signal/terminal-restoration integration tests driven by `python3 -c 'import pty'`
//! (`docs/proposal/CLI.md`).

#[cfg(unix)]
mod pty_tests {
    use std::fs;
    use std::io::Read;
    use std::os::unix::net::UnixListener;
    use std::path::PathBuf;
    use std::process::{Command, Stdio};
    use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
    use std::sync::Arc;
    use std::thread;
    use std::time::{Duration, Instant};

    use crow_cli::json::JsonObjectBuilder;
    use crow_cli::protocol::{self, Frame, CHANNEL_HELLO, CHANNEL_RPC, PROTOCOL_VERSION};

    static SEQ: AtomicU64 = AtomicU64::new(1);
    const HARD_TEST_TIMEOUT: Duration = Duration::from_secs(25);

    fn temp_dir(tag: &str) -> PathBuf {
        let n = SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = PathBuf::from(format!("/tmp/crow-pty-{tag}-{}-{n}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn run_python_with_timeout(
        label: &str,
        script: &str,
        args: &[&str],
        timeout: Duration,
    ) -> Result<(String, String), String> {
        let mut cmd = {
            // A PTY test drives the interactive CLI: CI markers (GitHub sets CI=true) would
            // rightly turn prompts and spinners off.
            let mut c = Command::new("python3");
            for v in [
                "CI",
                "GITHUB_ACTIONS",
                "GITLAB_CI",
                "BUILDKITE",
                "TF_BUILD",
                "JENKINS_URL",
            ] {
                c.env_remove(v);
            }
            c
        };
        cmd.arg("-c").arg(script);
        for a in args {
            cmd.arg(a);
        }
        cmd.stdout(Stdio::piped()).stderr(Stdio::piped());
        let mut child = cmd
            .spawn()
            .map_err(|e| format!("{label}: failed to spawn python3: {e}"))?;

        let mut stdout_pipe = child.stdout.take().unwrap();
        let mut stderr_pipe = child.stderr.take().unwrap();
        let out_t = thread::spawn(move || {
            let mut s = String::new();
            let _ = stdout_pipe.read_to_string(&mut s);
            s
        });
        let err_t = thread::spawn(move || {
            let mut s = String::new();
            let _ = stderr_pipe.read_to_string(&mut s);
            s
        });

        let deadline = Instant::now() + timeout;
        let status = loop {
            match child.try_wait() {
                Ok(Some(st)) => break Some(st),
                Ok(None) => {
                    if Instant::now() >= deadline {
                        let _ = child.kill();
                        let _ = child.wait();
                        break None;
                    }
                    thread::sleep(Duration::from_millis(25));
                }
                Err(e) => {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(format!("{label}: wait failed: {e}"));
                }
            }
        };

        let stdout = out_t.join().unwrap_or_default();
        let stderr = err_t.join().unwrap_or_default();
        match status {
            Some(st) if st.success() => Ok((stdout, stderr)),
            Some(st) => Err(format!(
                "{label} exited with {st}\nstdout:\n{stdout}\nstderr:\n{stderr}"
            )),
            None => Err(format!(
                "{label} timed out after {timeout:?} and was killed\nstdout:\n{stdout}\nstderr:\n{stderr}"
            )),
        }
    }

    /// Ignored helper invoked inside a real Python PTY by
    /// [`pty_raw_mode_restored_on_sigtstp_sigcont_sigint_sigterm_and_panic`].
    #[test]
    #[ignore]
    fn pty_raw_mode_helper() {
        let _guard = crow_cli::term::init();
        let _raw = crow_cli::term::enter_raw_mode().expect("enter_raw_mode inside PTY");
        let _cursor = crow_cli::term::hide_cursor_fd(2);

        eprintln!("RAW_READY");

        if std::env::var("CROW_PTY_MODE").as_deref() == Ok("panic") {
            panic!("intentional panic to verify terminal restoration hook");
        }

        // Poll with a short timeout so SIGINT wakes us promptly regardless of thread delivery.
        #[repr(C)]
        struct PollFd {
            fd: i32,
            events: i16,
            revents: i16,
        }
        extern "C" {
            fn poll(fds: *mut PollFd, nfds: u32, timeout: i32) -> i32;
        }
        let mut buf = [0u8; 16];
        let mut stdin = std::io::stdin();
        loop {
            if crow_cli::term::is_interrupted() {
                break;
            }
            let mut pfd = PollFd {
                fd: 0,
                events: 0x0001,
                revents: 0,
            };
            let rc = unsafe { poll(&mut pfd, 1, 25) };
            if rc > 0 {
                match stdin.read(&mut buf) {
                    Ok(0) => break,
                    Ok(_) => {}
                    Err(e) if e.kind() == std::io::ErrorKind::Interrupted => {
                        if crow_cli::term::is_interrupted() {
                            break;
                        }
                    }
                    Err(_) => break,
                }
            }
        }

        // Explicitly drop guards before reporting exit code 130 (mirroring `main() -> ExitCode`).
        drop(_cursor);
        drop(_raw);
        drop(_guard);
        if crow_cli::term::is_interrupted() {
            std::process::exit(crow_cli::term::EXIT_INTERRUPTED);
        }
    }

    #[test]
    fn pty_sigint_and_sigtstp_on_real_crow_command_restore_terminal_and_exit_130() {
        let dir = temp_dir("crow-build");
        let sock_path = dir.join("d.sock");
        let token = "a".repeat(64);
        let listener = UnixListener::bind(&sock_path).unwrap();
        listener.set_nonblocking(true).unwrap();

        let daemon_doc = JsonObjectBuilder::new()
            .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
            .str_field("transport", "unix")
            .str_field("endpoint", sock_path.to_string_lossy())
            .str_field("token", &token)
            .int_field("pid", i64::from(std::process::id()))
            .build();
        fs::write(dir.join("daemon.json"), daemon_doc.to_json_string()).unwrap();

        let stop_server = Arc::new(AtomicBool::new(false));
        let stop_clone = Arc::clone(&stop_server);

        // Mock daemon accepts HELLO + build/android (and optional build/cancel), emits one
        // build/progress event (activating ProgressLine and hiding cursor), then exits once
        // the client disconnects or the test finishes.
        let server = thread::spawn(move || {
            while !stop_clone.load(Ordering::SeqCst) {
                match listener.accept() {
                    Ok((mut conn, _)) => {
                        let _ = conn.set_nonblocking(false);
                        let _ = conn.set_read_timeout(Some(Duration::from_secs(3)));
                        let _ = conn.set_write_timeout(Some(Duration::from_secs(3)));
                        let Ok(_) = protocol::read_frame(&mut conn) else {
                            continue;
                        };
                        let _ = protocol::write_frame(
                            &mut conn,
                            &Frame {
                                channel_kind: CHANNEL_HELLO,
                                stream_id: 0,
                                payload: PROTOCOL_VERSION.to_be_bytes().to_vec(),
                            },
                        );
                        let Ok(req) = protocol::read_frame(&mut conn) else {
                            continue;
                        };
                        if std::str::from_utf8(&req.payload)
                            .map(|s| s.contains("build/cancel"))
                            .unwrap_or(false)
                        {
                            let resp = JsonObjectBuilder::new()
                                .str_field("jsonrpc", "2.0")
                                .int_field("id", 1)
                                .field(
                                    "result",
                                    JsonObjectBuilder::new()
                                        .bool_field("ok", true)
                                        .bool_field("cancelled", true)
                                        .build(),
                                )
                                .build();
                            let _ = protocol::write_frame(
                                &mut conn,
                                &Frame {
                                    channel_kind: CHANNEL_RPC,
                                    stream_id: req.stream_id,
                                    payload: resp.to_json_string().into_bytes(),
                                },
                            );
                            continue;
                        }
                        let progress = JsonObjectBuilder::new()
                            .str_field("jsonrpc", "2.0")
                            .str_field("method", "build/progress")
                            .field(
                                "params",
                                JsonObjectBuilder::new()
                                    .str_field("phase", "compile")
                                    .str_field("message", "Compiling Kotlin sources")
                                    .int_field("percent", 42)
                                    .build(),
                            )
                            .build();
                        let _ = protocol::write_frame(
                            &mut conn,
                            &Frame {
                                channel_kind: CHANNEL_RPC,
                                stream_id: 1,
                                payload: progress.to_json_string().into_bytes(),
                            },
                        );
                        // Hold connection open until the CLI drops it on SIGINT or test stops.
                        let _ = conn.set_read_timeout(Some(Duration::from_millis(200)));
                        let mut drain = [0u8; 64];
                        let drain_deadline = Instant::now() + Duration::from_secs(10);
                        while !stop_clone.load(Ordering::SeqCst) && Instant::now() < drain_deadline
                        {
                            match conn.read(&mut drain) {
                                Ok(0) => break,
                                Ok(_) => {}
                                Err(e)
                                    if e.kind() == std::io::ErrorKind::WouldBlock
                                        || e.kind() == std::io::ErrorKind::TimedOut => {}
                                Err(_) => break,
                            }
                        }
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(15));
                    }
                    Err(_) => break,
                }
            }
        });

        let crow_bin = env!("CARGO_BIN_EXE_crow");
        let py = r#"
import os, pty, select, signal, subprocess, sys, termios, time

crow_bin, crow_home = sys.argv[1], sys.argv[2]
stage = "init"
active_proc = None

def on_alarm(signum, frame):
    if active_proc is not None and active_proc.poll() is None:
        try:
            os.kill(active_proc.pid, signal.SIGKILL)
        except OSError:
            pass
    sys.stderr.write(f"WATCHDOG TIMEOUT at stage: {stage}\n")
    sys.exit(99)

signal.signal(signal.SIGALRM, on_alarm)
signal.alarm(18)

master, slave = pty.openpty()
orig_attrs = termios.tcgetattr(slave)

env = os.environ.copy()
env["CROW_HOME"] = crow_home
env["LANG"] = "en_US.UTF-8"
env["TERM"] = "xterm-256color"
env.pop("NO_COLOR", None)
env.pop("CI", None)

proc = subprocess.Popen(
    [crow_bin, "build"],
    stdin=slave,
    stdout=slave,
    stderr=slave,
    env=env,
    close_fds=True,
    process_group=0,
)
active_proc = proc

def read_until(marker, timeout=5.0):
    buf = b""
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        r, _, _ = select.select([master], [], [], 0.05)
        if r:
            try:
                chunk = os.read(master, 4096)
                if not chunk:
                    break
                buf += chunk
                if marker in buf:
                    return buf
            except OSError:
                break
    return buf

def wait_stopped(pid, timeout=5.0):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        wpid, st = os.waitpid(pid, os.WUNTRACED | os.WNOHANG)
        if wpid == pid:
            return st
        time.sleep(0.02)
    raise AssertionError(f"process {pid} did not stop on SIGTSTP within {timeout}s")

try:
    stage = "wait_progress"
    # 1. Wait until ProgressLine has hidden cursor and drawn progress.
    out1 = read_until(b"Compiling Kotlin sources", timeout=5.0)
    assert b"\x1b[?25l" in out1, f"expected cursor hide sequence, got {out1!r}"

    stage = "sigtstp"
    # 2. Send SIGTSTP -> child must restore cursor and stop (WIFSTOPPED).
    os.kill(proc.pid, signal.SIGTSTP)
    st_stop = wait_stopped(proc.pid, timeout=5.0)
    assert os.WIFSTOPPED(st_stop), f"expected child to stop on SIGTSTP, status={st_stop}"
    out_stop = read_until(b"\x1b[?25h", timeout=2.0)
    assert b"\x1b[?25h" in out_stop, f"cursor not restored on SIGTSTP: {out_stop!r}"
    assert termios.tcgetattr(slave) == orig_attrs, "termios altered after SIGTSTP"

    stage = "sigcont"
    # 3. Send SIGCONT -> child resumes and re-hides cursor.
    os.kill(proc.pid, signal.SIGCONT)
    out_cont = read_until(b"\x1b[?25l", timeout=2.0)
    assert b"\x1b[?25l" in out_cont, f"cursor not re-hidden on SIGCONT: {out_cont!r}"

    stage = "sigint"
    # 4. Send SIGINT -> child must restore cursor, print Cancelled, and exit 130.
    os.kill(proc.pid, signal.SIGINT)
    out_int = read_until(b"Cancelled", timeout=5.0)
    rc = proc.wait(timeout=5.0)
    out_int += read_until(b"\x1b[?25h", timeout=0.3)

    final_attrs = termios.tcgetattr(slave)
    assert rc == 130, f"expected exit code 130, got {rc} (output={out_int!r})"
    assert b"\x1b[?25h" in out_int, f"cursor not restored on SIGINT: {out_int!r}"
    assert b"Cancelled" in out_int, f"missing Cancelled notice: {out_int!r}"
    assert final_attrs == orig_attrs, f"termios not restored on exit: {final_attrs} != {orig_attrs}"
finally:
    if proc.poll() is None:
        try:
            os.kill(proc.pid, signal.SIGKILL)
            proc.wait(timeout=2.0)
        except OSError:
            pass
    os.close(master)
    os.close(slave)
"#;

        let res = run_python_with_timeout(
            "pty_sigint_and_sigtstp_on_real_crow_command",
            py,
            &[crow_bin, &dir.to_string_lossy()],
            HARD_TEST_TIMEOUT,
        );
        stop_server.store(true, Ordering::SeqCst);
        let _ = server.join();
        let _ = fs::remove_dir_all(&dir);

        if let Err(msg) = res {
            panic!("PTY crow build test failed:\n{msg}");
        }
    }

    #[test]
    fn pty_raw_mode_restored_on_sigtstp_sigcont_sigint_sigterm_and_panic() {
        let self_exe = std::env::current_exe().unwrap();
        let py = r#"
import os, pty, select, signal, subprocess, sys, termios, time

exe = sys.argv[1]
stage = "init"
active_proc = None

def on_alarm(signum, frame):
    if active_proc is not None and active_proc.poll() is None:
        try:
            os.kill(active_proc.pid, signal.SIGKILL)
        except OSError:
            pass
    sys.stderr.write(f"WATCHDOG TIMEOUT at stage: {stage}\n")
    sys.exit(99)

signal.signal(signal.SIGALRM, on_alarm)
signal.alarm(18)

def read_until(fd, marker, timeout=5.0):
    buf = b""
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        r, _, _ = select.select([fd], [], [], 0.05)
        if r:
            try:
                chunk = os.read(fd, 4096)
                if not chunk:
                    break
                buf += chunk
                if marker in buf:
                    return buf
            except OSError:
                break
    return buf

def wait_stopped(pid, timeout=5.0):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        wpid, st = os.waitpid(pid, os.WUNTRACED | os.WNOHANG)
        if wpid == pid:
            return st
        time.sleep(0.02)
    raise AssertionError(f"process {pid} did not stop on SIGTSTP within {timeout}s")

def assert_termios_restored(actual, expected, label):
    # Mask macOS kernel-internal transient PENDIN (0x20000000) state bit on c_lflag.
    pendin = getattr(termios, "PENDIN", 0x20000000)
    assert actual[0] == expected[0], f"{label}: c_iflag mismatch {actual[0]} != {expected[0]}"
    assert actual[1] == expected[1], f"{label}: c_oflag mismatch {actual[1]} != {expected[1]}"
    assert actual[2] == expected[2], f"{label}: c_cflag mismatch {actual[2]} != {expected[2]}"
    assert (actual[3] & ~pendin) == (expected[3] & ~pendin), (
        f"{label}: c_lflag mismatch {actual[3]:#x} != {expected[3]:#x}"
    )
    assert actual[6] == expected[6], f"{label}: c_cc mismatch {actual[6]} != {expected[6]}"

def spawn_helper(mode=None):
    global active_proc
    master, slave = pty.openpty()
    orig = termios.tcgetattr(slave)
    env = os.environ.copy()
    env["TERM"] = "xterm-256color"
    if mode:
        env["CROW_PTY_MODE"] = mode
    else:
        env.pop("CROW_PTY_MODE", None)
    proc = subprocess.Popen(
        [exe, "--exact", "pty_tests::pty_raw_mode_helper", "--ignored", "--nocapture", "--test-threads=1"],
        stdin=slave,
        stdout=slave,
        stderr=slave,
        env=env,
        close_fds=True,
        process_group=0,
    )
    active_proc = proc
    return proc, master, slave, orig

# --- Scenario A: raw mode -> SIGTSTP (restored) -> SIGCONT (re-entered) -> SIGINT (restored, exit 130) ---
stage = "scenarioA:spawn"
proc, master, slave, orig = spawn_helper()
try:
    out1 = read_until(master, b"RAW_READY", timeout=5.0)
    assert b"RAW_READY" in out1, f"helper never reached RAW_READY: {out1!r}"
    raw_attrs = termios.tcgetattr(slave)
    assert (raw_attrs[3] & termios.ICANON) == 0, "ICANON should be cleared in raw mode"
    assert (raw_attrs[3] & termios.ECHO) == 0, "ECHO should be cleared in raw mode"
    assert b"\x1b[?25l" in out1, "cursor should be hidden in helper"

    stage = "scenarioA:sigtstp"
    os.kill(proc.pid, signal.SIGTSTP)
    st_stop = wait_stopped(proc.pid, timeout=5.0)
    assert os.WIFSTOPPED(st_stop), f"expected WIFSTOPPED on SIGTSTP, got {st_stop}"
    out_stop = read_until(master, b"\x1b[?25h", timeout=2.0)
    assert b"\x1b[?25h" in out_stop, f"cursor not restored on SIGTSTP: {out_stop!r}"
    assert_termios_restored(termios.tcgetattr(slave), orig, "SIGTSTP")

    stage = "scenarioA:sigcont"
    os.kill(proc.pid, signal.SIGCONT)
    out_cont = read_until(master, b"\x1b[?25l", timeout=2.0)
    assert b"\x1b[?25l" in out_cont, f"cursor not re-hidden on SIGCONT: {out_cont!r}"
    resumed_attrs = termios.tcgetattr(slave)
    assert (resumed_attrs[3] & termios.ICANON) == 0, "raw mode not re-entered on SIGCONT"
    assert (resumed_attrs[3] & termios.ECHO) == 0, "raw mode ECHO not re-cleared on SIGCONT"

    stage = "scenarioA:sigint"
    os.kill(proc.pid, signal.SIGINT)
    rc = proc.wait(timeout=5.0)
    out_int = read_until(master, b"\x1b[?25h", timeout=1.0)
    assert rc == 130, f"expected exit 130 on SIGINT, got {rc}"
    assert b"\x1b[?25h" in out_int, f"cursor not restored on SIGINT: {out_int!r}"
    assert_termios_restored(termios.tcgetattr(slave), orig, "SIGINT")
finally:
    if proc.poll() is None:
        try:
            os.kill(proc.pid, signal.SIGKILL)
            proc.wait(timeout=2.0)
        except OSError:
            pass
    os.close(master)
    os.close(slave)

# --- Scenario B: SIGTERM restores termios and cursor ---
stage = "scenarioB:sigterm"
proc, master, slave, orig = spawn_helper()
try:
    out2 = read_until(master, b"RAW_READY", timeout=5.0)
    assert b"RAW_READY" in out2
    os.kill(proc.pid, signal.SIGTERM)
    rc_term = proc.wait(timeout=5.0)
    out_term = read_until(master, b"\x1b[?25h", timeout=1.0)
    assert rc_term == -signal.SIGTERM, f"expected -SIGTERM, got {rc_term}"
    assert b"\x1b[?25h" in out_term, f"cursor not restored on SIGTERM: {out_term!r}"
    assert_termios_restored(termios.tcgetattr(slave), orig, "SIGTERM")
finally:
    if proc.poll() is None:
        try:
            os.kill(proc.pid, signal.SIGKILL)
            proc.wait(timeout=2.0)
        except OSError:
            pass
    os.close(master)
    os.close(slave)

# --- Scenario C: Panic hook restores termios and cursor ---
stage = "scenarioC:panic"
proc, master, slave, orig = spawn_helper(mode="panic")
try:
    rc_panic = proc.wait(timeout=5.0)
    out_panic = read_until(master, b"\x1b[?25h", timeout=1.0)
    assert rc_panic != 0, "panic mode must exit non-zero"
    assert b"\x1b[?25h" in out_panic, f"cursor not restored on panic: {out_panic!r}"
    assert_termios_restored(termios.tcgetattr(slave), orig, "panic")
finally:
    if proc.poll() is None:
        try:
            os.kill(proc.pid, signal.SIGKILL)
            proc.wait(timeout=2.0)
        except OSError:
            pass
    os.close(master)
    os.close(slave)
"#;

        if let Err(msg) = run_python_with_timeout(
            "pty_raw_mode_restore",
            py,
            &[&self_exe.to_string_lossy()],
            HARD_TEST_TIMEOUT,
        ) {
            panic!("PTY raw-mode restore test failed:\n{msg}");
        }
    }
}
