//! Integration tests for DS-35: `crow lsp` and `crow mcp` routed over `crow-daemon`
//! (`CHANNEL_LSP = 3`, `CHANNEL_MCP = 4`), including framing, exit codes, transparent daemon
//! restart survival, reconnect bounds, and real `crow` <-> `crow-daemon` end-to-end checks.

use std::io::{self, Cursor, Read, Write};
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use crow_cli::daemon::DaemonError;
use crow_cli::discovery::{DaemonInfo, TransportKind};
use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
use crow_cli::protocol::{
    self, Frame, CHANNEL_HELLO, CHANNEL_LSP, CHANNEL_MCP, CHANNEL_RPC, PROTOCOL_VERSION,
    STREAM_SESSION_DATA, STREAM_SESSION_EXIT,
};
use crow_cli::stdio_proxy::{self, MAX_MCP_LINE_BYTES};
use crow_cli::transport::{self, DaemonStream};

/// Deterministic in-memory `Read` fed by an `mpsc::Sender<Vec<u8>>` (dropping sender signals EOF).
struct ChannelReader {
    rx: Receiver<Vec<u8>>,
    buf: Vec<u8>,
    pos: usize,
}

impl ChannelReader {
    fn pair() -> (Sender<Vec<u8>>, Self) {
        let (tx, rx) = mpsc::channel();
        (
            tx,
            Self {
                rx,
                buf: Vec::new(),
                pos: 0,
            },
        )
    }
}

impl Read for ChannelReader {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        while self.pos >= self.buf.len() {
            match self.rx.recv() {
                Ok(chunk) => {
                    self.buf = chunk;
                    self.pos = 0;
                }
                Err(_) => return Ok(0),
            }
        }
        let avail = &self.buf[self.pos..];
        let n = avail.len().min(out.len());
        out[..n].copy_from_slice(&avail[..n]);
        self.pos += n;
        Ok(n)
    }
}

/// `Write` sink forwarding every flushed chunk to an `mpsc::Sender<Vec<u8>>`.
struct ChannelWriter {
    tx: Sender<Vec<u8>>,
    pending: Vec<u8>,
}

impl ChannelWriter {
    fn pair() -> (Self, Receiver<Vec<u8>>) {
        let (tx, rx) = mpsc::channel();
        (
            Self {
                tx,
                pending: Vec::new(),
            },
            rx,
        )
    }
}

impl Write for ChannelWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.pending.extend_from_slice(buf);
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        if !self.pending.is_empty() {
            let chunk = std::mem::take(&mut self.pending);
            let _ = self.tx.send(chunk);
        }
        Ok(())
    }
}

fn lsp_wire(body: &str) -> Vec<u8> {
    let mut out = Vec::new();
    stdio_proxy::write_lsp_message(&mut out, body.as_bytes()).unwrap();
    out
}

fn parse_all_lsp_messages(bytes: &[u8]) -> Vec<JsonValue> {
    let mut cur = Cursor::new(bytes);
    let mut out = Vec::new();
    while let Some(msg) = stdio_proxy::read_lsp_message(&mut cur).unwrap() {
        out.push(json::parse(std::str::from_utf8(&msg).unwrap()).unwrap());
    }
    out
}

fn connect_tcp_mock(addr: std::net::SocketAddr, token: &str) -> Result<DaemonStream, DaemonError> {
    let info = DaemonInfo {
        protocol_version: PROTOCOL_VERSION,
        transport: TransportKind::Tcp,
        endpoint: addr.to_string(),
        token: token.to_string(),
        pid: std::process::id(),
        crow_version: Some("0.1.2".into()),
        java_home: None,
        started_at: None,
    };
    let mut stream = transport::connect_and_handshake(&info, Duration::from_secs(2))?;
    let _ = stream.set_read_timeout(None);
    Ok(stream)
}

fn server_accept_hello(listener: &TcpListener) -> std::net::TcpStream {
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
    conn
}

