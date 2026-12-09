# Proposal: Receiving Shares & Direct Share Targets (SH6)

Status: design reviewed, 2026-12-08 (§10 overrides the sections above where they differ) · Closes SH6 of [SHORTCUTS.md](SHORTCUTS.md) (§8, §10 decision 5) · Touches: `crow-runtime`, `crow-ui`, `crow-system`, `crow-codegen`, `crow-build`, `build-logic`, `crow-agent`, `apps/showcase`, `apps/raven`

---

## 1. Goals & Layering

Receiving shares lets a Crow app accept text, URLs, and single or multiple streams (`content://` URIs) from Android's Share sheet (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`) and surface SH4 conversation shortcuts in Android 10+'s Direct Share row — using platform APIs only (minSdk 26, zero AndroidX).

`SHORTCUTS.md` §10 decision 5 removed `android.shareTargets` from SH1 because a `<share-target>` never shows unless the target activity declares a matching `ACTION_SEND` filter, and the app needs a safe runtime API to receive the payload. SH6 designs both halves together:

- **Runtime handoff bridge (`crow-runtime` + `crow-ui`):** A minimal platform-free token bridge (`ShareHandoff.kt`, mirroring `ShortcutUsage.kt`) lets `CrowActivity` hand a live, one-shot `EXTRA_SHARE_TOKEN` to `crow-system` without adding a reverse dependency from `crow-ui` to `crow-system` or putting `ACTION_SEND` / `ContentResolver` parsing into `crow-ui`.
- **Primitive (`crow-system`):** `ProcessHost.shares: Shares` (backed by `SharesProcessKey`), matching `process.shortcuts`, `process.notifications`, and `process.assistant`. Exposes push delivery (`onShare`), pull state (`pending: Read<IncomingShare?>` + `consume`), and off-thread, size-capped stream copying (`copyToFile`, `readBytes`). Automatically installs `FakeShares` on non-Android `ProcessHost`s (`TestProcessHost`).
- **Trampoline receiver (`crow-system` + `crow-codegen`):** `crow.system.CrowShareActivity` (exported only when `android.shares` is declared in `crow.jsonc`, never in `crow-system`'s library manifest) sanitizes the incoming share, stages it under a single-use token, forwards granted `content://` URIs to the `@CrowApp` launcher activity, and finishes.
- **Static config (`crow-codegen`, both build paths):** `android.shares` (intent filters) and `android.shareTargets` (`<share-target>` XML in `res/xml/crow_shortcuts.xml`) in `crow.jsonc`, validated in lockstep by `ManifestValidator` and `CrowManifestSchema`, emitted identically by Gradle (`build.crow.app`) and `crow-build`, and verified by `gradle checkBuildParity` ([BUILD-PATHS.md](BUILD-PATHS.md) §4).

---

## 2. Incoming-Share API (`crow-system`)

Kotlin explicit-API style, package `crow.system`:

```kotlin
/**
 * One binary or file item attached to an incoming Android share (`ACTION_SEND` /
 * `ACTION_SEND_MULTIPLE`).
 *
 * Only sender-granted `content://` URIs outside this app's own authorities reach app code.
 * Treat [declaredMimeType], [displayName], and [reportedSizeBytes] as untrusted sender input.
 * Copy bytes via [Shares.copyToFile] or [Shares.readBytes] while the activity is alive, because
 * Android revokes temporary `FLAG_GRANT_READ_URI_PERMISSION` grants when the activity finishes.
 */
public data class SharedStream(
    /** Sender-granted `content://` URI string. */
    public val uri: String,
    /** MIME type from `ContentResolver.getType` or the share intent (untrusted). */
    public val declaredMimeType: String?,
    /** Best-effort sanitized `OpenableColumns.DISPLAY_NAME` (untrusted; path separators stripped). */
    public val displayName: String? = null,
    /** Reported `OpenableColumns.SIZE` in bytes, or `null` if unknown (untrusted). */
    public val reportedSizeBytes: Long? = null,
)

/**
 * Immutable incoming share delivered from Android's Share sheet or Direct Share.
 *
 * Every field is untrusted external input, capped at capture time ([MAX_TEXT_LENGTH],
 * [MAX_SUBJECT_LENGTH], [MAX_STREAMS]).
 */
public data class IncomingShare(
    /** Unique single-use identifier for this share delivery. */
    public val id: String,
    /** Sender-declared MIME type from `Intent.type` (untrusted). */
    public val mimeType: String,
    /** Shared plain text from `Intent.EXTRA_TEXT`, capped at [MAX_TEXT_LENGTH] chars, or `null`. */
    public val text: String? = null,
    /** Optional subject/title from `Intent.EXTRA_SUBJECT` / `EXTRA_TITLE`, capped at [MAX_SUBJECT_LENGTH]. */
    public val subject: String? = null,
    /**
     * Standalone `http://` or `https://` URL extracted when [text] is a single web URL (never
     * `file://`, `javascript:`, `content:`, or custom schemes); `null` otherwise.
     */
    public val url: String? = null,
    /** Validated, sender-granted `content://` streams (at most [MAX_STREAMS]). */
    public val streams: List<SharedStream> = emptyList(),
    /**
     * Direct Share shortcut id from `Intent.EXTRA_SHORTCUT_ID` (API 29+) when the user picked a
     * conversation target in the Share sheet, or `null` for an app-level share.
     */
    public val shortcutId: String? = null,
    /** `true` when delivered via `ACTION_SEND_MULTIPLE`. */
    public val isMultiple: Boolean = false,
    /** Count of streams dropped during sanitization (non-`content://`, own-app, ungranted, or over cap). */
    public val droppedStreamCount: Int = 0,
    /** `true` when [text] or [subject] was truncated to its safety cap. */
    public val truncated: Boolean = false,
    /** Epoch timestamp in milliseconds when the share was received. */
    public val receivedAtMillis: Long = 0L,
) {
    public companion object {
        public const val MAX_TEXT_LENGTH: Int = 64 * 1024
        public const val MAX_SUBJECT_LENGTH: Int = 512
        public const val MAX_STREAMS: Int = 20
        public const val DEFAULT_MAX_COPY_BYTES: Long = 25L * 1024L * 1024L
        public const val DEFAULT_MAX_READ_BYTES: Int = 4 * 1024 * 1024
    }
}

/** Result of copying a [SharedStream] into app-owned storage off the main thread. */
public sealed interface ShareCopyResult {
    /** Stream copied into a newly generated file inside the destination directory. */
    public data class Copied(
        public val file: java.io.File,
        public val sizeBytes: Long,
        /** Best-effort MIME type sniffed from header magic bytes, or `null` if unknown. */
        public val sniffedMimeType: String?,
    ) : ShareCopyResult

    /** Actual bytes read exceeded `maxBytes`; any partial file was deleted. */
    public data class TooLarge(public val maxBytes: Long) : ShareCopyResult

    /** Grant expired, URI unreadable, or descriptor resolved to this app's own UID. */
    public data class Denied(public val reason: String) : ShareCopyResult

    /** I/O error while reading the provider or writing the destination file. */
    public data class Failed(public val cause: Throwable) : ShareCopyResult
}

/** Process-scoped incoming-share controller, accessed via [ProcessHost.shares]. */
public interface Shares {
    /** Latest unconsumed incoming share, or `null`. Use with [consume] for gated/state-driven flows. */
    public val pending: Read<IncomingShare?>

    /** Clears [pending] if its id matches [id]. Returns `true` when consumed. */
    public fun consume(id: String): Boolean

    /**
     * Subscribes to incoming shares (cold start and warm `onNewIntent`).
     *
     * If a cold share is waiting in [pending], [handler] runs synchronously on attach and clears
     * [pending] so it is delivered once. Auto-unsubscribes on the current `Owner`'s cleanup.
     */
    public fun onShare(handler: (IncomingShare) -> Unit): () -> Unit

    /**
     * Copies [stream] on `Dispatchers.IO` into a freshly named file inside [destinationDir],
     * aborting and deleting the partial file if actual bytes read exceed [maxBytes].
     */
    public suspend fun copyToFile(
        stream: SharedStream,
        destinationDir: java.io.File,
        maxBytes: Long = IncomingShare.DEFAULT_MAX_COPY_BYTES,
    ): ShareCopyResult

    /**
     * Reads [stream] on `Dispatchers.IO` into memory up to [maxBytes], returning `null` if denied,
     * unreadable, or over [maxBytes]. Prefer [copyToFile] for images, PDFs, audio, or video.
     */
    public suspend fun readBytes(
        stream: SharedStream,
        maxBytes: Int = IncomingShare.DEFAULT_MAX_READ_BYTES,
    ): ByteArray?
}

public val SharesProcessKey: ProcessKey<Shares> = ProcessKey("crow.system.shares")
public val ProcessHost.shares: Shares
```

### 2.1 Delivery: Cold Start, Warm `onNewIntent`, and Zero Replay

`crow-runtime` adds `ShareHandoff.kt` (matching `ShortcutUsage.kt:1-75`):
- `public const val EXTRA_SHARE_TOKEN: String = "crow.system.SHARE_TOKEN"`
- `ProcessHost.onShareToken(handler: (String) -> Unit): () -> Unit`
- `ProcessHost.deliverShareToken(token: String): Boolean`

Delivery flow across cold start, warm start, Recents, and process death:

1. **Cold start:** User taps Share → `CrowShareActivity.onCreate` parses and sanitizes the intent, stages `IncomingShare` in `AndroidShares` under a fresh random UUID `token`, starts `@CrowApp`'s launcher activity (`CrowMainActivity`) with `EXTRA_SHARE_TOKEN = token`, and finishes. `CrowActivity.onCreate` (`CrowActivity.kt:238-259`) sees `EXTRA_SHARE_TOKEN` with `savedInstanceState == null` and `(intent.flags and FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0`, and calls `processHost?.deliverShareToken(token)`. `AndroidShares` removes `token` from its staging map (one-shot), calls `process.reportShortcutUsed(share.shortcutId)` when `shortcutId != null`, and stores `share` in `pending` until the root UI mounts and calls `onShare` (or reads `pending` + `consume`).
2. **Warm start (`onNewIntent`):** `CrowMainActivity` is already alive. `CrowShareActivity` launches it with `FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_CLEAR_TOP or FLAG_ACTIVITY_SINGLE_TOP`. `CrowActivity.onNewIntent` (`CrowActivity.kt:341-357`) checks `!fromHistory`, calls `processHost?.deliverShareToken(token)` and `flush()`. Because `onShare` listeners are already mounted, `AndroidShares` dispatches synchronously.
3. **Never replaying on Recents or process-death restore (SH2 rule, commit `07fb3e6c`):**
   - **Recents relaunch:** `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` is set → `CrowActivity` ignores `EXTRA_SHARE_TOKEN`. Even without that flag, `token` was already popped from `AndroidShares`'s staging map on first delivery.
   - **Restore after process death:** Android hands `CrowActivity.onCreate` a non-null `savedInstanceState` together with the original launch intent (no Recents flag when returning via the app icon). `CrowActivity` requires `savedInstanceState == null` before calling `deliverShareToken`, AND the old in-memory token does not exist in the new process. Double defense guarantees zero replay.
   - **Spoofed tokens & bounded staging:** A third-party app sending `EXTRA_SHARE_TOKEN` directly to the exported launcher activity cannot guess an in-process staged UUID; unknown tokens are silently ignored. `AndroidShares` keeps only a small bounded FIFO staging map (evicting unconsumed entries after 8 entries or 60 s) so an interrupted handoff never leaks memory.

### 2.2 Reaching a Page or Route

Incoming shares are **not** routed through `AppHost.onDeepLink` or encoded into `crow-router` URLs: shares can carry 64 KB of text and 20 `content://` streams, and `crow-router` persists route URLs in `SavedState` across process death (where temporary URI grants have expired).

- **With `crow-router`:** Register `process.shares.onShare { share -> ... }` in the root `@CrowApp` composable beside `RouterHost`, copy any streams into app storage or stage them in a `@Scoped(App)` draft holder, and navigate with `router.push(Routes.Compose(draftId = ...))` (or `router.replace(...)`).
- **With `BackStack` / `NavHost` (like Raven):** Register `process.shares.onShare { share -> ... }` in the root screen alongside `appHost.onDeepLink`, switch tabs/routes to the target conversation, and attach the draft to the composer (see §7).
- **Behind login or onboarding:** Don't call `onShare` until authenticated, or observe `effect({ process.shares.pending.value to isReady.value })`, handle the share once ready, and call `process.shares.consume(share.id)`. Note that temporary `content://` grants still expire if the activity finishes before the stream is copied.

### 2.3 Temporary URI Permission Lifetime & Off-Thread Copying

Android grants `FLAG_GRANT_READ_URI_PERMISSION` to the receiving activity instance, not permanently to the app. When that activity finishes (or the process dies), reading the `content://` URI throws `SecurityException`.

- **When to copy:** Always copy `SharedStream` bytes into app-owned storage (`context.filesDir` or `context.cacheDir`) immediately upon receiving the share if the content must outlive the current screen, survive rotation/process death, or be handed to background work (`AgentHost`, `process.work`, uploads). Never persist raw `content://` URI strings in `crow-store` or `SavedState`.
- **How `copyToFile` works:** Runs on `Dispatchers.IO`, never blocking `Dispatchers.Crow`. Opens the stream with `contentResolver.openAssetFileDescriptor(uri, "r")`, enforces the security checks in §2.4, streams into a freshly named file inside `destinationDir` (`<uuid>.<ext>` derived from sniffed MIME type — never from `displayName`), counts actual bytes read (ignoring `reportedSizeBytes`), deletes the partial file on overflow (`TooLarge`), cancellation, or I/O error, and sniffs the first 32 bytes for common magic headers (PNG, JPEG, WebP, GIF, PDF, MP4/HEIC `ftyp`).

### 2.4 Untrusted Input & Confused-Deputy Defenses

Every incoming `ACTION_SEND` / `ACTION_SEND_MULTIPLE` intent can come from an adversarial app:

1. **MIME type is sender-declared:** `IncomingShare.mimeType` and `SharedStream.declaredMimeType` are untrusted hints. `copyToFile` returns `sniffedMimeType` from header magic bytes so callers verify real content (e.g. rejecting an HTML file sent as `image/jpeg`).
2. **Stream URI filtering (`CrowShareActivity`):**
   - Collect URIs from `EXTRA_STREAM` (type-safe API 33+ overloads on 33+, deprecated overloads on 26–32) and `ClipData`, deduplicated in order.
   - **Allow `content://` only.** Drop `file://`, `android.resource://`, `http(s)://`, and any other scheme.
   - **Block own-app authorities.** Resolve `packageManager.resolveContentProvider(authority, flags)` and drop any URI whose provider belongs to `context.packageName` (stops an attacker from bouncing our own `FileProvider` URI back into us).
   - **Verify active read grant.** Drop any URI where `checkUriPermission(uri, myPid, myUid, FLAG_GRANT_READ_URI_PERMISSION) != PERMISSION_GRANTED` before forwarding `ClipData` (also prevents `SecurityException` inside `startActivity`).
   - **Cap stream count** at `IncomingShare.MAX_STREAMS` (20); record dropped count in `droppedStreamCount`.
3. **File-descriptor UID check (`copyToFile` / `readBytes`):** Call `android.system.Os.fstat(pfd.fileDescriptor)` (API 21+) and return `ShareCopyResult.Denied` if `stat.st_uid == Process.myUid()`. Even if a malicious provider proxies a symlink or descriptor into our private data directory, own-UID descriptors are refused.
4. **Text, subject, displayName, and URL caps:**
   - Truncate `EXTRA_TEXT` to 64 KiB chars and `EXTRA_SUBJECT` / `EXTRA_TITLE` to 512 chars (setting `truncated = true`). Ignore `EXTRA_HTML_TEXT` in v1 (Android requires plain `EXTRA_TEXT` alongside it).
   - Strip path separators (`/`, `\`, `..`) and control characters from `OpenableColumns.DISPLAY_NAME`, capping at 128 chars; never use it as a filesystem path.
   - Populate `url` only when trimmed `text` parses as a single `http://` or `https://` URI with a non-empty host (never `javascript:`, `file:`, `intent:`, or `content:`).

### 2.5 Test Double (`FakeShares`)

Auto-installed on non-Android `ProcessHost`s (`TestProcessHost`), mirroring `FakeShortcuts`:

```kotlin
public class FakeShares(private val process: ProcessHost) : Shares {
    public val deliveredShares: List<IncomingShare>
    public val consumedIds: List<String>
    public val copiedFiles: List<java.io.File>

    /** Registers fake bytes for a `content://` URI returned by [copyToFile] and [readBytes]. */
    public fun registerStream(uri: String, bytes: ByteArray, sniffedMimeType: String? = null)
    /** Simulates grant revocation (subsequent copies return [ShareCopyResult.Denied]). */
    public fun revokeStream(uri: String)
    /** Simulates an incoming share (buffers in [pending] if no [onShare] listener is attached). */
    public fun send(share: IncomingShare)
}
```

When `share.shortcutId != null`, `FakeShares.send` calls `process.reportShortcutUsed(share.shortcutId)` so `FakeShortcuts.usedIds` reflects Direct Share usage in pure-JVM tests.

---

## 3. Manifest: Dedicated Trampoline vs Launcher Activity

**Choice: dedicated translucent trampoline (`crow.system.CrowShareActivity`), emitted only when `android.shares` is declared.**

Why a trampoline beats putting `ACTION_SEND` / `ACTION_SEND_MULTIPLE` directly on `@CrowApp`'s launcher activity (`CrowMainActivity`):

1. **Task isolation without changing `launchMode`:** Generated `@CrowApp` activities (`CrowAppGenerator.kt:1121-1127`) use Android's default `standard` launch mode. Putting `ACTION_SEND` on `CrowMainActivity` launches a **second** `CrowMainActivity` instance inside the sender's task (e.g. Chrome's or Photos's task), leaving two `CrowView`s sharing one `ProcessHost` / state graph and polluting the sender's Recents entry. Switching `CrowMainActivity` to `singleTask` globally would break `startActivityForResult` and alter back-stack semantics for apps that don't want `singleTask`. `CrowShareActivity` (`taskAffinity=""`, `excludeFromRecents="true"`, `noHistory="true"`) forwards to `CrowMainActivity` with `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP`, keeping one `CrowMainActivity` in the app's own task.
2. **Clean module boundary:** `crow-ui` (`CrowActivity`) never imports `ACTION_SEND`, `EXTRA_STREAM`, `ClipData`, or `ContentResolver` sanitization logic; all share handling lives in `crow-system`, while `CrowActivity` only forwards a 10-line `EXTRA_SHARE_TOKEN` check.
3. **Clean Recents & restore hygiene:** The raw external `ACTION_SEND` intent never becomes `CrowMainActivity`'s launch intent and `CrowShareActivity` never appears in Recents.
4. **URI grant transfer:** `CrowShareActivity` builds a filtered `ClipData` containing only the validated, already-granted `content://` URIs, sets `Intent.FLAG_GRANT_READ_URI_PERMISSION`, and calls `startActivity(forwardIntent)` **before** `finishQuietly()`. AOSP's `ActivityStarter` transfers the URI grant synchronously onto `CrowMainActivity`'s `ActivityRecord` (both cold `onCreate` and warm `onNewIntent`) before `startActivity` returns. `Theme.Translucent.NoTitleBar` (matching `CrowAuthActivity`, never `Theme.NoDisplay` which crashes on API 23+ if `finish()` slips past `onResume()`) avoids visual flicker and lets `CrowMainActivity`'s normal splash screen run on cold start.

Generated manifest block (emitted by `CrowAppGenerator` when `android.shares != null`; never in `crow-system/src/main/AndroidManifest.xml`, matching `SYSTEM.md` Principle 3 so both build paths merge identically and opt-out apps export nothing):

```xml
<activity
    android:name="crow.system.CrowShareActivity"
    android:exported="true"
    android:excludeFromRecents="true"
    android:noHistory="true"
    android:taskAffinity=""
    android:theme="@android:style/Theme.Translucent.NoTitleBar">
    <intent-filter>
        <action android:name="android.intent.action.SEND" />
        <category android:name="android.intent.category.DEFAULT" />
        <data android:mimeType="text/plain" />
        <data android:mimeType="image/*" />
    </intent-filter>
    <intent-filter>
        <action android:name="android.intent.action.SEND_MULTIPLE" />
        <category android:name="android.intent.category.DEFAULT" />
        <data android:mimeType="image/*" />
    </intent-filter>
</activity>
```

The `ACTION_SEND_MULTIPLE` `<intent-filter>` is emitted only when `android.shares.multipleMimeTypes` is non-empty.

---

## 4. `crow.jsonc` Schema, Validation & Both Build Paths

### 4.1 Schema (`crow.jsonc`)

```jsonc
{
  "android": {
    "shares": {
      "mimeTypes": ["text/plain", "image/*"],        // ACTION_SEND filter
      "multipleMimeTypes": ["image/*"]               // optional; ACTION_SEND_MULTIPLE filter
    },
    "shareTargets": [
      {
        "categories": ["crow.shortcut.category.TEXT_SHARE_TARGET"],
        "mimeTypes": ["text/plain", "image/*"]
      }
    ]
  }
}
```

Data classes in `crow-codegen/src/main/kotlin/crow/codegen/manifest/CrowManifest.kt`:

```kotlin
public data class AndroidSharesConfig(
    public val mimeTypes: List<String> = emptyList(),
    public val multipleMimeTypes: List<String> = emptyList(),
)

public data class AndroidShareTargetConfig(
    public val categories: List<String>,
    public val mimeTypes: List<String>,
)
```

Added to `AndroidConfig` (`shares: AndroidSharesConfig? = null`, `shareTargets: List<AndroidShareTargetConfig> = emptyList()`) and `FlavorAndroidOverride` (`shares: AndroidSharesConfig? = null`, `shareTargets: List<AndroidShareTargetConfig>? = null`, inheriting base unless overridden). In `CrowManifest.toCanonicalConfigNode()` (`CrowManifest.kt:576-684`), emit `"shares"` and `"shareTargets"` **only when set/non-empty** so existing `crow.lock` hashes stay unchanged.

### 4.2 `ManifestValidator` & `CrowManifestSchema` Rules

Implemented in `ManifestValidator.kt` and mirrored in lockstep in `CrowManifestSchema.kt`:

| Path | Code | Severity | Rule |
|---|---|---|---|
| `android.shares.mimeTypes` | `too_small` | ERROR | Must contain at least 1 MIME type when `android.shares` is declared |
| `android.shares.mimeTypes[i]` / `multipleMimeTypes[i]` | `invalid_regex` | ERROR | Must match `^(\*/\*\|[a-z0-9][a-z0-9!#$&^_.+-]*/(\*\|[a-z0-9][a-z0-9!#$&^_.+-]*))$` (lowercase base MIME type; rejects `*/png`, whitespace, `; charset=...`) |
| `android.shares.mimeTypes[i]` / `multipleMimeTypes[i]` | `duplicate` | ERROR | No duplicate entries within either list |
| `android.shares.mimeTypes[i]` / `multipleMimeTypes[i]` | `broad_mime_type` | WARNING | `*/*` shows the app in every share sheet on the device |
| `android.shares.multipleMimeTypes[i]` | `uncovered_multiple_mime` | WARNING | Entry is not covered by `android.shares.mimeTypes` (sharing 1 item sends `ACTION_SEND`) |
| `android.shareTargets` | `missing_share_filter` | ERROR | Non-empty `android.shareTargets` requires `android.shares` (a `<share-target>` with no matching `ACTION_SEND` filter is a build error) |
| `android.shareTargets[i].categories` | `too_small` / `invalid_regex` / `duplicate` | ERROR | At least 1 unique category matching `^[A-Za-z][A-Za-z0-9_.-]{0,127}$` |
| `android.shareTargets[i].mimeTypes` | `too_small` / `invalid_regex` / `duplicate` | ERROR | At least 1 unique valid MIME type (same MIME regex as `android.shares`) |
| `android.shareTargets[i].mimeTypes[j]` | `unmatched_share_target` | ERROR | Must be covered by at least one entry in effective `android.shares.mimeTypes` (`*/*` covers all; `type/*` covers `type/*` and `type/sub`; `type/sub` covers only `type/sub`) |
| `android.shareTargets[i]` | `duplicate` | ERROR | Duplicate `(categories.toSet(), mimeTypes.toSet())` pair across targets |
| Flavor merge (`resolveFlavor` + `validate`) | `missing_share_filter` / `unmatched_share_target` | ERROR | Re-checked on each flavor's effective `(shares, shareTargets)` pair |
| Build-time (`CrowAppGenerator.kt`) | `CrowAppException` | ERROR | `android.shares` / `android.shareTargets` require `@CrowApp`, a `CrowApplication` (`checkSystemRequiresCrowApplication`), and `crow-system` on the runtime classpath (`checkCapabilityLibraries`) |

### 4.3 Generated XML & Both Build Paths (`BUILD-PATHS.md`)

1. **`res/xml/crow_shortcuts.xml` (`CrowShortcutsResources.kt`):**
   Extend `CrowShortcutsResources.files(...)` with `shareTargets: List<AndroidShareTargetConfig> = emptyList()` and `shareTargetClass: String = "crow.system.CrowShareActivity"`.
   - Emits `xml/crow_shortcuts.xml` whenever `shortcuts.isNotEmpty() || shareTargets.isNotEmpty()` (an app with only dynamic SH4 shortcuts + `android.shareTargets` still needs `crow_shortcuts.xml`, with no `crow_shortcuts_strings.xml`).
   - Each `shareTarget` emits `<share-target>` using Android's exact tag names (**singular `<category>`** inside `<share-target>`, distinct from plural `<categories>` inside `<shortcut>` — getting this wrong silently hides Direct Share targets):
     ```xml
     <share-target android:targetClass="crow.system.CrowShareActivity">
         <data android:mimeType="text/plain" />
         <data android:mimeType="image/*" />
         <category android:name="crow.shortcut.category.TEXT_SHARE_TARGET" />
     </share-target>
     ```
2. **Launcher `<meta-data>` (`CrowAppGenerator.kt:980-991, 1165-1169`):**
   Set `hasShortcutsXml = shortcuts.isNotEmpty() || shareTargets.isNotEmpty()`, attaching `<meta-data android:name="android.app.shortcuts" android:resource="@xml/crow_shortcuts" />` to the generated launcher `<activity>`. Android resolves `<share-target android:targetClass="crow.system.CrowShareActivity">` from the launcher activity's shortcuts XML against `CrowShareActivity` in the same package.
3. **Both build paths:**
   - **Gradle (`build-logic/.../CrowAppPlugin.kt`):** Pass resolved `variantShares` and `variantShareTargets` into `GenerateCrowAppManifest` and `GenerateCrowShortcutsResources`, and extend `checkSystemRequiresCrowApplication` + `checkCapabilityLibraries`.
   - **`crow-build` (`AndroidBuildPipeline.kt`, `TestResourcesBuilder.kt`):** Pass `manifest.android.shares` and `manifest.android.shareTargets` into `CrowManifestOptions`, `CrowShortcutsResources.files(...)`, `checkSystemRequiresCrowApplication`, and `checkCapabilityLibraries`.
   - **Parity:** Add a small `android.shares` + `android.shareTargets` declaration to `apps/showcase/crow.jsonc` so `gradle checkBuildParity` verifies identical merged `AndroidManifest.xml` (`CrowShareActivity` + filters + launcher `<meta-data>`) and `res/xml/crow_shortcuts.xml` across Gradle and `crow-build`.

---

## 5. Direct Share & SH4 Conversation Shortcuts

SH4 (`agent/sh4`) already publishes conversation shortcuts with `longLived = true`, `ShortcutPerson`, `locusId`, `categories = setOf(ShortcutCategories.TEXT_SHARE_TARGET)`, and `Shortcuts.pushDynamic(...)`. SH6 connects them to Android's Direct Share row with zero changes to SH4's `Shortcut` model:

1. In `crow.jsonc`, declare `android.shares` and an `android.shareTargets` entry whose `categories` includes `"crow.shortcut.category.TEXT_SHARE_TARGET"` and whose `mimeTypes` lists what conversations accept (e.g. `["text/plain", "image/*"]`).
2. At runtime, SH4 publishes each active conversation via `ShortcutScope.conversation(...)` or `process.shortcuts.pushDynamic(...)` with `longLived = true` and `categories = setOf(ShortcutCategories.TEXT_SHARE_TARGET)`.
3. When the user taps **Share** in another app on Android 10+, `ChooserActivity` matches the outgoing MIME type against `<share-target><data>`, verifies `CrowShareActivity` has a matching `ACTION_SEND` / `ACTION_SEND_MULTIPLE` filter, and lists published shortcuts whose `categories` is a superset of the target's `<category>` set.
4. When the user picks a conversation target, Android starts `CrowShareActivity` with `Intent.EXTRA_SHORTCUT_ID` set to that shortcut's `id`. `AndroidShares` exposes it on `IncomingShare.shortcutId` and automatically calls `process.reportShortcutUsed(shortcutId)` so frequently shared-to conversations rank higher.
5. When a conversation is deleted, SH4's `process.shortcuts.remove(listOf(id), includeLongLived = true)` + `disable(...)` evicts the cached shortcut so it disappears from Direct Share.

---

## 6. Android API-Level Behavior (`minSdk = 26`, Zero AndroidX)

`ChooserTargetService` (API 23–28 Direct Share) was deprecated in API 29 and is ignored on Android 11+. Crow does not implement `ChooserTargetService` and does not depend on AndroidX `ShareCompat` or `ShortcutManagerCompat`.

| API level | Behavior |
|---|---|
| **26–28 (Android 8.0–9.0)** | App-level `ACTION_SEND` and `ACTION_SEND_MULTIPLE` work fully through `CrowShareActivity` → `process.shares`. Direct Share conversation rows are not shown (`IncomingShare.shortcutId` is always `null`); `<share-target>` entries in `crow_shortcuts.xml` are ignored cleanly by the platform parser. Uses legacy `getParcelableExtra` / `resolveContentProvider(authority, 0)`. |
| **29 (Android 10)** | Sharing Shortcuts (`<share-target>`) activate. Dynamic `longLived = true` shortcuts with matching `categories` appear in the Share sheet's Direct Share row and populate `Intent.EXTRA_SHORTCUT_ID` (`IncomingShare.shortcutId`). Subject to `maxDynamicCount` because `pushDynamicShortcut` does not exist yet. |
| **30+ (Android 11+)** | SH4's `pushDynamicShortcut` retains `longLived = true` shortcuts in Android's cached store beyond `maxDynamicCount`, keeping Direct Share targets available without displacing static shortcuts; `removeLongLivedShortcuts` evicts deleted targets immediately. |
| **33+ (Android 13+)** | Uses type-safe `getParcelableExtra(EXTRA_STREAM, Uri::class.java)`, `getParcelableArrayListExtra`, and `PackageManager.ComponentInfoFlags.of(0)`. |
| **34+ (Android 14+)** | System Sharesheet ranks Direct Share targets from `reportShortcutUsed` and `longLived` recency; automatic usage reporting in `AndroidShares` keeps ranking current. |

---

## 7. Raven Usage (`apps/raven`)

> Built in SH6c (2026-12-08) under §10's decisions, which replace this section's `android.shareTargets` (now `android.shares.directShare`), `copyToFile` (streams arrive as app-owned files; Raven copies verified images into the raven's workspace, then calls `share.release()`), and the pre-onboarding rule (Raven attaches its `onShare` handler once a primary raven exists, so a first-launch share waits for onboarding).

Raven already models untrusted external text via `AttachedScreenContext` (`apps/raven/src/main/kotlin/crow/raven/conversation/ScreenAttachment.kt:41-63`), rendered as a dismissible chip above `ChatComposerBar` and submitted as `InboxEvent.ExternalEvent(provenance = Provenance.Untrusted)` after `SensitiveContentFilter` redaction. Shared content follows the exact same trust boundary:

1. **`apps/raven/crow.jsonc`:** Add `android.shares` (`mimeTypes: ["text/plain", "image/*"]`, `multipleMimeTypes: ["image/*"]`) and `android.shareTargets` (`categories: ["crow.shortcut.category.TEXT_SHARE_TARGET"]`, `mimeTypes: ["text/plain", "image/*"]`).
2. **Routing in `RavenRoot` (`RavenApp.kt`):** Subscribe via `processHost?.shares?.onShare { share -> ... }` beside `appHost?.onDeepLink`:
   - If `share.shortcutId` starts with `"raven:"`, look up that raven in `ravens.list.peek()`; otherwise (or if deleted) fall back to `ravens.primary()`. Ignore safely if onboarding has not created a primary raven yet.
   - Pop back stack to `ChatRoute.Home`, call `openRaven(graph, raven.id)`, switch pager to `HomePage.CHAT`, and request composer focus (`ComposerFocusRequest`).
3. **Never prefill shared text into `composer` (`TextState`):** Typing into `composer` creates a `Provenance.Trusted` `InboxEvent.UserMessage`. Putting outside text there would launder prompt injections from a webpage or another chat app into trusted user instructions.
4. **Attach as an untrusted composer chip (`AttachedShareContext`):**
   - **Text / URL:** Run `SensitiveContentFilter` (matching `AndroidAssistantRelay`), cap to Raven's external-event budget, and show a dismissible chip above `ChatComposerBar` (e.g. `Shared · example.com [×]` or `Shared text [×]`). On Send (allowed even with empty composer text, or paired with a user instruction like `"Summarize this"`), enqueue `InboxEvent.ExternalEvent(id = "share:${share.id}", source = TaintSources.share(share.url), text = formatted, provenance = Provenance.Untrusted, hiddenItems = ...)`. Add `TaintSources.PREFIX_SHARE = "share:"` (`"share:<host>"` for URLs, `"share:text"` / `"share:image"` otherwise) in `crow-agent` (`AgentSafety.kt`) so privacy receipts and approval cards attribute taint accurately.
   - **Images:** Launch a coroutine in `scope` calling `processHost.shares.copyToFile(stream, destinationDir = ravenSharedDir, maxBytes = 10L * 1024 * 1024)` for up to 4 streams. Accept only verified `sniffedMimeType` in `{"image/jpeg", "image/png", "image/webp", "image/gif"}` (delete spoofed files immediately). Keep copied files **untrusted in `FileTrust`** (`FileTrust.kt`), render dismissible thumbnail chips above the composer, delete staged files if the user taps `×`, and pass their untrusted references in `ExternalEvent` (wired to multimodal `ModelProvider` image parts once Raven adds vision input; today's `ModelProvider` is text-first, so SH6c stages verified untrusted image files into the raven's workspace and records them on the chip/event).

---

## 8. Build Slices & Verification

| Slice | Scope & Modules | Verification |
|---|---|---|
| **SH6a** | `crow.jsonc` `android.shares` & `android.shareTargets`, `ManifestValidator` & `CrowManifestSchema` rules (including MIME coverage & flavor merge), `CrowShortcutsResources` `<share-target>` (`<category>`), `CrowAppGenerator` (`CrowShareActivity` + filters + `hasShortcutsXml` + `CrowApplication`/`crow-system` checks), Gradle `CrowAppPlugin`, `crow-build` `AndroidBuildPipeline` + `TestResourcesBuilder`, `apps/showcase` parity config | `crow-codegen:test`, `build-logic:test`, `crow-build:test`, `gradle checkBuildParity` |
| **SH6b** | `crow-runtime` `ShareHandoff` (`EXTRA_SHARE_TOKEN`), `crow-ui` `CrowActivity` one-shot token delivery (no Recents / restore replay), `crow-system` `Shares` / `IncomingShare` / `SharedStream` / `ShareCopyResult` / `AndroidShares` / `CrowShareActivity` / `FakeShares` (URI allow-list, own-authority & own-UID `Os.fstat` rejection, off-thread size-capped `copyToFile` with magic-byte sniffing, automatic `reportShortcutUsed`) | `crow-runtime:test`, `crow-ui:testReleaseUnitTest` (`CrowActivityShareTest`), `crow-system:testReleaseUnitTest` (`AndroidSharesTest`, `CrowShareActivityTest`, `FakeSharesTest`, property tests for caps & `subscriberCount == 0`), `checkCorePurity`, `checkCoreIndependence`, `checkApi` |
| **SH6c** | `crow-agent` `TaintSources.share(...)`; `apps/raven` `crow.jsonc`, `RavenRoot` `onShare`, `AttachedShareContext` composer chips, untrusted `ExternalEvent` + `SensitiveContentFilter` + off-thread image staging | Raven headless UI & JVM tests (`FakeShares` + `FakeShortcuts`), plus **real-device Share sheet matrix** (Pixel, Samsung One UI, Xiaomi HyperOS, and API 26–28 emulator): text/URL share from Chrome, single & multi-photo share from Photos, Direct Share to specific raven + ranking boost + deletion eviction, no duplicate task activity, no replay on Recents or force-kill restore |

---

## 9. Open Decisions for Review

1. **Two `crow.jsonc` keys (`android.shares` + `android.shareTargets`) vs one unified `android.shareTargets`:**
   - **(A, recommended)** Keep `android.shares` (declares `ACTION_SEND` / `ACTION_SEND_MULTIPLE` filters) and `android.shareTargets` (declares Direct Share `<share-target>` XML) separate, with `ManifestValidator` failing the build whenever a share target has no matching filter in `android.shares`. Keeps plain share-receiving apps free of Direct Share concepts, matches `process.shares`, and makes exported MIME filters explicit.
   - **(B)** Collapse into a single `android.shareTargets` list with optional `categories` that auto-generates both the intent filters and `<share-target>` XML (eliminates MIME repetition for Direct Share apps, but overloads `shareTargets` for apps that only want app-level sharing).
2. **Trampoline activity (`crow.system.CrowShareActivity`) vs filters on `@CrowApp`'s launcher activity:**
   - **(A, recommended)** Dedicated translucent trampoline `crow.system.CrowShareActivity` (`excludeFromRecents`, `noHistory`, `taskAffinity=""`) forwarding via `NEW_TASK | CLEAR_TOP | SINGLE_TOP` + `EXTRA_SHARE_TOKEN` + validated `ClipData`. Prevents duplicate `CrowMainActivity` instances inside the sender's task under `standard` launchMode, keeps `crow-ui` free of `ACTION_SEND` parsing, and keeps external share intents out of Recents.
   - **(B)** Put `ACTION_SEND` / `ACTION_SEND_MULTIPLE` directly on the launcher activity (no activity hop or URI re-grant forwarding), which requires either accepting a second `CrowMainActivity` inside the sender's task or switching the launcher activity to `launchMode="singleTask"`.
3. **Multiple-stream filter shape on `android.shares` (`multipleMimeTypes: List<String>` vs `multiple: Boolean`):**
   - **(A, recommended)** `mimeTypes: List<String>` (`ACTION_SEND`) + optional `multipleMimeTypes: List<String>` (`ACTION_SEND_MULTIPLE`), so apps like Raven can accept multiple images without advertising `ACTION_SEND_MULTIPLE` for `text/plain`.
   - **(B)** `mimeTypes: List<String>` + `multiple: Boolean = false` (shorter config, applies `ACTION_SEND_MULTIPLE` to every listed MIME type).
4. **Push (`onShare`) + pull (`pending` / `consume`) vs push-only on `Shares`:**
   - **(A, recommended)** Expose both `onShare` (auto-consuming push callback matching `AppHost.onDeepLink`) and `pending: Read<IncomingShare?>` + `consume(id)` for auth/onboarding-gated apps.
   - **(B)** `onShare` only (smaller surface; gated apps buffer the share in their own signal or state holder).
5. **Tier 1 `@CrowApp` apps without `CrowApplication`:**
   - **(A, recommended)** Require `CrowApplication` when `android.shares` or `android.shareTargets` is set (matching `android.system.*`, `SYSTEM.md` Principle 4), since `ProcessHost.shares` is process-scoped.
   - **(B)** Also add a minimal `AppHost.onShare` fallback on `CrowActivity` for Tier 1 apps (pulls incoming-share types into `crow-runtime` / `crow-ui`).

---

## 10. Decisions (Claude review, 2026-12-08)

1. **Copy shared streams in `CrowShareActivity`, before it finishes.** The forwarding in §3.4 loses the grant: when the target UID already holds read access (it does, through the trampoline), Android creates no new grant, and the one it has belongs to the trampoline's activity record, which `noHistory` destroys at once. The app's later `copyToFile` would then fail. So the trampoline reads each accepted stream itself on `Dispatchers.IO` (same scheme, own-authority and own-UID checks as §2.4, per-stream cap default 25 MB, at most 8 streams, sniffed MIME), writes it to `cacheDir/crow-shares/<share id>/`, and forwards only the token. It stays translucent until the copy is done (a progress-free wait; a photo takes well under a second). `SharedStream` becomes an app-owned `file: File` plus `sniffedMimeType`, `declaredMimeType`, `displayName` and `sizeBytes`; `copyToFile`, `readBytes`, `ShareCopyResult` and the fstat-on-read path go away. Unaccepted or over-cap streams count in `droppedStreamCount`. Files of a share are deleted when the app calls `share.release()` or 24 h after delivery, whichever is first. **SH6b's first step proves this on a phone** (Photos → app, cold and warm) before building the rest.
2. **One key: `android.shares`.** `{ "mimeTypes": [...], "multipleMimeTypes": [...], "directShare": ["crow.shortcut.category.TEXT_SHARE_TARGET"] }`. `directShare` lists the categories of one generated `<share-target>` that uses `mimeTypes`, so a share target without a matching filter can't be written at all (no cross-key validator rule). `android.shareTargets` does not come back. Several targets with different MIME sets wait until an app needs them.
3. **(A) `multipleMimeTypes` list.** Raven takes several images but not several texts.
4. **(B) `onShare` only.** One undelivered share is held until a handler attaches (cold start, or a handler registered only after login), then delivered once. No `pending`/`consume` pair; a gated app registers its handler when it's ready.
5. **(A) Require `CrowApplication`**, like `android.system.*`.
6. **(A) The trampoline**, for the reasons in §3, with decision 1's copy.
7. **SH6a also adds the showcase share** (text and images into a small "Shared with Showcase" page) so the share sheet check runs on the emulator, not only in Raven.

