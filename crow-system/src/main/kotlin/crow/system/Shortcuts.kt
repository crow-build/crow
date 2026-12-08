package crow.system

import crow.router.Route
import crow.runtime.LocalProcessHost
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.runtime.SHORTCUT_URI_SCHEME
import crow.signals.Disposable
import crow.signals.NoOwnerException
import crow.signals.Owner
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.effect
import crow.signals.runWithOwner
import crow.signals.untrack
import crow.ui.SymbolStyle
import crow.ui.VectorSymbol
import crow.ui.node.androidContext

/**
 * Destination opened when the user taps an app shortcut (`SHORTCUTS.md` §2, §4).
 *
 * Both variants deliver their resolved URI through `CrowActivity`'s existing deep-link pipeline
 * (`AppHost.onDeepLink` / `RouterHost`), preserving `crow-router`'s `routeConfig { deepLink = true
 * }` security boundary. Choose [Route] when your app uses `crow-router` and [Uri] when routing
 * manually through `AppHost.onDeepLink`.
 */
public sealed interface ShortcutTarget {
    /**
     * Typed `crow-router` destination encoded via [crow.router.Route.url] using the
     * `crow-shortcut://` scheme (`SHORTCUTS.md` §4.1). Use when targeting a `crow-router` page
     * that opts in with `routeConfig { deepLink = true }`.
     *
     * @property route Typed destination whose URL is encoded into the shortcut launch intent.
     */
    public data class Route(public val route: crow.router.Route) : ShortcutTarget

    /**
     * Explicit deep-link URI (for example, `"raven://agent/primary"` or `"crow://showcase/glass"`),
     * used when an app handles incoming links directly via `AppHost.onDeepLink`.
     *
     * @property uri Non-blank target URI delivered verbatim when the shortcut is tapped.
     */
    public data class Uri(public val uri: String) : ShortcutTarget {
        init {
            require(uri.isNotBlank()) { "ShortcutTarget.Uri must not be blank" }
        }
    }
}

/**
 * Icon rendered for a dynamic or pinned shortcut (`SHORTCUTS.md` §2, §2.3).
 *
 * Pure data variants keep shortcut descriptors testable in JVM fakes ([FakeShortcuts]) with value
 * equality for reactive diffing. On Android, `ProcessHost.shortcuts` draws [Symbol],
 * [AdaptiveImage], [AdaptiveFile] and [Monogram] icons off the main thread (`Dispatchers.Default`)
 * onto Android's 108 dp adaptive canvas (72 dp safe zone) and keeps recent ones in a small cache,
 * so an [AppShortcuts] block can describe icons freely.
 *
 * For an image from `crow-image`, pass its encoded bytes as [AdaptiveImage] or its file as
 * [AdaptiveFile]; both are center-cropped full bleed.
 */
public sealed interface ShortcutIcon {
    /**
     * App drawable or mipmap resource id (`R.drawable.*` / `R.mipmap.*`). Use when shipping a
     * static vector or adaptive drawable bundled in app resources.
     *
     * @property resId Non-zero Android drawable or mipmap resource identifier.
     */
    public data class Resource(public val resId: Int) : ShortcutIcon {
        init {
            require(resId != 0) { "ShortcutIcon.Resource resId must not be 0" }
        }
    }

    /**
     * A [VectorSymbol] (for example from `crow-symbols`) drawn in [tint] at 48 dp in the middle of a
     * full-bleed [background], the way `Icon` draws it (variable-font glyph when the app ships the
     * font, vector paths otherwise). Use it for shortcuts that stand for a place or an action.
     *
     * Equality uses the symbol's identity, which is what `crow-symbols` constants give you.
     *
     * @property symbol The symbol to draw.
     * @property tint ARGB color of the symbol.
     * @property background ARGB color of the whole adaptive canvas.
     * @property style Fill, weight, grade and softness of the symbol.
     */
    public data class Symbol(
        public val symbol: VectorSymbol,
        public val tint: Int,
        public val background: Int,
        public val style: SymbolStyle = SymbolStyle.Regular,
    ) : ShortcutIcon