#[test]
fn lsp_proxy_streams_async_diagnostics_and_propagates_clean_and_ungraceful_exit_codes() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let token = "1".repeat(64);

    let server = thread::spawn(move || {
        // Session 1: initialize + completion + interleaved publishDiagnostics + shutdown + exit -> 0
        {
            let mut conn = server_accept_hello(&listener);
            let f1 = protocol::read_frame(&mut conn).unwrap();
            assert_eq!(f1.channel_kind, CHANNEL_LSP);
            assert_eq!(f1.stream_id, STREAM_SESSION_DATA);
            // Push initialize response
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_LSP,
                    stream_id: STREAM_SESSION_DATA,
                    payload:
                        br#"{"jsonrpc":"2.0","id":1,"result":{"serverInfo":{"name":"crow-lsp"}}}"#
                            .to_vec(),
                },
            )
            .unwrap();
            // Push async publishDiagnostics notification unsolicited
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_LSP,
                    stream_id: STREAM_SESSION_DATA,
                    payload: br#"{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"file:///A.kt","diagnostics":[]}}"#.to_vec(),
                },
            )
            .unwrap();
            // Read shutdown -> reply
            let f2 = protocol::read_frame(&mut conn).unwrap();
            assert!(std::str::from_utf8(&f2.payload)
                .unwrap()
                .contains("\"shutdown\""));
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_LSP,
                    stream_id: STREAM_SESSION_DATA,
                    payload: br#"{"jsonrpc":"2.0","id":2,"result":null}"#.to_vec(),
                },
            )
            .unwrap();
            // Read exit -> send exit code 0 control frame
            let f3 = protocol::read_frame(&mut conn).unwrap();
            assert!(std::str::from_utf8(&f3.payload)
                .unwrap()
                .contains("\"exit\""));
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_LSP,
                    stream_id: STREAM_SESSION_EXIT,
                    payload: protocol::encode_session_exit_payload(0),
                },
            )
            .unwrap();
        }
        // Session 2: exit before shutdown -> exit code 1
        {
            let mut conn = server_accept_hello(&listener);
            let _ = protocol::read_frame(&mut conn).unwrap();
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_LSP,
                    stream_id: STREAM_SESSION_EXIT,
                    payload: protocol::encode_session_exit_payload(1),
                },
            )
            .unwrap();
        }
    });

    // Session 1
    let mut input1 = Vec::new();
    input1.extend(lsp_wire(
        r#"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"#,
    ));
    input1.extend(lsp_wire(
        r#"{"jsonrpc":"2.0","id":2,"method":"shutdown","params":null}"#,
    ));
    input1.extend(lsp_wire(
        r#"{"jsonrpc":"2.0","method":"exit","params":null}"#,
    ));
    let mut out1 = Vec::new();
    let mut err1 = Vec::new();
    let tok1 = token.clone();
    let rc1 = stdio_proxy::run_lsp_proxy_io(Cursor::new(input1), &mut out1, &mut err1, || {
        connect_tcp_mock(addr, &tok1)
    })
    .unwrap();
    assert_eq!(rc1, 0);
    let msgs1 = parse_all_lsp_messages(&out1);
    assert_eq!(
        msgs1.len(),
        3,
        "expected initialize reply + publishDiagnostics + shutdown reply"
    );
    assert_eq!(msgs1[0].get("id").and_then(JsonValue::as_i64), Some(1));
    assert_eq!(
        msgs1[1].get("method").and_then(JsonValue::as_str),
        Some("textDocument/publishDiagnostics")
    );
    assert_eq!(msgs1[2].get("id").and_then(JsonValue::as_i64), Some(2));

    // Session 2
    let input2 = lsp_wire(r#"{"jsonrpc":"2.0","method":"exit","params":null}"#);
    let mut out2 = Vec::new();
    let mut err2 = Vec::new();
    let tok2 = token.clone();
    let rc2 = stdio_proxy::run_lsp_proxy_io(Cursor::new(input2), &mut out2, &mut err2, || {
        connect_tcp_mock(addr, &tok2)
    })
    .unwrap();
    assert_eq!(rc2, 1, "ungraceful LSP exit must return exit code 1");

    server.join().unwrap();
}

#[test]
fn mcp_proxy_flushes_piped_eof_and_rejects_oversized_line_locally() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let token = "2".repeat(64);

    let server = thread::spawn(move || {
        let mut conn = server_accept_hello(&listener);
        let f1 = protocol::read_frame(&mut conn).unwrap();
        assert_eq!(f1.channel_kind, CHANNEL_MCP);
        assert_eq!(f1.stream_id, STREAM_SESSION_DATA);
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_MCP,
                stream_id: STREAM_SESSION_DATA,
                payload: br#"{"jsonrpc":"2.0","id":1,"result":{"tools":[]}}"#.to_vec(),
            },
        )
        .unwrap();
        // Client closes stdin -> half-closes write -> server sees EOF and sends exit 0
        assert!(protocol::read_frame(&mut conn).is_err());
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_MCP,
                stream_id: STREAM_SESSION_EXIT,
                payload: protocol::encode_session_exit_payload(0),
            },
        )
        .unwrap();
    });

    // Oversized line followed by a valid tools/list request
    let mut input = vec![b'x'; MAX_MCP_LINE_BYTES + 16];
    input.push(b'\n');
    input.extend_from_slice(
        b"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}\n",
    );

    let mut out = Vec::new();
    let mut err = Vec::new();
    let rc = stdio_proxy::run_mcp_proxy_io(Cursor::new(input), &mut out, &mut err, || {
        connect_tcp_mock(addr, &token)
    })
    .unwrap();
    assert_eq!(rc, 0);

    let text = String::from_utf8(out).unwrap();
    let lines: Vec<&str> = text.lines().collect();
    assert_eq!(
        lines.len(),
        2,
        "expected local -32600 error + tools/list reply; got:\n{text}"
    );
    let err_json = json::parse(lines[0]).unwrap();
    assert_eq!(
        err_json
            .get("error")
            .and_then(|e| e.get("code"))
            .and_then(JsonValue::as_i64),
        Some(-32600)
    );
    let ok_json = json::parse(lines[1]).unwrap();
    assert_eq!(ok_json.get("id").and_then(JsonValue::as_i64), Some(1));

    server.join().unwrap();
}

