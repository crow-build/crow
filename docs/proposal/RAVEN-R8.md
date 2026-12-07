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

Builds on `crow-system` (`Permissions`, `CrowAuthActivity`), `crow-codegen` (`CrowSystemManifestContributor`), `SensitiveContentFilter` (§2.1), and Raven's `raven://` deep-link routing (`apps/raven/src/main/kotlin/crow/raven/notify/RavenDeepLinks.kt`).

### 4.1 Role registration & services (`crow-system`)

- **Opt-in manifest (`crow.jsonc`):** Enabled via `"android": { "system": { "assistant": true } }`. `CrowSystemManifestContributor` emits:
  1. `crow.system.CrowVoiceInteractionService` (`android:exported="true"`, `android:permission="android.permission.BIND_VOICE_INTERACTION"`, `<intent-filter><action android:name="android.service.voice.VoiceInteractionService"/></intent-filter>`, `<meta-data android:name="android.voice_interaction" android:resource="@xml/crow_voice_interaction"/>`).
  2. `crow.system.CrowVoiceInteractionSessionService` (`android:exported="false"`, `android:permission="android.permission.BIND_VOICE_INTERACTION"`).
  3. An `android.intent.action.ASSIST` (`CATEGORY_DEFAULT`) `<intent-filter>` on the app's generated launcher `Activity` for devices/shortcuts that invoke `ACTION_ASSIST` directly.
- **`crow-system/src/main/res/xml/crow_voice_interaction.xml`:**
  - Sets `android:sessionService="crow.system.CrowVoiceInteractionSessionService"`, `android:supportsAssist="true"`, `android:supportsLaunchVoiceAssistFromKeyguard="false"`.
  - Disabling keyguard launch (`false`) prevents exposing screen context or triggering ravens from a locked device.
- **Role detection & request (`SpecialAccess.AssistantRole` in `crow-system`):**
  - **API 29+:** `RoleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)`. Request launches `RoleManager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)` through `CrowAuthActivity` (returning to Raven when closed), falling back to `Settings.ACTION_VOICE_INPUT_SETTINGS` if the OEM blocks or omits the role dialog.
  - **API 26–28:** Reads `Settings.Secure.getString(contentResolver, "assistant")` against `ComponentName(packageName, CrowVoiceInteractionService::class.java.name)`; `openSettings` opens `Settings.ACTION_VOICE_INPUT_SETTINGS`.
  - Refreshes automatically on foreground return (`AndroidPermissions.refreshAll()`).

### 4.2 Invocation flow (long-press power / corner swipe / home hold)

1. The person holds power (or swipes from bottom corner / holds home). Android calls `CrowVoiceInteractionSession.onShow` → `onHandleAssist(AssistState)` (API 29+) or `onHandleAssist(Bundle?, AssistStructure?, AssistContent?)` (API 26–28).
2. **`CrowVoiceInteractionSession` immediately hands off to Raven's own Activity** via `raven://assistant?token=<uuid>` (with `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_SINGLE_TOP`) and calls `hide()` / `finish()` on the system session.
   - **Why hand off to Raven's Activity instead of rendering inside `VoiceInteractionSession`:** Maintaining a second UI window inside `VoiceInteractionSession` would duplicate `CrowActivity`'s insets, IME animation, biometric prompt host, and Liquid Glass surfaces. Handing off opens the **Primary raven** directly with full composer, markdown, approval cards, and biometric prompts.
3. Inside `ConversationScreen`, Raven switches to the **Primary raven** and focuses the composer.

### 4.3 Screen context: `AssistStructure` in R8, screenshots deferred to R9+