    /**
     * Encoded PNG/JPEG/WebP image bytes scaled center-crop across the 108 dp adaptive canvas. Use
     * for in-memory thumbnails, generated icon PNGs, or cached avatars without touching disk;
     * implements byte-content equality so reactive [AppShortcuts] syncs avoid redundant pushes.
     *
     * @property bytes Non-empty encoded image payload.
     */
    public data class AdaptiveImage(public val bytes: ByteArray) : ShortcutIcon {
        init {
            require(bytes.isNotEmpty()) { "ShortcutIcon.AdaptiveImage bytes must not be empty" }
        }

        override fun equals(other: Any?): Boolean =
            this === other || (other is AdaptiveImage && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()
    }

    /**
     * Local file path decoded with downsampling and center-cropped across the 108 dp adaptive
     * canvas. Use for on-disk user photos or downloaded avatar files.
     *
     * @property path Non-blank filesystem path to an encoded image file.
     */
    public data class AdaptiveFile(public val path: String) : ShortcutIcon {
        init {
            require(path.isNotBlank()) { "ShortcutIcon.AdaptiveFile path must not be blank" }
        }
    }

    /**
     * Monogram badge (1–2 uppercase characters centered inside the 72 dp adaptive safe zone on
     * [backgroundColor]). Use as a lightweight avatar or studio badge when no photo or drawable
     * resource is available.
     *
     * @property text Non-blank source text from which up to 2 uppercase characters are rendered.
     * @property backgroundColor ARGB fill color painted across the full 108 dp adaptive bleed.
     * @property textColor ARGB foreground color for the centered monogram glyphs (default white).
     */
    public data class Monogram(
        public val text: String,
        public val backgroundColor: Int,
        public val textColor: Int = 0xFFFFFFFF.toInt(),
    ) : ShortcutIcon {
        init {
            require(text.isNotBlank()) { "ShortcutIcon.Monogram text must not be blank" }
        }
    }
}

/**
 * Person metadata attached to a conversation shortcut (`SHORTCUTS.md` §2).
 *
 * On Android 10+ (API 29+), translated to `android.app.Person` and passed to
 * `ShortcutInfo.Builder.setPersons` so the system Conversations shade, Direct Share, and launcher
 * predictions identify the conversation participant. Ignored cleanly on API 26–28.
 *
 * @property name Non-blank display name of the person or agent.
 * @property key Optional stable non-blank identifier for deduplicating the person across updates.
 * @property icon Optional avatar rendered as an adaptive icon (cached alongside shortcut icons).
 * @property isBot `true` when this participant is an automated bot or AI agent (e.g. a Raven).
 * @property isImportant `true` when messages from this person are considered high priority.
 */
public data class ShortcutPerson(
    public val name: String,
    public val key: String? = null,
    public val icon: ShortcutIcon? = null,
    public val isBot: Boolean = false,
    public val isImportant: Boolean = false,
) {
    init {
        require(name.isNotBlank()) { "ShortcutPerson name must not be blank" }
        require(key == null || key.isNotBlank()) {
            "ShortcutPerson key must not be blank when provided"
        }
    }
}

/**
 * Standard Android shortcut categories used for conversation classification and Direct Share
 * (`SHORTCUTS.md` §2).
 */
public object ShortcutCategories {
    /** Conversation / messaging share-target category matching `<share-target>` declarations. */
    public const val TEXT_SHARE_TARGET: String = "crow.shortcut.category.TEXT_SHARE_TARGET"
}

/**
 * Declarative descriptor for a dynamic, pinned, or conversation app shortcut (`SHORTCUTS.md` §2).
 *
 * Pass to [Shortcuts.setDynamic], [Shortcuts.pushDynamic], [Shortcuts.requestPin], or
 * [ShortcutScope.add] when you need full control over rank, labels, disabled text, icons, or
 * conversation metadata.
 *
 * @property id Stable non-blank identifier used for updates, usage reporting, removal, disabling,
 *   and [Notification.shortcutId] linking.
 * @property shortLabel Concise launcher label (recommended <= 10 characters to avoid truncation).
 * @property target Destination opened when the user taps the shortcut.
 * @property longLabel Optional expanded label shown when the launcher has room (recommended <= 25
 *   characters).
 * @property disabledMessage Optional message shown by launchers if the user taps a disabled pinned
 *   shortcut on Home.
 * @property icon Optional shortcut icon; when `null`, launchers fall back to the app icon.
 * @property rank Non-negative display priority (lower values sort first; ties preserve input
 *   order).
 * @property longLived When `true`, marks the shortcut long-lived on Android 10+ (API 29+) so
 *   Android retains it in cached conversation storage for the Conversations shade even after
 *   eviction from the active dynamic list.
 * @property persons Optional conversation participants attached on Android 10+ (API 29+).
 * @property categories Optional launcher / share-target category names (see [ShortcutCategories]).
 * @property locusId Optional Android 10+ `LocusId` string linking the shortcut to a conversation
 *   context for system prediction surfaces.
 */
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
) {
    init {
        require(id.isNotBlank()) { "Shortcut id must not be blank" }
        require(shortLabel.isNotBlank()) { "Shortcut shortLabel must not be blank" }
        require(longLabel == null || longLabel.isNotBlank()) {
            "Shortcut longLabel must not be blank when provided"
        }
        require(disabledMessage == null || disabledMessage.isNotBlank()) {
            "Shortcut disabledMessage must not be blank when provided"
        }
        require(rank >= 0) { "Shortcut rank must be non-negative: $rank" }
        require(categories.all { it.isNotBlank() }) {
            "Shortcut categories must not contain blank entries"
        }
        require(locusId == null || locusId.isNotBlank()) {
            "Shortcut locusId must not be blank when provided"
        }
    }
}

