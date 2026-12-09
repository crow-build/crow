//! Tests for structured inner-step build progress (downloads & D8):
//! - Renderer throttling (live TTY redraw rate limit + piped calm cadence + NDJSON throttle)
//! - Terminal (PTY) vs piped vs `--json` output
//! - Determinate vs honest indeterminate rendering (never fake percents)
//! - Backward compatibility between old and new protocol v1 peers

use std::fs;
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};
use std::thread;
use std::time::{Duration, Instant};

use crow_cli::cli;
use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
use crow_cli::progress::{
    render_live_progress, render_piped_progress, ProgressDetail, RedrawThrottle, StepReporter,
    LIVE_REDRAW_INTERVAL, PIPED_PROGRESS_INITIAL_DELAY, PIPED_PROGRESS_INTERVAL,
};
use crow_cli::protocol::{
    self, parse_notification_event, Frame, ProgressEvent, RpcEvent, StepStatus, CHANNEL_HELLO,
    CHANNEL_RPC, PROTOCOL_VERSION,
};
use crow_cli::style::{strip_ansi, visible_width};
use crow_cli::term::{TermCaps, TermProfile};

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(tag: &str) -> PathBuf {
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = PathBuf::from(format!("/tmp/crow-prog-{tag}-{}-{n}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn progress_event(
    phase: &str,
    status: StepStatus,
    message: &str,
    detail: Option<ProgressDetail>,
) -> ProgressEvent {
    let d = detail.unwrap_or_default();
    ProgressEvent {
        phase: phase.into(),
        message: message.into(),
        percent: 50,
        status,
        duration_ms: None,
        count: None,
        sub_step: false,
        done: d.done,
        total: d.total,
        bytes_done: d.bytes_done,
        bytes_total: d.bytes_total,
        item: d.item,
        unit: d.unit,
        label: d.label,
    }
}

fn progress_note_json(params: JsonValue) -> JsonValue {
    JsonObjectBuilder::new()
        .str_field("jsonrpc", "2.0")
        .str_field("method", "build/progress")
        .field("params", params)
        .build()
}

struct MockDaemon {
    crow_home: PathBuf,
    handle: Option<thread::JoinHandle<()>>,
}

impl MockDaemon {
    fn spawn(tag: &str, notifications: Vec<(Duration, JsonValue)>, result: JsonValue) -> Self {
        let crow_home = temp_dir(tag);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let token = "c".repeat(64);
        let daemon_doc = JsonObjectBuilder::new()
            .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
            .str_field("transport", "tcp")
            .str_field("endpoint", addr.to_string())
            .str_field("token", &token)
            .int_field("pid", i64::from(std::process::id()))
            .build();
        fs::write(crow_home.join("daemon.json"), daemon_doc.to_json_string()).unwrap();

        let handle = thread::spawn(move || {
            let Ok((mut stream, _)) = listener.accept() else {
                return;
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
                return;
            };
            let req_text = String::from_utf8_lossy(&req_frame.payload).into_owned();
            let req_json = json::parse(&req_text).unwrap();
            let req_id = req_json.get("id").cloned().unwrap_or(JsonValue::Int(1));

            for (delay, note) in notifications {
                if !delay.is_zero() {
                    thread::sleep(delay);
                }
                let _ = protocol::write_frame(
                    &mut stream,
                    &Frame {
                        channel_kind: CHANNEL_RPC,
                        stream_id: req_frame.stream_id,
                        payload: note.to_json_string().into_bytes(),
                    },
                );
            }

            let resp = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .field("id", req_id)
                .field("result", result)
                .build();
            let _ = protocol::write_frame(
                &mut stream,
                &Frame {
                    channel_kind: CHANNEL_RPC,
                    stream_id: req_frame.stream_id,
                    payload: resp.to_json_string().into_bytes(),
                },
            );
        });

        Self {
            crow_home,
            handle: Some(handle),
        }
    }

    fn join(mut self) {
        if let Some(h) = self.handle.take() {
            let _ = h.join();
        }
        let _ = fs::remove_dir_all(&self.crow_home);
    }
}

// ---------------------------------------------------------------------------
// 1. Determinate vs honest indeterminate rendering
// ---------------------------------------------------------------------------

#[test]
fn live_progress_distinguishes_known_totals_from_indeterminate_honestly() {
    let plain = TermProfile::plain(90);
    let rich = TermProfile::rich(90);
    let ascii = TermProfile::ascii(90);

    // A. Known total bytes (single tool download like D8/R8): bar + exact bytes + honest percent.
    let r8_detail = ProgressDetail {
        label: Some("Downloading D8/R8 9.5.29".into()),
        done: None,
        total: None,
        bytes_done: Some(10_400_000),
        bytes_total: Some(21_200_000),
        item: Some("r8-9.5.29.jar".into()),
        unit: None,
    };
    let r8_line = render_live_progress(
        "Downloading D8/R8 9.5.29",
        Some(&r8_detail),
        Duration::from_millis(2_100),
        0,
        plain,
    );
    assert!(r8_line.contains("10.4 MB / 21.2 MB"), "r8_line={r8_line:?}");
    assert!(r8_line.contains("49%"), "r8_line={r8_line:?}");
    assert!(r8_line.contains("━━━━━───────"), "r8_line={r8_line:?}");
    assert!(r8_line.ends_with("2.1s"), "r8_line={r8_line:?}");
    assert!(!r8_line.contains('…'), "determinate line must not show indeterminate ellipsis: {r8_line:?}");

    // B. Multi-artifact download with unknown total bytes: honest artifact bar + done/total + bytes + item, NO fake %.
    let dep_unknown_bytes = ProgressDetail {
        label: Some("Downloading".into()),
        done: Some(3),
        total: Some(11),
        bytes_done: Some(4_200_000),
        bytes_total: None,
        item: Some("crow-ui".into()),
        unit: None,
    };
    let dep_line = render_live_progress(
        "Downloading 3/11 (4.2 MB): crow-ui",
        Some(&dep_unknown_bytes),
        Duration::from_millis(3_200),
        1,
        plain,
    );
    assert!(dep_line.contains("3/11"), "dep_line={dep_line:?}");
    assert!(dep_line.contains("4.2 MB"), "dep_line={dep_line:?}");
    assert!(dep_line.contains("crow-ui"), "dep_line={dep_line:?}");
    assert!(dep_line.contains("━━━─────────"), "artifact bar should reflect 3/11: {dep_line:?}");
    assert!(
        !dep_line.contains('%'),
        "unknown total bytes must NEVER show a fake percent: {dep_line:?}"
    );

    // C. Single artifact download with unknown Content-Length (chunked): honest indeterminate — NO bar, NO %.
    let chunked_single = ProgressDetail {
        label: Some("Downloading".into()),
        done: Some(0),
        total: Some(1),
        bytes_done: Some(3_400_000),
        bytes_total: None,
        item: Some("big-lib".into()),
        unit: None,
    };
    let chunked_line = render_live_progress(
        "Downloading 0/1 (3.4 MB): big-lib",
        Some(&chunked_single),
        Duration::from_millis(1_800),
        2,
        plain,
    );
    assert!(chunked_line.contains("0/1"), "chunked_line={chunked_line:?}");
    assert!(chunked_line.contains("3.4 MB"), "chunked_line={chunked_line:?}");
    assert!(chunked_line.contains("big-lib"), "chunked_line={chunked_line:?}");
    assert!(chunked_line.contains('…'), "indeterminate line should show ellipsis: {chunked_line:?}");
    assert!(!chunked_line.contains('%'), "chunked transfer must never show fake %: {chunked_line:?}");
    assert!(!chunked_line.contains('━') && !chunked_line.contains('─'), "chunked single must not show bar: {chunked_line:?}");

    // D. Graph discovery (total = None): honest indeterminate — NO bar, NO %.
    let meta_detail = ProgressDetail {
        label: Some("Resolving dependencies".into()),
        done: Some(7),
        total: None,
        bytes_done: None,
        bytes_total: None,
        item: Some("crow-runtime".into()),
        unit: Some("resolved".into()),
    };
    let meta_line = render_live_progress(
        "Resolving dependencies (7 resolved): crow-runtime",
        Some(&meta_detail),
        Duration::from_millis(1_200),
        0,
        plain,
    );
    assert!(meta_line.contains("7 resolved"), "meta_line={meta_line:?}");
    assert!(meta_line.contains("crow-runtime"), "meta_line={meta_line:?}");
    assert!(meta_line.contains('…'), "meta_line={meta_line:?}");
    assert!(!meta_line.contains('%') && !meta_line.contains('━'), "meta_line={meta_line:?}");

    // E. Lied Content-Length (bytes_done > bytes_total): refuses to show >100% or corrupt total.
    let lied_detail = ProgressDetail {
        label: Some("Downloading".into()),
        done: Some(0),
        total: Some(1),
        bytes_done: Some(5_000_000),
        bytes_total: Some(4_000_000),
        item: Some("weird-server".into()),
        unit: None,
    };
    let lied_line = render_live_progress(
        "Downloading",
        Some(&lied_detail),
        Duration::from_secs(1),
        0,
        plain,
    );
    assert!(lied_line.contains("5.0 MB"), "lied_line={lied_line:?}");
    assert!(!lied_line.contains("4.0 MB"), "must not display exceeded Content-Length: {lied_line:?}");
    assert!(!lied_line.contains('%'), "must not display >100% fake percent: {lied_line:?}");

    // F. D8 per-jar batching: bar + done/total jars + artifact label, NO fake %.
    let d8_detail = ProgressDetail {
        label: Some("Dexing".into()),
        done: Some(4),
        total: Some(12),
        bytes_done: None,
        bytes_total: None,
        item: Some("crow-ui".into()),
        unit: Some("jars".into()),
    };
    let d8_rich = render_live_progress(
        "Dexing 4/12 jars: crow-ui",
        Some(&d8_detail),
        Duration::from_millis(4_100),
        3,
        rich,
    );
    let d8_stripped = strip_ansi(&d8_rich);
    assert!(d8_stripped.contains("4/12 jars"), "d8={d8_stripped:?}");
    assert!(d8_stripped.contains("crow-ui"), "d8={d8_stripped:?}");
    assert!(d8_stripped.contains("━━━━────────"), "d8={d8_stripped:?}");
    assert!(!d8_stripped.contains('%'), "d8={d8_stripped:?}");

    // G. ASCII fallback and narrow width safety (never wraps).
    let d8_ascii = render_live_progress(
        "Dexing 4/12 jars: crow-ui",
        Some(&d8_detail),
        Duration::from_millis(4_100),
        1,
        ascii,
    );
    assert!(d8_ascii.contains("====--------"), "ascii={d8_ascii:?}");
    assert!(d8_ascii.starts_with("  \\ Dexing"), "ascii={d8_ascii:?}");

    for width in [48usize, 32, 20, 12] {
        let narrow = render_live_progress(
            "Downloading 3/11 (4.2 MB): kotlinx-coroutines-core-jvm",
            Some(&dep_unknown_bytes),
            Duration::from_secs(3),
            0,
            TermProfile::plain(width),
        );
        assert!(
            visible_width(&narrow) < width,
            "width={width}: visible {} must stay < {width}: {narrow:?}",
            visible_width(&narrow)
        );
    }
}

// ---------------------------------------------------------------------------
// 2. Renderer throttling (live TTY RedrawThrottle & piped StepReporter)
// ---------------------------------------------------------------------------

#[test]
fn live_redraw_throttle_caps_burst_rate_while_forcing_new_steps() {
    let mut throttle = RedrawThrottle::new(LIVE_REDRAW_INTERVAL);
    let t0 = Instant::now();

    // New step starts immediately (force = true).
    assert!(throttle.should_draw(t0, true));

    // Burst of 1,000 updates over 1,000 ms (1 ms apart): at 80 ms interval, at most 13 draws.
    let mut draws = 1usize;
    for ms in 1u64..=1_000 {
        if throttle.should_draw(t0 + Duration::from_millis(ms), false) {
            draws += 1;
        }
    }
    assert_eq!(
        draws, 13,
        "1000ms burst at 80ms throttle must draw at t=0,80,160,...,960 (13 draws), got {draws}"
    );

    // Burst within 50ms after a forced step draws 0 extra times.
    let mut burst_draws = 0usize;
    let t1 = t0 + Duration::from_secs(2);
    assert!(throttle.should_draw(t1, true));
    for ms in 1u64..50 {
        if throttle.should_draw(t1 + Duration::from_millis(ms), false) {
            burst_draws += 1;
        }
    }
    assert_eq!(burst_draws, 0, "rapid burst under 80ms must not redraw");

    // Next forced step starts immediately even 5 ms later.
    assert!(throttle.should_draw(t1 + Duration::from_millis(5), true));
}

#[test]
fn piped_reporter_never_floods_or_emits_spinners_and_keeps_fast_steps_quiet() {
    let caps = TermCaps::non_interactive_plain(false);
    let t0 = Instant::now();

    // Fast step (50 updates in 500ms, well below PIPED_PROGRESS_INITIAL_DELAY): 0 intermediate lines.
    let mut fast_err = Vec::new();
    {
        let mut rep = StepReporter::new(&caps, &mut fast_err);
        rep.on_progress_at(&progress_event("resolve", StepStatus::Running, "Resolving dependencies", None), t0);
        for i in 1..=50u64 {
            let detail = ProgressDetail {
                label: Some("Downloading".into()),
                done: Some(i),
                total: Some(50),
                bytes_done: Some(i * 50_000),
                bytes_total: None,
                item: Some(format!("lib-{i}")),
                unit: None,
            };
            rep.on_progress_at(
                &progress_event("resolve", StepStatus::Running, &format!("Downloading {i}/50"), Some(detail)),
                t0 + Duration::from_millis(i * 10),
            );
        }
        let mut done = progress_event("resolve", StepStatus::Done, "Resolved 50 dependencies", None);
        done.duration_ms = Some(500);
        rep.on_progress_at(&done, t0 + Duration::from_millis(500));
        rep.finish();
    }
    let fast_out = String::from_utf8(fast_err).unwrap();
    let fast_lines: Vec<&str> = fast_out.lines().collect();
    assert_eq!(
        fast_lines.len(),
        1,
        "fast piped step must emit only its final settled line, got:\n{fast_out}"
    );
    assert!(fast_lines[0].contains("✓ Resolved 50 dependencies"));

    // Slow step (100 updates over 10 seconds): at most ~3 calm plain lines + 1 settled line.
    let mut slow_err = Vec::new();
    {
        let mut rep = StepReporter::new(&caps, &mut slow_err);
        rep.on_progress_at(&progress_event("dex", StepStatus::Running, "Dexing", None), t0);
        for i in 1..=100u64 {
            let detail = ProgressDetail {
                label: Some("Dexing".into()),
                done: Some(i),
                total: Some(100),
                bytes_done: None,
                bytes_total: None,
                item: Some(format!("jar-{i}")),
                unit: Some("jars".into()),
            };
            rep.on_progress_at(
                &progress_event("dex", StepStatus::Running, &format!("Dexing {i}/100 jars"), Some(detail)),
                t0 + Duration::from_millis(i * 100),
            );
        }
        let mut done = progress_event("dex", StepStatus::Done, "Dexed 1 dex file", None);
        done.duration_ms = Some(10_000);
        rep.on_progress_at(&done, t0 + Duration::from_secs(10));
        rep.finish();
    }
    let slow_out = String::from_utf8(slow_err).unwrap();
    let slow_lines: Vec<&str> = slow_out.lines().collect();
    // Expect intermediate lines around 2s, 5s, 8s (3 lines) + 1 settled line = 4 lines total.
    assert!(
        slow_lines.len() <= 5 && slow_lines.len() >= 3,
        "expected occasional calm piped lines (3..=5 total), got {}:\n{slow_out}",
        slow_lines.len()
    );
    assert!(!slow_out.contains('\r'), "piped output must never contain CR:\n{slow_out}");
    assert!(!slow_out.contains("\x1b["), "piped output must never contain ANSI:\n{slow_out}");
    for spinner_glyph in ["⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"] {
        assert!(
            !slow_out.contains(spinner_glyph),
            "piped output must never contain spinner glyph {spinner_glyph}:\n{slow_out}"
        );
    }
    assert!(slow_lines[0].starts_with("  · Dexing "), "first piped line={:?}", slow_lines[0]);
    assert!(slow_lines.last().unwrap().contains("✓ Dexed 1 dex file"));

    // Duplicate message after PIPED_PROGRESS_INTERVAL is not printed twice.
    let mut dup_err = Vec::new();
    {
        let mut rep = StepReporter::new(&caps, &mut dup_err);
        let ev = progress_event("dex", StepStatus::Running, "Dexing app classes", None);
        rep.on_progress_at(&ev, t0);
        rep.on_progress_at(&ev, t0 + PIPED_PROGRESS_INITIAL_DELAY);
        rep.on_progress_at(&ev, t0 + PIPED_PROGRESS_INITIAL_DELAY + PIPED_PROGRESS_INTERVAL);
        rep.finish();
    }
    let dup_out = String::from_utf8(dup_err).unwrap();
    assert_eq!(dup_out.lines().count(), 1, "duplicate piped line must be suppressed:\n{dup_out}");

    // ASCII piped progress uses `-` prefix and `-` separator.
    let ascii_ev = progress_event(
        "resolve",
        StepStatus::Running,
        "Downloading 3/11",
        Some(ProgressDetail {
            label: Some("Downloading".into()),
            done: Some(3),
            total: Some(11),
            bytes_done: Some(1_500_000),
            bytes_total: None,
            item: Some("crow-ui".into()),
            unit: None,
        }),
    );
    assert_eq!(
        render_piped_progress(&ascii_ev, TermProfile::ascii(80)),
        "  - Downloading 3/11 - 1.5 MB - crow-ui"
    );
}

// ---------------------------------------------------------------------------
// 3. Old/New protocol v1 compatibility (unknown methods & fields ignored)
// ---------------------------------------------------------------------------

#[test]
fn protocol_v1_peers_ignore_unknown_fields_and_methods_in_both_directions() {
    // A. Newer CLI receiving from an OLDER daemon (minimal v1 payload without new fields).
    let old_params = json::parse(r#"{"phase":"resolve","message":"Resolving dependencies","percent":20}"#).unwrap();
    let parsed_old = parse_notification_event("build/progress", Some(&old_params)).unwrap();
    match parsed_old {
        RpcEvent::Progress(p) => {
            assert_eq!(p.phase, "resolve");
            assert_eq!(p.message, "Resolving dependencies");
            assert_eq!(p.percent, 20);
            assert_eq!(p.status, StepStatus::Running);
            assert_eq!(p.done, None);
            assert_eq!(p.total, None);
            assert_eq!(p.bytes_done, None);
            assert_eq!(p.bytes_total, None);
            assert_eq!(p.item, None);
            assert_eq!(p.unit, None);
            assert_eq!(p.label, None);
            assert_eq!(ProgressDetail::from_event(&p), None);
        }
        other => panic!("expected Progress, got {other:?}"),
    }

    // B. Newer CLI receiving from a FUTURE daemon with unknown extra fields & unknown methods.
    let future_params = json::parse(
        r#"{
            "phase":"resolve",
            "status":"running",
            "message":"Downloading 4/10 (2.5 MB): crow-ui",
            "percent":24,
            "done":4,
            "total":10,
            "bytesDone":2500000,
            "bytesTotal":-1,
            "item":"crow-ui",
            "label":"Downloading",
            "futureMetric":{"nested":[1,2,3]},
            "futureFlag":true
        }"#,
    )
    .unwrap();
    let parsed_future = parse_notification_event("build/progress", Some(&future_params)).unwrap();
    match parsed_future {
        RpcEvent::Progress(p) => {
            assert_eq!(p.done, Some(4));
            assert_eq!(p.total, Some(10));
            assert_eq!(p.bytes_done, Some(2_500_000));
            // Negative bytesTotal is safely ignored as None (never wraps to u64::MAX).
            assert_eq!(p.bytes_total, None);
            assert_eq!(p.item.as_deref(), Some("crow-ui"));
            assert_eq!(p.label.as_deref(), Some("Downloading"));
        }
        other => panic!("expected Progress, got {other:?}"),
    }

    // Unknown notification method is silently ignored.
    let unknown_params = json::parse(r#"{"foo":"bar"}"#).unwrap();
    assert_eq!(parse_notification_event("build/futureMetric", Some(&unknown_params)), None);

    // C. Simulating an OLDER CLI reading ONLY legacy keys from a NEWER daemon's payload:
    //    `message`, `phase`, `percent`, `status` stay valid and self-contained.
    assert_eq!(
        future_params.get("message").and_then(JsonValue::as_str),
        Some("Downloading 4/10 (2.5 MB): crow-ui")
    );
    assert_eq!(future_params.get("phase").and_then(JsonValue::as_str), Some("resolve"));
    assert_eq!(future_params.get("percent").and_then(JsonValue::as_i64), Some(24));
}

// ---------------------------------------------------------------------------
// 4. End-to-end: --json silence / NDJSON throttling & real PTY vs piped
// ---------------------------------------------------------------------------

#[test]
fn build_json_is_silent_on_progress_and_dev_json_throttles_bursts() {
    let proj = temp_dir("json-prog");
    let mut notes = Vec::new();
    for i in 1..=30i64 {
        let p = JsonObjectBuilder::new()
            .str_field("phase", "resolve")
            .str_field("status", "running")
            .str_field("message", format!("Downloading {i}/30: lib-{i}"))
            .int_field("percent", 24)
            .int_field("done", i)
            .int_field("total", 30)
            .int_field("bytesDone", i * 100_000)
            .str_field("item", format!("lib-{i}"))
            .str_field("label", "Downloading")
            .build();
        notes.push((Duration::ZERO, progress_note_json(p)));
    }
    let done_p = JsonObjectBuilder::new()
        .str_field("phase", "resolve")
        .str_field("status", "done")
        .str_field("message", "Resolved 30 dependencies")
        .int_field("percent", 28)
        .int_field("durationMs", 400)
        .int_field("count", 30)
        .build();
    notes.push((Duration::ZERO, progress_note_json(done_p)));

    // crow build --json: single JSON object on stdout, ZERO stderr lines.
    let build_res = JsonObjectBuilder::new()
        .bool_field("ok", true)
        .int_field("exitCode", 0)
        .str_field("apkName", "demo-debug.apk")
        .int_field("apkSizeBytes", 1_000_000)
        .int_field("durationMs", 900)
        .str_field("output", "Built")
        .build();
    let srv_b = MockDaemon::spawn("build-json", notes.clone(), build_res);
    let parsed_b = cli::parse_args(&["build", "--json"]).unwrap();
    let mut out_b = Vec::new();
    let mut err_b = Vec::new();
    let code_b = crow_cli::execute(parsed_b, &srv_b.crow_home, &proj, &mut out_b, &mut err_b);
    srv_b.join();
    assert_eq!(code_b, 0);
    assert!(err_b.is_empty(), "build --json must write nothing to stderr");
    let stdout_b = String::from_utf8(out_b).unwrap();
    assert_eq!(stdout_b.lines().count(), 1, "build --json must emit 1 JSON object:\n{stdout_b}");
    assert_eq!(
        json::parse(stdout_b.trim()).unwrap().get("ok").and_then(JsonValue::as_bool),
        Some(true)
    );

    // crow dev --json (NDJSON): 30 rapid same-phase progress bursts throttle to 1 running + 1 done.
    fs::write(proj.join("crow.jsonc"), "{\n  \"name\": \"demo\"\n}\n").unwrap();
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let fake_sdk = proj.join("sdk");
        let fake_adb = fake_sdk.join("platform-tools/adb");
        fs::create_dir_all(fake_adb.parent().unwrap()).unwrap();
        fs::write(
            &fake_adb,
            "#!/bin/sh\necho 'List of devices attached'\necho 'emulator-5554\tdevice model:Pixel_8'\n",
        )
        .unwrap();
        fs::set_permissions(&fake_adb, fs::Permissions::from_mode(0o755)).unwrap();
        fs::write(
            proj.join("local.properties"),
            format!("sdk.dir={}\n", fake_sdk.display()),
        )
        .unwrap();
    }
    let dev_res = JsonObjectBuilder::new()
        .bool_field("ok", true)
        .int_field("exitCode", 0)
        .build();
    let srv_d = MockDaemon::spawn("dev-ndjson", notes, dev_res);
    let parsed_d = cli::parse_args(&["dev", "--json", "-s", "emulator-5554"]).unwrap();
    let mut out_d = Vec::new();
    let mut err_d = Vec::new();
    let code_d = crow_cli::execute(parsed_d, &srv_d.crow_home, &proj, &mut out_d, &mut err_d);
    srv_d.join();
    assert_eq!(code_d, 0);
    let stdout_d = String::from_utf8(out_d).unwrap();
    let progress_lines: Vec<JsonValue> = stdout_d
        .lines()
        .filter_map(|l| json::parse(l).ok())
        .filter(|v| v.get("event").and_then(JsonValue::as_str) == Some("progress"))
        .collect();
    assert_eq!(
        progress_lines.len(),
        2,
        "30 rapid NDJSON progress events must throttle to 1 running + 1 done, got:\n{stdout_d}"
    );
    assert_eq!(progress_lines[0].get("done").and_then(JsonValue::as_i64), Some(1));
    assert_eq!(progress_lines[0].get("total").and_then(JsonValue::as_i64), Some(30));
    assert_eq!(progress_lines[0].get("item").and_then(JsonValue::as_str), Some("lib-1"));
    assert_eq!(progress_lines[1].get("status").and_then(JsonValue::as_str), Some("done"));

    let _ = fs::remove_dir_all(&proj);
}

#[cfg(unix)]
#[test]
fn real_pty_renders_throttled_live_progress_while_piped_stays_plain() {
    let bin = Path::new(env!("CARGO_BIN_EXE_crow"));
    let proj = temp_dir("pty-prog");

    let mut notes = Vec::new();
    // Start resolve, then burst 80 rapid updates in < 20ms, then wait 110ms and send one more, then settle.
    notes.push((
        Duration::ZERO,
        progress_note_json(
            JsonObjectBuilder::new()
                .str_field("phase", "resolve")
                .str_field("status", "running")
                .str_field("message", "Resolving dependencies")
                .int_field("percent", 20)
                .build(),
        ),
    ));
    for i in 1..=80i64 {
        notes.push((
            Duration::ZERO,
            progress_note_json(
                JsonObjectBuilder::new()
                    .str_field("phase", "resolve")
                    .str_field("status", "running")
                    .str_field("message", format!("Downloading {i}/80: crow-ui"))
                    .int_field("percent", 24)
                    .int_field("done", i)
                    .int_field("total", 80)
                    .int_field("bytesDone", i * 50_000)
                    .str_field("item", "crow-ui")
                    .str_field("label", "Downloading")
                    .build(),
            ),
        ));
    }
    notes.push((
        Duration::from_millis(120),
        progress_note_json(
            JsonObjectBuilder::new()
                .str_field("phase", "resolve")
                .str_field("status", "running")
                .str_field("message", "Downloading 80/80: crow-lens")
                .int_field("percent", 26)
                .int_field("done", 80)
                .int_field("total", 80)
                .int_field("bytesDone", 4_000_000)
                .str_field("item", "crow-lens")
                .str_field("label", "Downloading")
                .build(),
        ),
    ));
    notes.push((
        Duration::from_millis(120),
        progress_note_json(
            JsonObjectBuilder::new()
                .str_field("phase", "resolve")
                .str_field("status", "done")
                .str_field("message", "Resolved 80 dependencies")
                .int_field("percent", 28)
                .int_field("durationMs", 250)
                .int_field("count", 80)
                .build(),
        ),
    ));

    let res = JsonObjectBuilder::new()
        .bool_field("ok", true)
        .int_field("exitCode", 0)
        .str_field("apkName", "demo-debug.apk")
        .int_field("apkSizeBytes", 2_000_000)
        .int_field("durationMs", 400)
        .str_field("output", "Built")
        .build();

    let srv = MockDaemon::spawn("pty-live", notes.clone(), res.clone());
    let script = r#"
import os, pty, select, subprocess, sys, fcntl, struct, termios
m, s = pty.openpty()
fcntl.ioctl(s, termios.TIOCSWINSZ, struct.pack("HHHH", 24, 100, 0, 0))
env = os.environ.copy()
env["CROW_HOME"] = sys.argv[2]
env["TERM"] = "xterm-256color"
env["LC_ALL"] = "en_US.UTF-8"
env.pop("NO_COLOR", None)
# Every variable crow reads as "running in CI" (term.rs detect_ci); GitHub Actions sets GITHUB_ACTIONS.
for key in ("CI", "GITHUB_ACTIONS", "GITLAB_CI", "BUILDKITE", "TF_BUILD", "JENKINS_URL"):
    env.pop(key, None)
p = subprocess.Popen([sys.argv[1], "build"], cwd=sys.argv[3], env=env, stdin=s, stdout=s, stderr=s, close_fds=True)
os.close(s)
out = bytearray()
while True:
    r, _, _ = select.select([m], [], [], 0.2)
    if r:
        try:
            d = os.read(m, 4096)
            if not d: break
            out.extend(d)
        except OSError:
            break
    elif p.poll() is not None:
        break
os.close(m)
rc = p.wait()
sys.stdout.buffer.write(out)
sys.exit(rc)
"#;
    let pty_out = Command::new("python3")
        .arg("-c")
        .arg(script)
        .arg(bin)
        .arg(&srv.crow_home)
        .arg(&proj)
        .output()
        .expect("run python3 pty");
    srv.join();
    assert!(pty_out.status.success(), "pty crow build failed: {:?}", pty_out.status);
    let raw = String::from_utf8_lossy(&pty_out.stdout);
    let redraw_count = raw.matches("\r\x1b[2K").count();
    assert!(
        redraw_count >= 2 && redraw_count < 25,
        "80-event burst must be throttled on PTY (expected 2..25 redraws, got {redraw_count})"
    );
    let stripped = strip_ansi(&raw);
    assert!(stripped.contains("Downloading"), "expected Downloading on PTY:\n{stripped}");
    assert!(stripped.contains("80/80"), "expected 80/80 on PTY:\n{stripped}");
    assert!(stripped.contains("4.0 MB"), "expected 4.0 MB on PTY:\n{stripped}");
    assert!(stripped.contains("crow-lens"), "expected crow-lens on PTY:\n{stripped}");
    assert!(stripped.contains("✓ Resolved 80 dependencies"), "expected settled step:\n{stripped}");
    assert!(raw.contains("\x1b[?25h"), "cursor must be restored on exit");

    // Same burst piped: ZERO redraws, ZERO spinner glyphs, ZERO flood.
    let srv_p = MockDaemon::spawn("piped-burst", notes, res);
    let piped_out = Command::new(bin)
        .arg("build")
        .current_dir(&proj)
        .env("CROW_HOME", &srv_p.crow_home)
        .env("TERM", "xterm-256color")
        .env("LC_ALL", "en_US.UTF-8")
        .env_remove("NO_COLOR")
        .env_remove("CI")
        .env_remove("GITHUB_ACTIONS")
        .env_remove("GITLAB_CI")
        .env_remove("BUILDKITE")
        .env_remove("TF_BUILD")
        .env_remove("JENKINS_URL")
        .output()
        .expect("run piped crow build");
    srv_p.join();
    assert!(piped_out.status.success());
    let piped_err = String::from_utf8_lossy(&piped_out.stderr);
    assert!(!piped_err.contains('\r'), "piped stderr must never contain CR:\n{piped_err}");
    assert!(!piped_err.contains("\x1b["), "piped stderr must never contain ANSI:\n{piped_err}");
    assert_eq!(piped_err.lines().count(), 1, "fast piped burst must only print settled line:\n{piped_err}");
    assert!(piped_err.contains("✓ Resolved 80 dependencies"));

    let _ = fs::remove_dir_all(&proj);
}
