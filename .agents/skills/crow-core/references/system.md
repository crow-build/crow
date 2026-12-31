# Crow System Services (`crow-system`) Reference

Package: `crow.system` (`:crow-system`, Android library).

Every capability attaches lazily to `ProcessHost` (`process.notifications`, `process.work`, `process.alarms`, `process.foreground`, `process.permissions`) via typed `ProcessKey`s. On an Android `CrowApplication` host they use real platform APIs (`NotificationManager`, `JobScheduler`, `AlarmManager`, `CrowForegroundService`, `PackageManager`/`PowerManager`); on non-Android hosts (such as `TestProcessHost`) they fall back automatically to deterministic fakes sharing one `TestSystemClock`.

## 1. Manifest Configuration (`crow.jsonc`)

```jsonc
{
  "android": {
    "system": {
      "exactAlarms": true,
      "notificationListener": true, // only if the app reads other apps' notifications
      "assistant": true,            // only if the app registers as an Android digital assistant
      "foreground": {
        "types": ["dataSync", "mediaProcessing", "specialUse"],
        "specialUseReason": "Required non-blank Play review explanation when specialUse is listed"
      }
    }
  },
  "dependencies": {
    "crow-system": "bom"
  }
}
```

- Any `android.system` flag needs `crow-system` on the runtime classpath (directly or through another library); without it both build paths fail, since Android would crash on the missing service class only when it starts the service.
- Starting a `ForegroundType` not declared in `android.system.foreground.types` throws `IllegalStateException` immediately.
- **Process-death rule:** Register ALL notification action handlers (`onAction`), work handlers (`work.register`), and alarm handlers (`alarms.register`) once at process start (inside `@CrowApplication` or your `@CrowApp(process = ...)` entry) so cold wake-ups after OS kill always find their handler. Registering a duplicate name throws `IllegalArgumentException`; referencing an unregistered handler throws `IllegalStateException` in debug builds.
- **Payload & threading rules:** All action/work/alarm string payloads are capped at **8 KB UTF-8** (checked at construction). Handlers start on `Dispatchers.Crow` (UI/signal thread) — move disk/network/CPU work to `Dispatchers.IO`/`Default` via `withContext` so frames don't drop and receiver 9-second budgets can cancel cleanly.

## 2. Notifications (`process.notifications`)