#[test]
fn lsp_proxy_survives_daemon_restart_replaying_init_open_docs_and_inflight_request() {
    let listener1 = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr1 = listener1.local_addr().unwrap();
    let listener2 = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr2 = listener2.local_addr().unwrap();
    let token = "3".repeat(64);

    // Daemon 1: answers initialize, receives initialized + didOpen + didChange, then CRASHES/RESTARTS
    // right when textDocument/completion arrives (no STREAM_SESSION_EXIT frame!).
    let daemon1 = thread::spawn(move || {
        let mut conn = server_accept_hello(&listener1);
        let init = protocol::read_frame(&mut conn).unwrap();
        assert!(std::str::from_utf8(&init.payload)
            .unwrap()
            .contains("\"initialize\""));
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_LSP,
                stream_id: STREAM_SESSION_DATA,
                payload: br#"{"jsonrpc":"2.0","id":1,"result":{"serverInfo":{"name":"crow-lsp","gen":1}}}"#.to_vec(),
            },
        )
        .unwrap();

        let _initialized = protocol::read_frame(&mut conn).unwrap();
        let _did_open = protocol::read_frame(&mut conn).unwrap();
        let _did_change = protocol::read_frame(&mut conn).unwrap();
        let comp = protocol::read_frame(&mut conn).unwrap();
        assert!(std::str::from_utf8(&comp.payload)
            .unwrap()
            .contains("\"textDocument/completion\""));
        // Drop socket abruptly without sending STREAM_SESSION_EXIT (simulates daemon restart).
        drop(conn);
    });

    // Daemon 2: MUST receive replayed initialize, initialized, didOpen, didChange, AND the
    // in-flight completion request!
    let daemon2 = thread::spawn(move || {
        let mut conn = server_accept_hello(&listener2);

        // 1. Replayed initialize (proxy must swallow this duplicate reply!)
        let init = protocol::read_frame(&mut conn).unwrap();
        assert!(std::str::from_utf8(&init.payload)
            .unwrap()
            .contains("\"initialize\""));
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_LSP,
                stream_id: STREAM_SESSION_DATA,
                payload: br#"{"jsonrpc":"2.0","id":1,"result":{"serverInfo":{"name":"crow-lsp","gen":2}}}"#.to_vec(),
            },
        )
        .unwrap();

        // 2. Replayed initialized
        let initialized = protocol::read_frame(&mut conn).unwrap();
        assert!(std::str::from_utf8(&initialized.payload)
            .unwrap()
            .contains("\"initialized\""));

        // 3. Replayed didOpen + didChange
        let did_open = protocol::read_frame(&mut conn).unwrap();
        assert!(std::str::from_utf8(&did_open.payload)
            .unwrap()
            .contains("\"textDocument/didOpen\""));
        let did_change = protocol::read_frame(&mut conn).unwrap();
        let change_str = std::str::from_utf8(&did_change.payload).unwrap();
        assert!(change_str.contains("\"textDocument/didChange\""));
        assert!(change_str.contains("UPDATED_BUFFER_TEXT"));

        // 4. Replayed in-flight completion request -> answer it on daemon 2!
        let comp = protocol::read_frame(&mut conn).unwrap();
        assert!(std::str::from_utf8(&comp.payload)
            .unwrap()
            .contains("\"textDocument/completion\""));
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_LSP,
                stream_id: STREAM_SESSION_DATA,
                payload: br#"{"jsonrpc":"2.0","id":2,"result":{"items":[{"label":"padding"}]}}"#
                    .to_vec(),
            },
        )
        .unwrap();

        // 5. Clean shutdown + exit
        let sd = protocol::read_frame(&mut conn).unwrap();
        assert!(std::str::from_utf8(&sd.payload)
            .unwrap()
            .contains("\"shutdown\""));
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_LSP,
                stream_id: STREAM_SESSION_DATA,
                payload: br#"{"jsonrpc":"2.0","id":3,"result":null}"#.to_vec(),
            },
        )
        .unwrap();
        let ex = protocol::read_frame(&mut conn).unwrap();
        assert!(std::str::from_utf8(&ex.payload)
            .unwrap()
            .contains("\"exit\""));
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_LSP,
                stream_id: STREAM_SESSION_EXIT,
                payload: protocol::encode_session_exit_payload(0),
            },
        )
        .unwrap();
    });

    let (stdin_tx, stdin_rx) = ChannelReader::pair();
    let (mut stdout_w, stdout_rx) = ChannelWriter::pair();
    let connect_count = Arc::new(AtomicUsize::new(0));
    let cc = connect_count.clone();
    let tok = token.clone();

    let proxy_thread = thread::spawn(move || {
        let mut err = Vec::new();
        let rc = stdio_proxy::run_lsp_proxy_io(stdin_rx, &mut stdout_w, &mut err, move || {
            let n = cc.fetch_add(1, Ordering::SeqCst);
            let target = if n == 0 { addr1 } else { addr2 };
            connect_tcp_mock(target, &tok)
        })
        .unwrap();
        (rc, String::from_utf8(err).unwrap())
    });

    // Step 1: initialize -> wait for gen 1 reply
    stdin_tx
        .send(lsp_wire(
            r#"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"#,
        ))
        .unwrap();
    let first_chunk = stdout_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    let init_msgs = parse_all_lsp_messages(&first_chunk);
    assert_eq!(init_msgs.len(), 1);
    assert_eq!(init_msgs[0].get("id").and_then(JsonValue::as_i64), Some(1));

    // Step 2: initialized + didOpen + didChange + completion (triggers daemon 1 drop -> reconnect to daemon 2!)
    stdin_tx
        .send(lsp_wire(
            r#"{"jsonrpc":"2.0","method":"initialized","params":{}}"#,
        ))
        .unwrap();
    stdin_tx
        .send(lsp_wire(
            r#"{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":{"uri":"file:///A.kt","languageId":"kotlin","version":1,"text":"val a = 1"}}}"#,
        ))
        .unwrap();
    stdin_tx
        .send(lsp_wire(
            r#"{"jsonrpc":"2.0","method":"textDocument/didChange","params":{"textDocument":{"uri":"file:///A.kt","version":2},"contentChanges":[{"text":"UPDATED_BUFFER_TEXT"}]}}"#,
        ))
        .unwrap();
    stdin_tx
        .send(lsp_wire(
            r#"{"jsonrpc":"2.0","id":2,"method":"textDocument/completion","params":{"textDocument":{"uri":"file:///A.kt"},"position":{"line":0,"character":1}}}"#,
        ))
        .unwrap();

    // Next message editor receives MUST be id=2 completion (NOT a duplicate id=1 initialize!).
    let comp_chunk = stdout_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    let comp_msgs = parse_all_lsp_messages(&comp_chunk);
    assert_eq!(
        comp_msgs.len(),
        1,
        "must not forward duplicate initialize response: {comp_msgs:?}"
    );
    assert_eq!(comp_msgs[0].get("id").and_then(JsonValue::as_i64), Some(2));

    // Step 3: shutdown + exit
    stdin_tx
        .send(lsp_wire(
            r#"{"jsonrpc":"2.0","id":3,"method":"shutdown","params":null}"#,
        ))
        .unwrap();
    let sd_chunk = stdout_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    let sd_msgs = parse_all_lsp_messages(&sd_chunk);
    assert_eq!(sd_msgs[0].get("id").and_then(JsonValue::as_i64), Some(3));

    stdin_tx
        .send(lsp_wire(
            r#"{"jsonrpc":"2.0","method":"exit","params":null}"#,
        ))
        .unwrap();
    drop(stdin_tx);

    let (rc, stderr_log) = proxy_thread.join().unwrap();
    assert_eq!(rc, 0);
    assert_eq!(connect_count.load(Ordering::SeqCst), 2);
    assert!(
        stderr_log.contains("reconnecting"),
        "expected reconnect log on stderr: {stderr_log}"
    );

    daemon1.join().unwrap();
    daemon2.join().unwrap();
}

