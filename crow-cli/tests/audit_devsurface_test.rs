//! Regression and security tests for the developer-surface audit (Batch A: `crow-cli`).

use std::collections::BTreeMap;
use std::fs;
use std::io::Write as _;
use std::net::TcpListener;
use std::path::PathBuf;
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};
use std::thread;
use std::time::{Duration, Instant};

use crow_cli::cli;
use crow_cli::daemon;
use crow_cli::discovery::{self, DaemonInfo, DaemonLock, TransportKind};
use crow_cli::doctor::{self, DoctorEnv};
use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
use crow_cli::protocol::{
    self, Frame, ProtocolError, CHANNEL_HELLO, CHANNEL_RPC, PROTOCOL_VERSION,
};
use crow_cli::transport::{self, DaemonStream};

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(tag: &str) -> PathBuf {
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = PathBuf::from(format!("/tmp/crh-ds-{tag}-{}-{n}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

/// DS-04: `DaemonInfo` Debug formatting must redact the bearer token.
#[test]
fn ds04_daemon_info_debug_redacts_token() {
    let secret = "deadbeef0123456789abcdef0123456789abcdef0123456789abcdef01234567";
    let info = DaemonInfo {
        protocol_version: 1,
        transport: TransportKind::Unix,
        endpoint: "/tmp/crh/daemon.sock".into(),
        token: secret.into(),
        pid: 4242,
        crow_version: Some("0.1.0".into()),
        java_home: None,
        started_at: None,
    };
    let rendered = format!("{info:?}");
    assert!(
        !rendered.contains(secret),
        "DaemonInfo Debug must not expose plaintext token; got: {rendered}"
    );
    assert!(
        rendered.contains("***"),
        "expected redacted token marker: {rendered}"
    );
}

/// DS-05: TCP daemon transport must refuse non-loopback endpoints before leaking the token.
#[test]
fn ds05_tcp_transport_rejects_non_loopback_endpoint() {
    let info = DaemonInfo {
        protocol_version: PROTOCOL_VERSION,
        transport: TransportKind::Tcp,
        endpoint: "192.0.2.1:19876".into(),
        token: "a".repeat(64),
        pid: std::process::id(),
        crow_version: None,
        java_home: None,
        started_at: None,
    };
    let start = Instant::now();
    let err = DaemonStream::connect(&info, Duration::from_secs(2)).err();
    assert!(
        err.is_some(),
        "expected error for non-loopback TCP endpoint"
    );
    let err = err.unwrap();
    assert_eq!(
        err.kind(),
        std::io::ErrorKind::InvalidInput,
        "expected InvalidInput rejecting non-loopback endpoint, got: {err:?}"
    );
    assert!(
        start.elapsed() < Duration::from_millis(500),
        "must reject before attempting network I/O"
    );
}

/// DS-06: `read_daemon_info` caps file size and `read_log_tail` reads tail of large log.
#[test]
fn ds06_read_daemon_info_rejects_oversized_file_and_log_tail_handles_large_log() {
    let dir = temp_dir("ds06");
    let huge_json = dir.join("daemon.json");
    let mut padding = String::from("{\"padding\":\"");
    padding.push_str(&"a".repeat(128 * 1024));
    padding.push_str("\"}");
    fs::write(&huge_json, padding).unwrap();

    let res = discovery::read_daemon_info(&huge_json);
    assert!(
        matches!(res, Err(discovery::DiscoveryError::InvalidSchema(ref m)) if m.contains("too large")),
        "expected size-cap rejection for >64 KiB daemon.json, got: {res:?}"
    );

    // Log tail on a ~400 KiB log file should return the exact last 3 lines.
    let big_log = dir.join("daemon.log");
    {
        let mut f = fs::File::create(&big_log).unwrap();
        for i in 0..8000 {
            writeln!(f, "line-{i:05}-{}", "x".repeat(40)).unwrap();
        }
    }
    let tail = daemon::read_log_tail(&big_log, 3);
    let tail_lines: Vec<&str> = tail.lines().collect();
    assert_eq!(tail_lines.len(), 3);
    assert!(tail_lines[0].starts_with("line-07997-"));
    assert!(tail_lines[1].starts_with("line-07998-"));
    assert!(tail_lines[2].starts_with("line-07999-"));

    let _ = fs::remove_dir_all(&dir);
}

/// DS-14: `is_pid_alive` must not treat another user's PID (EPERM, e.g. PID 1) as our daemon.
#[cfg(unix)]
#[test]
fn ds14_is_pid_alive_rejects_other_users_pid() {
    // When running non-root, PID 1 belongs to root and kill(1, 0) fails with EPERM.
    extern "C" {
        fn geteuid() -> u32;
    }
    let euid = unsafe { geteuid() };
    if euid != 0 {
        assert!(
            !discovery::is_pid_alive(1),
            "PID 1 (EPERM / another user's process) must not be treated as a live user daemon"
        );
    }
}

/// DS-02 (Rust): `DaemonLock::acquire` rejects symlinks (never truncates symlink target) and sets 0600/0700.
#[cfg(unix)]
#[test]
fn ds02_daemon_lock_rejects_symlink_and_enforces_owner_only_perms() {
    use std::os::unix::fs::{symlink, PermissionsExt};

    let dir = temp_dir("ds02");
    let crow_home = dir.join("home");
    let victim = dir.join("victim.txt");
    fs::write(&victim, "KEEP_ME_INTACT").unwrap();

    // Symlink at lock path must fail without modifying victim.
    fs::create_dir_all(&crow_home).unwrap();
    let sym_lock = crow_home.join("daemon.lock");
    symlink(&victim, &sym_lock).unwrap();

    let res = DaemonLock::acquire(&sym_lock, Duration::from_millis(200));
    assert!(
        res.is_err(),
        "DaemonLock::acquire must refuse symlink lock path"
    );
    assert_eq!(
        fs::read_to_string(&victim).unwrap(),
        "KEEP_ME_INTACT",
        "symlink target must not be truncated or overwritten"
    );

    // Fresh crow_home + lock must be 0700 and 0600.
    let fresh_home = dir.join("fresh-home");
    let fresh_lock = fresh_home.join("daemon-spawn.lock");
    let guard = DaemonLock::acquire(&fresh_lock, Duration::from_millis(500)).unwrap();
    let dir_mode = fs::metadata(&fresh_home).unwrap().permissions().mode() & 0o777;
    let file_mode = fs::metadata(&fresh_lock).unwrap().permissions().mode() & 0o777;
    assert_eq!(
        dir_mode, 0o700,
        "crow_home should be 0700, got {:o}",
        dir_mode
    );
    assert_eq!(
        file_mode, 0o600,
        "lock file should be 0600, got {:o}",
        file_mode
    );
    drop(guard);

    let _ = fs::remove_dir_all(&dir);
}

/// DS-20: `call_rpc` returns InvalidFrame on mismatched non-null response ID instead of looping until timeout.
#[test]
fn ds20_call_rpc_rejects_mismatched_response_id() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let token = "1".repeat(64);

    let server = thread::spawn(move || {
        let (mut conn, _) = listener.accept().unwrap();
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
        let _ = protocol::read_frame(&mut conn).unwrap();
        // Reply with a different non-null id (999 instead of 7), keep connection open briefly.
        let wrong = JsonObjectBuilder::new()
            .str_field("jsonrpc", "2.0")
            .int_field("id", 999)
            .field(
                "result",
                JsonObjectBuilder::new().bool_field("ok", true).build(),
            )
            .build();
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_RPC,
                stream_id: 1,
                payload: wrong.to_json_string().into_bytes(),
            },
        )
        .unwrap();
        thread::sleep(Duration::from_millis(400));
    });

    let info = DaemonInfo {
        protocol_version: PROTOCOL_VERSION,
        transport: TransportKind::Tcp,
        endpoint: addr.to_string(),
        token,
        pid: std::process::id(),
        crow_version: None,
        java_home: None,
        started_at: None,
    };
    let mut stream = transport::connect_and_handshake(&info, Duration::from_secs(2)).unwrap();
    let res = protocol::call_rpc(
        &mut stream,
        1,
        7,
        "daemon/ping",
        JsonObjectBuilder::new().build(),
        |_, _| {},
    );
    drop(stream);
    server.join().unwrap();
    assert!(
        matches!(res, Err(ProtocolError::InvalidFrame(_))),
        "expected InvalidFrame on mismatched response id, got: {res:?}"
    );
}

