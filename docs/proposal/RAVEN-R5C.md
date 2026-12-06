# Raven R5c core: what the model sees, what's tainted, and Stop

Status: maintainer design, 2026-12-05. Gemini reviewed v1 and v2 the same day, and the code on 2026-12-06 (fixes in `955c37ec`; the app's in `0804b40f` and the commit after `42fbf8a5`). All of it is built: §§2 and 4 in `26ad0f46` and `3ac0b52c`, §3 in `024d871d`, the app in `754e880f` (§7). Part of [RAVEN.md](RAVEN.md) R5c (replies on `crow-agent`). It covers the `crow-agent` changes the app needs before a raven's conversation can run on `AgentRunner`. §7 says how the app uses it.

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

The boundary is explicit: **Start fresh**. `AgentRunner.startFresh()` stops any run in progress or paused (as Stop does, under the run lock) and then appends `ContextCleared`; the window never reaches back past it, so the next request sees only the system prompt and what comes after. The log keeps everything (replay, export and the person's scrollback are unchanged). What should survive goes through memory, whose trust is tracked per file below. The app offers Start fresh in the conversation menu, and the approval sheet for a tainted request says why it asks ("It read something from outside in this conversation. Start fresh to stop asking.").

A quarantined reader (an isolated model call that turns untrusted text into checked, typed values, CaMeL's Q-LLM) would let a raven use outside text without tainting its main context. It's R7, not this step.

### 3.3 Files carry provenance

Memory is useful only if a raven can read its own notes without tainting itself. So each file the tools can reach has a provenance record:

- **Where:** `AgentHome/provenance` for workspace files and `AgentDirectory/provenance` for `USER.md`. Both are outside `workspace/`, so no file tool can see or change them. v1's dotfile inside the workspace broke `./USER.md` (finding 4).
- **What:** a JSON object from each trusted file's path (relative to its root, canonical) to the sha256 of its bytes. A file is trusted only when the bytes just read hash to its recorded sum. Anything that changes a file outside the tracked path (another process, a crash between the write and the record) breaks the sum, and the file reads as untrusted. The failure mode is "asks too often", never "trusts too much". An empty or missing file is trusted: no bytes carry no injection, so a new raven's empty memory index doesn't taint it.
- **One read:** `read`, `edit` and the prompt read a file's bytes once and use those bytes for both the text and the check; `write` and `edit` record the sum of the bytes they wrote, never a re-read (finding v2-4).
- **Updates:** under a lock per record file (shared by every object in the process that touches it: the app's About you save, the primary's tools, every raven's prompt), written atomically (temp file, `fsync`, atomic move), after the file itself is written.
- **No `sh` in R5c.** `sh` runs as the app's own user, unconfined: it could rewrite the records, the profile files and other ravens' files, and a child can outlive its timeout. Records an unconfined process can't forge need a key it can't read (an HMAC from an Android Keystore key), which comes with `sh` in R6. Until then ravens get the file tools without `sh` (v2 review, finding 1).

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
- `glob`: `Trusted` when every matching file is trusted, including matches past the listing cap (names are content too: a tainted write can choose a file name).
- `grep`: `Trusted` when every file with a hit is trusted. A file without a hit puts nothing in the window.
- Paths with control characters are refused, and `USER.md` is recognized by its plain path before symlinks resolve, so a link in the workspace can't stand in for it (finding v2-4).
- A tool's own error text is trusted only for argument errors (`ToolArgumentException`); any other exception's message may quote outside data and is untrusted (finding v2-2, built in `3ac0b52c`).

So a raven that only talked with its person reads and writes its memory freely. One that read a web page asks before each write until the person starts fresh, and notes it wrote in that state stay untrusted until the person looks at them and saves them. Text copied from outside never becomes trusted without that look. This is the memory-poisoning defense: an injection can't plant a note that later runs treat as the raven's own.

### 3.4 What the person sees

The approval sheet says why a tainted request asks: "It read something from outside in this conversation" with Start fresh, or "USER.md (or its memory index) has text you haven't reviewed" with a link to review and save it. A primary that writes `USER.md` while tainted makes it untrusted for every raven until the person saves it; that's the cost of sharing it, and the sheet says so.

### 3.5 API

- `AgentEvent.AssistantMessage.tainted: Boolean` and `AgentEvent.RunStopped.tainted: Boolean`. A log written before this field reads it as `true` (fail closed). The only logs with `AgentRunner` today are tests and the demo; ravens still run on `TurnRunner`.
- `AgentEvent.ContextCleared` and `AgentRunner.startFresh()`.
- `AgentReplayState` gains per-message taint (a list aligned with `messages`) and the index of the last `ContextCleared`; `tainted` (whole-log) is replaced by `requestTainted(window)`.
- `AgentRunner.systemPromptSource` returns `TrustedText(text, provenance)` instead of a string; `AgentDirectory.prompt(id)` composes it from the files with their records.
- `FileTrust(root, record)` holds the records; `AgentHome.trust` and `AgentDirectory.userTrust` are the two. `WorkspaceTools` takes them, and `AgentDirectory.writeUser` records the person's save.
- Crash recovery that rebuilds a tool call from its assistant message takes that message's taint (finding v2-7).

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

## 6. Open questions (answered in review)

The v2 review answered all three: Start fresh is the right boundary until a quarantined reader (R7), if the sheet says how to clear each kind of taint; a reply is tainted by its window whatever the new input; `glob` checks all matches, and `grep` only files with hits. The original questions:

1. Is Start fresh the right boundary, or too blunt for daily use (a raven that read one web page asks before every memory write until then)?
2. Should a tainted request's reply be tainted even when the request made no tool call and the person's message was the only new input? (Yes in this draft: the window, not the new input, decides.)
3. Is it right that `glob` and `grep` are untrusted when any file they touch is, or should they return results only from trusted files when the run is clean?

## 7. In the app (built)

`RavenReplies` runs each reply in a raven's conversation on the raven's `AgentRunner`, over `events.wal` and `inbox/` in its home (outside the workspace), with `WorkspaceTools` (no `sh`) and `generate_image`. The run works on the IO dispatcher; streamed text, the log's tool calls and results, approvals and image requests come back through a channel and are applied on the app's thread.

- **What the person sees** is still the app's message store; the log is what the model sees. Each tool call but `generate_image` becomes a step on the reply (stored with it); a step still running when the process died reads as failed.
- **One queue per raven:** all of a raven's log work takes a turn on its queue, on the IO dispatcher, one at a time in the order asked: a reply, the work a Stop leaves behind (the cancelled run's last writes, ending a paused run), Start fresh, closing the log. A reply stopped while it waits keeps its place. Stop never touches the disk on the app's thread (`AgentRunner.requestStop`), and `AgentRunner.status` is a plain value, not a signal, since the runner works off the UI thread. A reply that arrives after a Stop isn't logged; text streamed before it is kept for the model.
- **Approvals:** the run pauses; the card shows what it would do, why it asks (outside text in the conversation, with Start fresh; or unreviewed text in `USER.md` or the memory index, which only the person's save clears), Allow and Deny. Stop ends the paused run.
- **Retry** of a message the log already has adds a trusted note ("The person asked you to answer again.") instead of a second copy; after Start fresh, the message is sent again. Messages that never reached the log (a reply that failed before writing) go with the next one. A run left open by a killed process is stopped before the next reply; the screen already shows that reply as stopped. A reply that fails for any other reason shows an error it can be retried from.
- **Images:** `generate_image` (`SideEffect`: it spends credits and sends the prompt out, so it asks when tainted) makes the reply's one image on the app's thread; its results are fixed text.
- **FakeBackend mode** drives a raven offline through `BackendModelProvider`; `trigger:remember <text>` writes `memory/notes.md`.
- **Deleting a raven** takes it off the list and the screen at once and marks its files; they go once its log has closed, after the work queued on it (or at the next start, if the process ends first), moved out of `agents/` in one step and then deleted, so nothing ever finds a half-deleted raven. Until then a new raven never gets its id, so one made again with the same name starts with nothing.
- **App shutdown mid-reply** ends the reply as stopped, like a killed process: the log may lose the text streamed so far (the screen keeps it).
