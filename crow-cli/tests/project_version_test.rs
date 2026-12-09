//! A project pinned to another Crow version (`"crow"` in crow.jsonc) than this crow: warned
//! about before `crow build`, updated with `-y`, and left alone when it matches.

use std::fs;
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::thread;

use crow_cli::cli::{self, CROW_VERSION};
use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
use crow_cli::protocol::{self, Frame, CHANNEL_HELLO, CHANNEL_RPC, PROTOCOL_VERSION};
use crow_cli::term::TermCaps;

fn temp_dir(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("crow-pvt-{tag}-{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

/// A fake daemon serving `connections` requests, answering by method; returns the methods seen.
fn fake_daemon(
    home: &Path,
    relation: &'static str,
    connections: usize,
) -> thread::JoinHandle<Vec<String>> {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
        .str_field("transport", "tcp")
        .str_field("endpoint", listener.local_addr().unwrap().to_string())
        .str_field("token", "7".repeat(64))
        .int_field("pid", i64::from(std::process::id()))
        .build();
    fs::write(home.join("daemon.json"), doc.to_json_string()).unwrap();
    let seen = Arc::new(Mutex::new(Vec::new()));
    let seen_out = Arc::clone(&seen);
    thread::spawn(move || {
        // A missing request fails the test's assertions instead of hanging it.
        listener.set_nonblocking(true).unwrap();
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
        for _ in 0..connections {
            let accepted = loop {
                match listener.accept() {
                    Ok((conn, _)) => break Some(conn),
                    Err(_) if std::time::Instant::now() < deadline => {
                        thread::sleep(std::time::Duration::from_millis(10))
                    }
                    Err(_) => break None,
                }
            };
            let Some(mut conn) = accepted else { break };
            conn.set_nonblocking(false).unwrap();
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
            let method = parsed
                .get("method")
                .and_then(JsonValue::as_str)
                .unwrap()
                .to_string();
            seen.lock().unwrap().push(method.clone());
            let change = JsonObjectBuilder::new()
                .str_field("key", "crow")
                .str_field("from", "0.0.1")
                .str_field("to", CROW_VERSION)
                .build();
            let result = match method.as_str() {
                "project/version" | "project/update-version" => JsonObjectBuilder::new()
                    .bool_field("ok", true)
                    .str_field("manifestFile", "/x/crow.jsonc")
                    .str_field("projectVersion", "0.0.1")
                    .str_field("toolchainVersion", CROW_VERSION)
                    .str_field("relation", relation)
                    .field(
                        "changes",
                        JsonValue::Array(if relation == "older" {
                            vec![change]
                        } else {
                            vec![]
                        }),
                    )
                    .build(),
                _ => JsonObjectBuilder::new()
                    .bool_field("ok", true)
                    .int_field("exitCode", 0)
                    .str_field("output", "built")
                    .build(),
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
                    stream_id: 1,
                    payload: resp.to_json_string().into_bytes(),
                },
            )
            .unwrap();
        }
        let seen = seen_out.lock().unwrap().clone();
        seen
    })
}

fn build(dir: &Path, yes: bool) -> (i32, String) {
    let mut caps = TermCaps::non_interactive_plain(false);
    caps.yes = yes;
    let mut out = Vec::new();
    let mut err = Vec::new();
    let parsed = cli::parse_args(&["build"]).unwrap();
    let rc = crow_cli::execute_with_caps(parsed, dir, dir, &caps, &mut out, &mut err);
    (rc, String::from_utf8(err).unwrap())
}

#[test]
fn an_older_project_is_warned_about_without_a_terminal() {
    let dir = temp_dir("older");
    fs::write(
        dir.join("crow.jsonc"),
        "{ \"name\": \"a\", \"crow\": \"0.0.1\", // pinned\n}",
    )
    .unwrap();
    let server = fake_daemon(&dir, "older", 2);
    let (rc, err) = build(&dir, false);
    assert_eq!(rc, 0, "{err}");
    assert_eq!(
        server.join().unwrap(),
        vec!["project/version", "build/android"]
    );
    assert!(
        err.contains(&format!(
            "warning: this project uses Crow 0.0.1, but this crow is {CROW_VERSION}"
        )),
        "{err}"
    );
    assert!(
        err.contains(&format!(
            "= help: crow upgrade project updates crow.jsonc (crow 0.0.1 → {CROW_VERSION})"
        )),
        "{err}"
    );
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn yes_updates_an_older_project_before_building() {
    let dir = temp_dir("yes");
    fs::write(
        dir.join("crow.jsonc"),
        "{ \"name\": \"a\", \"crow\": \"0.0.1\" }",
    )
    .unwrap();
    let server = fake_daemon(&dir, "older", 3);
    let (rc, err) = build(&dir, true);
    assert_eq!(rc, 0, "{err}");
    assert_eq!(
        server.join().unwrap(),
        vec!["project/version", "project/update-version", "build/android"]
    );
    assert!(
        err.contains(&format!("Updated crow.jsonc: crow 0.0.1 → {CROW_VERSION}")),
        "{err}"
    );
    assert!(!err.contains("warning:"), "{err}");
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn a_newer_project_is_told_to_upgrade_crow_and_never_rewritten() {
    let dir = temp_dir("newer");
    fs::write(
        dir.join("crow.jsonc"),
        "{ \"name\": \"a\", \"crow\": \"0.0.1\" }",
    )
    .unwrap();
    let server = fake_daemon(&dir, "newer", 2);
    let (rc, err) = build(&dir, true);
    assert_eq!(rc, 0, "{err}");
    assert_eq!(
        server.join().unwrap(),
        vec!["project/version", "build/android"]
    );
    assert!(err.contains("crow upgrade 0.0.1 installs it"), "{err}");
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn a_matching_project_costs_no_extra_daemon_call() {
    let dir = temp_dir("same");
    fs::write(
        dir.join("crow.jsonc"),
        format!("{{ \"name\": \"a\", \"crow\": \"{CROW_VERSION}\" }}"),
    )
    .unwrap();
    let server = fake_daemon(&dir, "same", 1);
    let (rc, err) = build(&dir, false);
    assert_eq!(rc, 0, "{err}");
    assert_eq!(server.join().unwrap(), vec!["build/android"]);
    assert!(!err.contains("warning:"), "{err}");
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn upgrade_project_refuses_to_downgrade_a_newer_project() {
    let dir = temp_dir("downgrade");
    fs::write(
        dir.join("crow.jsonc"),
        "{ \"name\": \"a\", \"crow\": \"0.0.1\" }",
    )
    .unwrap();
    let server = fake_daemon(&dir, "newer", 1);
    let caps = TermCaps::non_interactive_plain(false);
    let (mut out, mut err) = (Vec::new(), Vec::new());
    let parsed = cli::parse_args(&["upgrade", "project"]).unwrap();
    let rc = crow_cli::execute_with_caps(parsed, &dir, &dir, &caps, &mut out, &mut err);
    let err = String::from_utf8(err).unwrap();
    assert_ne!(rc, 0, "{err}");
    assert_eq!(server.join().unwrap(), vec!["project/update-version"]);
    assert!(err.contains("newer than this crow"), "{err}");
    assert!(err.contains("crow upgrade 0.0.1 installs it"), "{err}");
    let _ = fs::remove_dir_all(&dir);
}
