package crow.system

import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Read
import crow.ui.node.androidContext

/**
 * One message line extracted from an Android `MessagingStyle` notification's `EXTRA_MESSAGES`
 * bundle (`RAVEN-R8.md` §3.3).
 *
 * @property sender Display name of the sender, or `null` when omitted by the posting app (for
 *   example, outgoing messages authored by the device owner).
 * @property text Message body text.
 * @property timestampMillis Epoch timestamp in milliseconds reported by the notification, or `0L`
 *   when absent.
 */
public data class NotificationMessageLine(
    public val sender: String?,
    public val text: String,
    public val timestampMillis: Long,
)

/**
 * Immutable snapshot of a non-secret notification observed by [NotificationListener]
 * (`RAVEN-R8.md` §3.3).
 *
 * Notifications marked `Notification.VISIBILITY_SECRET` are always skipped before constructing a
 * [PostedNotification] (Decision 5 of `RAVEN-R8.md`). [appLabel] is capped at
 * [MAX_APP_LABEL_LENGTH] characters (Decision 6) because app labels are developer-controlled text.
 * Raw Android `StatusBarNotification` references, `Bundle` extras, `PendingIntent`s, and `Bitmap`
 * icons are never retained on this snapshot.
 *
 * @property key Opaque platform key identifying the active notification in the shade (used to
 *   correlate removals and inline replies via [NotificationListener.reply]).
 * @property packageName Package name of the app that posted the notification.
 * @property appLabel Human-readable app label resolved from `PackageManager` (falling back to
 *   [packageName]), capped at [MAX_APP_LABEL_LENGTH] characters.
 * @property postedAtMillis Epoch timestamp in milliseconds when Android posted the notification.
 * @property category Optional Android notification category (for example, `"msg"`, `"email"`, or
 *   `"event"`).
 * @property title Conversation title (`EXTRA_CONVERSATION_TITLE`) or notification title
 *   (`EXTRA_TITLE`).
 * @property text Expanded body text (`EXTRA_BIG_TEXT`) or summary body text (`EXTRA_TEXT`).
 * @property messages Recent lines extracted from a `MessagingStyle` notification's `EXTRA_MESSAGES`
 *   bundle, ordered oldest to newest.
 * @property canReply `true` when the live notification currently exposes an inline-reply action
 *   with a free-form `RemoteInput` that [NotificationListener.reply] can dispatch to.
 * @property isOngoing `true` when the notification is marked ongoing or attached to a foreground
 *   service (`FLAG_ONGOING_EVENT` or `FLAG_FOREGROUND_SERVICE`).
 */
public data class PostedNotification(
    public val key: String,
    public val packageName: String,
    public val appLabel: String,
    public val postedAtMillis: Long,
    public val category: String? = null,
    public val title: String = "",
    public val text: String = "",
    public val messages: List<NotificationMessageLine> = emptyList(),
    public val canReply: Boolean = false,
    public val isOngoing: Boolean = false,
) {
    public companion object {
        /**
         * Maximum character length of [appLabel] (`RAVEN-R8.md` Decision 6). Caps developer-written
         * app labels before they cross out of `crow-system`.
         */
        public const val MAX_APP_LABEL_LENGTH: Int = 50
    }
}

/**
 * Outcome of sending an inline reply through [NotificationListener.reply] (`RAVEN-R8.md` §3.4).
 */
public sealed interface NotificationReplyResult {
    /** The reply text was attached to the notification's `RemoteInput` and dispatched. */
    public data object Sent : NotificationReplyResult

    /**
     * The notification is no longer active in the shade (dismissed, expired, or its `PendingIntent`
     * was cancelled before dispatch), so no reply was sent.
     */
    public data object NotActive : NotificationReplyResult

    /**
     * The notification is still active, but exposes no free-form `RemoteInput` inline-reply action.
     */
    public data object NoReplyAction : NotificationReplyResult

