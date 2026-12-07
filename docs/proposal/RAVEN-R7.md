# Raven R7: Safety

Status: design proposal, 2026-12-07. Covers [RAVEN.md](RAVEN.md) slice R7 ("Safety": phone pool and per-raven scopes, "Who can do what", remaining provenance rules and sensitive-input filtering, always-ask with biometrics, the Keystore-backed vault, and privacy receipts). Builds on `crow-agent`'s R5c provenance/taint engine ([RAVEN-R5C.md](RAVEN-R5C.md)), R6's `AgentHost` and `AgentNotifier` ([RAVEN-R6.md](RAVEN-R6.md)), `crow-store`'s `SecretStore`, and `crow-system`'s `Permissions` ([SYSTEM.md](SYSTEM.md)).

## 1. Ownership, layering, and threading

**Decision: zero new modules; every safety primitive stays pure JVM in `crow-agent`, Android OS/Keystore/Biometric bindings live in `crow-system`, `crow-store`, and `crow-agent-android`, unstyled approval UI lives in `crow-agent-ui`, Lens styling in `crow-lens-agent`, and screens/policy wiring in `apps/raven`.**

- **Why no new module:** `crow-agent` is already pure JVM (`checkCorePurity` in `build.gradle.kts`), `crow-store` already hosts `AndroidKeyStore` AES-256-GCM encryption (`crow-store/src/main/kotlin/crow/store/AndroidSecretStore.kt`), `crow-system` already owns process-scoped platform capabilities on `ProcessHost` (`Permissions`, `Notifications`, `PowerState` in `crow-system`), and `crow-agent-android` already bridges `crow-agent` to `ProcessHost` (`AgentHost`, `AgentNotifier`). Splitting biometrics or vault storage into new modules would add publication/BOM overhead with no separate consumer.
- **Layer boundaries:**
  - **`crow-agent` (pure JVM, zero `android.*`):** Capability taxonomy (`Capability`, `GrantDuration`, `ScopeMode`, `CapabilityGrantState`, `ScopeStore`), live scope resolution in `AgentRunner`, `AlwaysAskCategory`, `ApprovalKind`, `ApprovalGrantToken` verification, `SensitiveContentFilter`, `taintSources` propagation, vault item/policy/binding/audit models (`VaultStore`, `VaultBoundaryResolver`, `VaultConsumerMode`, `EphemeralVaultLease`), and wire-parity `PrivacyReceipt` with `HiddenItem`. Tested fast on JVM with deterministic fakes and property/fuzz suites.
  - **`crow-system` (Android library, platform APIs only, zero AndroidX):** `ProcessHost.biometrics` (`Biometrics`, `BiometricAvailability`, `BiometricRequest`, `BiometricResult`, `FakeBiometrics`) and `Permissions.openAppSettings()`. General enough for any Crow app.
  - **`crow-store` (Android library):** `BiometricSecretStore` (per-tier `AndroidKeyStore` AES-256-GCM storage in `noBackupFilesDir`, supporting both standard non-auth keys and user-authentication-bound keys unlocked via `Cipher` `CryptoObject` or timed device-credential window, plus `InMemoryBiometricSecretStore` for JVM/Robolectric tests).
  - **`crow-agent-android` (Android library):** `AndroidPhonePool` (live intersection of `ProcessHost.permissions` and pluggable future R8/R9 capability sources), `AndroidVaultStore` (metadata + `BiometricSecretStore` + CRC32 `audit.wal`), `BiometricApprovalGate` (in-memory single-use `ApprovalGrantToken` + `EphemeralVaultLease`), and `AgentHost` read helpers (`readActivity`, `readReceipts`).
  - **`crow-agent-ui` & `crow-lens-agent`:** Unstyled `ApprovalCardBase` (`crow-agent-ui/src/main/kotlin/crow/agent/ui/ApprovalCard.kt`) and Lens `ApprovalCard` (`crow-lens-agent/src/main/kotlin/crow/lens/agent/ApprovalCard.kt`) extended with grant-duration choices, OS permission CTA, `AlwaysAskCategory` badge, and biometric-confirm state.
  - **`apps/raven`:** `RavenSafety` graph wiring, Simple/Strict setting, new-raven scope confirmation card, "Who can do what" matrix, Activity log screen, Vault CRUD screen (`SecureWindow`), `vault_copy_to_clipboard` tool, `PrivacyReceiptSheet`, and `crow.jsonc` backup exclusions.
- **Threading & durability:**
  - All disk I/O (`scopes.json`, `noBackupFilesDir/crow-vault/*`, `events.wal` scans for activity/receipts) runs strictly on `Dispatchers.IO`, never on `Dispatchers.Crow` (the UI thread).
  - `AgentHost` (`crow-agent-android/src/main/kotlin/crow/agent/android/AgentHost.kt`) already snapshots `AgentRuntimeConfig` on `scope`'s thread before entering `io`. For R7, `AgentRuntimeConfig` supplies thread-safe live providers (`scopeProvider`, `phonePoolSnapshot`, `vaultBoundary`, `approvalGate`, `sensitiveFilter`) rather than static run-start copies, so revoking a switch in "Who can do what" takes effect **before the very next tool call**, even mid-run.
  - `Biometrics.authenticate(...)` runs only from a foreground UI action on `Dispatchers.Crow`; Keystore decryption happens on `Dispatchers.IO` immediately with the authenticated `Cipher` (or within the timed credential window), populates an in-memory `EphemeralVaultLease`, and zeroes plaintext buffers after one use.
  - Deleting a raven (`deleteRaven` in `apps/raven/src/main/kotlin/crow/raven/RavenApp.kt`) revokes its capability scopes and removes its `agentId` from every vault item's `allowedAgents` before `AgentHost.forget` deletes its folder, so a future raven reusing the same slug never inherits prior scopes or vault access.

## 2. Phone pool and per-raven scopes

Builds on `AgentScope` (`crow-agent/src/main/kotlin/crow/agent/AgentSafety.kt`), `AgentRunner.processPendingToolCalls` (`crow-agent/src/main/kotlin/crow/agent/AgentRunner.kt`), `Permissions` (`crow-system/src/main/kotlin/crow/system/Permissions.kt`), and `AndroidAppHost.requestPermission` (`crow-ui/src/main/kotlin/crow/ui/node/CrowActivity.kt`).

