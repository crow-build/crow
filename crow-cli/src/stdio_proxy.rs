//! Full-duplex stdio proxies routing `crow lsp` and `crow mcp` over `crow-daemon` (`DS-35`).
//!
//! Framing:
//! - `crow lsp`: `Content-Length`-framed JSON-RPC 2.0 on stdin/stdout <-> `CHANNEL_LSP` (ch=3)
//! - `crow mcp`: newline-delimited JSON-RPC 2.0 on stdin/stdout <-> `CHANNEL_MCP` (ch=4)
//!
//! Both proxies survive unexpected daemon restarts (for example after `crow upgrade` or jar
//! rebuilds) by reconnecting via `ensure_daemon_running`, re-attaching, and replaying cached
//! session state (`initialize`, `initialized`, open LSP buffers, and idempotent in-flight LSP
//! requests).

use std::collections::{BTreeMap, BTreeSet};
use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::Shutdown;
use std::path::Path;
use std::sync::mpsc::{self, Sender};
use std::thread;
use std::time::Duration;

use crate::daemon::{self, DaemonError};
use crate::json::{self, JsonObjectBuilder, JsonValue};
use crate::protocol::{
    self, Frame, ProtocolError, RpcOutcome, CHANNEL_LSP, CHANNEL_MCP, STREAM_SESSION_DATA,
    STREAM_SESSION_EXIT, STREAM_SESSION_IDLE,
};
use crate::term::EXIT_INTERRUPTED;
use crate::transport::DaemonStream;

/// Maximum LSP JSON-RPC payload size (matches `CrowLspServer.MAX_MESSAGE_BYTES`).
pub const MAX_LSP_MESSAGE_BYTES: usize = 16 * 1024 * 1024;
/// Maximum header lines per LSP frame (matches `CrowLspServer.MAX_HEADER_LINES`).
pub const MAX_LSP_HEADER_LINES: usize = 64;
/// Maximum bytes per LSP header line (matches `CrowLspServer.MAX_HEADER_LINE_BYTES`).
pub const MAX_LSP_HEADER_LINE_BYTES: usize = 8192;
/// Maximum MCP JSON-RPC line length (matches `CrowMcpServer.MAX_LINE_CHARS`).
pub const MAX_MCP_LINE_BYTES: usize = 16 * 1024 * 1024;

/// Maximum consecutive reconnect attempts without a successful response before giving up.
const MAX_CONSECUTIVE_RECONNECTS: usize = 3;
/// Bounded timeout for `lsp/attach`, `mcp/attach`, and `initialize` replay handshakes.
const ATTACH_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
/// Maximum incremental `didChange` messages retained per URI. Past it the buffer is not replayed
/// until the editor sends its full text again (see [`LspSessionState::unreplayable`]).
const MAX_INCREMENTAL_CHANGES_PER_URI: usize = 128;

/// Outcome of reading one newline-delimited MCP message from stdin.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum McpReadResult {
    Eof,
    Message(Vec<u8>),
    Oversized,
}

/// Reads one `Content-Length`-framed LSP JSON-RPC payload from `reader`.
///
/// Returns `Ok(None)` on clean EOF before a frame starts, or `Err(InvalidData)` on malformed
/// headers, conflicting `Content-Length` values, or payloads exceeding [`MAX_LSP_MESSAGE_BYTES`].
pub fn read_lsp_message<R: BufRead>(reader: &mut R) -> io::Result<Option<Vec<u8>>> {
    let mut content_length: Option<usize> = None;
    let mut header_lines: usize = 0;
    let mut saw_header = false;

    loop {
        let Some(line) = read_bounded_header_line(reader, MAX_LSP_HEADER_LINE_BYTES)? else {
            return Ok(None);
        };
        header_lines += 1;
        if header_lines > MAX_LSP_HEADER_LINES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("More than {MAX_LSP_HEADER_LINES} LSP header lines without a message"),
            ));
        }
        if line.is_empty() {
            if content_length.is_some() {
                break;
            }
            if saw_header {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "Missing Content-Length header",
                ));
            }
            continue;
        }
        saw_header = true;
        if let Some(colon) = line.find(':') {
            let key = line[..colon].trim();
            let val = line[colon + 1..].trim();
            if key.eq_ignore_ascii_case("content-length") {
                let parsed = val.parse::<usize>().map_err(|_| {
                    io::Error::new(
                        io::ErrorKind::InvalidData,
                        format!("Invalid Content-Length header: '{val}'"),
                    )
                })?;
                if parsed > MAX_LSP_MESSAGE_BYTES {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        format!(
                            "LSP Content-Length out of bounds: {parsed} (max {MAX_LSP_MESSAGE_BYTES})"
                        ),
                    ));
                }
                if let Some(prev) = content_length {
                    if prev != parsed {
                        return Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            format!("Conflicting Content-Length headers: {prev} vs {parsed}"),
                        ));
                    }
                }
                content_length = Some(parsed);
            }
        }
    }

    let len = content_length.unwrap_or(0);
    let mut body = vec![0u8; len];
    if len > 0 {
        let mut offset = 0;
        while offset < len {
            match reader.read(&mut body[offset..]) {
                Ok(0) => return Ok(None),
                Ok(n) => offset += n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            }
        }
    }
    Ok(Some(body))
}

fn read_bounded_header_line<R: BufRead>(
    reader: &mut R,
    max_bytes: usize,
) -> io::Result<Option<String>> {
    let mut buf = Vec::with_capacity(64);
    let mut byte = [0u8; 1];
    loop {
        match reader.read(&mut byte) {
            Ok(0) => {
                if buf.is_empty() {
                    return Ok(None);
                }
                break;
            }
            Ok(_) => {
                if byte[0] == b'\n' {
                    break;
                }
                if buf.len() >= max_bytes {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        format!("LSP header line exceeds {max_bytes} bytes"),
                    ));
                }
                buf.push(byte[0]);
            }
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        }
    }
    if buf.last() == Some(&b'\r') {
        buf.pop();
    }
    Ok(Some(String::from_utf8_lossy(&buf).into_owned()))
}

/// Writes one `Content-Length`-framed LSP JSON-RPC payload and flushes `writer`.
pub fn write_lsp_message<W: Write>(writer: &mut W, payload: &[u8]) -> io::Result<()> {
    write!(writer, "Content-Length: {}\r\n\r\n", payload.len())?;
    writer.write_all(payload)?;
    writer.flush()
}