#[test]
fn mcp_proxy_survives_daemon_restart_failing_inflight_call_and_serving_next() {
    let listener1 = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr1 = listener1.local_addr().unwrap();
    let listener2 = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr2 = listener2.local_addr().unwrap();
    let token = "4".repeat(64);

    let daemon1 = thread::spawn(move || {
        let mut conn = server_accept_hello(&listener1);
        let _init = protocol::read_frame(&mut conn).unwrap();
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_MCP,
                stream_id: STREAM_SESSION_DATA,
                payload: br#"{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18"}}"#
                    .to_vec(),
            },
        )
        .unwrap();
        // Receive tools/call (id=2), then drop abruptly (daemon restart)
        let call = protocol::read_frame(&mut conn).unwrap();
        assert!(std::str::from_utf8(&call.payload)
            .unwrap()
            .contains("\"tools/call\""));
        drop(conn);
    });

    let daemon2 = thread::spawn(move || {
        let mut conn = server_accept_hello(&listener2);
        // Must receive replayed initialize first (NOT re-executed tools/call!)
        let init = protocol::read_frame(&mut conn).unwrap();
        assert!(std::str::from_utf8(&init.payload)
            .unwrap()
            .contains("\"initialize\""));
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_MCP,
                stream_id: STREAM_SESSION_DATA,
                payload: br#"{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18"}}"#
                    .to_vec(),
            },
        )
        .unwrap();

        // Next frame must be id=3 tools/list (proving id=2 was NOT blindly re-executed!)
        let list = protocol::read_frame(&mut conn).unwrap();
        let list_text = std::str::from_utf8(&list.payload).unwrap();
        assert!(
            list_text.contains("\"tools/list\""),
            "expected tools/list on restarted daemon, got {list_text}"
        );
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_MCP,
                stream_id: STREAM_SESSION_DATA,
                payload: br#"{"jsonrpc":"2.0","id":3,"result":{"tools":[{"name":"crow_build"}]}}"#
                    .to_vec(),
            },
        )
        .unwrap();
        assert!(protocol::read_frame(&mut conn).is_err());
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_MCP,
                stream_id: STREAM_SESSION_EXIT,
                payload: protocol::encode_session_exit_payload(0),
            },
        )
        .unwrap();
    });

    let (stdin_tx, stdin_rx) = ChannelReader::pair();
    let (mut stdout_w, stdout_rx) = ChannelWriter::pair();
    let connect_count = Arc::new(AtomicUsize::new(0));
    let cc = connect_count.clone();
    let tok = token.clone();

    let proxy_thread = thread::spawn(move || {
        let mut err = Vec::new();
        stdio_proxy::run_mcp_proxy_io(stdin_rx, &mut stdout_w, &mut err, move || {
            let n = cc.fetch_add(1, Ordering::SeqCst);
            let target = if n == 0 { addr1 } else { addr2 };
            connect_tcp_mock(target, &tok)
        })
        .unwrap()
    });

    stdin_tx
        .send(b"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}\n".to_vec())
        .unwrap();
    let init_line =
        String::from_utf8(stdout_rx.recv_timeout(Duration::from_secs(5)).unwrap()).unwrap();
    assert_eq!(
        json::parse(init_line.trim())
            .unwrap()
            .get("id")
            .and_then(JsonValue::as_i64),
        Some(1)
    );

    // Send tools/call id=2 -> daemon 1 drops -> agent must receive -32001 error for id=2
    stdin_tx
        .send(b"{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"crow_act\"}}\n".to_vec())
        .unwrap();
    let err_line =
        String::from_utf8(stdout_rx.recv_timeout(Duration::from_secs(5)).unwrap()).unwrap();
    let err_parsed = json::parse(err_line.trim()).unwrap();
    assert_eq!(err_parsed.get("id").and_then(JsonValue::as_i64), Some(2));
    assert_eq!(
        err_parsed
            .get("error")
            .and_then(|e| e.get("code"))
            .and_then(JsonValue::as_i64),
        Some(-32001)
    );

    // Subsequent tools/list id=3 succeeds seamlessly on daemon 2!
    stdin_tx
        .send(b"{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\",\"params\":{}}\n".to_vec())
        .unwrap();
    let list_line =
        String::from_utf8(stdout_rx.recv_timeout(Duration::from_secs(5)).unwrap()).unwrap();
    let list_parsed = json::parse(list_line.trim()).unwrap();
    assert_eq!(list_parsed.get("id").and_then(JsonValue::as_i64), Some(3));

    drop(stdin_tx);
    let rc = proxy_thread.join().unwrap();
    assert_eq!(rc, 0);
    assert_eq!(connect_count.load(Ordering::SeqCst), 2);

    daemon1.join().unwrap();
    daemon2.join().unwrap();
}