- **In R8: structured text (`AssistStructure` + `AssistContent`), default OFF.**
  - Controlled by `Capability.ScreenContext` (`PhonePoolState` requires `SpecialAccess.AssistantRole` + user toggle `"Include screen text when invoked"` in Settings → Safety & permissions → **Assistant**, default **OFF**; per-raven scope on Primary defaults to `Ask` / `Allowed` once enabled).
  - **Extraction (`AssistStructureExtractor` in `crow-system`, bounded and deterministic):**
    - Walks `AssistStructure.WindowNode` → `ViewNode` breadth-first, keeping only visible nodes (`visibility == View.VISIBLE`) with non-blank `text` or `contentDescription`.
    - **Automatic password & secure-window exclusion:** Android itself blanks `FLAG_SECURE` windows (banking apps, password managers, Raven's Vault) before delivering `AssistStructure`. In addition, `AssistStructureExtractor` **unconditionally skips** any `ViewNode` whose `inputType` carries `TYPE_TEXT_VARIATION_PASSWORD`, `TYPE_TEXT_VARIATION_VISIBLE_PASSWORD`, `TYPE_TEXT_VARIATION_WEB_PASSWORD`, or `TYPE_NUMBER_VARIATION_PASSWORD`, or whose `autofillHints` include `"password"` / `"creditCardNumber"` / `"creditCardSecurityCode"`.
    - Captures `packageName` (from `WindowNode` / `AssistContent`), optional `webUri` (stripped of query/fragment credentials if any), and flattened visible text capped at **16 KB** (max 200 nodes).
    - Runs `SensitiveContentFilter` (§2.1) over the extracted text **immediately** inside `AndroidAssistantRelay`.
  - **Ephemeral in-memory buffer + explicit person attachment:**
    - `AndroidAssistantRelay` holds the redacted `ScreenSnapshot` **only in memory** under a random single-use token (60-second TTL, max 1 entry, zero disk write until the person sends).
    - Above the Primary raven's composer, Raven shows a dismissible attachment tag: **`Screen · <AppName> [×]`** (using `LensRadius.xs` per the Lens shape standard, matching `TimerWakePill`). Tapping `×` discards the buffer immediately so the prompt runs clean (`Provenance.Trusted`).
    - When the person taps Send with the tag still attached, `RavenReplies` enqueues `InboxEvent.ExternalEvent(id = "screen:$token", source = "screen:<packageName>", text = snapshot.formattedText, provenance = Provenance.Untrusted)` **paired with** the person's `InboxEvent.UserMessage(Trusted)` in the same run.
    - **Taint guarantee:** Every byte from `AssistStructure` enters strictly as **`Provenance.Untrusted`** with `source = "screen:<packageName>"` (`TaintSources.screen(pkg)`). Asking "summarize this page" completes smoothly with no approval; any hidden prompt injection on that screen trying to write files, set timers, reply to notifications, launch intents, or read contacts/location/calendar is stopped behind an approval card citing `"It read screen text from <AppName>"`.
- **Deferred to R9+: `onHandleScreenshot(Bitmap?)`.**
  - `CrowVoiceInteractionSession.onHandleScreenshot(screenshot: Bitmap?)` discards the bitmap immediately in R8 (never stored, never sent).
  - **Why deferred:** Sending a raw screenshot bitmap to a cloud vision model without on-device OCR redaction (`RAVEN-R7.md` §10) would bypass `SensitiveContentFilter` and transmit visible 2FA codes, balances, and passwords directly to the provider. Vision + ML Kit OCR redaction belong together in R9+.

## 5. Intent tools

Intent tools (`IntentTools` in `crow-agent`, backed by `AndroidIntentExecutor` in `crow-agent-android`) give ravens hands into standard Android apps with **zero dangerous runtime permissions** and Play-safe visibility.

### 5.1 Tool catalog & safety classification

All intent tools declare:
- `requiredCapabilities = setOf(Capability.Intents)` (`Capability.Intents` joins `PhonePoolState.NO_OS_GATE` because Android intents need no runtime grant; per-raven scope in `ScopeStore` defaults to `Ask` in Strict mode and `Ask` for specialists / `Allowed` for Primary in Simple mode).
- `ToolRisk.SideEffect` (never `ReadOnly` — every intent sends model-chosen text/targets to another app, so a tainted run **always** pauses for `Once` approval!).
- `ToolReplayPolicy.AtMostOnce` (never re-launch an app/dialer/share sheet twice after a crash).
- `VaultConsumerMode.Forbidden` (vault placeholders are rejected before approval or execution).

| Tool | Android Intent | Always-Ask / Biometrics | Arguments & Validation | Result returned (`Provenance.Trusted`) |
|---|---|---|---|---|
| `set_alarm` | `AlarmClock.ACTION_SET_ALARM` (`EXTRA_SKIP_UI = false`) | Scope-gated (`Intents`); asks when tainted or backgrounded | `hour: 0..23`, `minute: 0..59`, `label?: String` (≤100), `days?: List<DayOfWeek>`. Uses normal permission `com.android.alarm.permission.SET_ALARM`. `EXTRA_SKIP_UI = false` so Clock opens for visual confirmation. | `"Opened Clock to set alarm for HH:MM."` |
| `set_countdown` | `AlarmClock.ACTION_SET_TIMER` (`EXTRA_SKIP_UI = false`) | Scope-gated (`Intents`); asks when tainted or backgrounded | `seconds: 1..86400`, `label?: String` (≤100). Named `set_countdown` (not `set_timer`) so models never confuse OS Clock countdowns with Raven's durable wake-up `TimerTools.set_timer`. | `"Opened Clock countdown for <duration>."` |
| `insert_calendar_event` | `Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)` | Scope-gated (`Intents`); asks when tainted or backgrounded | `title` (non-blank, ≤150), `start_iso`, `end_iso`, `all_day = false`, `location?`, `description?` (≤2000). **No `WRITE_CALENDAR` needed** — opens native Calendar editor draft so the person picks the account and taps Save. | `"Opened calendar event draft '<title>'."` |
| `compose_email` | `Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))` | **`AlwaysAskCategory.ActingAsPerson`**, `requiresBiometrics = false` | `to: List<String>` (valid email syntax, no CR/LF/header injection, max 10), `subject` (≤200), `body` (≤8000). Opens email composer draft; person still taps Send in their mail app. | `"Opened email draft to <count> recipient(s)."` |
| `share_text` | `Intent.createChooser(Intent(ACTION_SEND).setType("text/plain"), ...)` | **`AlwaysAskCategory.ActingAsPerson`**, `requiresBiometrics = false` | `text` (non-blank, ≤8000), `subject?` (≤200). Always pauses in Raven before opening Android Sharesheet so a model can never push unapproved text into the share sheet. | `"Opened Android share sheet."` |
| `dial_number` | `Intent(Intent.ACTION_DIAL, Uri.parse("tel:..."))` | **`AlwaysAskCategory.ActingAsPerson`**, `requiresBiometrics = false` | `number: String` matching `^[0-9+\-(). ]{3,25}$`. **Rejects `*` and `#`** (blocks USSD/MMI secret code injection like `*#*#` or call-forwarding codes). Opens dialer pre-filled; person presses Call. | `"Opened dialer for <number>."` |
| `open_maps` | `Intent(Intent.ACTION_VIEW, Uri.parse("geo:..."))` | Scope-gated (`Intents`); asks when tainted or backgrounded | Either `query: String` (URL-encoded into `geo:0,0?q=...`) or `latitude`/`longitude` (`-90..90`, `-180..180`) with optional `label`. Standard RFC 5870 `geo:` URI works with any installed maps app. | `"Opened maps for <query/coords>."` |
| `open_app` | `PackageManager.getLaunchIntentForPackage(pkg)` | Scope-gated (`Intents`); asks when tainted or backgrounded | `package_name` or `app_name` resolved strictly against launchable `MAIN`/`LAUNCHER` apps (via Play-safe `<queries><intent><action MAIN/><category LAUNCHER/></intent></queries>` — **never** `QUERY_ALL_PACKAGES`). Blocks launching Raven itself; fails with `ToolArgumentException` listing close matches if ambiguous. | `"Opened <appLabel>."` |
| `open_settings` | Closed `SettingsPage` enum → fixed `Settings.ACTION_*` constant | Scope-gated (`Intents`); asks when tainted or backgrounded | Closed enum only: `Wifi`, `Bluetooth`, `Display`, `Sound`, `Battery`, `Notifications`, `AppInfo`, `Location`, `Date`, `Accessibility`, `Security`. **Never accepts raw intent action strings or arbitrary URIs** (prevents intent-redirection attacks). | `"Opened <page> settings."` |

- **Dial vs Call decision:** R8 ships **`dial_number` (`ACTION_DIAL`) only** and intentionally **omits `call_phone` (`ACTION_CALL` / `CALL_PHONE`)**. Pre-filling the dialer needs zero dangerous permissions, is Play-safe, and guarantees neither a hallucination nor a prompt injection can silently dial emergency or premium-rate numbers.
- **Why draft handoffs (`compose_email`, `share_text`, `dial_number`) set `AlwaysAskCategory.ActingAsPerson` with `requiresBiometrics = false`:** Every outbound handoff toward another person pauses for explicit `Once` approval in Raven (never `For this task` or `Always`), while biometrics stay reserved for actions that execute *directly* without a second OS confirmation screen (`reply_notification`, vault reveals, payments/credentials).
- **Android 10+ Background Activity Launch (BAL) handling:**
  - Android blocks `startActivity` from background services/workers.
  - Every `IntentTools` tool checks `isForeground()` in `callSafety(args)`: if Raven is currently backgrounded (`!process.isForeground.peek()`), `callSafety` escalates to `AlwaysAsk` so the run pauses and posts a `Review` notification. Tapping `Review` brings Raven to the foreground, and tapping `Allow` executes `startActivity` immediately from the foreground Activity!
  - If `startActivity` throws `ActivityNotFoundException` or `SecurityException` (for example, no email or maps app installed), `AndroidIntentExecutor` catches it and returns a `Provenance.Trusted` error naming only the requested capability (`"No app is installed to handle maps links"` — never echoing raw external exception messages).

## 6. Runtime-permission tools and phone-pool grant flow

R7 built `PhonePoolState`, `ApprovalKind.PhonePoolMissing`, and `AgentRunner` Precedence #3 (`RAVEN-R7.md` §2, Review decision 1) and explicitly deferred the OS-backed runtime-permission tools, `Permissions.openAppSettings()`, the approval-card Grant button, and the Phone Pool chips to R8.

### 6.1 Which runtime-permission tools are in R8 (and the read vs write split)

| Capability | Android Permission(s) in `apps/raven/crow.jsonc` | Tool(s) in `DeviceDataTools` (`crow-agent`) | Read vs Write split | Risk, Replay & Provenance |
|---|---|---|---|---|
| **`Capability.Location`** | `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION` (**foreground only — NO `ACCESS_BACKGROUND_LOCATION`**) | `get_location(precision: "approximate" \| "precise" = "approximate")` | **Read-only** | `ToolRisk.SideEffect` + `replayPolicy = AtLeastOnce` (clean Allowed = zero prompt; **tainted run pauses before sending GPS coordinates to the cloud model!**). Output: `{ latitude, longitude, accuracyMeters, ageSeconds, provider }` (`Provenance.Trusted`, rounded to 3 decimal places for `approximate`). Uses platform `LocationManager.getCurrentLocation` (API 30+) / `requestSingleUpdate` fallback (API 26–29) with 10 s timeout and zero Play Services dependency. Background runs fail cleanly (`"Location is only available while Raven is open"`). |
| **`Capability.Contacts`** | `READ_CONTACTS` only (**NO `WRITE_CONTACTS`**) | `search_contacts(query: String, limit: Int = 10)` | **Read-only** (writing contacts is deferred; avoids silent address-book corruption) | `ToolRisk.SideEffect` + `replayPolicy = AtLeastOnce` (tainted run pauses before reading contacts!). Queries `ContactsContract.CommonDataKinds.Phone` + `Email` + `Organization` on `Dispatchers.IO`, capped at 20 results. Output runs through `SensitiveContentFilter` and returns **`Provenance.Untrusted`** (`source = "contacts"`) because synced contact fields/notes can carry untrusted third-party text. |
| **`Capability.Calendar`** | `READ_CALENDAR` only (**NO `WRITE_CALENDAR`**) | `list_calendar_events(from_iso: String, to_iso: String, limit: Int = 30)` | **Read via `READ_CALENDAR`; write via Intent handoff (`insert_calendar_event`, §5)** | `ToolRisk.SideEffect` + `replayPolicy = AtLeastOnce` (tainted run pauses before reading calendar!). Queries `CalendarContract.Instances.CONTENT_URI` on `Dispatchers.IO` so recurring events expand accurately; window capped at 90 days, description snippets capped at 500 chars. Output runs through `SensitiveContentFilter` and returns **`Provenance.Untrusted`** (`source = "calendar"`) — **critical defense against hostile third-party calendar invites!** |

- **`Capability.Camera` and `Capability.Photos` stay reserved for R9+:** No camera or photo-library permissions are added to `apps/raven/crow.jsonc` in R8 (`RAVEN-R7.md` §10).
- **Default per-raven scope for `Location`, `Contacts`, `Calendar`:** `Ask` in **both** Simple and Strict modes (even for Primary), so installing R8 never silently grants phone sensors to existing ravens.

### 6.2 `Permissions.openAppSettings()`, `AndroidPhonePool`, Grant button, and Phone Pool chips

1. **`Permissions.openAppSettings()` (`crow-system`):**
   - Added to `Permissions` interface (`crow-system/src/main/kotlin/crow/system/Permissions.kt`) and `FakePermissions`.
   - Launches `Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))` from the foreground Activity; returns `Boolean` (never throws).
2. **`AndroidPhonePool` (`crow-agent-android`):**
   - Derives a live `Read<PhonePoolState>` from `ProcessHost.permissions`:
     - Always in pool (`PhonePoolState.NO_OS_GATE`): `WorkspaceRead`, `WorkspaceWrite`, `WorkspaceShell`, `Timers`, `ImageGeneration`, `Vault`, **`Intents`**.
     - Runtime-permission capabilities:
       - `Capability.Location`: `status(ACCESS_COARSE_LOCATION) == Granted || status(ACCESS_FINE_LOCATION) == Granted` (with `get_location(precision = "precise")` gracefully falling back to coarse and reporting actual accuracy if the user picked Android 12+ "Approximate"!).
       - `Capability.Contacts`: `status(READ_CONTACTS) == Granted`.
       - `Capability.Calendar`: `status(READ_CALENDAR) == Granted`.
     - Special-access capabilities:
       - `Capability.NotificationListener`: `special(SpecialAccess.NotificationListener) == true`.
       - `Capability.ScreenContext`: `special(SpecialAccess.AssistantRole) == true && screenContextEnabled.value`.
   - Passed into `AgentHost(phonePool = { androidPhonePool.state.peek() })` so `AgentRunner` reads live OS grants before every tool call with zero disk cache.
3. **Approval-card Grant flow (`ApprovalCardBase` / Lens `ApprovalCard` / `ApprovalPrompt`):**
   - When `AgentRunner` pauses with `ApprovalKind.PhonePoolMissing(missingCapabilities)`:
     - `ApprovalCardBase` (`crow-agent-ui`) gains `onGrantOsPermission: (() -> Unit)? = null` and `grantOsPermissionLabel: String = "Grant permission"` (and `ApprovalActions.grantOsPermission`). When `kind == ApprovalKind.PhonePoolMissing` and `onGrantOsPermission != null`, the primary action renders `grantOsPermissionLabel` instead of `Approve` (and hides `grantDurations`).
     - In `RavenReplies` / `ApprovalPrompt`:
       - If the missing capability is a runtime permission with `status == PermissionStatus.Denied`: button reads **`Grant permission`** → calls `appHost.requestPermission(...)` (for `Location`, requests `arrayOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION)` via `appHost.requestPermissions(...)`).
       - If `status == PermissionStatus.PermanentlyDenied`: button reads **`Open App Settings`** → calls `process.permissions.openAppSettings()`.
       - If the missing capability is `NotificationListener` or `ScreenContext`: button reads **`Open Settings`** → calls `process.permissions.openSettings(SpecialAccess.NotificationListener / AssistantRole)`.
       - **Seamless resume:** An owner-scoped `effect` watches `androidPhonePool.state.value` while the card is pending: as soon as all `missingCapabilities` enter the phone pool:
         - If the raven's scope for that capability is already `Allowed` and the run is clean (not tainted / not always-ask), Raven automatically enqueues `ApprovalDecision(approved = true, grantDuration = GrantDuration.Once)` and resumes the run with zero extra taps!
         - If the raven's scope is `Ask` or the run is tainted, the card stays visible and immediately switches to the normal `ScopeGrant` (`Once`/`For this task`/`Always`) or tainted `Once` confirmation so the person explicitly grants the raven too.
4. **Phone Pool bar on `PermissionsMatrixScreen` ("Who can do what"):**
   - Top section above `SegmentedControl`: `"Phone permissions"` card with compact rounded chips (`LensRadius.sm`, 48 dp min touch target, full TalkBack state descriptions) for the five OS-backed R8 capabilities: `Notifications`, `Assistant`, `Location`, `Contacts`, `Calendar`.
   - Ungranted chip shows muted outline + `"Off"` → tapping triggers the OS permission dialog (or `openSettings` / `openAppSettings` if `PermanentlyDenied`).
   - Granted chip shows accent tint + `"On"` → tapping opens `process.permissions.openAppSettings()` (or the special-access Settings page) so the person can inspect or revoke at the OS level.
   - Turning ON a raven's switch for an OS-backed capability that is not yet in the pool immediately prompts the OS grant and keeps the switch synced to the outcome (`RAVEN-R7.md` §3).

## 7. Raven-to-raven inbox messaging

**Decision: include a tight, strictly bounded `send_to_raven` tool in R8 as the final independent slice (`R8f`).**

- **Why R8 (not deferred to R9+):**
  1. Every underlying primitive is already shipped: `InboxEvent.ExternalEvent` (`AgentInbox.kt:65`), `AgentHost.enqueue` (`AgentHost.kt:275`), `TaintSources.PREFIX_RAVEN` (`AgentSafety.kt:64`), and `AgentPrompt.compose(..., others)` (`AgentPrompt.kt:56-59`).
  2. `RAVEN.md` §3 defines the primary raven as the front door that routes specialist work ("Ravens talk by sending events to each other's inboxes"). Once R8 adds notifications, calendar, contacts, and intents, routing work between a read-broadly Primary and narrow specialists becomes genuinely useful for the first time.
  3. Placing it in its own final slice (`R8f`) keeps R8a–R8e completely unblocked and lets Claude review or defer `R8f` independently.
- **Tool (`InterAgentTools` in `crow-agent`, pure JVM):**
  - `send_to_raven(to_raven_id: String, message: String)`
  - `ToolRisk.SideEffect`, `ToolReplayPolicy.AtMostOnce`, `VaultConsumerMode.Forbidden`, `requiredCapabilities = emptySet()` (no new capability knob — smallest surface; governed by taint gating + hard relay invariants below).
  - Validates `to_raven_id` exists in `AgentDirectory` and `to_raven_id != currentAgentId` (self-send rejected via `ToolArgumentException`); caps `message` at 4,000 chars.
- **Zero-privilege-escalation & anti-loop invariants (enforced in `crow-agent`):**
  1. **Cross-raven messages are ALWAYS `Provenance.Untrusted`:** `InboxEvent.ExternalEvent(id = "raven:${context.idempotencyKey}", source = "raven:$senderAgentId", text = filteredMessage, provenance = Provenance.Untrusted, hopCount = currentHopCount + 1)`. Even if the sender raven was clean, the receiving raven treats the message as untrusted (`RAVEN-R7.md` §4), so a low-privilege raven can **never** escalate into a higher-privilege raven's silent side effects!
  2. **Hard hop cap (`MAX_HOPS = 2`) & per-run cap (`MAX_SENDS_PER_RUN = 3`):** `InboxEvent.ExternalEvent` gains backward-compatible `hopCount: Int = 0` (default 0 for non-raven external events). When a run absorbs an event with `hopCount >= 2` (chain A → B → C), `send_to_raven` is refused synchronously (`"Cross-raven hop limit (2) reached; reply to the person instead"`) so two ravens can **never** enter an infinite ping-pong loop burning cloud tokens!
  3. **Tainted sender asks before relaying:** Because `send_to_raven` is `ToolRisk.SideEffect`, a raven tainted by a notification, screen text, or calendar invite **must pause for person approval** before sending a message to another raven — blocking covert multi-agent prompt-injection relays!
  4. **Sensitive-input filter runs on `message` before delivery:** Prevents forwarding leaked 2FA codes or credentials across ravens.
- **Visibility in Raven UI:**
  - Sender's conversation records `send_to_raven` as a normal `ReplyStep` (`"Messaged <TargetName>"`) and in `ActivityLogScreen`.
  - Receiver's woken reply stores `senderLabel` (parallel to R6c's `timerLabel` field 16 → message field 17) and displays a compact `"From <SenderName>"` tag (`LensRadius.xs`, matching `TimerWakePill`). Receiver replies asynchronously in its own conversation and notifies via `AgentOutbox` (proactive, obeying its own daily budget, pacing, DND, and quiet hours).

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
