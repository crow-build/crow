# Raven R8: Phone Body

Status: design proposal (work in progress), 2026-12-07. Covers [RAVEN.md](RAVEN.md) slice R8 ("Phone body": notification read and reply, sensitive-input filtering and quarantined Q-LLM triage, the assistant role, intent tools, Android runtime-permission tools and the phone-pool grant flow, and raven-to-raven inbox messaging). Builds on R6's `AgentHost` and `AgentNotifier` ([RAVEN-R6.md](RAVEN-R6.md)), R7's capabilities, scopes, provenance, always-ask biometrics, and privacy receipts ([RAVEN-R7.md](RAVEN-R7.md)), and `crow-system` ([SYSTEM.md](SYSTEM.md)).

## 1. Ownership, layering, threading, and open R6/R7 device findings

**Decision: zero new modules.** Pure-JVM safety/triage/tool contracts stay in `crow-agent`, reusable Android OS bindings (`NotificationListenerService`, `VoiceInteractionService`, `Permissions.openAppSettings()`, `SpecialAccess` extensions) live in `crow-system`, opt-in manifest generation lives in `crow-codegen` / `crow-build` / `build-logic` (`checkBuildParity`), agent-body bridges and Android tool implementations live in `crow-agent-android`, unstyled approval CTA extensions live in `crow-agent-ui` + `crow-lens-agent`, and Raven screens/wiring live in `apps/raven`.

