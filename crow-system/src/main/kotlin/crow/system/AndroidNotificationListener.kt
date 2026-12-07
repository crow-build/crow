package crow.system

import android.app.Notification as AndroidNotification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import crow.runtime.ProcessHost
import crow.signals.Read
import crow.ui.node.crowProcessHost

/**
 * Opt-in Android [NotificationListenerService] feeding [ProcessHost.notificationListener]
 * (`RAVEN-R8.md` §3.1).
 *
 * This service is **never** declared in `crow-system`'s library manifest (`SYSTEM.md` Principle 3);
 * instead, `CrowSystemManifestContributor` emits it (`android:exported="true"`,
 * `android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"`, and the
 * `android.service.notification.NotificationListenerService` intent filter) only when the app sets
 * `android.system.notificationListener: true` in `crow.jsonc`.
 *
 * Public solely so Android can instantiate and bind it from the generated manifest; apps observe
 * notifications and send inline replies through [ProcessHost.notificationListener] rather than
 * calling this service directly.
 */
public class CrowNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        resolveAndroidListener()?.onServiceConnected(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        resolveAndroidListener()?.onNotificationPosted(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        resolveAndroidListener()?.onNotificationRemoved(sbn)
    }

    override fun onListenerDisconnected() {
        resolveExistingAndroidListener()?.onServiceDisconnected(this)
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        resolveExistingAndroidListener()?.onServiceDisconnected(this)
        super.onDestroy()
    }

    internal var activeNotificationsProvider: (() -> Array<StatusBarNotification>)? = null

    internal fun safeActiveNotifications(): Array<StatusBarNotification> =
        runCatching { activeNotificationsProvider?.invoke() ?: activeNotifications ?: emptyArray() }
            .onFailure { err ->
                SystemLog.warn(TAG, "Failed to query activeNotifications on listener connect", err)
            }
            .getOrDefault(emptyArray())

    private fun resolveAndroidListener(): AndroidNotificationListener? {
        val processHost = applicationContext?.crowProcessHost ?: this.crowProcessHost
        if (processHost == null) {
            SystemLog.error(
                TAG,
                "CrowNotificationListenerService bound without a CrowApplication. Add " +
                    "@CrowApplication or @CrowApp(process = ...) so crow-system has a ProcessHost.",
            )
            return null
        }
        val listener = processHost.notificationListener as? AndroidNotificationListener
        if (listener == null) {
            SystemLog.error(
                TAG,
                "CrowNotificationListenerService bound while ProcessHost.notificationListener " +
                    "is not backed by AndroidNotificationListener.",
            )
        }
        return listener
    }

    private fun resolveExistingAndroidListener(): AndroidNotificationListener? {
        val processHost = applicationContext?.crowProcessHost ?: this.crowProcessHost
        return processHost?.get(NotificationListenerProcessKey) as? AndroidNotificationListener
    }

    private companion object {
        const val TAG = "CrowNotificationListener"
    }
}

/**
 * Android implementation of [NotificationListener] bridging [CrowNotificationListenerService]
 * callbacks into [ProcessHost].
 *
 * Extracts minimal primitive fields on the binder callback thread (never retaining
 * `StatusBarNotification`, `Bundle`, or `Bitmap` instances), unconditionally skips
 * `Notification.VISIBILITY_SECRET` notifications (Decision 5), caps app labels at 50 characters
 * (Decision 6), and dispatches replies via `RemoteInput.addResultsToIntent` + `PendingIntent.send`.
 */
