# DS-35: Route `crow lsp` and `crow mcp` through `crow-daemon`

## Problem

Today `crow lsp` and `crow mcp` spawn a fresh JVM (`CrowDaemonMain --lsp` / `--mcp`) per editor or agent session. Each session pays a cold JVM + K2 startup, duplicates dependency resolution, and maintains isolated caches while `crow-daemon` already keeps a warm `K2BuildCompiler`, `ResolvedGraphCache`, `AndroidBuildPipeline`, `TestRunner`, `PreviewRunner`, and `Tier2HotReloadService`.

Goal: make `crow lsp` and `crow mcp` thin stdio proxies over the shared `crow-daemon` (auto-starting it like `crow run`), so first requests hit warm state and all tools share one JVM.

## 1. Transport & Wire Protocol

Reuse the existing authenticated `crow-daemon` v1 socket (`AF_UNIX` on Unix, loopback TCP on Windows) and 9-byte big-endian envelope `[u32be payloadLen][u8 channelKind][u32be streamId][payloadBytes]`:

- `CHANNEL_HELLO = 0` — existing token + version handshake.
- `CHANNEL_RPC = 1` — existing JSON-RPC 2.0 daemon RPCs.
- `2` — **retired** (`CHANNEL_LIVE_BINARY`, removed in DS-34); never reused on protocol v1 so stale peers sending `ch=2` are still dropped cleanly.
- `CHANNEL_LSP = 3` — raw UTF-8 LSP JSON-RPC 2.0 messages.
- `CHANNEL_MCP = 4` — raw UTF-8 MCP JSON-RPC 2.0 messages (objects or batches).

**Session attach handshake:** after `ch=0 HELLO`, the CLI sends a `ch=1` RPC:
- `lsp/attach` `{ "projectDir": "<abs>" }`
- `mcp/attach` `{ "projectDir": "<abs>", "host": "<loopback>", "port": <1..65535> }`

The daemon validates parameters, constructs the session, and replies `{"ok": true, "sessionId": "...", "channel": 3|4, "pid": <pid>}`. Older daemons return `-32601 Method not found` cleanly instead of silently dropping the socket. Once attached, the connection switches to full-duplex message frames on `CHANNEL_LSP` or `CHANNEL_MCP`:
- `streamId = 0`: one complete UTF-8 JSON-RPC message payload per frame (no `Content-Length` header or `\n` delimiter inside the payload).
- `streamId = 1` (server -> client): 4-byte big-endian `exitCode` sent on clean session end before closing (`0` on LSP `shutdown`+`exit` or MCP EOF, `1` on LSP `exit` before `shutdown`).

**Why dedicated channels instead of wrapping every call in `ch=1` RPCs:** LSP pushes async `textDocument/publishDiagnostics` notifications from a background thread, MCP allows JSON-RPC batches and arbitrary string/int/null IDs, and raw message frames avoid double JSON encoding and ID-namespace collisions.

## 2. Rust CLI Stdio Proxying

`crow-cli` clones `DaemonStream` (`try_clone` + `shutdown(Shutdown::Write)`) for full-duplex proxying:
- **LSP (`Content-Length` framing):** stdin reader parses `Content-Length` headers (enforcing `MAX_HEADER_LINES=64`, `MAX_HEADER_LINE_BYTES=8192`, `MAX_MESSAGE_BYTES=16 MiB`) and writes `CHANNEL_LSP` frames. Daemon reader emits `Content-Length: <len>\r\n\r\n<payload>` to stdout and flushes.
- **MCP (newline-delimited JSON):** stdin reader reads bounded lines (16 MiB cap; oversized lines get a local `-32600` JSON-RPC error without touching the daemon) and writes non-empty lines as `CHANNEL_MCP` frames. Daemon reader writes `<payload>\n` to stdout and flushes.
- **Clean EOF:** on stdin EOF, the stdin writer half-closes (`Shutdown::Write`) so queued/in-flight requests still flush their responses before the daemon emits the `streamId=1` exit frame.
- **Stdout hygiene:** `ensure_daemon_running` runs with quiet plain caps so startup messages never touch stdout or inject ANSI sequences into editor/agent logs.

## 3. Session Lifecycle & Idle Shutdown

`CrowDaemonServer` tracks active attached sessions in `protocolSessions` (alongside `devSessions` from DS-33):
- Idle watchdog shuts down only when `activeRequests == 0 && devSessions.isEmpty() && protocolSessions.isEmpty() && idleMs >= idleTimeoutMs`. An idle editor keeps the daemon alive; once all clients disconnect, `lastActivityMs` resets and idle shutdown proceeds normally.
- On disconnect, `exit`, or daemon shutdown, the connection's `finally` block removes the session and closes `CrowLspServer` (`diagExecutor`), while never closing daemon-owned shared services (`hotReloadService`, `k2Compiler`, `resolvedGraphCache`).
- `daemon/status` reports `activeLspSessions` and `activeMcpSessions`.

