//! Tests for Item 2 of Crow 0.1.1:
//! - Offline commands (`crow schema`, `crow --version`, `crow --help`, `crow help`) never touch
//!   `CROW_HOME` or the daemon lock even when another process holds the lock exclusively.
//! - Two concurrent `crow` processes racing on cold-start daemon lock both succeed without
//!   `File exists (os error 17)`, and the waiting command prints a one-line status
//!   ("Waiting for another crow command…").

use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};
use std::thread;
use std::time::Duration;

use crow_cli::discovery::{self, DaemonLock};
use crow_cli::json::{self, JsonValue};

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(tag: &str) -> PathBuf {
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = PathBuf::from(format!("/tmp/crow-lock2-{tag}-{}-{n}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn crow_bin() -> PathBuf {
    PathBuf::from(env!("CARGO_BIN_EXE_crow"))
}

/// Offline commands (`schema`, `--version`, `--help`, `help`) must succeed without touching the
/// daemon lock or creating `CROW_HOME`.
#[test]
fn offline_commands_never_touch_daemon_lock_or_crow_home() {
    let dir = temp_dir("offline");
    let crow_home = dir.join("never-created-home");
    let work = dir.join("work");
    fs::create_dir_all(&work).unwrap();

    // 1. None of these commands may create CROW_HOME or a lock file.
    for args in [
        vec!["--version"],
        vec!["--help"],
        vec!["help"],
        vec!["help", "build"],
        vec!["schema"],
        vec!["schema", "--json"],
        vec!["schema", "-o", "out/crow.schema.json"],
    ] {
        let out = Command::new(crow_bin())
            .args(&args)
            .current_dir(&work)
            .env("CROW_HOME", &crow_home)
            .output()
            .expect("spawn crow");
        assert!(
            out.status.success(),
            "crow {:?} failed: stderr={}",
            args,
            String::from_utf8_lossy(&out.stderr)
        );
        assert!(
            !crow_home.exists(),
            "crow {:?} must not create CROW_HOME or touch daemon lock",
            args
        );
    }

    // Verify `crow schema` output is valid pretty-printed Draft 2020-12 JSON Schema.
    let written = fs::read_to_string(work.join("out/crow.schema.json")).unwrap();
    assert!(
        written.lines().count() > 100,
        "schema should be pretty-printed"
    );
    let parsed = json::parse(&written).expect("valid JSON schema");
    assert_eq!(
        parsed.get("$schema").and_then(JsonValue::as_str),
        Some("https://json-schema.org/draft/2020-12/schema")
    );

    // 2. Even if another process holds `daemon-spawn.lock` exclusively, offline commands succeed
    // immediately without blocking or failing.
    let lock_path = discovery::daemon_spawn_lock_path(&crow_home);
    let _held = DaemonLock::acquire(&lock_path, Duration::from_secs(1)).unwrap();

    for args in [
        vec!["schema"],
        vec!["schema", "--json"],
        vec!["--version"],
        vec!["--help"],
        vec!["help"],
    ] {
        let out = Command::new(crow_bin())
            .args(&args)
            .current_dir(&work)
            .env("CROW_HOME", &crow_home)
            .output()
            .expect("spawn crow while lock held");
        assert!(
            out.status.success(),
            "crow {:?} failed while daemon lock held: stderr={}",
            args,
            String::from_utf8_lossy(&out.stderr)
        );
    }

    let _ = fs::remove_dir_all(&dir);
}

/// Two concurrent `crow` processes racing on a cold `CROW_HOME` must not fail with EEXIST; the
/// second process waits with "Waiting for another crow command…" and connects once the first
/// process finishes starting the daemon.
#[cfg(unix)]
#[test]
fn two_processes_racing_on_daemon_lock_wait_with_status_and_both_succeed() {
    use std::os::unix::fs::PermissionsExt;

    let dir = temp_dir("race2");
    let crow_home = dir.join("h");
    let fake_jdk = dir.join("jdk");
    let fake_bin = fake_jdk.join("bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let fake_java = fake_bin.join("java");

    // Fake daemon: sleeps 350ms before publishing daemon.json (simulating cold JVM startup) so
    // the second `crow` process definitely contends on `daemon-spawn.lock`, then serves 4
    // HELLO + daemon/ping connections and exits.
    let script = r#"#!/usr/bin/env python3
import fcntl, json, os, socket, struct, time

crow_home = os.environ["CROW_HOME"]
sock_path = os.path.join(crow_home, "daemon.sock")
json_path = os.path.join(crow_home, "daemon.json")
token = "c" * 64

time.sleep(0.35)
if os.path.exists(sock_path):
    os.unlink(sock_path)
srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
srv.bind(sock_path)
srv.listen(8)
tmp_json = json_path + ".tmp"
with open(tmp_json, "w") as f:
    json.dump({
        "protocolVersion": 1,
        "transport": "unix",
        "endpoint": sock_path,
        "token": token,
        "pid": os.getpid(),
        "crowVersion": "0.1.0",
    }, f)
os.replace(tmp_json, json_path)

def read_exact(conn, n):
    buf = b""
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            raise EOFError()
        buf += chunk
    return buf

srv.settimeout(5.0)
for _ in range(4):
    try:
        conn, _ = srv.accept()
    except socket.timeout:
        break
    try:
        conn.settimeout(2.0)
        hdr = read_exact(conn, 9)
        plen, ch, sid = struct.unpack(">IBI", hdr)
        payload = read_exact(conn, plen)
        assert ch == 0 and payload[4:].decode() == token
        ok_payload = struct.pack(">I", 1)
        conn.sendall(struct.pack(">IBI", len(ok_payload), 0, 0) + ok_payload)
        try:
            hdr = read_exact(conn, 9)
            plen, ch, sid = struct.unpack(">IBI", hdr)
            req = json.loads(read_exact(conn, plen).decode())
            resp = json.dumps({"jsonrpc": "2.0", "id": req["id"], "result": {"pong": True, "ok": True}}).encode()
            conn.sendall(struct.pack(">IBI", len(resp), 1, sid) + resp)
        except (EOFError, socket.timeout):
            pass
    finally:
        conn.close()
srv.close()
"#;
    fs::write(&fake_java, script).unwrap();
    fs::set_permissions(&fake_java, fs::Permissions::from_mode(0o755)).unwrap();
    fs::write(fake_jdk.join("release"), "JAVA_VERSION=\"17.0.10\"\n").unwrap();

    // Also hold `daemon-spawn.lock` briefly in this process before spawning the second process to
    // deterministically exercise the lock-contention wait status line, AND test a 2-process race.
    let spawn_start = |home: &Path, jdk: &Path| {
        Command::new(crow_bin())
            .args(["daemon", "start"])
            .env("CROW_HOME", home)
            .env("JAVA_HOME", jdk)
            .env("CROW_DAEMON_CP", "/tmp/fake-daemon.jar")
            .env("NO_COLOR", "1")
            .output()
            .expect("spawn crow daemon start")
    };

    // Part A: Deterministic two-process race on fresh non-existent CROW_HOME.
    let h1 = crow_home.clone();
    let j1 = fake_jdk.clone();
    let p1 = thread::spawn(move || spawn_start(&h1, &j1));
    // Stagger slightly so p1 holds the lock while spawning fake_java and p2 contends on it.
    thread::sleep(Duration::from_millis(60));
    let h2 = crow_home.clone();
    let j2 = fake_jdk.clone();
    let p2 = thread::spawn(move || spawn_start(&h2, &j2));

    let out1 = p1.join().unwrap();
    let out2 = p2.join().unwrap();
    let err1 = String::from_utf8_lossy(&out1.stderr);
    let err2 = String::from_utf8_lossy(&out2.stderr);
    let stdout1 = String::from_utf8_lossy(&out1.stdout);
    let stdout2 = String::from_utf8_lossy(&out2.stdout);

    assert!(
        out1.status.success(),
        "first crow process failed: stdout={stdout1} stderr={err1}"
    );
    assert!(
        out2.status.success(),
        "second crow process failed: stdout={stdout2} stderr={err2}"
    );
    assert!(
        !err1.contains("File exists") && !err2.contains("File exists"),
        "must never fail with EEXIST: err1={err1} err2={err2}"
    );
    assert!(
        err1.contains("Waiting for another crow command")
            || err2.contains("Waiting for another crow command"),
        "waiting process must print waiting status line:\nerr1={err1}\nerr2={err2}"
    );

    let _ = fs::remove_dir_all(&dir);
}
