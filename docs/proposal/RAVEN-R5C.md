# Raven R5c core: what the model sees, what's tainted, and Stop

Status: maintainer design, 2026-12-05. v1 was reviewed by Gemini the same day; §§2 and 4 are built (commit `26ad0f46`), and §3 is rewritten here (v2) from that review, for a second look before it's built. Part of [RAVEN.md](RAVEN.md) R5c (replies on `crow-agent`). It covers the `crow-agent` changes the app needs before a raven's conversation can run on `AgentRunner`. The app wiring (provider parity, trace rows, images, migration) comes after and isn't covered here.

## 1. The problem

- `AgentRunner` sent the whole event log on every model turn. A raven has one conversation that never ends, so cost and latency grow without bound and the context limit is reached in weeks.
- `AgentReplay` keeps `tainted` for the whole log. Any untrusted input, ever, makes every later side effect ask. Workspace `read` is untrusted (a note may hold text copied from a web page), so after a raven reads its own memory once, every memory write asks for approval forever. Memory stops working.
- Cancelling `runPending` left the run `Running` in the log; the next wake-up resumed it, pending tool calls included. The person pressed Stop and the raven carried on.

## 2. A context window (built)

A model request carries the system prompt and the latest *exchanges* (default 40) within a size cap (default 200,000 characters of message text and tool arguments). An exchange starts at an incoming message (the person's, a timer's or an outside event's) and runs to the next one; back-to-back incoming messages count as one. Cutting only there never separates a tool call from its result, and the request always starts with an incoming message. The exchange being answered is always kept whole, even past the cap. The whole log is kept and replayable; only the request is cut. The memory index in the system prompt carries what should outlive the window.

## 3. Taint follows what the model sees (v2)

### 3.1 The rule

A model request is **tainted** when anything in it came from outside: the system prompt, or any message in its window. The rule stays CaMeL's: if the model could have been steered, a side effect needs the person's approval. Each request's taint is computed when it's built, recorded on the request's `AssistantMessage` (new field `tainted`), and copied to its tool calls as today.

What counts as from outside, per message in the window:

- an incoming message or system note marked `Untrusted` (as today);
- a tool result marked `Untrusted` (as today);
- **an assistant message whose own request was tainted.** v1 missed this (review finding 1): a reply written while the model saw a web page can carry the page's instructions forward in the model's own words, and it looked trusted. Now it carries the taint with it. The partial text kept by `RunStopped` carries its request's taint the same way.

And the system prompt is from outside when `USER.md` or the memory index it quotes isn't trusted (§3.3). The profile files (`IDENTITY.md`, `SOUL.md`, `RULES.md`) and the safety text are written only by the app from the person's own input; no tool can reach them, so they're trusted by construction.

### 3.2 Taint percolates until the person starts fresh

Because a tainted request's reply is tainted, and the reply sits in the next request's window, taint carries from exchange to exchange for as long as the window holds the chain. In practice that's for the rest of the conversation. That's deliberate and sound: nothing the person says afterwards proves the model forgot the injected text.

The boundary is explicit: **Start fresh**. `AgentRunner.startFresh()` appends `ContextCleared`; the window never reaches back past it, so the next request sees only the system prompt and what comes after. The log keeps everything (replay, export and the person's scrollback are unchanged). What should survive goes through memory, whose trust is tracked per file below. The app offers Start fresh in the conversation menu, and the approval sheet for a tainted request says why it asks ("It read something from outside in this conversation. Start fresh to stop asking.").

A quarantined reader (an isolated model call that turns untrusted text into checked, typed values, CaMeL's Q-LLM) would let a raven use outside text without tainting its main context. It's R7, not this step.

### 3.3 Files carry provenance

Memory is useful only if a raven can read its own notes without tainting itself. So each file the tools can reach has a provenance record:

- **Where:** `AgentHome/provenance` for workspace files and `AgentDirectory/provenance` for `USER.md`. Both are outside `workspace/`, so no tool (`read`, `write`, `glob`, `grep`, `sh`, which all start in or are confined to the workspace) can see or change them. v1's dotfile inside the workspace was reachable by `sh` and broke `./USER.md` (finding 4).
- **What:** one line per trusted file: its sha256 and its path relative to the root. A file is trusted only when its current content hashes to its recorded sum. Anything that changes a file outside the tracked path (`sh mv`, `sh` appending, another process, a crash between the write and the record) breaks the sum, and the file reads as untrusted. The failure mode is "asks too often", never "trusts too much".
- **Updates:** under a per-root lock, written atomically (temp file, `fsync`, atomic move), after the file itself is written.

Who makes a file trusted:

| Write | Result |
|---|---|
| `write` from a clean request | trusted (every byte came from a clean model) |
| `edit` from a clean request | trusted only if the file was trusted before; the edit keeps the rest of the file, so an untrusted file stays untrusted (v1's "edit laundering", finding 4) |
| `write` or `edit` from a tainted request, even approved | untrusted. The person approved the *action*, not the content (finding 4: an approved write must not launder an injection into memory) |
| the person saves it in the app (About you, and the memory view when it lands) | trusted |
| anything else (`sh`, outside processes) | untrusted, by the sum check |

What reads return:

- `read`: `Trusted` when the file is trusted.
- `glob`: `Trusted` when every listed file is trusted (names are content too: a tainted write can choose a file name).
- `grep`: `Trusted` when every file it searched is trusted.
- `sh`: always `Untrusted`.

So a raven that only talked with its person reads and writes its memory freely. One that read a web page asks before each write until the person starts fresh, and notes it wrote in that state stay untrusted until the person looks at them and saves them. Text copied from outside never becomes trusted without that look. This is the memory-poisoning defense: an injection can't plant a note that later runs treat as the raven's own.

### 3.4 API

- `AgentEvent.AssistantMessage.tainted: Boolean` and `AgentEvent.RunStopped.tainted: Boolean`. A log written before this field reads it as `true` (fail closed). The only logs with `AgentRunner` today are tests and the demo; ravens still run on `TurnRunner`.
- `AgentEvent.ContextCleared` and `AgentRunner.startFresh()`.
- `AgentReplayState` gains per-message taint (a list aligned with `messages`) and the index of the last `ContextCleared`; `tainted` (whole-log) is replaced by `requestTainted(window)`.
- `AgentRunner.systemPromptSource` returns `AgentPrompt.Composed(text, provenance)` instead of a string; `AgentPrompt.compose` reads provenance from the records above.
- `WorkspaceTools` takes the records, and `AgentDirectory.writeUser` records the person's save.

## 4. Stop (built)

`AgentRunner.stop()` cancels the wake-up in progress and appends `RunStopped(runId, partialText)` in a `NonCancellable` block, with the partial text redacted. Only an explicit `stop()` does this; a cancelled or killed process leaves the run to resume on the next wake-up. A run paused for approval stops the same way, under the run lock. Replay ends the run, answers each open tool call with "Not run: the person stopped this run." (so providers accept the history and the model knows), drops pending approvals, and keeps the partial text as an assistant message. A late approval after the stop is acknowledged without starting a run. A tool that finished before the stop keeps its result: the result is appended synchronously when the tool returns, with no suspension point a cancel could land on. `RunFailed` answers open calls the same way ("Not run: this run failed first."); without that, the next request was rejected for unanswered calls (finding 2, an older bug).

## 5. Tests

- Window (built): a property test over random logs with bursts, size caps and logs that start mid-run: the request keeps whole exchanges, the latest, the most that fit, and never splits a call from its result.
- Stop (built): mid-stream, mid-tool (cancelled tool answered as not run; tool that finished keeps its result), paused for approval with a late approval, a cancelled-without-Stop run resumes, `RunStopped` survives the file log, and a failed run answers its open calls.
- Taint (v2):
  - a clean conversation reads and writes memory with no approval;
  - after an untrusted tool result, the reply is tainted, and the next exchange's write asks too (percolation);
  - after Start fresh, writes don't ask, and the old text isn't in the request;
  - an approved write while tainted reads back untrusted; the person's save makes it trusted;
  - a clean `edit` of an untrusted file leaves it untrusted; a clean `write` makes it trusted;
  - changing a trusted file with `sh` or directly on disk makes it read untrusted;
  - an untrusted `USER.md` or memory index taints every request;
  - `glob` and `grep` over one untrusted file return untrusted;
  - a log without the new field replays as tainted;
  - a property test: random sequences of reads, writes, edits, `sh` changes, person saves, tainted and clean requests, and Start fresh, checked against a reference model of the table in §3.3.
- Crash chaos tests keep passing (a crash is not a Stop: it still resumes).

## 6. Open questions for review

1. Is Start fresh the right boundary, or too blunt for daily use (a raven that read one web page asks before every memory write until then)?
2. Should a tainted request's reply be tainted even when the request made no tool call and the person's message was the only new input? (Yes in this draft: the window, not the new input, decides.)
3. Is it right that `glob` and `grep` are untrusted when any file they touch is, or should they return results only from trusted files when the run is clean?