## 4. Per-Project Isolation & Concurrency

- Every attached client gets its own `CrowLspServer` (`workspaceDir`, `openDocuments`, `latestDiagnostics`, `diagExecutor`) or `CrowMcpServer` (`projectRoot` confinement, `host`, `port`). Two editors on two projects or an MCP agent confined to project A cannot see project B's buffers or files.
- All sessions share the daemon's warm `K2BuildCompiler` (internally synchronized on `compileLock`) and `ResolvedGraphCache` (keyed by canonical project path). `CrowLspServer` compiles into isolated temp overlay directories; `CrowMcpServer` shares `androidPipeline`, `testRunner`, `previewRunner`, and `hotReloadService` (borrowed, non-owning) and wraps project-mutating tools (`PROJECT_TOOLS`) in `withProjectLock(projectDir)`.

## 5. Outdated Jars & Daemon Restart Survival

- On startup, `ensure_daemon_running` already restarts a daemon whose jars changed before `lsp/attach` / `mcp/attach`.
- If an attached daemon restarts or exits unexpectedly (EOF before a `streamId=1` control frame and before client stdin EOF / LSP `exit`), the Rust proxy transparently reconnects (bounded to 3 consecutive attempts without a successful reply, resetting on traffic):
  - **`crow lsp`:** caches `initialize`, `initialized`, per-URI open documents (`didOpen` + `didChange`, coalescing full-sync updates, removing on `didClose`), and in-flight requests. After re-attaching, it silently replays `initialize` (discarding the duplicate reply), `initialized`, open buffers, and in-flight read requests so the editor never crashes or loses unsaved buffers.
  - **`crow mcp`:** caches `initialize` (if sent), reconnects, re-attaches, and replays `initialize`. Any in-flight tool call gets a `-32001` JSON-RPC error instead of blind re-execution (tools may have side effects), while the session stays open for subsequent calls.

## 6. Fallback

`crow lsp --standalone` and `crow mcp --standalone` preserve today's separate-JVM `CrowDaemonMain --lsp` / `--mcp` behavior for isolated debugging.

## 7. Measurements

Measured on **Apple M1 Pro (8-core, 16 GiB RAM), macOS 27.2.1 (26B131), OpenJDK 21.0.2 (Zulu 21.32+17-CA)**, release `crow` CLI (`cargo build --release`) and `:crow-build:installDist`, 5 runs per cell against a minimal Kotlin Crow project (zero external deps, isolated `CROW_HOME`). "Warm" means `crow-daemon` is already running and warmed by one prior `crow lint`.

| Command & state | Before `init` median (raw ms) | After `init` median (raw ms) | Before first K2 diag median (raw ms) | After first K2 diag median (raw ms) |
| --- | --- | --- | --- | --- |
| `crow lsp` cold | `135.0` `[214.8, 118.6, 121.8, 135.0, 136.8]` | `196.8` `[315.6, 187.9, 196.8, 186.6, 197.1]` | `1623.2` `[1834.9, 1611.5, 1591.0, 2521.8, 1623.2]` | `1679.4` `[1860.7, 1673.3, 1680.0, 1652.9, 1679.4]` |
| `crow mcp` cold | `121.6` `[121.6, 119.7, 121.8, 116.5, 124.0]` | `194.4` `[188.5, 539.8, 193.5, 194.4, 198.9]` | `2239.2` `[2312.9, 2245.2, 2209.7, 2239.2, 2209.9]` | `2277.8` `[2280.6, 2631.0, 2277.8, 2273.6, 2249.5]` |
| `crow lsp` warm | `126.1` `[126.1, 218.6, 121.0, 153.9, 120.5]` | **`5.3`** `[10.9, 5.1, 5.3, 5.2, 5.6]` | `1632.6` `[2126.7, 1855.8, 1564.5, 1632.6, 1607.9]` | **`70.1`** `[190.2, 70.1, 56.1, 70.9, 55.5]` |
| `crow mcp` warm | `126.2` `[128.3, 117.0, 126.3, 126.2, 121.4]` | **`4.9`** `[7.9, 4.8, 4.7, 4.9, 5.9]` | `2205.6` `[2410.6, 2199.3, 2231.7, 2190.4, 2205.6]` | **`151.5`** `[211.6, 207.2, 151.5, 128.0, 129.0]` |

Cold start pays ~55–73 ms extra once for daemon discovery/ping/attach; warm sessions hit the shared warm JVM and K2 compiler (**23.8×** faster LSP `init`, **23.3×** faster first LSP K2 diagnostics, **25.8×** faster MCP `init`, **14.6×** faster first MCP `crow_diagnostics`).
