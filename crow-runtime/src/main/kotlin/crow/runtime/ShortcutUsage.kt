package crow.runtime

import crow.signals.currentOwner
import crow.signals.onCleanup

/**
 * Intent extra key carrying the tapped shortcut's identifier, matching
 * `CrowShortcutsResources.EXTRA_SHORTCUT_ID` in `crow-codegen` (`SHORTCUTS.md` §3.3, §4.2).
 *
 * Attached to static, dynamic, and pinned shortcut intents so `CrowActivity` can report shortcut
 * usage on launch and distinguish live shortcut launches from Recents replays.
 */
public const val EXTRA_SHORTCUT_ID: String = "crow.system.SHORTCUT_ID"

/**
 * Custom URI scheme used to encode relative route paths in shortcut intents, matching
 * `CrowShortcutsResources.SHORTCUT_SCHEME` in `crow-codegen` (`SHORTCUTS.md` §4.1).
 *
 * Used whenever a shortcut targets a relative `crow-router` path (such as `"/chats/42"`) so
 * `RouteTable.match` decodes it without colliding with `http(s)` links or app-specific deep-link
 * schemes.
 */
public const val SHORTCUT_URI_SCHEME: String = "crow-shortcut"

private class ShortcutUsageHub : AutoCloseable {
    private val lock = Any()
    private val listeners = ArrayList<(String) -> Unit>()

    fun subscribe(handler: (String) -> Unit): () -> Unit {
        synchronized(lock) { listeners += handler }
        val remove: () -> Unit = { synchronized(lock) { listeners.remove(handler) } }
        if (currentOwner() != null) onCleanup(remove)
        return remove
    }

    fun dispatch(shortcutId: String): Boolean {
        if (shortcutId.isBlank()) return false
        val snapshot = synchronized(lock) { listeners.toList() }
        if (snapshot.isEmpty()) return false
        for (listener in snapshot) listener(shortcutId)
        return true
    }

    override fun close() {
        synchronized(lock) { listeners.clear() }
    }
}

private val ShortcutUsageHubKey: ProcessKey<ShortcutUsageHub> =
    ProcessKey("crow.runtime.shortcutUsage")

/**
 * Subscribes to shortcut launch ids reported by `CrowActivity` (or test hosts) on this
 * [ProcessHost] (`SHORTCUTS.md` §4.2).
 *
 * Implemented as a [ProcessKey]-backed observer so `crow-ui` can notify `crow-system`'s
 * `Shortcuts` service without adding a reverse dependency from `crow-ui` to `crow-system`.
 * Automatically unsubscribes on the caller's current [crow.signals.Owner] cleanup when called
 * inside an owner, and clears all listeners when [ProcessHost.owner] disposes.
 */
public fun ProcessHost.onShortcutUsed(handler: (String) -> Unit): () -> Unit =
    getOrPut(ShortcutUsageHubKey) { ShortcutUsageHub() }.subscribe(handler)

/**
 * Reports that the user opened the app via shortcut [shortcutId] to all active [onShortcutUsed]
 * subscribers on this [ProcessHost] (`SHORTCUTS.md` §4.2).
 *
 * Returns `true` when at least one subscriber was notified, or `false` when [shortcutId] is blank
 * or no observer is attached (allowing Android hosts to fall back directly to platform
 * `ShortcutManager.reportShortcutUsed` for static-only apps without `crow-system`).
 */
public fun ProcessHost.reportShortcutUsed(shortcutId: String): Boolean {
    if (shortcutId.isBlank()) return false
    return get(ShortcutUsageHubKey)?.dispatch(shortcutId) == true
}
