//! Tests for `crow preview --out` CLI parsing, `--help`, shell completions, `--json` output, and
//! `build/preview` daemon wire protocol (`docs/proposal/DX-TESTING-0.1.1.md §2.4`).

use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};

use crow_cli::cli::{self, Command};
use crow_cli::completions;
use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
use crow_cli::term::{EXIT_FAILED, EXIT_OK, EXIT_USAGE};

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(tag: &str) -> PathBuf {
    let seq = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = PathBuf::from(format!("/tmp/crow-prev-{tag}-{}-{seq}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn parses_preview_flags_and_rejects_missing_out_or_bad_density() {
    let parsed = cli::parse_args(&[
        "preview",
        "--out",
        "build/previews",
        "--filter",
        "Dark",
        "--density",
        "2.0",
        "--dump",
        "--locked",
        "--json",
        "-C",
        "/tmp/my-app",
    ])
    .unwrap();
    assert_eq!(
        parsed.command,
        Command::Preview {
            out_dir: "build/previews".into(),
            filter: Some("Dark".into()),
            density: Some(2.0),
            dump: true,
            locked: true,
            project_dir: "/tmp/my-app".into(),
            json: true,
        }
    );

    // Short flags `-o` and `-f` work too.
    let short = cli::parse_args(&["preview", "-o", "out", "-f", "App"]).unwrap();
    assert_eq!(
        short.command,
        Command::Preview {
            out_dir: "out".into(),
            filter: Some("App".into()),
            density: None,
            dump: false,
            locked: false,
            project_dir: ".".into(),
            json: false,
        }
    );

    // Missing required `--out` fails with exit 2 and names `--out` in human and `--json` mode.
    let mut out = Vec::new();
    let mut err = Vec::new();
    let code = crow_cli::run(&["preview"], &mut out, &mut err);
    assert_eq!(code, EXIT_USAGE);
    let err_str = String::from_utf8(err).unwrap();
    assert!(
        err_str.contains("--out"),
        "expected --out in error:\n{err_str}"
    );

    let mut jout = Vec::new();
    let mut jerr = Vec::new();
    let jcode = crow_cli::run(&["preview", "--json"], &mut jout, &mut jerr);
    assert_eq!(jcode, EXIT_USAGE);
    let jval = json::parse(String::from_utf8(jout).unwrap().trim()).unwrap();
    assert_eq!(jval.get("ok").and_then(JsonValue::as_bool), Some(false));
    assert!(
        jval.get("error")
            .and_then(|e| e.get("message"))
            .and_then(JsonValue::as_str)
            .unwrap_or("")
            .contains("--out"),
        "expected --out in json error: {jval:?}"
    );

    // Non-positive and non-numeric `--density` rejected with exit 2.
    for bad in ["0", "-2.5", "NaN", "abc"] {
        let e = cli::parse_args(&["preview", "--out", "out", "--density", bad]).unwrap_err();
        assert_eq!(e.error.exit_code, EXIT_USAGE, "density={bad}");
        assert!(
            e.error.message.contains("--density"),
            "density={bad}: {}",
            e.error.message
        );
    }
}

#[test]
fn help_and_completions_include_preview_command_and_flags() {
    let root_help = cli::render_help(None);
    assert!(
        root_help.contains("preview --out"),
        "root help:\n{root_help}"
    );

    let preview_help = cli::render_help(Some("preview"));
    for needle in [
        "--out",
        "--filter",
        "--density",
        "--dump",
        "--locked",
        "--json",
    ] {
        assert!(
            preview_help.contains(needle),
            "preview --help missing '{needle}':\n{preview_help}"
        );
    }

    for shell in completions::SHELLS {
        let script = completions::script(shell).unwrap();
        assert!(
            script.contains("preview"),
            "{shell} completion missing 'preview'"
        );
        for flag in ["out", "filter", "density", "dump", "locked"] {
            let expected = if *shell == "fish" {
                format!("-l {flag}")
            } else {
                format!("--{flag}")
            };
            assert!(
                script.contains(&expected),
                "{shell} completion missing '{expected}'"
            );
        }
    }
}

#[cfg(unix)]
#[test]
fn preview_routes_build_preview_rpc_and_renders_human_and_json_envelopes() {
    use std::os::unix::net::UnixListener;
    use std::thread;

    use crow_cli::protocol::{self, Frame, CHANNEL_HELLO, CHANNEL_RPC, PROTOCOL_VERSION};

    let home = temp_dir("rpc");
    let proj = home.join("app");
    fs::create_dir_all(&proj).unwrap();
    let sock_path = home.join("d.sock");
    let token = "b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3";
    let daemon_doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
        .str_field("transport", "unix")
        .str_field("endpoint", sock_path.to_string_lossy())
        .str_field("token", token)
        .int_field("pid", i64::from(std::process::id()))
        .str_field("crowVersion", cli::CROW_VERSION)
        .build();
    fs::write(home.join("daemon.json"), daemon_doc.to_json_string()).unwrap();

    let listener = UnixListener::bind(&sock_path).unwrap();
    let server = thread::spawn(move || {
        // Handle two connections: (1) human mode success, (2) --json mode success, (3) failure.
        for run_idx in 0..3 {
            let (mut conn, _) = listener.accept().unwrap();
            let hello = protocol::read_frame(&mut conn).unwrap();
            assert_eq!(hello.channel_kind, CHANNEL_HELLO);
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_HELLO,
                    stream_id: 0,
                    payload: PROTOCOL_VERSION.to_be_bytes().to_vec(),
                },
            )
            .unwrap();

            let req_frame = protocol::read_frame(&mut conn).unwrap();
            let req = json::parse(std::str::from_utf8(&req_frame.payload).unwrap()).unwrap();
            assert_eq!(
                req.get("method").and_then(JsonValue::as_str),
                Some("build/preview")
            );
            let req_id = req.get("id").and_then(JsonValue::as_i64).unwrap();
            let params = req.get("params").unwrap();
            assert_eq!(
                params.get("outDir").and_then(JsonValue::as_str),
                Some("build/previews")
            );

            let result = if run_idx < 2 {
                if run_idx == 1 {
                    assert_eq!(
                        params.get("filter").and_then(JsonValue::as_str),
                        Some("Dark")
                    );
                    assert_eq!(params.get("density").and_then(JsonValue::as_f64), Some(2.0));
                    assert_eq!(params.get("dump").and_then(JsonValue::as_bool), Some(true));
                }
                let item = JsonObjectBuilder::new()
                    .str_field("function", "com.example.app.AppKt.AppPreview")
                    .str_field("name", "Dark · Phone")
                    .int_field("widthDp", 390)
                    .int_field("heightDp", 844)
                    .int_field("widthPx", 780)
                    .int_field("heightPx", 1688)
                    .bool_field("darkTheme", true)
                    .bool_field("rtl", false)
                    .field("fontScale", JsonValue::Float(1.0))
                    .str_field("png", "build/previews/AppPreview__dark-phone.png")
                    .int_field("durationMs", 28)
                    .build();
                JsonObjectBuilder::new()
                    .bool_field("ok", true)
                    .int_field("durationMs", 3620)
                    .str_field("outDir", "build/previews")
                    .field("previews", JsonValue::Array(vec![item]))
                    .field("diagnostics", JsonValue::Array(vec![]))
                    .int_field("exitCode", 0)
                    .str_field("output", "Rendered 1 preview to build/previews (3620 ms)")
                    .build()
            } else {
                let err_obj = JsonObjectBuilder::new()
                    .str_field("kind", "preview_failed")
                    .str_field("message", "No @Preview functions matched filter 'Missing'")
                    .build();
                JsonObjectBuilder::new()
                    .bool_field("ok", false)
                    .int_field("durationMs", 420)
                    .str_field("outDir", "build/previews")
                    .field("previews", JsonValue::Array(vec![]))
                    .field("diagnostics", JsonValue::Array(vec![]))
                    .int_field("exitCode", 1)
                    .str_field("output", "No @Preview functions matched filter 'Missing'")
                    .field("error", err_obj)
                    .build()
            };

            let resp = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .int_field("id", req_id)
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
    });

    // 1. Human mode.
    let mut out1 = Vec::new();
    let mut err1 = Vec::new();
    let p1 = cli::parse_args(&["preview", "--out", "build/previews"]).unwrap();
    let c1 = crow_cli::execute(p1, &home, &proj, &mut out1, &mut err1);
    assert_eq!(c1, EXIT_OK);
    let s1 = String::from_utf8(out1).unwrap();
    assert!(s1.contains("AppPreview"), "{s1}");
    assert!(s1.contains("Dark · Phone"), "{s1}");
    assert!(s1.contains("Rendered 1 preview to build/previews"), "{s1}");

    // 2. --json mode with --filter / --density / --dump.
    let mut out2 = Vec::new();
    let mut err2 = Vec::new();
    let p2 = cli::parse_args(&[
        "preview",
        "--out",
        "build/previews",
        "--filter",
        "Dark",
        "--density",
        "2.0",
        "--dump",
        "--json",
    ])
    .unwrap();
    let c2 = crow_cli::execute(p2, &home, &proj, &mut out2, &mut err2);
    assert_eq!(c2, EXIT_OK);
    let j2 = json::parse(String::from_utf8(out2).unwrap().trim()).unwrap();
    assert_eq!(j2.get("ok").and_then(JsonValue::as_bool), Some(true));
    assert_eq!(
        j2.get("outDir").and_then(JsonValue::as_str),
        Some("build/previews")
    );
    assert_eq!(j2.get("durationMs").and_then(JsonValue::as_u64), Some(3620));
    let arr = j2.get("previews").and_then(JsonValue::as_array).unwrap();
    assert_eq!(arr.len(), 1);
    assert_eq!(
        arr[0].get("png").and_then(JsonValue::as_str),
        Some("build/previews/AppPreview__dark-phone.png")
    );

    // 3. Failure in --json mode exits 1 with ok=false and error object.
    let mut out3 = Vec::new();
    let mut err3 = Vec::new();
    let p3 = cli::parse_args(&[
        "preview",
        "--out",
        "build/previews",
        "--filter",
        "Missing",
        "--json",
    ])
    .unwrap();
    let c3 = crow_cli::execute(p3, &home, &proj, &mut out3, &mut err3);
    assert_eq!(c3, EXIT_FAILED);
    let j3 = json::parse(String::from_utf8(out3).unwrap().trim()).unwrap();
    assert_eq!(j3.get("ok").and_then(JsonValue::as_bool), Some(false));
    assert_eq!(
        j3.get("error")
            .and_then(|e| e.get("kind"))
            .and_then(JsonValue::as_str),
        Some("preview_failed")
    );

    server.join().unwrap();
    let _ = fs::remove_dir_all(&home);
}