/** Outcome of [Shortcuts.requestPin] (`SHORTCUTS.md` §2). */
public enum class ShortcutPinResult {
    /** The launcher accepted the pin request and will prompt the user for confirmation. */
    Requested,

    /** The current default launcher does not support pinned shortcuts. */
    Unsupported,

    /** A pinned shortcut with the same [Shortcut.id] already exists on the home screen. */
    AlreadyPinned,
}

/**
 * Process-scoped app shortcuts controller (`SHORTCUTS.md` §2), accessed via
 * [ProcessHost.shortcuts].
 *
 * Manages dynamic launcher shortcuts, home-screen pinned shortcuts, usage reporting for launcher
 * ranking, rate-limit deferral on background updates, and owner-scoped reactive synchronization via
 * [sync] / [AppShortcuts].
 */
public interface Shortcuts {
    /**
     * Effective dynamic shortcut budget (`getMaxShortcutCountPerActivity() - staticCount`, >= 0).
     *
     * Static shortcuts declared in `crow.jsonc` share the same per-activity platform limit, so read
     * this before trimming dynamic entries manually or let [setDynamic] / [sync] truncate for you.
     */
    public val maxDynamicCount: Int

    /**
     * Whether the current default launcher supports pinned home-screen shortcuts (API 26+). Check
     * before showing a "Pin to Home" affordance in UI.
     */
    public val isPinSupported: Boolean

    /**
     * Reactive set of currently pinned shortcut ids; refreshes on foreground return and when the
     * launcher confirms a pin request. Read inside UI or effects to toggle "Pinned" state.
     */
    public val pinnedIds: Read<Set<String>>

