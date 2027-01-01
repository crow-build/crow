//! Regression tests for `cli-showcase.md` Area 1 hardening, `DS-33` (`crow daemon sessions`),
//! and `lsp-mcp.md` #18 (loopback `--host` validation).

use std::collections::BTreeMap;
use std::fs;
use std::net::TcpListener;
use std::path::PathBuf;
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};
use std::thread;
use std::time::Duration;

use crow_cli::cli;
use crow_cli::daemon;
use crow_cli::discovery::{self, DaemonInfo, TransportKind};
use crow_cli::doctor::{self, DoctorEnv};
use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
use crow_cli::protocol::{
    self, Frame, RpcOutcome, CHANNEL_HELLO, CHANNEL_RPC, PROTOCOL_VERSION,
};
use crow_cli::transport;

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(tag: &str) -> PathBuf {
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = PathBuf::from(format!("/tmp/crh-hard-{tag}-{}-{n}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

/// lsp-mcp #18: `crow mcp --host` and `crow inspect --host` reject non-loopback hosts upfront (exit 2).
#[test]
fn rejects_non_loopback_host_upfront_for_mcp_and_inspect() {
    for args in [
        vec!["mcp", "--host", "192.168.1.5"],
        vec!["mcp", "--host", "example.com"],
        vec!["inspect", "tree", "--host", "0.0.0.0"],
    ] {
        let err = cli::parse_args(&args).expect_err(&format!("must reject {args:?}"));
        assert_eq!(err.error.exit_code, 2, "{args:?}");
        assert!(
            err.error.message.to_lowercase().contains("loopback"),
            "expected loopback message, got: {}",
            err.error.message
        );
    }
    assert!(cli::parse_args(&["mcp", "--host", "127.0.0.1"]).is_ok());
    assert!(cli::parse_args(&["mcp", "--host", "localhost"]).is_ok());
    assert!(cli::parse_args(&["mcp", "--host", "::1"]).is_ok());
    assert!(cli::parse_args(&["mcp", "--host", "[::1]"]).is_ok());
    assert!(cli::parse_args(&["inspect", "tree", "--host", "localhost"]).is_ok());
}

/// cli-showcase #12: `call_rpc` defaults exit_code to 1 when `result.ok == false` and `exitCode` is absent.
#[test]
fn call_rpc_defaults_exit_code_to_one_when_ok_is_false_without_exit_code() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let token = "c".repeat(64);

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
        let req = protocol::read_frame(&mut conn).unwrap();
        let parsed = json::parse(std::str::from_utf8(&req.payload).unwrap()).unwrap();
        let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
        let resp = JsonObjectBuilder::new()
            .str_field("jsonrpc", "2.0")
            .int_field("id", id)
            .field(
                "result",
                JsonObjectBuilder::new()
                    .bool_field("ok", false)
                    .str_field("output", "something went wrong")
                    .build(),
            )
            .build();
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_RPC,
                stream_id: 1,
                payload: resp.to_json_string().into_bytes(),
            },
        )
        .unwrap();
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
    let outcome = protocol::call_rpc(
        &mut stream,
        1,
        1,
        "build/android",
        JsonObjectBuilder::new().build(),
        |_, _| {},
    )
    .unwrap();
    server.join().unwrap();

    match outcome {
        RpcOutcome::Success { exit_code, .. } => assert_eq!(exit_code, 1),
        other => panic!("expected Success with exit_code=1, got {other:?}"),
    }
}

