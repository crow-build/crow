# Proposal: App Shortcuts, Declarative and Reactive

Status: design, 2026-12-08 · Closes ROADMAP Phase 1 "App shortcuts, declarative and reactive" (`docs/ROADMAP.md:117-123`) · Touches: `crow-system`, `crow-codegen`, `crow-build`, `build-logic`, `crow-ui`, `crow-router`, `apps/showcase`, `apps/raven`

---

## 1. Goals & Layering

App shortcuts are the launcher long-press menu, pinned home-screen icons, and conversation targets behind Android's Conversations shade, Bubbles, and Direct Share sheet (`android.content.pm.ShortcutManager`, platform APIs only — zero AndroidX).

Following `docs/VISION.md:35` (`ui-sdk.dev` layers) and `docs/proposal/SYSTEM.md:35-37`:

- **Primitive (`crow-system`):** `ProcessHost.shortcuts: Shortcuts` (backed by `ShortcutsProcessKey`), matching `process.notifications`, `process.notificationListener`, and `process.assistant` (`crow-system/src/main/kotlin/crow/system/Notifications.kt:209`, `Assistant.kt:116-140`). Holds the imperative actions (`setDynamic`, `pushDynamic`, `reportUsed`, `requestPin`, `disable`, `remove`) and reactive state (`pinnedIds: Read<Set<String>>`, `isPinSupported: Boolean`, `maxDynamicCount: Int`). Automatically installs `FakeShortcuts` on any non-Android `ProcessHost` (`TestProcessHost`).
- **Reactive behavior (`crow-system`):** `AppShortcuts { ... }` (and `Shortcuts.sync(owner) { ... }`) is an owner-scoped reactive binding — no wrapper node, no `@Ui` compiler dependency — that tracks signals read inside its DSL block (`ShortcutScope`), diffs the emitted list, truncates to the launcher budget, and pushes updates to `Shortcuts`. Works identically in `@CrowApplication` process code (e.g., Raven syncing ravens in the background) and inside `@Ui` screens.
- **Static config (`crow-codegen`, both build paths):** `android.shortcuts` in `crow.jsonc` generates `res/xml/crow_shortcuts.xml`, `res/values/crow_shortcuts_strings.xml`, and `<meta-data android:name="android.app.shortcuts" android:resource="@xml/crow_shortcuts" />` on the generated launcher `<activity>` in both `build.crow.app` (`CrowAppPlugin.kt`) and `crow-build` (`AndroidBuildPipeline.kt`, `TestResourcesBuilder.kt`), verified by `gradle checkBuildParity`.
- **Module rules (`build.gradle.kts:88-180`):**
  - `crow-system` stays in `coreModules` and **never** depends on `crow-symbols` (`checkCoreIndependence`, `build.gradle.kts:165`).
  - `crow-system` adds `api(project(":crow-router"))` (pure-JVM core module, already on `crow-system`'s runtime classpath via `crow-ui/build.gradle.kts:44`) so `ShortcutTarget.Route` takes a typed `crow.router.Route` (`crow-router/src/main/kotlin/crow/router/Routes.kt:22`).
  - `crow-symbols` icons are `crow.ui.VectorSymbol` instances (`crow-ui/src/main/kotlin/crow/ui/Icons.kt:20, 68`), which `crow-ui` already owns and `crow-system` already depends on (`implementation(project(":crow-ui"))`, `crow-system/build.gradle.kts:41`). See §2.3 & Open Decision 1 on exposing `VectorSymbol` without pulling `crow-ui` into `crow-agent-android`'s public API.
  - Static shortcuts alone (`android.shortcuts` in `crow.jsonc`) do **not** require `CrowApplication` or `crow-system` on the runtime classpath: they only emit XML resources and `<meta-data>` on `@CrowApp`'s launcher activity, matching `android.deepLinks` (`CrowDeepLinks.kt:23-32`).

---

## 2. Public API (`crow-system`)

Kotlin explicit-API style, package `crow.system`:

```kotlin
/** Destination opened when the user taps a shortcut. */
public sealed interface ShortcutTarget {
    /** Typed crow-router destination (encoded via [Route.url] with `crow-shortcut://`). */
    public data class Route(public val route: crow.router.Route) : ShortcutTarget

    /** Explicit deep-link URI (e.g. `"raven://agent/primary"`), for apps using AppHost.onDeepLink. */
    public data class Uri(public val uri: String) : ShortcutTarget
}