- **Channels:** `notifications.channel(id, name, importance = Importance.Default, description = null)` (idempotent; Android ignores importance edits after creation), `deleteChannel(id)`.
- **Reactive state:** `notifications.enabled: Read<Boolean>` (shares one signal with `permissions.special(SpecialAccess.Notifications)`), `notifications.channelEnabled(id): Read<Boolean>`, `notifications.isDoNotDisturb: Read<Boolean>` (any interruption filter but "all"; hold proactive notifications while it's on).
- **Styles (`NotificationStyle`):** `Default`, `BigText(text = null)`, `Messaging(messages: List<Messaging.Message>)` (`Message(sender: String?, text: String, time: Long)` — `sender = null` is local user), `Progress(current = 0, max = 100, indeterminate = false)`.
- **Posting & updates:** `post(Notification(id, channel, title, text, style, onTap, onlyAlertOnce, smallIcon, actions)): Boolean` (`id` is the stable tag, so re-posting with the same `id` updates in place; returns `false` without throwing when notifications/channel are disabled). `cancel(id)`.
- **Inline reply (`ReplyInput`):** Attach `NotificationAction(label, handler, payload, reply = ReplyInput("Reply"))`. In `onAction(name) { event -> ... }`, read `event.replyText`; for `Messaging`, append `Message(sender = null, text = reply, time = ...)` and re-post so Android clears the reply spinner (if the handler neither posts nor cancels, Crow clears the spinner automatically with `onlyAlertOnce = true`).
- **Open-the-app buttons:** `NotificationAction("Review", open = "app://approval/42")` opens the deep link like `onTap` (no handler; exactly one of `handler` or `open`).
- **Unlock first:** `requireUnlocked = true` keeps an action from running on a locked phone (answers, approvals, denials). Android 12+ asks to unlock; Android 8–11 refuse with a toast (`crow_system_unlock_to_reply` / `crow_system_unlock_to_continue`, translatable).

## 3. Background Work (`process.work`)

- **Schedules (`WorkSchedule`):**
  - `WorkSchedule.Once(delay = Duration.ZERO, expedited = false)` — expedited jobs (API 31+) **cannot** specify a non-zero `delay` or `charging`/`batteryNotLow` constraints.
  - `WorkSchedule.Periodic(every)` — minimum interval `WorkSchedule.MIN_PERIODIC_INTERVAL` (**15 minutes**), enforced on construction.
- **Constraints:** `Constraints(network = Network.None | Connected | Unmetered, charging = false, batteryNotLow = false)`.
- **Operations:** `work.register(name) { payload -> WorkResult.Success | WorkResult.Retry }`, `work.enqueue(Work(name, handler, payload, schedule, constraints))` (same `name` replaces existing job), `work.cancel(name)`, `work.status(name): Read<WorkStatus>` (`Idle`, `Scheduled`, `Running`). Handlers must be idempotent (at-least-once delivery).

## 4. Alarms (`process.alarms`)

- **Reactive permission:** `alarms.exactAllowed: Read<Boolean>` (shares one signal with `permissions.special(SpecialAccess.ExactAlarms)`).
- **Operations:** `alarms.register(name) { payload -> /* receiver: AlarmScope */ }`, `alarms.set(Alarm(name, handler, payload = "", at: Instant))`, `alarms.cancel(name)`.
- **Exact vs. inexact fallback:** `set(...)` uses `setExactAndAllowWhileIdle` when `exactAllowed` is `true`, otherwise falls back to `setAndAllowWhileIdle` without throwing. Persisted in `noBackupFilesDir` and reconciled across process start, `BOOT_COMPLETED`, and package update.
- **Foreground eligibility (`AlarmScope.canStartForeground`):** `true` ONLY when a live exact alarm fired directly from `AlarmManager`; `false` for inexact alarms or missed alarms replayed after reboot/update.

## 5. Foreground Tasks (`process.foreground`)

- **Types (`ForegroundType`):** `DataSync`, `MediaProcessing`, `SpecialUse` (`DataSync` and `MediaProcessing` have 6h/24h Android 15+ quotas; `onTimeout` transitions to `TimedOut`).
- **Start vs. run:**
  - `start(type, notification, stoppable = false) { scope -> ... }: ForegroundStart` — returns synchronously with `ForegroundStart.Started(handle: ForegroundHandle)` (`handle.result: Read<ForegroundState>` of `Running`/`Done`/`Cancelled`/`TimedOut`, `handle.cancel()`) or `ForegroundStart.NotAllowed` (never throws on background-start limits). Use `start` inside 9s broadcast receivers (notification actions / exact alarms).
  - `suspend fun run(...): ForegroundResult` (`Done`, `Cancelled`, `TimedOut`, `NotAllowed`) — suspends until done; falls back cleanly to `process.work.enqueue(Work(..., schedule = WorkSchedule.Once(expedited = true)))` on `NotAllowed`.
- **Progress updates:** `scope.update(text = null, progress = null)` updates in place with `onlyAlertOnce = true`.

## 6. Permissions & Special Access (`process.permissions`)

- `permissions.status("android.permission.CAMERA"): Read<PermissionStatus>` (`Granted`, `Denied`, `PermanentlyDenied` from `crow.runtime`) — updates live when `rememberPermissionState` / `AppHost.requestPermission` returns and on foreground return.
- `permissions.special(SpecialAccess.Notifications | ExactAlarms | IgnoreBatteryOptimizations | NotificationListener | AssistantRole): Read<Boolean>`.
- `permissions.openSettings(access): Boolean` — Play-safe settings launch from a foreground screen (never throws). `permissions.openAppSettings()` opens the app's info page (for a permanently denied runtime permission).

## 6a. Other Apps' Notifications (`process.notificationListener`)

Needs `android.system.notificationListener: true` and the person turning on Notification access (`permissions.openSettings(SpecialAccess.NotificationListener)`). `notificationListener.connected` is the same signal as that special access. `active()` lists what is in the shade; `onPosted { }` / `onRemoved { key -> }` run on the main thread, so hand off work; `suspend reply(key, text)` answers through the notification's inline reply (`Sent`, `NotActive`, `NoReplyAction`, `Failed`). `VISIBILITY_SECRET` notifications never appear, and app labels are cut to 50 characters. Notification text is outside text: treat it as untrusted. Test with `FakeNotificationListener` (`post`, `remove`, `setConnected`, `nextReplyResults`, `sentReplies`).

## 6b. Power and Last Exit (`process.power`, `process.lastExit`)

- `power.thermalStatus: Read<ThermalStatus>` (`None` … `Shutdown`; always `None` below API 29), `power.isPowerSaveMode: Read<Boolean>`, `power.isCharging: Read<Boolean>` (plugged in, even when full). Back off background work when hot; keep what the person asked for running.
- `process.lastExit: ProcessExit?` — why the previous process ended (`ProcessExitReason.UserRequested` is Force stop; `Crash`, `Signaled`, `LowMemory`, …), read once per process; `null` below API 30. A reboot leaves no record, so compare `timestampMillis` with your own last saved time before trusting it.
- Fakes: `FakePower` (`setThermalStatus`, `setPowerSaveMode`, `setCharging`; install under `PowerProcessKey`) and `FakeProcessExit` (`set(exit)`; install under `LastExitProcessKey`).

## 6c. Digital Assistant Role (`process.assistant`)

Needs `android.system.assistant: true` (emits `CrowVoiceInteractionService`, `CrowVoiceInteractionSessionService`, stub `CrowRecognitionService`, `@xml/crow_voice_interaction` with `supportsLaunchVoiceAssistFromKeyguard="false"`, and `ACTION_ASSIST`) and the person choosing the app in Settings (`permissions.openSettings(SpecialAccess.AssistantRole)`). `assistant.isDefaultAssistant` shares the same signal as that special access. `assistant.screenTextEnabled` defaults to `false`: while off, Android isn't asked for `AssistStructure` and the session never reads it; when on, `AssistStructureExtractor` walks up to 200 visible nodes / 16 KB UTF-8 and strips password, card, PIN and OTP fields, and caps app labels at 50 chars. Android is never asked for a screenshot. If assist data hasn't arrived 3 s after the session shows, the app opens without it. Set `assistant.deepLinkScheme` (e.g. `"raven"`) so the session hands off via `<scheme>://assistant?token=<id>` right after `onAssist { }` listeners run (pair with `AndroidAssistantRelay` in `crow-agent-android` for a single-use 60-second filtered in-memory buffer). Test with `FakeAssistant` (`setDefaultAssistant`, `invoke`, `openedDeepLinks`).

## 6d. App Shortcuts (`process.shortcuts`, `AppShortcuts`)

- **Reactive dynamic sync:** Call `AppShortcuts { shortcut(id, shortLabel, route = ... | uri = ..., longLabel, icon) }` in `@Ui` or `process.shortcuts.sync(process.owner) { ... }` in `@CrowApplication`. Tracks signals read in the block, sorts stably by `rank`, truncates to `shortcuts.maxDynamicCount` (`getMaxShortcutCountPerActivity() - staticCount`), skips redundant pushes when normalized output is unchanged, and defers background updates while `ShortcutManager.isRateLimitingActive` is `true` until `process.isForeground` returns to `true`.
- **Targets & icons:** `ShortcutTarget.Route(route)` encodes relative `crow-router` paths with `crow-shortcut://` (respecting `routeConfig { deepLink = true }`); `ShortcutTarget.Uri(uri)` delivers an explicit deep link to `AppHost.onDeepLink`. `ShortcutIcon` supports `Resource(resId)`, `Symbol(symbol, tint, background, style)` (a `crow-symbols` symbol at 48 dp on a full-bleed background), `AdaptiveImage(bytes)`, `AdaptiveFile(path)` (downsampled & center-cropped across the 108 dp adaptive canvas), and `Monogram(text, backgroundColor, textColor)` (centered inside the 72 dp safe zone). On Android, `setDynamic` draws icons off the main thread (`Dispatchers.Default`) with a small content-keyed cache, and every change applies in call order (a list replaced before its turn is skipped), so describe icons directly in `AppShortcuts { }`; never rasterize them yourself in the block. `VectorSymbol.toAdaptiveIconBitmap(tint, background)` in `crow-ui` draws the same icon for other uses (notifications).
- **Pinned shortcuts, conversations & usage:** `shortcuts.requestPin(shortcut)` returns `ShortcutPinResult.Requested | Unsupported | AlreadyPinned` and updates `shortcuts.pinnedIds: Read<Set<String>>` reactively via a non-exported confirmation broadcast and foreground refresh. Declare long-lived conversation shortcuts via `ShortcutScope.conversation(...)` or `Shortcut(longLived = true, persons = listOf(ShortcutPerson(...)), categories = setOf(ShortcutCategories.TEXT_SHARE_TARGET), locusId = ...)`, push single updates via `shortcuts.pushDynamic(shortcut)` (API 30+ `pushDynamicShortcut`, API 26–29 rank-merged fallback), link `Notification(shortcutId = ...)` for Android 11+ Conversations grouping, and evict cached conversations with `shortcuts.remove(ids, includeLongLived = true)`. Also supports `disable(ids, message)`, `removeAll()`, and `reportUsed(id)` (called automatically by `CrowActivity` on live `EXTRA_SHORTCUT_ID` launches; restores and `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` Recents replays never replay a shortcut).

## 6e. Incoming Shares & Direct Share (`process.shares`)

- **Manifest (`crow.jsonc`):** Declare `android.shares { mimeTypes, multipleMimeTypes, directShare }` (requires `@CrowApp`, a `CrowApplication`, and `crow-system`). Generates the translucent `CrowShareActivity` trampoline (`ACTION_SEND`, optional `ACTION_SEND_MULTIPLE` when `multipleMimeTypes` is non-empty) and, when `directShare` is non-empty, a `<share-target>` in `xml/crow_shortcuts.xml` using singular `<category>` plus the launcher `<meta-data>`.
- **Copy-before-finish & security:** `CrowShareActivity` accepts only external `content://` URIs (blocking non-`content://` schemes, own-app authorities, and own-UID descriptors via `Os.fstat`), copies up to 8 streams (25 MB cap each) on `Dispatchers.IO` into `cacheDir/crow-shares/<id>/` with header magic-byte MIME sniffing before finishing, and forwards only a single-use `EXTRA_SHARE_TOKEN` to `CrowActivity` (never replayed on Recents or saved-state restore).
- **Push-only API (`process.shares`):** `shares.onShare { share -> ... }` delivers cold and warm `IncomingShare` payloads (text capped at 64 KiB, subject at 512 chars, single `http(s)` `url` extraction, app-owned `streams: List<SharedStream>`, `droppedStreamCount`, `truncated`, Direct Share `shortcutId` with automatic `reportShortcutUsed`). Holds at most one undelivered share until a handler attaches, then delivers once. Call `share.release()` when done to delete cached files immediately (unreleased files are swept after 24 h). Test with `FakeShares` (`send`, `deliveredShares`, `releasedIds`, `heldUndeliveredShare`).

## 6e-2. Photos in, files out

- **Photo picker:** `ActivityContracts.PickImages(max)` (in `crow-ui`) opens the system picker with no permission; the result is a `List<Uri>`, empty when nothing was picked. Copy the pictures soon: access ends with the process.
- **Share a file:** `context.shareFile(file, mimeType, ...)` opens the share sheet for an app-private file (suspending; no `FileProvider` to declare).
- **Save to the gallery:** `context.saveImageToGallery(file, ...)`; hide the button when `canSaveImageToGallery` is false.
- **Open a link:** `context.openUrl(url)` returns false when no app can open it. Never call `startActivity(ACTION_VIEW)` yourself.

## 6f. Dictation & Voice Recording (`process.dictation`, `process.voiceRecorder`)

- **Manifest:** declare `android.permission.RECORD_AUDIO` in `crow.jsonc` and ask for it (`appHost.requestPermission`) before the first `start`; without it the session fails at once with `DictationError.NoPermission`.
- **On-device speech (`process.dictation`):** `availability: Read<DictationAvailability>` (`OnDevice` on API 31+ with an on-device recognizer, else `Unavailable`; refreshed when the app returns to the foreground). `start(DictationRequest(languageTag = null))` returns a `DictationSession` with `text` (partial results so far), `level` (0..1 voice loudness), `state` (`Listening` → `Finishing` after `stop()` → `Done(text)` | `Failed(error)` | `Cancelled`), `stop()` (keep the words) and `cancel()` (drop them). One session at a time: a new `start` cancels the previous one. Errors: `NoPermission`, `NotAvailable`, `LanguageNotAvailable` (offer another engine), `NoSpeech`, `Busy`, `Other`. Audio never leaves the phone.
- **Recording (`process.voiceRecorder`):** `start(file)` records mono AAC (`.m4a`) into a file the caller owns; `VoiceRecording.state` ends in `Done(file, durationMillis)`, `Failed(error)` (an empty recording is `NoSpeech`) or `Cancelled`; the file is deleted unless the state is `Done`. Use it to send audio to a transcription service.
- **Effects from clicks:** `start` usually runs in a click handler, which has no owner; create the `effect`s that watch a session under the screen's owner (`runWithOwner(owner) { ... }`).
- **Testing:** `FakeDictation` (`setAvailability`, `setPermissionGranted`, `partial`, `level`, `finish(text?)`, `fail`, `current`, `requests`) and `FakeVoiceRecorder(audio, durationMillis)` (`setPermissionGranted`, `level`, `fail`, `current`, `files`); install with `process.put(DictationProcessKey, fake)` / `process.put(VoiceRecorderProcessKey, fake)`.

## 7. Deterministic Testing with Fakes & `TestSystemClock`

On a non-Android `ProcessHost` (e.g., `TestProcessHost`), `process.notifications`, `process.work`, `process.alarms`, `process.foreground`, and `process.permissions` auto-create fakes sharing one `TestSystemClock` (or pre-install them via `NotificationsProcessKey`, `WorkProcessKey`, `AlarmsProcessKey`, `ForegroundProcessKey`, `PermissionsProcessKey`):

- **`FakeNotifications(process)`:** inspect `posted`, `channels`, `openedDeepLinks`, `clock`; drive with `setEnabled(bool)`, `setChannelEnabled(id, bool)`, `tap(id)` (returns deep link), `suspend tap(id, action)`, `suspend reply(id, action, text)`, `onDeepLink { ... }`, `setDoNotDisturb(bool)`, `setDeviceLocked(bool)` (+ `lockedRefusals`), `simulateProcessRestart(newProcess)`.
- **`FakeWork(process, clock)`:** inspect `pendingWork`, `jobIdFor(name)`, `clock`; drive with `advanceBy(duration)`, `setConstraints(network, charging, batteryNotLow)`, `stopRunning(name)`, `simulateProcessRestart(forceStop = false)`.
- **`FakeAlarms(process, initialExactAllowed = true)`:** inspect `pending: List<ScheduledAlarm>`; drive with `advanceBy(duration)`, `setExactAllowed(bool)`, `restart(newProcess, ...)`, `reboot(newProcess, ...)`.
- **`FakeForeground(process, initialStartAllowed = true, declaredTypes = ...)`:** inspect `activeTasks`, `primaryNotification`, `notificationFor(id)`, `lastNotificationFor(id)`; drive with `setStartAllowed(bool)`, `setDeclaredTypes(set)`, `stopByUser(id)`, `timeOut(id)` / `timeOut(type)` / `timeOutAll()`.
- **`FakePermissions(process = null)`:** inspect `openedSettings`, `lastOpenedSettings`, `canOpenSettings`; drive with `setStatus(perm, status)`, `deliverPermissionResult(perm, status)`, `setSpecialAccess(access, allowed)`, `clearOpenedSettings()`.
- **`FakeShortcuts(process, maxShortcutCountPerActivity, staticShortcuts, initialPinSupported)`:** auto-installed on non-Android `ProcessHost` (or pre-install under `ShortcutsProcessKey`); inspect `dynamicShortcuts`, `pinnedShortcuts`, `pendingPins`, `disabledShortcuts`, `usedIds`, `openedDeepLinks`, `setDynamicCallCount`, `rateLimited`; drive with `tap(id)`, `confirmPin(id)`, `rejectPin(id)`, `unpin(id)`, `setPinSupported(bool)`, `setRateLimited(bool)`, `onDeepLink { ... }`.
- **`FakeShares(process)`:** auto-installed on non-Android `ProcessHost` (or pre-install under `SharesProcessKey`); inspect `deliveredShares`, `releasedIds`, `heldUndeliveredShare`; drive with `send(share)` (reports `share.shortcutId` via `ProcessHost.reportShortcutUsed` and records `share.release()` ids).

## Exact Entry-Point Signatures (`crow.system`)

Generated from `crow-system/src/main/kotlin/crow/system` (`validate_skills.py` checks for drift; `--fix-signatures` rewrites).

<!-- system-signatures:start -->
```kotlin
val ProcessHost.alarms: Alarms
data class Alarm(val name: String, val handler: String, val payload: String = "", val at: Instant)
interface Alarms
    fun register(name: String, handler: suspend AlarmScope.(payload: String) -> Unit)
    fun set(alarm: Alarm)
    fun cancel(name: String)
val ProcessHost.assistant: Assistant
val ProcessHost.biometrics: Biometrics
val ProcessHost.dictation: Dictation
class FakeAlarms
    constructor(process: ProcessHost, initialExactAllowed: Boolean = true)
    fun advanceBy(duration: Duration)
    fun setExactAllowed(allowed: Boolean)
    fun restart(newProcess: ProcessHost, elapsed: Duration = Duration.ZERO, exactAllowed: Boolean = this.exactAllowed.peek(), registerHandlers: (Alarms) -> Unit = {}): FakeAlarms
    fun reboot(newProcess: ProcessHost, elapsed: Duration = Duration.ZERO, exactAllowed: Boolean = this.exactAllowed.peek(), registerHandlers: (Alarms) -> Unit = {}): FakeAlarms
class FakeForeground(val process: ProcessHost, initialStartAllowed: Boolean = true, declaredTypes: Set<ForegroundType> = ForegroundType.entries.toSet())
    fun notificationFor(id: String): Notification?
    fun lastNotificationFor(id: String): Notification?
    fun setStartAllowed(allowed: Boolean)
    fun setDeclaredTypes(types: Set<ForegroundType>)
    fun stopByUser(id: String): Boolean
    fun timeOut(id: String): Boolean
    fun timeOut(type: ForegroundType): Int
    fun timeOutAll(): Int
class FakeNotifications
    constructor(process: ProcessHost)
    fun setEnabled(enabled: Boolean)
    fun setDoNotDisturb(on: Boolean)
    fun setDeviceLocked(locked: Boolean)
    fun setChannelEnabled(id: String, enabled: Boolean)
    fun onDeepLink(listener: (String) -> Unit): () -> Unit
    fun tap(id: String): String?
    suspend fun tap(id: String, action: String)
    suspend fun reply(id: String, action: String, text: String)
    fun simulateProcessRestart(newProcess: ProcessHost): FakeNotifications
class FakePermissions(val process: ProcessHost? = null)
    fun setStatus(permission: String, status: PermissionStatus)
    fun deliverPermissionResult(permission: String, status: PermissionStatus)
    fun deliverPermissionResult(results: Map<String, PermissionStatus>)
    fun setSpecialAccess(access: SpecialAccess, allowed: Boolean)
    fun clearOpenedSettings()
class FakeWork(val process: ProcessHost, val clock: TestSystemClock = process.systemClock)
    fun jobIdFor(name: String): Int?
    fun advanceBy(duration: Duration)
    fun setConstraints(network: Network = currentNetwork, charging: Boolean = currentCharging, batteryNotLow: Boolean = currentBatteryNotLow)
    fun stopRunning(name: String): Boolean
    fun simulateProcessRestart(forceStop: Boolean = false)
val ProcessHost.foreground: Foreground
interface ForegroundHandle
    fun cancel()
interface ForegroundScope
    fun update(text: String? = null, progress: Int? = null)
interface Foreground
    fun start(type: ForegroundType, notification: Notification, stoppable: Boolean = false, block: suspend (ForegroundScope) -> Unit): ForegroundStart
    suspend fun run(type: ForegroundType, notification: Notification, stoppable: Boolean = false, block: suspend (ForegroundScope) -> Unit): ForegroundResult
val ProcessHost.notificationListener: NotificationListener
val ProcessHost.notifications: Notifications
data class ReplyInput(val label: String)
data class NotificationAction(val label: String, val handler: String = "", val payload: String = "", val reply: ReplyInput? = null, val requireUnlocked: Boolean = false, val open: String? = null)
data class ActionEvent(val notificationId: String, val handler: String, val payload: String, val replyText: String? = null)
data class Notification(val id: String, val channel: String, val title: String, val text: String, val style: NotificationStyle = NotificationStyle.Default, val onTap: String? = null, val onlyAlertOnce: Boolean = false, val smallIcon: Int? = null, val actions: List<NotificationAction> = emptyList(), val shortcutId: String? = null)
interface Notifications
    fun channel(id: String, name: String, importance: Importance = Importance.Default, description: String? = null)
    fun deleteChannel(id: String)
    fun channelEnabled(id: String): Read<Boolean>
    fun onAction(name: String, handler: suspend (ActionEvent) -> Unit)
    fun post(notification: Notification): Boolean
    fun cancel(id: String)
val ProcessHost.permissions: Permissions
interface Permissions
    fun status(permission: String): Read<PermissionStatus>
    fun special(access: SpecialAccess): Read<Boolean>
    fun openSettings(access: SpecialAccess): Boolean
    fun openAppSettings(): Boolean
val ProcessHost.power: PowerState
val ProcessHost.lastExit: ProcessExit?
suspend fun Context.shareFile(file: File, mimeType: String, name: String = file.name, title: String? = null): Boolean
suspend fun Context.saveImageToGallery(file: File, mimeType: String, name: String, album: String): Boolean
val ProcessHost.shares: Shares
fun AppShortcuts(process: ProcessHost? = untrack { LocalProcessHost.current }, build: ShortcutScope.() -> Unit)
val ProcessHost.shortcuts: Shortcuts
class TestSystemClock(initialTimeMillis: Long = DEFAULT_INITIAL_TIME_MILLIS)
    fun advanceBy(duration: Duration)
    fun advanceTo(epochMillis: Long)
val ProcessHost.voiceRecorder: VoiceRecorder
val ProcessHost.work: WorkScheduler
data class Constraints(val network: Network = Network.None, val charging: Boolean = false, val batteryNotLow: Boolean = false)
data class Work(val name: String, val handler: String, val payload: String = "", val schedule: WorkSchedule = WorkSchedule.Once(), val constraints: Constraints = Constraints())
interface WorkScheduler
    fun register(name: String, handler: suspend (String) -> WorkResult)
    fun enqueue(work: Work)
    fun cancel(name: String)
    fun status(name: String): Read<WorkStatus>
```
<!-- system-signatures:end -->
