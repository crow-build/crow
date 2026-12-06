# Raven R6: Always on

Status: design proposal, 2026-12-06. Covers [RAVEN.md](RAVEN.md) slice R6 ("Always on") and [RAVEN-R5C.md](RAVEN-R5C.md) item 9 (`sh` with unforgeable provenance, directory locking), building directly on `crow-agent` and `crow-system` ([SYSTEM.md](SYSTEM.md)). Follows Anthropic's *Building always-on agents* (durable event-driven wake-ups, inbox/outbox, timers, deferred approvals), DeepMind's CaMeL provenance rules from R5c, and Vercel Labs' filesystem + `sh` workspace model.

## 1. Ownership and threading

**Decision: one process, one owner (`AgentHost` in `crow-agent-android`).**

- **Why one process:** A second `:agent` process would force cross-process `FileLock`s on `events.wal`, `inbox.wal`, `AgentDirectory`, `FileTrust` and `ReactiveStore`, plus IPC for token streaming and approvals. `crow-system` already cold-starts the single `@CrowApplication` process without launching an `Activity` for alarms, jobs and notification actions (`SYSTEM.md`).
- **One owner:** `AgentHost` lives in `RavenGraph` at `ProcessHost` scope (created in `@CrowApplication`, closed on `process.owner` cleanup). It replaces `RavenReplies`'s private `logs` map and single `active` slot with one `RavenSlot` per raven id, each holding that raven's `FileAgentEventLog`, `FileAgentInbox`, serial `Dispatchers.IO` queue, live `AgentRunner`, and reactive `LiveRunState` signals (written only on `Dispatchers.Crow`).
- **Concurrency:** Different ravens run concurrently in their own slots; within one raven, every log operation (wake-up, stop, approval, start-fresh, timer enqueue, close) runs serially on its `RavenSlot` queue on `Dispatchers.IO`.
- **UI attach and detach:** `AgentHost.observe(ravenId): Read<LiveRun?>` exposes any in-flight or paused run. Opening a raven's conversation in `ConversationState` attaches to that live run (text, thinking, steps, image progress, pending approval). Switching ravens, rotating, or closing the `Activity` only detaches the UI — **`ConversationState.open` no longer stops raven runs** (it still stops legacy `TurnRunner` chats). `RavenReplies` becomes a thin `Replier` adapter over `AgentHost`. Deleting a raven drains and closes its `RavenSlot`, cancels its timers and outbox items, deletes its notification channel, and then deletes its folder.
- **Persistence off-screen:** A run that settles while detached persists its `ChatMessage` into `ConversationRepository` on `Dispatchers.Crow`, flushes `ReactiveStore` to disk (`store.flushDisk()`), and hands off to the Outbox (§5).

## 2. Resume after a kill

- **Log replay on wake-up:** `FileAgentEventLog` and `FileAgentInbox` truncate torn CRC32 tails on open. At process start (off the main thread), `AgentHost.recoverOpenRuns()` scans every non-deleting raven's log: any raven with `status == Running` or non-empty `inbox.pending()` is scheduled to resume; any raven with `status == WaitingForApproval` keeps its pending approval state without calling the model. `RavenReplies.prepare` stops calling `runner.stop()` on open runs, and `ConversationState.open` stops turning a raven's `Streaming` reply into `Stopped`.
- **In-flight model call:** `AgentRunner` appends `PrivacyReceiptRecorded` before `provider.complete()` and `AssistantMessage` only after the stream finishes. If `kill -9` hits mid-stream, no partial text is in `events.wal`, so resume cleanly re-issues that model turn (recording a second receipt, since two requests left the phone). If `kill -9` hits after `AssistantMessage` (with no tool calls) before `RunFinished`, `AgentRunner` already finishes with zero extra model call.
- **Tool calls cut mid-execution:** Today `AgentRunner` writes `ToolCallRequested` before a turn's tools and `ToolResult` after each finishes, with no "started" marker. R6 adds `AgentEvent.ToolCallStarted` (appended and fsynced right before `execute`, after any approval resolves — so a crash while waiting for approval never marks a call started), `AgentReplayState.startedToolCallIds` (keyed by `"$currentTurnSeq:$callId"`), `ToolReplayPolicy` on `AgentTool`, and `ToolCallContext.idempotencyKey` (`"$runId:$turnSeq:$callId"`):