    /**
     * Replaces the dynamic shortcut list, ordering by [Shortcut.rank] (preserving declaration order
     * on ties) and truncating to [maxDynamicCount]. Prefer [sync] or [AppShortcuts] when shortcuts
     * derive from reactive signals, and use [setDynamic] for one-shot imperative publishes.
     *
     * **Threading:** Validation, normalization, and background rate-limit checks run synchronously
     * on the calling thread (throwing [IllegalArgumentException] immediately on duplicate
     * [Shortcut.id] values). On Android, drawing icons ([ShortcutIcon.Symbol], `AdaptiveImage`,
     * `AdaptiveFile`, `Monogram`), their LRU cache, and `ShortcutManager.setDynamicShortcuts` run
     * off the UI thread on `Dispatchers.Default` so reactive effects on `Dispatchers.Crow` never
     * block. Every change ([setDynamic], [pushDynamic], [remove], [disable], [removeAll]) applies
     * in call order, so a later call always lands after an earlier one; a list replaced by a newer
     * [setDynamic] before its turn is skipped. Disposing `ProcessHost.owner` drops pending work and
     * clears cached bitmaps.
     *
     * Returns `true` when accepted for publishing (immediately in [FakeShortcuts], or scheduled
     * off-thread on Android), or `false` when deferred due to platform background rate limiting
     * (pending updates automatically flush on the next foreground return).
     */
    public fun setDynamic(shortcuts: List<Shortcut>): Boolean

    /**
     * Pushes a single dynamic or long-lived conversation [shortcut] (`SHORTCUTS.md` §2, §5).
     *
     * On Android 11+ (API 30+), delegates off-thread to `ShortcutManager.pushDynamicShortcut`,
     * which automatically evicts the lowest-ranked dynamic shortcut when at capacity, does not
     * count against background rate limits, and retains `longLived = true` shortcuts in Android's
     * cached store for the Conversations shade. On Android 8–10 (API 26–29), merges [shortcut]
     * into the current dynamic list in rank order (truncated to [maxDynamicCount]) and publishes
     * through the same off-thread pipeline as [setDynamic].
     *
     * Returns `true` when accepted for publishing, or `false` if deferred on API 26–29 due to
     * background rate limiting or when the controller is closed / unavailable.
     */
    public fun pushDynamic(shortcut: Shortcut): Boolean

    /**
     * Reports that the user opened or interacted with [id] so launchers and prediction surfaces
     * rank it higher. Call when navigating to an entity inside the app that also has a shortcut
     * (shortcut taps themselves report usage automatically through `CrowActivity`).
     */
    public fun reportUsed(id: String)

    /**
     * Asks the default launcher to pin [shortcut] to the home screen. Call from a foreground user
     * action (such as tapping a "Pin to Home" button); returns [ShortcutPinResult.AlreadyPinned] if
     * [shortcut]'s id is already pinned or [ShortcutPinResult.Unsupported] if the launcher declines.
     *
     * **Threading:** On Android, reuses the same content-keyed icon LRU cache as [setDynamic]; if
     * the icon is not yet cached, it is rasterized synchronously on the calling thread so the
     * launcher's acceptance result can be returned immediately.
     */
    public fun requestPin(shortcut: Shortcut): ShortcutPinResult

    /**
     * Disables pinned or dynamic shortcuts with [ids] and shows [message] if tapped on Home. Call
     * when the underlying item is deleted or revoked so existing home-screen icons fail gracefully
     * instead of opening a broken route.
     */
    public fun disable(ids: List<String>, message: String)

    /**
     * Removes dynamic shortcuts matching [ids] without affecting already-pinned home-screen icons
     * (use [disable] to explain why a deleted item is no longer available on Home).
     *
     * When [includeLongLived] is `true`, also evicts cached long-lived conversation shortcuts via
     * `ShortcutManager.removeLongLivedShortcuts` on Android 11+ (API 30+) — call when deleting a
     * conversation or agent so stale entries disappear from the Conversations shade.
     */
    public fun remove(ids: List<String>, includeLongLived: Boolean = false)

    /**
     * Removes all dynamic shortcuts (for example, on sign-out so account-scoped quick actions are
     * cleared immediately from the launcher menu).
     */
    public fun removeAll()

