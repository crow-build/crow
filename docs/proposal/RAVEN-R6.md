# Raven R6: Always on

Status: design proposal, 2026-12-06 (rev 2). Covers [RAVEN.md](RAVEN.md) slice R6 ("Always on"), directory locking, and a confined `sh` replacement for [RAVEN-R5C.md](RAVEN-R5C.md) item 9 (whose Keystore HMAC premise is withdrawn; see §6). Built on `crow-agent` and `crow-system` ([SYSTEM.md](SYSTEM.md)), following Anthropic's *Building always-on agents* (event-driven wake-ups, inbox/outbox, timers, deferred approvals) and DeepMind's CaMeL provenance rules from R5c.

## 1. Ownership, layering, and threading

**Decision: one process, one generic host (`AgentHost` in `crow-agent-android`), one app adapter (`RavenReplies` in `apps/raven`).**

- **Why one process:** A second `:agent` process would force cross-process `FileLock`s on `events.wal`, `inbox.wal`, `AgentDirectory`, `FileTrust`, and `ReactiveStore`, plus IPC for streaming and approvals. `crow-system` already cold-starts the single `@CrowApplication` process without an `Activity` for alarms, jobs, and notification actions (`SYSTEM.md`).
- **Generic host (`AgentHost` in `crow-agent-android`):** Reusable library bound to `ProcessHost`; knows **no** app types (`ChatMessage`, `ConversationRepository`, `RavenGraph`, or bubbles). Manages one slot per `agentId` (lazy `FileAgentEventLog` + `FileAgentInbox`), runner lifecycle via an app-supplied `AgentRuntimeFactory`, `CrowForegroundService` start/stop, the `raven:recover` recovery job, thermal/power gating, and reactive observation:
  ```kotlin
  public class AgentHost(
      process: ProcessHost,
      directory: AgentDirectory,
      factory: AgentRuntimeFactory, // model provider, tools, prompt per agentId
      scope: CoroutineScope,
      io: CoroutineContext = Dispatchers.IO,
  ) : AutoCloseable {
      public fun observe(agentId: String): Read<AgentLiveState?> // status, runId, stream, tool calls, pendingApproval
      public fun enqueue(agentId: String, event: InboxEvent, wake: Boolean = true, canStartForeground: Boolean = false)
      public fun wake(agentId: String, canStartForeground: Boolean = false)
      public fun stop(agentId: String)      // no disk I/O on caller thread; queues runner.stop()
      public fun stopAll()
      public fun startFresh(agentId: String)
      public fun forget(agentId: String, then: () -> Unit = {}) // drains slot, closes log/inbox, then calls then()
      public fun recoverOpenRuns()          // off main thread; checks ProcessHost.lastExit (§2)
      public fun onRunEvent(listener: (agentId: String, event: AgentHostEvent) -> Unit): () -> Unit
  }
  ```
- **Queue semantics preserved verbatim:** Each slot keeps `RAVEN-R5C.md` §7's queue design and tests intact — it moves into `crow-agent-android` without redesign: the `RavenLog`-style `tail: Job?` chain, `CoroutineStart.ATOMIC` turns that hold their queue slot even if cancelled while waiting, the `@Volatile closed` flag, zero UI-thread disk I/O on Stop (`requestStop` + queued `stop()`), and deleting an agent's directory only after its slot drains and closes. Different agents run concurrently; one agent's log work stays strictly serial on `Dispatchers.IO`.
- **App adapter (`RavenReplies` in `apps/raven`):** Subscribes to `AgentHost.onRunEvent` at `ProcessHost` scope, mapping runs to `ChatMessage` rows tagged with `runId`, driving `LiveMessage` bubbles when a conversation is open, running `generate_image`, persisting settled runs to `ConversationRepository` + `store.flushDisk()` off-screen, and handing off to `OutboxDispatcher` (§5). Switching ravens, rotating, or closing the `Activity` only detaches `ConversationState` — **`ConversationState.open` no longer stops raven runs** (it still stops legacy `TurnRunner` chats). Deleting a raven calls `AgentHost.forget`, cancels its timers/outbox items, deletes its notification channel, and then deletes its folder. At process start the adapter subscribes to `onRunEvent` **before** `recoverOpenRuns()` runs, so no resumed run's events go unseen.

## 2. Resume after a kill, force stop, and mid-run steering

