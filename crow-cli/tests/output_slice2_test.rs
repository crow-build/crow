//! Slice 2 ("Output") snapshot and integration tests (`docs/proposal/CLI.md`):
//! - Pure snapshot tests over fake `TermProfile` (width, color, UTF-8/ASCII) for settled steps,
//!   live step frames, daemon logs, build summary, cargo-style compiler & manifest diagnostics,
//!   and per-case `crow test` output.
//! - End-to-end mock-daemon tests for settled steps, `--quiet`, `--verbose`, legacy daemon
//!   compatibility, non-duplicated `Built ... apk` output, manifest/compiler diagnostics in
//!   human & `--json` modes, and per-case `crow test` + empty-filter failure.
//! - Real PTY test (`python3 -c 'import pty'`) for daemon cold-start spinner on TTY stderr and
//!   suppression under `NO_COLOR=1` and piped output.

use std::collections::HashMap;
use std::fs;
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::thread;
use std::time::Duration;

use crow_cli::cli;
use crow_cli::diagnostic::{
    render_diagnostic_with_source, render_diagnostics_with_loader, Diagnostic, DiagnosticSeverity,
};
use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
use crow_cli::progress::{
    render_build_summary, render_daemon_log, render_live_step, render_settled_step,
};
use crow_cli::protocol::{
    self, Frame, StepStatus, CHANNEL_HELLO, CHANNEL_RPC, PROTOCOL_VERSION,
};
use crow_cli::style::{strip_ansi, visible_width};
use crow_cli::term::TermProfile;
use crow_cli::test_output::{render_test_report, TestCase, TestReport};

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(tag: &str) -> PathBuf {
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = PathBuf::from(format!("/tmp/crow-slice2-{tag}-{}-{n}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

struct MockServer {
    crow_home: PathBuf,
    handle: Option<thread::JoinHandle<Vec<JsonValue>>>,
}

impl MockServer {
    /// Spawns a single-request mock TCP daemon that sends `notifications` (each a JSON-RPC
    /// notification object) before returning `response_result` (or `rpc_error` when `is_error`).
    fn spawn(
        tag: &str,
        notifications: Vec<JsonValue>,
        response_payload: JsonValue,
        is_rpc_error: bool,
    ) -> Self {
        let crow_home = temp_dir(tag);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let token = "b".repeat(64);
        let daemon_doc = JsonObjectBuilder::new()
            .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
            .str_field("transport", "tcp")
            .str_field("endpoint", addr.to_string())
            .str_field("token", &token)
            .int_field("pid", i64::from(std::process::id()))
            .build();
        fs::write(crow_home.join("daemon.json"), daemon_doc.to_json_string()).unwrap();

        let handle = thread::spawn(move || {
            let mut seen_requests = Vec::new();
            let Ok((mut stream, _)) = listener.accept() else {
                return seen_requests;
            };
            let _ = protocol::read_frame(&mut stream);
            let _ = protocol::write_frame(
                &mut stream,
                &Frame {
                    channel_kind: CHANNEL_HELLO,
                    stream_id: 0,
                    payload: PROTOCOL_VERSION.to_be_bytes().to_vec(),
                },
            );

            let Ok(req_frame) = protocol::read_frame(&mut stream) else {
                return seen_requests;
            };
            let req_text = String::from_utf8_lossy(&req_frame.payload).into_owned();
            let req_json = json::parse(&req_text).unwrap();
            let req_id = req_json.get("id").cloned().unwrap_or(JsonValue::Int(1));
            seen_requests.push(req_json);

            for note in notifications {
                let _ = protocol::write_frame(
                    &mut stream,
                    &Frame {
                        channel_kind: CHANNEL_RPC,
                        stream_id: req_frame.stream_id,
                        payload: note.to_json_string().into_bytes(),
                    },
                );
            }

            let resp = if is_rpc_error {
                JsonObjectBuilder::new()
                    .str_field("jsonrpc", "2.0")
                    .field("id", req_id)
                    .field("error", response_payload)
                    .build()
            } else {
                JsonObjectBuilder::new()
                    .str_field("jsonrpc", "2.0")
                    .field("id", req_id)
                    .field("result", response_payload)
                    .build()
            };
            let _ = protocol::write_frame(
                &mut stream,
                &Frame {
                    channel_kind: CHANNEL_RPC,
                    stream_id: req_frame.stream_id,
                    payload: resp.to_json_string().into_bytes(),
                },
            );
            seen_requests
        });

        Self {
            crow_home,
            handle: Some(handle),
        }
    }

    fn join(mut self) -> Vec<JsonValue> {
        let reqs = self
            .handle
            .take()
            .map(|h| h.join().unwrap_or_default())
            .unwrap_or_default();
        let _ = fs::remove_dir_all(&self.crow_home);
        reqs
    }
}

fn progress_note(
    phase: &str,
    status: &str,
    message: &str,
    percent: i64,
    duration_ms: Option<i64>,
    count: Option<i64>,
    sub_step: bool,
) -> JsonValue {
    let mut pb = JsonObjectBuilder::new()
        .str_field("phase", phase)
        .str_field("status", status)
        .str_field("message", message)
        .int_field("percent", percent);
    if let Some(d) = duration_ms {
        pb = pb.int_field("durationMs", d);
    }
    if let Some(c) = count {
        pb = pb.int_field("count", c);
    }
    if sub_step {
        pb = pb.bool_field("subStep", true);
    }
    JsonObjectBuilder::new()
        .str_field("jsonrpc", "2.0")
        .str_field("method", "build/progress")
        .field("params", pb.build())
        .build()
}

fn daemon_log_note(message: &str) -> JsonValue {
    let params = JsonObjectBuilder::new()
        .str_field("message", message)
        .build();
    JsonObjectBuilder::new()
        .str_field("jsonrpc", "2.0")
        .str_field("method", "daemon/log")
        .field("params", params)
        .build()
}

// ---------------------------------------------------------------------------
// 1. Pure snapshot tests over fake TermProfile (width, color, UTF-8 / ASCII)
// ---------------------------------------------------------------------------

#[test]
fn snapshot_settled_steps_live_frames_and_build_summary_over_fake_terminals() {
    let rich = TermProfile::rich(80);
    let plain = TermProfile::plain(80);
    let ascii = TermProfile::ascii(80);
    let narrow = TermProfile::plain(34);

    let settled = vec![
        render_settled_step(StepStatus::Done, "Loaded crow.jsonc", Some(12), false, plain),
        render_settled_step(
            StepStatus::Done,
            "Resolved 41 dependencies",
            Some(200),
            false,
            plain,
        ),
        render_settled_step(
            StepStatus::Done,
            "Compiled 18 Kotlin files",
            Some(900),
            false,
            plain,
        ),
        render_settled_step(
            StepStatus::Done,
            "Generated 4 route files",
            Some(18),
            true,
            plain,
        ),
        render_settled_step(
            StepStatus::Failed,
            "Dexing failed",
            Some(320),
            false,
            plain,
        ),
    ];

    let expected_plain = concat!(
        "  ✓ Loaded crow.jsonc                     12ms\n",
        "  ✓ Resolved 41 dependencies              0.2s\n",
        "  ✓ Compiled 18 Kotlin files              0.9s\n",
        "    ✓ Generated 4 route files             18ms\n",
        "  ✗ Dexing failed                         0.3s",
    );
    assert_eq!(settled.join("\n"), expected_plain);

    // Rich color profile strips cleanly to plain and carries semantic ANSI colors.
    let rich_step = render_settled_step(
        StepStatus::Done,
        "Resolved 41 dependencies",
        Some(200),
        false,
        rich,
    );
    assert!(rich_step.contains("\x1b[32m✓\x1b[0m"));
    assert!(rich_step.contains("\x1b[2m0.2s\x1b[0m"));
    assert_eq!(strip_ansi(&rich_step), settled[1]);

    // Live frame + ASCII fallback + narrow width truncation (never wraps).
    let live_rich = render_live_step("Dexing", Duration::from_millis(300), 0, rich);
    assert!(live_rich.contains("\x1b[36m⠋\x1b[0m"));
    assert_eq!(
        strip_ansi(&live_rich),
        "  ⠋ Dexing …                              0.3s"
    );

    let live_ascii = render_live_step("Dexing", Duration::from_millis(300), 1, ascii);
    assert_eq!(
        live_ascii,
        "  \\ Dexing ...                            0.3s"
    );

    let settled_ascii = render_settled_step(StepStatus::Done, "Loaded crow.jsonc", Some(12), false, ascii);
    assert!(settled_ascii.starts_with("  + Loaded crow.jsonc"));
    assert!(settled_ascii.ends_with("12ms"));

    let narrow_line = render_settled_step(
        StepStatus::Done,
        "Compiled 18 Kotlin files with crow-compiler",
        Some(900),
        false,
        narrow,
    );
    assert!(
        visible_width(&narrow_line) < narrow.width,
        "narrow line exceeded width {}: {narrow_line:?}",
        narrow.width
    );
    assert!(narrow_line.contains('…'));
    assert!(narrow_line.ends_with("0.9s"));

    // Verbose daemon log line.
    assert_eq!(render_daemon_log("k2 warm cache hit", plain), "  │ k2 warm cache hit");
    assert_eq!(render_daemon_log("k2 warm cache hit", ascii), "  | k2 warm cache hit");
    let rich_log = render_daemon_log("k2 warm cache hit", rich);
    assert!(rich_log.starts_with("\x1b[2m"));
    assert_eq!(strip_ansi(&rich_log), "  │ k2 warm cache hit");

    // Build summary line.
    let summary = render_build_summary(
        "app-debug.apk",
        Some(3_100_000),
        1_900,
        ".crow/build/android/debug/app-debug.apk",
        plain,
    );
    assert_eq!(
        summary,
        "  ✓ Built app-debug.apk  3.1 MB  in 1.9s   .crow/build/android/debug/app-debug.apk"
    );
}

#[test]
fn snapshot_cargo_style_compiler_and_manifest_diagnostics_over_fake_terminals() {
    let cwd = Path::new("/work/app");
    let kt_path = "/work/app/src/main/kotlin/com/example/app/HomeScreen.kt";
    let manifest_path = "/work/app/crow.jsonc";

    let mut files = HashMap::new();
    files.insert(
        PathBuf::from(kt_path),
        "\
package com.example.app

import crow.runtime.Ui

@Ui
fun HomeScreen() {
\tval label = count.value.toString()
\tText(label)
}
"
        .to_string(),
    );
    files.insert(
        PathBuf::from(manifest_path),
        "\
{
  \"name\": \"demo\",
  \"package\": \"Bad.Pkg\",
  \"android\": {
    \"minSdk\": 35,
    \"targetSdk\": 26
  }
}
"
        .to_string(),
    );

    let diags = vec![
        Diagnostic {
            severity: DiagnosticSeverity::Error,
            file: Some(kt_path.into()),
            line: 7,
            column: 14,
            length: None,
            message: "reading a signal outside a tracking scope".into(),
            code: Some("CR1001".into()),
            help: Some("move the read into a `val label by { … }` or a `@Ui` body".into()),
            docs: None,
        },
        Diagnostic {
            severity: DiagnosticSeverity::Error,
            file: Some(manifest_path.into()),
            line: 6,
            column: 18,
            length: None,
            message: "android.targetSdk: targetSdk (26) must be >= minSdk (35)".into(),
            code: Some("sdk_order".into()),
            help: None,
            docs: None,
        },
    ];

    let plain = render_diagnostics_with_loader(
        &diags,
        cwd,
        None,
        TermProfile::plain(100),
        Some("the build stopped"),
        |p| files.get(p).cloned(),
    );
    let expected = "\
error[CR1001]: reading a signal outside a tracking scope
  --> src/main/kotlin/com/example/app/HomeScreen.kt:7:14
  |
6 | fun HomeScreen() {
7 |     val label = count.value.toString()
  |                 ^^^^^^^^^^^
8 |     Text(label)
  = help: move the read into a `val label by { … }` or a `@Ui` body
  = docs: https://crow.build/docs/reference/diagnostics#cr1001

error[sdk_order]: android.targetSdk: targetSdk (26) must be >= minSdk (35)
  --> crow.jsonc:6:18
  |
5 |     \"minSdk\": 35,
6 |     \"targetSdk\": 26
  |                  ^^
7 |   }
  = help: set `android.targetSdk` and `android.compileSdk` to be >= `android.minSdk`
  = docs: https://crow.build/docs/reference/crow-jsonc

error: 2 errors; the build stopped";
    assert_eq!(plain, expected);

    // Rich profile strips identically back to plain.
    let rich = render_diagnostics_with_loader(
        &diags,
        cwd,
        None,
        TermProfile::rich(100),
        Some("the build stopped"),
        |p| files.get(p).cloned(),
    );
    assert!(rich.contains("\x1b[1;31merror[CR1001]:\x1b[0m"));
    assert!(rich.contains("\x1b[1;31m^^^^^^^^^^^\x1b[0m"));
    assert!(rich.contains("\x1b[36m-->\x1b[0m"));
    assert_eq!(strip_ansi(&rich), plain);

    // Missing source file still renders path:line:col + message cleanly without panicking.
    let missing_file_diag = Diagnostic {
        severity: DiagnosticSeverity::Error,
        file: Some("/work/app/Missing.kt".into()),
        line: 12,
        column: 4,
        length: None,
        message: "Unresolved reference: foo".into(),
        code: None,
        help: None,
        docs: None,
    };
    let no_src = render_diagnostic_with_source(
        &missing_file_diag,
        None,
        cwd,
        None,
        TermProfile::plain(80),
    );
    assert_eq!(
        no_src,
        "error: Unresolved reference: foo\n   --> Missing.kt:12:4"
    );
}

#[test]
fn snapshot_per_case_test_output_over_fake_terminals() {
    let report = TestReport {
        ok: false,
        passed: 2,
        failed: 1,
        skipped: 0,
        duration_ms: 48,
        cases: vec![
            TestCase {
                class_name: "com.example.demo.CounterTest".into(),
                method_name: "counts each tap".into(),
                passed: true,
                skipped: false,
                duration_ms: 23,
                failure_message: None,
                failure_location: None,
            },
            TestCase {
                class_name: "com.example.demo.CounterTest".into(),
                method_name: "resets to zero".into(),
                passed: true,
                skipped: false,
                duration_ms: 11,
                failure_message: None,
                failure_location: None,
            },
            TestCase {
                class_name: "com.example.demo.CounterTest".into(),
                method_name: "rejects negative".into(),
                passed: false,
                skipped: false,
                duration_ms: 14,
                failure_message: Some("AssertionError: expected 0 but was -1".into()),
                failure_location: Some("src/test/kotlin/com/example/demo/CounterTest.kt:27".into()),
            },
        ],
    };

    let plain = render_test_report(&report, false, TermProfile::plain(80));
    let expected_plain = concat!(
        "  ✓ CounterTest › counts each tap               23ms\n",
        "  ✓ CounterTest › resets to zero                11ms\n",
        "  ✗ CounterTest › rejects negative              14ms\n",
        "    AssertionError: expected 0 but was -1\n",
        "    at src/test/kotlin/com/example/demo/CounterTest.kt:27\n",
        "\n",
        "  ✗ 1 failed, 2 passed  in 48ms",
    );
    assert_eq!(plain, expected_plain);

    let rich = render_test_report(&report, false, TermProfile::rich(80));
    assert_eq!(strip_ansi(&rich), plain);

    let ascii = render_test_report(&report, false, TermProfile::ascii(80));
    assert!(ascii.contains("  + CounterTest > counts each tap"));
    assert!(ascii.contains("  x CounterTest > rejects negative"));
    assert!(ascii.contains("  x 1 failed, 2 passed  in 48ms"));

    let quiet = render_test_report(&report, true, TermProfile::plain(80));
    assert!(!quiet.contains("counts each tap"));
    assert!(!quiet.contains("resets to zero"));
    assert!(quiet.contains("rejects negative"));
    assert!(quiet.contains("1 failed, 2 passed  in 48ms"));
}

// ---------------------------------------------------------------------------
// 2. Mock-daemon end-to-end tests (settled steps, quiet, verbose, no dupes,
//    diagnostics, test report, legacy daemon compat)
// ---------------------------------------------------------------------------

#[test]
fn crow_build_prints_settled_steps_and_single_non_duplicated_apk_summary() {
    let proj = temp_dir("build-ok");
    let apk_rel = ".crow/build/android/debug/app-debug.apk";
    let apk_abs = proj.join(apk_rel);
    fs::create_dir_all(apk_abs.parent().unwrap()).unwrap();
    fs::write(&apk_abs, vec![0u8; 2048]).unwrap();

    let notes = vec![
        progress_note("manifest", "running", "Loading crow.jsonc", 5, None, None, false),
        progress_note("manifest", "done", "Loaded crow.jsonc", 10, Some(12), None, false),
        progress_note("sdk", "running", "Locating Android SDK", 12, None, None, true),
        progress_note("sdk", "done", "Located Android SDK", 15, Some(4), None, true),
        progress_note("resolve", "running", "Resolving dependencies", 20, None, None, false),
        progress_note(
            "resolve",
            "done",
            "Resolved 41 dependencies",
            30,
            Some(200),
            Some(41),
            false,
        ),
        daemon_log_note("warm K2 compiler cache hit"),
        progress_note("compile", "running", "Compiling 18 Kotlin files", 50, None, Some(18), false),
        progress_note(
            "compile",
            "done",
            "Compiled 18 Kotlin files",
            70,
            Some(900),
            Some(18),
            false,
        ),
    ];

    let result = JsonObjectBuilder::new()
        .bool_field("ok", true)
        .int_field("exitCode", 0)
        .str_field("apkPath", apk_abs.to_string_lossy())
        .str_field("apkName", "app-debug.apk")
        .int_field("apkSizeBytes", 3_100_000)
        .int_field("durationMs", 1_900)
        .str_field("output", format!("Built Android APK: {}", apk_abs.display()))
        .build();

    // Default piped run: top-level settled steps on stderr, no sub-steps, no daemon logs,
    // and EXACTLY ONE "Built app-debug.apk" line on stdout.
    let server = MockServer::spawn("build-default", notes.clone(), result.clone(), false);
    let parsed = cli::parse_args(&["build"]).unwrap();
    let mut out = Vec::new();
    let mut err = Vec::new();
    let code = crow_cli::execute(parsed, &server.crow_home, &proj, &mut out, &mut err);
    let reqs = server.join();
    assert_eq!(code, 0);
    assert_eq!(reqs.len(), 1);
    assert_eq!(reqs[0].get("params").and_then(|p| p.get("verbose")), None);

    let stdout = String::from_utf8(out).unwrap();
    let stderr = String::from_utf8(err).unwrap();
    assert!(stderr.contains("✓ Loaded crow.jsonc"), "stderr={stderr}");
    assert!(stderr.contains("✓ Resolved 41 dependencies"), "stderr={stderr}");
    assert!(stderr.contains("✓ Compiled 18 Kotlin files"), "stderr={stderr}");
    assert!(
        !stderr.contains("Located Android SDK"),
        "sub-steps must be hidden without --verbose:\n{stderr}"
    );
    assert!(
        !stderr.contains("warm K2 compiler cache hit"),
        "daemon logs must be hidden without --verbose:\n{stderr}"
    );
    assert!(!stderr.contains('\r'), "piped stderr must never contain CR:\n{stderr}");
    assert!(!stderr.contains("\x1b["), "piped stderr must never contain ANSI:\n{stderr}");

    assert_eq!(
        stdout.matches("Built app-debug.apk").count(),
        1,
        "Built line must appear exactly once:\nstdout={stdout}\nstderr={stderr}"
    );
    assert_eq!(
        stderr.matches("Built app-debug.apk").count(),
        0,
        "Built line must not be duplicated on stderr:\n{stderr}"
    );
    assert!(
        stdout.contains("✓ Built app-debug.apk  3.1 MB  in 1.9s   .crow/build/android/debug/app-debug.apk"),
        "stdout={stdout}"
    );

    // --quiet: zero settled steps on stderr, single Built summary on stdout.
    let server_q = MockServer::spawn("build-quiet", notes.clone(), result.clone(), false);
    let parsed_q = cli::parse_args(&["build", "--quiet"]).unwrap();
    let mut out_q = Vec::new();
    let mut err_q = Vec::new();
    let code_q = crow_cli::execute(parsed_q, &server_q.crow_home, &proj, &mut out_q, &mut err_q);
    server_q.join();
    assert_eq!(code_q, 0);
    assert!(
        String::from_utf8(err_q).unwrap().is_empty(),
        "--quiet must print no steps on stderr"
    );
    let stdout_q = String::from_utf8(out_q).unwrap();
    assert_eq!(stdout_q.matches("Built app-debug.apk").count(), 1);

    // Up-to-date build: zero stage notifications, honest "Up to date" summary, and `upToDate: true` in --json.
    let utd_result = JsonObjectBuilder::new()
        .bool_field("ok", true)
        .int_field("exitCode", 0)
        .bool_field("upToDate", true)
        .str_field("apkPath", apk_abs.to_string_lossy())
        .str_field("apkName", "app-debug.apk")
        .int_field("apkSizeBytes", 3_100_000)
        .int_field("durationMs", 12)
        .str_field("output", format!("Android APK is up to date: {}", apk_abs.display()))
        .build();
    let server_u = MockServer::spawn("build-utd", Vec::new(), utd_result.clone(), false);
    let parsed_u = cli::parse_args(&["build"]).unwrap();
    let mut out_u = Vec::new();
    let mut err_u = Vec::new();
    let code_u = crow_cli::execute(parsed_u, &server_u.crow_home, &proj, &mut out_u, &mut err_u);
    server_u.join();
    assert_eq!(code_u, 0);
    assert!(
        String::from_utf8(err_u).unwrap().is_empty(),
        "up-to-date build should emit no progress stage lines on stderr"
    );
    let stdout_u = String::from_utf8(out_u).unwrap();
    assert!(
        stdout_u.contains("✓ Up to date app-debug.apk  3.1 MB  in 12ms   .crow/build/android/debug/app-debug.apk"),
        "stdout_u={stdout_u}"
    );
    assert!(!stdout_u.contains("Built app-debug.apk"), "stdout_u={stdout_u}");

    let server_uj = MockServer::spawn("build-utd-json", Vec::new(), utd_result, false);
    let parsed_uj = cli::parse_args(&["build", "--json"]).unwrap();
    let mut out_uj = Vec::new();
    let mut err_uj = Vec::new();
    let code_uj = crow_cli::execute(parsed_uj, &server_uj.crow_home, &proj, &mut out_uj, &mut err_uj);
    server_uj.join();
    assert_eq!(code_uj, 0);
    let json_u = crow_cli::json::parse(&String::from_utf8(out_uj).unwrap()).unwrap();
    assert_eq!(json_u.get("ok").and_then(|v| v.as_bool()), Some(true));
    assert_eq!(json_u.get("upToDate").and_then(|v| v.as_bool()), Some(true));

    // --verbose: forwards verbose=true, shows sub-steps AND daemon logs.
    let server_v = MockServer::spawn("build-verbose", notes, result, false);
    let parsed_v = cli::parse_args(&["build", "--verbose"]).unwrap();
    let mut out_v = Vec::new();
    let mut err_v = Vec::new();
    let code_v = crow_cli::execute(parsed_v, &server_v.crow_home, &proj, &mut out_v, &mut err_v);
    let reqs_v = server_v.join();
    assert_eq!(code_v, 0);
    assert_eq!(
        reqs_v[0]
            .get("params")
            .and_then(|p| p.get("verbose"))
            .and_then(JsonValue::as_bool),
        Some(true)
    );
    let stderr_v = String::from_utf8(err_v).unwrap();
    assert!(
        stderr_v.contains("    ✓ Located Android SDK"),
        "expected indented sub-step in verbose mode:\n{stderr_v}"
    );
    assert!(
        stderr_v.contains("  │ warm K2 compiler cache hit"),
        "expected daemon log in verbose mode:\n{stderr_v}"
    );

    let _ = fs::remove_dir_all(&proj);
}

#[test]
fn legacy_daemon_without_status_still_settles_previous_steps() {
    let proj = temp_dir("legacy");
    // Legacy daemon only sends phase, message, percent (no status/durationMs).
    let legacy_note = |phase: &str, msg: &str, pct: i64| {
        JsonObjectBuilder::new()
            .str_field("jsonrpc", "2.0")
            .str_field("method", "build/progress")
            .field(
                "params",
                JsonObjectBuilder::new()
                    .str_field("phase", phase)
                    .str_field("message", msg)
                    .int_field("percent", pct)
                    .build(),
            )
            .build()
    };
    let notes = vec![
        legacy_note("resolve", "Resolving dependencies", 20),
        legacy_note("compile", "Compiling Kotlin", 60),
    ];
    let result = JsonObjectBuilder::new()
        .bool_field("ok", true)
        .int_field("exitCode", 0)
        .str_field("output", "Built ok")
        .build();

    let server = MockServer::spawn("legacy-steps", notes, result, false);
    let parsed = cli::parse_args(&["build"]).unwrap();
    let mut out = Vec::new();
    let mut err = Vec::new();
    let code = crow_cli::execute(parsed, &server.crow_home, &proj, &mut out, &mut err);
    server.join();
    assert_eq!(code, 0);
    let stderr = String::from_utf8(err).unwrap();
    assert!(
        stderr.contains("✓ Resolving dependencies"),
        "legacy step should settle when next phase starts:\n{stderr}"
    );
    let _ = fs::remove_dir_all(&proj);
}

#[test]
fn build_renders_manifest_diagnostics_with_carets_and_preserves_them_in_json() {
    let proj = temp_dir("manifest-err");
    let manifest_path = proj.join("crow.jsonc");
    fs::write(
        &manifest_path,
        "{\n  \"name\": \"demo\",\n  \"package\": \"Bad.Pkg\"\n}\n",
    )
    .unwrap();

    let diag = JsonObjectBuilder::new()
        .str_field("severity", "error")
        .str_field("file", manifest_path.to_string_lossy())
        .int_field("line", 3)
        .int_field("column", 14)
        .str_field("code", "invalid_regex")
        .str_field(
            "message",
            "package: Package must be lowercase dot-separated segments",
        )
        .build();
    let err_obj = JsonObjectBuilder::new()
        .str_field("kind", "invalid_manifest")
        .str_field("message", "Manifest validation failed")
        .str_field("help", "Fix the errors in crow.jsonc.")
        .str_field("docs", "https://crow.build/docs/reference/crow-jsonc")
        .build();
    let result = JsonObjectBuilder::new()
        .bool_field("ok", false)
        .int_field("exitCode", 1)
        .field("error", err_obj)
        .field("diagnostics", JsonValue::Array(vec![diag]))
        .str_field("output", "Manifest validation failed")
        .build();

    // Human mode: cargo-style caret on stderr.
    let server = MockServer::spawn("manifest-human", vec![], result.clone(), false);
    let parsed = cli::parse_args(&["build"]).unwrap();
    let mut out = Vec::new();
    let mut err = Vec::new();
    let code = crow_cli::execute(parsed, &server.crow_home, &proj, &mut out, &mut err);
    server.join();
    assert_eq!(code, 1);
    let stderr = String::from_utf8(err).unwrap();
    assert!(stderr.contains("error[invalid_regex]:"), "{stderr}");
    assert!(stderr.contains("--> crow.jsonc:3:14"), "{stderr}");
    assert!(stderr.contains("3 |   \"package\": \"Bad.Pkg\""), "{stderr}");
    assert!(stderr.contains("^^^^^^^^^"), "{stderr}");
    assert!(stderr.contains("error: 1 error; the build stopped"), "{stderr}");

    // JSON mode: ok=false, error.kind=invalid_manifest, diagnostics[] preserved on stdout.
    let server_j = MockServer::spawn("manifest-json", vec![], result, false);
    let parsed_j = cli::parse_args(&["build", "--json"]).unwrap();
    let mut out_j = Vec::new();
    let mut err_j = Vec::new();
    let code_j = crow_cli::execute(parsed_j, &server_j.crow_home, &proj, &mut out_j, &mut err_j);
    server_j.join();
    assert_eq!(code_j, 1);
    let stdout_j = String::from_utf8(out_j).unwrap();
    let parsed_json = json::parse(stdout_j.trim()).unwrap();
    assert_eq!(parsed_json.get("ok").and_then(JsonValue::as_bool), Some(false));
    assert_eq!(
        parsed_json
            .get("error")
            .and_then(|e| e.get("kind"))
            .and_then(JsonValue::as_str),
        Some("invalid_manifest")
    );
    let diags_arr = parsed_json
        .get("diagnostics")
        .and_then(JsonValue::as_array)
        .expect("diagnostics[] must be present in --json");
    assert_eq!(diags_arr.len(), 1);
    assert_eq!(
        diags_arr[0].get("code").and_then(JsonValue::as_str),
        Some("invalid_regex")
    );

    let _ = fs::remove_dir_all(&proj);
}

#[test]
fn crow_test_renders_per_case_output_and_json_lists_cases() {
    let proj = temp_dir("test-cmd");
    let cases = JsonValue::Array(vec![
        JsonObjectBuilder::new()
            .str_field("className", "com.example.app.CounterTest")
            .str_field("methodName", "counts each tap")
            .bool_field("passed", true)
            .bool_field("skipped", false)
            .int_field("durationMs", 23)
            .build(),
        JsonObjectBuilder::new()
            .str_field("className", "com.example.app.CounterTest")
            .str_field("methodName", "fails cleanly")
            .bool_field("passed", false)
            .bool_field("skipped", false)
            .int_field("durationMs", 7)
            .str_field("failureMessage", "AssertionError: expected 2 but was 1")
            .str_field("failureLocation", "src/test/kotlin/com/example/app/CounterTest.kt:14")
            .build(),
    ]);
    let result = JsonObjectBuilder::new()
        .bool_field("ok", false)
        .int_field("exitCode", 1)
        .int_field("passed", 1)
        .int_field("failed", 1)
        .int_field("skipped", 0)
        .int_field("durationMs", 30)
        .field("cases", cases)
        .field(
            "error",
            JsonObjectBuilder::new()
                .str_field("kind", "tests_failed")
                .str_field("message", "1 test failed")
                .build(),
        )
        .build();

    // Human mode
    let server = MockServer::spawn("test-human", vec![], result.clone(), false);
    let parsed = cli::parse_args(&["test"]).unwrap();
    let mut out = Vec::new();
    let mut err = Vec::new();
    let code = crow_cli::execute(parsed, &server.crow_home, &proj, &mut out, &mut err);
    server.join();
    assert_eq!(code, 1);
    // A failing run still prints its report on stdout (the exit code carries the failure).
    let stdout = String::from_utf8(out).unwrap();
    assert!(stdout.contains("✓ CounterTest › counts each tap"), "{stdout}");
    assert!(stdout.contains("✗ CounterTest › fails cleanly"), "{stdout}");
    assert!(stdout.contains("AssertionError: expected 2 but was 1"), "{stdout}");
    assert!(
        stdout.contains("at src/test/kotlin/com/example/app/CounterTest.kt:14"),
        "{stdout}"
    );
    assert!(stdout.contains("✗ 1 failed, 1 passed  in 30ms"), "{stdout}");
    let stderr = String::from_utf8(err).unwrap();
    assert!(!stderr.contains("CounterTest"), "report must not also go to stderr: {stderr}");

    // JSON mode lists cases[]
    let server_j = MockServer::spawn("test-json", vec![], result, false);
    let parsed_j = cli::parse_args(&["test", "--json"]).unwrap();
    let mut out_j = Vec::new();
    let mut err_j = Vec::new();
    let code_j = crow_cli::execute(parsed_j, &server_j.crow_home, &proj, &mut out_j, &mut err_j);
    server_j.join();
    assert_eq!(code_j, 1);
    let stdout_j = String::from_utf8(out_j).unwrap();
    let parsed_json = json::parse(stdout_j.trim()).unwrap();
    let cases_json = parsed_json
        .get("cases")
        .and_then(JsonValue::as_array)
        .expect("cases[] must be present in crow test --json");
    assert_eq!(cases_json.len(), 2);
    assert_eq!(
        cases_json[1]
            .get("failureLocation")
            .and_then(JsonValue::as_str),
        Some("src/test/kotlin/com/example/app/CounterTest.kt:14")
    );

    let _ = fs::remove_dir_all(&proj);
}

// ---------------------------------------------------------------------------
// 3. Real PTY test: daemon cold-start spinner on TTY stderr vs NO_COLOR/piped
// ---------------------------------------------------------------------------

#[cfg(unix)]
#[test]
fn pty_daemon_cold_start_shows_spinner_on_tty_and_omits_it_under_no_color_or_pipe() {
    use std::io::Read;
    use std::os::unix::fs::PermissionsExt;
    use std::process::{Command, Stdio};
    use std::time::{Duration, Instant};

    fn run_cmd_with_timeout(
        label: &str,
        cmd: &mut Command,
        timeout: Duration,
    ) -> Result<(String, String), String> {
        cmd.stdout(Stdio::piped()).stderr(Stdio::piped());
        let mut child = cmd
            .spawn()
            .map_err(|e| format!("{label}: failed to spawn: {e}"))?;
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
                "{label} exited with {st}\nstdout={stdout}\nstderr={stderr}"
            )),
            None => Err(format!(
                "{label} timed out after {timeout:?} and was killed\nstdout={stdout}\nstderr={stderr}"
            )),
        }
    }

    let crow_bin = env!("CARGO_BIN_EXE_crow");
    let work = temp_dir("cold-spinner");
    let fake_java_home = work.join("fake-jdk");
    let fake_java_bin = fake_java_home.join("bin");
    fs::create_dir_all(&fake_java_bin).unwrap();
    let fake_jar = work.join("crow-daemon.jar");
    fs::write(&fake_jar, b"fake").unwrap();

    // Fake `java` script: handles `-version`, and when launching crow-daemon sleeps ~250ms,
    // writes daemon.json, and serves one HELLO + daemon/ping + build/android over TCP.
    let fake_java_path = fake_java_bin.join("java");
    let fake_java_script = r#"#!/usr/bin/env python3
