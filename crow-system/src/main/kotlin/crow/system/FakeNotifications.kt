package crow.system

import crow.runtime.PermissionStatus
import crow.runtime.ProcessHost
import crow.runtime.onPermissionResult
import crow.signals.Read
import crow.signals.Signal
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.runWithOwner
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * Deterministic in-memory test double for [Notifications] (`SYSTEM.md` "Testing"), attached
 * automatically by [ProcessHost.notifications] on non-Android [ProcessHost]s such as
 * `TestProcessHost`.
 *
 * Shares the host's [TestSystemClock] (`clock`), lets tests inspect posted notifications and
 * channels, toggle app/channel enablement, simulate tapping a notification (deep link), tapping an
 * action button, submitting an inline reply and verifying that the reply spinner cleared, and
 * simulate a process restart where posted OS notifications survive while handlers are
 * re-registered.
 *
 * @param process Backing [ProcessHost] (supplies `isDebug`, `owner`, `onPermissionResult`, and the
 *   shared [TestSystemClock]).
 */
public class FakeNotifications
private constructor(
    private val process: ProcessHost,
    private val osState: OsState,
) : Notifications {

    /** Creates a new [FakeNotifications] attached to [process] on its shared [TestSystemClock]. */
    public constructor(process: ProcessHost) : this(process, OsState())

    /**
     * Snapshot of a notification currently posted in [FakeNotifications].
     *
     * @param notification The [Notification] as posted or last updated.
     * @param postedAtMillis Timestamp from [TestSystemClock.nowMillis] when posted or last updated.
     * @param replySpinnerActive `true` while an inline-reply handler is running before the
     *   notification is updated, cancelled, or automatically recovered to clear the spinner.
     * @param remoteInputHistory Reply entries appended by automatic spinner clearing for
     *   non-messaging styles (newest first, matching Android's `EXTRA_REMOTE_INPUT_HISTORY`).
     * @param onlyAlertOnce Effective `onlyAlertOnce` flag (set to `true` when the spinner is
     *   automatically cleared).
     */
    public data class Posted(
        val notification: Notification,
        val postedAtMillis: Long,
        val replySpinnerActive: Boolean = false,
        val remoteInputHistory: List<String> = emptyList(),
        val onlyAlertOnce: Boolean = notification.onlyAlertOnce,
    )

    /**
     * Snapshot of a notification channel registered in [FakeNotifications].
     *
     * @param id Stable channel identifier.
     * @param name User-visible channel name.
     * @param importance Channel urgency level (preserved on idempotent re-creation, matching
     *   Android).
     * @param description Optional user-visible channel description.
     */
    public data class Channel(
        val id: String,
        val name: String,
        val importance: Importance,
        val description: String?,
    )

    private class OsState {
        val lock = Any()
        var appEnabled: Boolean = true
        var deviceLocked: Boolean = false
        /** Do Not Disturb is the OS's, so it survives [simulateProcessRestart]. */
        val doNotDisturb: Signal<Boolean> = externalSignal(false)
        val lockedRefusals = ArrayList<ActionEvent>()
        val channels = LinkedHashMap<String, Channel>()
        val blockedChannels = HashSet<String>()
        val posted = LinkedHashMap<String, Posted>()
        val openedDeepLinks = ArrayList<String>()
    }

    private val registry = HandlerRegistry<ActionEvent, Unit>("notification action")
    private val mutationEpochs = ConcurrentHashMap<String, AtomicLong>()
    /** Shared with `SpecialAccess.Notifications` (SYSTEM.md §5). */
    private val allowedSource: NotificationsAllowedSource =
        process.notificationsAllowedSource.also { it.set(osState.appEnabled) }
    private val channelSignals = ConcurrentHashMap<String, Signal<Boolean>>()
    private val doNotDisturb: Signal<Boolean> = osState.doNotDisturb
    private val deepLinkListeners = ArrayList<(String) -> Unit>()

    /** Shared [TestSystemClock] attached to this [ProcessHost]. */
    public val clock: TestSystemClock = process.systemClock

    override val enabled: Read<Boolean>
        get() = allowedSource.allowed

    override val isDoNotDisturb: Read<Boolean>
        get() = doNotDisturb

    /**
     * Actions refused by [tap] or [reply] because they need an unlocked device
     * ([NotificationAction.requireUnlocked]) while [setDeviceLocked] was `true`, oldest first.
     */
    public val lockedRefusals: List<ActionEvent>
        get() = synchronized(osState.lock) { osState.lockedRefusals.toList() }

    /** Snapshot of currently posted notifications keyed by [Notification.id] in insertion order. */
    public val posted: Map<String, Posted>
        get() = synchronized(osState.lock) { LinkedHashMap(osState.posted) }

    /** Snapshot of currently registered channels keyed by [Channel.id] in insertion order. */
    public val channels: Map<String, Channel>
        get() = synchronized(osState.lock) { LinkedHashMap(osState.channels) }

    /** All deep link URIs opened by [tap]`(id)` in chronological order. */
    public val openedDeepLinks: List<String>
        get() = synchronized(osState.lock) { osState.openedDeepLinks.toList() }

    init {
        if (!process.owner.isDisposed) {
            runWithOwner(process.owner) {
                process.onPermissionResult { results ->
                    val notifPerm =
                        results[POST_NOTIFICATIONS_PERMISSION] ?: return@onPermissionResult
                    setEnabled(notifPerm == PermissionStatus.Granted)
                }
            }
        }
    }

    override fun channel(
        id: String,
        name: String,
        importance: Importance,
        description: String?,
    ) {
        require(id.isNotBlank()) { "Notification channel id must not be blank" }
        require(name.isNotBlank()) { "Notification channel name must not be blank" }
        synchronized(osState.lock) {
            val existing = osState.channels[id]
            // Match Android: re-creating a channel updates name/description but keeps initial
            // importance.
            osState.channels[id] =
                Channel(
                    id = id,
                    name = name,
                    importance = existing?.importance ?: importance,
                    description = description,
                )
        }
        refreshChannelSignal(id)
    }

    override fun deleteChannel(id: String) {
        require(id.isNotBlank()) { "Notification channel id must not be blank" }
        synchronized(osState.lock) {
            osState.channels.remove(id)
            osState.blockedChannels.remove(id)
        }
        refreshChannelSignal(id)
    }

    override fun channelEnabled(id: String): Read<Boolean> {
        require(id.isNotBlank()) { "Notification channel id must not be blank" }
        return channelSignals.computeIfAbsent(id) { externalSignal(computeChannelEnabled(id)) }
    }

    override fun onAction(name: String, handler: suspend (ActionEvent) -> Unit) {
        registry.register(name, handler)
    }

    override fun post(notification: Notification): Boolean {
        for (action in notification.actions) {
            checkPayloadSize(action.payload, label = "NotificationAction payload")
            if (action.open == null) {
                registry.checkRegisteredInDebug(process, action.handler, "notifications.post")
            }
        }

        val allowed =
            synchronized(osState.lock) {
                when {
                    !osState.appEnabled -> {
                        SystemLog.warn(
                            TAG,
                            "Cannot post notification '${notification.id}': notifications are disabled.",
                        )
                        false
                    }
                    notification.channel in osState.blockedChannels -> {
                        SystemLog.warn(
                            TAG,
                            "Cannot post notification '${notification.id}': channel '${notification.channel}' is blocked.",
                        )
                        false
                    }
                    else -> {
                        osState.posted[notification.id] =
                            Posted(
                                notification = notification,
                                postedAtMillis = clock.nowMillis,
                                replySpinnerActive = false,
                                remoteInputHistory = emptyList(),
                                onlyAlertOnce = notification.onlyAlertOnce,
                            )
                        true
                    }
                }
            }
        if (allowed) {
            bumpMutationEpoch(notification.id)
        }
        return allowed
    }

    override fun cancel(id: String) {
        require(id.isNotBlank()) { "Notification id must not be blank" }
        synchronized(osState.lock) {
            osState.posted.remove(id)
        }
        bumpMutationEpoch(id)
    }

    /**
     * Simulates enabling or blocking notifications at the app level (or granting/denying
     * `POST_NOTIFICATIONS`), updating [enabled] and every tracked [channelEnabled] signal.
     */
    public fun setEnabled(enabled: Boolean) {
        synchronized(osState.lock) {
            osState.appEnabled = enabled
        }
        allowedSource.set(enabled)
        for ((id, signal) in channelSignals) {
            signal.value = computeChannelEnabled(id)
        }
    }

    /** Simulates the user turning Do Not Disturb on or off, updating [isDoNotDisturb]. */
    public fun setDoNotDisturb(on: Boolean) {
        doNotDisturb.value = on
    }

    /**
     * Simulates a phone locked behind a PIN, pattern or password. While locked, [tap] and [reply]
     * refuse actions with [NotificationAction.requireUnlocked]: the handler doesn't run and the
     * event lands in [lockedRefusals] (Android 8–11 refuse with a toast; Android 12+ ask to unlock
     * first, which a test models by unlocking before it taps).
     */
    public fun setDeviceLocked(locked: Boolean) {
        synchronized(osState.lock) { osState.deviceLocked = locked }
    }

    /**
     * Simulates the user blocking or unblocking notification channel [id] in system settings,
     * updating [channelEnabled] reactively.
     */
    public fun setChannelEnabled(id: String, enabled: Boolean) {
        require(id.isNotBlank()) { "Notification channel id must not be blank" }
        synchronized(osState.lock) {
            if (enabled) osState.blockedChannels.remove(id) else osState.blockedChannels.add(id)
        }
        refreshChannelSignal(id)
    }

    /**
     * Subscribes to deep link URIs opened by [tap]`(id)` (for example, to forward them into
     * `TestAppHost.openDeepLink`). Unsubscribes automatically on the current `Owner`'s cleanup when
     * called inside an owner.
     */
    public fun onDeepLink(listener: (String) -> Unit): () -> Unit {
        synchronized(osState.lock) { deepLinkListeners += listener }
        val remove: () -> Unit = {
            synchronized(osState.lock) { deepLinkListeners.remove(listener) }
        }
        if (currentOwner() != null) onCleanup(remove)
        return remove
    }

    /**
     * Simulates tapping the body of the posted notification with [id].
     *
     * When the notification specifies [Notification.onTap], auto-cancels the notification, records
     * the URI in [openedDeepLinks], notifies [onDeepLink] listeners, and returns the URI. Returns
     * `null` if the notification has no `onTap` deep link.
     *
     * @throws IllegalStateException if no notification with [id] is currently posted.
     */
    public fun tap(id: String): String? {
        val (uri, listeners) =
            synchronized(osState.lock) {
                val entry =
                    checkNotNull(osState.posted[id]) {
                        "No posted notification with id '$id'"
                    }
                val deepLink = entry.notification.onTap
                if (deepLink != null) {
                    osState.posted.remove(id)
                    osState.openedDeepLinks += deepLink
                }
                deepLink to deepLinkListeners.toList()
            }
        if (uri != null) {
            bumpMutationEpoch(id)
            for (listener in listeners) listener(uri)
        }
        return uri
    }

    /**
     * Simulates tapping a plain action button on the posted notification with [id].
     *
     * Matches [action] against [NotificationAction.handler] first, then [NotificationAction.label].
     * Runs the registered handler with the 9-second receiver timeout budget and flushes reactive
     * updates before returning.
     *
     * @throws IllegalStateException if no notification with [id] is currently posted.
     * @throws IllegalArgumentException if no matching action exists on that notification.
     */
    public suspend fun tap(id: String, action: String) {
        val found = findAction(id, action)
        val event =
            ActionEvent(
                notificationId = id,
                handler = found.handler,
                payload = found.payload,
                replyText = null,
            )
        if (refuseIfLocked(found, event)) return
        val deepLink = found.open
        if (deepLink != null) {
            val listeners =
                synchronized(osState.lock) {
                    osState.openedDeepLinks += deepLink
                    deepLinkListeners.toList()
                }
            for (listener in listeners) listener(deepLink)
            return
        }
        runActionWithBudget(event)
        flush()
    }

    private fun refuseIfLocked(action: NotificationAction, event: ActionEvent): Boolean =
        synchronized(osState.lock) {
            if (!action.requireUnlocked || !osState.deviceLocked) return false
            osState.lockedRefusals += event
            true
        }

    /**
     * Simulates submitting an inline [text] reply on the posted notification with [id].
     *
     * Matches [action] against [NotificationAction.handler] first, then [NotificationAction.label],
     * and requires that the action declares a [ReplyInput]. Sets [Posted.replySpinnerActive] to
     * `true` while the handler runs; if the handler returns without calling [post] or [cancel] for
     * [id], clears the spinner automatically with `onlyAlertOnce = true` (and prepends [text] to
     * [Posted.remoteInputHistory] for non-messaging styles).
     *
     * @throws IllegalStateException if no notification with [id] is currently posted.
     * @throws IllegalArgumentException if no matching inline-reply action exists on that
     *   notification.
     */
    public suspend fun reply(id: String, action: String, text: String) {
        val (entry, found) =
            synchronized(osState.lock) {
                val current =
                    checkNotNull(osState.posted[id]) {
                        "No posted notification with id '$id'"
                    }
                val act = resolveAction(current.notification, action)
                require(act.reply != null) {
                    "Action '$action' on notification '$id' does not have a ReplyInput"
                }
                current to act
            }

        val event =
            ActionEvent(
                notificationId = id,
                handler = found.handler,
                payload = found.payload,
                replyText = text,
            )
        if (refuseIfLocked(found, event)) return
        synchronized(osState.lock) {
            osState.posted[id]?.let { osState.posted[id] = it.copy(replySpinnerActive = true) }
        }
        val epochBefore = mutationEpoch(id)

        try {
            runActionWithBudget(event)
        } finally {
            if (mutationEpoch(id) == epochBefore) {
                synchronized(osState.lock) {
                    val current = osState.posted[id]
                    if (current != null) {
                        val updatedHistory =
                            if (entry.notification.style is NotificationStyle.Messaging) {
                                current.remoteInputHistory
                            } else {
                                (listOf(text) + current.remoteInputHistory).take(
                                    AndroidNotifications.MAX_REMOTE_INPUT_HISTORY
                                )
                            }
                        osState.posted[id] =
                            current.copy(
                                postedAtMillis = clock.nowMillis,
                                replySpinnerActive = false,
                                remoteInputHistory = updatedHistory,
                                onlyAlertOnce = true,
                            )
                    }
                }
            }
            flush()
        }
    }

    /**
     * Simulates an OS process restart on [newProcess]: returns a fresh [FakeNotifications] with an
     * empty handler registry that shares the same OS-owned posted notifications, channels, and
     * block state. Install the returned instance on [newProcess] via [NotificationsProcessKey] and
     * re-register handlers just as a real process entry does.
     */
    public fun simulateProcessRestart(newProcess: ProcessHost): FakeNotifications =
        FakeNotifications(newProcess, osState)

    private fun findAction(id: String, action: String): NotificationAction =
        synchronized(osState.lock) {
            val current =
                checkNotNull(osState.posted[id]) {
                    "No posted notification with id '$id'"
                }
            resolveAction(current.notification, action)
        }

    private fun resolveAction(notification: Notification, action: String): NotificationAction {
        val match =
            notification.actions.firstOrNull { it.handler == action }
                ?: notification.actions.firstOrNull { it.label == action }
        require(match != null) {
            val available =
                notification.actions.joinToString { "${it.label}(handler=${it.handler})" }
            "No action '$action' on notification '${notification.id}' (available: [$available])"
        }
        return match
    }

    private suspend fun runActionWithBudget(event: ActionEvent) {
        val timeoutMs = CrowNotificationReceiver.actionTimeoutMillis
        try {
            withTimeout(timeoutMs) {
                registry.deliver(event.handler, event)
            }
        } catch (e: TimeoutCancellationException) {
            SystemLog.warn(
                TAG,
                "Notification action handler '${event.handler}' for '${event.notificationId}' " +
                    "timed out after ${timeoutMs}ms.",
                e,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            SystemLog.error(
                TAG,
                "Notification action handler '${event.handler}' for '${event.notificationId}' failed.",
                t,
            )
        }
    }

    private fun computeChannelEnabled(id: String): Boolean =
        synchronized(osState.lock) {
            osState.appEnabled && id in osState.channels && id !in osState.blockedChannels
        }

    private fun refreshChannelSignal(id: String) {
        channelSignals[id]?.let { it.value = computeChannelEnabled(id) }
    }

    private fun mutationEpoch(notificationId: String): Long =
        mutationEpochs[notificationId]?.get() ?: 0L

    private fun bumpMutationEpoch(notificationId: String) {
        mutationEpochs.computeIfAbsent(notificationId) { AtomicLong(0L) }.incrementAndGet()
    }

    private companion object {
        const val TAG: String = "CrowSystem"
        const val POST_NOTIFICATIONS_PERMISSION: String = "android.permission.POST_NOTIFICATIONS"
    }
}