/// cli-showcase #13: `route_to_daemon` propagates `RpcError` `data.exitCode`.
#[test]
fn route_to_daemon_propagates_rpc_error_data_exit_code() {
    let dir = temp_dir("rpc-err-code");
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let token = "d".repeat(64);

    let doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
        .str_field("transport", "tcp")
        .str_field("endpoint", addr.to_string())
        .str_field("token", &token)
        .int_field("pid", i64::from(std::process::id()))
        .build();
    fs::write(discovery::daemon_json_path(&dir), doc.to_json_string()).unwrap();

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
        let req = protocol::read_frame(&mut conn).unwrap();
        let parsed = json::parse(std::str::from_utf8(&req.payload).unwrap()).unwrap();
        let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
        let resp = JsonObjectBuilder::new()
            .str_field("jsonrpc", "2.0")
            .int_field("id", id)
            .field(
                "error",
                JsonObjectBuilder::new()
                    .int_field("code", -32001)
                    .str_field("message", "bad usage")
                    .field("data", JsonObjectBuilder::new().int_field("exitCode", 2).build())
                    .build(),
            )
            .build();
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_RPC,
                stream_id: 1,
                payload: resp.to_json_string().into_bytes(),
            },
        )
        .unwrap();
    });

    let cmd = cli::parse_args(&["build", "--json"]).unwrap();
    let mut out = Vec::new();
    let mut err = Vec::new();
    let rc = crow_cli::execute(cmd, &dir, &dir, &mut out, &mut err);
    server.join().unwrap();
    assert_eq!(rc, 2, "expected data.exitCode=2 to propagate");

    let _ = fs::remove_dir_all(&dir);
}

/// cli-showcase #8 & #13: `crow doctor` ranks stable build-tools ahead of `-rc1`, requires `aapt2`
/// and `lib/d8.jar` in the same build-tools directory, and returns exit code 1 on failure.
#[test]
fn doctor_sorts_prerelease_below_stable_and_requires_matching_build_tools_dir() {
    let base = temp_dir("doctor-bt");
    let jdk_home = base.join("jdk-21");
    let sdk_dir = base.join("sdk");
    let crow_home = base.join("crow-home");
    let project_dir = base.join("project");

    fs::create_dir_all(&jdk_home).unwrap();
    fs::create_dir_all(sdk_dir.join("platform-tools")).unwrap();
    fs::create_dir_all(sdk_dir.join("platforms/android-36")).unwrap();
    fs::create_dir_all(crow_home.join("lib")).unwrap();
    fs::create_dir_all(&project_dir).unwrap();

    fs::write(jdk_home.join("release"), "JAVA_VERSION=\"21.0.2\"\n").unwrap();
    fs::write(sdk_dir.join("platform-tools/adb"), b"").unwrap();
    fs::write(sdk_dir.join("platforms/android-36/android.jar"), b"").unwrap();
    fs::create_dir_all(sdk_dir.join("licenses")).unwrap();
    fs::write(
        sdk_dir.join("licenses/android-sdk-license"),
        "24333f8a63b6825ea9c5514f83c2829b004d1fee\n",
    )
    .unwrap();
    fs::write(crow_home.join("lib/crow-build-0.1.2.jar"), b"").unwrap();
    fs::write(
        project_dir.join("local.properties"),
        format!("sdk.dir={}\n", sdk_dir.display()),
    )
    .unwrap();

    // 1. Both 36.0.0 and 36.0.0-rc1 exist with complete tools -> stable 36.0.0 MUST win over 36.0.0-rc1.
    for ver in ["36.0.0", "36.0.0-rc1"] {
        let bt = sdk_dir.join("build-tools").join(ver);
        fs::create_dir_all(bt.join("lib")).unwrap();
        fs::write(bt.join("aapt2"), b"").unwrap();
        fs::write(bt.join("lib/d8.jar"), b"").unwrap();
        fs::write(bt.join("apksigner"), b"").unwrap();
    }

    let mut env_vars = BTreeMap::new();
    env_vars.insert("JAVA_HOME".into(), jdk_home.display().to_string());
    let env = DoctorEnv {
        project_dir: project_dir.clone(),
        crow_home: crow_home.clone(),
        env_vars,
        allow_java_exec_fallback: false,
        scan_macos_jvm_dir: false,
        probe_devices: false,
        sdk_dir_override: None,
        compile_sdk_override: None,
    };
    let report = doctor::diagnose(&env);
    assert!(report.all_ok(), "{}", report.format_table());
    let aapt2 = report.checks.iter().find(|c| c.name == "aapt2").unwrap();
    assert!(
        aapt2.detail.contains("build-tools/36.0.0/aapt2"),
        "stable 36.0.0 must sort ahead of 36.0.0-rc1, got: {}",
        aapt2.detail
    );

    // 2. Split tools across different directories (36.0.0 has only aapt2, 35.0.0 has only d8.jar)
    // must NOT give false-green!
    fs::remove_dir_all(sdk_dir.join("build-tools")).unwrap();
    let bt36 = sdk_dir.join("build-tools/36.0.0");
    let bt35 = sdk_dir.join("build-tools/35.0.0");
    fs::create_dir_all(&bt36).unwrap();
    fs::create_dir_all(bt35.join("lib")).unwrap();
    fs::write(bt36.join("aapt2"), b"").unwrap();
    fs::write(bt36.join("apksigner"), b"").unwrap();
    fs::write(bt35.join("lib/d8.jar"), b"").unwrap();

    let split_report = doctor::diagnose(&env);
    assert!(
        !split_report.all_ok(),
        "split aapt2/d8.jar across different build-tools dirs must fail:\n{}",
        split_report.format_table()
    );
    let d8_check = split_report.checks.iter().find(|c| c.name == "d8.jar").unwrap();
    assert!(!d8_check.ok);
    assert!(d8_check.detail.contains("same") || d8_check.detail.contains("single"));

    // 3. `crow doctor` CLI exits 1 when environment checks fail.
    let out = Command::new(env!("CARGO_BIN_EXE_crow"))
        .args(["doctor", "--json", "-C", project_dir.to_str().unwrap()])
        .env("CROW_HOME", &crow_home)
        .env("JAVA_HOME", &jdk_home)
        .env("ANDROID_HOME", &sdk_dir)
        .output()
        .unwrap();
    assert_eq!(out.status.code(), Some(1), "failing doctor must exit 1");

    let _ = fs::remove_dir_all(&base);
}

