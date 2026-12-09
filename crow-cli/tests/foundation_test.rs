//! Slice 1 Foundation tests:
//! - Pure-function rendering snapshots over fake terminals (width, color, UTF-8/ASCII)
//! - Table tests for CommandSpec parsing, global flags, and did-you-mean suggestions
//! - JSON contract (`ok`, unified error envelope, NDJSON for `crow dev --json`, `mcp`/`lsp` reject `--json`)
//! - Exit codes 0 / 1 / 2 / 3 / 130

use std::fs;
use std::net::TcpListener;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::thread;
use std::time::Duration;

use crow_cli::cli::{self, CROW_VERSION};
use crow_cli::doctor::{DoctorCheck, DoctorReport};
use crow_cli::error::CliError;
use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
use crow_cli::progress;
use crow_cli::protocol::{self, Frame, CHANNEL_HELLO, CHANNEL_RPC, PROTOCOL_VERSION};
use crow_cli::style::{strip_ansi, visible_width, Style};
use crow_cli::term::{
    TermCaps, TermProfile, EXIT_DAEMON_STOPPED, EXIT_FAILED, EXIT_OK, EXIT_USAGE,
};

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(tag: &str) -> PathBuf {
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!("crow-fnd-{tag}-{}-{n}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn snapshot_quick_start_over_fake_terminals() {
    let plain = cli::render_quick_start(TermProfile::plain(80));
    assert_eq!(
        plain,
        format!(
            "crow {CROW_VERSION} — create, build, test, and hot-reload native Android apps.\n\
             Get started: crow new <app> · crow dev · crow test\n\
             Run 'crow --help' for all commands, or 'crow <command> --help' for details."
        )
    );
    assert_eq!(
        plain.lines().count(),
        3,
        "quick start must be exactly 3 lines"
    );

    let ascii = cli::render_quick_start(TermProfile::ascii(80));
    assert_eq!(
        ascii,
        format!(
            "crow {CROW_VERSION} — create, build, test, and hot-reload native Android apps.\n\
             Get started: crow new <app> | crow dev | crow test\n\
             Run 'crow --help' for all commands, or 'crow <command> --help' for details."
        )
    );

    let rich = cli::render_quick_start(TermProfile::rich(80));
    assert!(
        rich.contains("\x1b["),
        "rich quick start must include ANSI color codes"
    );
    assert_eq!(
        strip_ansi(&rich),
        plain,
        "stripped rich quick start must match plain"
    );
}

#[test]
fn snapshot_root_help_groups_examples_globals_and_no_telemetry() {
    let plain = cli::render_help_with_profile(None, TermProfile::plain(80));
    let rich = cli::render_help_with_profile(None, TermProfile::rich(80));
    assert!(rich.contains("\x1b[1;36m"));
    assert_eq!(strip_ansi(&rich), plain);

    for expected in [
        "Create & develop:",
        "Build & test:",
        "Inspect & editor:",
        "Environment:",
        "Global options:",
        "Examples:",
        "--json",
        "-q, --quiet",
        "-v, --verbose",
        "--no-color",
        "-C, --project <dir>",
        "-y, --yes",
        "-h, --help",
        "-V, --version",
        "skills <cmd>",
        "No telemetry; Crow only connects to the network when a command needs it.",
    ] {
        assert!(
            plain.contains(expected),
            "root help missing '{expected}':\n{plain}"
        );
    }

    // Check jargon removed per audit/CLI.md.
    for forbidden in ["thin native launcher", "LNode", "optionally watch"] {
        assert!(
            !plain.contains(forbidden),
            "root help should not contain '{forbidden}':\n{plain}"
        );
    }
}

#[test]
fn snapshot_command_help_client_configs_and_skills_flags() {
    let mcp_help = cli::render_help_with_profile(Some("mcp"), TermProfile::plain(80));
    assert!(mcp_help.contains("\"mcpServers\""));
    assert!(mcp_help.contains("crow_hot_reload"));
    assert!(
        !mcp_help.contains("--json"),
        "mcp help must not advertise --json:\n{mcp_help}"
    );

    let lsp_help = cli::render_help_with_profile(Some("lsp"), TermProfile::plain(80));
    assert!(lsp_help.contains("crow lsp"));
    assert!(
        !lsp_help.contains("--json"),
        "lsp help must not advertise --json:\n{lsp_help}"
    );

    let new_help = cli::render_help_with_profile(Some("new"), TermProfile::plain(80));
    assert!(new_help.contains("--no-skills"));
    assert!(new_help.contains("--design-system none|material3|lens"));

    let skills_help = cli::render_help_with_profile(Some("skills"), TermProfile::plain(80));
    assert!(skills_help.contains("list"));
    assert!(skills_help.contains("add [name...]"));
    assert!(skills_help.contains("update"));
    assert!(skills_help.contains("replaced") && skills_help.contains("git"));
}

#[test]
fn snapshot_error_and_doctor_rendering_over_fake_terminals() {
    let err = CliError::usage("Unknown option '--releas' for 'crow build'")
        .with_help("Did you mean '--release'?")
        .with_docs("https://crow.build/docs/cli#build");

    assert_eq!(
        Style::new(TermProfile::plain(80)).render_error(&err),
        "\
error: Unknown option '--releas' for 'crow build'
  = help: Did you mean '--release'?
  = docs: https://crow.build/docs/cli#build"
    );

    let rich_err = Style::new(TermProfile::rich(80)).render_error(&err);
    assert!(rich_err.contains("\x1b[1;31merror:\x1b[0m"));
    assert_eq!(
        strip_ansi(&rich_err),
        Style::new(TermProfile::plain(80)).render_error(&err)
    );

    let report = DoctorReport {
        checks: vec![
            DoctorCheck {
                name: "java".into(),
                ok: true,
                detail: "Java 21.0.2".into(),
                hint: None,
            },
            DoctorCheck {
                name: "Android SDK".into(),
                ok: false,
                detail: "Not found".into(),
                hint: Some("Set ANDROID_HOME".into()),
            },
        ],
    };

    assert_eq!(
        report.format_table_styled(TermProfile::plain(80)),
        "\
Crow Doctor
  ✓ java         Java 21.0.2
  ✗ Android SDK  Not found
    = help: Set ANDROID_HOME"
    );
    assert_eq!(
        report.format_table_styled(TermProfile::ascii(80)),
        "\
Crow Doctor
  + java         Java 21.0.2
  x Android SDK  Not found
    = help: Set ANDROID_HOME"
    );
    let rich_doc = report.format_table_styled(TermProfile::rich(80));
    assert!(rich_doc.contains("\x1b[32m✓\x1b[0m"));
    assert!(rich_doc.contains("\x1b[31m✗\x1b[0m"));
    assert_eq!(
        strip_ansi(&rich_doc),
        report.format_table_styled(TermProfile::plain(80))
    );

    // Doctor JSON includes structured error object when failing.
    let doc_json = report.to_json();
    assert_eq!(doc_json.get("ok").and_then(JsonValue::as_bool), Some(false));
    let doc_err = doc_json.get("error").unwrap();
    assert_eq!(
        doc_err.get("kind").and_then(JsonValue::as_str),
        Some("doctor_failed")
    );
}

#[test]
fn snapshot_narrow_terminal_truncation_never_wraps() {
    for width in [40usize, 50, 60] {
        for profile in [
            TermProfile::plain(width),
            TermProfile::rich(width),
            TermProfile::ascii(width),
        ] {
            let line = progress::render_frame(
                "Compiling 18 Kotlin files with the Crow K2 compiler plugin in parallel",
                65,
                Duration::from_millis(900),
                0,
                profile,
            );
            assert!(
                visible_width(&line) <= width,
                "width={width}, profile={profile:?}, visible={} line={line:?}",
                visible_width(&line)
            );
        }
    }
}

#[test]
fn json_contract_and_exit_codes_for_cli_commands_and_parse_errors() {
    let dir = temp_dir("json-contract");

    // 1. `--version --json` and `--json --version` -> exit 0, {"ok":true,"version":...}
    for argv in [
        &["--version", "--json"][..],
        &["--json", "--version"][..],
        &["-V", "--json"][..],
        &["version", "--json"][..],
    ] {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let code = crow_cli::run(argv, &mut out, &mut err);
        assert_eq!(code, EXIT_OK, "argv={argv:?}");
        assert!(
            err.is_empty(),
            "argv={argv:?} wrote stderr: {}",
            String::from_utf8_lossy(&err)
        );
        let v = json::parse(String::from_utf8(out).unwrap().trim()).unwrap();
        assert_eq!(v.get("ok").and_then(JsonValue::as_bool), Some(true));
        assert_eq!(
            v.get("version").and_then(JsonValue::as_str),
            Some(CROW_VERSION)
        );
    }

    // 2. Parse errors with `--json` (before OR after typo) -> exit 2, single JSON object on stdout.
    for argv in [
        &["--json", "buidl"][..],
        &["buidl", "--json"][..],
        &["--json", "help", "buidl"][..],
        &["build", "--releas", "--json"][..],
    ] {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let code = crow_cli::run(argv, &mut out, &mut err);
        assert_eq!(code, EXIT_USAGE, "argv={argv:?}");
        assert!(
            err.is_empty(),
            "JSON parse error must not write stderr for {argv:?}"
        );
        let stdout = String::from_utf8(out).unwrap();
        let v = json::parse(stdout.trim())
            .unwrap_or_else(|e| panic!("invalid JSON for {argv:?}: {stdout} ({e})"));
        assert_eq!(v.get("ok").and_then(JsonValue::as_bool), Some(false));
        let err_obj = v.get("error").unwrap();
        assert_eq!(
            err_obj.get("kind").and_then(JsonValue::as_str),
            Some("usage")
        );
        assert!(
            err_obj
                .get("help")
                .and_then(JsonValue::as_str)
                .unwrap_or("")
                .contains("Did you mean"),
            "expected suggestion in JSON error help for {argv:?}: {stdout}"
        );
    }

    // 3. `crow help unknown` -> exit 2 with error on stderr.
    {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let code = crow_cli::run(&["help", "unknown"], &mut out, &mut err);
        assert_eq!(code, EXIT_USAGE);
        assert!(out.is_empty());
        assert!(String::from_utf8(err)
            .unwrap()
            .contains("error: Unknown help topic 'unknown'"));
    }

    // 4. `crow mcp --json` and `crow lsp --json` -> exit 2, stdout empty (protocol-safe).
    for argv in [
        &["mcp", "--json"][..],
        &["--json", "mcp"][..],
        &["lsp", "--json"][..],
        &["--json", "lsp"][..],
    ] {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let code = crow_cli::run(argv, &mut out, &mut err);
        assert_eq!(code, EXIT_USAGE, "argv={argv:?}");
        assert!(out.is_empty(), "{argv:?} must keep stdout completely empty");
        assert!(String::from_utf8(err)
            .unwrap()
            .contains("does not support --json"));
    }

    // 5. `crow daemon status` when stopped -> exit 3, and `--json` returns {"ok":true,"running":false}.
    {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let parsed = cli::parse_args(&["daemon", "status"]).unwrap();
        let code = crow_cli::execute(parsed, &dir, &dir, &mut out, &mut err);
        assert_eq!(code, EXIT_DAEMON_STOPPED);
        assert!(String::from_utf8(out).unwrap().contains("stopped"));
    }
    {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let parsed = cli::parse_args(&["daemon", "status", "--json"]).unwrap();
        let code = crow_cli::execute(parsed, &dir, &dir, &mut out, &mut err);
        assert_eq!(code, EXIT_DAEMON_STOPPED);
        let v = json::parse(String::from_utf8(out).unwrap().trim()).unwrap();
        assert_eq!(v.get("ok").and_then(JsonValue::as_bool), Some(true));
        assert_eq!(v.get("running").and_then(JsonValue::as_bool), Some(false));
    }

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn daemon_rpc_error_envelope_and_dev_ndjson_streaming_match_contract() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let token = "9".repeat(64);
    let dir = temp_dir("daemon-json");

    let daemon_doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
        .str_field("transport", "tcp")
        .str_field("endpoint", addr.to_string())
        .str_field("token", &token)
        .int_field("pid", i64::from(std::process::id()))
        .build();
    fs::write(dir.join("daemon.json"), daemon_doc.to_json_string()).unwrap();

    let server = thread::spawn(move || {
        // Request 1: build/android returns JSON-RPC error with structured daemon `data` envelope.
        {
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
                        .int_field("code", -32000)
                        .str_field("message", "No crow.jsonc found")
                        .field(
                            "data",
                            JsonObjectBuilder::new()
                                .str_field("kind", "no_manifest")
                                .str_field("message", "No crow.jsonc found")
                                .str_field("help", "Run 'crow new <name>' to create a project.")
                                .build(),
                        )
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
        }

        // Request 2: live/dev streams progress + log notifications, then exits cleanly -> NDJSON.
        {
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

            let note1 = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .str_field("method", "build/progress")
                .field(
                    "params",
                    JsonObjectBuilder::new()
                        .str_field("message", "Compiling")
                        .int_field("percent", 50)
                        .build(),
                )
                .build();
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_RPC,
                    stream_id: 1,
                    payload: note1.to_json_string().into_bytes(),
                },
            )
            .unwrap();

            let note2 = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .str_field("method", "live/log")
                .field(
                    "params",
                    JsonObjectBuilder::new()
                        .str_field("stream", "stdout")
                        .str_field("line", "Reloaded 1 class")
                        .build(),
                )
                .build();
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_RPC,
                    stream_id: 1,
                    payload: note2.to_json_string().into_bytes(),
                },
            )
            .unwrap();

            let resp = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .int_field("id", id)
                .field(
                    "result",
                    JsonObjectBuilder::new()
                        .bool_field("ok", true)
                        .int_field("exitCode", 0)
                        .str_field("output", "crow dev stopped")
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
        }
    });

    // 1. Daemon RPC error unwrapped into exact CLI error envelope.
    {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let parsed = cli::parse_args(&["build", "--json"]).unwrap();
        let caps = TermCaps::non_interactive_plain(true);
        let rc = crow_cli::execute_with_caps(parsed, &dir, &dir, &caps, &mut out, &mut err);
        assert_eq!(rc, EXIT_FAILED);
        let v = json::parse(String::from_utf8(out).unwrap().trim()).unwrap();
        assert_eq!(v.get("ok").and_then(JsonValue::as_bool), Some(false));
        let e = v.get("error").unwrap();
        assert_eq!(
            e.get("kind").and_then(JsonValue::as_str),
            Some("no_manifest")
        );
        assert_eq!(
            e.get("help").and_then(JsonValue::as_str),
            Some("Run 'crow new <name>' to create a project.")
        );
    }

    // 2. `crow dev --json` emits one JSON object per line (NDJSON).
    {
        fs::write(dir.join("crow.jsonc"), "{\n  \"name\": \"demo\"\n}\n").unwrap();
        let fake_sdk = dir.join("sdk");
        let fake_adb = fake_sdk.join("platform-tools/adb");
        fs::create_dir_all(fake_adb.parent().unwrap()).unwrap();
        fs::write(
            &fake_adb,
            "#!/bin/sh\necho 'List of devices attached'\necho 'emulator-5554\tdevice model:Pixel_8'\n",
        )
        .unwrap();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&fake_adb, fs::Permissions::from_mode(0o755)).unwrap();
        }
        fs::write(
            dir.join("local.properties"),
            format!("sdk.dir={}\n", fake_sdk.display()),
        )
        .unwrap();

        let mut out = Vec::new();
        let mut err = Vec::new();
        let parsed = cli::parse_args(&["dev", "--json"]).unwrap();
        let rc = crow_cli::execute(parsed, &dir, &dir, &mut out, &mut err);
        assert_eq!(rc, EXIT_OK);
        let text = String::from_utf8(out).unwrap();
        let lines: Vec<&str> = text.lines().collect();
        assert_eq!(lines.len(), 3, "expected 3 NDJSON lines, got:\n{text}");
        let l0 = json::parse(lines[0]).unwrap();
        let l1 = json::parse(lines[1]).unwrap();
        let l2 = json::parse(lines[2]).unwrap();
        assert_eq!(
            l0.get("event").and_then(JsonValue::as_str),
            Some("progress")
        );
        assert_eq!(l1.get("event").and_then(JsonValue::as_str), Some("log"));
        assert_eq!(l2.get("ok").and_then(JsonValue::as_bool), Some(true));
    }

    server.join().unwrap();
    let _ = fs::remove_dir_all(&dir);
}
