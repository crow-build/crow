# Raven R7: Safety

Status: design proposal, 2026-12-07. Covers [RAVEN.md](RAVEN.md) slice R7 ("Safety": phone pool and per-raven scopes, "Who can do what", remaining provenance rules and sensitive-input filtering, always-ask with biometrics, the Keystore-backed vault, and privacy receipts). Builds on `crow-agent`'s R5c provenance/taint engine ([RAVEN-R5C.md](RAVEN-R5C.md)), R6's `AgentHost` and `AgentNotifier` ([RAVEN-R6.md](RAVEN-R6.md)), `crow-store`'s `SecretStore`, and `crow-system`'s `Permissions` ([SYSTEM.md](SYSTEM.md)).

## 1. Ownership, layering, and threading

**Decision: zero new modules; every safety primitive stays pure JVM in `crow-agent`, Android OS/Keystore/Biometric bindings live in `crow-system`, `crow-store`, and `crow-agent-android`, unstyled approval UI lives in `crow-agent-ui`, Lens styling in `crow-lens-agent`, and screens/policy wiring in `apps/raven`.**

- **Why no new module:** `crow-agent` is already pure JVM (`checkCorePurity` in `build.gradle.kts`), `crow-store` already hosts `AndroidKeyStore` AES-256-GCM encryption (`crow-store/src/main/kotlin/crow/store/AndroidSecretStore.kt`), `crow-system` already owns process-scoped platform capabilities on `ProcessHost` (`Permissions`, `Notifications`, `PowerState` in `crow-system`), and `crow-agent-android` already bridges `crow-agent` to `ProcessHost` (`AgentHost`, `AgentNotifier`). Splitting biometrics or vault storage into new modules would add publication/BOM overhead with no separate consumer.
- **Layer boundaries:**
  - **`crow-agent` (pure JVM, zero `android.*`):** Capability taxonomy (`Capability`, `GrantDuration`, `ScopeMode`, `CapabilityGrantState`, `CapabilityStore`), live scope resolution in `AgentRunner`, `AlwaysAskCategory`, `ApprovalGrantToken` verification, `SensitiveContentFilter`, `ProvenanceSource` propagation, vault item/policy/binding/audit models (`VaultStore`, `VaultBoundaryResolver`, `VaultConsumerMode`, `EphemeralVaultLease`), and wire-parity `PrivacyReceipt` with `HiddenItem`. Tested fast on JVM with deterministic fakes and property/fuzz suites.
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
  - Tapping **Create raven** in `RavenEditorScreen` presents one confirmation card (sheet/dialog) summarizing the raven's proposed scope, e.g. `"Shopping raven will use: Workspace files · Timers · Images · Shell (always asks)"` (plus any selected vault items) with **`[Create]`** and **`[Edit scopes]`**. Editing toggles individual capabilities right on the card before saving `AgentDirectory.create` + `ScopeStore.setAgentScope` together.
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
