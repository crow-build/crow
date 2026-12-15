//! Unified `crow-daemon` v1 wire protocol framing, `HELLO` handshake, and JSON-RPC 2.0 client.
//!
//! Wire envelope (9-byte big-endian header, max 64 MiB payload):
//! `[u32be payloadLen][u8 channelKind][u32be streamId][payloadBytes]`
//! - `channelKind = 0`: `HELLO` (`[u32be protocolVersion][utf8 token]`, reply `[u32be protocolVersion]`)
//! - `channelKind = 1`: `RPC` (UTF-8 JSON-RPC 2.0 requests, notifications, and responses)
//! - `channelKind = 2`: retired (`CHANNEL_LIVE_BINARY`, removed in DS-34)
//! - `channelKind = 3`: `LSP` (raw UTF-8 LSP JSON-RPC 2.0 messages after `lsp/attach`)
//! - `channelKind = 4`: `MCP` (raw UTF-8 MCP JSON-RPC 2.0 messages after `mcp/attach`)

use std::fmt;
use std::io::{self, Read, Write};

use crate::json::{self, JsonObjectBuilder, JsonValue};

/// Protocol version spoken by this client.
pub const PROTOCOL_VERSION: u32 = 1;

/// Fixed big-endian frame header size in bytes.
pub const HEADER_LEN: usize = 9;

/// Maximum permitted payload length per frame (64 MiB).
pub const MAX_PAYLOAD_LEN: usize = 64 * 1024 * 1024;

/// Handshake channel (`[u32be protocolVersion][utf8 token]`).
pub const CHANNEL_HELLO: u8 = 0;

/// JSON-RPC 2.0 channel.
pub const CHANNEL_RPC: u8 = 1;

// Channel 2 (formerly CHANNEL_LIVE_BINARY) was removed in DS-34 and stays retired on v1.

/// Raw UTF-8 LSP JSON-RPC 2.0 session channel (`DS-35`).
pub const CHANNEL_LSP: u8 = 3;

/// Raw UTF-8 MCP JSON-RPC 2.0 session channel (`DS-35`).
pub const CHANNEL_MCP: u8 = 4;

/// Stream ID carrying a complete UTF-8 JSON-RPC message on `CHANNEL_LSP` or `CHANNEL_MCP`.
pub const STREAM_SESSION_DATA: u32 = 0;

/// Stream ID carrying a 4-byte big-endian exit code when a protocol session ends cleanly.
pub const STREAM_SESSION_EXIT: u32 = 1;

/// Stream ID sent by `crow-daemon` before an idle shutdown so attached proxies park instead of
/// reconnecting immediately (`AGENTIC-CLOUD.md §5.4`).
pub const STREAM_SESSION_IDLE: u32 = 2;

/// A single framed message on a `crow-daemon` v1 connection.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    pub channel_kind: u8,
    pub stream_id: u32,
    pub payload: Vec<u8>,
}

/// Errors encountered during framing, handshake, or JSON-RPC exchange.
#[derive(Debug)]
pub enum ProtocolError {
    Io(io::Error),
    Interrupted,
    PayloadTooLarge(usize),
    HandshakeRejected(String),
    InvalidFrame(String),
    InvalidJson(json::JsonError),
}

impl fmt::Display for ProtocolError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ProtocolError::Io(e) => write!(f, "IPC I/O error: {e}"),
            ProtocolError::Interrupted => write!(f, "Cancelled"),
            ProtocolError::PayloadTooLarge(len) => {
                write!(f, "Frame payload too large: {len} bytes (max {MAX_PAYLOAD_LEN})")
            }
            ProtocolError::HandshakeRejected(msg) => write!(f, "HELLO handshake failed: {msg}"),
            ProtocolError::InvalidFrame(msg) => write!(f, "Invalid protocol frame: {msg}"),
            ProtocolError::InvalidJson(e) => write!(f, "Invalid JSON-RPC payload: {e}"),
        }
    }
}

impl std::error::Error for ProtocolError {}

impl From<io::Error> for ProtocolError {
    fn from(e: io::Error) -> Self {
        ProtocolError::Io(e)
    }
}