- **Layer boundaries:**
  - **`crow-agent` (pure JVM, zero `android.*`):**
    - `SensitiveContentFilter`, `SensitiveFilterMode` (`ExternalOnly` | `Off`), `HiddenItem`, `HiddenItemKind`, and `PrivacyReceipt.hiddenItems` / `AgentEvent.*.hiddenItems`.
    - `QuarantinedReader` (CaMeL-style Q-LLM runner) + `QuarantinedSchema` enforcing bounded non-instruction output types.
    - Pure-JVM tool definitions & backend interfaces: `NotificationTools` (`list_notifications`, `triage_notifications`, `read_notification`, `reply_notification`), `IntentTools` (`set_alarm`, `set_countdown`, `insert_calendar_event`, `compose_email`, `share_text`, `dial_number`, `open_maps`, `open_app`, `open_settings`), `DeviceDataTools` (`get_location`, `search_contacts`, `list_calendar_events`), and `InterAgentTools` (`send_to_raven`).
    - `TaintSources` helpers (`notification(pkg)`, `screen(pkg)`, `raven(senderId)`, `contacts`, `calendar`).
    - `AgentOutbox` approval-pacing fix & `AgentRunner` denial-before-lookup fix (see below).
  - **`crow-system` (Android library, platform APIs only, zero AndroidX):**
    - `Permissions.openAppSettings()` (`Settings.ACTION_APPLICATION_DETAILS_SETTINGS` for this app) and two new `SpecialAccess` entries: `SpecialAccess.NotificationListener` and `SpecialAccess.AssistantRole`.
    - `ProcessHost.notificationListener` (`NotificationListener`, `PostedNotification`, `NotificationMessageLine`, `NotificationReplyResult`, `CrowNotificationListenerService`, `FakeNotificationListener`) — opt-in via `android.system.notificationListener: true` in `crow.jsonc`.
    - `ProcessHost.assistant` (`AssistantBridge`, `ScreenSnapshot`, `CrowVoiceInteractionService`, `CrowVoiceInteractionSessionService`, `FakeAssistantBridge`) — opt-in via `android.system.assistant: true` in `crow.jsonc`.
  - **`crow-codegen`, `crow-build`, `build-logic`:**
    - Extend `AndroidSystemConfig` / `CrowSystemManifestConfig` / `CrowSystemManifestContributor` with `notificationListener: Boolean = false` and `assistant: Boolean = false` (plus `android.queries` or contributor-emitted `<queries>` for `MAIN`/`LAUNCHER` intent resolution used by `open_app`), wired identically in both `crow-build` and `build.crow.app` (`gradle checkBuildParity`).
    - Follows `SYSTEM.md` Principle 3: apps that do not enable these flags declare **zero** `BIND_NOTIFICATION_LISTENER_SERVICE`, `BIND_VOICE_INTERACTION`, or `<queries>` entries.
  - **`crow-agent-android` (Android library):**
    - `AndroidPhonePool`: live `Read<PhonePoolState>` intersecting `ProcessHost.permissions.status(...)` (`Location`, `Contacts`, `Calendar`), `ProcessHost.permissions.special(...)` (`NotificationListener`, `AssistantRole`), and `PhonePoolState.NO_OS_GATE` (`Intents` joins `NO_OS_GATE` because intents need no runtime dialog).
    - `AndroidNotificationStore` (redacted bounded ring buffer in `noBackupFilesDir/crow-notifications/recent.json` + allow-list in `files/raven/notification_apps.json`) and `AndroidNotificationBackend` (implements `NotificationBackend` over `ProcessHost.notificationListener`).
    - `AndroidIntentExecutor` (validated `Intent` builder + `startActivity` handoff, BAL-safe), `AndroidLocationBackend` (`LocationManager`, zero Google Play Services), `AndroidContactsBackend` (`ContactsContract`), `AndroidCalendarBackend` (`CalendarContract.Instances`), and `AndroidAssistantRelay` (single-use in-memory `ScreenSnapshot` buffer).
    - `AgentNotifier` durable re-check alarm/work wake (`"raven:outbox"`).
  - **`crow-agent-ui` & `crow-lens-agent`:**
    - Extend `ApprovalCardBase` (`crow-agent-ui/src/main/kotlin/crow/agent/ui/ApprovalCard.kt`) and Lens `ApprovalCard` (`crow-lens-agent/src/main/kotlin/crow/lens/agent/ApprovalCard.kt`) with `onGrantOsPermission: (() -> Unit)?` and `grantOsPermissionLabel: String` for `ApprovalKind.PhonePoolMissing`.
  - **`apps/raven`:**
    - `RavenGraph` wiring for `AndroidPhonePool`, notification bridge, assistant deep link (`raven://assistant`), intent & device-data tools, and `send_to_raven`.
    - Phone Pool chip bar on `PermissionsMatrixScreen`, Grant button on `ApprovalPrompt`, Notification access allow-list screen, Assistant & Screen context toggle in Settings, Sensitive-input filter toggle in Settings, `PrivacyReceiptSheet` hidden-item badges, assistant screen-context attachment chip on `ConversationScreen`, and `"From <Raven>"` tag on cross-raven messages.
- **Threading & durability:**
  - `CrowNotificationListenerService` callbacks (`onNotificationPosted`/`onNotificationRemoved`) run on the main binder thread; they immediately copy the minimal primitive fields (never retaining `StatusBarNotification` outside the live-reply map), filter by allow-list in O(1) memory, and hand off redaction + ring-buffer disk persistence to `Dispatchers.IO`.
  - `AndroidContactsBackend`, `AndroidCalendarBackend`, and `AndroidLocationBackend` run all `ContentResolver` / `LocationManager` work strictly on `Dispatchers.IO` with explicit timeouts (10 s for location fix).
  - `AndroidIntentExecutor` dispatches `startActivity` on `Dispatchers.Crow` only while `process.isForeground.peek() == true`.
  - All ephemeral captured data (notification ring buffer) lives in `noBackupFilesDir/crow-notifications/` (never backed up to cloud or transferred to a new phone); allow-list preferences (`files/raven/notification_apps.json`) stay in `files/raven/` so they migrate cleanly.

### Disposition of open real-phone device-check findings (2026-12-07)

All three findings from the 2026-12-07 real-phone check are fixed in **R8a0** (a small prerequisite slice before R8a1), because R8 adds background approvals for notifications, intents, and runtime-permission phone-pool prompts where all three bugs would hit users directly:

| Finding | Exact root cause in current code | Fix in **R8a0** |
|---|---|---|
| **1. Background approvals reach the shade ~10 min late (outbox pacing + MIUI alarm batching)** | `AgentOutbox.evaluate` (`crow-agent/.../AgentOutbox.kt:264-268`) holds `proactive = true` approvals behind the 5-minute `minIntervalMillis` pacing gap alongside proactive messages; `AgentNotifier.evaluateLocked` (`crow-agent-android/.../AgentNotifier.kt:207`) then waits with an in-process coroutine `delay(...)`, which MIUI freezes once the foreground service/Work ends, deferring delivery to MIUI's ~10 min batched wake. | 1. In `AgentOutbox.evaluate`: `OutboxKind.Approval` items bypass `minIntervalMillis` pacing (matching R6d's rule that approvals already bypass the daily budget — a paused run waiting on the person cannot make progress until asked; approvals still obey Do Not Disturb and quiet hours).<br>2. In `AgentNotifier`: when `nextCheckAt` is non-null (held for DND/quiet hours/message pacing), schedule a durable `Work` / `Alarm` wake (`"raven:outbox"`) in addition to the in-process timer so frozen MIUI processes flush held outbox items reliably. |
| **2. After a crash, an unregistered tool makes the model see `"Unknown tool"` instead of `"denied"`** | `AgentRunner.processPendingToolCalls` (`crow-agent/.../AgentRunner.kt:1420-1434`) calls `tools.find(call.toolName)` **before** checking `state.resolvedApprovals[callKey]`. If a paused tool is no longer registered after restart (e.g., a debug tool or conditionally registered R8 tool) and the person tapped Deny, the runner logs `"Unknown tool …"` instead of `"Action denied by user"`. | Check `val resolution = state.resolvedApprovals[callKey]` before `tools.find(call.toolName)`: when `resolution != null && !resolution.approved`, emit the standard denial `ToolResult` (`"Action denied by user…"`) even if the tool is currently unregistered. When `tool == null` and not denied, return `"Tool '${call.toolName}' is no longer available"` if it was previously approved, or `"Unknown tool …"` otherwise. |
| **3. A recovered step waiting for approval shows as failed** | `ConversationRepository.decodeSteps` (`apps/raven/.../ConversationRepository.kt:163`) turns every saved `StepState.Running` into `StepState.Failed` on disk load. On recovery, `RavenReplies.kt:827` only calls `rebuildSteps(live.toolCalls)` when `reply.steps.peek().isEmpty()` — which is `false` because the decoded `Failed` step is already present! | In `RavenReplies.kt` (`AgentRunStatus.WaitingForApproval` and `Running` recovery paths), always rebuild `reply.steps.value = rebuildSteps(live.toolCalls)` whenever `live.toolCalls.isNotEmpty()` so `events.wal` (via `AgentHost.extractActiveRunToolCalls`) is the authoritative source for active runs, keeping the awaiting-approval step in `StepState.Running` instead of `StepState.Failed`. |

## 2. Sensitive-input filter and quarantined reader (Q-LLM)

R7 deferred both the deterministic sensitive-input filter and the CaMeL-style quarantined reader to R8 (`RAVEN-R7.md` Review decisions 2 & §4.4), because R8 introduces the first real external text sources (notifications, screen context, calendar invites, contacts).

### 2.1 Deterministic sensitive-input filter (`SensitiveContentFilter` in `crow-agent`)

- **Settings surface (smallest surface):** `SensitiveFilterMode` has only two values (`RAVEN-R7.md` Review decision 2 dropped `AllInputs` so Raven never mutates text the person deliberately typed):
  - `ExternalOnly` (**default**): filters `InboxEvent.ExternalEvent`, tainted `InboxEvent.TimerFired` payloads, `Provenance.Untrusted` `ToolExecutionResult` outputs, captured notifications before ring-buffer write, and captured screen text before attachment.
  - `Off`: disables redaction (exposed as one switch in Settings → Safety & permissions: `"Hide 2FA codes and bank alerts"`).