import json, os, socket, struct, sys, time

if "-version" in sys.argv:
    sys.stderr.write('openjdk version "21.0.2" 2024-01-16\n')
    sys.exit(0)

crow_home = os.environ["CROW_HOME"]
time.sleep(0.28)

sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
sock.bind(("127.0.0.1", 0))
sock.listen(4)
port = sock.getsockname()[1]

token = "c" * 64
info = {
    "protocolVersion": 1,
    "transport": "tcp",
    "endpoint": f"127.0.0.1:{port}",
    "token": token,
    "pid": os.getpid(),
}
os.makedirs(crow_home, exist_ok=True)
tmp = os.path.join(crow_home, "daemon.json.tmp")
with open(tmp, "w") as f:
    json.dump(info, f)
os.replace(tmp, os.path.join(crow_home, "daemon.json"))

def read_exact(conn, n):
    buf = b""
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return buf

def read_frame(conn):
    hdr = read_exact(conn, 9)
    if not hdr:
        return None
    length, ch, sid = struct.unpack(">IBI", hdr)
    payload = read_exact(conn, length) if length else b""
    return ch, sid, payload

def write_frame(conn, ch, sid, payload):
    conn.sendall(struct.pack(">IBI", len(payload), ch, sid) + payload)

sock.settimeout(5.0)
try:
    deadline = time.time() + 4.0
    shutdown = False
    while not shutdown and time.time() < deadline:
        try:
            conn, _ = sock.accept()
        except socket.timeout:
            break
        with conn:
            f = read_frame(conn)
            if f:
                write_frame(conn, 0, 0, struct.pack(">I", 1))
            while True:
                req = read_frame(conn)
                if not req:
                    break
                ch, sid, payload = req
                obj = json.loads(payload.decode("utf-8"))
                rid = obj.get("id", 1)
                method = obj.get("method", "")
                res = {"ok": True}
                resp = json.dumps({"jsonrpc": "2.0", "id": rid, "result": res}).encode("utf-8")
                write_frame(conn, 1, sid, resp)
                if method == "daemon/shutdown":
                    shutdown = True
                    break