/**
 * Icon rendered into an Android adaptive shortcut icon (108 dp canvas, 72 dp safe zone).
 * Pure data variants work in JVM fakes; [AndroidShortcuts] rasterizes them off the UI thread.
 */
public sealed interface ShortcutIcon {
    /** App drawable or mipmap resource id (`R.drawable.*` / `R.mipmap.*`). */
    public data class Resource(public val resId: Int) : ShortcutIcon

    /** Encoded PNG/JPEG/WebP bytes scaled center-crop across the 108 dp adaptive canvas. */
    public data class AdaptiveImage(public val bytes: ByteArray) : ShortcutIcon

    /** Local file path decoded and center-cropped across the 108 dp adaptive canvas. */
    public data class AdaptiveFile(public val path: String) : ShortcutIcon

    /** Monogram badge (1–2 characters centered in safe zone on [backgroundColor]); ideal for avatars. */
    public data class Monogram(
        public val text: String,
        public val backgroundColor: Int,
        public val textColor: Int = 0xFFFFFFFF.toInt(),
    ) : ShortcutIcon
}

/** Person metadata for conversation shortcuts (Android 10+ Person + Direct Share / Bubbles). */
public data class ShortcutPerson(
    public val name: String,
    public val key: String? = null,
    public val icon: ShortcutIcon? = null,
    public val isBot: Boolean = false,
    public val isImportant: Boolean = false,
)

/** Standard Android shortcut categories (for Direct Share and conversation classification). */
public object ShortcutCategories {
    /** Conversation / messaging share target category used by Direct Share `<share-target>`. */
    public const val TEXT_SHARE_TARGET: String = "crow.shortcut.category.TEXT_SHARE_TARGET"
}

/** Declarative descriptor for a dynamic, pinned, or conversation shortcut. */
public data class Shortcut(
    public val id: String,
    public val shortLabel: String,
    public val target: ShortcutTarget,
    public val longLabel: String? = null,
    public val disabledMessage: String? = null,
    public val icon: ShortcutIcon? = null,
    public val rank: Int = 0,
    public val longLived: Boolean = false,
    public val persons: List<ShortcutPerson> = emptyList(),
    public val categories: Set<String> = emptySet(),
    public val locusId: String? = null,
)

/** Outcome of [Shortcuts.requestPin]. */
public enum class ShortcutPinResult { Requested, Unsupported, AlreadyPinned }

public interface Shortcuts {
    /** Effective dynamic shortcut budget (`getMaxShortcutCountPerActivity() - staticCount`, >= 0). */
    public val maxDynamicCount: Int
    /** Whether the current default launcher supports pinned shortcuts (API 26+). */
    public val isPinSupported: Boolean
    /** Reactive set of currently pinned shortcut ids; refreshes on foreground and pin callback. */
    public val pinnedIds: Read<Set<String>>

    /** Replaces the dynamic shortcut list (truncated to [maxDynamicCount] in rank/list order). */
    public fun setDynamic(shortcuts: List<Shortcut>): Boolean
    /** Pushes one dynamic/long-lived shortcut (API 30+ `pushDynamicShortcut`; API 26–29 fallback). */
    public fun pushDynamic(shortcut: Shortcut): Boolean
    /** Reports that the user opened or interacted with [id] so launchers rank it higher. */
    public fun reportUsed(id: String)
    /** Asks the launcher to pin [shortcut] to the home screen. */
    public fun requestPin(shortcut: Shortcut): ShortcutPinResult
    /** Disables pinned/dynamic shortcuts with [ids] and shows [message] if tapped on Home. */
    public fun disable(ids: List<String>, message: String)
    /** Removes dynamic shortcuts; when [includeLongLived] is true, also evicts cached ones (API 30+). */
    public fun remove(ids: List<String>, includeLongLived: Boolean = false)
    /** Removes all dynamic shortcuts. */
    public fun removeAll()
    /** Reactively syncs dynamic shortcuts with signals read in [build] while [owner] is live. */
    public fun sync(owner: Owner? = currentOwner(), build: ShortcutScope.() -> Unit): Disposable
}