- **Force stop vs crash:** `FileAgentEventLog` and `FileAgentInbox` truncate torn CRC32 tails on open. At process start (off the main thread), `AgentHost.recoverOpenRuns()` checks why the prior process exited before resuming `Running` runs (`WaitingForApproval` always stays paused):
  - **API 30+:** reads `ProcessHost.lastExit` (`ActivityManager.getHistoricalProcessExitReasons`, §9). `ProcessExitReason.UserRequested` (Settings → Force stop, or Android 13+ Active Apps Stop) ends open `Running` runs with `RunStopped`; low memory, crash, native crash, signal, OEM kill, and reboot resume.
  - **API 26–29 (`lastExit == null`):** Force stop cancels every `JobScheduler` job (`SYSTEM.md` §2), whereas crash, `kill -9`, and reboot keep persisted `raven:recover`. If `process.work.status("raven:recover") == WorkStatus.Idle`, open `Running` runs end as `Stopped`; if `Scheduled` or `Running`, they resume.
- **Resume-loop cap:** Before resuming an open `Running` run (not a run waking from `WaitingForApproval`), `AgentRunner` checks `state.resumeAttempts` against `maxResumes` (default **3**). Under the cap, it appends and fsyncs `AgentEvent.RunResumed(runId, attempt, timestampMillis)` before calling the model or any tool. At the cap, it appends `AgentEvent.RunFailed` (`"This run crashed repeatedly and was stopped. Tap Retry to try again."`) and answers open tool calls (`FAILED_TOOL_RESULT`) so a deterministic OOM/native crash never loops forever.
- **In-flight model call & tool calls:** `PrivacyReceiptRecorded` lands before `provider.complete()` and `AssistantMessage` only after the stream finishes; a kill mid-stream cleanly re-issues the turn. For tools, R6 adds `AgentEvent.ToolCallStarted` (appended and fsynced right before `execute`, after any approval resolves), `AgentReplayState.startedToolCallIds` (`"$currentTurnSeq:$callId"`), `ToolReplayPolicy` on `AgentTool`, and `ToolCallContext.idempotencyKey` (`"$runId:$turnSeq:$callId"`):

| Tool kind | Tools | Policy | On crash between `ToolCallStarted` and `ToolResult` |
|---|---|---|---|
| Pure reads / idempotent delete | `read`, `glob`, `grep`, `list_timers`, `cancel_timer` | **At-least-once** | Safe to repeat directly. |
| Atomic full overwrite | `write` | **At-least-once** | Safe to repeat; writes identical bytes and provenance atomically. |
| Keyed create | `set_timer` | **At-least-once (keyed)** | Timer store keys on `idempotencyKey`; repeat returns existing timer id. |
| Paid / external with local artifact | `generate_image` | **At-most-once + check** | `recoverAfterInterrupt` checks `media/<idempotencyKey>.png`; returns success if landed, else interrupted error. |
| Non-idempotent local edit / script | `edit`, in-process `sh` (§6) | **At-most-once** | Never re-runs; records interrupted error (`isError = true`) so the model inspects state first. |

Default for new tools: `ReadOnly` → `AtLeastOnce`; `SideEffect` and `Destructive` → `AtMostOnce` (fail-safe).
- **Mid-run steering (`RAVEN.md` §6):**
  - At the top of `AgentRunner`'s loop whenever `pendingToolCalls.isEmpty()` — **before** the terminal `AssistantMessage` check — `AgentRunner` drains only `InboxEvent.UserMessage` and `InboxEvent.TimerFired` from the inbox.
  - `InboxEvent.ApprovalDecision` is still matched **only** while paused (`WaitingForApproval`).
  - An event arriving during the final turn (no tool calls) is absorbed before `RunFinished`, starting another turn in the **same run** rather than dropping or opening a late run.
  - Taint follows the window (`RAVEN-R5C.md` §3.1): an untrusted/tainted event drained mid-run taints the next turn; a trusted follow-up never clears existing taint.
  - **Composer in `apps/raven`:** Today `ConversationState.send` ignores Send while `isStreaming` and `ChatComposerBar` replaces Send with Stop. In R6, while a raven run is active, Stop stays visible and Send stays enabled whenever text is non-blank: tapping Send saves the user `ChatMessage` and calls `AgentHost.enqueue(ravenId, InboxEvent.UserMessage(...))` to steer the run at the next safe point (legacy `TurnRunner` chats keep the old single-button behavior).