except Exception as e:
    sys.stderr.write(f"fake-java error: {e}\n")
    sys.stderr.flush()
    sys.exit(1)
finally:
    sock.close()
"#;
    fs::write(&fake_java_path, fake_java_script).unwrap();
    fs::set_permissions(&fake_java_path, fs::Permissions::from_mode(0o755)).unwrap();

    // 1. Run `crow daemon start` in a real PTY -> cold-start spinner must appear on TTY stderr,
    //    hide cursor, settle to "Started crow-daemon", and restore cursor.
    let crow_home_tty = work.join("home-tty");
    fs::create_dir_all(&crow_home_tty).unwrap();
    let py_tty = r#"
import os, pty, select, signal, subprocess, sys, time

crow_bin, crow_home, java_home, jar = sys.argv[1:5]
p = None
def on_alarm(signum, frame):
    if p is not None and p.poll() is None:
        try:
            os.kill(p.pid, signal.SIGKILL)
        except OSError:
            pass
    sys.stderr.write("WATCHDOG TIMEOUT in tty cold-start spinner test\n")
    sys.exit(99)
signal.signal(signal.SIGALRM, on_alarm)
signal.alarm(15)

master, slave = pty.openpty()
env = os.environ.copy()
env["CROW_HOME"] = crow_home
env["JAVA_HOME"] = java_home
env["CROW_DAEMON_CP"] = jar
env["TERM"] = "xterm-256color"
env["LC_ALL"] = "en_US.UTF-8"
for k in ("NO_COLOR", "CI", "GITHUB_ACTIONS", "GITLAB_CI", "BUILDKITE", "TF_BUILD", "JENKINS_URL"):
    env.pop(k, None)