public class ShortcutScope {
    public fun shortcut(
        id: String,
        shortLabel: String,
        route: crow.router.Route,
        longLabel: String? = null,
        icon: ShortcutIcon? = null,
    )
    public fun shortcut(
        id: String,
        shortLabel: String,
        uri: String,
        longLabel: String? = null,
        icon: ShortcutIcon? = null,
    )
    public fun conversation(
        id: String,
        name: String,
        target: ShortcutTarget,
        icon: ShortcutIcon? = null,
        isBot: Boolean = false,
        categories: Set<String> = setOf(ShortcutCategories.TEXT_SHARE_TARGET),
    )
    public fun add(shortcut: Shortcut)
}

public val ShortcutsProcessKey: ProcessKey<Shortcuts> = ProcessKey("crow.system.shortcuts")
public val ProcessHost.shortcuts: Shortcuts

/** Owner-scoped reactive shortcut binding usable directly in `@Ui` or process code. */
public fun AppShortcuts(
    process: ProcessHost? = LocalProcessHost.current,
    build: ShortcutScope.() -> Unit,
)
```

### 2.1 Usage example

```kotlin
// Reactive dynamic shortcuts in a @Ui screen or @CrowApplication process entry:
AppShortcuts {
    for (chat in recentChats.value.take(3)) {
        conversation(
            id = "chat:${chat.id}",
            name = chat.title,
            target = ShortcutTarget.Route(Routes.Chats.Id(chat.id)),
            icon = chat.avatarPath?.let(ShortcutIcon::AdaptiveFile)
                ?: ShortcutIcon.Monogram(chat.initials, backgroundColor = 0xFF4F46E5.toInt()),
        )
    }
}