    /**
     * Reactively syncs dynamic shortcuts with signals read in [build] while [owner] is live.
     *
     * Identical normalized outputs (after rank sorting and truncation to [maxDynamicCount]) trigger
     * zero redundant [setDynamic] calls. Disposing the returned [Disposable] or [owner] detaches
     * all signal subscriptions without clearing already-published launcher shortcuts.
     */
    public fun sync(owner: Owner? = currentOwner(), build: ShortcutScope.() -> Unit): Disposable =
        syncShortcuts(this, owner, build)
}

/**
 * DSL receiver for declaring dynamic shortcuts inside [Shortcuts.sync] and [AppShortcuts]
 * (`SHORTCUTS.md` §2).
 */
public class ShortcutScope {
    private val entries = ArrayList<Shortcut>()

    /**
     * Declares a dynamic shortcut opening a typed `crow-router` [route], assigning its rank from
     * declaration order inside this scope. Use when your app routes with `crow-router`.
     */
    public fun shortcut(
        id: String,
        shortLabel: String,
        route: Route,
        longLabel: String? = null,
        icon: ShortcutIcon? = null,
        disabledMessage: String? = null,
    ) {
        entries +=
            Shortcut(
                id = id,
                shortLabel = shortLabel,
                target = ShortcutTarget.Route(route),
                longLabel = longLabel,
                disabledMessage = disabledMessage,
                icon = icon,
                rank = entries.size,
            )
    }

    /**
     * Declares a dynamic shortcut opening an explicit deep-link [uri], assigning its rank from
     * declaration order inside this scope. Use when your app handles links via `AppHost.onDeepLink`.
     */
    public fun shortcut(
        id: String,
        shortLabel: String,
        uri: String,
        longLabel: String? = null,
        icon: ShortcutIcon? = null,
        disabledMessage: String? = null,
    ) {
        entries +=
            Shortcut(
                id = id,
                shortLabel = shortLabel,
                target = ShortcutTarget.Uri(uri),
                longLabel = longLabel,
                disabledMessage = disabledMessage,
                icon = icon,
                rank = entries.size,
            )
    }

    /**
     * Declares a long-lived conversation shortcut for [name] opening [target] (`SHORTCUTS.md` §2).
     *
     * Sets `longLived = true`, attaches a [ShortcutPerson] with `key = id`, assigns [categories]
     * (defaulting to [ShortcutCategories.TEXT_SHARE_TARGET]), and sets `locusId` (defaulting to
     * [id]) so Android 11+ groups matching [Notification.shortcutId] notifications in the
     * Conversations shade.
     */
    public fun conversation(
        id: String,
        name: String,
        target: ShortcutTarget,
        icon: ShortcutIcon? = null,
        isBot: Boolean = false,
        isImportant: Boolean = false,
        categories: Set<String> = setOf(ShortcutCategories.TEXT_SHARE_TARGET),
        locusId: String? = id,
        disabledMessage: String? = null,
    ) {
        entries +=
            Shortcut(
                id = id,
                shortLabel = name,
                target = target,
                longLabel = name,
                disabledMessage = disabledMessage,
                icon = icon,
                rank = entries.size,
                longLived = true,
                persons =
                    listOf(
                        ShortcutPerson(
                            name = name,
                            key = id,
                            icon = icon,
                            isBot = isBot,
                            isImportant = isImportant,
                        )
                    ),
                categories = categories,
                locusId = locusId,
            )
    }

    /**
     * Adds a pre-built [Shortcut] descriptor, preserving its explicit [Shortcut.rank]. Use when
     * ranking shortcuts numerically instead of by declaration order.
     */
    public fun add(shortcut: Shortcut) {
        entries += shortcut
    }

    internal fun buildList(): List<Shortcut> = entries.toList()
}