#[test]
fn lsp_proxy_stops_after_bounded_consecutive_reconnects() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let token = "5".repeat(64);

    // Every connection completes HELLO then immediately drops without answering.
    let server = thread::spawn(move || {
        for _ in 0..4 {
            let conn = server_accept_hello(&listener);
            drop(conn);
        }
    });

    let (_stdin_tx, stdin_rx) = ChannelReader::pair();
    let mut out = Vec::new();
    let mut err = Vec::new();
    let attempts = Arc::new(AtomicUsize::new(0));
    let attempts_clone = attempts.clone();
    let res = stdio_proxy::run_lsp_proxy_io(stdin_rx, &mut out, &mut err, move || {
        attempts_clone.fetch_add(1, Ordering::SeqCst);
        connect_tcp_mock(addr, &token)
    });
    assert!(
        res.is_err(),
        "proxy must give up after bounded consecutive reconnects"
    );
    // 1 initial connect + 3 reconnect attempts = 4 total connections.
    assert_eq!(attempts.load(Ordering::SeqCst), 4);
    server.join().unwrap();
}

#[test]
fn attach_against_older_daemon_without_lsp_attach_returns_actionable_error() {
    let dir = PathBuf::from(format!("/tmp/crow-ds35-old-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();

    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let token = "6".repeat(64);
    let info = JsonObjectBuilder::new()
        .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
        .str_field("transport", "tcp")
        .str_field("endpoint", addr.to_string())
        .str_field("token", &token)
        .int_field("pid", i64::from(std::process::id()))
        .str_field("crowVersion", "0.1.2")
        .build();
    std::fs::write(dir.join("daemon.json"), info.to_json_string()).unwrap();

    let server = thread::spawn(move || {
        let mut conn = server_accept_hello(&listener);
        let req = protocol::read_frame(&mut conn).unwrap();
        assert_eq!(req.channel_kind, CHANNEL_RPC);
        let parsed = json::parse(std::str::from_utf8(&req.payload).unwrap()).unwrap();
        assert_eq!(
            parsed.get("method").and_then(JsonValue::as_str),
            Some("lsp/attach")
        );
        let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
        let err_resp = JsonObjectBuilder::new()
            .str_field("jsonrpc", "2.0")
            .int_field("id", id)
            .field(
                "error",
                JsonObjectBuilder::new()
                    .int_field("code", -32601)
                    .str_field("message", "Unknown method 'lsp/attach'")
                    .build(),
            )
            .build();
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_RPC,
                stream_id: 0,
                payload: err_resp.to_json_string().into_bytes(),
            },
        )
        .unwrap();
    });

    let err = stdio_proxy::attach_lsp_session(&dir, dir.to_str().unwrap())
        .err()
        .expect("expected error against older daemon");
    let msg = err.to_string();
    assert!(msg.contains("crow daemon restart"), "unexpected msg: {msg}");
    assert!(msg.contains("--standalone"), "unexpected msg: {msg}");

    server.join().unwrap();
    let _ = std::fs::remove_dir_all(&dir);
}