// Reporting usage when the user opens a chat, and pinning on request:
process.shortcuts.reportUsed("chat:${chat.id}")
val pinResult = process.shortcuts.requestPin(
    Shortcut(
        id = "chat:${chat.id}",
        shortLabel = chat.title,
        target = ShortcutTarget.Route(Routes.Chats.Id(chat.id)),
        icon = ShortcutIcon.AdaptiveImage(
            Symbols.Rounded.Chat.toAdaptiveIconPng(tint = 0xFFFFFFFF.toInt(), background = 0xFF4F46E5.toInt())
        ), // or ShortcutIcon.Symbol(...) under Open Decision 1B
    )
)
```

### 2.2 Notification & conversation bridge (`crow-system`)

Add one optional field to `Notification` (`crow-system/src/main/kotlin/crow/system/Notifications.kt:182-192`):
```kotlin
public val shortcutId: String? = null,
```
In `AndroidNotifications.buildPlatformNotification` (`AndroidNotifications.kt:352-390`), when `notification.shortcutId != null`, call `builder.setShortcutId(notification.shortcutId)` (available since API 26, required on API 30+ to place `MessagingStyle` notifications in the Conversations shade section and allow Android Bubbles). `Notification.bubble` (Bubble metadata) can follow in slice SH4 once an explicit `BubbleConfig` need is confirmed (see §6).

### 2.3 Adaptive icon rendering (`crow-symbols` & images)

Android's adaptive icon geometry (`AdaptiveIconDrawable`, API 26+) is a **108 dp × 108 dp** canvas whose centered **72 dp** circle is the guaranteed safe zone and outer **18 dp** per edge is maskable bleed.

- **From `crow-symbols` (`crow.ui.VectorSymbol`):** Rasterize onto an `ARGB_8888` `Bitmap` (`216 × 216 px`, i.e. 108 dp at 2×; or `108 * density` capped at `324 px`): fill the 108 dp canvas with `background`, center the `VectorSymbol` at `48 dp` inside the 72 dp safe zone using the same `SymbolFonts` + `SvgPath` rendering path as `IconNode.kt:86-160`, and wrap in `Icon.createWithAdaptiveBitmap(bitmap)` (API 26+).
- **From an image (`AdaptiveImage`, `AdaptiveFile`, or `crow-image` decoded `Bitmap`):** Decode with `inSampleSize` downsampling (avoiding OOM on large photos), center-crop full-bleed into `216 × 216 px` so launcher masks (circle, squircle, rounded square) have zero white borders, and wrap in `Icon.createWithAdaptiveBitmap(bitmap)`.
- **From `Monogram`:** Fill `216 × 216 px` with `backgroundColor`, draw 1–2 uppercase grapheme characters centered inside the 72 dp safe zone.
- **Caching & threading:** Rasterization runs off the UI thread on `Dispatchers.Default` (keyed by content hash in a small LRU cache inside `AndroidShortcuts`), never blocking `Dispatchers.Crow` (`SYSTEM.md:192`).

---

## 3. `crow.jsonc` Schema, Validation & Both Build Paths

### 3.1 Schema (`crow.jsonc`)

Static shortcuts live under `android.shortcuts` (mirroring `android.deepLinks` and `android.backup` in `CrowManifest.kt:156-163`):

```jsonc
{
  "android": {
    "shortcuts": [
      {
        "id": "new_chat",
        "shortLabel": "New chat",          // literal string OR "@string/shortcut_new_chat"
        "longLabel": "Start a new chat",   // optional
        "disabledMessage": "Unavailable",  // optional
        "icon": "@drawable/ic_new_chat",   // optional; @drawable/... or @mipmap/...
        "route": "/chat/new"               // relative route path OR full URI ("raven://agent/primary")
      },
      {
        "id": "search",
        "shortLabel": "@string/shortcut_search",
        "icon": "@drawable/ic_search",
        "route": "/search"
      }
    ]
  }
}
```

Data class in `crow-codegen/src/main/kotlin/crow/codegen/manifest/CrowManifest.kt`:
```kotlin
public data class AndroidShortcutConfig(
    public val id: String,
    public val shortLabel: String,
    public val route: String,
    public val longLabel: String? = null,
    public val disabledMessage: String? = null,
    public val icon: String? = null,
    public val enabled: Boolean = true,
    public val categories: List<String> = emptyList(),
)
```
Added to `AndroidConfig` (`shortcuts: List<AndroidShortcutConfig> = emptyList()`). Flavors (`FlavorAndroidOverride`) inherit base shortcuts unless explicitly overridden.

### 3.2 `ManifestValidator` & `CrowManifestSchema` rules

Matching the exact error codes and path format in `crow-codegen/src/main/kotlin/crow/codegen/manifest/ManifestValidator.kt:27-30, 274-306` and mirrored in `crow-build/src/main/kotlin/crow/build/manifest/CrowManifestSchema.kt`:

| Path | Code | Severity | Rule |
|---|---|---|---|
| `android.shortcuts[i].id` | `required` / `invalid_regex` | ERROR | Non-blank, matches `^[A-Za-z][A-Za-z0-9_.-]{0,63}$` (safe for XML resource name derivation) |
| `android.shortcuts[i]` | `duplicate` | ERROR | Every static shortcut `id` must be unique and stay distinct after lowercasing and replacing `.` and `-` with `_` |
| `android.shortcuts[i].shortLabel` | `required` / `invalid_regex` | ERROR | Non-blank; if starting with `@`, must match `^@string/[A-Za-z_][A-Za-z0-9_]*$` |
| `android.shortcuts[i].shortLabel` | `too_long` | WARNING | Literal label > 10 chars (Android's recommended short-label limit before truncation) |
| `android.shortcuts[i].longLabel` | `required` / `invalid_regex` / `too_long` | ERROR / WARNING | When present, non-blank (or valid `@string/...`); literal > 25 chars warns |
| `android.shortcuts[i].disabledMessage` | `required` / `invalid_regex` | ERROR | When present, non-blank (or valid `@string/...`) |
| `android.shortcuts[i].icon` | `invalid_regex` | ERROR | When present, must satisfy `CrowThemeResources.isIconRef` (`CrowThemeResources.kt:87, 118`) |
| `android.shortcuts[i].route` | `required` / `invalid_regex` | ERROR | Non-blank; must either start with `/` (no whitespace or `#`) or match `CrowDeepLinks.PATTERN` (`CrowDeepLinks.kt:35-36`) |
| `android.shortcuts` | `too_big` | ERROR / WARNING | Error if > 10 (exceeds typical platform activity cap); warning if > 4 (launchers display at most 4) |
| Build-time (`CrowAppGenerator.kt`) | `CrowAppException` | ERROR | `android.shortcuts` requires `@CrowApp` (same rule as `CrowDeepLinks.NEEDS_CROW_APP`, `CrowDeepLinks.kt:43-44`) |

### 3.3 Generated XML & Manifest (identical across both build paths)