/// Reads one newline-delimited MCP JSON-RPC message up to [`MAX_MCP_LINE_BYTES`], skipping blank
/// lines. Lines exceeding the cap are drained until `\n` and reported as [`McpReadResult::Oversized`].
pub fn read_mcp_line<R: BufRead>(reader: &mut R) -> io::Result<McpReadResult> {
    loop {
        let mut buf = Vec::new();
        let mut oversized = false;
        let mut saw_any = false;
        loop {
            let chunk = match reader.fill_buf() {
                Ok(c) => c,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            };
            if chunk.is_empty() {
                if !saw_any {
                    return Ok(McpReadResult::Eof);
                }
                break;
            }
            saw_any = true;
            if let Some(nl) = chunk.iter().position(|&b| b == b'\n') {
                let slice = &chunk[..nl];
                if !oversized {
                    if buf.len() + slice.len() > MAX_MCP_LINE_BYTES {
                        oversized = true;
                        buf.clear();
                    } else {
                        buf.extend_from_slice(slice);
                    }
                }
                reader.consume(nl + 1);
                break;
            } else {
                let len = chunk.len();
                if !oversized {
                    if buf.len() + len > MAX_MCP_LINE_BYTES {
                        oversized = true;
                        buf.clear();
                    } else {
                        buf.extend_from_slice(chunk);
                    }
                }
                reader.consume(len);
            }
        }
        if oversized {
            return Ok(McpReadResult::Oversized);
        }
        if buf.last() == Some(&b'\r') {
            buf.pop();
        }
        let start = buf
            .iter()
            .position(|b| !b.is_ascii_whitespace())
            .unwrap_or(buf.len());
        let end = buf
            .iter()
            .rposition(|b| !b.is_ascii_whitespace())
            .map_or(start, |i| i + 1);
        if start >= end {
            continue;
        }
        return Ok(McpReadResult::Message(buf[start..end].to_vec()));
    }
}

/// Writes one newline-delimited MCP JSON-RPC message and flushes `writer`.
pub fn write_mcp_line<W: Write>(writer: &mut W, payload: &[u8]) -> io::Result<()> {
    writer.write_all(payload)?;
    writer.write_all(b"\n")?;
    writer.flush()
}

/// Connects to (or auto-starts) `crow-daemon` and attaches an LSP session (`lsp/attach`).
pub fn attach_lsp_session(
    crow_home: &Path,
    project_dir: &str,
) -> Result<DaemonStream, DaemonError> {
    let (_info, mut stream) = daemon::ensure_daemon_running(crow_home)?;
    let _ = stream.set_read_timeout(Some(ATTACH_HANDSHAKE_TIMEOUT));
    let params = JsonObjectBuilder::new()
        .str_field("projectDir", project_dir)
        .field("env", crate::build_client_env_node())
        .build();
    let outcome = protocol::call_rpc(&mut stream, 0, 1, "lsp/attach", params, |_, _| {})?;
    validate_attach_outcome("lsp/attach", outcome)?;
    let _ = stream.set_read_timeout(None);
    Ok(stream)
}

/// Connects to (or auto-starts) `crow-daemon` and attaches an MCP session (`mcp/attach`).
pub fn attach_mcp_session(
    crow_home: &Path,
    project_dir: &str,
    host: &str,
    port: u16,
) -> Result<DaemonStream, DaemonError> {
    let (_info, mut stream) = daemon::ensure_daemon_running(crow_home)?;
    let _ = stream.set_read_timeout(Some(ATTACH_HANDSHAKE_TIMEOUT));
    let params = JsonObjectBuilder::new()
        .str_field("projectDir", project_dir)
        .str_field("host", host)
        .int_field("port", i64::from(port))
        .field("env", crate::build_client_env_node())
        .build();
    let outcome = protocol::call_rpc(&mut stream, 0, 1, "mcp/attach", params, |_, _| {})?;
    validate_attach_outcome("mcp/attach", outcome)?;
    let _ = stream.set_read_timeout(None);
    Ok(stream)
}

fn validate_attach_outcome(method: &str, outcome: RpcOutcome) -> Result<(), DaemonError> {
    match outcome {
        RpcOutcome::Success { result, .. } => {
            if result.get("ok").and_then(JsonValue::as_bool) == Some(true) {
                Ok(())
            } else {
                Err(DaemonError::Protocol(ProtocolError::InvalidFrame(format!(
                    "{method} returned ok=false"
                ))))
            }
        }
        RpcOutcome::RpcError { code: -32601, .. } => Err(DaemonError::Protocol(
            ProtocolError::InvalidFrame(format!(
                "running crow-daemon does not support '{method}' (run 'crow daemon restart' or pass --standalone)"
            )),
        )),
        RpcOutcome::RpcError { code, message, .. } => Err(DaemonError::Protocol(
            ProtocolError::InvalidFrame(format!("{method} failed ({code}): {message}")),
        )),
    }
}

/// Runs `crow lsp` proxying process stdin/stdout to the shared `crow-daemon`.
pub fn run_lsp_daemon_proxy(
    crow_home: &Path,
    project_dir: &str,
    err: &mut impl Write,
) -> Result<i32, DaemonError> {
    let home = crow_home.to_path_buf();
    let proj = project_dir.to_string();
    let mut stdout = io::stdout();
    run_lsp_proxy_io(
        io::stdin(),
        &mut stdout,
        err,
        move || attach_lsp_session(&home, &proj),
    )
}

/// Runs `crow mcp` proxying process stdin/stdout to the shared `crow-daemon`.
pub fn run_mcp_daemon_proxy(
    crow_home: &Path,
    project_dir: &str,
    host: &str,
    port: u16,
    err: &mut impl Write,
) -> Result<i32, DaemonError> {
    let home = crow_home.to_path_buf();
    let proj = project_dir.to_string();
    let host_owned = host.to_string();
    let mut stdout = io::stdout();
    run_mcp_proxy_io(
        io::stdin(),
        &mut stdout,
        err,
        move || attach_mcp_session(&home, &proj, &host_owned, port),
    )
}

enum ProxyEvent {
    StdinMessage(Vec<u8>),
    StdinOversized,
    StdinEof,
    StdinError(io::Error),
    DaemonFrame(u64, Frame),
    DaemonClosed(u64),
}