p = subprocess.Popen(
    [crow_bin, "daemon", "start"],
    stdin=slave, stdout=slave, stderr=slave,
    env=env, close_fds=True,
)
os.close(slave)
out = bytearray()
deadline = time.monotonic() + 12.0
while time.monotonic() < deadline:
    r, _, _ = select.select([master], [], [], 0.2)
    if r:
        try:
            chunk = os.read(master, 4096)
            if not chunk:
                break
            out.extend(chunk)
        except OSError:
            break
    elif p.poll() is not None:
        break
os.close(master)
rc = p.wait(timeout=5)
text = out.decode("utf-8", errors="replace")
assert rc == 0, f"expected rc=0, got {rc}: {text!r}"
assert "\x1b[?25l" in text, f"expected cursor hide during cold start: {text!r}"
assert "\x1b[?25h" in text, f"expected cursor restore after cold start: {text!r}"
assert "Starting crow-daemon" in text, f"expected live Starting crow-daemon frame: {text!r}"
assert "Started crow-daemon" in text, f"expected settled Started crow-daemon line: {text!r}"
"#;
    let mut cmd_tty = {
            // A PTY test drives the interactive CLI: CI markers (GitHub sets CI=true) would
            // rightly turn prompts and spinners off.
            let mut c = Command::new("python3");
            for v in ["CI", "GITHUB_ACTIONS", "GITLAB_CI", "BUILDKITE", "TF_BUILD", "JENKINS_URL"] {
                c.env_remove(v);
            }
            c
        };
    cmd_tty
        .arg("-c")
        .arg(py_tty)
        .arg(crow_bin)
        .arg(&crow_home_tty)
        .arg(&fake_java_home)
        .arg(&fake_jar);
    if let Err(msg) = run_cmd_with_timeout("tty_cold_start", &mut cmd_tty, Duration::from_secs(20)) {
        panic!("TTY cold-start spinner test failed:\n{msg}");
    }

    // 2. Run `crow daemon start` with NO_COLOR=1 in a PTY -> NO ANSI escapes, NO spinner, NO CR,
    //    only settled "Started crow-daemon" line.
    let crow_home_nc = work.join("home-nocolor");
    fs::create_dir_all(&crow_home_nc).unwrap();
    let py_nc = r#"