New `CrowShortcutsResources` object in `crow-codegen/src/main/kotlin/crow/codegen/app/CrowShortcutsResources.kt` (mirroring `CrowBackupResources.kt` and `CrowAssistantResources.kt`):

1. **`res/values/crow_shortcuts_strings.xml`** — Android's `ShortcutService` parser **rejects literal strings** in `shortcuts.xml` (every label attribute must be `@string/...`). For each literal `shortLabel`/`longLabel`/`disabledMessage`, generate `<string name="crow_shortcut_<sanitizedId>_short_label">...</string>`. Explicit `@string/...` values pass through unchanged so apps can localize them in `values-<lang>/`.
2. **`res/xml/crow_shortcuts.xml`** — For each static shortcut:
   ```xml
   <shortcut
       android:shortcutId="new_chat"
       android:enabled="true"
       android:icon="@drawable/ic_new_chat"
       android:shortcutShortLabel="@string/crow_shortcut_new_chat_short_label"
       android:shortcutLongLabel="@string/crow_shortcut_new_chat_long_label">
       <intent
           android:action="android.intent.action.VIEW"
           android:targetPackage="<applicationId>"
           android:targetClass="<qualifiedLauncherActivity>"
           android:data="crow-shortcut://chat/new">
           <extra android:name="crow.system.SHORTCUT_ID" android:value="new_chat" />
       </intent>
   </shortcut>
   ```
3. **Manifest entry (`CrowAppGenerator.kt:1092-1146`):** When `shortcuts.isNotEmpty()`, emit inside the generated launcher `<activity>`:
   ```xml
   <meta-data
       android:name="android.app.shortcuts"
       android:resource="@xml/crow_shortcuts" />
   ```
4. **Both build paths (`BUILD-PATHS.md`):**
   - **Gradle (`build-logic/.../CrowAppPlugin.kt`):** Add `GenerateCrowShortcutsResources` task wired to `variant.sources.res.addGeneratedSourceDirectory` alongside `GenerateCrowBackupResources` (`CrowAppPlugin.kt:612`) and `GenerateCrowAssistantResources` (`CrowAppPlugin.kt:633`). Pass `hasShortcuts` to `CrowManifestOptions`.
   - **`crow-build`:** Write `CrowShortcutsResources.files(...)` in `AndroidBuildPipeline.kt` (next to lines `682, 692`) and `TestResourcesBuilder.kt` (next to lines `230, 239`).
   - **Parity:** Add 1–2 static shortcuts to `apps/showcase/crow.jsonc` so `gradle checkBuildParity` verifies both APKs produce identical `AndroidManifest.xml`, `res/xml/crow_shortcuts.xml`, and string table entries.

---

## 4. Route Target Resolution & Security

1. **URI encoding:**
   - Relative paths (`"/chat/new"`, `Routes.Chats.Id(42).url` → `"/chats/42?draft=hi"`): encoded as `crow-shortcut://<pathWithoutLeadingSlash>` (and `"/"` → `"crow-shortcut:///"`).
   - Full URIs (`"raven://agent/primary"`): used verbatim.
   - `crow-router`'s `splitUrl` (`crow-router/src/main/kotlin/crow/router/Routes.kt:363-378`) **already** maps any non-`http(s)` custom scheme by prepending `/` to the authority+path (`crow-shortcut://chats/42?draft=hi` → path `"/chats/42"`, query `"draft=hi"`). Zero changes needed to `splitUrl` or `RouteTable.match` (`Routes.kt:298-309`).
2. **Delivery through `CrowActivity`:**
   - Static, dynamic, and pinned shortcuts all fire an explicit `Intent(Intent.ACTION_VIEW, uri)` with `component = ComponentName(applicationId, launcherActivity)` and `EXTRA_SHORTCUT_ID = id`.
   - On cold start (`CrowActivity.kt:232-245`) and warm start (`onNewIntent`, `CrowActivity.kt:319-328`):
     - If `intent.getStringExtra(EXTRA_SHORTCUT_ID)` is present and `(intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0`, call `processHost?.shortcuts?.reportUsed(shortcutId)` (so shortcut opens automatically improve launcher ranking) and deliver `uri` to `androidHost`, but only when `savedInstanceState == null` (SH2 review: a restore after process death hands back the intent that first created the activity, with no Recents flag when the person taps the app icon, so delivering then would replay a handled shortcut; Recents replays are ignored via `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`).
     - `RouterHost` (`crow-router/src/main/kotlin/crow/router/RouterHost.kt:96-106`) receives `uri` via `host.onDeepLink` and calls `router.open(uri, cold)` (`Router.kt:281-303`), restoring the parent chain on cold launch and respecting `router.ready()`. Non-`crow-router` apps (like Raven, `apps/raven/src/main/kotlin/crow/raven/RavenApp.kt:185`) receive `uri` in their existing `appHost.onDeepLink` handler.
