//! End-to-end tests for the `crow-daemon` v1 wire protocol, handshake, streaming RPC, and fast-path commands.

#[cfg(unix)]
mod unix_mock_daemon_tests {
    use std::fs;
    use std::os::unix::net::UnixListener;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::thread;
    use std::time::Duration;

    use crow_cli::cli;
    use crow_cli::discovery::{DaemonInfo, TransportKind};
    use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
    use crow_cli::protocol::{
        self, Frame, LogStream, ProtocolError, RpcOutcome, CHANNEL_HELLO, CHANNEL_RPC,
        PROTOCOL_VERSION,
    };
    use crow_cli::transport;

    static TEST_SEQ: AtomicU64 = AtomicU64::new(1);

    fn temp_test_dir(tag: &str) -> PathBuf {
        let seq = TEST_SEQ.fetch_add(1, Ordering::Relaxed);
        // Keep socket path short to stay well under macOS SUN_LEN (104 bytes).
        let dir = PathBuf::from(format!("/tmp/crow-rs-{tag}-{}-{seq}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn write_daemon_json(dir: &PathBuf, sock_path: &PathBuf, token: &str) {
        let doc = JsonObjectBuilder::new()
            .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
            .str_field("transport", "unix")
            .str_field("endpoint", sock_path.to_string_lossy())
            .str_field("token", token)
            .int_field("pid", i64::from(std::process::id()))
            .str_field("crowVersion", "0.1.0")
            .build();
        fs::write(dir.join("daemon.json"), doc.to_json_string()).unwrap();
    }

    #[test]
    fn hello_valid_token_and_streaming_rpc_with_exit_code() {
        let dir = temp_test_dir("rpc");
        let sock_path = dir.join("d.sock");
        let expected_token = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2";
        let listener = UnixListener::bind(&sock_path).unwrap();

        let token_owned = expected_token.to_string();
        let server = thread::spawn(move || {
            let (mut conn, _) = listener.accept().unwrap();

            // 1. Validate HELLO frame.
            let hello = protocol::read_frame(&mut conn).unwrap();
            assert_eq!(hello.channel_kind, CHANNEL_HELLO);
            assert_eq!(hello.stream_id, 0);
            assert!(hello.payload.len() >= 4);
            let client_ver = u32::from_be_bytes(hello.payload[0..4].try_into().unwrap());
            assert_eq!(client_ver, PROTOCOL_VERSION);
            let client_token = std::str::from_utf8(&hello.payload[4..]).unwrap();
            assert_eq!(client_token, token_owned);

            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_HELLO,
                    stream_id: 0,
                    payload: PROTOCOL_VERSION.to_be_bytes().to_vec(),
                },
            )
            .unwrap();

            // 2. Read build/android JSON-RPC request.
            let req_frame = protocol::read_frame(&mut conn).unwrap();
            assert_eq!(req_frame.channel_kind, CHANNEL_RPC);
            assert_eq!(req_frame.stream_id, 1);
            let req_json = json::parse(std::str::from_utf8(&req_frame.payload).unwrap()).unwrap();
            assert_eq!(
                req_json.get("method").and_then(JsonValue::as_str),
                Some("build/android")
            );
            let req_id = req_json.get("id").and_then(JsonValue::as_i64).unwrap();

            // 3. Push streaming stdout & stderr notifications.
            let notif_out = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .str_field("method", "build/log")
                .field(
                    "params",
                    JsonObjectBuilder::new()
                        .str_field("stream", "stdout")
                        .str_field("line", "Compiling Kotlin K2 sources...")
                        .build(),
                )
                .build();
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_RPC,
                    stream_id: 1,
                    payload: notif_out.to_json_string().into_bytes(),
                },
            )
            .unwrap();

            let notif_err = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .str_field("method", "build/log")
                .field(
                    "params",
                    JsonObjectBuilder::new()
                        .str_field("stream", "stderr")
                        .str_field("line", "warning: unused signal")
                        .build(),
                )
                .build();
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_RPC,
                    stream_id: 1,
                    payload: notif_err.to_json_string().into_bytes(),
                },
            )
            .unwrap();

            // 4. Send final response with non-zero exitCode to verify exact propagation.
            let resp = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .int_field("id", req_id)
                .field(
                    "result",
                    JsonObjectBuilder::new()
                        .int_field("exitCode", 42)
                        .str_field("output", "APK verification failed")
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

        write_daemon_json(&dir, &sock_path, expected_token);

        let cmd = cli::parse_args(&["build"]).unwrap();
        let mut out = Vec::new();
        let mut err = Vec::new();
        let exit_code = crow_cli::execute(cmd, &dir, &dir, &mut out, &mut err);

        server.join().unwrap();

        assert_eq!(exit_code, 42);
        let stdout_str = String::from_utf8(out).unwrap();
        let stderr_str = String::from_utf8(err).unwrap();
        assert!(stdout_str.contains("Compiling Kotlin K2 sources..."));
        // A failure's message goes to stderr, so `crow build > out` still shows it.
        assert!(!stdout_str.contains("APK verification failed"));
        assert!(stderr_str.contains("APK verification failed"));
        assert!(stderr_str.contains("warning: unused signal"));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn hello_rejects_bad_token() {
        let dir = temp_test_dir("auth");
        let sock_path = dir.join("d.sock");
        let listener = UnixListener::bind(&sock_path).unwrap();

        let server = thread::spawn(move || {
            let (mut conn, _) = listener.accept().unwrap();
            let hello = protocol::read_frame(&mut conn).unwrap();
            let token = std::str::from_utf8(&hello.payload[4..]).unwrap();
            assert_eq!(token, "wrong-token");
            // Server closes connection immediately on bad token per spec.
            drop(conn);
        });

        let info = DaemonInfo {
            protocol_version: PROTOCOL_VERSION,
            transport: TransportKind::Unix,
            endpoint: sock_path.to_string_lossy().into_owned(),
            token: "wrong-token".into(),
            pid: std::process::id(),
            crow_version: None,
            java_home: None,
            started_at: None,
        };

        let result = transport::connect_and_handshake(&info, Duration::from_secs(2));
        server.join().unwrap();

        assert!(matches!(result, Err(ProtocolError::HandshakeRejected(_))));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn daemon_status_and_stop_work_against_mock_unix_server() {
        let dir = temp_test_dir("ctrl");
        let sock_path = dir.join("d.sock");
        let token = "deadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef";
        let listener = UnixListener::bind(&sock_path).unwrap();

        let token_owned = token.to_string();
        let server = thread::spawn(move || {
            // Serve 2 sequential connections: daemon/ping (status), then daemon/shutdown (stop).
            for expected_method in ["daemon/ping", "daemon/shutdown"] {
                let (mut conn, _) = listener.accept().unwrap();
                let hello = protocol::read_frame(&mut conn).unwrap();
                assert_eq!(&hello.payload[4..], token_owned.as_bytes());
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
                assert_eq!(
                    parsed.get("method").and_then(JsonValue::as_str),
                    Some(expected_method)
                );
                let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
                let resp = JsonObjectBuilder::new()
                    .str_field("jsonrpc", "2.0")
                    .int_field("id", id)
                    .field(
                        "result",
                        JsonObjectBuilder::new().bool_field("ok", true).build(),
                    )
                    .build();
                protocol::write_frame(
                    &mut conn,
                    &Frame {
                        channel_kind: CHANNEL_RPC,
                        stream_id: 0,
                        payload: resp.to_json_string().into_bytes(),
                    },
                )
                .unwrap();
            }
        });

        write_daemon_json(&dir, &sock_path, token);

        // 1. `crow daemon status --json`
        let mut out = Vec::new();
        let mut err = Vec::new();
        let status_cmd = cli::parse_args(&["daemon", "status", "--json"]).unwrap();
        let rc1 = crow_cli::execute(status_cmd, &dir, &dir, &mut out, &mut err);
        assert_eq!(rc1, 0);
        let status_json = json::parse(String::from_utf8(out).unwrap().trim()).unwrap();
        assert_eq!(
            status_json.get("running").and_then(JsonValue::as_bool),
            Some(true)
        );

        // 2. `crow daemon stop --json`
        let mut out2 = Vec::new();
        let mut err2 = Vec::new();
        let stop_cmd = cli::parse_args(&["daemon", "stop", "--json"]).unwrap();
        let rc2 = crow_cli::execute(stop_cmd, &dir, &dir, &mut out2, &mut err2);
        assert_eq!(rc2, 0);
        let stop_json = json::parse(String::from_utf8(out2).unwrap().trim()).unwrap();
        assert_eq!(
            stop_json.get("stopped").and_then(JsonValue::as_bool),
            Some(true)
        );

        server.join().unwrap();
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn direct_call_rpc_streams_notifications_in_order() {
        let dir = temp_test_dir("stream");
        let sock_path = dir.join("d.sock");
        let token = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";
        let listener = UnixListener::bind(&sock_path).unwrap();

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

            for (stream_name, line) in [
                ("stdout", "step 1"),
                ("stderr", "warn 2"),
                ("stdout", "step 3"),
            ] {
                let n = JsonObjectBuilder::new()
                    .str_field("jsonrpc", "2.0")
                    .str_field("method", "build/log")
                    .field(
                        "params",
                        JsonObjectBuilder::new()
                            .str_field("stream", stream_name)
                            .str_field("line", line)
                            .build(),
                    )
                    .build();
                protocol::write_frame(
                    &mut conn,
                    &Frame {
                        channel_kind: CHANNEL_RPC,
                        stream_id: 7,
                        payload: n.to_json_string().into_bytes(),
                    },
                )
                .unwrap();
            }

            let done = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .int_field("id", 99)
                .field(
                    "result",
                    JsonObjectBuilder::new()
                        .int_field("exitCode", 0)
                        .str_field("output", "done")
                        .build(),
                )
                .build();
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_RPC,
                    stream_id: 7,
                    payload: done.to_json_string().into_bytes(),
                },
            )
            .unwrap();
        });

        let info = DaemonInfo {
            protocol_version: PROTOCOL_VERSION,
            transport: TransportKind::Unix,
            endpoint: sock_path.to_string_lossy().into_owned(),
            token: token.into(),
            pid: std::process::id(),
            crow_version: None,
            java_home: None,
            started_at: None,
        };
        let mut stream = transport::connect_and_handshake(&info, Duration::from_secs(2)).unwrap();
        let mut logs = Vec::new();
        let outcome = protocol::call_rpc(
            &mut stream,
            7,
            99,
            "build/android",
            JsonObjectBuilder::new().build(),
            |s, line| logs.push((s, line.to_string())),
        )
        .unwrap();

        server.join().unwrap();

        assert_eq!(
            logs,
            vec![
                (LogStream::Stdout, "step 1".to_string()),
                (LogStream::Stderr, "warn 2".to_string()),
                (LogStream::Stdout, "step 3".to_string()),
            ]
        );
        match outcome {
            RpcOutcome::Success {
                exit_code, output, ..
            } => {
                assert_eq!(exit_code, 0);
                assert_eq!(output.as_deref(), Some("done"));
            }
            other => panic!("expected Success, got {other:?}"),
        }

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn routes_every_cli_subcommand_to_expected_rpc_method() {
        let dir = temp_test_dir("routes");
        let sock_path = dir.join("d.sock");
        let token = "11223344556677889900aabbccddeeff11223344556677889900aabbccddeeff";
        let listener = UnixListener::bind(&sock_path).unwrap();

        let cases: Vec<(Vec<&str>, &str)> = vec![
            (
                vec!["new", "my-app", "--design-system", "lens", "--routes"],
                "build/new",
            ),
            (vec!["new", "toml-app", "--toml"], "build/new"),
            (vec!["new", "gradle-app", "--gradle"], "build/new"),
            (vec!["build"], "build/android"),
            (vec!["build", "--release", "--minify"], "build/android"),
            (vec!["test", "--filter", "Calc"], "build/test"),
            (vec!["format", "--check", "src/App.kt"], "build/format"),
            (vec!["run", "--device", "emulator-5554"], "build/run"),
            (vec!["add", "build.crow:crow-query"], "build/add"),
            (vec!["dev", "--device", "emulator-5554"], "live/dev"),
            (vec!["inspect", "tree", "--json"], "live/inspect"),
        ];

        let expected_methods: Vec<String> = cases.iter().map(|(_, m)| (*m).to_string()).collect();
        let captured_requests =
            std::sync::Arc::new(std::sync::Mutex::new(Vec::<(String, JsonValue)>::new()));
        let captured_for_server = std::sync::Arc::clone(&captured_requests);
        let server = thread::spawn(move || {
            for expected in expected_methods {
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
                assert_eq!(
                    parsed.get("method").and_then(JsonValue::as_str),
                    Some(expected.as_str())
                );
                let params = parsed.get("params").cloned().unwrap_or(JsonValue::Null);
                captured_for_server
                    .lock()
                    .unwrap()
                    .push((expected.clone(), params));
                let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
                let resp = JsonObjectBuilder::new()
                    .str_field("jsonrpc", "2.0")
                    .int_field("id", id)
                    .field(
                        "result",
                        JsonObjectBuilder::new()
                            .int_field("exitCode", 0)
                            .str_field("output", format!("ok:{expected}"))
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

        write_daemon_json(&dir, &sock_path, token);

        // Plant a minimal manifest + fake 1-device adb via local.properties so `crow run` and
        // `crow dev` pass device preflight deterministically in CI without real devices.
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

        for (args, expected_method) in cases {
            let cmd = cli::parse_args(&args).unwrap();
            let mut out = Vec::new();
            let mut err = Vec::new();
            let rc = crow_cli::execute(cmd, &dir, &dir, &mut out, &mut err);
            assert_eq!(rc, 0, "failed for {expected_method}");
            let stdout_str = String::from_utf8(out).unwrap();
            assert!(
                stdout_str.contains(expected_method),
                "expected output to mention {expected_method}, got: {stdout_str}"
            );
        }

        server.join().unwrap();

        // Assert serialized params for every routed subcommand (cli-showcase #13).
        let recorded = captured_requests.lock().unwrap();
        assert_eq!(recorded.len(), 11);
        // 0: new my-app --design-system lens --routes
        assert_eq!(
            recorded[0].1.get("name").and_then(JsonValue::as_str),
            Some("my-app")
        );
        assert_eq!(
            recorded[0]
                .1
                .get("designSystem")
                .and_then(JsonValue::as_str),
            Some("lens")
        );
        assert_eq!(
            recorded[0].1.get("routes").and_then(JsonValue::as_bool),
            Some(true)
        );
        // 1: new toml-app --toml
        assert_eq!(
            recorded[1].1.get("toml").and_then(JsonValue::as_bool),
            Some(true)
        );
        // 2: new gradle-app --gradle
        assert_eq!(
            recorded[2].1.get("gradle").and_then(JsonValue::as_bool),
            Some(true)
        );
        // 4: build --release --minify
        assert_eq!(
            recorded[4].1.get("release").and_then(JsonValue::as_bool),
            Some(true)
        );
        assert_eq!(
            recorded[4].1.get("minify").and_then(JsonValue::as_bool),
            Some(true)
        );
        // 5: test --filter Calc
        assert_eq!(
            recorded[5].1.get("filter").and_then(JsonValue::as_str),
            Some("Calc")
        );
        // 6: format --check src/App.kt
        assert_eq!(
            recorded[6].1.get("check").and_then(JsonValue::as_bool),
            Some(true)
        );
        assert_eq!(
            recorded[6]
                .1
                .get("paths")
                .and_then(JsonValue::as_array)
                .and_then(|a| a.first())
                .and_then(JsonValue::as_str),
            Some("src/App.kt")
        );
        // 7: run --device emulator-5554
        assert_eq!(
            recorded[7].1.get("device").and_then(JsonValue::as_str),
            Some("emulator-5554")
        );
        // 8: add build.crow:crow-query
        assert_eq!(
            recorded[8].1.get("coordinate").and_then(JsonValue::as_str),
            Some("build.crow:crow-query")
        );
        // 9: dev --device emulator-5554
        assert_eq!(
            recorded[9].1.get("device").and_then(JsonValue::as_str),
            Some("emulator-5554")
        );
        // 10: inspect tree --json
        assert_eq!(
            recorded[10].1.get("target").and_then(JsonValue::as_str),
            Some("tree")
        );
        assert_eq!(
            recorded[10].1.get("json").and_then(JsonValue::as_bool),
            Some(true)
        );

        let _ = fs::remove_dir_all(&dir);
    }
}

mod tcp_mock_daemon_tests {
    use std::net::TcpListener;
    use std::thread;
    use std::time::Duration;

    use crow_cli::discovery::{DaemonInfo, TransportKind};
    use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
    use crow_cli::protocol::{
        self, Frame, RpcOutcome, CHANNEL_HELLO, CHANNEL_RPC, PROTOCOL_VERSION,
    };
    use crow_cli::transport;

    #[test]
    fn tcp_transport_handshake_and_rpc_error_propagation() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let token = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

        let token_owned = token.to_string();
        let server = thread::spawn(move || {
            let (mut conn, _) = listener.accept().unwrap();
            let hello = protocol::read_frame(&mut conn).unwrap();
            assert_eq!(hello.channel_kind, CHANNEL_HELLO);
            assert_eq!(&hello.payload[4..], token_owned.as_bytes());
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
                        .str_field("message", "manifest missing")
                        .field(
                            "data",
                            JsonObjectBuilder::new().int_field("exitCode", 3).build(),
                        )
                        .build(),
                )
                .build();
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_RPC,
                    stream_id: 0,
                    payload: resp.to_json_string().into_bytes(),
                },
            )
            .unwrap();
        });

        let info = DaemonInfo {
            protocol_version: PROTOCOL_VERSION,
            transport: TransportKind::Tcp,
            endpoint: addr.to_string(),
            token: token.into(),
            pid: std::process::id(),
            crow_version: None,
            java_home: None,
            started_at: None,
        };
        let mut stream = transport::connect_and_handshake(&info, Duration::from_secs(2)).unwrap();
        let outcome = protocol::call_rpc(
            &mut stream,
            0,
            5,
            "build/android",
            JsonObjectBuilder::new().build(),
            |_, _| {},
        )
        .unwrap();

        server.join().unwrap();

        match outcome {
            RpcOutcome::RpcError {
                code,
                message,
                data,
            } => {
                assert_eq!(code, -32001);
                assert_eq!(message, "manifest missing");
                assert_eq!(
                    data.as_ref()
                        .and_then(|d| d.get("exitCode"))
                        .and_then(JsonValue::as_i64),
                    Some(3)
                );
            }
            other => panic!("expected RpcError, got {other:?}"),
        }
    }

    #[test]
    fn handles_json_rpc_error_response_with_null_id_without_hanging() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let token = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";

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

            let _req = protocol::read_frame(&mut conn).unwrap();
            // Return a JSON-RPC 2.0 parse error with `"id": null` (keep connection open briefly to ensure no hang).
            let resp = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .field("id", JsonValue::Null)
                .field(
                    "error",
                    JsonObjectBuilder::new()
                        .int_field("code", -32700)
                        .str_field("message", "Parse error")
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
            // Keep socket open briefly so a buggy client that ignores id:null would hang instead of hitting EOF.
            thread::sleep(Duration::from_millis(300));
        });

        let info = DaemonInfo {
            protocol_version: PROTOCOL_VERSION,
            transport: TransportKind::Tcp,
            endpoint: addr.to_string(),
            token: token.into(),
            pid: std::process::id(),
            crow_version: None,
            java_home: None,
            started_at: None,
        };
        let mut stream = transport::connect_and_handshake(&info, Duration::from_secs(2)).unwrap();
        let outcome = protocol::call_rpc(
            &mut stream,
            1,
            7,
            "build/schema",
            JsonObjectBuilder::new().build(),
            |_, _| {},
        )
        .unwrap();

        match outcome {
            RpcOutcome::RpcError { code, message, .. } => {
                assert_eq!(code, -32700);
                assert_eq!(message, "Parse error");
            }
            other => panic!("expected RpcError for id:null, got {other:?}"),
        }
        drop(stream);
        server.join().unwrap();
    }

    #[test]
    fn schema_runs_offline_relative_to_cwd_and_new_toml_sends_toml_flag() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

        let dir = std::env::temp_dir().join(format!("crow-rs-cwd-toml-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let daemon_doc = JsonObjectBuilder::new()
            .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
            .str_field("transport", "tcp")
            .str_field("endpoint", addr.to_string())
            .str_field("token", token)
            .int_field("pid", i64::from(std::process::id()))
            .build();
        std::fs::write(dir.join("daemon.json"), daemon_doc.to_json_string()).unwrap();

        let expected_cwd = dir.to_string_lossy().into_owned();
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
            let params = parsed.get("params").unwrap();
            assert_eq!(
                parsed.get("method").and_then(JsonValue::as_str),
                Some("build/new")
            );
            assert_eq!(params.get("toml").and_then(JsonValue::as_bool), Some(true));
            assert_eq!(
                params.get("cwd").and_then(JsonValue::as_str),
                Some(expected_cwd.as_str())
            );

            let resp = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .int_field("id", id)
                .field(
                    "result",
                    JsonObjectBuilder::new().int_field("exitCode", 0).build(),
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

        let mut out = Vec::new();
        let mut err = Vec::new();
        // `crow schema` runs locally in Rust without touching the daemon at all.
        let schema_cmd =
            crow_cli::cli::parse_args(&["schema", "--out", "rel/crow.schema.json"]).unwrap();
        assert_eq!(
            crow_cli::execute(schema_cmd, &dir, &dir, &mut out, &mut err),
            0
        );
        assert!(dir.join("rel/crow.schema.json").is_file());

        let new_cmd = crow_cli::cli::parse_args(&["new", "toml-demo", "--toml"]).unwrap();
        assert_eq!(
            crow_cli::execute(new_cmd, &dir, &dir, &mut out, &mut err),
            0
        );

        server.join().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn format_command_sends_check_paths_cwd_and_propagates_exit_code() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let token = "1111222233334444555566667777888899990000aaaabbbbccccddddeeeeffff";

        let dir = std::env::temp_dir().join(format!("crow-rs-format-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let daemon_doc = JsonObjectBuilder::new()
            .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
            .str_field("transport", "tcp")
            .str_field("endpoint", addr.to_string())
            .str_field("token", token)
            .int_field("pid", i64::from(std::process::id()))
            .build();
        std::fs::write(dir.join("daemon.json"), daemon_doc.to_json_string()).unwrap();

        let expected_cwd = dir.to_string_lossy().into_owned();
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
            assert_eq!(
                parsed.get("method").and_then(JsonValue::as_str),
                Some("build/format")
            );
            let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
            let params = parsed.get("params").unwrap();
            assert_eq!(params.get("check").and_then(JsonValue::as_bool), Some(true));
            assert_eq!(
                params.get("cwd").and_then(JsonValue::as_str),
                Some(expected_cwd.as_str())
            );
            let paths = params.get("paths").and_then(JsonValue::as_array).unwrap();
            assert_eq!(paths.len(), 2);
            assert_eq!(paths[0].as_str(), Some("src/App.kt"));
            assert_eq!(paths[1].as_str(), Some("src/Home.kt"));

            let resp = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .int_field("id", id)
                .field(
                    "result",
                    JsonObjectBuilder::new()
                        .bool_field("ok", false)
                        .int_field("exitCode", 1)
                        .bool_field("check", true)
                        .field(
                            "changedFiles",
                            JsonValue::Array(vec![JsonValue::String("src/App.kt".into())]),
                        )
                        .str_field("output", "Would reformat 1 file(s):\n  src/App.kt")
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

        let mut out = Vec::new();
        let mut err = Vec::new();
        let cmd = crow_cli::cli::parse_args(&[
            "format",
            "--check",
            "--json",
            "src/App.kt",
            "src/Home.kt",
        ])
        .unwrap();
        let rc = crow_cli::execute(cmd, &dir, &dir, &mut out, &mut err);
        assert_eq!(rc, 1);
        let payload = json::parse(String::from_utf8(out).unwrap().trim()).unwrap();
        assert_eq!(payload.get("ok").and_then(JsonValue::as_bool), Some(false));
        assert_eq!(
            payload.get("check").and_then(JsonValue::as_bool),
            Some(true)
        );
        let changed = payload
            .get("changedFiles")
            .and_then(JsonValue::as_array)
            .unwrap();
        assert_eq!(changed.len(), 1);
        assert_eq!(changed[0].as_str(), Some("src/App.kt"));

        server.join().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }
}