    /**
     * Dispatching the `RemoteInput` action failed unexpectedly with [reason].
     *
     * @property reason Short human-readable diagnostic describing why dispatch failed.
     */
    public data class Failed(public val reason: String) : NotificationReplyResult
}

/**
 * Process-scoped bridge to Android's `NotificationListenerService` (`RAVEN-R8.md` §3.1, §11).
 *
 * Opt-in only (`SYSTEM.md` Principle 3): apps must set `"android": { "system": {
 * "notificationListener": true } }` in `crow.jsonc` and ask the user to grant Notification Access
 * (`ProcessHost.permissions.openSettings(SpecialAccess.NotificationListener)`). Apps that do not
 * enable the flag declare zero listener services in their manifest.
 *
 * Notifications marked `Notification.VISIBILITY_SECRET` are always skipped (Decision 5).
 */
public interface NotificationListener {
    /**
     * Reactive signal of whether Notification Access is currently active/granted for this app.
     *
     * Shares the exact same [Read] instance as
     * `ProcessHost.permissions.special(SpecialAccess.NotificationListener)` so permission checks
     * and listener state never drift.
     */
    public val connected: Read<Boolean>

    /**
     * Returns a snapshot of currently active non-secret notifications in the shade, or an empty
     * list when the listener service is not connected.
     */
    public fun active(): List<PostedNotification>

    /**
     * Registers [listener] to be called whenever a non-secret notification is posted or updated.
     *
     * Callbacks run on Android's main binder thread; keep them fast and hand off disk or network
     * work to a background dispatcher. Returns an idempotent unsubscribe function.
     */
    public fun onPosted(listener: (PostedNotification) -> Unit): () -> Unit

    /**
     * Registers [listener] to be called with the notification's `key` whenever a previously
     * observed non-secret notification is removed from the shade. Returns an idempotent unsubscribe
     * function.
     */
    public fun onRemoved(listener: (key: String) -> Unit): () -> Unit

    /**
     * Sends an inline reply containing [text] through the `RemoteInput` action of the active
     * notification identified by [key].
     *
     * Returns [NotificationReplyResult.NotActive] when the notification is no longer present or its
     * `PendingIntent` was cancelled, [NotificationReplyResult.NoReplyAction] when the notification
     * has no free-form `RemoteInput` action, or [NotificationReplyResult.Failed] on unexpected
     * platform errors.
     *
     * @throws IllegalArgumentException if [text] is blank.
     */
    public suspend fun reply(key: String, text: String): NotificationReplyResult
}

/**
 * [ProcessKey] attaching a single [NotificationListener] per [ProcessHost].
 *
 * Tests using `TestProcessHost` can pre-install a configured [FakeNotificationListener] under this
 * key via `TestProcessHost.put(NotificationListenerProcessKey, ...)` before production code reads
 * [ProcessHost.notificationListener].
 */
public val NotificationListenerProcessKey: ProcessKey<NotificationListener> =
    ProcessKey("crow.system.notificationListener")

/**
 * Process-scoped [NotificationListener] attached lazily to this [ProcessHost] via
 * [NotificationListenerProcessKey] (`RAVEN-R8.md` §3.1).
 *
 * On an Android `CrowApplication`-backed [ProcessHost], bridges [CrowNotificationListenerService]
 * callbacks and `RemoteInput` reply dispatch. On a non-Android [ProcessHost] (such as
 * `TestProcessHost`), automatically installs and returns a [FakeNotificationListener] bound to this
 * host unless a test has already installed one under [NotificationListenerProcessKey].
 */
public val ProcessHost.notificationListener: NotificationListener
    get() =
        getOrPut(NotificationListenerProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) {
                AndroidNotificationListener(
                    process = this,
                    context = ctx,
                    allowedSource = notificationListenerAllowedSource,
                )
            } else {
                FakeNotificationListener(this)
            }
        }