fn spawn_daemon_reader(
    mut stream: DaemonStream,
    conn_gen: u64,
    tx: Sender<ProxyEvent>,
) -> thread::JoinHandle<()> {
    thread::spawn(move || {
        loop {
            match protocol::read_frame(&mut stream) {
                Ok(frame) => {
                    if tx.send(ProxyEvent::DaemonFrame(conn_gen, frame)).is_err() {
                        break;
                    }
                }
                Err(_) => {
                    let _ = tx.send(ProxyEvent::DaemonClosed(conn_gen));
                    break;
                }
            }
        }
    })
}

fn reconnect_with_backoff<F>(connect: &mut F) -> Result<DaemonStream, DaemonError>
where
    F: FnMut() -> Result<DaemonStream, DaemonError>,
{
    let delays = [
        Duration::from_millis(0),
        Duration::from_millis(150),
        Duration::from_millis(350),
    ];
    let mut last_err: Option<DaemonError> = None;
    for (idx, delay) in delays.iter().enumerate() {
        if crate::term::is_interrupted() {
            return Err(DaemonError::Interrupted);
        }
        if idx > 0 {
            thread::sleep(*delay);
        }
        match connect() {
            Ok(stream) => return Ok(stream),
            Err(e) => {
                if matches!(e, DaemonError::Interrupted) {
                    return Err(e);
                }
                last_err = Some(e);
            }
        }
    }
    Err(last_err.unwrap_or_else(|| DaemonError::SpawnFailed("failed to reconnect to crow-daemon".into())))
}

/// Extracts a canonical key for a JSON-RPC request/response `id` field (when present).
fn extract_rpc_id_key(obj: &JsonValue) -> Option<String> {
    let JsonValue::Object(entries) = obj else {
        return None;
    };
    entries
        .iter()
        .find(|(k, _)| k == "id")
        .map(|(_, v)| v.to_json_string())
}

/// The `id`s of a message or batch; with `requests_only`, only of the requests in it (objects with
/// a `method`), so a client's replies to server requests never count as its own requests.
fn extract_rpc_id_values(val: &JsonValue, requests_only: bool) -> Vec<JsonValue> {
    let id_of = |item: &JsonValue| -> Option<JsonValue> {
        let JsonValue::Object(entries) = item else {
            return None;
        };
        if requests_only && !entries.iter().any(|(k, _)| k == "method") {
            return None;
        }
        entries
            .iter()
            .find(|(k, _)| k == "id")
            .map(|(_, id)| id.clone())
    };
    match val {
        JsonValue::Array(items) => items.iter().filter_map(id_of).collect(),
        other => id_of(other).into_iter().collect(),
    }
}

#[derive(Default)]
struct LspSessionState {
    initialize_msg: Option<Vec<u8>>,
    initialize_id_key: Option<String>,
    init_answered: bool,
    initialized_sent: bool,
    shutdown_sent: bool,
    exit_sent: bool,
    open_docs: BTreeMap<String, Vec<Vec<u8>>>,
    /// Buffers edited incrementally past [`MAX_INCREMENTAL_CHANGES_PER_URI`]: replaying a prefix of
    /// their edits would rebuild the wrong text, so they are left out until the editor sends the
    /// whole text again (`didOpen` or a full-sync `didChange`).
    unreplayable: BTreeSet<String>,
    in_flight: Vec<(String, Vec<u8>)>,
}

impl LspSessionState {
    fn observe_outgoing(&mut self, raw: &[u8]) {
        let Ok(text) = std::str::from_utf8(raw) else {
            return;
        };
        let Ok(parsed) = json::parse(text) else {
            return;
        };
        let method = parsed.get("method").and_then(JsonValue::as_str);
        let id_key = extract_rpc_id_key(&parsed);

        match method {
            Some("initialize") if id_key.is_some() => {
                self.initialize_msg = Some(raw.to_vec());
                self.initialize_id_key = id_key.clone();
            }
            Some("initialized") if id_key.is_none() => {
                self.initialized_sent = true;
            }
            Some("shutdown") if id_key.is_some() => {
                self.shutdown_sent = true;
            }
            Some("exit") if id_key.is_none() => {
                self.exit_sent = true;
            }
            Some("textDocument/didOpen") => {
                if let Some(uri) = parsed
                    .get("params")
                    .and_then(|p| p.get("textDocument"))
                    .and_then(|td| td.get("uri"))
                    .and_then(JsonValue::as_str)
                {
                    self.unreplayable.remove(uri);
                    self.open_docs.insert(uri.to_string(), vec![raw.to_vec()]);
                }
            }
            Some("textDocument/didChange") => {
                if let Some(uri) = parsed
                    .get("params")
                    .and_then(|p| p.get("textDocument"))
                    .and_then(|td| td.get("uri"))
                    .and_then(JsonValue::as_str)
                {
                    let is_full_sync = parsed
                        .get("params")
                        .and_then(|p| p.get("contentChanges"))
                        .and_then(JsonValue::as_array)
                        .and_then(|arr| arr.last())
                        .map_or(false, |c| c.get("range").map_or(true, JsonValue::is_null));
                    if is_full_sync {
                        self.unreplayable.remove(uri);
                    } else if self.unreplayable.contains(uri) {
                        return;
                    }
                    let entry = self.open_docs.entry(uri.to_string()).or_default();
                    if is_full_sync && !entry.is_empty() {
                        // Preserve original didOpen (metadata/languageId) and keep only the latest
                        // full-text didChange so memory stays O(open files).
                        entry.truncate(1);
                        entry.push(raw.to_vec());
                    } else if entry.len() < MAX_INCREMENTAL_CHANGES_PER_URI {
                        entry.push(raw.to_vec());
                    } else {
                        self.open_docs.remove(uri);
                        self.unreplayable.insert(uri.to_string());
                    }
                }
            }
            Some("textDocument/didClose") => {
                if let Some(uri) = parsed
                    .get("params")
                    .and_then(|p| p.get("textDocument"))
                    .and_then(|td| td.get("uri"))
                    .and_then(JsonValue::as_str)
                {
                    self.open_docs.remove(uri);
                    self.unreplayable.remove(uri);
                }
            }
            _ => {}
        }

        if let (Some(_), Some(key)) = (method, id_key) {
            self.in_flight.retain(|(k, _)| k != &key);
            self.in_flight.push((key, raw.to_vec()));
        }
    }

