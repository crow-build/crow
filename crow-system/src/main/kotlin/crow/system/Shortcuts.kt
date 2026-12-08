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
import crow.ui.node.androidContext

/**
 * Destination opened when the user taps an app shortcut (`SHORTCUTS.md` §2, §4).
 *
 * Both variants deliver their resolved URI through `CrowActivity`'s existing deep-link pipeline
 * (`AppHost.onDeepLink` / `RouterHost`), preserving `crow-router`'s `routeConfig { deepLink = true
 * }` security boundary.
 */
public sealed interface ShortcutTarget {
    /**
     * Typed `crow-router` destination encoded via [Route.url] using the `crow-shortcut://` scheme
     * (`SHORTCUTS.md` §4.1).
     */
    public data class Route(public val route: crow.router.Route) : ShortcutTarget

    /**
     * Explicit deep-link URI (for example, `"raven://agent/primary"` or `"crow://showcase/glass"`),
     * used by apps handling links via `AppHost.onDeepLink`.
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
 * Pure data variants work identically in JVM fakes (`FakeShortcuts`), while the Android
 * implementation maps them to platform `android.graphics.drawable.Icon` instances.
 */
public sealed interface ShortcutIcon {
    /** App drawable or mipmap resource id (`R.drawable.*` / `R.mipmap.*`). */
    public data class Resource(public val resId: Int) : ShortcutIcon {
        init {
            require(resId != 0) { "ShortcutIcon.Resource resId must not be 0" }
        }
    }

    /** Encoded PNG/JPEG/WebP image bytes scaled center-crop across the 108 dp adaptive canvas. */
    public data class AdaptiveImage(public val bytes: ByteArray) : ShortcutIcon {
        init {
            require(bytes.isNotEmpty()) { "ShortcutIcon.AdaptiveImage bytes must not be empty" }
        }

        override fun equals(other: Any?): Boolean =
            this === other || (other is AdaptiveImage && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()
    }

    /** Local file path decoded and center-cropped across the 108 dp adaptive canvas. */
    public data class AdaptiveFile(public val path: String) : ShortcutIcon {
        init {
            require(path.isNotBlank()) { "ShortcutIcon.AdaptiveFile path must not be blank" }
        }
    }

    /**
     * Monogram badge (1–2 characters centered in the 72 dp adaptive safe zone on
     * [backgroundColor]); ideal for avatars and quick actions.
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
 * Declarative descriptor for a dynamic or pinned app shortcut (`SHORTCUTS.md` §2).
 *
 * @param id Stable non-blank identifier used for updates, usage reporting, removal, and disabling.
 * @param shortLabel Concise launcher label (recommended <= 10 characters to avoid truncation).
 * @param target Destination opened when the user taps the shortcut.
 * @param longLabel Optional expanded label shown when the launcher has room (recommended <= 25
 *   characters).
 * @param disabledMessage Optional message shown by launchers if the user taps a disabled pinned
 *   shortcut on Home.
 * @param icon Optional shortcut icon; when `null`, launchers fall back to the app icon.
 * @param rank Non-negative display priority (lower values sort first; ties preserve input order).
 */
public data class Shortcut(
    public val id: String,
    public val shortLabel: String,
    public val target: ShortcutTarget,
    public val longLabel: String? = null,
    public val disabledMessage: String? = null,
    public val icon: ShortcutIcon? = null,
    public val rank: Int = 0,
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
    /** Effective dynamic shortcut budget (`getMaxShortcutCountPerActivity() - staticCount`, >= 0). */
    public val maxDynamicCount: Int

    /** Whether the current default launcher supports pinned shortcuts (API 26+). */
    public val isPinSupported: Boolean

    /** Reactive set of currently pinned shortcut ids; refreshes on foreground and pin callback. */
    public val pinnedIds: Read<Set<String>>

    /**
     * Replaces the dynamic shortcut list, ordering by [Shortcut.rank] (preserving declaration order
     * on ties) and truncating to [maxDynamicCount].
     *
     * Throws [IllegalArgumentException] if [shortcuts] contains duplicate [Shortcut.id] values.
     * Returns `true` when applied immediately, or `false` when deferred due to platform background
     * rate limiting (pending updates automatically flush on the next foreground return).
     */
    public fun setDynamic(shortcuts: List<Shortcut>): Boolean

    /** Reports that the user opened or interacted with [id] so launchers rank it higher. */
    public fun reportUsed(id: String)

    /** Asks the default launcher to pin [shortcut] to the home screen. */
    public fun requestPin(shortcut: Shortcut): ShortcutPinResult

    /** Disables pinned or dynamic shortcuts with [ids] and shows [message] if tapped on Home. */
    public fun disable(ids: List<String>, message: String)

    /** Removes dynamic shortcuts matching [ids]. */
    public fun remove(ids: List<String>)

    /** Removes all dynamic shortcuts. */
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

    /** Declares a dynamic shortcut opening a typed `crow-router` [route]. */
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

    /** Declares a dynamic shortcut opening an explicit deep-link [uri]. */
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

    /** Adds a pre-built [Shortcut] descriptor, preserving its explicit [Shortcut.rank]. */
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
    var lastPushed: List<Shortcut>? = null
    return runWithOwner(owner) {
        effect(
            track = {
                val scope = ShortcutScope()
                scope.build()
                normalizeDynamicShortcuts(scope.buildList(), shortcuts.maxDynamicCount)
            },
            run = { next, _ ->
                if (next != lastPushed) {
                    if (shortcuts.setDynamic(next)) {
                        lastPushed = next
                    }
                }
            },
        )
    }
}
