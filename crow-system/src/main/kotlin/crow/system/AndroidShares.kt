package crow.system

import android.content.Context
import android.content.pm.ShortcutManager
import crow.runtime.ProcessHost
import crow.runtime.onShareToken
import crow.runtime.reportShortcutUsed
import crow.signals.currentOwner
import crow.signals.effect
import crow.signals.onCleanup
import crow.signals.runWithOwner
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Android [Shares] implementation backed by an in-process single-use staging map and app-owned
 * cache directory `cacheDir/crow-shares/<share-id>/` (`SHARE-TARGETS.md` §2.1, §10 decisions 1 &
 * 4).
 *
 * Receives single-use tokens forwarded by `CrowActivity` via [ProcessHost.onShareToken], pops the
 * staged [IncomingShare] once (ignoring unknown/replayed tokens), reports Direct Share shortcut
 * usage via [ProcessHost.reportShortcutUsed], holds at most one undelivered share until an
 * [onShare] handler attaches, and deletes cached share files on [IncomingShare.release] or after
 * 24 hours.
 */
internal class AndroidShares(
    private val process: ProcessHost,
    private val context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    autoPurgeOnInit: Boolean = true,
) : Shares, AutoCloseable {
    private data class StagedEntry(val share: IncomingShare, val stagedAtMillis: Long)

    private val lock = Any()
    private val staged = LinkedHashMap<String, StagedEntry>()
    private val listeners = ArrayList<(IncomingShare) -> Unit>()
    private var heldShare: IncomingShare? = null
    private var closed: Boolean = false

    internal val sharesRootDir: File
        get() = File(context.cacheDir, SHARES_CACHE_DIR_NAME)

    init {
        if (!process.owner.isDisposed) {
            var lastForeground = process.isForeground.peek()
            runWithOwner(process.owner) {
                process.onShareToken { token -> onTokenDelivered(token) }
                effect({ process.isForeground.value }) { fg, _ ->
                    val wasForeground = lastForeground
                    lastForeground = fg
                    if (fg && !wasForeground) {
                        schedulePurgeExpired()
                    }
                }
            }
            if (autoPurgeOnInit) {
                schedulePurgeExpired()
            }
        }
    }

    override fun onShare(handler: (IncomingShare) -> Unit): () -> Unit {
        val pendingToDeliver: IncomingShare? =
            synchronized(lock) {
                if (closed) return {}
                listeners += handler
                heldShare.also { heldShare = null }
            }
        val remove: () -> Unit = { synchronized(lock) { listeners.remove(handler) } }
        if (currentOwner() != null) onCleanup(remove)
        if (pendingToDeliver != null) {
            handler(pendingToDeliver)
        }
        return remove
    }

    /**
     * Stages [share] under a fresh random UUID token for single-use handoff from
     * [CrowShareActivity] to `CrowActivity`.
     *
     * Evicts unconsumed staged entries older than [STAGING_TTL_MILLIS] or above
     * [MAX_STAGED_ENTRIES] so interrupted handoffs never leak memory or cache files.
     */
    internal fun stage(share: IncomingShare): String {
        val now = clock()
        val shareDir = File(sharesRootDir, share.id)
        share.attachRelease { deleteShareDir(shareDir) }
        val token = UUID.randomUUID().toString()
        val evicted = ArrayList<IncomingShare>()
        synchronized(lock) {
            if (closed) {
                share.release()
                return token
            }
            val iter = staged.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (now - entry.value.stagedAtMillis >= STAGING_TTL_MILLIS) {
                    evicted += entry.value.share
                    iter.remove()
                }
            }
            while (staged.size >= MAX_STAGED_ENTRIES) {
                val oldestKey = staged.entries.firstOrNull()?.key ?: break
                staged.remove(oldestKey)?.let { evicted += it.share }
            }
            staged[token] = StagedEntry(share, now)
        }
        for (old in evicted) old.release()
        return token
    }

    internal fun onTokenDelivered(token: String): Boolean {
        val share: IncomingShare =
            synchronized(lock) {
                if (closed) return false
                staged.remove(token)?.share ?: return false
            }
        share.shortcutId?.takeIf { it.isNotBlank() }?.let { shortcutId ->
            if (!process.reportShortcutUsed(shortcutId)) {
                try {
                    context
                        .getSystemService(ShortcutManager::class.java)
                        ?.reportShortcutUsed(shortcutId)
                } catch (_: Throwable) {
                    // Best-effort reporting; incoming share delivery must never fail.
                }
            }
        }
        val replaced: IncomingShare?
        val snapshot: List<(IncomingShare) -> Unit>
        synchronized(lock) {
            if (closed) {
                share.release()
                return false
            }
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
        return true
    }

    /**
     * Deletes any share directory under [sharesRootDir] whose last-modified timestamp is at least
     * [IncomingShare.RETENTION_MILLIS] (24 hours) older than [nowMillis], skipping [excludeShareId].
     */
    internal fun purgeExpiredShares(
        nowMillis: Long = clock(),
        excludeShareId: String? = null,
    ): Int {
        val root = sharesRootDir
        if (!root.isDirectory) return 0
        val children = root.listFiles() ?: return 0
        var deletedCount = 0
        for (child in children) {
            if (excludeShareId != null && child.name == excludeShareId) continue
            val age = nowMillis - child.lastModified()
            if (age >= IncomingShare.RETENTION_MILLIS) {
                if (child.deleteRecursively()) deletedCount++
            }
        }
        return deletedCount
    }

    internal fun deleteShareDir(dir: File) {
        if (dir.exists()) {
            try {
                dir.deleteRecursively()
            } catch (_: Throwable) {
                // Best-effort cache cleanup.
            }
        }
    }

    override fun close() {
        val toRelease = ArrayList<IncomingShare>()
        synchronized(lock) {
            if (closed) return
            closed = true
            listeners.clear()
            heldShare?.let { toRelease += it }
            heldShare = null
            for (entry in staged.values) toRelease += entry.share
            staged.clear()
        }
        for (share in toRelease) share.release()
    }

    private fun schedulePurgeExpired() {
        if (process.owner.isDisposed) return
        process.systemScope.launch(Dispatchers.IO) { purgeExpiredShares() }
    }

    internal companion object {
        internal const val SHARES_CACHE_DIR_NAME: String = "crow-shares"
        internal const val MAX_STAGED_ENTRIES: Int = 8
        internal const val STAGING_TTL_MILLIS: Long = 60_000L
    }
}