/// DS-33: `crow daemon sessions` and `crow daemon sessions --stop --port <p>` route cleanly
/// (and report 0 sessions without spawning when daemon is stopped).
#[test]
fn daemon_sessions_lists_and_stops_dev_sessions() {
    let dir = temp_dir("sessions");

    // 1. Stopped daemon: returns exit 0 and 0 sessions without spawning a JVM.
    let cmd_stopped = cli::parse_args(&["daemon", "sessions", "--json"]).unwrap();
    let mut out = Vec::new();
    let mut err = Vec::new();
    let rc = crow_cli::execute(cmd_stopped, &dir, &dir, &mut out, &mut err);
    assert_eq!(rc, 0);
    let parsed = json::parse(String::from_utf8(out).unwrap().trim()).unwrap();
    assert_eq!(parsed.get("count").and_then(JsonValue::as_i64), Some(0));

    // --port without --stop must be rejected with usage exit code 2.
    assert!(cli::parse_args(&["daemon", "sessions", "--port", "19876"]).is_err());

    // 2. Running mock daemon: `sessions` -> `live/sessions`, `sessions --stop --port 19901` -> `live/stop`.
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let token = "e".repeat(64);
    let doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
        .str_field("transport", "tcp")
        .str_field("endpoint", addr.to_string())
        .str_field("token", &token)
        .int_field("pid", i64::from(std::process::id()))
        .build();
    fs::write(discovery::daemon_json_path(&dir), doc.to_json_string()).unwrap();

    // Expect 2 connections: live/sessions and live/stop (no redundant ping when live PID exists).
    let server = thread::spawn(move || {
        for expected in ["live/sessions", "live/stop"] {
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
            let req = protocol::read_frame(&mut conn).unwrap();
            let parsed = json::parse(std::str::from_utf8(&req.payload).unwrap()).unwrap();
            assert_eq!(parsed.get("method").and_then(JsonValue::as_str), Some(expected));
            if expected == "live/stop" {
                assert_eq!(
                    parsed.get("params").and_then(|p| p.get("port")).and_then(JsonValue::as_i64),
                    Some(19901)
                );
            }
            let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
            let result = match expected {
                "live/sessions" => JsonObjectBuilder::new()
                    .bool_field("ok", true)
                    .int_field("exitCode", 0)
                    .int_field("count", 1)
                    .str_field("output", "port=19901")
                    .build(),
                "live/stop" => JsonObjectBuilder::new()
                    .bool_field("ok", true)
                    .int_field("exitCode", 0)
                    .int_field("stopped", 1)
                    .str_field("output", "Stopped 1 dev session (port 19901)")
                    .build(),
                _ => JsonObjectBuilder::new().bool_field("ok", true).bool_field("pong", true).build(),
            };
            let resp = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .int_field("id", id)
                .field("result", result)
                .build();
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_RPC,
                    stream_id: req.stream_id,
                    payload: resp.to_json_string().into_bytes(),
                },
            )
            .unwrap();
        }
    });

    let mut out1 = Vec::new();
    let mut err1 = Vec::new();
    assert_eq!(
        crow_cli::execute(
            cli::parse_args(&["daemon", "sessions"]).unwrap(),
            &dir,
            &dir,
            &mut out1,
            &mut err1
        ),
        0
    );
    assert!(String::from_utf8(out1).unwrap().contains("port=19901"));

    let mut out2 = Vec::new();
    let mut err2 = Vec::new();
    assert_eq!(
        crow_cli::execute(
            cli::parse_args(&["daemon", "sessions", "--stop", "--port", "19901"]).unwrap(),
            &dir,
            &dir,
            &mut out2,
            &mut err2
        ),
        0
    );
    assert!(String::from_utf8(out2).unwrap().contains("Stopped 1 dev session"));

    server.join().unwrap();
    let _ = fs::remove_dir_all(&dir);
}