| Tool kind | Tools | Policy | On crash between `ToolCallStarted` and `ToolResult` |
|---|---|---|---|
| Pure reads / idempotent delete | `read`, `glob`, `grep`, `list_timers`, `cancel_timer` | **At-least-once** | Safe to repeat directly; no intent record needed. |
| Atomic full overwrite | `write` | **At-least-once** | Safe to repeat; writes identical bytes and provenance atomically. |
| Keyed create | `set_timer` | **At-least-once (keyed)** | Timer store keys on `idempotencyKey`; repeat returns existing timer id, never duplicates. |
| Paid / external with local artifact | `generate_image` | **At-most-once + check** | `ToolCallStarted` written first. `recoverAfterInterrupt` checks if `media/<idempotencyKey>.png` landed; if yes, returns success; else records interrupted error rather than spending credits twice. |
| Non-idempotent local edit | `edit` | **At-most-once** | `ToolCallStarted` written first. Resume records an interrupted `ToolResult(isError = true)` telling the model to `read` the file before retrying. |
| Unconfined / external actions | `sh` (and R7/R8 external tools) | **At-most-once** | `ToolCallStarted` fsynced before spawn. Resume never re-runs `sh`; records interrupted error so the model inspects state and must re-request approval. |

Default for new tools: `ReadOnly` → `AtLeastOnce`; `SideEffect` and `Destructive` → `AtMostOnce` (fail-safe).
- **Mid-run steering:** `AgentRunner` drains `inbox.pending()` at the top of each loop iteration whenever `pendingToolCalls.isEmpty()`, so follow-up messages (in-app or inline reply) join at the next safe point (`RAVEN.md` §6).
- **How a resumed reply shows:** `ChatMessage` gains `runId: String? = null`. When a run opens, `AgentHost` saves one `Streaming` assistant message tagged with `runId`. On recovery after a kill, `AgentHost` matches that `runId` (creating it if the kill beat the save), rebuilds completed `ReplyStep`s and prior turn text from `events.wal`, shows `"Resuming…"` until new deltas arrive, and streams into the **same** bubble — never a duplicate bubble or a false `Stopped` pill.
- **Chaos tests:**
  1. **JVM fuzzer (`AgentChaosTest.randomCrashResumePropertyTest`):** crashes at random append/execution boundaries across multi-turn runs (mid-inbox absorb, mid-stream, before/after `ToolCallStarted`, mid-approval, torn WAL tails) and asserts zero lost inbox events, zero duplicate `AtMostOnce` executions, single timer per `set_timer`, and identical taint/provenance to an un-crashed run.
  2. **Robolectric host recovery (`AgentHostRecoveryTest`):** destroys and recreates `AgentHost` over `FakeAlarms`/`FakeWork`/`FakeForeground`/`FakeNotifications` mid-run and mid-approval; verifies single bubble and single outbox post.
  3. **Device `kill -9` & reboot test:** run a scripted two-step tool turn on emulator/phone, `adb shell kill -9 $(adb shell pidof build.crow.raven)` after step 1 lands in `events.wal`, then let `JobScheduler` (`adb shell cmd jobscheduler run`) or relaunch recover; assert step 1 ran once, step 2 and final reply complete in one bubble, and timers + open runs survive `BOOT_COMPLETED`.

## 3. Foreground service

