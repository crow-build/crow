package crow.runtime

import crow.signals.currentOwner
import crow.signals.onCleanup

/**
 * Intent extra key carrying a single-use incoming share token from `crow.system.CrowShareActivity`
 * to `CrowActivity` (`SHARE-TARGETS.md` §2.1, §10 decision 1).
 *
 * The trampoline copies accepted `content://` streams into app-owned cache storage before
 * finishing and forwards only this opaque in-process token so `CrowActivity` never parses raw
 * `ACTION_SEND` intents or persists external URIs.
 */
public const val EXTRA_SHARE_TOKEN: String = "crow.system.SHARE_TOKEN"

private class ShareTokenHub : AutoCloseable {
    private val lock = Any()
    private val listeners = ArrayList<(String) -> Unit>()

    fun subscribe(handler: (String) -> Unit): () -> Unit {
        synchronized(lock) { listeners += handler }
        val remove: () -> Unit = { synchronized(lock) { listeners.remove(handler) } }
        if (currentOwner() != null) onCleanup(remove)
        return remove
    }

    fun dispatch(token: String): Boolean {
        if (token.isBlank()) return false
        val snapshot = synchronized(lock) { listeners.toList() }
        if (snapshot.isEmpty()) return false
        for (listener in snapshot) listener(token)
        return true
    }

    override fun close() {
        synchronized(lock) { listeners.clear() }
    }
}

private val ShareTokenHubKey: ProcessKey<ShareTokenHub> = ProcessKey("crow.runtime.shareToken")

/**
 * Subscribes to incoming share tokens delivered by `CrowActivity` (or test hosts) on this
 * [ProcessHost] (`SHARE-TARGETS.md` §2.1).
 *
 * Implemented as a [ProcessKey]-backed observer so `crow-ui` can hand tokens to `crow-system`'s
 * `Shares` service without adding a reverse dependency from `crow-ui` to `crow-system`.
 * Automatically unsubscribes on the caller's current [crow.signals.Owner] cleanup when called
 * inside an owner, and clears all listeners when [ProcessHost.owner] disposes.
 */
public fun ProcessHost.onShareToken(handler: (String) -> Unit): () -> Unit =
    getOrPut(ShareTokenHubKey) { ShareTokenHub() }.subscribe(handler)

/**
 * Delivers an incoming share [token] from `CrowActivity` to all active [onShareToken] subscribers
 * on this [ProcessHost] (`SHARE-TARGETS.md` §2.1).
 *
 * Returns `true` when at least one subscriber was notified, or `false` when [token] is blank or no
 * observer is attached.
 */
public fun ProcessHost.deliverShareToken(token: String): Boolean {
    if (token.isBlank()) return false
    return get(ShareTokenHubKey)?.dispatch(token) == true
}