internal class AndroidNotificationListener(
    process: ProcessHost,
    private val context: Context,
    private val allowedSource: NotificationListenerAllowedSource,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : NotificationListener, AutoCloseable {

    private data class ReplyAction(
        val remoteInput: RemoteInput,
        val actionIntent: PendingIntent,
    )

    private data class LiveNotificationEntry(
        val posted: PostedNotification,
        val replyAction: ReplyAction?,
    )

    private val lock = Any()
    private val liveEntries = LinkedHashMap<String, LiveNotificationEntry>()
    private val postedListeners = LinkedHashSet<(PostedNotification) -> Unit>()
    private val removedListeners = LinkedHashSet<(String) -> Unit>()
    private var activeService: CrowNotificationListenerService? = null

    @Volatile private var closed: Boolean = process.owner.isDisposed

    override val connected: Read<Boolean>
        get() = allowedSource.allowed

    override fun active(): List<PostedNotification> =
        synchronized(lock) { liveEntries.values.map { it.posted } }

    override fun onPosted(listener: (PostedNotification) -> Unit): () -> Unit {
        if (closed) return {}
        synchronized(lock) {
            if (!closed) {
                postedListeners += listener
            }
        }
        return {
            synchronized(lock) { postedListeners -= listener }
        }
    }

    override fun onRemoved(listener: (key: String) -> Unit): () -> Unit {
        if (closed) return {}
        synchronized(lock) {
            if (!closed) {
                removedListeners += listener
            }
        }
        return {
            synchronized(lock) { removedListeners -= listener }
        }
    }

    override suspend fun reply(key: String, text: String): NotificationReplyResult {
        require(text.isNotBlank()) { "Reply text must not be blank" }
        if (closed) return NotificationReplyResult.NotActive

        val entry =
            synchronized(lock) { liveEntries[key] } ?: return NotificationReplyResult.NotActive
        val action = entry.replyAction ?: return NotificationReplyResult.NoReplyAction

        val fillInIntent = Intent()
        val results = Bundle().apply { putCharSequence(action.remoteInput.resultKey, text) }
        RemoteInput.addResultsToIntent(arrayOf(action.remoteInput), fillInIntent, results)

        return try {
            action.actionIntent.send(context, 0, fillInIntent)
            NotificationReplyResult.Sent
        } catch (_: PendingIntent.CanceledException) {
            synchronized(lock) { liveEntries.remove(key) }
            NotificationReplyResult.NotActive
        } catch (err: Exception) {
            SystemLog.warn(TAG, "Failed to dispatch RemoteInput reply for key=$key", err)
            NotificationReplyResult.Failed(err.message ?: err::class.java.simpleName)
        }
    }

    internal fun onServiceConnected(service: CrowNotificationListenerService) {
        if (closed) return
        val existing = service.safeActiveNotifications()
        val extracted = ArrayList<LiveNotificationEntry>(existing.size)
        for (sbn in existing) {
            extractEntry(sbn)?.let { extracted += it }
        }
        synchronized(lock) {
            if (closed) return
            activeService = service
            liveEntries.clear()
            for (entry in extracted) {
                liveEntries[entry.posted.key] = entry
            }
        }
        allowedSource.onServiceConnected(flushAfter = true)
    }

    internal fun onServiceDisconnected(service: CrowNotificationListenerService) {
        synchronized(lock) {
            if (activeService != null && activeService !== service) return
            activeService = null
            liveEntries.clear()
        }
        if (!closed) {
            allowedSource.onServiceDisconnected(flushAfter = true)
        }
    }

    internal fun onNotificationPosted(sbn: StatusBarNotification) {
        if (closed) return
        val notification = sbn.notification ?: return
        val key = sbn.key ?: return

        // Decision 5: VISIBILITY_SECRET notifications are always skipped, never cached or emitted.
        if (notification.visibility == AndroidNotification.VISIBILITY_SECRET) {
            val wasTracked = synchronized(lock) { liveEntries.remove(key) != null }
            if (wasTracked) {
                dispatchRemoved(key)
            }
            return
        }

        val entry = extractEntry(sbn) ?: return
        val listeners =
            synchronized(lock) {
                if (closed) return
                liveEntries[entry.posted.key] = entry
                postedListeners.toList()
            }
        for (listener in listeners) {
            try {
                listener(entry.posted)
            } catch (err: Exception) {
                SystemLog.error(TAG, "Notification onPosted listener threw", err)
            }
        }
    }

    internal fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (closed) return
        val key = sbn.key ?: return
        val isSecret = sbn.notification?.visibility == AndroidNotification.VISIBILITY_SECRET
        val wasTracked = synchronized(lock) { liveEntries.remove(key) != null }
        // Never leak removal timing of a VISIBILITY_SECRET notification that was never exposed.
        if (isSecret && !wasTracked) return
        dispatchRemoved(key)
    }

    override fun close() {
        closed = true
        synchronized(lock) {
            activeService = null
            liveEntries.clear()
            postedListeners.clear()
            removedListeners.clear()
        }
    }

    private fun dispatchRemoved(key: String) {
        val listeners = synchronized(lock) { removedListeners.toList() }
        for (listener in listeners) {
            try {
                listener(key)
            } catch (err: Exception) {
                SystemLog.error(TAG, "Notification onRemoved listener threw", err)
            }
        }
    }

    private fun extractEntry(sbn: StatusBarNotification): LiveNotificationEntry? {
        val key = sbn.key ?: return null
        val packageName = sbn.packageName ?: return null
        val notification = sbn.notification ?: return null
        if (notification.visibility == AndroidNotification.VISIBILITY_SECRET) return null

        val extras = notification.extras
        val conversationTitle =
            extras
                ?.getCharSequence(AndroidNotification.EXTRA_CONVERSATION_TITLE)
                ?.toString()
                ?.takeIf { it.isNotBlank() }
        val regularTitle = extras?.getCharSequence(AndroidNotification.EXTRA_TITLE)?.toString()
        val title = (conversationTitle ?: regularTitle).orEmpty().take(MAX_TITLE_LENGTH)

        val bigText =
            extras
                ?.getCharSequence(AndroidNotification.EXTRA_BIG_TEXT)
                ?.toString()
                ?.takeIf { it.isNotBlank() }
        val regularText = extras?.getCharSequence(AndroidNotification.EXTRA_TEXT)?.toString()
        val text = (bigText ?: regularText).orEmpty().take(MAX_TEXT_LENGTH)

        val messages = extractMessages(extras, sdkInt)
        val replyAction = findReplyAction(notification)
        val isOngoing =
            sbn.isOngoing ||
                (notification.flags and
                    (AndroidNotification.FLAG_ONGOING_EVENT or
                        AndroidNotification.FLAG_FOREGROUND_SERVICE)) != 0

        val posted =
            PostedNotification(
                key = key,
                packageName = packageName,
                appLabel = resolveAppLabel(context, packageName),
                postedAtMillis = sbn.postTime,
                category = notification.category,
                title = title,
                text = text,
                messages = messages,
                canReply = replyAction != null,
                isOngoing = isOngoing,
            )
        return LiveNotificationEntry(posted = posted, replyAction = replyAction)
    }

    internal companion object {
        private const val TAG = "CrowNotificationListener"
        private const val MAX_TITLE_LENGTH = 200
        private const val MAX_TEXT_LENGTH = 4096
        private const val MAX_MESSAGE_LINES = 5

        internal fun capAppLabel(raw: String): String =
            raw.trim().take(PostedNotification.MAX_APP_LABEL_LENGTH)

        internal fun resolveAppLabel(context: Context, packageName: String): String {
            val raw =
                runCatching {
                        val pm = context.packageManager
                        val appInfo = pm.getApplicationInfo(packageName, 0)
                        pm.getApplicationLabel(appInfo).toString()
                    }
                    .getOrNull()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: packageName
            return capAppLabel(raw)
        }

        private fun findReplyAction(notification: AndroidNotification): ReplyAction? {
            val actions = notification.actions ?: return null
            for (action in actions) {
                val pendingIntent = action.actionIntent ?: continue
                val remoteInput =
                    action.remoteInputs?.firstOrNull { it.allowFreeFormInput } ?: continue
                return ReplyAction(remoteInput = remoteInput, actionIntent = pendingIntent)
            }
            return null
        }

        private fun extractMessages(
            extras: Bundle?,
            sdkInt: Int,
        ): List<NotificationMessageLine> {
            if (extras == null) return emptyList()
            val bundles: List<Bundle> =
                if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                    runCatching {
                            extras
                                .getParcelableArray(
                                    AndroidNotification.EXTRA_MESSAGES,
                                    Bundle::class.java,
                                )
                                ?.filterNotNull()
                                .orEmpty()
                        }
                        .getOrDefault(emptyList())
                } else {
                    @Suppress("DEPRECATION")
                    runCatching {
                            extras
                                .getParcelableArray(AndroidNotification.EXTRA_MESSAGES)
                                ?.mapNotNull { it as? Bundle }
                                .orEmpty()
                        }
                        .getOrDefault(emptyList())
                }
            if (bundles.isEmpty()) return emptyList()
            return bundles.takeLast(MAX_MESSAGE_LINES).map { msg ->
                val sender = extractSender(msg, sdkInt)
                val body = msg.getCharSequence("text")?.toString().orEmpty().take(MAX_TEXT_LENGTH)
                val timestamp = msg.getLong("time", 0L)
                NotificationMessageLine(
                    sender = sender,
                    text = body,
                    timestampMillis = timestamp,
                )
            }
        }

        private fun extractSender(bundle: Bundle, sdkInt: Int): String? {
            if (sdkInt >= Build.VERSION_CODES.P) {
                val person =
                    if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                        runCatching { bundle.getParcelable("sender_person", Person::class.java) }
                            .getOrNull()
                    } else {
                        @Suppress("DEPRECATION")
                        runCatching { bundle.getParcelable<Person>("sender_person") }.getOrNull()
                    }
                val personName = person?.name?.toString()?.takeIf { it.isNotBlank() }
                if (personName != null) return personName
            }
            return bundle.getCharSequence("sender")?.toString()?.takeIf { it.isNotBlank() }
        }
    }
}