- **Service type: `ForegroundType.SpecialUse` on `crow-system`'s existing `CrowForegroundService`** (no second Android `Service` class).
  - *Why not `shortService`:* 3-minute hard cap (multi-turn reasoning/tools exceed it) and `crow-system` excludes it (`SYSTEM.md` §4).
  - *Why not `dataSync`:* Android 15/16 caps `dataSync` at 6 hours per 24 hours and Play discourages it for non-sync workloads; `specialUse` has no daily cap and fits an on-device agent loop (`specialUseReason` in `apps/raven/crow.jsonc`).
  - Android 14/15/16 limits still obeyed: `CrowForegroundService` handles both `onTimeout` overloads, never starts from `BOOT_COMPLETED` (`AlarmScope.canStartForeground == false`), and treats `ForegroundStart.NotAllowed` as a normal fallback to `Work(Once(expedited = true), Constraints(network = Network.Connected))`.
- **When it runs:** Strictly event-driven — **never idle-persistent**. One `AgentHost` foreground task starts when the first raven enters `Running` (updating its `"raven:status"` notification with `"Huginn is working…"` or `"2 ravens working…"`, `stoppable = true` calling `AgentHost.stopAll()`) and stops immediately when the last active raven completes, pauses for approval, fails or stops.
- **Swipe-away and crash recovery:** `CrowForegroundService` uses `stopWithTask="false"` (default), so swiping Raven from Recents while a run is active lets the run finish and post to the Outbox; when idle, the process exits cleanly. Whenever any raven opens a `Running` run, `AgentHost` also enqueues a persisted recovery job (`Work(name = "raven:recover", Once(delay = 30.seconds), Constraints(network = Network.Connected))`) and cancels it when no raven is `Running` — so even an OEM swipe-kill or `kill -9` resumes automatically without reopening the app.
- **Battery and thermal policy** (using new `ProcessHost.power`, §9):
  - `ThermalStatus.Severe`: defer background timer runs via `Work(Once(delay = 15.minutes))`; interactive user chats still run. `ThermalStatus.Critical`: pause all background loops until cool.
  - `isPowerSaveMode`: coalesce non-urgent recurring timers onto `Work` with `Constraints(batteryNotLow = true)`; explicit one-shot reminders and active user chats still run. Heavy periodic tasks require `Constraints(charging = true)`.

## 4. Timers

- **Model tool surface (`TimerTools` in `crow-agent`):**
  - `set_timer(label, prompt, at?, in_minutes?, every_minutes?, exact = false)`: one-shot (`at` ISO-8601 instant or `in_minutes`, mutually exclusive) or recurring (`every_minutes`, optional first-fire `at`/`in_minutes`). `ToolRisk.SideEffect` (clean runs set freely; tainted runs must ask — stops prompt injection from planting persistent timers), `ToolReplayPolicy.AtLeastOnce` keyed on `idempotencyKey`.
  - `list_timers()`: `ToolRisk.ReadOnly`, returns active timers (`id`, `label`, `nextAt`, `everyMinutes`, `exact`, `paused`).
  - `cancel_timer(id)`: `ToolRisk.SideEffect`, `ToolReplayPolicy.AtLeastOnce`.