- **How a resumed reply shows:** `ChatMessage` gains `runId: String? = null`. When a run opens, `RavenReplies` saves one `Streaming` message tagged with `runId`. On recovery after a kill, it matches that `runId` (creating it if the kill beat the save), **drops any partial text that never reached `events.wal`**, rebuilds durable `ReplyStep`s and prior logged turns, shows `"Resuming…"` until new deltas arrive, and streams into the **same** bubble.
- **Chaos tests:**
  1. **Extend existing `AgentChaosTest`** (no new file): crash at random append/execution boundaries across multi-turn runs (mid-inbox, mid-stream, before/after `ToolCallStarted`, mid-approval, torn tails), plus resume-loop cap (attempt 3 succeeds; attempt 4 fails cleanly) and mid-run steering during tool turns and final turns.
  2. **Robolectric (`AgentHostRecoveryTest`):** recreate `AgentHost` over `crow-system` fakes mid-run, mid-approval, after `UserRequested` (ends `Stopped`), after crash (resumes), and on API 26–29 with/without `raven:recover`.
  3. **Device `kill -9`, Force stop & reboot:** scripted two-step tool turn on emulator/phone, `adb shell kill -9` after step 1 lands in `events.wal`, verify single bubble and single step-1 execution on recovery; repeat with `adb shell am force-stop` and verify it stays `Stopped`; verify timers and open runs survive `BOOT_COMPLETED`.

## 3. Foreground service