impl From<json::JsonError> for ProtocolError {
    fn from(e: json::JsonError) -> Self {
        ProtocolError::InvalidJson(e)
    }
}

/// Writes a single 9-byte-framed message and flushes the stream.
pub fn write_frame<W: Write>(writer: &mut W, frame: &Frame) -> Result<(), ProtocolError> {
    if frame.payload.len() > MAX_PAYLOAD_LEN {
        return Err(ProtocolError::PayloadTooLarge(frame.payload.len()));
    }
    let len_u32 = u32::try_from(frame.payload.len())
        .map_err(|_| ProtocolError::PayloadTooLarge(frame.payload.len()))?;
    let mut header = [0u8; HEADER_LEN];
    header[0..4].copy_from_slice(&len_u32.to_be_bytes());
    header[4] = frame.channel_kind;
    header[5..9].copy_from_slice(&frame.stream_id.to_be_bytes());
    writer.write_all(&header)?;
    if !frame.payload.is_empty() {
        writer.write_all(&frame.payload)?;
    }
    writer.flush()?;
    Ok(())
}

/// Reads a single 9-byte-framed message from `reader`, waking promptly if `SIGINT` is received.
pub fn read_frame<R: Read>(reader: &mut R) -> Result<Frame, ProtocolError> {
    read_frame_inner(reader, true)
}

/// Reads a single 9-byte-framed message without aborting on `term::is_interrupted()` (used by
/// bounded-timeout `build/cancel` control connections sent after Ctrl-C).
pub fn read_frame_uninterruptible<R: Read>(reader: &mut R) -> Result<Frame, ProtocolError> {
    read_frame_inner(reader, false)
}

fn read_frame_inner<R: Read>(reader: &mut R, check_interrupt: bool) -> Result<Frame, ProtocolError> {
    let mut header = [0u8; HEADER_LEN];
    read_exact_mode(reader, &mut header, check_interrupt)?;
    let payload_len = u32::from_be_bytes([header[0], header[1], header[2], header[3]]) as usize;
    if payload_len > MAX_PAYLOAD_LEN {
        return Err(ProtocolError::PayloadTooLarge(payload_len));
    }
    let channel_kind = header[4];
    let stream_id = u32::from_be_bytes([header[5], header[6], header[7], header[8]]);
    let mut payload = vec![0u8; payload_len];
    if payload_len > 0 {
        read_exact_mode(reader, &mut payload, check_interrupt)?;
    }
    Ok(Frame {
        channel_kind,
        stream_id,
        payload,
    })
}

fn read_exact_mode<R: Read>(
    reader: &mut R,
    mut buf: &mut [u8],
    check_interrupt: bool,
) -> Result<(), ProtocolError> {
    while !buf.is_empty() {
        if check_interrupt && crate::term::is_interrupted() {
            return Err(ProtocolError::Interrupted);
        }
        match reader.read(buf) {
            Ok(0) => {
                return Err(ProtocolError::Io(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    "failed to fill whole buffer",
                )));
            }
            Ok(n) => {
                let tmp = buf;
                buf = &mut tmp[n..];
            }
            Err(e) if e.kind() == io::ErrorKind::Interrupted => {
                if check_interrupt && crate::term::is_interrupted() {
                    return Err(ProtocolError::Interrupted);
                }
            }
            Err(e) => return Err(ProtocolError::Io(e)),
        }
    }
    Ok(())
}

/// Encodes the client `HELLO` payload: `[u32be PROTOCOL_VERSION][utf8 token]`.
pub fn encode_hello_payload(token: &str) -> Vec<u8> {
    let mut payload = Vec::with_capacity(4 + token.len());
    payload.extend_from_slice(&PROTOCOL_VERSION.to_be_bytes());
    payload.extend_from_slice(token.as_bytes());
    payload
}

/// Encodes a clean protocol-session exit payload: `[u32be exitCode]`.
pub fn encode_session_exit_payload(exit_code: i32) -> Vec<u8> {
    exit_code.to_be_bytes().to_vec()
}

