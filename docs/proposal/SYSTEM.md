# crow-system: notifications, background work, foreground work

Status: maintainer design, 2026-11-30, revised the same day after Gemini's review (all must-fix and should-fix findings folded in; see "Changes after review" at the end). It closes the ROADMAP Phase 1 item "Native Android platform capabilities via `ProcessHost`" and is what Raven's R6 and R8 ([RAVEN.md](RAVEN.md)) need. Any Crow app can use it: a chat app that notifies, a fitness app that syncs at night, a downloader.

## What exists, what's missing

Already shipped, kept as is:
- **Runtime permissions:** `AppHost.requestPermission(s)`, `awaitPermission(s)`, `PermissionState` and `rememberPermissionState` (APP-HOST.md §4.4), with `PermanentlyDenied` from `shouldShowRequestPermissionRationale`.
- **System config signals:** `SystemConfig` (dark theme, font scale, density, layout direction, reduced motion, locale, display corners); `isNetworkConnected()`; IME signals.
- **Process scope:** `ProcessHost` (`isForeground`, `owner`, `ProcessKey` capabilities), `ProcessHost.secrets`, the generated `CrowApplication`.

Missing, and what this document adds:
1. **Notifications:** channels, posting, updating, actions, inline reply, tap to open.
2. **Background work:** jobs that run later or periodically, with constraints, surviving process death and reboot.
3. **Alarms:** wake-ups at a time ("remind me at 9:00").
4. **Foreground work:** long work that keeps running with a notification while the app is closed.
5. **Permission status without a screen:** reading grants and special access from process code, reactively.

## Principles

1. **Handlers by name, registered at process start.** A notification action, a job or an alarm can fire after the process died. Closures don't survive that, so the app registers named handlers in its process entry. The OS wakes the process, `CrowApplication` runs the entry, the handlers exist, then the event is delivered.
   - Registering the same name twice throws.
   - In debug builds, `post`, `enqueue` and `set` throw at the call site if the handler isn't registered, so typos fail where they're written.
   - On delivery, an unknown name (say, a job left over from an older build) is logged, its job or alarm is cancelled, and it's dropped. Never a crash loop.
2. **Payloads are a `String`**, at most 8 KB of UTF-8, checked at the call site (`IllegalArgumentException`). Apps encode it however they like (`crow-schema`, `StoreCodec`, JSON). Typed objects in Android extras break across app updates; a string doesn't.
3. **What Play reviews, the app declares; plumbing ships by itself.**
   - In `crow-system`'s own manifest, merged by both build paths: the receivers and the job service (all `exported="false"`; the job service guarded by `BIND_JOB_SERVICE`), plus `POST_NOTIFICATIONS` and `RECEIVE_BOOT_COMPLETED`, which are ordinary permissions with no Play declaration.
   - Opt-in in `crow.jsonc`, added by a `CrowSystemManifestContributor` (like `CrowMediaManifestContributor`): `SCHEDULE_EXACT_ALARM`, and the foreground service with its types, `FOREGROUND_SERVICE_*` permissions and the `specialUse` property. The foreground service is never in the library manifest, because the two build paths merge duplicate `<service>` entries differently.
4. **A `CrowApplication` is required.** Background wake-ups need a process entry. A Tier 1 app (no `CrowApplication`, APP-PROCESS.md) that turns on `android.system` fails at build time with a message saying how to add one; at runtime, receivers and services log a clear error if there's no process host.
5. **Platform APIs only, no AndroidX** (as with `NetworkMonitor` and `CrowActivity`): `NotificationManager`, `JobScheduler`, `AlarmManager`, `Service`. On minSdk 26 these cover what we need.
6. **Reactive where it's state, suspend where it's an action.** Statuses are `Read<T>`; posting, enqueueing and running are plain or `suspend` calls.
7. **A test double for everything**, in `crow-system` itself, used automatically on a non-Android `ProcessHost` (as `ProcessHost.secrets` falls back to `InMemorySecretStore`).
8. **Smallest surface.** Only what a real user needs now (Raven and the chat app). Process code reaches everything through `ProcessHost`; there are no separate `@Ui` wrappers (`LocalProcessHost.current` is one line).

## Module