import os, pty, select, signal, subprocess, sys, time

crow_bin, crow_home, java_home, jar = sys.argv[1:5]
p = None
def on_alarm(signum, frame):
    if p is not None and p.poll() is None:
        try:
            os.kill(p.pid, signal.SIGKILL)
        except OSError:
            pass
    sys.stderr.write("WATCHDOG TIMEOUT in NO_COLOR cold-start test\n")
    sys.exit(99)
signal.signal(signal.SIGALRM, on_alarm)
signal.alarm(15)

master, slave = pty.openpty()
env = os.environ.copy()
env["CROW_HOME"] = crow_home
env["JAVA_HOME"] = java_home
env["CROW_DAEMON_CP"] = jar
env["TERM"] = "xterm-256color"
env["NO_COLOR"] = "1"
for k in ("FORCE_COLOR", "CLICOLOR_FORCE", "CI"):
    env.pop(k, None)

p = subprocess.Popen(
    [crow_bin, "daemon", "start"],
    stdin=slave, stdout=slave, stderr=slave,
    env=env, close_fds=True,
)
os.close(slave)
out = bytearray()
deadline = time.monotonic() + 12.0
while time.monotonic() < deadline:
    r, _, _ = select.select([master], [], [], 0.2)
    if r:
        try:
            chunk = os.read(master, 4096)
            if not chunk:
                break
            out.extend(chunk)
        except OSError:
            break
    elif p.poll() is not None:
        break