fn find_installed_daemon_cp() -> Option<String> {
    let manifest_dir = Path::new(env!("CARGO_MANIFEST_DIR"));
    let lib_dir = manifest_dir
        .parent()?
        .join("crow-build/build/install/crow-daemon/lib");
    let entries = std::fs::read_dir(&lib_dir).ok()?;
    let mut jars: Vec<PathBuf> = entries
        .filter_map(Result::ok)
        .map(|e| e.path())
        .filter(|p| p.extension().and_then(|e| e.to_str()) == Some("jar"))
        .collect();
    if jars.is_empty() {
        return None;
    }
    jars.sort();
    let sep = if cfg!(windows) { ";" } else { ":" };
    Some(
        jars.into_iter()
            .map(|p| p.to_string_lossy().into_owned())
            .collect::<Vec<_>>()
            .join(sep),
    )
}

#[test]
fn real_crow_binary_routes_lsp_and_mcp_through_one_shared_daemon_and_survives_restart() {
    let Some(daemon_cp) = find_installed_daemon_cp() else {
        eprintln!(
            "skipping real_crow_binary_routes_lsp_and_mcp_through_one_shared_daemon_and_survives_restart: run `gradle :crow-build:installDist` first"
        );
        return;
    };
    let crow_bin = env!("CARGO_BIN_EXE_crow");
    let base = PathBuf::from(format!("/tmp/crow-ds35-real-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&base);
    let home = base.join("home");
    let proj = base.join("app");
    let src_dir = proj.join("src/main/kotlin/com/example/real");
    std::fs::create_dir_all(&home).unwrap();
    std::fs::create_dir_all(&src_dir).unwrap();
    std::fs::write(
        proj.join("crow.jsonc"),
        r#"{ "name": "real-e2e", "version": "0.1.0", "package": "com.example.real", "crow": "0.1.2", "targets": ["android"] }"#,
    )
    .unwrap();
    let kt_file = src_dir.join("Hello.kt");
    std::fs::write(
        &kt_file,
        "package com.example.real\n\nfun hello(): String = \"hi\"\n",
    )
    .unwrap();

    // Always clean up the daemon we started in this isolated CROW_HOME.
    struct DaemonGuard {
        bin: String,
        home: PathBuf,
        cp: String,
        base: PathBuf,
    }
    impl Drop for DaemonGuard {
        fn drop(&mut self) {
            let _ = Command::new(&self.bin)
                .args(["daemon", "stop"])
                .env("CROW_HOME", &self.home)
                .env("CROW_DAEMON_CP", &self.cp)
                .status();
            let _ = std::fs::remove_dir_all(&self.base);
        }
    }
    let _guard = DaemonGuard {
        bin: crow_bin.to_string(),
        home: home.clone(),
        cp: daemon_cp.clone(),
        base: base.clone(),
    };

    // 1. Start daemon and record its PID.
    let start_out = Command::new(crow_bin)
        .args(["daemon", "start", "--json"])
        .env("CROW_HOME", &home)
        .env("CROW_DAEMON_CP", &daemon_cp)
        .output()
        .unwrap();
    assert!(
        start_out.status.success(),
        "daemon start failed: {:?}",
        start_out
    );
    let start_json = json::parse(std::str::from_utf8(&start_out.stdout).unwrap().trim()).unwrap();
    let daemon_pid_1 = start_json.get("pid").and_then(JsonValue::as_i64).unwrap();

    // 2. Spawn `crow lsp` and keep it running across a `crow daemon restart`!
    let mut lsp_proc = Command::new(crow_bin)
        .args(["lsp", "-C", proj.to_str().unwrap()])
        .env("CROW_HOME", &home)
        .env("CROW_DAEMON_CP", &daemon_cp)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    let mut lsp_in = lsp_proc.stdin.take().unwrap();
    let mut lsp_out = io::BufReader::new(lsp_proc.stdout.take().unwrap());

    let proj_uri = format!("file://{}", std::fs::canonicalize(&proj).unwrap().display());
    let file_uri = format!(
        "file://{}",
        std::fs::canonicalize(&kt_file).unwrap().display()
    );
    lsp_in
        .write_all(&lsp_wire(&format!(
            r#"{{"jsonrpc":"2.0","id":1,"method":"initialize","params":{{"rootUri":"{proj_uri}"}}}}"#
        )))
        .unwrap();
    lsp_in.flush().unwrap();
    let init_bytes = stdio_proxy::read_lsp_message(&mut lsp_out)
        .unwrap()
        .unwrap();
    let init_msg = json::parse(std::str::from_utf8(&init_bytes).unwrap()).unwrap();
    assert_eq!(init_msg.get("id").and_then(JsonValue::as_i64), Some(1));

    // Open a buffer with Modifier.pad for completion
    lsp_in
        .write_all(&lsp_wire(
            r#"{"jsonrpc":"2.0","method":"initialized","params":{}}"#,
        ))
        .unwrap();
    lsp_in
        .write_all(&lsp_wire(&format!(
            r#"{{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{{"textDocument":{{"uri":"{file_uri}","languageId":"kotlin","version":1,"text":"package com.example.real\n\nval m = Modifier.pad\n"}}}}}}"#
        )))
        .unwrap();
    lsp_in.flush().unwrap();

    // 3. While LSP is attached, run `crow mcp` and verify BOTH hit the SAME daemon PID!
    let mut mcp_proc = Command::new(crow_bin)
        .args(["mcp", "-C", proj.to_str().unwrap()])
        .env("CROW_HOME", &home)
        .env("CROW_DAEMON_CP", &daemon_cp)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    {
        let mut mcp_in = mcp_proc.stdin.take().unwrap();
        writeln!(
            mcp_in,
            "{}",
            r#"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}"#
        )
        .unwrap();
        writeln!(
            mcp_in,
            "{}",
            r#"{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"#
        )
        .unwrap();
        writeln!(
            mcp_in,
            "{}",
            r#"{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"crow_diagnostics","arguments":{}}}"#
        )
        .unwrap();
    }
    let mcp_out = mcp_proc.wait_with_output().unwrap();
    assert!(mcp_out.status.success(), "crow mcp failed: {:?}", mcp_out);
    let mcp_lines: Vec<&str> = std::str::from_utf8(&mcp_out.stdout)
        .unwrap()
        .lines()
        .collect();
    assert_eq!(mcp_lines.len(), 3);
    assert_eq!(
        json::parse(mcp_lines[0])
            .unwrap()
            .get("id")
            .and_then(JsonValue::as_i64),
        Some(1)
    );
    assert_eq!(
        json::parse(mcp_lines[1])
            .unwrap()
            .get("id")
            .and_then(JsonValue::as_i64),
        Some(2)
    );
    assert_eq!(
        json::parse(mcp_lines[2])
            .unwrap()
            .get("id")
            .and_then(JsonValue::as_i64),
        Some(3)
    );

    // Confirm daemon PID is still the exact same JVM!
    let status_out = Command::new(crow_bin)
        .args(["daemon", "status", "--json"])
        .env("CROW_HOME", &home)
        .env("CROW_DAEMON_CP", &daemon_cp)
        .output()
        .unwrap();
    let status_json = json::parse(std::str::from_utf8(&status_out.stdout).unwrap().trim()).unwrap();
    assert_eq!(
        status_json.get("pid").and_then(JsonValue::as_i64),
        Some(daemon_pid_1),
        "LSP and MCP must have been served by the single shared daemon JVM"
    );

    // 4. Restart the daemon while `crow lsp` is still attached!
    let restart_out = Command::new(crow_bin)
        .args(["daemon", "restart", "--json"])
        .env("CROW_HOME", &home)
        .env("CROW_DAEMON_CP", &daemon_cp)
        .output()
        .unwrap();
    assert!(
        restart_out.status.success(),
        "daemon restart failed: {:?}",
        restart_out
    );
    let restart_json =
        json::parse(std::str::from_utf8(&restart_out.stdout).unwrap().trim()).unwrap();
    let daemon_pid_2 = restart_json.get("pid").and_then(JsonValue::as_i64).unwrap();
    assert_ne!(
        daemon_pid_1, daemon_pid_2,
        "restart must launch a new daemon PID"
    );

    // Give the proxy a tiny moment to observe EOF and reconnect, then request completion on the
    // previously opened unsaved buffer!
    lsp_in
        .write_all(&lsp_wire(&format!(
            r#"{{"jsonrpc":"2.0","id":2,"method":"textDocument/completion","params":{{"textDocument":{{"uri":"{file_uri}"}},"position":{{"line":2,"character":20}}}}}}"#
        )))
        .unwrap();
    lsp_in.flush().unwrap();

    // Drain any publishDiagnostics notifications until we receive our id=2 completion reply!
    let mut got_completion = false;
    for _ in 0..8 {
        let msg_bytes = stdio_proxy::read_lsp_message(&mut lsp_out)
            .unwrap()
            .unwrap();
        let msg = json::parse(std::str::from_utf8(&msg_bytes).unwrap()).unwrap();
        if msg.get("id").and_then(JsonValue::as_i64) == Some(2) {
            let text = msg.to_json_string();
            assert!(
                text.contains("\"padding\""),
                "reconnected LSP must replay open buffer and return 'padding' completion; got {text}"
            );
            got_completion = true;
            break;
        }
    }
    assert!(
        got_completion,
        "did not receive completion reply after daemon restart"
    );

    // Cleanly shut down LSP
    lsp_in
        .write_all(&lsp_wire(
            r#"{"jsonrpc":"2.0","id":3,"method":"shutdown","params":null}"#,
        ))
        .unwrap();
    lsp_in
        .write_all(&lsp_wire(
            r#"{"jsonrpc":"2.0","method":"exit","params":null}"#,
        ))
        .unwrap();
    lsp_in.flush().unwrap();
    drop(lsp_in);
    let lsp_status = lsp_proc.wait().unwrap();
    assert_eq!(lsp_status.code(), Some(0));

    // 5. Verify --standalone runs in a dedicated JVM without touching or starting crow-daemon.
    let standalone_home = base.join("standalone-home");
    std::fs::create_dir_all(&standalone_home).unwrap();
    let mut standalone_mcp = Command::new(crow_bin)
        .args(["mcp", "--standalone", "-C", proj.to_str().unwrap()])
        .env("CROW_HOME", &standalone_home)
        .env("CROW_DAEMON_CP", &daemon_cp)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    {
        let mut s_in = standalone_mcp.stdin.take().unwrap();
        writeln!(
            s_in,
            "{}",
            r#"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}"#
        )
        .unwrap();
    }
    let s_out = standalone_mcp.wait_with_output().unwrap();
    assert!(
        s_out.status.success(),
        "--standalone mcp failed: {:?}",
        s_out
    );
    assert!(
        std::str::from_utf8(&s_out.stdout)
            .unwrap()
            .contains("crow-mcp"),
        "expected crow-mcp init reply from --standalone"
    );
    assert!(
        !standalone_home.join("daemon.json").exists(),
        "--standalone must not start crow-daemon"
    );
}
