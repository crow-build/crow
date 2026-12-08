package crow.system

import crow.runtime.ProcessHost
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal

/**
 * Deterministic test double for [NotificationListener] (`SYSTEM.md` "Testing", `RAVEN-R8.md` §11).
 *
 * Automatically installed by [ProcessHost.notificationListener] on any non-Android [ProcessHost]
 * (such as `TestProcessHost`), and also constructible standalone (`FakeNotificationListener()`) or
 * pre-installed via `TestProcessHost.put(NotificationListenerProcessKey, ...)`.
 *
 * Defaults:
 * - [connected] defaults to `false` (and shares the same underlying process signal source as
 *   [FakePermissions]'s [SpecialAccess.NotificationListener] when bound to a [ProcessHost]).
 * - [post] stores a notification in [active] (capping [PostedNotification.appLabel] at
 *   [PostedNotification.MAX_APP_LABEL_LENGTH]) and notifies [onPosted] listeners.
 * - [reply] returns [NotificationReplyResult.NotActive] if the key is absent,
 *   [NotificationReplyResult.NoReplyAction] if [PostedNotification.canReply] is `false`, or records
 *   the reply in [sentReplies] and returns [NotificationReplyResult.Sent]. Script custom outcomes
 *   with [nextReplyResults].
 *
 * @param process Optional [ProcessHost] to bind to so [connected] stays in sync with
 *   `ProcessHost.permissions.special(SpecialAccess.NotificationListener)`.
 */
public class FakeNotificationListener(private val process: ProcessHost? = null) :
    NotificationListener, AutoCloseable {

    /**
     * One inline reply recorded by [FakeNotificationListener.reply].
     *
     * @property key Notification key that received the reply.
     * @property text Reply body passed to [reply].
     */
    public data class RecordedReply(
        public val key: String,
        public val text: String,
    )

    private val allowedSource: NotificationListenerAllowedSource? =
        process?.notificationListenerAllowedSource

    private val fallbackConnectedSignal =
        externalSignal(
            initial = false,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    private val lock = Any()
    private val activeMap = LinkedHashMap<String, PostedNotification>()
    private val postedListeners = LinkedHashSet<(PostedNotification) -> Unit>()
    private val removedListeners = LinkedHashSet<(String) -> Unit>()
    private val recordedReplies = ArrayList<RecordedReply>()
    private val scriptedReplies = ArrayDeque<NotificationReplyResult>()

    override val connected: Read<Boolean>
        get() = allowedSource?.allowed ?: fallbackConnectedSignal

    /** Ordered snapshot of every reply successfully dispatched via [reply]. */
    public val sentReplies: List<RecordedReply>
        get() = synchronized(lock) { recordedReplies.toList() }

    /**
     * Updates [connected] (and the shared [SpecialAccess.NotificationListener] signal when bound to
     * a [ProcessHost]).
     */
    public fun setConnected(connected: Boolean) {
        val src = allowedSource
        if (src != null) {
            src.set(connected)
        } else {
            fallbackConnectedSignal.value = connected
        }
    }

    /**
     * Simulates Android posting or updating [notification].
     *
     * Caps [PostedNotification.appLabel] at [PostedNotification.MAX_APP_LABEL_LENGTH] characters
     * (Decision 6), stores the entry in [active], and notifies all registered [onPosted] listeners.
     */
    public fun post(notification: PostedNotification) {
        val normalized =
            notification.copy(
                appLabel = AndroidNotificationListener.capAppLabel(notification.appLabel)
            )
        val listeners =
            synchronized(lock) {
                activeMap[normalized.key] = normalized
                postedListeners.toList()
            }
        for (listener in listeners) {
            listener(normalized)
        }
    }

    /**
     * Simulates Android removing the notification identified by [key] from the shade.
     *
     * Removes it from [active] and notifies all registered [onRemoved] listeners when [key] was
     * present.
     */
    public fun remove(key: String) {
        val listeners =
            synchronized(lock) {
                if (activeMap.remove(key) == null) return
                removedListeners.toList()
            }
        for (listener in listeners) {
            listener(key)
        }
    }

    /**
     * Queues explicit outcomes for subsequent [reply] calls in FIFO order. Once drained, [reply]
     * resumes checking [active] and [PostedNotification.canReply].
     */
    public fun nextReplyResults(vararg results: NotificationReplyResult) {
        synchronized(lock) { scriptedReplies.addAll(results) }
    }

    /** Clears all active notifications without invoking [onRemoved] listeners. */
    public fun clearActive() {
        synchronized(lock) { activeMap.clear() }
    }

    /** Clears [sentReplies]. */
    public fun clearReplies() {
        synchronized(lock) { recordedReplies.clear() }
    }

    override fun active(): List<PostedNotification> =
        synchronized(lock) { activeMap.values.toList() }

    override fun onPosted(listener: (PostedNotification) -> Unit): () -> Unit {
        synchronized(lock) { postedListeners += listener }
        return { synchronized(lock) { postedListeners -= listener } }
    }

    override fun onRemoved(listener: (key: String) -> Unit): () -> Unit {
        synchronized(lock) { removedListeners += listener }
        return { synchronized(lock) { removedListeners -= listener } }
    }

    override suspend fun reply(key: String, text: String): NotificationReplyResult {
        require(text.isNotBlank()) { "Reply text must not be blank" }
        return synchronized(lock) {
            val scripted = scriptedReplies.removeFirstOrNull()
            if (scripted != null) {
                if (scripted == NotificationReplyResult.Sent) {
                    recordedReplies += RecordedReply(key = key, text = text)
                }
                return@synchronized scripted
            }
            val current = activeMap[key] ?: return@synchronized NotificationReplyResult.NotActive
            if (!current.canReply) return@synchronized NotificationReplyResult.NoReplyAction
            recordedReplies += RecordedReply(key = key, text = text)
            NotificationReplyResult.Sent
        }
    }

    override fun close() {
        synchronized(lock) {
            activeMap.clear()
            postedListeners.clear()
            removedListeners.clear()
        }
    }
}