**`crow-system`**, an Android library. It isn't UI, so it doesn't belong in `crow-ui`; it needs Android, so it can't be JVM. Its public API depends only on `crow-runtime` and `crow-signals`; it uses `crow-ui` as an `implementation` dependency for `androidContext` and the Android `ProcessHost`. Moving the Android process host out of `crow-ui` would churn the generator and `crow-ui`'s API with no second user, so it stays. Each capability is a `ProcessHost` extension backed by a `ProcessKey`, like `ProcessHost.secrets`. It joins the core module list.

## 1. Notifications

```kotlin
// In the process entry: channels and handlers.
process.notifications.channel(
    id = "messages", name = "Messages", importance = Importance.High,
    description = "Replies from your ravens",
)
process.notifications.onAction("reply") { event ->          // suspend
    val text = event.replyText ?: return@onAction
    inbox.add(event.payload, text)
}

// Anywhere in process code.
process.notifications.post(
    Notification(
        id = "raven:primary",                 // stable string id; posting it again updates it
        channel = "messages",
        title = "Huginn",
        text = "Your flight moved to 14:20. Rebook?",
        style = NotificationStyle.Messaging(messages = recent),   // Message(sender: String?, text, time); sender null = you
        onTap = "raven://agent/primary",      // deep link
        onlyAlertOnce = true,                 // updates don't buzz again
        actions = listOf(
            NotificationAction("Rebook", handler = "rebook", payload = flightId),
            NotificationAction("Reply", handler = "reply", payload = "primary", reply = ReplyInput("Message")),
        ),
    ),
)
process.notifications.cancel("raven:primary")
process.notifications.deleteChannel("raven:shopping")      // when a raven is deleted
val allowed: Read<Boolean> = process.notifications.enabled
```

- **Ids:** the string is the notification tag and the int id is fixed at `0`. No id table.
- **Small icon:** Android rejects a notification without one. The default is the app's `ic_notification` drawable if it exists, otherwise its launcher icon; `Notification.smallIcon` overrides it.
- **Styles:** `Default`, `BigText`, `Messaging`, `Progress(current, max, indeterminate)`. `Messaging` uses `android.app.Person` on API 28+ and the plain-text form on 26–27.
- **Channels** can be created at any time and are re-created idempotently on every process start. Android ignores later importance changes; that's documented on `channel`. `channelEnabled(id): Read<Boolean>` shows whether the user blocked one.
- **Actions:**
  - Each action is a `PendingIntent` to `CrowNotificationReceiver` with an explicit intent and a unique data URI (`crow-notif://action/<id>/<index>`). That matters because `PendingIntent` identity ignores extras.
  - Plain actions are `FLAG_IMMUTABLE`. Reply actions are `FLAG_MUTABLE`, which `RemoteInput` needs, and which Android 14 only allows on explicit intents.
  - The receiver uses `goAsync()` and runs the handler with a 9-second budget. `finish()` always runs, in `finally`. Longer work hands off to `foreground.start` (§4) or `work.enqueue` (§2).
  - The handler gets `ActionEvent(notificationId, handler, payload, replyText)`.