3. **Security boundary (exported launcher activity):**
   Because the launcher `<activity>` is `android:exported="true"`, a third-party app could send an explicit `ACTION_VIEW` intent with `crow-shortcut://...` to it. Therefore, **shortcuts must NOT bypass `Router.open`'s route opt-in (`Router.kt:287`)**: any `crow-router` page opened by a shortcut must declare `routeConfig { deepLink = true }` (or a new `routeConfig { shortcut = true }` flag — see Open Decision 2). In debug builds, `Shortcuts` / `Router` logs a clear warning if a shortcut URI matches a route whose `deepLink` is `false`.

---

## 5. Android API-Level Behavior (`minSdk = 26`, No AndroidX)

`CrowManifest.kt:132` defaults `minSdk = 26` (Android 8.0), which is strictly newer than `ShortcutManager` (API 25) and matches `AdaptiveIconDrawable` + `requestPinShortcut` (API 26). No AndroidX `ShortcutManagerCompat` is needed.

| API level | Platform API used | Behavior & limits |
|---|---|---|
| **26+ (`minSdk`)** | `ShortcutManager`, `ShortcutInfo.Builder`, `Icon.createWithAdaptiveBitmap`, `isRequestPinShortcutSupported()`, `requestPinShortcut()`, `setDynamicShortcuts()`, `updateShortcuts()`, `removeDynamicShortcuts()`, `disableShortcuts()`, `reportShortcutUsed()` | Static + dynamic count against `getMaxShortcutCountPerActivity()` (typically 5–15; launchers show 4). Background `setDynamicShortcuts` calls are rate-limited (`isRateLimitingActive()`): when `true`, `AndroidShortcuts` defers the sync until `process.isForeground` flips `true` instead of silently dropping updates. `requestPinShortcut` passes a non-exported `PendingIntent` broadcast to refresh `pinnedIds` immediately on user confirmation. |
| **29+ (Android 10)** | `ShortcutInfo.Builder.setLongLived(true)`, `setPersons(Array<Person>)`, `setLocusId(LocusId)` | Required for conversation shortcuts and Direct Share (`<share-target>`). Ignored cleanly on API 26–28. |
| **30+ (Android 11)** | `ShortcutManager.pushDynamicShortcut(ShortcutInfo)`, `removeLongLivedShortcuts(ids)`, `Notification.Builder.setShortcutId(id)` | `pushDynamicShortcut` auto-evicts the lowest-ranked dynamic shortcut when at cap, **does not** count against background rate limits, and retains long-lived shortcuts in Android's cached shortcut store for the Conversations shade and Bubbles. |
| **32+ (Android 12L+)** | `getShortcuts(FLAG_MATCH_DYNAMIC \| FLAG_MATCH_PINNED \| FLAG_MATCH_CACHED)` | Used internally when reconciling dynamic vs cached long-lived conversation shortcuts. |

---

## 6. Raven Conversation Shortcuts

Raven (`apps/raven`, `crow-agent-android/src/main/kotlin/crow/agent/android/AgentNotifier.kt`) already gives each raven a `MessagingStyle` notification (`AgentNotifier.kt:72-73`) and a `raven://agent/<id>` deep link (`RavenApp.kt:182-212`). With `crow-system` shortcuts:

1. In `apps/raven/crow.jsonc`, declare static `"New message"` / `"Ravens"` shortcuts and `"shareTargets": [{ "category": "crow.shortcut.category.TEXT_SHARE_TARGET", "mimeTypes": ["text/plain"] }]`.
2. In Raven's process entry, `process.shortcuts.sync(process.owner)` publishes active ravens as long-lived conversation shortcuts (`id = "raven:${raven.id}"`, `target = ShortcutTarget.Uri("raven://agent/${raven.id}")`, `isBot = false`, monogram or avatar icon). Decided at the SH5 review (2026-12-08): Android leaves a notification whose shortcut's persons are all bots out of the Conversations section (no Priority, no bubbles); that rule is for automated senders, and a raven is a companion the user talks to.
3. `AgentNotifier` attaches `shortcutId = "raven:${agentId}"` to each raven's `MessagingStyle` notification (`Notifications.kt:182`), placing raven replies in Android 11+'s Conversations shade section and enabling user-opted Bubbles.
4. `AgentNotifier.deleteAgent(agentId)` (`AgentNotifier.kt:183`) calls `process.shortcuts.remove(listOf("raven:$agentId"), includeLongLived = true)` and `disable(..., "Raven deleted")` for any pinned shortcut.

---

## 7. Testing & Real Launcher Verification