/// Decodes a protocol-session exit payload (`[u32be exitCode]`) into `exitCode`.
pub fn decode_session_exit_payload(payload: &[u8]) -> Result<i32, ProtocolError> {
    if payload.len() < 4 {
        return Err(ProtocolError::InvalidFrame(format!(
            "truncated session-exit payload ({} bytes)",
            payload.len()
        )));
    }
    Ok(i32::from_be_bytes([
        payload[0], payload[1], payload[2], payload[3],
    ]))
}

/// Performs the mandatory `crow-daemon` v1 `HELLO` authentication handshake.
pub fn hello_handshake<S: Read + Write>(stream: &mut S, token: &str) -> Result<u32, ProtocolError> {
    hello_handshake_inner(stream, token, true)
}

/// Performs `HELLO` handshake without aborting on `term::is_interrupted()` (for post-Ctrl-C
/// `build/cancel` connections).
pub fn hello_handshake_uninterruptible<S: Read + Write>(
    stream: &mut S,
    token: &str,
) -> Result<u32, ProtocolError> {
    hello_handshake_inner(stream, token, false)
}

fn hello_handshake_inner<S: Read + Write>(
    stream: &mut S,
    token: &str,
    check_interrupt: bool,
) -> Result<u32, ProtocolError> {
    let hello = Frame {
        channel_kind: CHANNEL_HELLO,
        stream_id: 0,
        payload: encode_hello_payload(token),
    };
    write_frame(stream, &hello)?;

    let reply = match read_frame_inner(stream, check_interrupt) {
        Ok(frame) => frame,
        Err(ProtocolError::Io(e))
            if matches!(
                e.kind(),
                io::ErrorKind::UnexpectedEof
                    | io::ErrorKind::ConnectionReset
                    | io::ErrorKind::BrokenPipe
            ) =>
        {
            return Err(ProtocolError::HandshakeRejected(
                "daemon closed connection during HELLO (invalid token or version mismatch)".into(),
            ));
        }
        Err(e) => return Err(e),
    };

    if reply.channel_kind != CHANNEL_HELLO {
        return Err(ProtocolError::HandshakeRejected(format!(
            "expected HELLO reply channel {CHANNEL_HELLO}, got {}",
            reply.channel_kind
        )));
    }
    if reply.payload.len() < 4 {
        return Err(ProtocolError::HandshakeRejected(format!(
            "truncated HELLO_OK payload ({} bytes)",
            reply.payload.len()
        )));
    }
    let server_version = u32::from_be_bytes([
        reply.payload[0],
        reply.payload[1],
        reply.payload[2],
        reply.payload[3],
    ]);
    if server_version != PROTOCOL_VERSION {
        return Err(ProtocolError::HandshakeRejected(format!(
            "protocol version mismatch: client={PROTOCOL_VERSION}, server={server_version}"
        )));
    }
    Ok(server_version)
}

/// Log stream targeted by a streaming daemon notification.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LogStream {
    Stdout,
    Stderr,
    /// A build step (`build/progress`), at this percent (0–100): a terminal shows it on one live line.
    Progress(u8),
}

/// Lifecycle state of a `build/progress` step notification.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StepStatus {
    Running,
    Done,
    Failed,
}

/// Structured `build/progress` notification payload (additive fields default gracefully for older
/// daemons that only send `phase`, `message`, and `percent`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProgressEvent {
    pub phase: String,
    pub message: String,
    pub percent: u8,
    pub status: StepStatus,
    pub duration_ms: Option<u64>,
    pub count: Option<u64>,
    pub sub_step: bool,
    pub done: Option<u64>,
    pub total: Option<u64>,
    pub bytes_done: Option<u64>,
    pub bytes_total: Option<u64>,
    pub item: Option<String>,
    pub unit: Option<String>,
    pub label: Option<String>,
}

/// Streaming notification emitted by `crow-daemon` during a JSON-RPC request.
#[derive(Debug, Clone, PartialEq)]
pub enum RpcEvent {
    Progress(ProgressEvent),
    Stdout(String),
    Stderr(String),
    /// Verbose-only daemon log line (`daemon/log` or `verbose: true`).
    DaemonLog(String),
    /// Structured dev-session NDJSON event (`live/event`, e.g. `rebuilding`/`restarted`/`error`).
    LiveEvent(JsonValue),
}