- **Capability taxonomy (`crow-agent`):** A closed `Capability` enum keeps `crow-agent` free of Android permission strings while covering R7's real tools and reserving stable slots for R8/R9:
  - **Active in R7 (have registered tools or OS settings):** `WorkspaceRead` (`read`, `glob`, `grep`), `WorkspaceWrite` (`write`, `edit`), `WorkspaceShell` (`sh` — still `AlwaysAsk`), `Timers` (`set_timer`, `list_timers`, `cancel_timer`), `ExactAlarms` (`set_timer(exact = true)`), `ImageGeneration` (`generate_image`), `Notifications` (proactive alerts), `Vault` (item-scoped; requires both this capability and the item's `allowedAgents`).
  - **Reserved for R8/R9 (hidden in R7 UI until a tool registers for them):** `NotificationListener`, `ScreenContext`, `Intents`, `Browser`, `Location`, `Contacts`, `Calendar`, `Camera`, `Photos`.
  - Every `AgentTool<A>` declares `public val requiredCapabilities: Set<Capability>` (default empty for pure utility tools; `WorkspaceTools` declares `WorkspaceRead`/`WorkspaceWrite`/`WorkspaceShell`, `TimerTools` declares `Timers`, `SetTimerTool` dynamically adds `ExactAlarms` when `args.exact == true` via `callCapabilities(args)`, `ImageTool` declares `ImageGeneration`).
- **Phone pool (`PhonePoolState` in `crow-agent`, `AndroidPhonePool` in `crow-agent-android`):**
  - Android grants each OS permission **once, to the app** (`build.crow.raven`). `AndroidPhonePool` derives a reactive `Read<PhonePoolState>` live from `ProcessHost.permissions.status(...)`, `ProcessHost.permissions.special(...)`, and pluggable R8/R9 special-access sources. OS state is never duplicated to disk.
  - Capabilities with no OS gate (`WorkspaceRead`, `WorkspaceWrite`, `WorkspaceShell`, `Timers`, `ImageGeneration`, `Vault`) are in the phone pool by default (and may still be gated by missing API keys as `RavenReplies.makeImage` already checks).
  - Capabilities backed by Android (`Notifications` → `SpecialAccess.Notifications` / `POST_NOTIFICATIONS`; `ExactAlarms` → `SpecialAccess.ExactAlarms`; R8 runtime permissions → `PermissionStatus.Granted`) are in the phone pool iff Android currently grants them.
  - `apps/raven/crow.jsonc` adds **no** speculative R8 dangerous permissions in R7; `Notifications` (runtime on API 33+) and `ExactAlarms` (special access on API 31+) exercise both OS-backed pool paths on device, and Robolectric tests exercise arbitrary runtime permissions including `PermanentlyDenied` → `Permissions.openAppSettings()`.
- **Per-raven scopes (`ScopeStore` / `FileScopeStore` at `files/raven/scopes.json`, atomic temp+fsync+move):**
  - Each `(agentId, capability)` has one durable state:
    - `Allowed` (`GrantDuration.Always`): raven may borrow this capability whenever it is in the phone pool (subject to taint and `AlwaysAsk`).
    - `Ask` (unset / ask on use): tool stays visible to the model, and invoking it pauses with an in-app approval card offering `Once`, `For this task`, or `Always` (subject to the taint and `AlwaysAsk` restrictions below).
    - `Denied` (explicitly revoked): tool is omitted from `ModelRequest.tools` (`AgentToolRegistry.definitions`) and rejected immediately if invoked, with zero approval prompt.
  - **Task-scoped grants (`GrantDuration.ForThisTask`):** Persisted in the raven's own `events.wal` as `AgentEvent.CapabilityGranted(runId, capability, GrantDuration.ForThisTask, timestampMillis)` so a `kill -9` mid-run preserves the task grant and `RunFinished`/`RunStopped`/`RunFailed` expires it automatically. Never stored in `scopes.json`.
  - **One-shot grants (`GrantDuration.Once`):** Satisfied by `AgentEvent.ApprovalResolved(approved = true)` for that single `callId` only.
- **Simple mode (default) vs Strict mode (`ChatSettings.scopeMode`):**
  - **Simple mode:** New ravens start from a template (e.g. **Primary**: `WorkspaceRead`, `WorkspaceWrite`, `WorkspaceShell`, `Timers`, `ImageGeneration`, `Notifications` = `Allowed`, `Vault` = `Ask`; **General specialist**: `WorkspaceRead`, `WorkspaceWrite`, `Timers`, `ImageGeneration` = `Allowed`, `WorkspaceShell`/`Vault` = `Ask`; **Research / Notes**: `WorkspaceRead`, `WorkspaceWrite` = `Allowed`, rest `Ask`; **Blank**: all `Ask`) or a proposal emitted when the primary suggests creating a specialist.
  - **Strict mode:** Every new raven starts with **every capability set to `Ask`** (empty `Allowed` set; nothing runs silently until approved). Existing ravens keep their scopes when switching modes; the UI notes that Strict applies to new ravens and offers a one-tap `"Reset all specialists to Ask"`.
- **One-card scope confirmation on raven creation (`RavenEditorScreen.kt`):**
  - Tapping **Create raven** in `RavenEditorScreen` presents one confirmation card (sheet/dialog) summarizing the raven's proposed scope, e.g. `"Shopping raven will use: Workspace files · Timers · Images · Shell (always asks)"` (plus any selected vault items) with **`[Create]`** and **`[Edit scopes]`**. Editing toggles individual capabilities right on the card before saving `AgentDirectory.create` + `ScopeStore.setAgentScopes` together.
  - Existing ravens migrated from R5/R6 without an entry in `scopes.json` inherit the Simple Primary/Specialist defaults once, preserving existing R6 behavior with zero surprise breakage.
- **Mid-task asks (only for capabilities not yet in the pool or set to `Ask`):**
  - If a raven invokes a tool requiring `C` and `C` is **not in the phone pool**, `AgentRunner` pauses with `ApprovalKind.PhonePoolMissing(capability)` (never fails permanently). The in-app approval card explains that Android hasn't granted `C` to Raven yet and shows **`[Grant permission]`** (calls `AppHost.requestPermission` for runtime permissions, `process.permissions.openSettings(...)` for `SpecialAccess`, or `process.permissions.openAppSettings()` when `PermissionStatus.PermanentlyDenied`) and **`[Deny]`**. Once Android grants `C`, it enters the phone pool once for all ravens; the card immediately completes the approval (respecting `Once` / `For this task` / `Always` if the raven's own scope was `Ask`) and wakes the run.
  - **No `For this task` or `Always` when tainted or `AlwaysAsk`:** On a tainted run (`taintedNow == true`) or any `AlwaysAsk` tool, `AgentRunner` rejects `GrantDuration.ForThisTask` and `GrantDuration.Always` at the harness level (downgrading or refusing them) and the card hides those buttons — only **`Once`** and **`Deny`** exist.
- **Threat model:**
  - *Stops:* Over-privileged specialists exercising capabilities outside their role; silent execution in Strict mode; prompt-injection attempts to escalate a raven's permanent scope via `Always` approval fatigue; stale scope grants surviving revocation mid-run or across raven deletion/recreation.
  - *Does not stop:* Because Android permissions are app-UID-scoped, a bug or malicious native code inside the Raven process itself can call Android APIs directly regardless of logical raven scopes. A clean run with an `Always` grant acts without asking (bounded by `AlwaysAsk` and taint rules).

## 3. "Who can do what" and activity log

Reuses `AgentHost`, `ScopeStore` (§2), `VaultStore` (§6), and `FileAgentEventLog` (`crow-agent/src/main/kotlin/crow/agent/AgentLog.kt`).

- **Navigation (`RavenApp.kt`, `SettingsScreen.kt`, `RavenEditorScreen.kt`):**
  - New routes on `ChatRoute`: `ChatRoute.Permissions` ("Who can do what") and `ChatRoute.ActivityLog(ravenId: String? = null)`.
  - Entry points: Settings → **Safety & permissions** → **"Who can do what"** (also shows Simple/Strict mode and sensitive-input filter); and a **"Permissions & activity"** row in `RavenEditorScreen` jumping straight to that raven's section and filtered log.
- **"Who can do what" screen (`PermissionsMatrixScreen`):**
  - **Phone pool bar (top):** Compact status chips for OS-backed capabilities currently active in Raven (`Notifications`, `Exact alarms`, plus R8/R9 entries as they land). Tapping an ungranted chip triggers the OS permission dialog or Settings screen once for the app; revoking an OS permission links to Android App Info (`Permissions.openAppSettings()`).
  - **Ravens × Capabilities matrix:** Filter strip at top (`By raven` | per-capability pills such as `Files`, `Shell`, `Timers`, `Images`, `Vault`) so a phone screen answers both *"what can Shopping do?"* and *"who has Vault access?"* with 48 dp touch targets and full TalkBack labels (`"Allow Shopping to use Timers"`).
  - **Every switch revocable:** Each row renders an immediate `Switch`:
    - Turning OFF sets `(raven, capability)` to `Denied`, cancels any active `ForThisTask` grant for that raven immediately, and (for Vault items) removes `ravenId` from `item.policy.allowedAgents`.
    - Turning ON sets `(raven, capability)` to `Allowed`; if the capability is not yet in the phone pool, prompts the OS grant right away and keeps the switch synced to the actual result.
    - Capabilities in `AlwaysAskCategory` (`Shell`, high-value `Vault` items) display an `"Always asks"` badge beside the switch so the person knows ON means "may ask", never "runs silently".
  - **One tap to Activity log:** Every raven card header has an **"Activity"** action button (`ChatRoute.ActivityLog(raven.id)`), and the top bar has an **"Activity"** button for the combined cross-raven log (`ChatRoute.ActivityLog(null)`).
- **Activity log (`ActivityLogScreen`):**
  - Read on `Dispatchers.IO` via `AgentHost.readActivity(agentId: String?, limit: Int = 200)` merging durable entries from each raven's `events.wal` (`ToolCallRequested`, `ApprovalRequested`, `ApprovalResolved`, `ToolResult`, `CapabilityGranted`, `PrivacyReceiptRecorded`) and `noBackupFilesDir/crow-vault/audit.wal` (`VaultAuditEntry`), sorted newest first.
  - Filter pills: `All`, `Actions`, `Approvals`, `Vault`, `Receipts`.
  - Tapping a `PrivacyReceiptRecorded` or run row opens `PrivacyReceiptSheet` (§7) directly; tapping a `Vault` row highlights the item id, target domain/app, and outcome (`Substituted` / `Blocked` / `BiometricFailed`) with zero secret values.
- **Threat model:**
  - *Stops:* Forgotten permissions lingering on idle specialists; silent background actions escaping notice; un-revoked vault access after changing a raven's role.
  - *Does not stop:* An actor with physical access to an unlocked phone opening "Who can do what" to grant a non-biometric capability (high-value vault items and biometric `AlwaysAsk` tools still require biometrics when used).

## 4. Provenance and sensitive-input filtering

**Already built in R5c/R6 (reused unchanged, not reinvented):**
- Window-scoped request taint (`AgentRunner.kt:901-903`), assistant-reply percolation (`AgentEvent.AssistantMessage.tainted`, `AgentEvent.RunStopped.tainted`), and explicit reset via `AgentRunner.startFresh()` → `AgentEvent.ContextCleared` (`RAVEN-R5C.md` §§3.1–3.2).
- Per-file SHA-256 provenance (`FileTrust` in `crow-agent/src/main/kotlin/crow/agent/FileTrust.kt`), `AgentHome.trust`, `AgentDirectory.userTrust`, atomic `AgentDirectory.writeUser`, edit-laundering defense (`WorkspaceTools.kt:257-262`), name-taint in `glob` and `WorkspaceShell`, and tainted-timer propagation (`TimerTools.kt:121-122`, `InboxEvent.TimerFired.provenance`).
- Fail-closed defaults: `ToolExecutionResult.provenance = Provenance.Untrusted` (`AgentTools.kt:90`), `InboxEvent.ExternalEvent.provenance = Provenance.Untrusted` (`AgentInbox.kt:63`), non-`ToolArgumentException` errors = `Provenance.Untrusted` (`AgentTools.kt:268`).