- **Service type: `ForegroundType.SpecialUse` on `CrowForegroundService`** (no second `Service` class; `specialUseReason` in `apps/raven/crow.jsonc`). `shortService` is capped at 3 min and excluded by `crow-system`; `dataSync` is capped at 6 h / 24 h on Android 15/16. `CrowForegroundService` handles both `onTimeout` overloads, never starts from `BOOT_COMPLETED` (`AlarmScope.canStartForeground == false`), and treats `ForegroundStart.NotAllowed` as a normal fallback to `Work(Once(expedited = true), Constraints(network = Network.Connected))`.
- **Event-driven, never idle-persistent:** One foreground task runs from the first `Running` agent (`"raven:status"`, `"Huginn is working…"` / `"2 ravens working…"`, `stoppable = true` → `AgentHost.stopAll()`) and stops immediately when no agent is `Running` (complete, paused, failed, or stopped).
- **Swipe-away & crash recovery:** `stopWithTask="false"` lets active runs finish if swiped from Recents. Some OEMs (MIUI on the founder's Xiaomi among them) kill the whole app on a swipe and may report it as `UserRequested`; then the run ends as stopped, which matches what the person did. The device test runs on that phone to learn which. While any agent is `Running`, `AgentHost` keeps `Work(name = "raven:recover", Once(delay = 30.seconds), Constraints(network = Network.Connected))` scheduled and cancels it when idle.
- **Battery and thermal policy (`ProcessHost.power`, §9):** `ThermalStatus.Severe` defers background timer runs via `Work(Once(delay = 15.minutes))` (interactive chats still run). `Critical`, `Emergency`, and `Shutdown` pause all background loops until cool. `isPowerSaveMode` coalesces flexible recurring timers onto `Work` with `Constraints(batteryNotLow = true)`; explicit one-shot reminders and interactive chats still run.
- **Built (R6b2, 2026-12-07; Gemini built, Claude reviewed and fixed):** `AgentHost` takes an `AgentForegroundConfig` and keeps one `SpecialUse` task while any agent runs; a wake without a start exemption from the background, or one the OS refuses, goes to expedited `Work`, which holds the process until the run settles and waits out Severe heat; coming to the foreground promotes waiting wakes. A recovered approval is announced again as `RunSettled`, so the app can show it. Raven runs on `AgentHost` through `RavenReplies`: leaving a conversation detaches, Send steers a running raven, and a reply rebuilds its text and steps after a kill. Review fixes: a reply binds to its run strictly, so a stopped run's late output can't land in the next reply; `runId` is stored as message field 15 (14 is Start fresh); tests for four guards mutants found untested. Debug builds take `raven-debug://run?backend=fake&prompt=…` and a `trigger:twostep` cue for `apps/raven/scripts/device-kill-test.sh`. Passed on the Pixel 10 Pro emulator (2026-12-07): kill -9 resumes with one bubble and one step-1 run; Force stop stays Stopped; making recovery always stop fails case 1. Open: the founder's phone (MIUI) and the reboot case.

## 4. Timers

- **Model tools (`TimerTools` in `crow-agent`):** `set_timer(label, prompt, at?, in_minutes?, every_minutes?, exact = false)` (`ToolRisk.SideEffect`, keyed `AtLeastOnce` on `idempotencyKey`), `list_timers()` (`ReadOnly`), `cancel_timer(id)` (`SideEffect`, `AtLeastOnce`). Clean runs set timers freely; tainted runs must ask.
- **Limits and upfront budget rejection:** Max **16** active timers per raven, **64** app-wide; min one-shot delay **1 minute**; min `Work` periodic floor **15 minutes**; rolling **24 timer wake-ups per raven per 24 hours** budget; auto-pause after **3 consecutive failed runs**. **`set_timer` rejects schedules that exceed the 24/24 h budget** (alone — e.g. `every_minutes = 15` is 96 wakes/day — or summed with existing recurring timers) via `ToolArgumentException` stating remaining daily wakes and the shortest allowed interval, so the model can adjust instead of wakes deferring silently.
- **Scheduling (`Alarms` vs `Work`):** Durable source of truth is atomic `AgentHome/timers.json`. One-shot → `Alarms` (`canStartForeground == true` when exact; inexact fallback hands off to expedited `Work`; Settings row opens `permissions.openSettings(SpecialAccess.ExactAlarms)`). Flexible recurring (`exact = false`) → `Work(Periodic)` with `network = Connected, batteryNotLow = true`. Wall-clock recurring (`exact = true`) → chained one-shot `Alarm` advancing `nextAt` past `now` before waking (no catch-up storm).
- **Due timer → inbox → run:** Handler hops to `Dispatchers.IO`, checks store/budget/thermal, updates `TimerStore`, appends `InboxEvent.TimerFired(timerId, label, prompt, dueAt, provenance)` (deduplicated by `"timer:$timerId:$dueAt"`), and calls `AgentHost.wake`. A timer created while tainted (even if approved) stores `Provenance.Untrusted` so it cannot launder tainted instructions into a clean future run.
- **Built (R6c core, 2026-12-06; Gemini built, Claude reviewed):** `crow-agent` `FileTimerStore`, `TimerBudget` and `TimerTools`; `crow-agent-android` `AndroidTimerScheduler`. Review fixes: a flexible run counts only within half an interval of the coming occurrence (JobScheduler may run a periodic job right after enqueueing, an hour early); a one-shot over the rolling budget retries when the window moves on instead of waiting for a restart; the tools show times and "now" in the person's zone (the prompt has no clock). Each occurrence fires once by removal (one-shot), `nextAt` (exact) or the half-interval rule (flexible), so no delivered-key list is stored. **Raven (2026-12-07; Gemini built, Claude reviewed and fixed):** ravens get `set_timer`, `list_timers` and `cancel_timer`; `RavenTimers` starts the scheduler with the process (cold background starts too) and rearms every timer; the raven editor has a Timers row and sheet (next time in the person's clock, repeat, exact or flexible, paused reason, Cancel); a reply a timer woke shows "Timer · <label>" (message field 16); Settings shows an Exact alarms row only while Android needs the grant; deleting a raven cancels its timers before its folder goes. Review fixes: tests for a timer taken in with the person's message and by a resumed run (neither tags the reply), a dead guard removed, the locale's own clock, one cancel on delete. A fake-backend cue `trigger:timer <minutes> <label>` sets a timer offline; on the emulator a one-minute timer fired, woke Huginn and showed the tag.
- **Visibility:** `set_timer`/`cancel_timer` show as `ReplyStep`s; timer replies show a `"Timer · <label>"` pill; a Timers sheet lists upcoming timers with one-tap **Cancel**.

## 5. Outbox and notifications