/// Outcome of a JSON-RPC 2.0 request to `crow-daemon`.
#[derive(Debug, Clone, PartialEq)]
pub enum RpcOutcome {
    /// Successful JSON-RPC response containing `result`.
    Success {
        exit_code: i32,
        output: Option<String>,
        result: JsonValue,
    },
    /// JSON-RPC error object returned by the daemon.
    RpcError {
        code: i64,
        message: String,
        data: Option<JsonValue>,
    },
}

/// Sends a JSON-RPC 2.0 request on `CHANNEL_RPC`, streams intermediate notifications to `on_log`,
/// and returns the final matching [`RpcOutcome`].
pub fn call_rpc<S, F>(
    stream: &mut S,
    stream_id: u32,
    request_id: i64,
    method: &str,
    params: JsonValue,
    mut on_log: F,
) -> Result<RpcOutcome, ProtocolError>
where
    S: Read + Write,
    F: FnMut(LogStream, &str),
{
    call_rpc_events(stream, stream_id, request_id, method, params, |ev| match ev {
        RpcEvent::Progress(p) => on_log(LogStream::Progress(p.percent), &p.message),
        RpcEvent::Stdout(line) => on_log(LogStream::Stdout, &line),
        RpcEvent::Stderr(line) | RpcEvent::DaemonLog(line) => on_log(LogStream::Stderr, &line),
        RpcEvent::LiveEvent(_) => {}
    })
}

/// Sends a JSON-RPC 2.0 request on `CHANNEL_RPC`, streams structured [`RpcEvent`] notifications to
/// `on_event`, and returns the final matching [`RpcOutcome`].
pub fn call_rpc_events<S, F>(
    stream: &mut S,
    stream_id: u32,
    request_id: i64,
    method: &str,
    params: JsonValue,
    mut on_event: F,
) -> Result<RpcOutcome, ProtocolError>
where
    S: Read + Write,
    F: FnMut(RpcEvent),
{
    call_rpc_inner(stream, stream_id, request_id, method, params, true, &mut on_event)
}

/// Sends a short control JSON-RPC 2.0 request without aborting on `term::is_interrupted()`
/// (used to deliver `build/cancel` right after `SIGINT`).
pub fn call_rpc_uninterruptible<S: Read + Write>(
    stream: &mut S,
    stream_id: u32,
    request_id: i64,
    method: &str,
    params: JsonValue,
) -> Result<RpcOutcome, ProtocolError> {
    let mut noop = |_: RpcEvent| {};
    call_rpc_inner(stream, stream_id, request_id, method, params, false, &mut noop)
}

fn call_rpc_inner<S: Read + Write>(
    stream: &mut S,
    stream_id: u32,
    request_id: i64,
    method: &str,
    params: JsonValue,
    check_interrupt: bool,
    on_event: &mut dyn FnMut(RpcEvent),
) -> Result<RpcOutcome, ProtocolError> {
    let req = JsonObjectBuilder::new()
        .str_field("jsonrpc", "2.0")
        .int_field("id", request_id)
        .str_field("method", method)
        .field("params", params)
        .build();

    let frame = Frame {
        channel_kind: CHANNEL_RPC,
        stream_id,
        payload: req.to_json_string().into_bytes(),
    };
    write_frame(stream, &frame)?;

    loop {
        let incoming = read_frame_inner(stream, check_interrupt)?;
        if incoming.channel_kind != CHANNEL_RPC {
            // Ignore non-RPC frames (e.g. interleaved binary channel) while awaiting our RPC response.
            continue;
        }
        if incoming.stream_id != stream_id && incoming.stream_id != 0 {
            continue;
        }
        let text = std::str::from_utf8(&incoming.payload)
            .map_err(|_| ProtocolError::InvalidFrame("RPC frame payload is not valid UTF-8".into()))?;
        let msg = json::parse(text)?;

        // Server-pushed notification (has "method", no matching "id") or id-less error (e.g. -32700 parse error).
        if msg.get("id").map_or(true, JsonValue::is_null) {
            if let Some(notif_method) = msg.get("method").and_then(JsonValue::as_str) {
                dispatch_notification_event(notif_method, msg.get("params"), on_event);
                continue;
            }
            if let Some(err_obj) = msg.get("error").filter(|v| !v.is_null()) {
                return Ok(parse_rpc_error(err_obj));
            }
            return Err(ProtocolError::InvalidFrame(
                "JSON-RPC message with null/missing id is neither notification nor error".into(),
            ));
        }

        // Final JSON-RPC response matching our request id.
        if msg.get("id").and_then(JsonValue::as_i64) == Some(request_id) {
            if let Some(err_obj) = msg.get("error").filter(|v| !v.is_null()) {
                return Ok(parse_rpc_error(err_obj));
            }

            let result = msg.get("result").cloned().unwrap_or(JsonValue::Null);
            let exit_code = result
                .get("exitCode")
                .and_then(JsonValue::as_i64)
                .and_then(|v| i32::try_from(v).ok())
                .unwrap_or_else(|| {
                    if result.get("ok").and_then(JsonValue::as_bool) == Some(false) {
                        1
                    } else {
                        0
                    }
                });
            let output = result
                .get("output")
                .and_then(JsonValue::as_str)
                .map(ToOwned::to_owned);
            return Ok(RpcOutcome::Success {
                exit_code,
                output,
                result,
            });
        }

        return Err(ProtocolError::InvalidFrame(format!(
            "unexpected JSON-RPC response id (expected {request_id})"
        )));
    }
}