    fn observe_incoming(&mut self, raw: &[u8]) {
        let Ok(text) = std::str::from_utf8(raw) else {
            return;
        };
        let Ok(parsed) = json::parse(text) else {
            return;
        };
        // Only responses (no "method", has "id") complete an in-flight request.
        if parsed.get("method").is_some() {
            return;
        }
        if let Some(key) = extract_rpc_id_key(&parsed) {
            self.in_flight.retain(|(k, _)| k != &key);
            if self.initialize_id_key.as_deref() == Some(key.as_str()) {
                self.init_answered = true;
            }
        }
    }

    /// Replays cached LSP session state onto a freshly attached `stream` after daemon restart.
    fn replay_onto(&self, stream: &mut DaemonStream) -> Result<(), ProtocolError> {
        let _ = stream.set_read_timeout(Some(ATTACH_HANDSHAKE_TIMEOUT));
        if self.init_answered {
            if let Some(init_bytes) = &self.initialize_msg {
                protocol::write_frame(
                    stream,
                    &Frame {
                        channel_kind: CHANNEL_LSP,
                        stream_id: STREAM_SESSION_DATA,
                        payload: init_bytes.clone(),
                    },
                )?;
                // Consume and discard the duplicate initialize reply from the restarted daemon.
                loop {
                    let reply = protocol::read_frame(stream)?;
                    if reply.channel_kind != CHANNEL_LSP || reply.stream_id != STREAM_SESSION_DATA {
                        return Err(ProtocolError::InvalidFrame(
                            "unexpected frame while replaying LSP initialize".into(),
                        ));
                    }
                    if let Ok(text) = std::str::from_utf8(&reply.payload) {
                        if let Ok(parsed) = json::parse(text) {
                            if parsed.get("method").is_none()
                                && extract_rpc_id_key(&parsed) == self.initialize_id_key
                            {
                                break;
                            }
                        }
                    }
                }
            }
        }
        if self.initialized_sent {
            protocol::write_frame(
                stream,
                &Frame {
                    channel_kind: CHANNEL_LSP,
                    stream_id: STREAM_SESSION_DATA,
                    payload: br#"{"jsonrpc":"2.0","method":"initialized","params":{}}"#.to_vec(),
                },
            )?;
        }
        for msgs in self.open_docs.values() {
            for msg in msgs {
                protocol::write_frame(
                    stream,
                    &Frame {
                        channel_kind: CHANNEL_LSP,
                        stream_id: STREAM_SESSION_DATA,
                        payload: msg.clone(),
                    },
                )?;
            }
        }
        for (_, req) in &self.in_flight {
            protocol::write_frame(
                stream,
                &Frame {
                    channel_kind: CHANNEL_LSP,
                    stream_id: STREAM_SESSION_DATA,
                    payload: req.clone(),
                },
            )?;
        }
        let _ = stream.set_read_timeout(None);
        Ok(())
    }
}

