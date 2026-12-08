package crow.system

import crow.runtime.ProcessHost
import crow.runtime.reportShortcutUsed
import crow.signals.currentOwner
import crow.signals.onCleanup

/**
 * Deterministic in-memory test double for [Shares] (`SHARE-TARGETS.md` §2.5, §10 decisions 1 & 4),
 * attached automatically by [ProcessHost.shares] on non-Android [ProcessHost]s such as
 * `TestProcessHost`.
 *
 * Mirrors [AndroidShares]'s held-share semantics: when [send] is called with no [onShare] handler
 * attached, at most one share is held (releasing any previously held share) and delivered once to
 * the first handler that attaches. Calling [IncomingShare.release] on a delivered share records its
 * id in [releasedIds]. When `share.shortcutId` is non-blank, [send] also invokes
 * [ProcessHost.reportShortcutUsed] so [FakeShortcuts.usedIds] reflects Direct Share usage in JVM
 * tests.
 *
 * @param process Backing [ProcessHost] (supplies `owner` and `reportShortcutUsed`).
 */
public class FakeShares(private val process: ProcessHost) : Shares, AutoCloseable {
    private val lock = Any()
    private val listeners = ArrayList<(IncomingShare) -> Unit>()
    private var heldShare: IncomingShare? = null
    private val deliveredList = ArrayList<IncomingShare>()
    private val releasedList = ArrayList<String>()
    private var closed: Boolean = false

    /** Chronological list of shares passed to [send]. */
    public val deliveredShares: List<IncomingShare>
        get() = synchronized(lock) { deliveredList.toList() }

    /** Chronological list of share ids on which [IncomingShare.release] was invoked. */
    public val releasedIds: List<String>
        get() = synchronized(lock) { releasedList.toList() }

    /** Currently held undelivered share (if [send] ran before any [onShare] handler attached). */
    public val heldUndeliveredShare: IncomingShare?
        get() = synchronized(lock) { heldShare }

    override fun onShare(handler: (IncomingShare) -> Unit): () -> Unit {
        val pending: IncomingShare? =
            synchronized(lock) {
                if (closed) return {}
                listeners += handler
                heldShare.also { heldShare = null }
            }
        val remove: () -> Unit = { synchronized(lock) { listeners.remove(handler) } }
        if (currentOwner() != null) onCleanup(remove)
        if (pending != null) {
            handler(pending)
        }
        return remove
    }

    /**
     * Simulates an incoming share delivery.
     *
     * Attaches a release recorder so [IncomingShare.release] appends [IncomingShare.id] to
     * [releasedIds], reports [IncomingShare.shortcutId] via [ProcessHost.reportShortcutUsed] when
     * present, and delivers synchronously to all active [onShare] handlers (or holds the share
     * until the first handler attaches, releasing any previously held share).
     */
    public fun send(share: IncomingShare) {
        share.attachRelease { synchronized(lock) { releasedList += share.id } }
        share.shortcutId?.takeIf { it.isNotBlank() }?.let { shortcutId ->
            process.reportShortcutUsed(shortcutId)
        }
        val replaced: IncomingShare?
        val snapshot: List<(IncomingShare) -> Unit>
        synchronized(lock) {
            if (closed) return
            deliveredList += share
            if (listeners.isEmpty()) {
                replaced = heldShare
                heldShare = share
                snapshot = emptyList()
            } else {
                replaced = null
                snapshot = listeners.toList()
            }
        }
        replaced?.release()
        for (listener in snapshot) {
            listener(share)
        }
    }

    override fun close() {
        val toRelease: IncomingShare?
        synchronized(lock) {
            if (closed) return
            closed = true
            listeners.clear()
            toRelease = heldShare
            heldShare = null
        }
        toRelease?.release()
    }
}