- **Headless / JVM (`FakeShortcuts` in `crow-system`):** Auto-installed on `TestProcessHost`. Stores static (optional test seed), dynamic, long-lived, pinned, and disabled shortcuts; enforces configurable `maxDynamicCount` and simulated `rateLimited` flag; records `usedIds: List<String>`; exposes `tap(id)` (fires `AppHost.onDeepLink` + records usage), `confirmPin(id)` / `rejectPin(id)`, and `setPinSupported(Boolean)`.
- **Property tests (`crow-system`):** Fuzz `AppShortcuts` / `Shortcuts.sync` with random reactive lists, ranks, static counts, and `maxDynamicCount` bounds, asserting: (a) pushed list length `<= maxDynamicCount`; (b) identical signal outputs trigger zero redundant `setDynamic` calls; (c) owner disposal leaves `subscriberCount == 0`; (d) `disable`/`remove` never leaves stale active entries.
- **Build-path parity (`crow-codegen`, `crow-build`, `build-logic`):** Unit tests for `CrowShortcutsResources` (XML escaping, `@string/...` pass-through vs generated string entries, `share-target`), `ManifestValidator` (every error/warning code in §3.2), `CrowAppGenerator` (`<meta-data>`, `NEEDS_CROW_APP`), and `gradle checkBuildParity` on `apps/showcase`.
- **Real launcher checks (required because OEM launchers diverge):** Verify on **Pixel Launcher** (AOSP/Google), **Samsung One UI Home**, and **Xiaomi MIUI/HyperOS Launcher** (founder's Snapdragon 695 phone):
  1. Long-press menu renders static + dynamic shortcuts in order (4-item visual budget).
  2. Adaptive icons from `crow-symbols`, photos, and monograms show zero clipping or white margins across circle/squircle masks.
  3. Pinned shortcut dialog completes, icon lands on Home, `pinnedIds` updates reactively, and disabling shows `disabledMessage`.
  4. Cold launch, warm launch, and Recents restore route cleanly without replaying stale shortcuts.
  5. Raven's conversation shortcuts group notifications in the Conversations section and appear in the Android Share sheet.

---

## 8. Build Slices

| Slice | Scope & Modules | Verification |
|---|---|---|
| **SH1** | `crow.jsonc` `android.shortcuts`, `ManifestValidator`, `CrowManifestSchema`, `CrowShortcutsResources`, `CrowAppGenerator` `<meta-data>`, Gradle `GenerateCrowShortcutsResources`, `crow-build` + `TestResourcesBuilder`, `apps/showcase` parity | `crow-codegen:test`, `build-logic:test`, `crow-build:test`, `gradle checkBuildParity` |
| **SH2** | `crow-system` `Shortcuts`, `ShortcutTarget`, `ShortcutIcon` (`Resource`, `AdaptiveImage`, `AdaptiveFile`, `Monogram`), `AndroidShortcuts` (API 26–36 dynamic + pinned + usage + rate-limit deferral), `AppShortcuts` / `sync`, `FakeShortcuts`, `CrowActivity` `EXTRA_SHORTCUT_ID` + `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` handling | `crow-system:testReleaseUnitTest`, `crow-ui:testReleaseUnitTest`, property tests for sync/truncation/leaks, `checkApi`, `checkCoreIndependence`, emulator check |
| **SH3** | Adaptive icon rasterizer for `crow.ui.VectorSymbol` (`crow-symbols`) and `crow-image` sources, with off-thread LRU caching | Robolectric bitmap pixel tests checking 108 dp bleed + 72 dp safe-zone centering for `VectorSymbol` (glyph + vector fallback), photo crop, and monogram |
| **SH4** | Conversation shortcuts (`longLived`, `ShortcutPerson`, `locusId`, `pushDynamic`, API 30+ `removeLongLivedShortcuts`) + `Notification.shortcutId` in `crow-system` | Robolectric API 26, 29, 30, 34 tests + `FakeNotifications`/`FakeShortcuts` integration tests |
| **SH5** | Raven wiring (`apps/raven/crow.jsonc`, raven conversation shortcuts, `AgentNotifier.shortcutId`, `deleteAgent` cleanup) + real launcher verification matrix | Raven headless tests + Pixel / Samsung / Xiaomi launcher checklist |
| **SH6** | Receive shares: `ACTION_SEND` filter + `AppHost` incoming-share API + `android.shareTargets`; design reviewed first | Design review + unit/parity/launcher tests |

---

## 9. Open Decisions for Review

1. **`VectorSymbol` icon API placement (`crow-system` vs `crow-ui`):** `crow-system` already has `implementation(project(":crow-ui"))` (`crow-system/build.gradle.kts:41`), while `crow-agent-android` depends on `crow-system` without `crow-ui` (`crow-agent-android/build.gradle.kts:38-44`). Should:
   - **(A, recommended)** `crow-ui` expose `VectorSymbol.toAdaptiveIconPng(tint, background, sizePx = 216): ByteArray` (pure `crow-ui`, zero circular dependency, keeps `crow-system`'s public API free of UI types), OR
   - **(B)** `crow-system` promote `crow-ui` to `api` and expose `ShortcutIcon.Symbol(symbol: VectorSymbol, tint: Int, background: Int)` directly (ergonomically nicer one-liner, but puts `crow-ui` on `crow-agent-android`'s compile classpath)?
2. **Shortcut route opt-in (`deepLink` vs `shortcut`):** Should `crow-router` require `routeConfig { deepLink = true }` on shortcut-targeted pages (zero new config concepts, already matches exported-activity security), or add a separate `routeConfig { shortcut = true }`?
3. **Static shortcut icons from `crow-symbols` in `crow.jsonc`:** In v1, static shortcuts in `crow.jsonc` accept `@drawable/...` / `@mipmap/...` (matching `android.splash.icon`, because `crow-codegen` only ships symbol names in `SymbolKeepChecker.kt:31`, not vector paths). Should v1 stay `@drawable/...` only, or should `crow-codegen` eventually bundle vector paths to generate adaptive XML drawables from `"symbol": "rounded:add"`?
4. **Notification Bubbles (`BubbleMetadata`):** SH4 wires `Notification.shortcutId` (Conversations shade + prerequisite for Bubbles). Should `BubbleConfig` (requiring an explicit `resizeableActivity` bubble activity declaration in `crow.jsonc`) be deferred until Raven asks for floating bubbles, or included in SH4?

## 10. Decisions (Claude review, 2026-12-08)

1. ~~**(A):** `crow-ui` exposes `VectorSymbol.toAdaptiveIconPng(...)`; `crow-system`'s public API stays free of UI types.~~ **Reversed in the SH3 review:** building the PNG inside an `AppShortcuts` block rasterized on the UI thread on every change. `ShortcutIcon.Symbol(symbol, tint, background, style)` is pure data that `AndroidShortcuts` draws off the main thread; `crow-system` exposes `crow-ui` as `api`, and `crow-ui` adds only `VectorSymbol.toAdaptiveIconBitmap`.
2. **Reuse `routeConfig { deepLink = true }`.** The launcher activity is exported, so a shortcut route is the same boundary as a deep link; no new concept.
3. **v1 static icons are `@drawable/...` / `@mipmap/...` only.**
4. **Bubbles deferred.** SH4 ships `Notification.shortcutId` only; `BubbleConfig` waits until Raven asks for floating bubbles.
5. **Receiving shares moves out of SH1 into its own slice (SH6, design first).** A `<share-target>` only appears when the target activity has an `ACTION_SEND` filter for those MIME types, and the app needs a way to receive the shared content (text, streams); neither existed, so `android.shareTargets` would have produced a target that never shows or drops what was shared. SH6 designs both (the filter plus an `AppHost` API for incoming shares) before `android.shareTargets` returns.