fn parse_rpc_error(err_obj: &JsonValue) -> RpcOutcome {
    let code = err_obj
        .get("code")
        .and_then(JsonValue::as_i64)
        .unwrap_or(-32603);
    let message = err_obj
        .get("message")
        .and_then(JsonValue::as_str)
        .unwrap_or("Unknown daemon RPC error")
        .to_string();
    let data = err_obj.get("data").cloned();
    RpcOutcome::RpcError {
        code,
        message,
        data,
    }
}

/// Parses a JSON-RPC server notification into a structured [`RpcEvent`].
pub fn parse_notification_event(method: &str, params: Option<&JsonValue>) -> Option<RpcEvent> {
    let params = params?;
    match method {
        "daemon/log" => {
            let line = params
                .get("line")
                .or_else(|| params.get("message"))
                .and_then(JsonValue::as_str)?;
            Some(RpcEvent::DaemonLog(line.to_string()))
        }
        "build/log" | "live/log" => {
            let line = params
                .get("line")
                .or_else(|| params.get("message"))
                .and_then(JsonValue::as_str)?;
            if params.get("verbose").and_then(JsonValue::as_bool) == Some(true) {
                return Some(RpcEvent::DaemonLog(line.to_string()));
            }
            match params.get("stream").and_then(JsonValue::as_str) {
                Some("stderr") => Some(RpcEvent::Stderr(line.to_string())),
                _ => Some(RpcEvent::Stdout(line.to_string())),
            }
        }
        "build/progress" => {
            let msg = params.get("message").and_then(JsonValue::as_str)?;
            let phase = params
                .get("phase")
                .and_then(JsonValue::as_str)
                .unwrap_or("")
                .to_string();
            let percent = params
                .get("percent")
                .and_then(JsonValue::as_i64)
                .map_or(0, |p| p.clamp(0, 100) as u8);
            let status = match params.get("status").and_then(JsonValue::as_str) {
                Some("done") => StepStatus::Done,
                Some("failed") => StepStatus::Failed,
                _ => StepStatus::Running,
            };
            let duration_ms = params.get("durationMs").and_then(JsonValue::as_u64);
            let count = params.get("count").and_then(JsonValue::as_u64);
            let sub_step = params
                .get("subStep")
                .and_then(JsonValue::as_bool)
                .unwrap_or(false);
            let done = params.get("done").and_then(JsonValue::as_u64);
            let total = params.get("total").and_then(JsonValue::as_u64);
            let bytes_done = params.get("bytesDone").and_then(JsonValue::as_u64);
            let bytes_total = params.get("bytesTotal").and_then(JsonValue::as_u64);
            let item = params
                .get("item")
                .and_then(JsonValue::as_str)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned);
            let unit = params
                .get("unit")
                .and_then(JsonValue::as_str)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned);
            let label = params
                .get("label")
                .and_then(JsonValue::as_str)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned);
            Some(RpcEvent::Progress(ProgressEvent {
                phase,
                message: msg.to_string(),
                percent,
                status,
                duration_ms,
                count,
                sub_step,
                done,
                total,
                bytes_done,
                bytes_total,
                item,
                unit,
                label,
            }))
        }
        "live/event" => Some(RpcEvent::LiveEvent(params.clone())),
        _ => None,
    }
}