/**
 * [ProcessKey] attaching the [Shortcuts] capability to a [ProcessHost].
 *
 * Tests using `TestProcessHost` can pre-install a configured [FakeShortcuts] under this key before
 * accessing [ProcessHost.shortcuts], or let [ProcessHost.shortcuts] attach one automatically.
 */
public val ShortcutsProcessKey: ProcessKey<Shortcuts> = ProcessKey("crow.system.shortcuts")

/**
 * Process-scoped [Shortcuts] capability (`SHORTCUTS.md` §1–2).
 *
 * On an Android `CrowApplication`-backed [ProcessHost], this is backed by platform
 * `ShortcutManager` (API 26–36). On a non-Android [ProcessHost] (such as `TestProcessHost`), it
 * automatically creates a [FakeShortcuts] bound to this host.
 */
public val ProcessHost.shortcuts: Shortcuts
    get() =
        getOrPut(ShortcutsProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) AndroidShortcuts(this, ctx) else FakeShortcuts(this)
        }

/**
 * Owner-scoped reactive shortcut binding usable directly in `@Ui` screens or `@CrowApplication`
 * process code (`SHORTCUTS.md` §2).
 *
 * Tracks every signal read in [build], diffs the normalized list against the last applied list,
 * truncates to [Shortcuts.maxDynamicCount], and publishes updates through [ProcessHost.shortcuts].
 * Binds to the current reactive `Owner` when present, or falls back to [ProcessHost.owner] when
 * invoked directly in process startup code. Safe no-op when [process] is `null`.
 */
public fun AppShortcuts(
    process: ProcessHost? = untrack { LocalProcessHost.current },
    build: ShortcutScope.() -> Unit,
) {
    val host = process ?: return
    val owner = currentOwner() ?: host.owner
    host.shortcuts.sync(owner, build)
}

private val NoOpDisposable: Disposable = Disposable {}

internal fun ShortcutTarget.toUriString(): String =
    when (this) {
        is ShortcutTarget.Route -> encodeShortcutRouteUri(route.url)
        is ShortcutTarget.Uri -> uri
    }

internal fun encodeShortcutRouteUri(routeUrl: String): String {
    val trimmed = routeUrl.trim()
    require(trimmed.isNotEmpty()) { "Shortcut route URL must not be blank" }
    return when {
        trimmed == "/" || trimmed.startsWith("/?") -> "$SHORTCUT_URI_SCHEME://$trimmed"
        trimmed.startsWith("/") -> "$SHORTCUT_URI_SCHEME://${trimmed.removePrefix("/")}"
        else -> "$SHORTCUT_URI_SCHEME://$trimmed"
    }
}

internal fun normalizeDynamicShortcuts(
    shortcuts: List<Shortcut>,
    maxCount: Int,
): List<Shortcut> {
    val seenIds = HashSet<String>(shortcuts.size)
    for (shortcut in shortcuts) {
        require(seenIds.add(shortcut.id)) { "Duplicate shortcut id '${shortcut.id}'" }
    }
    val budget = maxCount.coerceAtLeast(0)
    if (budget == 0 || shortcuts.isEmpty()) return emptyList()
    return shortcuts.sortedBy { it.rank }.take(budget)
}

internal fun syncShortcuts(
    shortcuts: Shortcuts,
    owner: Owner?,
    build: ShortcutScope.() -> Unit,
): Disposable {
    if (owner == null) {
        throw NoOwnerException(
            "Shortcuts.sync() needs an owner; pass process.owner or call inside root { } / @Ui"
        )
    }
    if (owner.isDisposed) return NoOpDisposable
    var lastSubmitted: List<Shortcut>? = null
    return runWithOwner(owner) {
        effect(
            track = {
                val scope = ShortcutScope()
                scope.build()
                normalizeDynamicShortcuts(scope.buildList(), shortcuts.maxDynamicCount)
            },
            run = { next, _ ->
                if (next != lastSubmitted) {
                    shortcuts.setDynamic(next)
                    lastSubmitted = next
                }
            },
        )
    }
}