**What R7 adds:**

1. **Untrusted source attribution (`taintSources`) for R7 and future R8/R9 inputs:**
   - Add optional `source: String? = null` (backward-compatible in `AgentJsonCodec`) to `AgentEvent.UserMessage`, `AgentEvent.SystemNote`, `AgentEvent.ToolResult`, and `ToolExecutionResult`, plus `taintSources: List<String> = emptyList()` (capped at 5 distinct labels) on `PendingApproval` and `AgentEvent.ApprovalRequested`.
   - Standard source labels: `"file:<relPath>"` (untrusted workspace file), `"file:USER.md"`, `"timer:<label>"`, and reserved R8/R9 formats `"notification:<packageName>"`, `"screen:<packageName>"`, `"web:<host>"`, `"raven:<senderId>"`.
   - **Cross-raven trust boundary (for R8):** Any inbox event originating from another raven carries `Provenance.Untrusted` (`source = "raven:<senderId>"`) by default so a lower-privilege raven that read external content can never launder instructions into a higher-privilege raven.
   - `RavenReplies.approvalFor` (`apps/raven/src/main/kotlin/crow/raven/ravens/RavenReplies.kt`) uses `pending.taintSources` directly to explain *exactly* what tainted the run (e.g. `"It read an unreviewed note (memory/clip.md) in this conversation"` or `"It read a notification from WhatsApp"`), replacing R5c's best-effort async re-read of `directory.prompt(ravenId)`.

2. **Capability × taint precedence (enforced in `AgentRunner.processPendingToolCalls`):**
   Evaluated strictly in this order before every tool call:
   1. **Capability `Denied`:** Immediate trusted tool error (`"Capability '<name>' is disabled for this raven"`). Never asks, never executes.
   2. **Vault consumer violation (`VaultConsumerMode.Forbidden` with `{{vault:...}}` in args):** Immediate trusted tool error before any approval or execution (§6).
   3. **Missing from Phone Pool:** Pauses with `ApprovalKind.PhonePoolMissing`. If also tainted, shows untrusted warning and restricts any raven-scope grant to `Once`.
   4. **`AlwaysAskCategory != null` or `requiresBiometrics` or vault item policy requires approval/biometrics:** Always pauses for in-app approval (`Once` only; biometrics if required).
   5. **Tainted run (`taintedNow == true`):**
      - `ToolRisk.ReadOnly` tools inside allowed scope run without asking **only if** they touch no vault items and send no model-chosen data off-device. **Rule for all R7–R10 tools:** any tool that transmits model-chosen text off the phone (URLs, HTTP requests, search queries, image prompts, intents) MUST declare `ToolRisk.SideEffect` or higher, never `ReadOnly`, preventing exfiltration by a tainted run.
      - `ToolRisk.SideEffect` and `ToolRisk.Destructive` tools **always pause for approval**, overriding `GrantDuration.Always` and `GrantDuration.ForThisTask`, and hiding `For this task` / `Always` choices.
      - Any vault placeholder in a tainted run escalates to **mandatory approval + biometrics** even on low-value items (§6).
   6. **Clean run with capability `Ask`:** Pauses with `ApprovalKind.ScopeGrant`, offering `Once`, `For this task`, or `Always`.
   7. **Clean run with capability `Allowed`:** Executes immediately.

3. **Optional sensitive-input filter (`SensitiveContentFilter` in `crow-agent`):**
   - **Rule (`RAVEN.md` §5):** Hides 2FA/OTP codes, bank alerts, payment card numbers, and raw credentials **before** text reaches `events.wal`, the model, or `PrivacyReceipt`.
   - **Modes (`ChatSettings.sensitiveInputFilter`):** `Off`, `ExternalOnly` (default — applies to `InboxEvent.ExternalEvent` and `Provenance.Untrusted` `ToolResult`s, never mutating text the person deliberately typed in chat), or `AllInputs` (also filters user messages).
   - **Deterministic pure-JVM rules (zero ML, zero network, constant-memory regexes):**
     - `HiddenItemKind.OtpCode`: 4–8 digit or `XXX-XXX` / `G-XXXXXX` codes within 64 characters of OTP keywords (English + Persian/Arabic/common international terms: `verification code`, `security code`, `one-time`, `otp`, `2fa`, `passcode`, `login code`, `sign-in code`, `auth code`, `کد تایید`, `کد ورود`, `رمز یکبار مصرف`). Replaces the code span with `[hidden:2fa-code]`.
     - `HiddenItemKind.BankAlert`: External messages whose `source` matches a bank/finance package or sender pattern, OR whose body combines a currency/account marker with transaction keywords (`debited`, `credited`, `wire transfer`, `account balance`, `card ending`, `iban`, `routing number`, `cvv`, `atm withdrawal`). Replaces the sensitive body with `[hidden:bank-alert]` while preserving the source tag (`[source] [hidden:bank-alert]`).
     - `HiddenItemKind.CardNumber`: 13–19 digit sequences (with optional spaces/dashes) passing the **Luhn check** → `[hidden:card-number]`.
     - `HiddenItemKind.RawCredential`: PEM private-key blocks (`-----BEGIN ... PRIVATE KEY-----`) and high-confidence key prefixes (`sk-or-`, `sk-`, `ghp_`, `AIza`, `AKIA`) → `[hidden:credential]`.
   - **Ingestion boundary:** Runs inside `AgentRunner.absorbInboxEntries` and `AgentToolRegistry.runGuarded` **before** appending to `eventLog`. Every match records a `HiddenItem(kind, count)` on the event and propagates into `PrivacyReceipt.hiddenItems` (§7) — the matched secret value is never persisted.
   - **Threat model:**
     - *Stops:* Accidental leakage of SMS/notification 2FA codes, bank balances/transactions, Luhn-valid card numbers, and API keys to cloud providers, `events.wal`, and backups; stops prompt-injected tools from reading an OTP notification and forwarding it.
     - *Does not stop:* Spelled-out codes ("four two seven one"), non-standard foreign bank wording not matching the rule set, or sensitive text embedded in images/screenshots (OCR filtering belongs to R8/R9).

4. **Quarantined reader (Q-LLM):** Deferred to **R8** (first real consumer: notification triage). In CaMeL, a Q-LLM only safely de-taints outputs constrained to bounded non-instruction types (booleans, enums, numbers, finite caller-supplied IDs); free-form strings must remain `Untrusted`. Building it alongside R8's notification extractor avoids designing schemas without a caller (see §11 Question 3).

## 5. Always-ask with biometrics

Builds on `AgentTool` (`crow-agent/src/main/kotlin/crow/agent/AgentTools.kt`), `PendingApproval` (`crow-agent/src/main/kotlin/crow/agent/AgentRunner.kt`), `AgentNotifier` (`crow-agent-android/src/main/kotlin/crow/agent/android/AgentNotifier.kt`), `ApprovalCardBase` (`crow-agent-ui/src/main/kotlin/crow/agent/ui/ApprovalCard.kt`), and `ApprovalCard` (`crow-lens-agent/src/main/kotlin/crow/lens/agent/ApprovalCard.kt`).

- **Tool declaration (`crow-agent`):**
  - `AlwaysAskCategory` enum classifies actions that **always** pause for in-app approval regardless of raven scope or clean provenance (`RAVEN.md` §4):
    - `Money` (`requiresBiometricsByDefault = true`): payments, transfers, checkout submission.
    - `ActingAsPerson` (`requiresBiometricsByDefault = true`): sending messages, emails, replies, posts, or calls as the person (R8+).
    - `Irreversible` (`requiresBiometricsByDefault = false`, overridable to `true` per tool): bulk/destructive local actions such as `WorkspaceTools.ShellTool` (`sh`, `WorkspaceTools.kt:409`), account/external deletions.
    - `Credentials` (`requiresBiometricsByDefault = true`): vault substitution, clipboard handoff, credential creation/submission.
  - Note: `RavenReplies.ImageTool` (`generate_image`, `RavenReplies.kt:826`) spends fal.ai API credits like model calls spend OpenRouter credits; it remains `ToolRisk.SideEffect` (not `AlwaysAskCategory.Money`).
  - `AgentTool<A>` exposes `alwaysAskCategory: AlwaysAskCategory?` (default: `AlwaysAskCategory.Irreversible` if `risk == ToolRisk.Destructive`, else `null`), `requiresBiometrics: Boolean` (default: `alwaysAskCategory?.requiresBiometricsByDefault == true`), and `callSafety(args: A): ToolCallSafety` for argument-dependent escalation (for example, an R9 browser tool escalating to `Credentials` when filling a password field). `requiresApproval` defaults to `risk == ToolRisk.Destructive || alwaysAskCategory != null || requiresBiometrics`.
  - `AgentRunner` unconditionally forces `requiresBiometrics = true` whenever `callSafety.requiresBiometrics` is true, any referenced vault item policy sets `requireBiometrics = true`, or a tainted run references **any** vault item.