fn dispatch_notification_event(
    method: &str,
    params: Option<&JsonValue>,
    on_event: &mut dyn FnMut(RpcEvent),
) {
    if let Some(ev) = parse_notification_event(method, params) {
        on_event(ev);
    }
}

#[cfg(test)]
fn dispatch_notification<F>(method: &str, params: Option<&JsonValue>, on_log: &mut F)
where
    F: FnMut(LogStream, &str),
{
    if let Some(ev) = parse_notification_event(method, params) {
        match ev {
            RpcEvent::Progress(p) => on_log(LogStream::Progress(p.percent), &p.message),
            RpcEvent::Stdout(line) => on_log(LogStream::Stdout, &line),
            RpcEvent::Stderr(line) | RpcEvent::DaemonLog(line) => on_log(LogStream::Stderr, &line),
            RpcEvent::LiveEvent(_) => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn encodes_and_decodes_9_byte_big_endian_envelope() {
        let frame = Frame {
            channel_kind: CHANNEL_RPC,
            stream_id: 0x0102_0304,
            payload: b"hello".to_vec(),
        };
        let mut buf = Vec::new();
        write_frame(&mut buf, &frame).unwrap();

        assert_eq!(buf.len(), 9 + 5);
        assert_eq!(&buf[0..4], &[0, 0, 0, 5]);
        assert_eq!(buf[4], CHANNEL_RPC);
        assert_eq!(&buf[5..9], &[1, 2, 3, 4]);
        assert_eq!(&buf[9..], b"hello");

        let mut cursor = Cursor::new(buf);
        let decoded = read_frame(&mut cursor).unwrap();
        assert_eq!(decoded, frame);
    }

    #[test]
    fn a_build_step_arrives_with_its_percent() {
        let mut seen = Vec::new();
        let step = json::parse(r#"{"phase":"compile","message":"Compiling Kotlin sources with K2","percent":72}"#).unwrap();
        dispatch_notification("build/progress", Some(&step), &mut |s, l: &str| seen.push((s, l.to_string())));
        let wild = json::parse(r#"{"message":"Done","percent":250}"#).unwrap();
        dispatch_notification("build/progress", Some(&wild), &mut |s, l: &str| seen.push((s, l.to_string())));
        let beat = json::parse("{}").unwrap();
        dispatch_notification("live/heartbeat", Some(&beat), &mut |s, l: &str| seen.push((s, l.to_string())));
        assert_eq!(
            seen,
            vec![
                (LogStream::Progress(72), "Compiling Kotlin sources with K2".to_string()),
                (LogStream::Progress(100), "Done".to_string()),
            ],
            "percent kept and clamped; a heartbeat prints nothing",
        );
    }

    #[test]
    fn rejects_oversized_frame_header() {
        let mut raw = Vec::new();
        raw.extend_from_slice(&((MAX_PAYLOAD_LEN as u32) + 1).to_be_bytes());
        raw.push(CHANNEL_RPC);
        raw.extend_from_slice(&0u32.to_be_bytes());
        let mut cursor = Cursor::new(raw);
        let err = read_frame(&mut cursor).unwrap_err();
        assert!(matches!(err, ProtocolError::PayloadTooLarge(_)));
    }

    #[test]
    fn parses_live_event_notification_for_ndjson() {
        let payload = json::parse(
            r#"{"event":"restarted","trigger":"crow.jsonc","reason":"dependencies","durationMs":1200,"ok":true}"#,
        )
        .unwrap();
        let parsed = parse_notification_event("live/event", Some(&payload));
        assert_eq!(parsed, Some(RpcEvent::LiveEvent(payload)));
    }
}