os.close(master)
rc = p.wait(timeout=5)
text = out.decode("utf-8", errors="replace")
assert rc == 0, f"expected rc=0, got {rc}: {text!r}"
assert "\x1b[" not in text, f"NO_COLOR must emit zero ANSI escapes: {text!r}"
assert "Starting crow-daemon" not in text, f"NO_COLOR must not emit live spinner frames: {text!r}"
assert "Started crow-daemon" in text, f"NO_COLOR must emit settled Started line: {text!r}"
"#;
    let mut cmd_nc = {
            // A PTY test drives the interactive CLI: CI markers (GitHub sets CI=true) would
            // rightly turn prompts and spinners off.
            let mut c = Command::new("python3");
            for v in ["CI", "GITHUB_ACTIONS", "GITLAB_CI", "BUILDKITE", "TF_BUILD", "JENKINS_URL"] {
                c.env_remove(v);
            }
            c
        };
    cmd_nc
        .arg("-c")
        .arg(py_nc)
        .arg(crow_bin)
        .arg(&crow_home_nc)
        .arg(&fake_java_home)
        .arg(&fake_jar);
    if let Err(msg) =
        run_cmd_with_timeout("nocolor_cold_start", &mut cmd_nc, Duration::from_secs(20))
    {
        panic!("NO_COLOR cold-start test failed:\n{msg}");
    }

    // 3. Piped (non-TTY) run -> zero ANSI, zero CR, settled Started line on stderr.
    let crow_home_pipe = work.join("home-pipe");
    fs::create_dir_all(&crow_home_pipe).unwrap();
    let mut cmd_pipe = Command::new(crow_bin);
    cmd_pipe
        .args(["daemon", "start"])
        .env("CROW_HOME", &crow_home_pipe)
        .env("JAVA_HOME", &fake_java_home)
        .env("CROW_DAEMON_CP", &fake_jar)
        .env_remove("NO_COLOR")
        .env_remove("FORCE_COLOR");
    let (_, pipe_err) =
        run_cmd_with_timeout("piped_cold_start", &mut cmd_pipe, Duration::from_secs(15))
            .expect("piped daemon start failed");
    assert!(!pipe_err.contains("\x1b["), "piped stderr had ANSI: {pipe_err:?}");
    assert!(!pipe_err.contains('\r'), "piped stderr had CR: {pipe_err:?}");
    assert!(
        pipe_err.contains("Started crow-daemon"),
        "piped stderr missing settled Started line: {pipe_err:?}"
    );

    for home in [&crow_home_tty, &crow_home_nc, &crow_home_pipe] {
        let mut stop_cmd = Command::new(crow_bin);
        stop_cmd.args(["daemon", "stop"]).env("CROW_HOME", home);
        let _ = run_cmd_with_timeout("daemon_stop", &mut stop_cmd, Duration::from_secs(5));
    }
    let _ = fs::remove_dir_all(&work);
}