- **Limits and budget:** Max **16** active timers per raven, **64** app-wide (well under Android's ~100 `JobScheduler` / ~500 `AlarmManager` caps). Minimum one-shot delay **1 minute**; minimum recurring interval **15 minutes** (`WorkSchedule.MIN_PERIODIC_INTERVAL`). Rolling **24 timer wake-ups per raven per 24 hours** budget (excess defers to next window). Recurring timers auto-pause after **3 consecutive failed runs**.
- **Mapping to `crow-system` `Alarms` vs `Work`:**
  - Durable source of truth: atomic `AgentHome/timers.json` per raven (deleted automatically with the raven's folder; `AgentHost` cancels matching `crow-system` alarms/jobs on delete).
  - **One-shot timers** → `process.alarms.set(Alarm("raven:timer:$ravenId:$timerId", "raven.timer", "$ravenId:$timerId", at))`. With `alarms.exactAllowed == true`, fires on time with `canStartForeground == true` → starts `CrowForegroundService`. When exact alarms are denied, `crow-system` falls back to inexact `setAndAllowWhileIdle` (~9 min Doze window) with `canStartForeground == false` → handler enqueues `InboxEvent.TimerFired` and hands off to `Work(Once(expedited = true))`. Settings offers a row to open `permissions.openSettings(SpecialAccess.ExactAlarms)`.
  - **Flexible recurring (`exact = false`)** → `Work(Periodic(every = everyMinutes.minutes), Constraints(network = Network.Connected, batteryNotLow = true))`.
  - **Wall-clock recurring (`exact = true`)** → chained one-shot `Alarm`; on fire, advances `nextAt` past `now` (never a catch-up storm after power-off) and re-arms before waking the raven.
- **Due timer → inbox → run:** Handler hops to `Dispatchers.IO`, checks store/budget/thermal, updates `TimerStore`, appends `InboxEvent.TimerFired(timerId, label, prompt, dueAt, provenance)` (deduplicated by `AgentRunner` via `"timer:$timerId:$dueAt"`), and calls `AgentHost.wake(ravenId, canStartForeground)`. **Taint rule:** `TimerRecord` stores the provenance of the run that created it; a timer created while tainted (even if approved) fires with `Provenance.Untrusted` so it cannot launder tainted instructions into a clean future run.
- **Person visibility and cancel:** `set_timer`/`cancel_timer` show as `ReplyStep`s; timer-triggered replies show a `"Timer · <label>"` header pill. A Timers sheet (from the raven's header/editor and Ravens page) lists upcoming timers with one-tap **Cancel**.

## 5. Outbox and notifications

- **Durable outbox:** Atomic `files/raven/outbox.json` (`OutboxStore`) managed by `OutboxDispatcher` on `Dispatchers.IO`. Entries carry idempotency key (`"msg:<runId>"` or `"apr:<approvalId>"`), `ravenId`, `kind` (`Reply`, `Question`, `Approval`, `Error`), payload, `deliverAfterMillis`, and `deliveredAtMillis`. If the person is actively viewing that raven (`process.isForeground.value && activeRavenId == ravenId`), the item marks delivered without posting an OS notification.
- **Pacing, budget, quiet hours, DND ("start quiet and earn attention"):**
  - **Budget:** Default **6 proactive notifications / 24 h** per raven (configurable: Muted `0`, Quiet `2`, Balanced `6`, Chatty `20`). Direct replies to a message or inline reply the person just sent do not spend proactive budget.
  - **Pacing:** Minimum **5 minutes** between proactive alerts per raven; bursts coalesce into one updated `NotificationStyle.Messaging` notification (`onlyAlertOnce = true`). Once budget is spent, replies still save to the conversation with an unread badge, plus at most one silent summary update.
  - **Quiet hours & DND:** Global quiet hours in Settings (default **22:00–08:00** local, toggleable) and Android DND (`process.notifications.isDoNotDisturb`, §9) hold proactive items in `OutboxStore` and flush them once quiet hours end (via one scheduled alarm/work) or DND turns off, instead of burning budget unheard. Direct replies to a message sent during quiet hours still deliver.
- **Per-raven channels:** One channel per raven (`id = "raven:<ravenId>"`, `name = profile.identity.name`), created at process start/creation, renamed on edit, deleted via `deleteChannel` on raven delete. Initial importance: `Importance.Default` for the primary raven, `Importance.Low` for new specialists ("start quiet"). Plus shared `"raven:status"` (`Importance.Low`) for active foreground runs.
- **Approvals from a notification (R5c taint rules intact):**
  - **Clean, non-destructive `alwaysAsk` tool:** buttons `Allow` + `Deny`, both `requireUnlocked = true` (never approvable from the lock screen).
  - **Tainted `SideEffect` (`write`, `edit`, `set_timer`, `generate_image`):** buttons **`Review`** (Activity deep link `open = "raven://agent/<id>/approval/<aprId>"` straight to the full approval card showing exact diff/content, taint reason and Start fresh) + `Deny` (`requireUnlocked = true`). **`Allow` is never offered on the notification** because truncated notification text hides what the tainted write contains and why it asked.
  - **`Destructive` tool (`sh`, and R7/R8 irreversible actions):** **`Review`** (`open = ...`) + `Deny` (`requireUnlocked = true`). Never `Allow` from the shade.
- **Inline reply as an inbox event:** `Question` and `Reply` notifications use `NotificationStyle.Messaging` with `NotificationAction("Reply", handler = "raven.reply", payload = ravenId, reply = ReplyInput("Reply"), requireUnlocked = true)` — `requireUnlocked = true` prevents a stranger on a locked screen from injecting `Provenance.Trusted` user messages. Inside `CrowNotificationReceiver`'s 9 s budget, the handler saves the user `ChatMessage`, enqueues `InboxEvent.UserMessage(Trusted)`, re-posts the `MessagingStyle` notification with `sender = null` (clearing Android's spinner), and calls `AgentHost.wake(ravenId, canStartForeground = true)` inside Android's notification-action FGS window.

## 6. `sh` and HMAC provenance

**Decision: keep `sh` in R6 (as its own last slice, R6e), opt-in per raven (off by default).**

- **What is signed and with which key:** A single non-exportable `AndroidKeyStore` `HmacSHA256` key (`alias = "crow.agent.provenance.v1"`, `PURPOSE_SIGN or PURPOSE_VERIFY`, no biometric requirement so background runs can read/verify memory). Every provenance tag computes `HMAC-SHA256(key, domain || 0x00 || canonicalRelativePath || 0x00 || bytes)`, binding domain (`workspace:<ravenId>`, `user`, `profile:<ravenId>`), canonical path (preventing cross-file tag swaps) and exact bytes. Stored as `"hmac-v1:<hex>"` in three `FileTrust` records: `AgentHome/provenance` (workspace), `AgentHome/profile.provenance` (`IDENTITY.md`, `SOUL.md`, `RULES.md`), and `AgentDirectory/provenance` (`USER.md`). `crow-agent` stays pure JVM via `FileAuthenticator` (defaulting to SHA-256 in JVM tests).
- **Forged, missing, or rotated records:** Fail closed → **`Provenance.Untrusted`**. A tampered workspace file or `USER.md` reads untrusted; a tampered `IDENTITY.md`/`SOUL.md`/`RULES.md` marks `AgentDirectory.prompt()` untrusted and shows a review-and-save warning in the app. After an Android Auto Backup restore onto a new phone (where the hardware-bound Keystore key doesn't transfer), old MACs fail closed cleanly as `Untrusted` until the person reviews and saves — never crashing and never trusting unverified bytes.
- **Why an unconfined `sh` can't forge a record:** Key material never leaves `keystore2`/TEE and is never on disk; `/system/bin/sh` cannot access `AndroidKeyStore` keys or invoke the app's JCA provider, so any file `sh` writes or modifies fails MAC verification.
- **What `sh` can and can't reach (honest limits):** On non-rooted Android, `sh` runs under Raven's own UID (`untrusted_app`). It **cannot** read other apps' private data, Keystore key material, or decrypt `secrets.bin`. It **can** read/write/delete files in Raven's own data directory (`workspace/`, other ravens' workspaces, `events.wal`, `timers.json`). Mitigations: `sh` is **off by default** per raven, always `ToolRisk.Destructive` (in-app approval showing the full command, never notification-approvable), `ToolReplayPolicy.AtMostOnce`, output always `Provenance.Untrusted`, and spawned in its own process group (via a `ShellExecutor` seam in `crow-agent` implemented in `crow-agent-android`) so timeout/Stop kills child processes (`kill -9 -<pgid>`).

## 7. Directory lock

With one process (§1), no cross-process `FileLock` is needed, **but** UI (`Dispatchers.Crow`) and background runs (`Dispatchers.IO`) now touch `AgentDirectory` concurrently (`create`/`update`/`delete`/`writeUser` vs `prompt`/`list`/primary's `USER.md` writes). Today those are unlocked, and `writeUser` updates `USER.md` and `userTrust` in two separate steps — a concurrent write can pair file bytes `B` with trust record `A`.

- **Decision:** Add a per-root `ReentrantReadWriteLock` inside `AgentDirectory` (keyed by `root.canonicalPath`, like `FileTrust.LOCKS`): write-lock `create`, `update`, `delete`, and a single atomic `writeUser(bytes, trusted)` helper shared by `AgentDirectory.writeUser` and `WorkspaceTools`; read-lock `list`, `primary`, `userText`, and `prompt`. Per-raven workspace files stay serialized by `AgentHost`'s per-raven queue.

## 8. Slices

| Slice | Modules | Scope & dependencies | Verification / tests |
|---|---|---|---|
| **R6a** Core gaps | `crow-system` (core), `crow-agent` (core) | `Notifications.isDoNotDisturb`, `NotificationAction.requireUnlocked` & `open`, `ProcessHost.power`; `ToolCallStarted`, `ToolReplayPolicy`, `recoverAfterInterrupt`, `idempotencyKey`, safe-point inbox drain, `TimerFired.provenance`, `FileAuthenticator`, `AgentDirectory` RWLock. Depends on: R5c. | `crow-system` Robolectric + fake tests; `crow-agent` `AgentChaosTest` random-crash fuzzer, safe-point steering, tainted timer, `FileAuthenticator`, concurrent directory lock stress test; `checkApi` / `updateApi`, `checkCorePurity`. |
| **R6b** Host, FGS & resume | `crow-agent-android` (new core), `apps/raven` | New Android library module (`checkCoreIndependence`), `AgentHost` + `RavenSlot` queues, `CrowForegroundService` (`SpecialUse`) + `Work` fallback + `raven:recover` job, thermal/power gating, `RavenReplies` adapter, attach/detach `ConversationState`, `runId` message rehydration. Depends on: R6a. | Robolectric `AgentHostRecoveryTest` (concurrent ravens, attach/detach, `NotAllowed`, thermal defer, kill recovery); **device `adb shell kill -9` + reboot chaos test** on emulator/phone. |
| **R6c** Timers | `crow-agent` (core), `crow-agent-android`, `apps/raven` | `TimerTools` (`set_timer`, `list_timers`, `cancel_timer`), `FileTimerStore`, `AndroidTimerScheduler` (`Alarms` + `Work`, budget, auto-pause), Timers UI + conversation pill + exact-alarms settings row. Depends on: R6b. | JVM tool/limit/idempotency/taint tests; Robolectric `FakeAlarms`/`FakeWork`/`TestSystemClock` exact/inexact/missed/budget tests; emulator alarm wake after kill. |
| **R6d** Outbox & notifications | `crow-agent-android`, `apps/raven` | `OutboxStore`, `OutboxDispatcher` (per-raven channels, budget, 5-min coalescing, quiet hours, DND), `raven.reply` / `raven.approve` / `raven.deny` handlers, `AppHost.onDeepLink` routing, notification settings. Depends on: R6b (parallel with R6c). | Robolectric `FakeNotifications` tests (channels, budget, pacing, quiet hours, DND, inline reply spinner, lock-screen gate, no `Allow` on tainted/`Destructive`); emulator inline reply & approval after `kill -9`. |
| **R6e** HMAC provenance & `sh` | `crow-agent` (core), `crow-agent-android`, `apps/raven` | Profile signing in `AgentHome`/`AgentDirectory`, `KeystoreHmacAuthenticator`, `sh` process-group kill, opt-in per-raven Shell toggle, full-command approval card, unreviewed-profile banner. Depends on: R6a, R6b (parallel with R6c/R6d). | JVM forged/swapped/missing MAC tests; Robolectric Keystore seam & invalidated-key recovery; device Keystore persistence + `sh` tamper → `Untrusted` + process-group kill check. |

## 9. Core gaps

No workarounds in `crow-agent-android` or `apps/raven`; these land in **R6a**:

- **`crow-system` (`Notifications`):**
  ```kotlin
  // On Notifications:
  public val isDoNotDisturb: Read<Boolean> // currentInterruptionFilter != INTERRUPTION_FILTER_ALL + broadcast
  // On FakeNotifications:
  public fun setDoNotDisturb(active: Boolean)
  // On NotificationAction (mutually exclusive: handler vs open; open forbids reply):
  public data class NotificationAction(
      val label: String,
      val handler: String = "",
      val payload: String = "",
      val reply: ReplyInput? = null,
      val requireUnlocked: Boolean = false, // setAuthenticationRequired on API 31+; keyguard check on 26–30
      val open: String? = null,             // Activity PendingIntent deep link for "Review"
  )
  ```
- **`crow-system` (`PowerState`):**
  ```kotlin
  public enum class ThermalStatus { None, Light, Moderate, Severe, Critical }
  public interface PowerState {
      public val thermalStatus: Read<ThermalStatus> // API 29+ PowerManager listener; None on 26–28
      public val isPowerSaveMode: Read<Boolean>
      public val isCharging: Read<Boolean>
  }
  public val PowerProcessKey: ProcessKey<PowerState>
  public val ProcessHost.power: PowerState // AndroidPower / FakePower on TestProcessHost
  ```
- **`crow-agent` (`AgentTools`, `AgentEvent`, `InboxEvent`, `FileTrust`, `AgentDirectory`):**
  ```kotlin
  public enum class ToolReplayPolicy { AtLeastOnce, AtMostOnce }
  // On AgentTool<A>:
  public val replayPolicy: ToolReplayPolicy // default: ReadOnly -> AtLeastOnce, else AtMostOnce
  public suspend fun recoverAfterInterrupt(args: A, context: ToolCallContext): ToolExecutionResult? = null
  // On ToolCallContext:
  public val idempotencyKey: String // "$runId:$turnSeq:$callId"
  // On AgentEvent / AgentReplayState:
  public data class ToolCallStarted(val runId: String, val callId: String, val toolName: String, override val timestampMillis: Long) : AgentEvent
  public val startedToolCallIds: Set<String> // turn-scoped "<turnSeq>:<callId>" keys
  // On InboxEvent.TimerFired:
  val provenance: Provenance = Provenance.Trusted
  // On FileTrust / AgentHome / AgentDirectory:
  public interface FileAuthenticator {
      public fun tag(relativePath: String, bytes: ByteArray): String
      public fun verify(relativePath: String, bytes: ByteArray, tag: String): Boolean
  }
  // On WorkspaceTools (pure-JVM seam so crow-agent-android kills sh's process group):
  public fun interface ShellExecutor {
      public suspend fun run(command: String, workingDir: File, timeoutMillis: Long): ShellResult
  }
  // On AgentDirectory:
  public fun writeUser(text: String, trusted: Boolean = true) // atomic write + userTrust under RWLock
  ```

## 10. Out of scope (waits for R7+)

- Phone permission pool, per-raven capability scopes, Simple vs Strict mode, "Who can do what" matrix, biometric-gated `SecretStore` keys, credential vault UI, privacy receipts UI, and quarantined reader / Q-LLM (**R7**).
- Notification listener (reading/replying to other apps), assistant role, intent tools, and raven-to-raven inbox messaging (**R8**).
- `crow-browser` + form cards (**R9**), `crow-genui` (**R10**), manual export/import UI (**R11**).
- Direct boot before first unlock (`SYSTEM.md` §3). R5c item 8 polish (per-raven model picker, soul/rules diff proposals, visible Start fresh divider) stays independent of R6.

## Open questions for the founder

1. **Foreground type on Play:** `specialUse` avoids Android 15/16's 6-hour daily `dataSync` cap and matches an on-device agent, at the cost of a Play Console review justification. Use `specialUse` for both flavors, or keep a `dataSync` fallback on Play if review pushes back?
2. **`sh` default:** Keep `sh` **off by default** per raven (opt-in toggle in the raven editor, still always-ask), or enabled on every raven with always-ask?
3. **Outbox defaults:** Confirm default quiet hours **22:00–08:00** local (on), proactive budget **6 / 24 h** per raven, and initial channel importance **Default** for primary / **Low** for new specialists.