- **Inline reply:** Android shows a spinner until the notification is posted again. If the handler doesn't post or cancel that id itself, the receiver recovers the live notification (`activeNotifications` plus `Notification.Builder.recoverBuilder`, which works even after process death), sets only-alert-once, adds the reply to the remote-input history for non-messaging styles, and posts it again. For `Messaging`, handlers should append the reply as a message from you; the KDoc says so.
- **Tap to open:** `PendingIntent.getActivity` straight to the app's activity (Android 12+ forbids opening an activity from a receiver), with `SINGLE_TOP | CLEAR_TOP` and a one-time token. `CrowActivity` delivers a notification tap's deep link even when the activity is recreated with saved state, which it skips today for ordinary relaunches (APP-HOST decision #4 still holds for those).
- **Enabled state:** `POST_NOTIFICATIONS` on Android 13+ (requested with the existing `rememberPermissionState`), the app-level switch, and per-channel blocking. These refresh on the block-state broadcasts (API 28+) and when the app comes to the foreground. Posting while not allowed returns `false` and logs; it never throws.

## 2. Background work

```kotlin
// Process entry: the handler.
process.work.register("sync") { input ->                       // suspend (String) -> WorkResult
    if (api.sync(input)) WorkResult.Success else WorkResult.Retry
}

// Anywhere: schedule it.
process.work.enqueue(
    Work(
        name = "sync",                   // unique; enqueueing the same name again replaces it
        handler = "sync",
        payload = "",
        schedule = WorkSchedule.Periodic(every = 6.hours),     // or WorkSchedule.Once(delay = 10.minutes)
        constraints = Constraints(network = Network.Unmetered, charging = true, batteryNotLow = false),
    ),
)
process.work.cancel("sync")
val status: Read<WorkStatus> = process.work.status("sync")     // Idle, Scheduled, Running
```

- **Built on `JobScheduler`**, persisted across reboot (`setPersisted`).
- **`Once` and `Periodic` are separate** because `JobInfo` rejects a start delay on a periodic job (corrected after S3: a backoff policy is allowed, and JobScheduler's default is already 30 s exponential). `Periodic` must be at least 15 minutes (checked at the call site). `Retry` on a `Once` job backs off exponentially from 30 s; on a periodic job it asks JobScheduler to reschedule with its default backoff.
- **Job ids:** a persisted `name → Int` counter in `noBackupFilesDir`, starting at `0x4352_0000` to stay clear of other code's ids. Android caps an app at about 100 scheduled jobs and 500 alarms; the KDoc says so.
- **Running:** `CrowJobService.onStartJob` launches the handler in the process scope. `onStopJob` (constraints lost, quota, timeout) cancels the coroutine and asks for a reschedule.
- **Replace semantics only.** Each run carries a generation number, so a replaced run that's still finishing can't overwrite the new one's status. No chaining and no other policies until someone needs them.
- **Status** is reactive. On every process start it's seeded from `JobScheduler.getPendingJob`, so it's right after a force-stop, which cancels every job.
- **Timing is the system's call.** App standby buckets, Doze and quotas can delay jobs by hours; the KDoc says so. An urgent job (Raven's fallback when foreground work is `NotAllowed`) uses `Once(expedited = true)` on API 31+.

## 3. Alarms

```kotlin
process.alarms.register("raven-timer") { payload -> wakeInbox(payload) }   // suspend, short
process.alarms.set(Alarm(name = "timer:42", handler = "raven-timer", payload = "42", at = instant))
process.alarms.cancel("timer:42")
val exactAllowed: Read<Boolean> = process.alarms.exactAllowed
```

- **Exact when allowed, otherwise inexact.** `setExactAndAllowWhileIdle` when exact alarms are allowed (wrapped so a `SecurityException` from a just-revoked grant falls back), otherwise `setAndAllowWhileIdle`, which Doze can delay by about 9 minutes. Setting an alarm never fails for lack of permission.
- **Each alarm is a `PendingIntent`** to `CrowAlarmReceiver` with an explicit intent and a unique data URI (`crow-alarm://<name>`), `FLAG_IMMUTABLE`.
- **A persisted table** of pending alarms lives in `noBackupFilesDir`. Android drops alarms on reboot, app update, force-stop and exact-alarm revocation, so the table is reconciled with `AlarmManager` on every process start, on `BOOT_COMPLETED` and on `MY_PACKAGE_REPLACED`. Alarms whose time passed while they were lost fire once, spread out rather than crammed into one receiver call.
- **Exact alarms are opt-in:** `"android": { "system": { "exactAlarms": true } }` in `crow.jsonc` adds `SCHEDULE_EXACT_ALARM`.
  - On Android 14+ that's denied by default, so the user has to allow it (`permissions.openSettings(SpecialAccess.ExactAlarms)`).
  - Android sends a broadcast when it's granted but not when it's revoked (it kills the app instead). So the grant broadcast upgrades pending alarms to exact, and the start-up reconcile downgrades them after a revoke.
  - `USE_EXACT_ALARM`, which needs no grant but Play allows only for alarm and calendar apps, is not offered.
- **Handlers** run in the receiver with the same 9-second budget. Only an **exact** alarm firing lets the handler start foreground work (§4). An inexact alarm doesn't, and neither does a missed alarm fired at boot: Android 15+ forbids starting most foreground-service types from `BOOT_COMPLETED`. Such handlers use `work.enqueue(Once(expedited = true))`.
- **Direct boot is out of scope** (`directBootAware="false"`): after a reboot, alarms resume at the first unlock.

## 4. Foreground work

```kotlin
val start = process.foreground.start(
    type = ForegroundType.DataSync,
    notification = Notification(id = "job:sync", channel = "work", title = "Syncing messages",
                                style = NotificationStyle.Progress(0, 100)),
    stoppable = true,                          // adds a Stop action that cancels the block cleanly
) { task ->                                    // suspend ForegroundScope.() -> Unit
    for (p in 0..100) { syncPage(p); task.update(text = "Page $p of 100", progress = p) }
}
// ForegroundStart.Started(handle) | NotAllowed
// handle.result: Read<ForegroundState> (Running, Done, Cancelled, TimedOut); handle.cancel()

val result = process.foreground.run(type, notification) { task -> … }   // suspend: start + await
```

- **`start` calls `startForegroundService` synchronously**, inside the caller's permission window, and returns at once with `Started(handle)` or `NotAllowed`. That's what a notification action or an exact alarm needs: they get a short window to start foreground work, and awaiting a long block there would blow their 9-second budget. `run` is the suspending convenience for callers that can wait (a screen, a job); cancelling the caller cancels the task.
- **`NotAllowed` is a normal result, not an exception.** Android 12+ refuses most starts from the background. Allowed cases include the app being in front, a notification-action tap and an exact alarm firing. The caller falls back to `work.enqueue`.
- **One `CrowForegroundService`** hosts every running task.
  - The service always calls `startForeground` in `onStartCommand`, even if the task already ended, because Android crashes the app otherwise. It returns `START_NOT_STICKY`.
  - The service's own notification uses the reserved id `1` with no tag, because `startForeground` rejects id `0`. Task notifications are mapped onto it: the first running task's notification is the service's, the others are posted normally.
  - When the primary task ends, the next one's notification is promoted and the declared type set is recomputed. When the last task ends, the service stops.
  - It uses `FOREGROUND_SERVICE_IMMEDIATE` (API 31+) so the notification shows at once.
- **Types:**
  - Declared in `crow.jsonc`: `"android": { "system": { "foreground": { "types": ["dataSync", "specialUse"], "specialUseReason": "One sentence for Play review" } } }`. `specialUseReason` is required exactly when `specialUse` is listed.
  - The contributor adds the service, the matching `FOREGROUND_SERVICE_*` permissions, and the `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property.
  - Starting an undeclared type is an error at once, checked against the installed service info.
  - Version 1 supports `dataSync`, `specialUse` and (for later media work) `mediaProcessing`. `shortService` waits for a user: its timeout rules don't mix safely with long tasks on one service.
- **Time limits:** `dataSync` is capped at 6 hours a day on Android 15+. `onTimeout` (both the API 34 and the API 35 forms) cancels the matching tasks with `TimedOut` and stops the service at once, because Android crashes an app that doesn't.
- **Stopping:**
  - The `Stop` action (`stoppable = true`) gives a clean `Cancelled`.
  - Android 13+'s Active Apps "Stop" kills the whole process. Nothing runs after that; the KDoc says so plainly.
  - On Android 14+ the user can swipe the notification away; the work keeps running.
- **Notifications off:** foreground work doesn't depend on `notifications.enabled`. Android runs it even when `POST_NOTIFICATIONS` is denied; the notification just isn't shown.

## 5. Permission status without a screen

```kotlin
val camera: Read<PermissionStatus> = process.permissions.status("android.permission.CAMERA")
val exact: Read<Boolean> = process.permissions.special(SpecialAccess.ExactAlarms)
val opened: Boolean = process.permissions.openSettings(SpecialAccess.IgnoreBatteryOptimizations)   // from a screen
```

- **A small hook in `crow-runtime`:** `AppHost` reports every permission result to `ProcessHost` (a pure-JVM observer). `crow-system` listens, so `status(...)` updates the moment a dialog closes. Android's permission dialog doesn't stop the activity, so `isForeground` alone would miss it. `PermanentlyDenied` is remembered process-wide through the same hook.
- **Statuses also refresh** when the app returns to the foreground (the user changed something in Settings).
- **Requests still need a screen:** the dialog shows over an activity, so requesting stays on `AppHost` (`rememberPermissionState`). Background code that needs a grant posts a notification whose tap opens the screen that asks.
- **`PermanentlyDenied` can't be known before asking.** Android doesn't say; that's documented, not papered over.
- **`SpecialAccess` is a closed enum:** `Notifications`, `ExactAlarms`, `IgnoreBatteryOptimizations`.
  - `Notifications` is the same signal as `notifications.enabled`, and `ExactAlarms` the same as `alarms.exactAllowed`, so they can't drift.
  - Battery optimisation opens the Play-safe `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` list. The direct "allow" dialog needs `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, which Play restricts.
  - Exact-alarm settings exist from API 31 (always allowed before).
  - `openSettings` returns `false` when it couldn't open, for example from the background.
  - Raven's notification listener and accessibility service expose their own status signals in `crow-agent-android`.

## Threading and process death

- **Handlers start on `Dispatchers.Crow`** (the graph thread), so they may write signals directly. That thread is also the UI thread: any disk, network or heavy CPU work must move to `Dispatchers.IO` or `Default`, or it drops frames. Blocking code in a receiver also can't be interrupted by the 9-second timeout. The KDoc of every `register` says this first.
- **The process scope** is a `SupervisorJob` tied to `ProcessHost.owner`. A failing handler is logged and fails only its own job or event.
- **Cold starts:** when the OS wakes a dead process for a job, an alarm or an action, `CrowApplication.onCreate` runs the process entry before delivery. The UI isn't started.
- **Guarantees:**
  - A job runs at least once per enqueue. It may run twice after a crash mid-run, so handlers must be idempotent (the KDoc on `register` says so).
  - An alarm fires at most once per `set`.
  - An action fires once per tap.

## Testing

- `FakeNotifications`, `FakeWork`, `FakeAlarms`, `FakeForeground` and `FakePermissions` share one `TestSystemClock`, so an alarm that enqueues delayed work stays in step.
- Tests can:
  - read what's posted;
  - `tap(id)` to fire the deep link, `tap(id, action)`, `reply(id, action, text)`, and check that the spinner was cleared;
  - `advanceBy(duration)` to fire due alarms and jobs, and flip constraints;
  - `setExactAllowed(false)` to watch alarms downgrade;
  - make a foreground start return `NotAllowed`, time a task out, or stop it the way a user does, and read the updated notification text;
  - check which settings screen `openSettings` opened;
  - simulate a process restart: handlers registered again, persisted jobs and alarms kept.
- Android behaviour is checked on an emulator:
  - receiver `goAsync`;
  - job stop and reschedule (`adb shell cmd jobscheduler run`);
  - re-arming on boot (`am broadcast`) and after an update;
  - exact-alarm grant and revoke;
  - the inline-reply spinner after a process kill;
  - a notification tap after process death;
  - foreground timeouts on API 34 and 35 images.

## Slices

| Slice | What |
|---|---|
| S1 | Module skeleton, process scope, handler registry, the permission hook in `crow-runtime`, `crow.jsonc` `android.system` keys in both build paths (`checkBuildParity`) and the build-time `CrowApplication` check, the shared fake clock |
| S2 | Notifications (channels, post, update, cancel, actions, inline reply, tap after process death, enabled state) |
| S3 | Background work (JobScheduler, schedules, constraints, retry, expedited, reboot, force-stop seeding) |
| S4 | Alarms (exact and inexact, grant and revoke, reconcile on start, boot and update) |
| S5 | Foreground work (service, types, `start`/`run`, `NotAllowed`, timeouts, Stop action) |
| S6 | Permission status and special access without a screen |

S1 first; S2–S6 can run in parallel after it. The showcase gets a small "System" studio exercising each one on a device. Each slice: line-by-line review, targeted mutants, emulator check.

## Changes after review

Gemini reviewed the first draft on 2026-11-30. Taken in full: foreground `start` that returns at once (for receivers) plus `run`; separate `Once`/`Periodic` schedules (`JobInfo` rejects a periodic job with a delay or backoff); the reserved foreground notification id and the service rules (`startForeground` always, `START_NOT_STICKY`, both `onTimeout` forms, promotion when the primary task ends); `shortService` dropped from version 1; the foreground service only through the manifest contributor, with the `specialUse` property and a homogeneous `crow.jsonc` shape; exact-alarm grant and revoke handling and reconcile on every start; no foreground start from inexact or boot-time alarms; explicit intents, unique data URIs and correct mutability flags; a default small icon; only-alert-once and `recoverBuilder` for the reply spinner; notification taps delivered after process death; the permission hook in `crow-runtime`; the Play-safe battery settings screen; call-site handler checks instead of delivery crashes; the `CrowApplication` requirement; a persisted job-id counter and generation-guarded status; `deleteChannel`, text updates on foreground tasks, `batteryNotLow` and `expedited`; one shared fake clock and the missing test hooks; no `@Ui` wrappers; a closed `SpecialAccess`.