/// cli-showcase #2: A live daemon that is slow to answer `HELLO` (>2s) must NOT have its
/// `daemon.json` or `daemon.sock` unlinked!
#[cfg(unix)]
#[test]
fn slow_hello_does_not_unlink_healthy_live_daemon_socket() {
    use std::os::unix::net::UnixListener;

    let dir = temp_dir("slow-hello");
    let sock_path = dir.join("daemon.sock");
    let listener = UnixListener::bind(&sock_path).unwrap();
    let token = "f".repeat(64);
    let json_path = discovery::daemon_json_path(&dir);
    let doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
        .str_field("transport", "unix")
        .str_field("endpoint", sock_path.to_string_lossy())
        .str_field("token", &token)
        .int_field("pid", i64::from(std::process::id()))
        .build();
    fs::write(&json_path, doc.to_json_string()).unwrap();

    // Accept connection #1 (fast-path 2s timeout) and connection #2 (lock-held 2s timeout),
    // delaying replies so both time out, then answer connection #3 (the 5s slow-HELLO retry)
    // promptly!
    let server = thread::spawn(move || {
        let mut held = Vec::new();
        for attempt in 0..3 {
            let (mut conn, _) = listener.accept().unwrap();
            if attempt < 2 {
                // Hold open without answering HELLO so client hits read timeout.
                held.push(conn);
            } else {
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
                drop(held);
                break;
            }
        }
    });

    let res = daemon::ensure_daemon_running(&dir);
    server.join().unwrap();
    assert!(
        res.is_ok(),
        "slow HELLO retry must connect without failing: {:?}",
        res.err()
    );
    assert!(json_path.is_file(), "live daemon.json must NOT be unlinked");
    assert!(sock_path.exists(), "live daemon.sock must NOT be unlinked");

    let _ = fs::remove_dir_all(&dir);
}