/// Core testable LSP stdio <-> daemon proxy with transparent reconnect on daemon restart.
pub fn run_lsp_proxy_io<R, Out, Err, F>(
    input: R,
    out: &mut Out,
    err: &mut Err,
    mut connect: F,
) -> Result<i32, DaemonError>
where
    R: Read + Send + 'static,
    Out: Write,
    Err: Write,
    F: FnMut() -> Result<DaemonStream, DaemonError>,
{
    let mut writer_stream: Option<DaemonStream> = Some(connect()?);
    let reader_stream = writer_stream
        .as_ref()
        .unwrap()
        .try_clone()
        .map_err(|e| DaemonError::Protocol(ProtocolError::Io(e)))?;

    let (tx, rx) = mpsc::channel::<ProxyEvent>();
    let mut conn_gen: u64 = 1;
    let _daemon_reader = spawn_daemon_reader(reader_stream, conn_gen, tx.clone());

    let stdin_tx = tx.clone();
    let stdin_handle = thread::spawn(move || {
        let mut reader = BufReader::new(input);
        loop {
            match read_lsp_message(&mut reader) {
                Ok(Some(msg)) => {
                    if stdin_tx.send(ProxyEvent::StdinMessage(msg)).is_err() {
                        break;
                    }
                }
                Ok(None) => {
                    let _ = stdin_tx.send(ProxyEvent::StdinEof);
                    break;
                }
                Err(e) => {
                    let _ = stdin_tx.send(ProxyEvent::StdinError(e));
                    break;
                }
            }
        }
    });

    let mut state = LspSessionState::default();
    let mut stdin_closed = false;
    let mut parked = false;
    let mut consecutive_reconnects: usize = 0;

    let mut try_reconnect = |writer_stream: &mut Option<DaemonStream>,
                             conn_gen: &mut u64,
                             consecutive_reconnects: &mut usize,
                             parked: &mut bool,
                             state: &LspSessionState,
                             from_idle: bool,
                             err: &mut Err|
     -> Result<(), DaemonError> {
        if !from_idle {
            if *consecutive_reconnects >= MAX_CONSECUTIVE_RECONNECTS {
                return Err(DaemonError::Protocol(ProtocolError::InvalidFrame(
                    "crow-daemon disconnected repeatedly; giving up LSP reconnect".into(),
                )));
            }
            *consecutive_reconnects += 1;
            let _ = writeln!(err, "crow lsp: crow-daemon disconnected; reconnecting...");
            let _ = err.flush();
        }

        let mut new_stream = reconnect_with_backoff(&mut connect)?;
        state.replay_onto(&mut new_stream)?;
        let new_reader = new_stream
            .try_clone()
            .map_err(|e| DaemonError::Protocol(ProtocolError::Io(e)))?;
        *conn_gen += 1;
        *writer_stream = Some(new_stream);
        *parked = false;
        if from_idle {
            *consecutive_reconnects = 0;
        }
        let _ = spawn_daemon_reader(new_reader, *conn_gen, tx.clone());
        Ok(())
    };

    let exit_code = loop {
        match rx.recv() {
            Ok(ProxyEvent::StdinMessage(msg)) => {
                state.observe_outgoing(&msg);
                let frame = Frame {
                    channel_kind: CHANNEL_LSP,
                    stream_id: STREAM_SESSION_DATA,
                    payload: msg,
                };
                if parked || writer_stream.is_none() {
                    if crate::term::is_interrupted() {
                        break Ok(EXIT_INTERRUPTED);
                    }
                    if state.exit_sent || state.shutdown_sent {
                        break Ok(if state.shutdown_sent { 0 } else { 1 });
                    }
                    let is_tracked = state.in_flight.iter().any(|(_, b)| b == &frame.payload)
                        || state
                            .open_docs
                            .values()
                            .any(|v| v.iter().any(|b| b == &frame.payload));
                    if let Err(e) = try_reconnect(
                        &mut writer_stream,
                        &mut conn_gen,
                        &mut consecutive_reconnects,
                        &mut parked,
                        &state,
                        true,
                        err,
                    ) {
                        break Err(e);
                    }
                    if !is_tracked {
                        if let Some(ws) = writer_stream.as_mut() {
                            let _ = protocol::write_frame(ws, &frame);
                        }
                    }
                    continue;
                }
                let write_failed = writer_stream
                    .as_mut()
                    .map_or(true, |ws| protocol::write_frame(ws, &frame).is_err());
                if write_failed {
                    if crate::term::is_interrupted() {
                        break Ok(EXIT_INTERRUPTED);
                    }
                    if state.exit_sent || state.shutdown_sent {
                        break Ok(if state.shutdown_sent { 0 } else { 1 });
                    }
                    let is_tracked = state.in_flight.iter().any(|(_, b)| b == &frame.payload)
                        || state
                            .open_docs
                            .values()
                            .any(|v| v.iter().any(|b| b == &frame.payload));
                    if let Err(e) = try_reconnect(
                        &mut writer_stream,
                        &mut conn_gen,
                        &mut consecutive_reconnects,
                        &mut parked,
                        &state,
                        false,
                        err,
                    ) {
                        break Err(e);
                    }
                    if !is_tracked {
                        if let Some(ws) = writer_stream.as_mut() {
                            let _ = protocol::write_frame(ws, &frame);
                        }
                    }
                }
            }
            Ok(ProxyEvent::StdinOversized) => {}
            Ok(ProxyEvent::StdinEof) => {
                stdin_closed = true;
                if parked || writer_stream.is_none() {
                    break Ok(if state.shutdown_sent { 0 } else { 0 });
                }
                if let Some(ws) = writer_stream.as_ref() {
                    let _ = ws.shutdown(Shutdown::Write);
                }
            }
            Ok(ProxyEvent::StdinError(e)) => {
                let _ = writeln!(err, "crow lsp framing error: {e}");
                let _ = err.flush();
                stdin_closed = true;
                if let Some(ws) = writer_stream.as_ref() {
                    let _ = ws.shutdown(Shutdown::Write);
                }
                break Ok(if state.shutdown_sent { 0 } else { 1 });
            }
            Ok(ProxyEvent::DaemonFrame(gen, frame)) => {
                if gen != conn_gen {
                    continue;
                }
                if frame.channel_kind != CHANNEL_LSP {
                    continue;
                }
                match frame.stream_id {
                    STREAM_SESSION_DATA => {
                        consecutive_reconnects = 0;
                        state.observe_incoming(&frame.payload);
                        if let Err(e) = write_lsp_message(out, &frame.payload) {
                            let _ = writeln!(err, "crow lsp stdout error: {e}");
                            break Ok(1);
                        }
                    }
                    STREAM_SESSION_EXIT => {
                        let code = protocol::decode_session_exit_payload(&frame.payload)
                            .unwrap_or(if state.shutdown_sent { 0 } else { 1 });
                        break Ok(code);
                    }
                    STREAM_SESSION_IDLE => {
                        // Daemon is going idle: park without reconnecting until the next message.
                        parked = true;
                        consecutive_reconnects = 0;
                        if let Some(ws) = writer_stream.take() {
                            let _ = ws.shutdown(Shutdown::Both);
                        }
                        if stdin_closed {
                            break Ok(0);
                        }
                    }
                    _ => {}
                }
            }
            Ok(ProxyEvent::DaemonClosed(gen)) => {
                if gen != conn_gen {
                    continue;
                }
                if parked {
                    continue;
                }
                if crate::term::is_interrupted() {
                    break Ok(EXIT_INTERRUPTED);
                }
                if stdin_closed || state.exit_sent || state.shutdown_sent {
                    break Ok(if state.shutdown_sent { 0 } else { 1 });
                }
                if let Err(e) = try_reconnect(
                    &mut writer_stream,
                    &mut conn_gen,
                    &mut consecutive_reconnects,
                    &mut parked,
                    &state,
                    false,
                    err,
                ) {
                    break Err(e);
                }
            }
            Err(_) => break Ok(if state.shutdown_sent { 0 } else { 1 }),
        }
    };

    if let Some(ws) = writer_stream {
        let _ = ws.shutdown(Shutdown::Both);
    }
    if stdin_closed {
        let _ = stdin_handle.join();
    }
    exit_code
}

#[derive(Default)]
struct McpSessionState {
    initialize_msg: Option<Vec<u8>>,
    initialize_id_key: Option<String>,
    init_answered: bool,
    in_flight_ids: Vec<(String, JsonValue)>,
}

impl McpSessionState {
    fn observe_outgoing(&mut self, raw: &[u8]) {
        let Ok(text) = std::str::from_utf8(raw) else {
            return;
        };
        let Ok(parsed) = json::parse(text) else {
            return;
        };
        if parsed.get("method").and_then(JsonValue::as_str) == Some("initialize") {
            if let Some(id_key) = extract_rpc_id_key(&parsed) {
                self.initialize_msg = Some(raw.to_vec());
                self.initialize_id_key = Some(id_key);
            }
        }
        for id in extract_rpc_id_values(&parsed, true) {
            let key = id.to_json_string();
            self.in_flight_ids.retain(|(k, _)| k != &key);
            self.in_flight_ids.push((key, id));
        }
    }

    fn observe_incoming(&mut self, raw: &[u8]) {
        let Ok(text) = std::str::from_utf8(raw) else {
            return;
        };
        let Ok(parsed) = json::parse(text) else {
            return;
        };
        for id in extract_rpc_id_values(&parsed, false) {
            let key = id.to_json_string();
            self.in_flight_ids.retain(|(k, _)| k != &key);
            if self.initialize_id_key.as_deref() == Some(key.as_str()) {
                self.init_answered = true;
            }
        }
    }

    fn fail_in_flight<W: Write>(&mut self, out: &mut W) {
        for (_, id) in self.in_flight_ids.drain(..) {
            let err_obj = JsonObjectBuilder::new()
                .int_field("code", -32001)
                .str_field("message", "crow-daemon restarted while MCP request was in flight")
                .build();
            let resp = JsonObjectBuilder::new()
                .field("error", err_obj)
                .field("id", id)
                .str_field("jsonrpc", "2.0")
                .build();
            let _ = write_mcp_line(out, resp.to_json_string().as_bytes());
        }
    }