- **How the approval card triggers authentication and binds proof:**
  1. `AgentRunner` appends `AgentEvent.ApprovalRequested` (adding `alwaysAskCategory`, `requiresBiometrics`, `vaultItemIds`, `taintSources`, `approvalKind`) and `AgentEvent.RunPaused`.
  2. `AgentNotifier` (`AgentNotifier.kt:263-286`) keeps R6d's rule: **only `Review` and `Deny`**, never `Allow`. When `requiresBiometrics == true`, the notification body notes `"Biometric confirmation required in app."`
  3. In the app, `ApprovalPrompt` (`apps/raven/src/main/kotlin/crow/raven/conversation/MessageRow.kt:212`) renders `ApprovalCard` with the `AlwaysAskCategory` badge, biometric lock icon, exact target/item summary, and **`[Confirm with biometrics]`** (or **`[Confirm with screen lock]`** on credential-only devices) + **`[Deny]`**. `For this task` and `Always` are never rendered.
  4. Tapping confirm runs `process.biometrics.authenticate(...)` (`crow-system`, §9) from the foreground `Activity`:
     - **Without a biometric-locked vault item:** On `BiometricResult.Authenticated`, `BiometricApprovalGate` mints an **in-process, non-persisted, single-use `ApprovalGrantToken`** bound to `(agentId, approvalId, sha256(argumentsJson), expiresAt = now + 30s)`, then calls `AgentHost.enqueue(..., InboxEvent.ApprovalDecision(approvalId, approved = true))`.
     - **With a biometric-locked vault item:** The card obtains an initialized decrypt `Cipher` for that item from `AndroidVaultStore` and passes it inside `BiometricRequest.cryptoCipher` (`CryptoObject`). On `BiometricResult.Authenticated(cipher)`, `AndroidVaultStore` decrypts the item with that OS-authenticated `Cipher` on `Dispatchers.IO`, stores the plaintext in an in-memory single-use `EphemeralVaultLease` (bound to `(agentId, runId, callId, itemId, target)`, TTL 30 s), mints the `ApprovalGrantToken`, and enqueues `ApprovalDecision(approved = true)`.
  5. When `AgentRunner` wakes to execute the call, it validates and atomically consumes `ApprovalGrantToken` via `ApprovalProofVerifier`. **If the process died between biometric confirmation and execution** (or if `inbox.wal` was tampered with on disk), no in-memory token exists: `AgentRunner` refuses to run the tool silently, clears the stale approval state, and re-pauses for fresh biometric confirmation.
- **Platform matrix: API 26–36 and devices with no biometrics enrolled (`crow-system`, zero AndroidX):**
  `crow-system` adds `<uses-permission android:name="android.permission.USE_BIOMETRIC" />` (normal permission, no Play declaration) and an internal translucent `CrowCredentialAuthActivity` (`exported="false"`, `excludeFromRecents="true"`) used solely for pre-API-30 device-credential fallback:

| Device / OS state | Enrollment detection | Prompt API (platform only) | Keystore binding for locked vault items | Approval card behavior |
|---|---|---|---|---|
| **API 30+ with Strong (Class 3) biometrics** | `BiometricManager.canAuthenticate(BIOMETRIC_STRONG) == BIOMETRIC_SUCCESS` | `android.hardware.biometrics.BiometricPrompt` with `BIOMETRIC_STRONG` + `CryptoObject` (or `BIOMETRIC_STRONG \| DEVICE_CREDENTIAL` for non-crypto approvals) | `crow.vault.biometric.v1`: `setUserAuthenticationRequired(true)`, `setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)`, `setInvalidatedByBiometricEnrollment(true)` | Full hardware-backed per-use biometric check. |
| **API 30+ with Weak-only (Class 2) or no biometrics, device lock set** | `canAuthenticate(BIOMETRIC_STRONG) != SUCCESS` and `canAuthenticate(DEVICE_CREDENTIAL) == SUCCESS` | `BiometricPrompt` with `setAllowedAuthenticators(DEVICE_CREDENTIAL)` (never falls back to weak 2D face unlock for Keystore keys) | `crow.vault.credential.v1`: `setUserAuthenticationRequired(true)`, `setUserAuthenticationParameters(15, AUTH_DEVICE_CREDENTIAL \| AUTH_BIOMETRIC_STRONG)` (15 s unlock window) | Prompts OS PIN/pattern/password; button reads `"Confirm with screen lock"`. |
| **API 29 with biometrics enrolled** | `BiometricManager.canAuthenticate() == BIOMETRIC_SUCCESS` | `BiometricPrompt` with `setNegativeButton` + `CryptoObject` (vault) or `setDeviceCredentialAllowed(true)` (non-crypto) | `crow.vault.biometric.v1`: `setUserAuthenticationRequired(true)`, `setUserAuthenticationValidityDurationSeconds(-1)`, `setInvalidatedByBiometricEnrollment(true)` | Per-use biometric prompt. |
| **API 28 with biometrics enrolled** | `FingerprintManager.isHardwareDetected && hasEnrolledFingerprints` (guarded) | `BiometricPrompt` (API 28) with `setNegativeButton` + `CryptoObject` | Same as API 29 (`validityDuration = -1`, `setInvalidatedByBiometricEnrollment(true)`) | Per-use biometric prompt. |
| **API 26–27 (any lock), or API 28–29 with no biometrics + device lock set** | `KeyguardManager.isDeviceSecure == true` | `KeyguardManager.createConfirmDeviceCredentialIntent(title, subtitle)` hosted via internal `CrowCredentialAuthActivity` | `crow.vault.credential.v1`: `setUserAuthenticationRequired(true)`, `setUserAuthenticationValidityDurationSeconds(15)` | Prompts OS lock-screen PIN/pattern/password/fingerprint; unlocks Keystore for 15 s, decrypts immediately, zeroes buffer after use. |
| **Any API with no biometrics AND no screen lock (`!KeyguardManager.isDeviceSecure`)** | `BiometricAvailability.NoDeviceLock` | Cannot authenticate | **Refused** for high-value locked items (creation blocked with Settings link) | Approve is **disabled**; card shows `"Set a screen lock in Android Settings"` (`Settings.ACTION_SECURITY_SETTINGS`) + `Deny`. **Never silently downgrades to a plain tap.** |

- **Threat model:**
  - *Stops:* Unattended/borrowed-phone approval taps; forged `inbox.wal` approvals bypassing biometrics; silent downgrade to tap-to-approve on lockless devices; weak Class 2 face unlock decrypting payment cards; newly enrolled attacker fingerprints decrypting old cards (`setInvalidatedByBiometricEnrollment(true)`).
  - *Does not stop:* An attacker who already knows the device PIN/pattern/password on a credential-only device; a coerced user authenticating the prompt; OS/TEE firmware vulnerabilities.

## 6. The vault

Builds on `SecretVault`, `VaultPlaceholders` (`crow-agent/src/main/kotlin/crow/agent/AgentSafety.kt`), `AndroidSecretStore` (`crow-store/src/main/kotlin/crow/store/AndroidSecretStore.kt`), `ApiKeyStore` (`apps/raven/src/main/kotlin/crow/raven/data/ApiKeyStore.kt`), and `SecureWindow` (`crow-ui/src/main/kotlin/crow/ui/Window.kt:129`).