/// DS-27: `JsonValue::as_i64` must not saturate `9223372036854775808.0` (`2^63`) into `i64::MAX`.
#[test]
fn ds27_json_as_i64_rejects_2_pow_63_float() {
    let val = JsonValue::Float(9223372036854775808.0);
    assert_eq!(
        val.as_i64(),
        None,
        "2^63 is strictly greater than i64::MAX and must not saturate"
    );
}

/// DS-28 & DS-40: CLI rejects NaN/inf/overflowing duration, supports `daemon logs --json`, and lists `crow_hot_reload` in mcp help.
#[test]
fn ds28_and_ds40_cli_validation_logs_json_and_mcp_help() {
    assert!(
        cli::parse_args(&["inspect", "hit-test", "--x", "NaN", "--y", "10"]).is_err(),
        "--x NaN must be rejected"
    );
    assert!(
        cli::parse_args(&["inspect", "hit-test", "--x", "10", "--y", "inf"]).is_err(),
        "--y inf must be rejected"
    );
    assert!(
        cli::parse_args(&["inspect", "trace", "--duration", "9223372036854775808"]).is_err(),
        "--duration > i64::MAX must be rejected"
    );

    // `crow daemon logs --json` should emit valid JSON.
    let dir = temp_dir("ds28");
    fs::write(dir.join("daemon.log"), "hello\nworld\n").unwrap();
    let cmd = cli::parse_args(&["daemon", "logs", "--json", "--lines", "1"]).unwrap();
    let mut out = Vec::new();
    let mut err = Vec::new();
    let rc = crow_cli::execute(cmd, &dir, &dir, &mut out, &mut err);
    assert_eq!(rc, 0);
    let stdout = String::from_utf8(out).unwrap();
    let parsed = json::parse(stdout.trim()).unwrap_or_else(|e| {
        panic!("expected JSON output from `crow daemon logs --json`, got `{stdout}` ({e})")
    });
    assert!(parsed.get("lines").and_then(JsonValue::as_array).is_some());
    let _ = fs::remove_dir_all(&dir);

    // DS-40: `crow mcp --help` lists `crow_hot_reload`.
    let mcp_help = cli::render_help(Some("mcp"));
    assert!(
        mcp_help.contains("crow_hot_reload"),
        "mcp help must document crow_hot_reload; got:\n{mcp_help}"
    );
}