/// cli-showcase #10 & #13: `crow daemon restart` stops the running daemon and spawns a new one
/// cleanly, and concurrent `ensure_daemon_running` calls serialize cleanly under `daemon-spawn.lock`.
#[cfg(unix)]
#[test]
fn daemon_restart_and_concurrent_ensure_serialize_cleanly() {
    use std::os::unix::fs::PermissionsExt;

    let dir = temp_dir("restart-race");
    let crow_home = dir.join("h");
    fs::create_dir_all(&crow_home).unwrap();

    let fake_jdk = dir.join("jdk");
    let fake_bin = fake_jdk.join("bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let fake_java = fake_bin.join("java");
    // Fake daemon that serves HELLO + daemon/ping + daemon/shutdown, then exits on shutdown.
    let script = r#"#!/usr/bin/env python3
import json, os, socket, struct, sys

crow_home = os.environ["CROW_HOME"]
json_path = os.path.join(crow_home, "daemon.json")
token = "9" * 64

srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
srv.bind(("127.0.0.1", 0))
port = srv.getsockname()[1]
srv.listen(8)

with open(json_path, "w") as f:
    json.dump({
        "protocolVersion": 1,
        "transport": "tcp",
        "endpoint": f"127.0.0.1:{port}",
        "token": token,
        "pid": os.getpid(),
        "crowVersion": "0.1.2",
        "javaHome": "/fake/jdk",
    }, f)

def read_exact(conn, n):
    buf = b""
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            raise EOFError()
        buf += chunk
    return buf

srv.settimeout(10.0)
running = True
while running:
    try:
        conn, _ = srv.accept()
    except socket.timeout:
        break
    try:
        hdr = read_exact(conn, 9)
        plen, ch, sid = struct.unpack(">IBI", hdr)
        payload = read_exact(conn, plen)
        ok_payload = struct.pack(">I", 1)
        conn.sendall(struct.pack(">IBI", len(ok_payload), 0, 0) + ok_payload)
        while True:
            hdr = read_exact(conn, 9)
            plen, ch, sid = struct.unpack(">IBI", hdr)
            req = json.loads(read_exact(conn, plen).decode())
            method = req.get("method")
            if method == "daemon/shutdown":
                resp = json.dumps({"jsonrpc": "2.0", "id": req["id"], "result": {"ok": True, "shuttingDown": True}}).encode()
                conn.sendall(struct.pack(">IBI", len(resp), 1, sid) + resp)
                running = False
                break
            else:
                resp = json.dumps({"jsonrpc": "2.0", "id": req["id"], "result": {"ok": True, "pong": True}}).encode()
                conn.sendall(struct.pack(">IBI", len(resp), 1, sid) + resp)
    except Exception:
        pass
    finally:
        conn.close()
srv.close()
"#;
    fs::write(&fake_java, script).unwrap();
    fs::set_permissions(&fake_java, fs::Permissions::from_mode(0o755)).unwrap();

    // 1. Two concurrent `crow daemon start --json` processes must serialize on daemon-spawn.lock
    // and both converge on the exact same daemon PID.
    let run_cli = |args: &[&str]| {
        Command::new(env!("CARGO_BIN_EXE_crow"))
            .args(args)
            .env("CROW_HOME", &crow_home)
            .env("JAVA_HOME", &fake_jdk)
            .env("CROW_DAEMON_CP", "/dummy/cp.jar")
            .output()
            .unwrap()
    };

    let ch1 = crow_home.clone();
    let jdk1 = fake_jdk.clone();
    let t1 = thread::spawn(move || {
        Command::new(env!("CARGO_BIN_EXE_crow"))
            .args(["daemon", "start", "--json"])
            .env("CROW_HOME", &ch1)
            .env("JAVA_HOME", &jdk1)
            .env("CROW_DAEMON_CP", "/dummy/cp.jar")
            .output()
            .unwrap()
    });
    let out2 = run_cli(&["daemon", "start", "--json"]);
    let out1 = t1.join().unwrap();
    assert!(out1.status.success(), "t1 failed: {}", String::from_utf8_lossy(&out1.stderr));
    assert!(out2.status.success(), "t2 failed: {}", String::from_utf8_lossy(&out2.stderr));
    let p1 = json::parse(String::from_utf8_lossy(&out1.stdout).trim()).unwrap();
    let p2 = json::parse(String::from_utf8_lossy(&out2.stdout).trim()).unwrap();
    let pid1 = p1.get("pid").and_then(JsonValue::as_i64).unwrap();
    let pid2 = p2.get("pid").and_then(JsonValue::as_i64).unwrap();
    assert_eq!(pid1, pid2, "concurrent starts must share one daemon PID");

    // 2. `crow daemon status --json` includes `javaHome`.
    let status_out = run_cli(&["daemon", "status", "--json"]);
    assert!(
        status_out.status.success(),
        "status failed: {}",
        String::from_utf8_lossy(&status_out.stdout)
    );
    let status_json = json::parse(String::from_utf8_lossy(&status_out.stdout).trim()).unwrap();
    assert_eq!(
        status_json.get("javaHome").and_then(JsonValue::as_str),
        Some("/fake/jdk")
    );

    // 3. `crow daemon restart --json` cleanly replaces pid1 with a new pid3.
    let restart_out = run_cli(&["daemon", "restart", "--json"]);
    assert!(
        restart_out.status.success(),
        "restart failed: {}",
        String::from_utf8_lossy(&restart_out.stderr)
    );
    let restart_json = json::parse(String::from_utf8_lossy(&restart_out.stdout).trim()).unwrap();
    let pid3 = restart_json.get("pid").and_then(JsonValue::as_i64).unwrap();
    assert_ne!(pid3, pid1, "restart must spawn a new daemon PID");

    // Cleanly stop the restarted fake daemon before removing temp dir.
    let _ = run_cli(&["daemon", "stop"]);
    let _ = fs::remove_dir_all(&dir);
}

/// A daemon too busy to answer in time is still running; `status` and `doctor` must not call it
/// stopped.
#[test]
fn status_waits_for_a_live_daemon_that_is_slow_to_answer() {
    let dir = temp_dir("slow-status");
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
        .str_field("transport", "tcp")
        .str_field("endpoint", listener.local_addr().unwrap().to_string())
        .str_field("token", &"e".repeat(64))
        .int_field("pid", i64::from(std::process::id()))
        .build();
    fs::write(discovery::daemon_json_path(&dir), doc.to_json_string()).unwrap();

    // Detached: with a probe that gives up after one try, nobody makes the second connection.
    thread::spawn(move || {
        let (_unanswered, _) = listener.accept().unwrap();
        let (mut conn, _) = listener.accept().unwrap();
        let _ = protocol::read_frame(&mut conn).unwrap();
        let hello = Frame {
            channel_kind: CHANNEL_HELLO,
            stream_id: 0,
            payload: PROTOCOL_VERSION.to_be_bytes().to_vec(),
        };
        protocol::write_frame(&mut conn, &hello).unwrap();
        let req = protocol::read_frame(&mut conn).unwrap();
        let parsed = json::parse(std::str::from_utf8(&req.payload).unwrap()).unwrap();
        let resp = JsonObjectBuilder::new()
            .str_field("jsonrpc", "2.0")
            .int_field("id", parsed.get("id").and_then(JsonValue::as_i64).unwrap())
            .field("result", JsonObjectBuilder::new().bool_field("ok", true).build())
            .build();
        let pong = Frame {
            channel_kind: CHANNEL_RPC,
            stream_id: req.stream_id,
            payload: resp.to_json_string().into_bytes(),
        };
        protocol::write_frame(&mut conn, &pong).unwrap();
    });

    let status = daemon::probe_status(&dir);
    assert!(
        matches!(status, daemon::DaemonStatus::Running { .. }),
        "got: {status:?}"
    );
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn handshake_rejected_leaves_live_daemon_discovery_files_intact() {
    let dir = temp_dir("handshake-reject");
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let json_path = discovery::daemon_json_path(&dir);
    let doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
        .str_field("transport", "tcp")
        .str_field("endpoint", addr.to_string())
        .str_field("token", &"f".repeat(64))
        .int_field("pid", i64::from(std::process::id()))
        .build();
    fs::write(&json_path, doc.to_json_string()).unwrap();

    let server = thread::spawn(move || {
        for _ in 0..3 {
            let (mut conn, _) = listener.accept().unwrap();
            let _ = protocol::read_frame(&mut conn).unwrap();
            let mut payload = Vec::new();
            payload.extend_from_slice(&0u32.to_be_bytes());
            payload.extend_from_slice(b"protocol version mismatch");
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_HELLO,
                    stream_id: 0,
                    payload,
                },
            )
            .unwrap();
        }
    });

    // stop_daemon must return Err(Protocol(HandshakeRejected)) and NOT unlink daemon.json
    let stop_res = daemon::stop_daemon(&dir);
    assert!(
        stop_res.is_err(),
        "stop_daemon must fail on HandshakeRejected while PID is alive, got: {stop_res:?}"
    );
    assert!(
        json_path.is_file(),
        "stop_daemon must NOT unlink daemon.json of a live daemon on HandshakeRejected"
    );

    // ensure_daemon_running must also fail cleanly without unlinking daemon.json
    let ensure_res = daemon::ensure_daemon_running(&dir);
    assert!(
        ensure_res.is_err(),
        "ensure_daemon_running must fail on HandshakeRejected while PID is alive"
    );
    assert!(
        json_path.is_file(),
        "ensure_daemon_running must NOT unlink daemon.json of a live daemon on HandshakeRejected"
    );

    server.join().unwrap();
    let _ = fs::remove_dir_all(&dir);
}