- **Durable outbox:** Atomic `files/raven/outbox.json` (`OutboxStore` + `OutboxDispatcher` on `Dispatchers.IO`), keyed by `"msg:<runId>"` or `"apr:<approvalId>"`. Viewing that raven (`process.isForeground.value && activeRavenId == ravenId`) marks items delivered without posting an OS notification.
- **Pacing, budget, quiet hours, DND:** Default **6 proactive notifications / 24 h** per raven (Muted `0`, Quiet `2`, Balanced `6`, Chatty `20`; direct replies to a recent user message/inline reply don't spend budget). Min **5 minutes** between proactive alerts per raven; bursts coalesce into one updated `NotificationStyle.Messaging` notification (`onlyAlertOnce = true`). Android DND (`process.notifications.isDoNotDisturb`, §9) holds proactive items in `OutboxStore` until it turns off. Quiet hours are optional and **off by default**. The budget and quiet hours are set app-wide in Settings and can be changed per raven in its editor.
- **Per-raven channels:** `"raven:<ravenId>"` created on start/create, renamed on edit, deleted on raven delete. Initial importance: `Default` for primary, `Low` for new specialists ("start quiet"). Plus shared `"raven:status"` (`Low`).
- **Approvals from a notification (one simple rule):** **No `Allow` on any notification in R6.** Every approval notification offers only **`Review`** (`open = "raven://agent/<id>/approval/<aprId>"`, opening the full in-app approval card with diff/details, taint reason, and Start fresh) and **`Deny`** (`handler = "raven.deny"`, `requireUnlocked = true`).
- **Inline reply & lock-screen handling:** `Question` and `Reply` notifications offer `NotificationAction("Reply", handler = "raven.reply", payload = ravenId, reply = ReplyInput("Reply"), requireUnlocked = true)`. Inside the receiver's 9 s budget, the handler saves the user `ChatMessage`, enqueues `InboxEvent.UserMessage(Trusted)`, re-posts `MessagingStyle` with `sender = null` (clearing the spinner), and calls `AgentHost.wake(ravenId, canStartForeground = true)`. On API 31+, `setAuthenticationRequired(true)` prompts unlock before delivery. On **API 26–30**, `CrowNotificationReceiver` checks `KeyguardManager.isKeyguardLocked`: if locked, it **refuses** the action, clears any reply spinner without running the handler, and shows a short toast (`"Unlock to reply"` for reply actions, `"Unlock to continue"` for button actions like `Deny`).

- **Built (R6d core, 2026-12-06; Claude):** the rules above live in `crow-agent`'s `AgentOutbox` (pure, clock-free, one atomic JSON file; property-tested) and `crow-agent-android`'s `AgentNotifier` (posts, Reply/Review/Deny, re-checks on DND, screen and due time). Three choices the plan left open: **approvals never spend the budget** (an agent out of budget would otherwise wait on a question nobody was asked; they still wait for DND, quiet hours and the gap); **a burst inside the 5-minute gap waits and goes out as one alert** rather than updating silently (a dismissed notification would buzz again on every silent update); the unlock check uses `isDeviceLocked` (a PIN, pattern or password), not `isKeyguardLocked`, since a swipe-only keyguard protects nothing. Left for the app slice (after R6b2): Raven's channel names, deep-link routes, `onReply`/`onDeny` onto `AgentHost`, and the Settings and editor rows.

## 6. In-process `sh` (confined bash subset)

- **Why OS `sh` + Keystore HMAC is dropped:** Keystore2 authorizes keys by app UID, not process. A spawned `/system/bin/sh` runs under Raven's UID and SELinux domain (`untrusted_app`), so it can invoke `app_process` with a dex or `base.apk` to call `AndroidKeyStore` and sign anything — and process-group kill cannot contain a `setsid` or double-fork daemon. `FileAuthenticator`, `KeystoreHmacAuthenticator`, profile signing, and `ShellExecutor` are dropped.
- **Replacement:** An in-process pure-JVM Kotlin interpreter for a bash subset in `crow-agent` (in the spirit of Vercel Labs' `just-bash`, credited in `RAVEN.md` and `ACKNOWLEDGMENTS.md`). Every file read/write runs strictly through `WorkspaceTools.resolve`, `checkWritable` (`USER.md` primary-only), and `FileTrust`. No OS process means nothing outside `workspace/` is reachable, no HMAC is needed, and cancellation stops cleanly in Kotlin.
- **Version 1 command subset:**
  - Commands: `ls`, `cat`, `head`, `tail`, `wc`, `grep`, `sed -n` (line-range/print subset), `sort`, `uniq`, `find`, `echo`, `cut`, `tr`, `mkdir`, `cp`, `mv`, `rm`.
  - Syntax: single/double quotes, pipelines (`|`), `&&`/`||`/`;`, and stdout redirects (`>`, `>>`) into workspace paths. No subshells, functions, loops, background `&`, or external binaries; bounded step count, output size, and timeout.
  - Safety & provenance: `ToolRisk.Destructive` (always asks in-app showing the full command), `ToolReplayPolicy.AtMostOnce`. Reading any untrusted file taints the command's stdout and any file it writes/redirects; writes/deletes update `FileTrust` atomically just like `write`/`edit`.
- **Built (R6e, 2026-12-06):** `ShellSyntax` parses the subset (also `<`, `2>`, `2>>`, `2>&1` and `#` comments) and refuses `$`, backticks, `( )`, a single `&`, `<<`, unknown commands and `cd` before anything runs; `WorkspaceShell` runs it over `WorkspaceTools`. `sed` takes `-n`, `-E`, `-i`, line and regex addresses, `p`, `d` and `s///` (`g`, `p`, `I`). Taint follows text and names: a glob that matches an untrusted file name taints the arguments, and writing into it never makes the name trusted. Limits: 64 commands, 1 MB per stream, 20,000 entries per walk, the tool timeout, and Stop. Tests: a table of commands, confinement through symlinks and a 400-seed random-command fuzz, a 20,000-input parser fuzz, and mutants on every check. On in Raven since 2026-12-07 (`shell = true`).
- **Timing recommendation: move after R6** (or land as optional **R6e**). R6's "Always on" work has zero dependency on `sh`, `read`/`write`/`edit`/`glob`/`grep` cover daily memory workflows, and deferring the interpreter lets Always-on reach the phone sooner while giving the parser/interpreter its own focused review and fuzz suite.

## 7. Directory lock

With one process (§1), UI (`Dispatchers.Crow`) and background runs (`Dispatchers.IO`) touch `AgentDirectory` concurrently, and `writeUser` currently updates `USER.md` and `userTrust` in two separate steps.
- **Decision:** Add a plain per-root `synchronized` lock inside `AgentDirectory` (keyed by `root.canonicalPath`, matching `FileTrust.LOCKS` — directory operations are rare and short, so a read-write lock is unnecessary). Guard `create`, `update`, `delete`, `list`, `primary`, `userText`, `prompt`, and an atomic `writeUser(text: String, trusted: Boolean = true)` that updates `USER.md` and `userTrust` together. `WorkspaceTools` shares that same lock for `USER.md` (delegating `write` to `writeUser(text, trusted = !context.tainted)` and holding the lock across `edit`'s read-replace-write-trust sequence via `AgentDirectory`).

## 8. Slices

Rule: **every core addition lands in the first slice that uses it.**

| Slice | Modules | Scope & dependencies | Verification / tests |
|---|---|---|---|
| **R6a** Resume semantics | `crow-agent` (core) | `ToolCallStarted`, `ToolReplayPolicy`, `recoverAfterInterrupt`, `idempotencyKey`, `RunResumed` + 3-attempt cap, mid-run drain (`UserMessage`/`TimerFired`), `TimerFired.provenance`. Depends on: R5c. | Extend existing `AgentChaosTest` (crash boundaries, resume cap, mid-run steering, tainted timer); `checkApi` / `updateApi`, `checkCorePurity`. |
| **R6b** Host, FGS & resume (built as **R6b1**: `crow-system` power and exit reason, the `AgentDirectory` lock and `AgentHost` with its queues and JVM/Robolectric tests; then **R6b2**: the app adapter, foreground service, composer and device test) | `crow-system` (core), `crow-agent` (core), `crow-agent-android` (new), `apps/raven` | Core: `ProcessHost.power`, `ProcessHost.lastExit`, `AgentDirectory` lock + atomic `writeUser`. Host: `AgentHost` (moving R5c §7 queues/tests), `CrowForegroundService` (`SpecialUse`) + `Work` fallback + `raven:recover`, thermal/power gating, Force-stop check. App: `RavenReplies` adapter, attach/detach, mid-run Send + Stop composer, `runId` bubble rehydration. Depends on: R6a. | `crow-system` power/exit tests; `AgentDirectory` lock stress test; `AgentHostRecoveryTest`; **device `kill -9`, Force stop & reboot test**; `checkCoreIndependence`, `checkApi`. |
| **R6c** Timers | `crow-agent` (core), `crow-agent-android`, `apps/raven` | `TimerTools` (with upfront 24/day budget rejection), `FileTimerStore`, `AndroidTimerScheduler` (`Alarms` + `Work`, auto-pause), Timers sheet + pill + exact-alarms row. Depends on: R6b. | JVM tool/budget/idempotency/taint tests; Robolectric `FakeAlarms`/`FakeWork`/`TestSystemClock` tests; emulator alarm wake after kill. |
| **R6d** Outbox & notifications | `crow-system` (core), `crow-agent-android`, `apps/raven` | Core: `Notifications.isDoNotDisturb`, `NotificationAction.requireUnlocked` (API 26–30 refusal toast) & `open`. `OutboxStore`, `OutboxDispatcher`, per-raven channels, `raven.reply` / `raven.deny`, deep-link routing, notification settings. Depends on: R6b (parallel with R6c). | `crow-system` DND/unlock/open tests; Robolectric `FakeNotifications` tests (budget, pacing, quiet hours, DND, spinner, locked refusal, no `Allow`); emulator inline reply & deny after `kill -9`. |
| **R6e** *(optional; rec. post-R6)* Confined `sh` | `crow-agent` (core), `apps/raven` | In-process bash-subset interpreter over `WorkspaceTools` + `FileTrust`, full-command in-app approval card. Independent of R6a–R6d. | JVM parser, pipe/redirect, confinement escape, and provenance property tests. |

## 9. Core gaps (by slice)

No workarounds in `crow-agent-android` or `apps/raven`:

- **R6a (`crow-agent`):** `ToolReplayPolicy { AtLeastOnce, AtMostOnce }`, `AgentTool.replayPolicy` (default `ReadOnly → AtLeastOnce`, else `AtMostOnce`), `AgentTool.recoverAfterInterrupt(args, context)`, `ToolCallContext.idempotencyKey`, `AgentEvent.ToolCallStarted`, `AgentEvent.RunResumed(runId, attempt, timestampMillis)`, `AgentReplayState.startedToolCallIds` & `resumeAttempts`, `InboxEvent.TimerFired.provenance`.
- **R6b (`crow-system` & `crow-agent`):**
  ```kotlin
  // crow-system:
  public enum class ThermalStatus { None, Light, Moderate, Severe, Critical, Emergency, Shutdown }
  public interface PowerState {
      public val thermalStatus: Read<ThermalStatus> // API 29+ PowerManager; None on 26–28
      public val isPowerSaveMode: Read<Boolean>
      public val isCharging: Read<Boolean>
  }
  public val ProcessHost.power: PowerState          // AndroidPower / FakePower
  public enum class ProcessExitReason { UserRequested, LowMemory, Crash, NativeCrash, Anr, Signaled, ExcessiveResource, ExitSelf, Other }
  public data class ProcessExit(val reason: ProcessExitReason, val timestampMillis: Long, val description: String? = null)
  public val ProcessHost.lastExit: ProcessExit?     // API 30+ ActivityManager; null on 26–29; settable on TestProcessHost
  // crow-agent:
  public fun AgentDirectory.writeUser(text: String, trusted: Boolean = true) // atomic under per-root lock
  ```
- **R6d (`crow-system`):** `Notifications.isDoNotDisturb: Read<Boolean>` (+ `FakeNotifications.setDoNotDisturb`), `NotificationAction.requireUnlocked: Boolean = false` (`setAuthenticationRequired` on API 31+; locked refusal + toast on 26–30), `NotificationAction.open: String? = null` (Activity deep link, mutually exclusive with `handler` and `reply`).

## 10. Out of scope (waits for R7+)

- Phone permission pool, per-raven capability scopes, Simple/Strict mode, "Who can do what", biometric `SecretStore` keys, vault UI, privacy receipts UI, and quarantined reader / Q-LLM (**R7**).
- Notification listener, assistant role, intent tools, raven-to-raven inbox messaging (**R8**); `crow-browser` (**R9**); `crow-genui` (**R10**); export/import UI (**R11**).
- Direct boot before first unlock (`SYSTEM.md` §3). R5c item 8 polish (per-raven model picker, soul/rules diff proposals, visible Start fresh divider) stays independent.

## Decisions (the founder, 2026-12-06)

1. **Foreground type:** `specialUse` for every build; a `dataSync` fallback only if Play review rejects it.
2. **`sh`:** the confined in-process interpreter comes after R6, not as part of it.
3. **Outbox defaults:** no quiet hours by default (Android's Do Not Disturb is enough); 6 proactive notifications a day per raven; the primary at `Default` importance, new ravens at `Low`. Everything is configurable, app-wide and per raven.