/// DS-29: `crow doctor` parses `local.properties` with whitespace around `=` and escaped spaces.
#[test]
fn ds29_doctor_parses_local_properties_whitespace_and_escaped_spaces() {
    let dir = temp_dir("ds29");
    let sdk_dir = dir.join("Android SDK");
    let project_dir = dir.join("proj");
    let crow_home = dir.join("home");
    fs::create_dir_all(&sdk_dir).unwrap();
    fs::create_dir_all(&project_dir).unwrap();
    fs::create_dir_all(&crow_home).unwrap();

    let escaped = sdk_dir.to_string_lossy().replace(' ', "\\ ");
    fs::write(
        project_dir.join("local.properties"),
        format!("sdk.dir = {escaped}\n"),
    )
    .unwrap();

    let env = DoctorEnv {
        project_dir,
        crow_home,
        env_vars: BTreeMap::new(),
        allow_java_exec_fallback: false,
        scan_macos_jvm_dir: false,
        probe_devices: false,
        sdk_dir_override: None,
        compile_sdk_override: None,
    };
    let report = doctor::diagnose(&env);
    let sdk_check = report
        .checks
        .iter()
        .find(|c| c.name == "Android SDK")
        .unwrap();
    assert!(
        sdk_check.ok,
        "expected Android SDK check to succeed with `sdk.dir = ...\\ ...`, got: {sdk_check:?}"
    );
    let _ = fs::remove_dir_all(&dir);
}

