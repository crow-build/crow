//! Slice 3 ("Interaction") snapshot, table, device-preflight, and real-PTY integration tests
//! (`docs/proposal/CLI.md`).

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use crow_cli::cli;
use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
use crow_cli::prompt::{
    parse_keys, read_key, render_confirm_prompt, render_multiselect_prompt, render_select_prompt,
    render_text_prompt, ByteRead, Key, PromptState, ScriptedInput, SelectOption,
};
use crow_cli::protocol::{self, Frame, CHANNEL_HELLO, CHANNEL_RPC, PROTOCOL_VERSION};
use crow_cli::style::{strip_ansi, visible_width};
use crow_cli::term::{TermCaps, TermProfile, EXIT_FAILED, EXIT_USAGE};

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(tag: &str) -> PathBuf {
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = PathBuf::from(format!("/tmp/crow-slice3-{tag}-{}-{n}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn setup_fake_project_with_adb(root: &Path, with_manifest: bool, adb_output: &str) -> PathBuf {
    let proj = root.join("proj");
    fs::create_dir_all(&proj).unwrap();
    if with_manifest {
        fs::write(proj.join("crow.jsonc"), "{\n  \"name\": \"demo\"\n}\n").unwrap();
    }
    let sdk = root.join("sdk");
    let adb = sdk.join("platform-tools/adb");
    fs::create_dir_all(adb.parent().unwrap()).unwrap();
    fs::write(&adb, format!("#!/bin/sh\ncat <<'EOF'\n{adb_output}\nEOF\n")).unwrap();
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(&adb, fs::Permissions::from_mode(0o755)).unwrap();
    }
    fs::write(
        proj.join("local.properties"),
        format!("sdk.dir={}\n", sdk.display()),
    )
    .unwrap();
    proj
}

// ---------------------------------------------------------------------------
// 1. Pure snapshot tests for prompt primitives over fake TermProfile
// ---------------------------------------------------------------------------

#[test]
fn snapshot_all_prompt_primitives_across_rich_plain_ascii_and_narrow() {
    let plain = TermProfile::plain(80);
    let rich = TermProfile::rich(80);
    let ascii = TermProfile::ascii(80);
    let narrow = TermProfile::plain(28);

    let text_active = render_text_prompt(
        "App name",
        "",
        Some("my-app"),
        None,
        PromptState::Active,
        plain,
    );
    assert_eq!(
        text_active,
        "◆  App name\n│  my-app\n└  Enter to submit · Esc to cancel"
    );
    let text_err = render_text_prompt(
        "App name",
        "123",
        None,
        Some("Must start with a letter"),
        PromptState::Active,
        plain,
    );
    assert_eq!(text_err, "◆  App name\n│  123\n└  Must start with a letter");
    let text_cancelled =
        render_text_prompt("App name", "123", None, None, PromptState::Cancelled, plain);
    assert_eq!(text_cancelled, "✗  App name\n│  Cancelled");

    let devices = vec![
        SelectOption::new("emulator-5554", "emulator-5554").with_hint("Pixel 8"),
        SelectOption::new("emulator-5556", "emulator-5556").with_hint("Pixel 7"),
        SelectOption::new("R5CT999", "R5CT999").with_disabled("unauthorized"),
        SelectOption::new("192.168.1.9:5555", "192.168.1.9:5555").with_disabled("offline"),
    ];
    let sel_plain = render_select_prompt(
        "Select a target device",
        &devices,
        0,
        PromptState::Active,
        plain,
    );
    let sel_rich = render_select_prompt(
        "Select a target device",
        &devices,
        0,
        PromptState::Active,
        rich,
    );
    assert_eq!(strip_ansi(&sel_rich), sel_plain);
    assert!(
        sel_plain.contains("● emulator-5554  Pixel 8"),
        "{sel_plain}"
    );
    assert!(
        sel_plain.contains("○ emulator-5556  Pixel 7"),
        "{sel_plain}"
    );
    assert!(
        sel_plain.contains("- R5CT999  (unauthorized)"),
        "{sel_plain}"
    );
    assert!(
        sel_plain.contains("- 192.168.1.9:5555  (offline)"),
        "{sel_plain}"
    );

    let sel_ascii = render_select_prompt(
        "Select a target device",
        &devices,
        0,
        PromptState::Active,
        ascii,
    );
    assert!(
        sel_ascii.contains("*  Select a target device"),
        "{sel_ascii}"
    );
    assert!(
        sel_ascii.contains("|  > emulator-5554  Pixel 8"),
        "{sel_ascii}"
    );
    assert!(sel_ascii.contains("+  Up/Down to move"), "{sel_ascii}");

    let features = vec![
        SelectOption::new("routes", "File-based routing").with_hint("crow-router"),
        SelectOption::new("inject", "Dependency injection").with_hint("crow-inject"),
    ];
    let multi_plain = render_multiselect_prompt(
        "Features",
        &features,
        1,
        &[true, false],
        None,
        PromptState::Active,
        plain,
    );
    let multi_rich = render_multiselect_prompt(
        "Features",
        &features,
        1,
        &[true, false],
        None,
        PromptState::Active,
        rich,
    );
    assert_eq!(strip_ansi(&multi_rich), multi_plain);
    assert!(
        multi_plain.contains("│    ◼ File-based routing  crow-router"),
        "{multi_plain}"
    );
    assert!(
        multi_plain.contains("│  › ◻ Dependency injection  crow-inject"),
        "{multi_plain}"
    );

    let multi_done = render_multiselect_prompt(
        "Features",
        &features,
        0,
        &[true, true],
        None,
        PromptState::Submitted,
        plain,
    );
    assert_eq!(
        multi_done,
        "◇  Features\n│  File-based routing, Dependency injection"
    );

    let conf_plain = render_confirm_prompt("Install skills?", false, PromptState::Active, plain);
    let conf_rich = render_confirm_prompt("Install skills?", false, PromptState::Active, rich);
    assert_eq!(strip_ansi(&conf_rich), conf_plain);
    assert!(conf_plain.contains("○ Yes  /  ● No"), "{conf_plain}");

    // Every line on a narrow terminal fits strictly within width - 1 (no wrap mid-redraw).
    for block in [
        render_text_prompt(
            "Long prompt title",
            "long-value-text",
            None,
            None,
            PromptState::Active,
            narrow,
        ),
        render_select_prompt(
            "Select a target device",
            &devices,
            0,
            PromptState::Active,
            narrow,
        ),
        render_multiselect_prompt(
            "Features",
            &features,
            0,
            &[true, false],
            None,
            PromptState::Active,
            narrow,
        ),
        render_confirm_prompt("Proceed with upgrade?", true, PromptState::Active, narrow),
    ] {
        for line in block.lines() {
            assert!(
                visible_width(line) < narrow.width,
                "line exceeded narrow width {}: {line:?}",
                narrow.width
            );
        }
    }
}

// ---------------------------------------------------------------------------
// 2. Table tests for raw-byte key reader
// ---------------------------------------------------------------------------

#[test]
fn table_key_reader_decodes_all_sequences_and_swallows_garbage() {
    let cases: &[(&str, &[u8], Vec<Key>)] = &[
        (
            "csi up/down/right/left",
            b"\x1b[A\x1b[B\x1b[C\x1b[D",
            vec![Key::Up, Key::Down, Key::Right, Key::Left],
        ),
        (
            "ss3 up/down/right/left",
            b"\x1bOA\x1bOB\x1bOC\x1bOD",
            vec![Key::Up, Key::Down, Key::Right, Key::Left],
        ),
        (
            "ctrl-modified arrow",
            b"\x1b[1;5A\x1b[1;5B",
            vec![Key::Up, Key::Down],
        ),
        (
            "enter/space/backspace",
            b"\r\n \x7f\x08",
            vec![
                Key::Enter,
                Key::Enter,
                Key::Space,
                Key::Backspace,
                Key::Backspace,
            ],
        ),
        ("ctrl-c and esc", b"\x03\x1b", vec![Key::CtrlC, Key::Esc]),
        (
            "bracketed paste",
            b"\x1b[200~pixel-8\x1b[201~",
            vec![Key::Paste("pixel-8".into())],
        ),
        (
            "sgr mouse & pgup ignored",
            b"\x1b[<64;12;3M\x1b[5~x",
            vec![Key::Unknown, Key::Unknown, Key::Char('x')],
        ),
        (
            "utf8 chars",
            "αβ".as_bytes(),
            vec![Key::Char('α'), Key::Char('β')],
        ),
    ];
    for (name, bytes, expected) in cases {
        assert_eq!(parse_keys(bytes), *expected, "case '{name}'");
    }

    // Timeout disambiguates bare Esc from following literal '['.
    let mut input = ScriptedInput::from_events(vec![
        ByteRead::Byte(0x1b),
        ByteRead::Timeout,
        ByteRead::Byte(b'['),
        ByteRead::Byte(b'A'),
    ]);
    assert_eq!(read_key(&mut input).unwrap(), Key::Esc);
    assert_eq!(read_key(&mut input).unwrap(), Key::Char('['));
    assert_eq!(read_key(&mut input).unwrap(), Key::Char('A'));
}

// ---------------------------------------------------------------------------
// 3. Non-interactive device preflight tests for `crow run` & `crow dev`
// ---------------------------------------------------------------------------

#[test]
fn non_interactive_run_and_dev_preflight_errors_and_json_contract() {
    let base = temp_dir("preflight-cli");
    let crow_home = base.join("home");
    fs::create_dir_all(&crow_home).unwrap();

    // 1. No manifest -> fail fast (exit 1, kind=no_manifest) for BOTH `run` and `dev`.
    let no_manifest_proj = setup_fake_project_with_adb(
        &base.join("nom"),
        false,
        "List of devices attached\nemulator-5554\tdevice",
    );
    for argv in [&["dev"][..], &["run"][..], &["dev", "--json"][..]] {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let parsed = cli::parse_args(argv).unwrap();
        let code = crow_cli::execute(parsed, &crow_home, &no_manifest_proj, &mut out, &mut err);
        assert_eq!(code, EXIT_FAILED, "argv={argv:?}");
        if argv.contains(&"--json") {
            let v = json::parse(String::from_utf8(out).unwrap().trim()).unwrap();
            assert_eq!(v.get("ok").and_then(JsonValue::as_bool), Some(false));
            assert_eq!(
                v.get("error")
                    .and_then(|e| e.get("kind"))
                    .and_then(JsonValue::as_str),
                Some("no_manifest")
            );
        } else {
            assert!(String::from_utf8(err).unwrap().contains("No crow.jsonc"));
        }
    }

    // 2. Zero devices -> exit 1 with how to connect.
    let zero_proj =
        setup_fake_project_with_adb(&base.join("zero"), true, "List of devices attached");
    {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let parsed = cli::parse_args(&["run"]).unwrap();
        let code = crow_cli::execute(parsed, &crow_home, &zero_proj, &mut out, &mut err);
        assert_eq!(code, EXIT_FAILED);
        let stderr = String::from_utf8(err).unwrap();
        assert!(stderr.contains("No Android devices"), "{stderr}");
        assert!(stderr.contains("emulator"), "{stderr}");
    }

    // 3. Only unauthorized/offline devices -> exit 1 showing their exact states.
    let unready_proj = setup_fake_project_with_adb(
        &base.join("unready"),
        true,
        "List of devices attached\nR5CT123\tunauthorized\n192.168.1.5:5555\toffline",
    );
    {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let parsed = cli::parse_args(&["dev"]).unwrap();
        let code = crow_cli::execute(parsed, &crow_home, &unready_proj, &mut out, &mut err);
        assert_eq!(code, EXIT_FAILED);
        let stderr = String::from_utf8(err).unwrap();
        assert!(stderr.contains("R5CT123 (unauthorized)"), "{stderr}");
        assert!(stderr.contains("192.168.1.5:5555 (offline)"), "{stderr}");
    }

    // 4. Multiple ready devices in non-interactive mode (piped, --yes, --json, CI) -> exit 2 naming `--device <serial>`.
    let multi_proj = setup_fake_project_with_adb(
        &base.join("multi"),
        true,
        "List of devices attached\nemulator-5554\tdevice model:Pixel_8\nemulator-5556\tdevice model:Pixel_7\nR5CT999\tunauthorized",
    );
    for argv in [
        &["run"][..],
        &["dev"][..],
        &["run", "--yes"][..],
        &["run", "--json"][..],
    ] {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let parsed = cli::parse_args(argv).unwrap();
        let mut caps = TermCaps::non_interactive_plain(parsed.globals.json);
        caps.yes = parsed.globals.yes;
        let code =
            crow_cli::execute_with_caps(parsed, &crow_home, &multi_proj, &caps, &mut out, &mut err);
        assert_eq!(code, EXIT_USAGE, "expected exit 2 for {argv:?}");
        if argv.contains(&"--json") {
            let v = json::parse(String::from_utf8(out).unwrap().trim()).unwrap();
            assert_eq!(v.get("ok").and_then(JsonValue::as_bool), Some(false));
            assert_eq!(
                v.get("error")
                    .and_then(|e| e.get("kind"))
                    .and_then(JsonValue::as_str),
                Some("usage")
            );
            assert!(v
                .get("error")
                .and_then(|e| e.get("message"))
                .and_then(JsonValue::as_str)
                .unwrap_or("")
                .contains("--device <serial>"));
        } else {
            let stderr = String::from_utf8(err).unwrap();
            assert!(stderr.contains("--device <serial>"), "{stderr}");
            assert!(stderr.contains("emulator-5554"), "{stderr}");
            assert!(stderr.contains("emulator-5556"), "{stderr}");
            assert!(stderr.contains("R5CT999 (unauthorized)"), "{stderr}");
        }
    }

    // 5. Unknown `-s` lists connected serials (exit 1).
    {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let parsed = cli::parse_args(&["run", "-s", "unknown-42"]).unwrap();
        let code = crow_cli::execute(parsed, &crow_home, &multi_proj, &mut out, &mut err);
        assert_eq!(code, EXIT_FAILED);
        let stderr = String::from_utf8(err).unwrap();
        assert!(stderr.contains("unknown-42"), "{stderr}");
        assert!(stderr.contains("emulator-5554"), "{stderr}");
        assert!(stderr.contains("emulator-5556"), "{stderr}");
        assert!(stderr.contains("R5CT999 (unauthorized)"), "{stderr}");
    }

    let _ = fs::remove_dir_all(&base);
}

// ---------------------------------------------------------------------------
// 4. Real PTY integration tests (`python3 -c 'import pty'`)
// ---------------------------------------------------------------------------

#[cfg(unix)]
mod pty_interaction_tests {
    use super::*;
    use std::io::Read;
    use std::os::unix::net::UnixListener;
    use std::process::{Command, Stdio};

    const HARD_TEST_TIMEOUT: Duration = Duration::from_secs(25);

    fn write_daemon_json(dir: &Path, sock: &Path, token: &str) {
        let doc = JsonObjectBuilder::new()
            .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
            .str_field("transport", "unix")
            .str_field("endpoint", sock.to_string_lossy())
            .str_field("token", token)
            .int_field("pid", i64::from(std::process::id()))
            .build();
        fs::write(dir.join("daemon.json"), doc.to_json_string()).unwrap();
    }

    /// Runs `python3 -c <script> <args...>` with a hard Rust-side deadline so a stuck PTY
    /// child is killed and reported with its partial output instead of hanging the test runner.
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

    /// Drives the real `crow run` device picker inside a Python PTY:
    /// - Verifies unauthorized/offline devices are shown as such
    /// - Sends SIGTSTP -> asserts termios & cursor restored -> SIGCONT -> re-enters raw mode
    /// - Sends real Down arrow + Enter -> asserts terminal restored, exit 0, and chosen second
    ///   device serial reached the daemon
    /// - Second run: sends Esc -> asserts exit 130, terminal restored, daemon not invoked
    /// - Third run: sends SIGINT -> asserts exit 130, terminal restored, daemon not invoked
    #[test]
    fn pty_device_picker_handles_keys_sigtstp_sigcont_esc_and_sigint() {
        let base = temp_dir("pty-picker");
        let crow_home = base.join("h");
        fs::create_dir_all(&crow_home).unwrap();
        let sock = crow_home.join("d.sock");
        let token = "c".repeat(64);
        let listener = UnixListener::bind(&sock).unwrap();
        listener.set_nonblocking(true).unwrap();
        write_daemon_json(&crow_home, &sock, &token);

        let proj = setup_fake_project_with_adb(
            &base,
            true,
            "List of devices attached\nemulator-5554\tdevice model:Pixel_8\nemulator-5556\tdevice model:Pixel_7\nR5CT999\tunauthorized\n192.168.1.9:5555\toffline",
        );

        let seen_devices: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
        let seen_clone = Arc::clone(&seen_devices);
        let stop_server = Arc::new(AtomicBool::new(false));
        let stop_clone = Arc::clone(&stop_server);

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
                        let parsed =
                            json::parse(std::str::from_utf8(&req.payload).unwrap()).unwrap();
                        let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
                        let dev = parsed
                            .get("params")
                            .and_then(|p| p.get("device"))
                            .and_then(JsonValue::as_str)
                            .unwrap_or("")
                            .to_string();
                        seen_clone.lock().unwrap().push(dev.clone());

                        let resp = JsonObjectBuilder::new()
                            .str_field("jsonrpc", "2.0")
                            .int_field("id", id)
                            .field(
                                "result",
                                JsonObjectBuilder::new()
                                    .bool_field("ok", true)
                                    .int_field("exitCode", 0)
                                    .str_field("output", format!("Installed on {dev}"))
                                    .build(),
                            )
                            .build();
                        let _ = protocol::write_frame(
                            &mut conn,
                            &Frame {
                                channel_kind: CHANNEL_RPC,
                                stream_id: 1,
                                payload: resp.to_json_string().into_bytes(),
                            },
                        );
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

crow_bin, crow_home, proj_dir = sys.argv[1], sys.argv[2], sys.argv[3]
stage = "init"
active_proc = None

def on_alarm(signum, frame):
    if active_proc is not None and active_proc.poll() is None:
        try:
            os.kill(active_proc.pid, signal.SIGKILL)
        except OSError:
            pass
    sys.stderr.write(f"WATCHDOG TIMEOUT while waiting at stage: {stage}\n")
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
    pendin = getattr(termios, "PENDIN", 0x20000000)
    assert actual[0] == expected[0], f"{label}: c_iflag {actual[0]} != {expected[0]}"
    assert actual[1] == expected[1], f"{label}: c_oflag {actual[1]} != {expected[1]}"
    assert actual[2] == expected[2], f"{label}: c_cflag {actual[2]} != {expected[2]}"
    assert (actual[3] & ~pendin) == (expected[3] & ~pendin), f"{label}: c_lflag {actual[3]:#x} != {expected[3]:#x}"
    assert actual[6] == expected[6], f"{label}: c_cc {actual[6]} != {expected[6]}"

def spawn_run():
    global active_proc
    master, slave = pty.openpty()
    orig = termios.tcgetattr(slave)
    env = os.environ.copy()
    env["CROW_HOME"] = crow_home
    env["LANG"] = "en_US.UTF-8"
    env["TERM"] = "xterm-256color"
    env.pop("NO_COLOR", None)
    env.pop("CI", None)
    proc = subprocess.Popen(
        [crow_bin, "run", "-C", proj_dir],
        stdin=slave, stdout=slave, stderr=slave,
        env=env, close_fds=True, process_group=0,
    )
    active_proc = proc
    return proc, master, slave, orig

# --- Scenario 1: SIGTSTP/SIGCONT during picker, then Down arrow + Enter picks emulator-5556 ---
stage = "scenario1:spawn"
proc, master, slave, orig = spawn_run()
try:
    stage = "scenario1:wait_picker_render"
    out1 = read_until(master, b"offline", timeout=5.0)
    assert b"Select a target device" in out1, f"missing picker title: {out1!r}"
    assert b"emulator-5554" in out1 and b"emulator-5556" in out1, f"missing online devices: {out1!r}"
    assert b"unauthorized" in out1 and b"offline" in out1, f"missing unready devices: {out1!r}"
    raw_attrs = termios.tcgetattr(slave)
    assert (raw_attrs[3] & termios.ICANON) == 0, "picker must enter raw mode"

    stage = "scenario1:sigtstp"
    os.kill(proc.pid, signal.SIGTSTP)
    st_stop = wait_stopped(proc.pid, timeout=5.0)
    assert os.WIFSTOPPED(st_stop)
    out_stop = read_until(master, b"\x1b[?25h", timeout=2.0)
    assert b"\x1b[?25h" in out_stop
    assert_termios_restored(termios.tcgetattr(slave), orig, "picker SIGTSTP")

    stage = "scenario1:sigcont"
    os.kill(proc.pid, signal.SIGCONT)
    out_cont = read_until(master, b"\x1b[?25l", timeout=2.0)
    assert b"\x1b[?25l" in out_cont
    assert (termios.tcgetattr(slave)[3] & termios.ICANON) == 0, "raw mode not re-entered on SIGCONT"

    stage = "scenario1:select_second"
    os.write(master, b"\x1b[B")
    time.sleep(0.08)
    os.write(master, b"\r")

    out_done = read_until(master, b"Installed on emulator-5556", timeout=5.0)
    rc = proc.wait(timeout=5.0)
    assert rc == 0, f"expected rc=0, got {rc}, out={out_done!r}"
    assert b"Installed on emulator-5556" in out_done, f"wrong device output: {out_done!r}"
    assert_termios_restored(termios.tcgetattr(slave), orig, "picker submit")
finally:
    if proc.poll() is None:
        os.kill(proc.pid, signal.SIGKILL)
        proc.wait(timeout=2.0)
    os.close(master)
    os.close(slave)

# --- Scenario 2: Esc cancels picker with exit 130 and restores terminal ---
stage = "scenario2:esc"
proc, master, slave, orig = spawn_run()
try:
    out2 = read_until(master, b"Select a target device", timeout=5.0)
    assert b"Select a target device" in out2
    os.write(master, b"\x1b")
    rc = proc.wait(timeout=5.0)
    out2_end = read_until(master, b"Cancelled", timeout=1.0)
    assert rc == 130, f"expected 130 on Esc, got {rc} (out={out2_end!r})"
    assert_termios_restored(termios.tcgetattr(slave), orig, "picker Esc")
finally:
    if proc.poll() is None:
        os.kill(proc.pid, signal.SIGKILL)
        proc.wait(timeout=2.0)
    os.close(master)
    os.close(slave)

# --- Scenario 3: SIGINT cancels picker with exit 130 and restores terminal ---
stage = "scenario3:sigint"
proc, master, slave, orig = spawn_run()
try:
    out3 = read_until(master, b"Select a target device", timeout=5.0)
    assert b"Select a target device" in out3
    os.kill(proc.pid, signal.SIGINT)
    rc = proc.wait(timeout=5.0)
    out3_end = read_until(master, b"Cancelled", timeout=1.0)
    assert rc == 130, f"expected 130 on SIGINT, got {rc} (out={out3_end!r})"
    assert_termios_restored(termios.tcgetattr(slave), orig, "picker SIGINT")
finally:
    if proc.poll() is None:
        os.kill(proc.pid, signal.SIGKILL)
        proc.wait(timeout=2.0)
    os.close(master)
    os.close(slave)
"#;

        let res = run_python_with_timeout(
            "pty_device_picker",
            py,
            &[
                crow_bin,
                &crow_home.to_string_lossy(),
                &proj.to_string_lossy(),
            ],
            HARD_TEST_TIMEOUT,
        );
        stop_server.store(true, Ordering::SeqCst);
        let _ = server.join();
        let _ = fs::remove_dir_all(&base);

        if let Err(msg) = res {
            panic!("PTY device picker test failed:\n{msg}");
        }
        assert_eq!(
            *seen_devices.lock().unwrap(),
            vec!["emulator-5556".to_string()]
        );
    }

    /// Drives a real PTY `crow build` -> sends SIGTSTP/SIGCONT -> sends SIGINT -> verifies:
    /// 1. CLI sends `build/cancel {jobId}` on a separate connection with the exact jobId
    /// 2. Terminal cursor & termios are restored and exit code is 130
    /// 3. Daemon's project lock is free immediately so a second `crow build` in the same project
    ///    acquires the lock without waiting and exits 0.
    #[test]
    fn pty_ctrl_c_sends_build_cancel_restores_terminal_exits_130_and_frees_project_lock() {
        let base = temp_dir("pty-cancel");
        let crow_home = base.join("h");
        fs::create_dir_all(&crow_home).unwrap();
        let sock = crow_home.join("d.sock");
        let token = "d".repeat(64);
        let listener = UnixListener::bind(&sock).unwrap();
        listener.set_nonblocking(true).unwrap();
        write_daemon_json(&crow_home, &sock, &token);

        struct MockDaemonState {
            project_lock: Mutex<()>,
            active_job_id: Mutex<Option<String>>,
            cancelled: (Mutex<bool>, Condvar),
            saw_cancel_for_exact_job: AtomicBool,
            second_build_acquired_immediately: AtomicBool,
            stop_server: AtomicBool,
        }
        let state = Arc::new(MockDaemonState {
            project_lock: Mutex::new(()),
            active_job_id: Mutex::new(None),
            cancelled: (Mutex::new(false), Condvar::new()),
            saw_cancel_for_exact_job: AtomicBool::new(false),
            second_build_acquired_immediately: AtomicBool::new(false),
            stop_server: AtomicBool::new(false),
        });

        let st_srv = Arc::clone(&state);
        let server = thread::spawn(move || {
            let mut handlers = Vec::new();
            while !st_srv.stop_server.load(Ordering::SeqCst) {
                let mut conn = match listener.accept() {
                    Ok((c, _)) => c,
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(15));
                        continue;
                    }
                    Err(_) => break,
                };
                let _ = conn.set_nonblocking(false);
                let _ = conn.set_read_timeout(Some(Duration::from_secs(3)));
                let _ = conn.set_write_timeout(Some(Duration::from_secs(3)));
                let st = Arc::clone(&st_srv);
                handlers.push(thread::spawn(move || {
                    let Ok(_) = protocol::read_frame(&mut conn) else {
                        return;
                    };
                    let _ = protocol::write_frame(
                        &mut conn,
                        &Frame {
                            channel_kind: CHANNEL_HELLO,
                            stream_id: 0,
                            payload: PROTOCOL_VERSION.to_be_bytes().to_vec(),
                        },
                    );
                    let Ok(req_frame) = protocol::read_frame(&mut conn) else {
                        return;
                    };
                    let parsed =
                        json::parse(std::str::from_utf8(&req_frame.payload).unwrap()).unwrap();
                    let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
                    let method = parsed
                        .get("method")
                        .and_then(JsonValue::as_str)
                        .unwrap_or("");
                    let params = parsed.get("params");

                    if method == "build/cancel" {
                        let req_job_id = params
                            .and_then(|p| p.get("jobId"))
                            .and_then(JsonValue::as_str)
                            .unwrap_or("");
                        let active = st.active_job_id.lock().unwrap().clone();
                        let matched =
                            active.as_deref() == Some(req_job_id) && !req_job_id.is_empty();
                        if matched {
                            st.saw_cancel_for_exact_job.store(true, Ordering::SeqCst);
                            let (lock, cv) = &st.cancelled;
                            *lock.lock().unwrap() = true;
                            cv.notify_all();
                            // Wait until build #1 releases project_lock (matching CrowDaemonServer's grace window).
                            let _g = st.project_lock.lock().unwrap();
                            drop(_g);
                        }
                        let resp = JsonObjectBuilder::new()
                            .str_field("jsonrpc", "2.0")
                            .int_field("id", id)
                            .field(
                                "result",
                                JsonObjectBuilder::new()
                                    .bool_field("ok", true)
                                    .bool_field("cancelled", matched)
                                    .bool_field("released", matched)
                                    .build(),
                            )
                            .build();
                        let _ = protocol::write_frame(
                            &mut conn,
                            &Frame {
                                channel_kind: CHANNEL_RPC,
                                stream_id: req_frame.stream_id,
                                payload: resp.to_json_string().into_bytes(),
                            },
                        );
                    } else if method == "build/android" {
                        let job_id = params
                            .and_then(|p| p.get("jobId"))
                            .and_then(JsonValue::as_str)
                            .unwrap_or("")
                            .to_string();
                        let is_first = {
                            let mut active = st.active_job_id.lock().unwrap();
                            if active.is_none() {
                                *active = Some(job_id);
                                true
                            } else {
                                false
                            }
                        };
                        if is_first {
                            let _guard = st.project_lock.lock().unwrap();
                            let note = JsonObjectBuilder::new()
                                .str_field("jsonrpc", "2.0")
                                .str_field("method", "build/progress")
                                .field(
                                    "params",
                                    JsonObjectBuilder::new()
                                        .str_field("phase", "resolve")
                                        .str_field("status", "running")
                                        .str_field("message", "Resolving dependencies")
                                        .int_field("percent", 20)
                                        .build(),
                                )
                                .build();
                            let _ = protocol::write_frame(
                                &mut conn,
                                &Frame {
                                    channel_kind: CHANNEL_RPC,
                                    stream_id: req_frame.stream_id,
                                    payload: note.to_json_string().into_bytes(),
                                },
                            );
                            // Hold the project lock until `build/cancel` arrives (or test shuts down).
                            let (lock, cv) = &st.cancelled;
                            let mut flag = lock.lock().unwrap();
                            let deadline = Instant::now() + Duration::from_secs(5);
                            while !*flag
                                && !st.stop_server.load(Ordering::SeqCst)
                                && Instant::now() < deadline
                            {
                                let (g, _) =
                                    cv.wait_timeout(flag, Duration::from_millis(50)).unwrap();
                                flag = g;
                            }
                            drop(_guard);
                        } else {
                            // Second build must acquire project_lock IMMEDIATELY via try_lock!
                            let resp = if let Ok(_guard) = st.project_lock.try_lock() {
                                st.second_build_acquired_immediately
                                    .store(true, Ordering::SeqCst);
                                JsonObjectBuilder::new()
                                    .str_field("jsonrpc", "2.0")
                                    .int_field("id", id)
                                    .field(
                                        "result",
                                        JsonObjectBuilder::new()
                                            .bool_field("ok", true)
                                            .int_field("exitCode", 0)
                                            .str_field("output", "Second build succeeded")
                                            .build(),
                                    )
                                    .build()
                            } else {
                                JsonObjectBuilder::new()
                                    .str_field("jsonrpc", "2.0")
                                    .int_field("id", id)
                                    .field(
                                        "result",
                                        JsonObjectBuilder::new()
                                            .bool_field("ok", false)
                                            .int_field("exitCode", 1)
                                            .str_field("output", "Project lock was still held")
                                            .build(),
                                    )
                                    .build()
                            };
                            let _ = protocol::write_frame(
                                &mut conn,
                                &Frame {
                                    channel_kind: CHANNEL_RPC,
                                    stream_id: req_frame.stream_id,
                                    payload: resp.to_json_string().into_bytes(),
                                },
                            );
                        }
                    }
                }));
            }
            for h in handlers {
                let _ = h.join();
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
    sys.stderr.write(f"WATCHDOG TIMEOUT while waiting at stage: {stage}\n")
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

stage = "spawn_first_build"
proc = subprocess.Popen(
    [crow_bin, "build"],
    stdin=slave, stdout=slave, stderr=slave,
    env=env, close_fds=True, process_group=0,
)
active_proc = proc
try:
    stage = "wait_spinner"
    out1 = read_until(master, b"Resolving dependencies", timeout=5.0)
    assert b"\x1b[?25l" in out1, f"expected hidden cursor: {out1!r}"

    stage = "sigtstp"
    os.kill(proc.pid, signal.SIGTSTP)
    st = wait_stopped(proc.pid, timeout=5.0)
    assert os.WIFSTOPPED(st)
    assert b"\x1b[?25h" in read_until(master, b"\x1b[?25h", timeout=2.0)
    assert termios.tcgetattr(slave) == orig_attrs

    stage = "sigcont"
    os.kill(proc.pid, signal.SIGCONT)
    assert b"\x1b[?25l" in read_until(master, b"\x1b[?25l", timeout=2.0)

    stage = "sigint_cancel"
    os.kill(proc.pid, signal.SIGINT)
    out_c = read_until(master, b"Cancelled", timeout=5.0)
    rc = proc.wait(timeout=5.0)
    assert rc == 130, f"expected 130, got {rc} (out={out_c!r})"
    assert b"Cancelled" in out_c
    assert termios.tcgetattr(slave) == orig_attrs

    stage = "second_build_after_cancel"
    res2 = subprocess.run(
        [crow_bin, "build"],
        env=env, capture_output=True, text=True, timeout=5.0,
    )
    assert res2.returncode == 0, f"second build failed: rc={res2.returncode} out={res2.stdout} err={res2.stderr}"
    assert "Second build succeeded" in res2.stdout, f"unexpected stdout: {res2.stdout!r}"
finally:
    if proc.poll() is None:
        os.kill(proc.pid, signal.SIGKILL)
        proc.wait(timeout=2.0)
    os.close(master)
    os.close(slave)
"#;

        let res = run_python_with_timeout(
            "pty_ctrl_c_cancel",
            py,
            &[crow_bin, &crow_home.to_string_lossy()],
            HARD_TEST_TIMEOUT,
        );
        state.stop_server.store(true, Ordering::SeqCst);
        {
            let (lock, cv) = &state.cancelled;
            *lock.lock().unwrap() = true;
            cv.notify_all();
        }
        let _ = server.join();
        let _ = fs::remove_dir_all(&base);

        if let Err(msg) = res {
            panic!("PTY Ctrl-C cancel + immediate second build failed:\n{msg}");
        }
        assert!(
            state.saw_cancel_for_exact_job.load(Ordering::SeqCst),
            "CLI must send build/cancel with the exact jobId of the interrupted build"
        );
        assert!(
            state
                .second_build_acquired_immediately
                .load(Ordering::SeqCst),
            "project lock must be free immediately when the second build starts"
        );
    }
}