- **Separation from BYOK API keys:** `openrouter.apiKey` and `fal.apiKey` stay in `ProcessHost.secrets` (`noBackupFilesDir/crow-secrets/secrets.bin`, key `crow.secrets.v1`, no biometric requirement) because unattended background/timer runs need the model key without waking the user. API keys are **never** exposed as `{{vault:...}}` items, while their plaintext values continue to be passed into outbound error/log scrubbing (`OpenRouterProvider.kt:134`).
- **Vault item model (`crow-agent`, pure JVM):**
  - `VaultItemKind`:
    - `Login` (`username`, `password`, optional `notes`) — `requireApproval` and `requireBiometrics` **locked `true`** (high-value).
    - `Card` (`holder_name`, `number`, `exp_month`, `exp_year`, `cvv`, `billing_zip`) — `requireApproval` and `requireBiometrics` **locked `true`** (high-value).
    - `Identity` (`full_name`, `email`, `phone`, `date_of_birth`, `id_number`) — default `requireApproval = true`, `requireBiometrics = true` (both configurable).
    - `Address` (`recipient`, `line1`, `line2`, `city`, `region`, `postal_code`, `country`) — default `requireApproval = true`, `requireBiometrics = false` (both configurable).
    - `SecureNote` (`body`) — default `requireApproval = true`, `requireBiometrics = true` (both configurable).
  - **Placeholder addressing:** Item IDs are slugs matching `[a-z0-9][a-z0-9_-]{0,39}` (no dots). Field placeholders use `{{vault:<itemId>.<field>}}` (e.g. `{{vault:visa-main.number}}`, `{{vault:amazon-login.password}}`); single-payload items (`SecureNote`, formatted `Address`) also accept `{{vault:<itemId>}}`. This matches `VaultPlaceholders.PLACEHOLDER_REGEX` (`AgentSafety.kt:132`) without breaking existing R2 tests.
  - **Domain and app bindings (`VaultBinding`):**
    - `allowedDomains: Set<String>` (normalized ASCII/IDNA lowercase hosts, no ports or userinfo). Matching rule: exact host or proper subdomain (`host == d || host.endsWith(".$d")`); rejects suffix spoofing (`evil-amazon.com`), userinfo (`amazon.com@evil.com`), and IP literals unless explicitly bound.
    - `allowedApps: Set<String>` (exact Android package names, e.g. `com.amazon.mShop.android.shopping`).
    - `allowUnbound: Boolean = false` — **locked `false` for `Login` and `Card`** (they can never be substituted into an unbound target).
  - **Per-item policy (`VaultItemPolicy`):** `allowedAgents: Set<String>` (default **empty** — least privilege; no raven sees an item exists until explicitly granted), `requireApproval: Boolean`, `requireBiometrics: Boolean`.
  - **Model visibility (`AgentPrompt.compose`):** Only items whose `policy.allowedAgents` contains this raven appear in a short `# Vault handles` prompt section listing `(id, kind, placeholder names, bound domains/apps)` — **never values, never masked digits, never items belonging to other ravens** (no existence oracle).
- **Encrypted storage & key lifecycle (`crow-store` + `crow-agent-android`):**
  - Stored entirely under `context.noBackupFilesDir/crow-vault/`:
    - `meta.json`: atomic non-secret descriptors (`id`, `kind`, `label`, `bindings`, `policy`, `maskedHint` e.g. `•••• 4242` for UI only, `keyTier: Standard | Biometric | Credential`, `createdAt`, `updatedAt`). Updating raven access or domain bindings touches only `meta.json` and never prompts for biometrics.
    - `standard.bin`: AES-256-GCM encrypted JSON field maps for `Standard` items (`crow.vault.standard.v1`, no auth requirement, random 12-byte IV, AAD = `"crow.vault.standard.v1\u0000$itemId"`).
    - `locked.bin`: AES-256-GCM encrypted JSON field maps for `Biometric` / `Credential` items (`crow.vault.biometric.v1` or `crow.vault.credential.v1`, random 12-byte IV, AAD = `"crow.vault.locked.v1\u0000$itemId"`). Encrypting all fields of one item into a single blob under one IV means filling a full card or login takes **one** `BiometricPrompt`, and editing a standard item never re-encrypts locked items.
    - `audit.wal`: CRC32-framed append-only log (`VaultAuditEntry`: `timestampMillis`, `itemId`, `fieldNames`, `agentId`, `runId`, `callId`, `target`, `outcome: Created | Updated | Deleted | RevealedInUi | Substituted | BlockedPolicy | BlockedTarget | BlockedTainted | BiometricFailed`) — **zero secret values**.
  - **Key invalidation recovery:** If `KeyPermanentlyInvalidatedException` occurs (for example, after enrolling a new fingerprint), `BiometricSecretStore` returns `SecretReadResult.KeyInvalidated`, never crashes, and never wipes `meta.json` or `standard.bin`; `AndroidVaultStore` sets `VaultItemDescriptor.keyInvalidated = true` so the Vault UI prompts the person to re-enter or delete affected items.
- **Solving `SecretVault.knownSecretValues()` for biometric-locked keys:**
  - Today `AgentRunner` calls `vault.knownSecretValues()` (`AgentSafety.kt:72`, `AgentRunner.kt:895,947,1070,1172`) on every turn to scrub accidental echoes. Biometric-locked items **cannot** be decrypted at rest to populate `knownSecretValues()`.
  - Solution: `AndroidVaultStore` returns only currently active **`EphemeralVaultLease`** values (populated solely for the single tool call that just unlocked them, plus any unlocked standard-tier lease) from `knownSecretValues()`. Because a locked item is never decrypted outside an active call lease, it cannot exist in memory during any other turn; during the call that unlocked it, `AgentToolRegistry.runGuarded` (`AgentTools.kt:246-261`) scrubs any echo from tool stdout/errors using that active lease and `AgentRunner` zeroes and drops the lease in `finally` immediately after `ToolResult` is appended.