/// DS-13: `stop_daemon` cleans up stale `daemon.json` and `daemon.sock` when daemon is dead/unreachable.
#[cfg(unix)]
#[test]
fn ds13_stop_daemon_cleans_stale_discovery_files() {
    let dir = temp_dir("ds13-stop");
    let sock_path = dir.join("daemon.sock");
    fs::write(&sock_path, b"").unwrap();
    let doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", 1)
        .str_field("transport", "unix")
        .str_field("endpoint", sock_path.to_string_lossy())
        .str_field("token", "a".repeat(64))
        .int_field("pid", 999_999)
        .build();
    let json_path = discovery::daemon_json_path(&dir);
    fs::write(&json_path, doc.to_json_string()).unwrap();

    let outcome = daemon::stop_daemon(&dir).unwrap();
    assert!(matches!(
        outcome,
        daemon::StopOutcome::AlreadyStopped { .. }
    ));
    assert!(
        !json_path.exists(),
        "stale daemon.json must be removed by stop_daemon"
    );
    assert!(
        !sock_path.exists(),
        "stale daemon.sock inside crow_home must be removed by stop_daemon"
    );
    let _ = fs::remove_dir_all(&dir);
}

/// DS-01a: Cold start must NOT deadlock when `crow-daemon` takes an fcntl lock on `daemon.lock`
/// while `crow-cli` holds its spawn lock.
/// Also verifies DS-13 stale `daemon.json` recovery with a recycled live PID before spawn.
#[cfg(unix)]
#[test]
fn ds01_cold_start_does_not_deadlock_on_daemon_lock_and_recovers_stale_live_pid() {
    use std::os::unix::fs::PermissionsExt;

    let dir = temp_dir("ds01-ok");
    let crow_home = dir.join("h");
    fs::create_dir_all(&crow_home).unwrap();

    // Plant a stale daemon.json pointing at our OWN (alive!) PID and a dead socket path
    // to exercise recycled-PID stale recovery (DS-13).
    let stale_sock = crow_home.join("daemon.sock");
    let stale_doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", 1)
        .str_field("transport", "unix")
        .str_field("endpoint", stale_sock.to_string_lossy())
        .str_field("token", "0".repeat(64))
        .int_field("pid", i64::from(std::process::id()))
        .build();
    fs::write(crow_home.join("daemon.json"), stale_doc.to_json_string()).unwrap();

    // Fake JAVA_HOME/bin/java: acquires fcntl(F_SETLKW) on $CROW_HOME/daemon.lock (exact behavior
    // of CrowDaemonServer's FileChannel.lock()), binds $CROW_HOME/daemon.sock, writes daemon.json,
    // serves one HELLO + daemon/ping, then exits cleanly.
    let fake_jdk = dir.join("jdk");
    let fake_bin = fake_jdk.join("bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let fake_java = fake_bin.join("java");
    let script = r#"#!/usr/bin/env python3
import fcntl, json, os, socket, struct, sys

crow_home = os.environ["CROW_HOME"]
lock_path = os.path.join(crow_home, "daemon.lock")
sock_path = os.path.join(crow_home, "daemon.sock")
json_path = os.path.join(crow_home, "daemon.json")
token = "b" * 64

# Exactly like Java FileChannel.lock() -> fcntl(F_SETLKW) on daemon.lock!
lfd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
fcntl.lockf(lfd, fcntl.LOCK_EX)
try:
    if os.path.exists(sock_path):
        os.unlink(sock_path)
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind(sock_path)
    srv.listen(4)
    with open(json_path, "w") as f:
        json.dump({
            "protocolVersion": 1,
            "transport": "unix",
            "endpoint": sock_path,
            "token": token,
            "pid": os.getpid(),
            "crowVersion": "0.1.0",
        }, f)
finally:
    fcntl.lockf(lfd, fcntl.LOCK_UN)
    os.close(lfd)

def read_exact(conn, n):
    buf = b""
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            raise EOFError()
        buf += chunk
    return buf

srv.settimeout(5.0)
conn, _ = srv.accept()
try:
    hdr = read_exact(conn, 9)
    plen, ch, sid = struct.unpack(">IBI", hdr)
    payload = read_exact(conn, plen)
    assert ch == 0 and payload[4:].decode() == token
    ok_payload = struct.pack(">I", 1)
    conn.sendall(struct.pack(">IBI", len(ok_payload), 0, 0) + ok_payload)

    hdr = read_exact(conn, 9)
    plen, ch, sid = struct.unpack(">IBI", hdr)
    req = json.loads(read_exact(conn, plen).decode())
    resp = json.dumps({"jsonrpc": "2.0", "id": req["id"], "result": {"pong": True}}).encode()
    conn.sendall(struct.pack(">IBI", len(resp), 1, sid) + resp)
finally:
    conn.close()
    srv.close()
"#;
    fs::write(&fake_java, script).unwrap();
    fs::set_permissions(&fake_java, fs::Permissions::from_mode(0o755)).unwrap();

    let start = Instant::now();
    let output = Command::new(env!("CARGO_BIN_EXE_crow"))
        .args(["daemon", "start", "--json"])
        .env("CROW_HOME", &crow_home)
        .env("JAVA_HOME", &fake_jdk)
        .env("CROW_DAEMON_CP", "/dummy/cp.jar")
        .output()
        .unwrap();
    let elapsed = start.elapsed();

    let stdout = String::from_utf8_lossy(&output.stdout);
    let stderr = String::from_utf8_lossy(&output.stderr);
    assert!(
        output.status.success(),
        "crow daemon start failed after {elapsed:?}\nstdout: {stdout}\nstderr: {stderr}"
    );
    assert!(
        elapsed < Duration::from_secs(15),
        "cold start took {elapsed:?} (deadlock suspected — SPAWN_WAIT_TIMEOUT is 20s)"
    );
    let parsed = json::parse(stdout.trim()).unwrap();
    assert_eq!(
        parsed.get("running").and_then(JsonValue::as_bool),
        Some(true)
    );
    let spawned_pid = parsed.get("pid").and_then(JsonValue::as_i64).unwrap();
    assert_ne!(
        spawned_pid,
        i64::from(std::process::id()),
        "stale recycled PID must have been replaced by newly spawned daemon PID"
    );

    let _ = fs::remove_dir_all(&dir);
}

/// DS-01b: If the spawned daemon JVM exits immediately on startup, `crow daemon start` must fail
/// promptly (well under 3 s) instead of sleeping for the entire startup timeout.
#[cfg(unix)]
#[test]
fn ds01_early_daemon_crash_fails_fast_without_waiting_full_timeout() {
    use std::os::unix::fs::PermissionsExt;

    let dir = temp_dir("ds01-crash");
    let crow_home = dir.join("h");
    fs::create_dir_all(&crow_home).unwrap();

    let fake_jdk = dir.join("jdk");
    let fake_bin = fake_jdk.join("bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let fake_java = fake_bin.join("java");
    fs::write(
        &fake_java,
        "#!/bin/sh\necho 'simulated jvm crash' >&2\nexit 1\n",
    )
    .unwrap();
    fs::set_permissions(&fake_java, fs::Permissions::from_mode(0o755)).unwrap();

    let start = Instant::now();
    let output = Command::new(env!("CARGO_BIN_EXE_crow"))
        .args(["daemon", "start"])
        .env("CROW_HOME", &crow_home)
        .env("JAVA_HOME", &fake_jdk)
        .env("CROW_DAEMON_CP", "/dummy/cp.jar")
        .output()
        .unwrap();
    let elapsed = start.elapsed();

    assert!(!output.status.success(), "crashed daemon must fail");
    let stderr = String::from_utf8_lossy(&output.stderr);
    assert!(
        stderr.contains("simulated jvm crash"),
        "error should surface daemon.log; got: {stderr}"
    );
    assert!(
        !stderr.contains("did not become ready within"),
        "early crash must be caught by child.try_wait() instead of hitting StartupTimeout; got: {stderr}"
    );
    assert!(
        elapsed < Duration::from_secs(15),
        "early crash waited {elapsed:?} instead of failing before 20s startup timeout"
    );

    let _ = fs::remove_dir_all(&dir);
}

/// DS-12: `find_daemon_classpath` must never load JARs from `cwd` ancestors; order is
/// `CROW_DAEMON_CP` -> `CROW_HOME/lib` -> canonicalized `current_exe()` ancestors.
#[cfg(unix)]
#[test]
fn ds12_find_daemon_classpath_ignores_untrusted_cwd_and_uses_canonical_exe() {
    use std::os::unix::fs::{symlink, PermissionsExt};

    let dir = temp_dir("ds12");
    let crow_home = dir.join("empty-home");
    fs::create_dir_all(&crow_home).unwrap();

    // Plant an untrusted repo in cwd with crow-build/build/install/crow-daemon/lib/evil.jar.
    let untrusted_cwd = dir.join("untrusted-repo");
    let evil_lib = untrusted_cwd.join("crow-build/build/install/crow-daemon/lib");
    fs::create_dir_all(&evil_lib).unwrap();
    fs::write(evil_lib.join("evil.jar"), b"not-a-real-jar").unwrap();

    // Fake JAVA_HOME/bin/java that prints its arguments to stderr and exits 1 so we can inspect `-cp`.
    let fake_jdk = dir.join("jdk");
    let fake_bin = fake_jdk.join("bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let fake_java = fake_bin.join("java");
    fs::write(
        &fake_java,
        "#!/bin/sh\necho \"FAKE_JAVA_ARGS:$*\" >&2\nexit 1\n",
    )
    .unwrap();
    fs::set_permissions(&fake_java, fs::Permissions::from_mode(0o755)).unwrap();

    // 1. Copy `crow` into an isolated directory with NO crow-build in its ancestors.
    let isolated_bin_dir = dir.join("isolated/bin");
    fs::create_dir_all(&isolated_bin_dir).unwrap();
    let isolated_crow = isolated_bin_dir.join("crow");
    fs::copy(env!("CARGO_BIN_EXE_crow"), &isolated_crow).unwrap();
    fs::set_permissions(&isolated_crow, fs::Permissions::from_mode(0o755)).unwrap();

    let out_untrusted = Command::new(&isolated_crow)
        .args(["daemon", "start"])
        .current_dir(&untrusted_cwd)
        .env("CROW_HOME", &crow_home)
        .env("JAVA_HOME", &fake_jdk)
        .env_remove("CROW_DAEMON_CP")
        .output()
        .unwrap();
    let stderr_untrusted = String::from_utf8_lossy(&out_untrusted.stderr);
    assert!(!out_untrusted.status.success());
    assert!(
        !stderr_untrusted.contains("evil.jar") && !stderr_untrusted.contains("FAKE_JAVA_ARGS"),
        "crow loaded classpath from untrusted cwd! stderr:\n{stderr_untrusted}"
    );
    assert!(
        stderr_untrusted.contains("Could not locate crow-daemon classpath"),
        "expected ClasspathNotFound error, got:\n{stderr_untrusted}"
    );

    // 2. Canonicalized `current_exe()` ancestor fallback: symlink to a binary inside a real install root.
    let install_root = dir.join("real-install");
    let exe_dir = install_root.join("crow-cli/target/debug");
    let good_lib = install_root.join("crow-build/build/install/crow-daemon/lib");
    fs::create_dir_all(&exe_dir).unwrap();
    fs::create_dir_all(&good_lib).unwrap();
    fs::write(good_lib.join("good.jar"), b"jar").unwrap();
    let real_crow = exe_dir.join("crow");
    fs::copy(env!("CARGO_BIN_EXE_crow"), &real_crow).unwrap();
    fs::set_permissions(&real_crow, fs::Permissions::from_mode(0o755)).unwrap();

    let symlink_dir = dir.join("symlink-bin");
    fs::create_dir_all(&symlink_dir).unwrap();
    let symlink_crow = symlink_dir.join("crow");
    symlink(&real_crow, &symlink_crow).unwrap();

    let out_exe = Command::new(&symlink_crow)
        .args(["daemon", "start"])
        .current_dir(&untrusted_cwd)
        .env("CROW_HOME", &crow_home)
        .env("JAVA_HOME", &fake_jdk)
        .env_remove("CROW_DAEMON_CP")
        .output()
        .unwrap();
    let stderr_exe = String::from_utf8_lossy(&out_exe.stderr);
    assert!(
        stderr_exe.contains("good.jar") && !stderr_exe.contains("evil.jar"),
        "expected canonicalized exe ancestor good.jar (never evil.jar), got:\n{stderr_exe}"
    );

    // 3. `CROW_HOME/lib` takes precedence over canonicalized `current_exe()` ancestors.
    let _ = fs::remove_file(crow_home.join("daemon.log"));
    let home_lib = crow_home.join("lib");
    fs::create_dir_all(&home_lib).unwrap();
    fs::write(home_lib.join("home.jar"), b"jar").unwrap();

    let out_home = Command::new(&symlink_crow)
        .args(["daemon", "start"])
        .current_dir(&untrusted_cwd)
        .env("CROW_HOME", &crow_home)
        .env("JAVA_HOME", &fake_jdk)
        .env_remove("CROW_DAEMON_CP")
        .output()
        .unwrap();
    let stderr_home = String::from_utf8_lossy(&out_home.stderr);
    assert!(
        stderr_home.contains("home.jar") && !stderr_home.contains("good.jar"),
        "expected CROW_HOME/lib home.jar to beat exe ancestor, got:\n{stderr_home}"
    );

    // 4. `CROW_DAEMON_CP` takes precedence over `CROW_HOME/lib`.
    let _ = fs::remove_file(crow_home.join("daemon.log"));
    let out_env = Command::new(&symlink_crow)
        .args(["daemon", "start"])
        .current_dir(&untrusted_cwd)
        .env("CROW_HOME", &crow_home)
        .env("JAVA_HOME", &fake_jdk)
        .env("CROW_DAEMON_CP", "/custom/override.jar")
        .output()
        .unwrap();
    let stderr_env = String::from_utf8_lossy(&out_env.stderr);
    assert!(
        stderr_env.contains("/custom/override.jar") && !stderr_env.contains("home.jar"),
        "expected CROW_DAEMON_CP to beat CROW_HOME/lib, got:\n{stderr_env}"
    );

    let _ = fs::remove_dir_all(&dir);
}

/// DS-31: `crow run --watch` / `-w` must be removed (`crow dev` is how to watch).
#[test]
fn ds31_run_rejects_watch_flag_and_omits_it_from_help() {
    assert!(
        cli::parse_args(&["run", "--watch"]).is_err(),
        "`crow run --watch` must be rejected"
    );
    assert!(
        cli::parse_args(&["run", "-w"]).is_err(),
        "`crow run -w` must be rejected"
    );
    let run_help = cli::render_help(Some("run"));
    assert!(
        !run_help.contains("--watch"),
        "`crow run --help` must not mention --watch:\n{run_help}"
    );
    let top_help = cli::render_help(None);
    assert!(
        !top_help.contains("optionally watch"),
        "top-level help must not mention watching under `crow run`:\n{top_help}"
    );
}