- **Pure-JVM, zero-ML, constant-memory rules (`SensitiveContentFilter.filter(text, source)`):**
  1. **`HiddenItemKind.OtpCode` → `[hidden:2fa-code]`:** Matches 4–8 digit codes, `XXX-XXX`, `G-XXXXXX`, or 6–8 character uppercase alphanumeric codes appearing within 64 characters of OTP keywords (English + Persian/Arabic/common international terms: `verification code`, `security code`, `one-time`, `otp`, `2fa`, `mfa`, `passcode`, `login code`, `sign-in code`, `auth code`, `confirm code`, `کد تایید`, `کد ورود`, `رمز یکبار مصرف`, `رمز پویا`, `رمز دوم`, `کد فعالسازی`, `رمز التحقق`). Replaces only the code token so context ("Google verification code: `[hidden:2fa-code]`") stays legible without leaking the code.
  2. **`HiddenItemKind.BankAlert` → `[hidden:bank-alert]`:** Matches external content whose `source` package/label matches a curated financial/banking package hint OR whose body combines a currency/account marker with transaction keywords (`debited`, `credited`, `wire transfer`, `account balance`, `available balance`, `card ending`, `iban`, `routing number`, `cvv`, `atm withdrawal`, `مانده حساب`, `برداشت`, `واریز`). Replaces the message body with `[hidden:bank-alert]` while preserving the source tag and timestamp.
  3. **`HiddenItemKind.CardNumber` → `[hidden:card-number]`:** Matches 13–19 digit sequences (allowing single spaces or dashes) that pass the **Luhn check** and are not preceded/followed by digits (reduces false positives on order IDs and timestamps).
  4. **`HiddenItemKind.RawCredential` → `[hidden:credential]`:** Matches PEM private-key blocks (`-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----`) and high-confidence token prefixes (`sk-or-`, `sk-proj-`, `sk-ant-`, `sk-`, `ghp_`, `github_pat_`, `AIza`, `AKIA`, `xoxb-`, `xoxp-`) of length ≥ 20.
- **Ingestion boundary & receipt parity:**
  - Runs at **two** boundaries: (1) Android capture boundaries (`AndroidNotificationStore` before writing `recent.json`; `AndroidAssistantRelay` before building `ScreenSnapshot`) so filtered values never hit disk, and (2) `AgentRunner.absorbInboxEntries` + `AgentToolRegistry.runGuarded` before appending to `events.wal`.
  - Every match emits `HiddenItem(kind: HiddenItemKind, count: Int)` stored on `AgentEvent.UserMessage` / `SystemNote` / `ToolResult` (backward-compatible default `emptyList()`) and aggregated into `PrivacyReceipt.hiddenItems`. Matched plaintext is **never** persisted or logged.
  - `PrivacyReceiptSheet` (`apps/raven/.../PrivacyReceiptSheet.kt`) renders colored chips for each `HiddenItem` (e.g., `"1 2FA code hidden"`, `"1 bank alert hidden"`) beside the existing wire-payload viewer.

### 2.2 Quarantined reader (`QuarantinedReader` / Q-LLM in `crow-agent`)

Follows DeepMind's CaMeL separation between the **privileged planner (P-LLM)** (the raven's main `AgentRunner` loop with tools and memory) and a **quarantined reader (Q-LLM)** that inspects untrusted text and extracts strictly bounded, non-instruction facts:

- **Hard isolation invariants:**
  1. **Zero tools:** The Q-LLM `ModelRequest` always sends `tools = emptyList()`.
  2. **Zero context/memory/vault:** The Q-LLM sees **only** a fixed system instruction + the single caller-supplied untrusted data payload (already passed through `SensitiveContentFilter`). It never sees `USER.md`, `SOUL.md`, `memory/INDEX.md`, conversation history, or vault handles.
  3. **Bounded-type schema enforcement (`QuarantinedSchema<T>`):** `QuarantinedReader` validates the model's JSON output through `crow-schema` and **rejects at construction time** any output schema containing an unbounded `String` leaf. Allowed leaf types are strictly:
     - `Boolean`
     - Closed `Enum` (fixed compile-time set of labels)
     - Bounded `Int` / `Double` (explicit `min..max`)
     - `FiniteId` (`Schemas.oneOf(callerSuppliedIds)` — e.g., valid notification IDs from the current batch; the Q-LLM cannot synthesize arbitrary strings)
     - Flat objects and bounded-length lists composed exclusively of the above leaves.
  4. **Provenance rule:** Because every bit of a `QuarantinedSchema<T>` output comes from a closed, finite domain that cannot encode free-form prompt-injection instructions, `QuarantinedReader.extract(...)` returns `Provenance.Trusted` to the P-LLM. Any extraction needing free-form text (summaries, quotes, sender-written strings) is **forbidden** from `QuarantinedReader` and must stay `Provenance.Untrusted` via normal tools (`read_notification`).
  5. **Privacy receipts:** Every Q-LLM call emits a real `PrivacyReceipt` (exact wire bytes via `ModelProvider.formatWirePayload`, including `hiddenItems` from the filtered payload) into the calling raven's `events.wal` via `AgentHost.recordReceipt` (or runner callback), so nothing leaves the phone invisibly.
  6. **Model choice (smallest surface):** Reuses the calling raven's configured `ModelProvider` and `model` (no separate "Q-LLM model" setting in R8).
  7. **Failure handling:** If the Q-LLM returns invalid JSON or violates the schema, retries once with `ParseResult.Failure.formatErrors()`; on second failure returns a `Provenance.Trusted` error (`"Triage output could not be validated"`) without leaking any untrusted text.

## 3. Notification read and reply

Builds on `crow-system`'s `Permissions` (`crow-system/src/main/kotlin/crow/system/Permissions.kt`), `AgentRunner` (`crow-agent/src/main/kotlin/crow/agent/AgentRunner.kt`), `BiometricApprovalGate` (`crow-agent-android/src/main/kotlin/crow/agent/android/BiometricApprovalGate.kt`), and `SensitiveContentFilter` / `QuarantinedReader` (§2).

### 3.1 `NotificationListenerService` placement & manifest

- **Lives in `crow-system` (`CrowNotificationListenerService`):**
  - Extends `android.service.notification.NotificationListenerService`, bound by Android only when the user enables Raven in Settings → Notification access (`Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS`).
  - **Opt-in manifest (`crow.jsonc`):** Declared via `"android": { "system": { "notificationListener": true } }`. `CrowSystemManifestContributor` emits `<service android:name="crow.system.CrowNotificationListenerService" android:exported="true" android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE">` with `<intent-filter><action android:name="android.service.notification.NotificationListenerService" /></intent-filter>` (plus `android:label` from the app label). Zero footprint for Crow apps that don't opt in.
  - **Shared reactive signal with `Permissions`:** `SpecialAccess.NotificationListener` shares one `NotificationListenerAllowedSource` signal with `ProcessHost.notificationListener.connected` (checking both `NotificationManager.isNotificationListenerAccessGranted(component)` on API 27+ / `Settings.Secure` `"enabled_notification_listeners"` on API 26 and live service connection state), matching how `SpecialAccess.Notifications` and `SpecialAccess.ExactAlarms` work in `Permissions.kt`.

### 3.2 Default off, two gates, and per-app allow list

A raven can read notifications **only** when three independent gates all pass:

1. **OS Special Access (Phone Pool):** `SpecialAccess.NotificationListener` is granted in Android Settings (`Capability.NotificationListener in PhonePoolState`).
2. **Per-app allow list (default EMPTY — zero apps allowed):** Stored atomically in `files/raven/notification_apps.json` (`NotificationAllowListStore`). Turning on Android's Notification Access alone exposes **nothing**; the user explicitly ticks which installed apps Raven may observe (for example WhatsApp, Gmail, Messages) in Settings → Safety & permissions → **Notification access**.
   - **Hard-excluded packages (cannot be allow-listed):** Raven's own package (`context.packageName`, prevents self-feedback loops), `android`, `com.android.systemui`, `com.android.settings`, `com.android.phone`, `com.android.server.telecom`, and lock-screen/biometric/keychain packages.
   - **Lock-screen privacy:** While `KeyguardManager.isDeviceLocked` is `true`, notifications flagged `Notification.VISIBILITY_SECRET` are ignored completely.
3. **Per-raven scope:** `Capability.NotificationListener` in `ScopeStore`. **Default in both Simple and Strict mode: `Ask`** (even for the Primary raven), so no raven reads notifications silently until the person explicitly grants it.

### 3.3 Fields, retention, and provenance

- **Captured record (`CapturedNotification` in `crow-agent`):**
  - `id: String` — opaque monotonic handle (`"n_42"`), mapped internally in `AndroidNotificationStore` to the live `StatusBarNotification.key` (never exposes raw OS keys or user IDs to the model).
  - `packageName: String` and `appLabel: String` (resolved from `PackageManager` for allow-listed apps).
  - `postedAtMillis: Long`, `category: String?` (Android `Notification.category`: `msg`, `email`, `event`, etc.), `canReply: Boolean` (true iff the live `StatusBarNotification` currently exposes an action with `RemoteInput`).
  - `title: String` (`EXTRA_CONVERSATION_TITLE` or `EXTRA_TITLE`, capped at 200 chars), `text: String` (`EXTRA_BIG_TEXT` fallback `EXTRA_TEXT`, capped at 4 KB), `messages: List<NotificationMessageLine>` (up to 5 recent lines from `EXTRA_MESSAGES` `MessagingStyle` bundle, each `{ sender, text, timestampMillis }`).
  - **Excluded:** ongoing/foreground-service notifications (`FLAG_ONGOING_EVENT` / `FLAG_FOREGROUND_SERVICE`) are skipped; `PendingIntent`s, raw `Bundle` extras, and `Bitmap` icons/pictures are never stored or exposed.
  - **Redaction before persistence:** `SensitiveContentFilter` (§2.1) runs on `title`, `text`, and every `messages[i].text` **before** writing to the retention buffer.
- **Retention (`noBackupFilesDir/crow-notifications/recent.json`):**
  - Bounded ring buffer: **max 100 notifications**, **24-hour TTL**, **4 KB text cap per entry**, written atomically on `Dispatchers.IO`.
  - Lives under `noBackupFilesDir` (excluded from cloud backup and device transfer).
  - Removing an app from the allow-list, revoking `SpecialAccess.NotificationListener`, or tapping `"Clear recent notifications"` immediately wipes matching entries from memory and disk.
- **Pull-first model in R8 (no uncontrolled background push):**
  - In R8, notifications are **queried on demand** (when the person asks "anything urgent while I was in the meeting?", or when a scheduled timer like the morning brief wakes the raven). This avoids burning cloud tokens on every incoming group-chat message. (Live push-to-inbox routing is listed as Open Question 1 in §13.)

### 3.4 Tools, Q-LLM triage, and `RemoteInput` reply

Four tools in `NotificationTools` (`crow-agent`, pure JVM over `NotificationBackend`), all declaring `requiredCapabilities = setOf(Capability.NotificationListener)` and `VaultConsumerMode.Forbidden`:

| Tool | Parameters | Risk / Replay / Always-Ask | Output & Provenance |
|---|---|---|---|
| `list_notifications` | `app?: String`, `since_minutes?: Int`, `limit?: Int = 20` | `ReadOnly`, `AtLeastOnce`, scope-gated | Returns **metadata only**: `id`, `packageName`, `appLabel`, `postedAtMillis`, `category`, `canReply`. **Omits `title`, `text`, and `messages`** so attacker-controlled sender names/subjects cannot taint the run! Returns `Provenance.Trusted`. |
| `triage_notifications` | `ids?: List<String>` (max 20, defaults to latest unread) | `ReadOnly`, `AtLeastOnce`, scope-gated | Runs `QuarantinedReader` (§2.2) over the filtered notifications using a closed `QuarantinedSchema`: per item `{ id: FiniteId(ids), category: NotificationCategory, urgency: NotificationUrgency, needsReply: Boolean }` (`NotificationCategory { Personal, Work, Delivery, Calendar, Security, Promo, Other }`, `NotificationUrgency { Ignore, Digest, Urgent }`). Returns **`Provenance.Trusted`** — the P-LLM can identify urgent messages without becoming tainted! |
| `read_notification` | `id: String` | `SideEffect` (with `AtLeastOnce` override — clean Allowed = zero prompt; tainted = asks before exposing another app's messages to the model), scope-gated | Returns `id`, `appLabel`, `postedAtMillis`, `canReply`, redacted `title`, redacted `text`, and redacted `messages`. Returns **`Provenance.Untrusted`** with `source = "notification:<packageName>"` (`TaintSources.notification(pkg)`). |
| `reply_notification` | `id: String`, `text: String` | `SideEffect`, `AtMostOnce`, **`AlwaysAskCategory.ActingAsPerson`**, **`requiresBiometrics = true`** | **Always pauses for in-app approval + biometric/screen-lock confirmation (`Once` only — never `For this task`, never `Always`).** Approval card displays target app, sender/title, exact reply text, and taint sources. Executes via `CrowNotificationListenerService` `RemoteInput.addResultsToIntent` + `actionIntent.send()`. If notification expired or was dismissed before confirmation, fails safely without sending (`"Notification is no longer active; reply was not sent"`). Returns `Provenance.Trusted`. |

## 4. The assistant role and screen context

*(In progress — `ROLE_ASSISTANT` / `VoiceInteractionService`, long-press power/home flow, `AssistStructure` vs screenshot scope and tainting.)*

## 5. Intent tools

*(In progress — alarms, timers, calendar insert, email/share, dial vs call, maps, open app, settings pages; capabilities, scopes, always-ask + biometrics, result handling.)*

## 6. Runtime-permission tools and phone-pool grant flow

*(In progress — location, contacts, calendar read vs write split; `Permissions.openAppSettings()`, approval-card Grant button, and Phone Pool chips.)*

## 7. Raven-to-raven inbox messaging

*(In progress — placement decision, `send_to_raven` tool vs deferral, untrusted cross-raven boundary, loop/depth caps.)*

## 8. Threat model and concrete attack walk-throughs

*(In progress — prompt injection via notifications, calendar/contact fields, screen text, and cross-raven relays; exfiltration paths; step-by-step walk-throughs showing exact harness enforcement.)*

## 9. Testing and real-phone verification (including MIUI quirks)

*(In progress — pure-JVM fake/property/injection tests, Robolectric SDK matrix, real-phone verification scripts, and MIUI notification-listener/assistant/background quirks.)*

## 10. Slices

*(In progress — review-sized slices R8a1, R8a2, ... separating core modules from `apps/raven`, with dependencies and done-criteria.)*

## 11. Core gaps (by slice)

*(In progress — exact Kotlin types, method signatures, and `crow.jsonc` manifest additions.)*

## 12. Out of scope (waits for R9+)

*(In progress — deferred capabilities, screenshot OCR, accessibility automation, browser, gen-UI.)*

## 13. Open questions for the founder

*(In progress — concise decisions with recommendations.)*