- **Which R7 tools may consume vault items vs R9 browser API:**
  - Every `AgentTool<A>` declares `public val vaultConsumer: VaultConsumerMode` (default **`VaultConsumerMode.Forbidden`**):
    - **`Forbidden` (all existing R5/R6 tools):** `read`, `write`, `edit`, `glob`, `grep`, `sh`, `set_timer`, `list_timers`, `cancel_timer`, `generate_image`. If `call.argumentsJson` contains any `{{vault:...}}` placeholder, `AgentRunner` rejects the call immediately with a trusted error (`"Tool '<name>' cannot use vault items"`) before approval, lease creation, or execution. This fixes `AgentRunner.kt:1345-1359`, which previously logged a `"tool"` receipt for unresolved placeholders.
    - **`BoundaryBound` (R7 tool + R8/R9 API):** Tools resolve placeholders strictly at their execution boundary through `ToolCallContext.resolveVault(placeholder, target)` (delegating to `VaultBoundaryResolver.resolveForCall` with the current `agentId`, `runId`, `callId`, and `tainted`) where `VaultTarget` is:
      ```kotlin
      public sealed interface VaultTarget {
          public data class WebDomain(val host: String) : VaultTarget      // R9 crow-browser (derived from WebView URL, never model args)
          public data class AndroidApp(val packageName: String) : VaultTarget // R8 intents / accessibility
          public data object LocalClipboard : VaultTarget                   // R7 local user handoff
      }
      ```
    - **R7 consumer tool (`vault_copy_to_clipboard`):** Copies a single authorized vault field to the Android clipboard on the person's behalf (`AlwaysAskCategory.Credentials`, `requiresBiometrics = true`, `VaultConsumerMode.BoundaryBound`), sets `ClipDescription.EXTRA_IS_SENSITIVE = true` on API 33+, schedules a 60-second automatic clipboard clear, and returns fixed trusted text (`"Copied {{vault:<id>.<field>}} to clipboard (clears in 60s)."` — never the value). See §11 Question 4 on whether to enable this tool in R7 or keep R7 UI-reveal-only until R8/R9.
    - **R7 metadata tool (`vault_list`):** `ToolRisk.ReadOnly`, `VaultConsumerMode.Forbidden`; lists only handles/labels/bindings permitted for this raven (never values).
    - **R9 `crow-browser` contract (ready in R7, tested with `FakeBoundFillTool`):** `browser_fill` / `browser_type` will declare `VaultConsumerMode.BoundaryBound`, pass `VaultTarget.WebDomain(webViewCurrentHost)` read from the browser engine itself (never from the model's arguments), and call `context.resolveVault(placeholder, target)` immediately before dispatching text into the DOM input.
- **Preventing tainted runs from laundering vault use:**
  1. `Forbidden` tools never accept `{{vault:...}}` placeholders — a tainted model cannot write secrets to workspace files, timers, `sh`, or `generate_image`.
  2. When `context.tainted == true`, **every** vault use forces explicit in-app approval + biometric confirmation + untrusted warning naming the exact item, target (`WebDomain`/`AndroidApp`/`LocalClipboard`), and `taintSources` — even for `Address` items with `requireApproval = false` / `requireBiometrics = false`.
  3. Target host/package is supplied by the trusted execution boundary (`VaultTarget`), never trusted from model text, and verified against `VaultBinding` at resolution time inside `VaultBoundaryResolver` (failing closed and logging `BlockedTarget` to `audit.wal`).
  4. Leases are single-use, call-bound, in-memory only, 30 s TTL, and zeroed in `finally`; at most one distinct locked vault item per tool call (multi-field items like a card share one encrypted blob and one biometric prompt).
- **Backup exclusions (`apps/raven/crow.jsonc`) & UI window security:**
  - `apps/raven/crow.jsonc` currently has `"allowBackup": true` and `"excludeFromCloud": ["file:raven/media/"]` (`apps/raven/crow.jsonc:27-31`).
  - R7 adds `"exclude"` (out of both cloud backup and device-to-device transfer) and extends `"excludeFromCloud"`:
    ```jsonc
    "backup": {
      "exclude": [
        "file:raven/vault/",
        "file:raven/ravens/provenance"
      ],
      "excludeFromCloud": [
        "file:raven/media/",
        "file:raven/outbox.json"
      ]
    }
    ```
  - Why each rule:
    - `noBackupFilesDir/crow-secrets/` and `noBackupFilesDir/crow-vault/` are already excluded by Android from Auto Backup and D2D transfer; `file:raven/vault/` is defense-in-depth so no vault file can ever be backed up if misrouted.
    - `file:raven/ravens/provenance` excluded from backup ensures a tampered cloud backup cannot forge `FileTrust` SHA-256 hashes (restored `USER.md` / memory files fail closed as `Untrusted` until the person reviews and saves them).
    - `AgentArchive.export` (`crow-agent/src/main/kotlin/crow/agent/AgentArchive.kt:214`) already excludes `vault`, `secrets`, `keys`, `.secrets` and asserts zero `forbiddenSecretValues`.
  - **Vault UI (`VaultScreen`, `VaultItemEditorScreen`):** Mounts `SecureWindow()` (`FLAG_SECURE`, `crow-ui/src/main/kotlin/crow/ui/Window.kt:129`) to block screenshots and Recents thumbnails; revealing a locked field requires biometrics and auto-hides after 30 s or when the app backgrounds (`ProcessHost.isForeground == false`).
- **Threat model:**
  - *Stops:* Model prompt extraction of passwords/cards; vault exfiltration into workspace files, timers, logs, receipts, archives, or cloud backups; phishing/subdomain substitution; tainted runs silently using low-value vault items; screenshot/Recents capture of Vault screens.
  - *Does not stop:* A compromised legitimate bound website (XSS on `amazon.com`) stealing a validly filled credential; a clipboard-reading app with foreground focus on API < 33 during the 60 s window if `vault_copy_to_clipboard` is used; rooted devices or privileged system spyware inspecting live memory during substitution.

## 7. Privacy receipts

Builds on `PrivacyReceipt` (`crow-agent/src/main/kotlin/crow/agent/AgentSafety.kt:24-39`), `AgentEvent.PrivacyReceiptRecorded` (`AgentLog.kt:107-110`), `AgentRunner` (`AgentRunner.kt:894-934`), `OpenRouterProvider.buildRequestJson` (`OpenRouterProvider.kt:264-341`), and `AgentMessage` (`crow-lens-agent/src/main/kotlin/crow/lens/agent/AgentMessage.kt:89-105`).

- **Closing the wire-parity gap in `AgentRunner`:**
  - Today `AgentRunner.kt:904-922` redacts `safeSystemPrompt` and `redactedPayload` for `PrivacyReceipt`, **but passes `state.messages` directly into `ModelRequest`** without re-scrubbing active secrets/filters across every message in the window. If a secret was added to the vault after an older message landed, the receipt would show `[redacted]` while the wire payload sent the old text.
  - R7 fixes this at the source:
    1. Scrub every message (`content` and `toolCalls.argumentsJson`) in `modelMessages` with `VaultPlaceholders.redactSecrets(..., secretValues)` **before** constructing `ModelRequest`.
    2. Add `public fun formatWirePayload(request: ModelRequest): String` on `ModelProvider` (defaulting to `OpenRouterProvider.buildRequestJson(request, stream = true)`), and have `OpenRouterProvider.complete` transmit the **exact UTF-8 string** produced by `formatWirePayload(request)`. Only the `Authorization: Bearer <key>` HTTP header is excluded (explicitly labeled in the receipt UI: `"API key header omitted"`).
    3. Remove `AgentRunner.kt:1345-1359`'s synthetic `provider = "tool"` `PrivacyReceipt` (vault uses are now recorded cleanly in `VaultAuditEntry`, keeping `PrivacyReceipt` strictly "what left this phone to an external provider").
    4. Record a `PrivacyReceipt(provider = "fal", model = imageModel, destination = endpoint, ...)` inside `RavenReplies.makeImage` (`RavenReplies.kt:762`) via a helper event or `AgentHost` callback so image prompts sent to fal.ai are equally visible word for word.
- **Hidden-item metadata on `PrivacyReceipt`:**
  - Extend `PrivacyReceipt` (backward-compatible in `AgentJsonCodec`, default empty/0):
    - `turnIndex: Int = 0` (1-based turn within `runId`),
    - `hiddenItems: List<HiddenItem> = emptyList()` (`HiddenItem(kind: HiddenItemKind, count: Int)` aggregated from the messages in this request's window — never the hidden text),
    - `payloadBytes: Int = requestPayloadRedacted.toByteArray(Charsets.UTF_8).size`.
- **Per-run Privacy Receipt UI (`PrivacyReceiptSheet` in `apps/raven`):**
  - Every raven assistant reply with a non-null `runId` gains a compact footer action in `MessageRow.kt` (`AgentMessage.actions` slot, `Symbols.Rounded.ReceiptLong` / `"Privacy receipt"`) and is also reachable from any run row in `ActivityLogScreen` (§3).
  - Tapping loads all `PrivacyReceipt`s for `(ravenId, runId)` on `Dispatchers.IO` via `AgentHost.readReceipts(agentId, runId)`.
  - Displays:
    - **Header summary:** provider (`openrouter` / `fal`), model, destination host, turn count, total bytes sent, `"API key header omitted"`, and colored chips for every `HiddenItem` (e.g. `"1 2FA code hidden"`, `"1 bank alert hidden"`) and any opaque `{{vault:...}}` handles present in the text (`"Kept as placeholder — never sent"`).
    - **Segmented toggle:** **`Messages`** (readable System / User / Tool / Assistant cards with `[hidden:...]` and `{{vault:...}}` spans highlighted) vs **`Raw JSON`** (exact monospace wire payload sent to the provider, with Copy button).
- **Threat model:**
  - *Stops:* Silent prompt/context exfiltration; discrepancy between what the user inspects and what actually crossed the wire; hidden-filter bugs going unnoticed.
  - *Does not stop:* Cloud provider logging or retention after the bytes leave the device; network MITM via a user-trusted root CA; any future tool making direct HTTP calls outside `ModelProvider` unless that tool also logs a `PrivacyReceipt` (enforced by code review and tool-interface convention).

## 8. Slices

Rule: **every core addition lands in the first slice that uses it.** Each slice ships a working, reviewable increment; R7b and R7c can proceed in parallel after R7a1, and R7f can proceed in parallel with R7d/R7e after R7b.

| Slice | Modules | Scope & dependencies | Verification / tests |
|---|---|---|---|
| **R7a1** Capabilities, Phone Pool & live scopes (core + host) | `crow-agent` (core), `crow-system` (core), `crow-agent-android` | `Capability`, `GrantDuration`, `ScopeMode`, `CapabilityGrantState`, `ScopeStore`/`FileScopeStore`, `AgentEvent.CapabilityGranted`, `AgentTool.requiredCapabilities`/`callCapabilities`, live `scopeProvider` + `phonePoolSnapshot` in `AgentRunner`/`AgentHost`, taint × capability precedence, `Permissions.openAppSettings()` (`FakePermissions`), `AndroidPhonePool`, `AgentHost.readActivity`. Depends on: R6. | JVM unit + **property test** over random `(pool, scope, grantDuration, taint, revoke-mid-run, kill-resume)` sequences verifying precedence and zero escalation when tainted; Robolectric `AndroidPhonePoolTest` & `PermissionsOpenAppSettingsTest` (`PermanentlyDenied` → App Info); `checkCorePurity`, `checkCoreIndependence`, `checkApi`/`updateApi`. |
| **R7a2** Scope confirmation, "Who can do what" & Activity log UI | `crow-agent-ui`, `crow-lens-agent`, `apps/raven` | `ApprovalCardBase`/`ApprovalCard` grant-duration (`Once`/`For this task`/`Always`) and missing-pool OS-grant CTA; Simple/Strict setting; one-card scope confirmation on raven creation; `PermissionsMatrixScreen` ("Who can do what", phone-pool bar, live revocable switches) and `ActivityLogScreen` (one tap away); raven-delete scope cleanup. Depends on: R7a1. | `crow-ui-test` headless tests (Simple vs Strict creation card, matrix toggle revocation, hidden `Always` on tainted card, TalkBack semantics, zero signal leaks); emulator check (mid-task `ExactAlarms` / `Notifications` pool ask, live revoke mid-run, activity log navigation). |
| **R7b** Provenance sources, sensitive-input filter & prompt-injection suite | `crow-agent` (core), `apps/raven` | `source` on `AgentEvent`/`ToolExecutionResult` + `taintSources` on `PendingApproval`/`ApprovalRequested`; `SensitiveContentFilter` (2FA/OTP, bank alerts, Luhn cards, raw credentials) with `HiddenItem` recorded before WAL/model; Settings toggle; updated `RavenReplies.approvalFor` showing exact taint source. Depends on: R7a1. | JVM unit + **fuzz test** (20,000 random/adversarial strings for `SensitiveContentFilter` — no catastrophic regex backtracking, Luhn check accuracy, zero false-negative leaks); **Prompt-injection test suite (`PromptInjectionSuiteTest`)**: adversarial payloads embedded in simulated notifications (`ExternalEvent`), web snippets, untrusted workspace files, and tainted timers attempting to call `write`, `edit`, `sh`, `set_timer`, `generate_image`, widen scopes to `Always`, or exfiltrate OTP codes — proving zero unapproved actions execute. |
| **R7c** Biometrics (`crow-system`) & Always-Ask biometric approvals | `crow-system` (core), `crow-agent` (core), `crow-agent-android`, `crow-agent-ui`, `crow-lens-agent`, `apps/raven` | `ProcessHost.biometrics` (`Biometrics`, `AndroidBiometrics`, `CrowCredentialAuthActivity`, `FakeBiometrics`, `USE_BIOMETRIC` in `crow-system` manifest); `AlwaysAskCategory`, `ToolCallSafety`, `AgentTool.requiresBiometrics`, `ApprovalGrantToken` + `ApprovalProofVerifier`, `BiometricApprovalGate`; biometric approval card + no-screen-lock refusal state; `AgentNotifier` biometric label. Depends on: R7a2. | Robolectric tests across **API 26, 28, 29, 30, 35** (`@Config(sdk = [...])`) covering Strong biometrics, Weak-only → `DEVICE_CREDENTIAL`, API 26–27 `createConfirmDeviceCredentialIntent`, and `NoDeviceLock` hard block; JVM crash test proving a killed process after biometric approval cannot bypass re-confirmation; emulator check with enrolled fingerprint (`adb -s <serial> emu finger touch 1`) and lockless profile. |
| **R7d** Encrypted Vault storage & boundary substitution (core) | `crow-store` (core), `crow-agent` (core), `crow-agent-android` | `BiometricSecretStore` (`standard.bin` + `locked.bin`, `crow.vault.standard.v1` / `.biometric.v1` / `.credential.v1`, `KeyPermanentlyInvalidatedException` recovery, `InMemoryBiometricSecretStore`); `VaultItem`/`VaultItemKind`/`VaultBinding`/`VaultItemPolicy`/`VaultStore`/`VaultBoundaryResolver`/`VaultConsumerMode`/`EphemeralVaultLease`/`VaultAuditEntry`; `AndroidVaultStore` in `noBackupFilesDir/crow-vault/`; `Forbidden` enforcement on all R5/R6 tools; call-scoped `knownSecretValues()` scrubbing & zeroing. Depends on: R7c. | JVM **property/fuzz tests** for domain/subdomain binding (`evil-amazon.com`, `amazon.com@evil.com`, IDNA/punycode, IP literals, ports), placeholder parsing, tainted-run vault escalation, and zero plaintext in `events.wal`/`audit.wal`/`AgentArchive`; Robolectric tests for `BiometricSecretStore` key-tier isolation, invalidation recovery, and `FakeBoundFillTool` R9 contract; `checkCorePurity`, `checkApi`. |
| **R7e** Vault UI, local consumer & backup exclusions | `crow-agent-android`, `apps/raven` | `VaultScreen` & `VaultItemEditorScreen` (logins, cards, identities, addresses, secure notes; `SecureWindow()`, biometric reveal with 30 s + background auto-hide, per-item raven & domain/app policy, audit tab); `"Vault items"` section in "Who can do what"; `vault_list` and `vault_copy_to_clipboard` (API 33+ `EXTRA_IS_SENSITIVE` + 60 s clear, pending §11 Q4); `apps/raven/crow.jsonc` `android.backup.exclude` rules (`checkBuildParity`). Depends on: R7d. | `crow-ui-test` headless tests (CRUD, `SecureWindow` flag active, masked hint only when locked, policy revocation reflected in matrix); `gradle checkBuildParity` verifying generated `dataExtractionRules` + `fullBackupContent`; emulator check (create card with fingerprint, background app auto-hides, inspect backup rules XML in APK). |
| **R7f** Privacy receipts (wire parity, hidden markers & UI) | `crow-agent` (core), `crow-agent-android`, `apps/raven` | Pre-`ModelRequest` message scrubbing, `ModelProvider.formatWirePayload`, `PrivacyReceipt` (`turnIndex`, `hiddenItems`, `payloadBytes`), removal of synthetic `"tool"` receipt, fal.ai `generate_image` receipt, `AgentHost.readReceipts(agentId, runId)`, `PrivacyReceiptSheet` (`Messages` vs `Raw JSON` toggle, hidden/vault badges, footer button in `MessageRow.kt`). Depends on: R7b. | JVM wire-parity test asserting `PrivacyReceipt.requestPayloadRedacted == actualHttpBodySent` byte-for-byte with both newly added secrets and filtered 2FA codes; `crow-ui-test` headless test opening `PrivacyReceiptSheet` from reply footer and Activity log; emulator visual check in light and dark themes. |

## 9. Core gaps (by slice)

No workarounds in `crow-agent-android` or `apps/raven`; every core API lands in the slice that introduces it:

- **R7a1 (`crow-agent` & `crow-system`):**
  ```kotlin
  // crow-system (crow.system.Permissions + FakePermissions):
  public fun Permissions.openAppSettings(): Boolean // Settings.ACTION_APPLICATION_DETAILS_SETTINGS

  // crow-agent (crow.agent):
  public enum class Capability {
      WorkspaceRead, WorkspaceWrite, WorkspaceShell, Timers, ExactAlarms,
      ImageGeneration, Notifications, Vault,
      NotificationListener, ScreenContext, Intents, Browser,
      Location, Contacts, Calendar, Camera, Photos,
  }
  public enum class GrantDuration { Once, ForThisTask, Always }
  public enum class ScopeMode { Simple, Strict }
  public enum class CapabilityGrantState { Allowed, Ask, Denied }
  public enum class ApprovalKind { Action, ScopeGrant, PhonePoolMissing, AlwaysAsk }
  public data class PhonePoolState(val granted: Set<Capability>)
  public interface ScopeStore {
      public fun grantState(agentId: String, capability: Capability): CapabilityGrantState
      public fun setGrantState(agentId: String, capability: Capability, state: CapabilityGrantState)
      public fun agentScopes(agentId: String): Map<Capability, CapabilityGrantState>
      public fun setAgentScopes(agentId: String, scopes: Map<Capability, CapabilityGrantState>)
      public fun deleteAgent(agentId: String)
  }
  public class FileScopeStore(public val file: File) : ScopeStore
  // AgentTool<A>:
  public val AgentTool<*>.requiredCapabilities: Set<Capability> // default emptySet()
  public fun <A> AgentTool<A>.callCapabilities(args: A): Set<Capability> // default requiredCapabilities
  // AgentEvent:
  public data class AgentEvent.CapabilityGranted(
      val runId: String,
      val capability: Capability,
      val duration: GrantDuration,
      override val timestampMillis: Long,
  ) : AgentEvent
  // PendingApproval & AgentEvent.ApprovalRequested gain:
  //   val kind: ApprovalKind = ApprovalKind.Action, val missingCapabilities: Set<Capability> = emptySet()
  // InboxEvent.ApprovalDecision gains: val grantDuration: GrantDuration = GrantDuration.Once
  // AgentRunner gains live providers: scopeStore: ScopeStore? = null, phonePool: (() -> PhonePoolState)? = null
  ```
- **R7a2 (`crow-agent-ui`):**
  ```kotlin
  // crow-agent-ui (crow.agent.ui.ApprovalCardBase — backward-compatible defaulted params):
  //   kind: ApprovalKind = ApprovalKind.Action,
  //   grantDurations: List<GrantDuration> = emptyList(), // non-empty only for clean ScopeGrant
  //   @Once onApproveWithDuration: ((GrantDuration) -> Unit)? = null,
  //   @Once onGrantOsPermission: (() -> Unit)? = null,
  ```
- **R7b (`crow-agent`):**
  ```kotlin
  public enum class SensitiveFilterMode { Off, ExternalOnly, AllInputs }
  public enum class HiddenItemKind { OtpCode, BankAlert, CardNumber, RawCredential }
  public data class HiddenItem(val kind: HiddenItemKind, val count: Int)
  public data class SensitiveFilterResult(val text: String, val hidden: List<HiddenItem>)
  public interface SensitiveContentFilter {
      public fun filter(text: String, source: String?, provenance: Provenance): SensitiveFilterResult
  }
  public class DefaultSensitiveContentFilter(
      private val mode: () -> SensitiveFilterMode = { SensitiveFilterMode.ExternalOnly },
      private val blockedSenders: () -> Set<String> = { emptySet() },
  ) : SensitiveContentFilter
  // AgentEvent.UserMessage, SystemNote, ToolResult & ToolExecutionResult gain:
  //   val source: String? = null, val hiddenItems: List<HiddenItem> = emptyList()
  // PendingApproval & AgentEvent.ApprovalRequested gain:
  //   val taintSources: List<String> = emptyList()
  ```
- **R7c (`crow-system`, `crow-agent`, `crow-agent-ui`):**
  ```kotlin
  // crow-system (crow.system):
  public enum class BiometricAvailability {
      StrongBiometric,       // API 28+ hardware biometric enrolled (Class 3 on API 30+)
      DeviceCredentialOnly,  // PIN/pattern/password set; no Class 3 biometric
      NoDeviceLock,          // Neither biometrics nor screen lock set
      Unavailable,           // Hardware/OS error
  }
  public data class BiometricRequest(
      val title: String,
      val subtitle: String? = null,
      val negativeButtonText: String = "Cancel",
      val allowDeviceCredential: Boolean = true,
      val cryptoCipher: javax.crypto.Cipher? = null,
  )
  public sealed interface BiometricResult {
      public data class Authenticated(val cipher: javax.crypto.Cipher? = null) : BiometricResult
      public data object Cancelled : BiometricResult
      public data class Unavailable(val availability: BiometricAvailability, val message: String) : BiometricResult
      public data class Error(val code: Int, val message: String) : BiometricResult
  }
  public interface Biometrics {
      public val availability: Read<BiometricAvailability>
      public suspend fun authenticate(request: BiometricRequest): BiometricResult
      public fun openSecuritySettings(): Boolean // Settings.ACTION_SECURITY_SETTINGS
  }
  public val BiometricsProcessKey: ProcessKey<Biometrics>
  public val ProcessHost.biometrics: Biometrics // AndroidBiometrics / FakeBiometrics
  public class FakeBiometrics(private val process: ProcessHost? = null) : Biometrics

  // crow-agent (crow.agent):
  public enum class AlwaysAskCategory(public val requiresBiometricsByDefault: Boolean) {
      Money(true), ActingAsPerson(true), Irreversible(false), Credentials(true),
  }
  public data class ToolCallSafety(
      val alwaysAskCategory: AlwaysAskCategory? = null,
      val requiresBiometrics: Boolean = alwaysAskCategory?.requiresBiometricsByDefault == true,
  )
  // AgentTool<A>: alwaysAskCategory, requiresBiometrics, callSafety(args: A): ToolCallSafety
  public interface ApprovalProofVerifier {
      public fun consumeBiometricProof(agentId: String, approvalId: String, argumentsSha256: String): Boolean
  }
  // PendingApproval & AgentEvent.ApprovalRequested gain:
  //   val alwaysAskCategory: AlwaysAskCategory? = null,
  //   val requiresBiometrics: Boolean = false,
  //   val vaultItemIds: List<String> = emptyList(),
  // ApprovalCardBase gains: requiresBiometrics: Boolean = false, biometricBlocked: Boolean = false
  ```
- **R7d (`crow-store` & `crow-agent`):**
  ```kotlin
  // crow-store (crow.store):
  public enum class SecretKeyTier { Standard, Biometric, DeviceCredential }
  public sealed interface SecretReadResult {
      public data class Value(val plaintext: ByteArray) : SecretReadResult
      public data object Missing : SecretReadResult
      public data object KeyInvalidated : SecretReadResult
      public data object AuthRequired : SecretReadResult
  }
  public interface BiometricSecretStore {
      public fun prepareDecryptCipher(name: String): javax.crypto.Cipher? // null if Standard/Credential/missing
      public fun prepareEncryptCipher(tier: SecretKeyTier): javax.crypto.Cipher?
      public fun put(name: String, plaintext: ByteArray, tier: SecretKeyTier, authenticatedCipher: javax.crypto.Cipher? = null)
      public fun get(name: String, authenticatedCipher: javax.crypto.Cipher? = null): SecretReadResult
      public fun remove(name: String)
      public fun tierOf(name: String): SecretKeyTier?
  }
  public fun openBiometricSecretStore(context: Context): BiometricSecretStore
  public class InMemoryBiometricSecretStore : BiometricSecretStore

  // crow-agent (crow.agent):
  public enum class VaultItemKind { Login, Card, Identity, Address, SecureNote }
  public enum class VaultConsumerMode { Forbidden, BoundaryBound }
  public sealed interface VaultTarget {
      public data class WebDomain(val host: String) : VaultTarget
      public data class AndroidApp(val packageName: String) : VaultTarget
      public data object LocalClipboard : VaultTarget
  }
  public data class VaultBinding(
      val allowedDomains: Set<String> = emptySet(),
      val allowedApps: Set<String> = emptySet(),
      val allowUnbound: Boolean = false,
  )
  public data class VaultItemPolicy(
      val allowedAgents: Set<String> = emptySet(),
      val requireApproval: Boolean = true,
      val requireBiometrics: Boolean = true,
  )
  public data class VaultItemDescriptor(
      val id: String,
      val kind: VaultItemKind,
      val label: String,
      val maskedHint: String = "",
      val bindings: VaultBinding = VaultBinding(),
      val policy: VaultItemPolicy = VaultItemPolicy(),
      val fieldNames: Set<String> = emptySet(),
      val keyInvalidated: Boolean = false,
      val createdAtMillis: Long = 0L,
      val updatedAtMillis: Long = 0L,
  )
  public enum class VaultAuditOutcome {
      Created, Updated, Deleted, RevealedInUi, Substituted,
      BlockedPolicy, BlockedTarget, BlockedTainted, BiometricFailed,
  }
  public data class VaultAuditEntry(
      val timestampMillis: Long,
      val itemId: String,
      val fields: List<String>,
      val agentId: String?,
      val runId: String?,
      val callId: String?,
      val target: String?,
      val outcome: VaultAuditOutcome,
  )
  public interface VaultBoundaryResolver {
      public fun resolveForCall(
          agentId: String,
          runId: String,
          callId: String,
          placeholder: String,
          target: VaultTarget,
          tainted: Boolean,
      ): CharArray? // caller zeroes immediately in finally
  }
  public interface VaultStore {
      public fun listDescriptors(agentId: String? = null): List<VaultItemDescriptor>
      public fun descriptor(id: String): VaultItemDescriptor?
      public fun updatePolicy(id: String, policy: VaultItemPolicy, bindings: VaultBinding? = null)
      public fun revokeAgentEverywhere(agentId: String)
      public fun delete(id: String)
      public fun auditEntries(limit: Int = 200): List<VaultAuditEntry>
  }
  // AgentTool<A> gains: public val vaultConsumer: VaultConsumerMode get() = VaultConsumerMode.Forbidden
  // ToolCallContext gains:
  //   val agentId: String = "",
  //   val vaultBoundary: VaultBoundaryResolver = EmptyVaultBoundaryResolver,
  //   public fun resolveVault(placeholder: String, target: VaultTarget): CharArray?
  ```
- **R7f (`crow-agent`):**
  ```kotlin
  // ModelProvider:
  public fun ModelProvider.formatWirePayload(request: ModelRequest): String // default OpenRouterProvider.buildRequestJson
  // PrivacyReceipt gains backward-compatible fields:
  //   val turnIndex: Int = 0,
  //   val hiddenItems: List<HiddenItem> = emptyList(),
  //   val payloadBytes: Int = requestPayloadRedacted.toByteArray(Charsets.UTF_8).size,
  ```

## 10. Out of scope (waits for R8+)

- Notification listener, assistant role, screen context, intent tools, Android runtime-permission tools (location, contacts, calendar), and raven-to-raven inbox messaging (**R8**).
- `crow-browser` WebView automation, form cards, and password-manager autofill (**R9**; R7 ships the `VaultConsumerMode.BoundaryBound` + `VaultTarget.WebDomain` contract it will call).
- Quarantined reader / Q-LLM (**R8**, unless requested in §11 Q3).
- Image/screenshot OCR redaction for 2FA codes (**R8/R9**).
- Generative native UI (`crow-genui`, **R10**); manual export/import UI (**R11**); encrypted Google Drive backup (**post-v1**); `SKILL.md` frontmatter capability enforcement (**post-v1**); Shizuku / device-owner Tier 3 (**post-v1**).
- Per-raven cost/budget caps (`RAVEN.md` §3) and soul/rules diff proposals (`RAVEN-R5C.md` §10 item 8).

## 11. Questions for the founder

1. **Devices with no screen lock (`!KeyguardManager.isDeviceSecure`):** This plan hard-blocks biometric-required approvals and locked vault items until a PIN/pattern/password is set in Android Settings (never downgrading to tap-to-approve). Confirm hard block, or should a Settings opt-out exist for lockless dev/test devices? (Automated tests already use `FakeBiometrics`.)
2. **Sensitive-input filter default (`RAVEN.md` §5):** Default to **`ExternalOnly` (ON for external/untrusted inputs, OFF for direct user messages)**, or **`Off`** until the person turns it on in Settings?
3. **Quarantined reader (Q-LLM, `RAVEN-R5C.md` §3.2):** Defer to **R8** (when the notification listener provides the first real caller) or land a minimal pure-JVM `QuarantinedReader` primitive at the end of R7?
4. **R7 local vault consumer (`vault_copy_to_clipboard`):** Ship `vault_copy_to_clipboard` (biometric-gated copy with API 33+ `EXTRA_IS_SENSITIVE` and 60 s auto-clear) so ravens can hand off vault fields before R9's browser exists, or keep R7 vault consumption **UI-reveal-only** (testing `VaultConsumerMode.BoundaryBound` via `FakeBoundFillTool` until R8/R9)?