    fn replay_initialize_onto(&self, stream: &mut DaemonStream) -> Result<(), ProtocolError> {
        if !self.init_answered {
            return Ok(());
        }
        let Some(init_bytes) = &self.initialize_msg else {
            return Ok(());
        };
        let _ = stream.set_read_timeout(Some(ATTACH_HANDSHAKE_TIMEOUT));
        protocol::write_frame(
            stream,
            &Frame {
                channel_kind: CHANNEL_MCP,
                stream_id: STREAM_SESSION_DATA,
                payload: init_bytes.clone(),
            },
        )?;
        let reply = protocol::read_frame(stream)?;
        if reply.channel_kind != CHANNEL_MCP || reply.stream_id != STREAM_SESSION_DATA {
            return Err(ProtocolError::InvalidFrame(
                "unexpected frame while replaying MCP initialize".into(),
            ));
        }
        let _ = stream.set_read_timeout(None);
        Ok(())
    }
}

/// Core testable MCP stdio <-> daemon proxy with transparent reconnect on daemon restart.
pub fn run_mcp_proxy_io<R, Out, Err, F>(
    input: R,
    out: &mut Out,
    err: &mut Err,
    mut connect: F,
) -> Result<i32, DaemonError>
where
    R: Read + Send + 'static,
    Out: Write,
    Err: Write,
    F: FnMut() -> Result<DaemonStream, DaemonError>,
{
    let mut writer_stream: Option<DaemonStream> = Some(connect()?);
    let reader_stream = writer_stream
        .as_ref()
        .unwrap()
        .try_clone()
        .map_err(|e| DaemonError::Protocol(ProtocolError::Io(e)))?;

    let (tx, rx) = mpsc::channel::<ProxyEvent>();
    let mut conn_gen: u64 = 1;
    let _daemon_reader = spawn_daemon_reader(reader_stream, conn_gen, tx.clone());

    let stdin_tx = tx.clone();
    let stdin_handle = thread::spawn(move || {
        let mut reader = BufReader::new(input);
        loop {
            match read_mcp_line(&mut reader) {
                Ok(McpReadResult::Message(msg)) => {
                    if stdin_tx.send(ProxyEvent::StdinMessage(msg)).is_err() {
                        break;
                    }
                }
                Ok(McpReadResult::Oversized) => {
                    if stdin_tx.send(ProxyEvent::StdinOversized).is_err() {
                        break;
                    }
                }
                Ok(McpReadResult::Eof) => {
                    let _ = stdin_tx.send(ProxyEvent::StdinEof);
                    break;
                }
                Err(e) => {
                    let _ = stdin_tx.send(ProxyEvent::StdinError(e));
                    break;
                }
            }
        }
    });

    let mut state = McpSessionState::default();
    let mut stdin_closed = false;
    let mut parked = false;
    let mut consecutive_reconnects: usize = 0;

    let mut try_reconnect = |writer_stream: &mut Option<DaemonStream>,
                             conn_gen: &mut u64,
                             consecutive_reconnects: &mut usize,
                             parked: &mut bool,
                             state: &mut McpSessionState,
                             from_idle: bool,
                             out: &mut Out,
                             err: &mut Err|
     -> Result<(), DaemonError> {
        if !from_idle {
            // Never blindly re-execute in-flight MCP tool calls that may have side effects.
            state.fail_in_flight(out);
            if *consecutive_reconnects >= MAX_CONSECUTIVE_RECONNECTS {
                return Err(DaemonError::Protocol(ProtocolError::InvalidFrame(
                    "crow-daemon disconnected repeatedly; giving up MCP reconnect".into(),
                )));
            }
            *consecutive_reconnects += 1;
            let _ = writeln!(err, "crow mcp: crow-daemon disconnected; reconnecting...");
            let _ = err.flush();
        }

        let mut new_stream = reconnect_with_backoff(&mut connect)?;
        state.replay_initialize_onto(&mut new_stream)?;
        let new_reader = new_stream
            .try_clone()
            .map_err(|e| DaemonError::Protocol(ProtocolError::Io(e)))?;
        *conn_gen += 1;
        *writer_stream = Some(new_stream);
        *parked = false;
        if from_idle {
            *consecutive_reconnects = 0;
        }
        let _ = spawn_daemon_reader(new_reader, *conn_gen, tx.clone());
        Ok(())
    };

    let exit_code = loop {
        match rx.recv() {
            Ok(ProxyEvent::StdinMessage(msg)) => {
                let frame = Frame {
                    channel_kind: CHANNEL_MCP,
                    stream_id: STREAM_SESSION_DATA,
                    payload: msg.clone(),
                };
                if parked || writer_stream.is_none() {
                    if crate::term::is_interrupted() {
                        break Ok(EXIT_INTERRUPTED);
                    }
                    if let Err(e) = try_reconnect(
                        &mut writer_stream,
                        &mut conn_gen,
                        &mut consecutive_reconnects,
                        &mut parked,
                        &mut state,
                        true,
                        out,
                        err,
                    ) {
                        break Err(e);
                    }
                    state.observe_outgoing(&msg);
                    if let Some(ws) = writer_stream.as_mut() {
                        if let Err(e) = protocol::write_frame(ws, &frame) {
                            break Err(DaemonError::Protocol(e));
                        }
                    }
                    continue;
                }
                let write_failed = writer_stream
                    .as_mut()
                    .map_or(true, |ws| protocol::write_frame(ws, &frame).is_err());
                if write_failed {
                    if crate::term::is_interrupted() {
                        break Ok(EXIT_INTERRUPTED);
                    }
                    if let Err(e) = try_reconnect(
                        &mut writer_stream,
                        &mut conn_gen,
                        &mut consecutive_reconnects,
                        &mut parked,
                        &mut state,
                        false,
                        out,
                        err,
                    ) {
                        break Err(e);
                    }
                    state.observe_outgoing(&msg);
                    if let Some(ws) = writer_stream.as_mut() {
                        if let Err(e) = protocol::write_frame(ws, &frame) {
                            break Err(DaemonError::Protocol(e));
                        }
                    }
                } else {
                    state.observe_outgoing(&msg);
                }
            }
            Ok(ProxyEvent::StdinOversized) => {
                let err_obj = JsonObjectBuilder::new()
                    .int_field("code", -32600)
                    .str_field(
                        "message",
                        format!("MCP message too large (exceeds {MAX_MCP_LINE_BYTES} bytes)"),
                    )
                    .build();
                let resp = JsonObjectBuilder::new()
                    .field("error", err_obj)
                    .field("id", JsonValue::Null)
                    .str_field("jsonrpc", "2.0")
                    .build();
                let _ = write_mcp_line(out, resp.to_json_string().as_bytes());
            }
            Ok(ProxyEvent::StdinEof) => {
                stdin_closed = true;
                if parked || writer_stream.is_none() {
                    break Ok(0);
                }
                if let Some(ws) = writer_stream.as_ref() {
                    let _ = ws.shutdown(Shutdown::Write);
                }
            }
            Ok(ProxyEvent::StdinError(e)) => {
                let _ = writeln!(err, "crow mcp stdin error: {e}");
                let _ = err.flush();
                stdin_closed = true;
                if let Some(ws) = writer_stream.as_ref() {
                    let _ = ws.shutdown(Shutdown::Write);
                }
                break Ok(1);
            }
            Ok(ProxyEvent::DaemonFrame(gen, frame)) => {
                if gen != conn_gen {
                    continue;
                }
                if frame.channel_kind != CHANNEL_MCP {
                    continue;
                }
                match frame.stream_id {
                    STREAM_SESSION_DATA => {
                        consecutive_reconnects = 0;
                        state.observe_incoming(&frame.payload);
                        if let Err(e) = write_mcp_line(out, &frame.payload) {
                            let _ = writeln!(err, "crow mcp stdout error: {e}");
                            break Ok(1);
                        }
                    }
                    STREAM_SESSION_EXIT => {
                        let code = protocol::decode_session_exit_payload(&frame.payload)
                            .unwrap_or(0);
                        break Ok(code);
                    }
                    STREAM_SESSION_IDLE => {
                        // Daemon is going idle: park without reconnecting until the next message.
                        parked = true;
                        consecutive_reconnects = 0;
                        if let Some(ws) = writer_stream.take() {
                            let _ = ws.shutdown(Shutdown::Both);
                        }
                        if stdin_closed {
                            break Ok(0);
                        }
                    }
                    _ => {}
                }
            }
            Ok(ProxyEvent::DaemonClosed(gen)) => {
                if gen != conn_gen {
                    continue;
                }
                if parked {
                    continue;
                }
                if crate::term::is_interrupted() {
                    break Ok(EXIT_INTERRUPTED);
                }
                if stdin_closed {
                    if !state.in_flight_ids.is_empty() {
                        state.fail_in_flight(out);
                        break Ok(1);
                    }
                    break Ok(0);
                }
                if let Err(e) = try_reconnect(
                    &mut writer_stream,
                    &mut conn_gen,
                    &mut consecutive_reconnects,
                    &mut parked,
                    &mut state,
                    false,
                    out,
                    err,
                ) {
                    break Err(e);
                }
            }
            Err(_) => break Ok(0),
        }
    };

    if let Some(ws) = writer_stream {
        let _ = ws.shutdown(Shutdown::Both);
    }
    if stdin_closed {
        let _ = stdin_handle.join();
    }
    exit_code
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn lsp_framing_round_trips_utf8_and_extra_headers() {
        let body = r#"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"note":"héllo 🐦"}}"#;
        let wire = format!(
            "Content-Type: application/vscode-jsonrpc; charset=utf-8\r\nContent-Length: {}\r\n\r\n{}",
            body.len(),
            body
        );
        let mut cursor = Cursor::new(wire.into_bytes());
        let decoded = read_lsp_message(&mut cursor).unwrap().unwrap();
        assert_eq!(decoded, body.as_bytes());
        assert_eq!(read_lsp_message(&mut cursor).unwrap(), None);

        let mut encoded = Vec::new();
        write_lsp_message(&mut encoded, &decoded).unwrap();
        let mut cursor2 = Cursor::new(encoded);
        assert_eq!(read_lsp_message(&mut cursor2).unwrap().unwrap(), body.as_bytes());
    }

    #[test]
    fn lsp_framing_rejects_conflicting_or_missing_content_length() {
        let mut missing = Cursor::new(b"Content-Type: foo\r\n\r\n{}".to_vec());
        assert!(read_lsp_message(&mut missing).is_err());

        let mut conflicting =
            Cursor::new(b"Content-Length: 2\r\nContent-Length: 4\r\n\r\n{}".to_vec());
        assert!(read_lsp_message(&mut conflicting).is_err());
    }

    fn did_change(uri: &str, range: bool, text: &str) -> Vec<u8> {
        let range = if range {
            r#""range":{"start":{"line":0,"character":0},"end":{"line":0,"character":0}},"#
        } else {
            ""
        };
        format!(
            r#"{{"jsonrpc":"2.0","method":"textDocument/didChange","params":{{"textDocument":{{"uri":"{uri}","version":1}},"contentChanges":[{{{range}"text":"{text}"}}]}}}}"#
        )
        .into_bytes()
    }

    #[test]
    fn lsp_replay_leaves_out_a_buffer_whose_edits_passed_the_cap_until_its_full_text_returns() {
        let uri = "file:///a/Main.kt";
        let mut state = LspSessionState::default();
        state.observe_outgoing(
            format!(
                r#"{{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{{"textDocument":{{"uri":"{uri}","languageId":"kotlin","version":0,"text":""}}}}}}"#
            )
            .as_bytes(),
        );
        for _ in 1..MAX_INCREMENTAL_CHANGES_PER_URI {
            state.observe_outgoing(&did_change(uri, true, "x"));
        }
        assert_eq!(state.open_docs[uri].len(), MAX_INCREMENTAL_CHANGES_PER_URI);
        state.observe_outgoing(&did_change(uri, true, "x"));
        assert!(!state.open_docs.contains_key(uri), "a prefix of the edits would be the wrong text");
        state.observe_outgoing(&did_change(uri, true, "x"));
        assert!(!state.open_docs.contains_key(uri), "nor would the edits after it");
        state.observe_outgoing(&did_change(uri, false, "fun main() {}"));
        assert_eq!(state.open_docs[uri], vec![did_change(uri, false, "fun main() {}")]);
    }

    #[test]
    fn mcp_counts_only_requests_as_in_flight() {
        let mut state = McpSessionState::default();
        state.observe_outgoing(br#"{"jsonrpc":"2.0","id":7,"result":{}}"#);
        state.observe_outgoing(br#"[{"jsonrpc":"2.0","id":8,"method":"tools/call"},{"jsonrpc":"2.0","id":9,"result":{}}]"#);
        let ids: Vec<&str> = state.in_flight_ids.iter().map(|(k, _)| k.as_str()).collect();
        assert_eq!(ids, vec!["8"]);
        state.observe_incoming(br#"{"jsonrpc":"2.0","id":8,"result":{}}"#);
        assert!(state.in_flight_ids.is_empty());
    }

    #[test]
    fn mcp_framing_skips_blank_lines_and_handles_crlf() {
        let mut cursor = Cursor::new(b"\n  \r\n{\"id\":1}\r\n{\"id\":2}\n".to_vec());
        assert_eq!(
            read_mcp_line(&mut cursor).unwrap(),
            McpReadResult::Message(br#"{"id":1}"#.to_vec())
        );
        assert_eq!(
            read_mcp_line(&mut cursor).unwrap(),
            McpReadResult::Message(br#"{"id":2}"#.to_vec())
        );
        assert_eq!(read_mcp_line(&mut cursor).unwrap(), McpReadResult::Eof);
    }

    #[test]
    fn mcp_proxy_parks_on_idle_and_survives_more_than_three_idle_cycles() {
        use std::net::{TcpListener, TcpStream};
        use std::sync::{
            atomic::{AtomicUsize, Ordering},
            Arc,
        };

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let connect_count = Arc::new(AtomicUsize::new(0));
        let connect_count_srv = Arc::clone(&connect_count);

        // Mock daemon: serves initialize (+ one ping/call), then sends STREAM_SESSION_IDLE and
        // closes, for 5 separate connections (strictly > MAX_CONSECUTIVE_RECONNECTS = 3).
        let srv = thread::spawn(move || {
            for cycle in 0..5usize {
                let (mut sock, _) = listener.accept().unwrap();
                let mut saw_init = false;
                loop {
                    let Ok(frame) = protocol::read_frame(&mut sock) else {
                        break;
                    };
                    assert_eq!(frame.channel_kind, CHANNEL_MCP);
                    assert_eq!(frame.stream_id, STREAM_SESSION_DATA);
                    let txt = String::from_utf8_lossy(&frame.payload);
                    if txt.contains("\"initialize\"") {
                        saw_init = true;
                        let reply = br#"{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2024-11-05"}}"#.to_vec();
                        protocol::write_frame(
                            &mut sock,
                            &Frame {
                                channel_kind: CHANNEL_MCP,
                                stream_id: STREAM_SESSION_DATA,
                                payload: reply,
                            },
                        )
                        .unwrap();
                        if cycle == 0 {
                            // After initial initialize, go idle immediately!
                            protocol::write_frame(
                                &mut sock,
                                &Frame {
                                    channel_kind: CHANNEL_MCP,
                                    stream_id: STREAM_SESSION_IDLE,
                                    payload: Vec::new(),
                                },
                            )
                            .unwrap();
                            break;
                        }
                    } else {
                        assert!(saw_init, "initialize must be replayed on wake cycle {cycle}");
                        let parsed = json::parse(&txt).unwrap();
                        let id = parsed.get("id").unwrap().to_json_string();
                        let reply = format!(r#"{{"jsonrpc":"2.0","id":{id},"result":{{"cycle":{cycle}}}}}"#);
                        protocol::write_frame(
                            &mut sock,
                            &Frame {
                                channel_kind: CHANNEL_MCP,
                                stream_id: STREAM_SESSION_DATA,
                                payload: reply.into_bytes(),
                            },
                        )
                        .unwrap();
                        // Go idle again after handling the call.
                        protocol::write_frame(
                            &mut sock,
                            &Frame {
                                channel_kind: CHANNEL_MCP,
                                stream_id: STREAM_SESSION_IDLE,
                                payload: Vec::new(),
                            },
                        )
                        .unwrap();
                        break;
                    }
                }
            }
            connect_count_srv.load(Ordering::SeqCst)
        });

        // Drive stdin lazily via a pipe so we verify the proxy stays parked (doesn't reconnect)
        // until the next message actually arrives.
        let (pipe_r, pipe_w) = os_pipe_pair();
        let cc_check = Arc::clone(&connect_count);
        let feeder = thread::spawn(move || {
            let mut w = pipe_w;
            writeln!(w, r#"{{"jsonrpc":"2.0","id":1,"method":"initialize","params":{{}}}}"#).unwrap();
            w.flush().unwrap();
            // Wait long enough that an immediate-reconnect bug would already have reconnected.
            thread::sleep(Duration::from_millis(120));
            assert_eq!(
                cc_check.load(Ordering::SeqCst),
                1,
                "parked proxy must NOT reconnect while idle"
            );
            for i in 2..=5 {
                writeln!(w, r#"{{"jsonrpc":"2.0","id":{i},"method":"tools/list","params":{{}}}}"#).unwrap();
                w.flush().unwrap();
                thread::sleep(Duration::from_millis(60));
            }
            drop(w);
        });

        let cc_conn = Arc::clone(&connect_count);
        let mut out = Vec::new();
        let mut err = Vec::new();
        let code = run_mcp_proxy_io(pipe_r, &mut out, &mut err, move || {
            cc_conn.fetch_add(1, Ordering::SeqCst);
            let s = TcpStream::connect(addr)
                .map_err(|e| DaemonError::Protocol(ProtocolError::Io(e)))?;
            Ok(DaemonStream::Tcp {
                stream: s,
                has_read_timeout: false,
            })
        })
        .unwrap();

        feeder.join().unwrap();
        let total_conns = srv.join().unwrap();
        assert_eq!(code, 0);
        assert_eq!(total_conns, 5, "expected 1 initial + 4 idle-wake connections");
        let out_str = String::from_utf8(out).unwrap();
        assert!(out_str.contains(r#""cycle":4"#), "all 4 post-idle calls must answer: {out_str}");
    }

    fn os_pipe_pair() -> (std::net::TcpStream, std::net::TcpStream) {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let a = l.local_addr().unwrap();
        let client = std::net::TcpStream::connect(a).unwrap();
        let (server, _) = l.accept().unwrap();
        (server, client)
    }
}
