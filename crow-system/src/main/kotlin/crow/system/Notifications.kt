package crow.system

import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Read
import crow.ui.node.androidContext

/**
 * Urgency level for a notification channel (`SYSTEM.md` §1), mapping directly to Android's
 * `NotificationManager.IMPORTANCE_*` levels.
 *
 * Pass to [Notifications.channel] when creating a channel at process start. Note that Android
 * ignores importance changes on an already-created channel; users control importance in system
 * settings afterwards.
 */
public enum class Importance {
    /** No sound and does not appear in the status bar (`IMPORTANCE_MIN`). */
    Min,

    /** Appears in the shade without sound or heads-up interruption (`IMPORTANCE_LOW`). */
    Low,

    /** Makes sound without heads-up interruption (`IMPORTANCE_DEFAULT`). */
    Default,

    /** Makes sound and peeks as a heads-up notification (`IMPORTANCE_HIGH`). */
    High,
}

/**
 * Configures an inline text reply field (`RemoteInput`) on a [NotificationAction] (`SYSTEM.md` §1).
 *
 * When attached to an action, Android renders an inline reply box directly in the notification
 * shade and delivers the user's text in [ActionEvent.replyText].
 *
 * @param label Short hint shown inside the inline reply input field (must not be blank).
 */
public data class ReplyInput(val label: String) {
    init {
        require(label.isNotBlank()) { "ReplyInput label must not be blank" }
    }
}

/**
 * Interactive button or inline-reply action attached to a [Notification] (`SYSTEM.md` §1).
 *
 * An action either runs a named [handler] (registered via [Notifications.onAction] at process
 * start, so taps and inline replies keep working after process death) or [open]s a deep link in the
 * app, like [Notification.onTap] but as a button: give exactly one of the two.
 *
 * @param label User-visible button label (must not be blank).
 * @param handler Registered handler name from [Notifications.onAction]; blank only when [open] is
 *   set.
 * @param payload Optional string data delivered in [ActionEvent.payload], at most 8 KB of UTF-8.
 * @param reply Optional [ReplyInput] that turns this action into an inline text reply field (needs
 *   a [handler]).
 * @param requireUnlocked When `true`, the action only runs on an unlocked device, so someone holding
 *   a locked phone can't answer or decide from the lock screen. Android 12+ asks the user to unlock
 *   first; on Android 8–11 a tap while locked is refused with a short "Unlock to reply" / "Unlock to
 *   continue" toast (string resources `crow_system_unlock_to_reply` and
 *   `crow_system_unlock_to_continue`, translatable by the app) and the handler doesn't run.
 * @param open Deep link opened in the app's launcher activity (delivered to `AppHost.onDeepLink`,
 *   like [Notification.onTap]); mutually exclusive with [handler] and [reply].
 */
public data class NotificationAction(
    val label: String,
    val handler: String = "",
    val payload: String = "",
    val reply: ReplyInput? = null,
    val requireUnlocked: Boolean = false,
    val open: String? = null,
) {
    init {
        require(label.isNotBlank()) { "NotificationAction label must not be blank" }
        if (open == null) {
            require(handler.isNotBlank()) {
                "NotificationAction needs a handler or an open deep link"
            }
        } else {
            require(open.isNotBlank()) { "NotificationAction open deep link must not be blank" }
            require(handler.isBlank() && reply == null) {
                "NotificationAction open is a deep link: it can't also have a handler or a reply"
            }
        }
        checkPayloadSize(payload, label = "NotificationAction payload")
    }
}

/**
 * Event delivered to a [Notifications.onAction] handler when the user taps an action button or
 * submits an inline reply (`SYSTEM.md` §1).
 *
 * @param notificationId Stable [Notification.id] of the notification whose action fired.
 * @param handler Registered handler name from [NotificationAction.handler].
 * @param payload String payload from [NotificationAction.payload].
 * @param replyText User-entered inline reply text, or `null` for plain button actions.
 */
public data class ActionEvent(
    val notificationId: String,
    val handler: String,
    val payload: String,
    val replyText: String? = null,
)

/** Visual presentation style for a [Notification] (`SYSTEM.md` §1). */
public sealed interface NotificationStyle {
    /** Standard compact title and text notification. */
    public data object Default : NotificationStyle

    /**
     * Expandable multi-line body text (`Notification.BigTextStyle`).
     *
     * @param text Expanded body text, or `null` to expand [Notification.text].
     */
    public data class BigText(val text: String? = null) : NotificationStyle

    /**
     * Conversation-style message list (`Notification.MessagingStyle`).
     *
     * Uses `android.app.Person` on API 28+ and the plain-text form on API 26–27. When paired with
     * an inline-reply action, handlers should append the user's reply as a [Message] with `sender =
     * null` and call [Notifications.post] so the conversation stays up to date and the reply
     * spinner clears.
     *
     * @param messages Chronological conversation messages to display.
     */
    public data class Messaging(val messages: List<Message>) : NotificationStyle {
        /**
         * Single message entry inside [Messaging].
         *
         * @param sender Display name of the sender, or `null` to represent the local user ("you").
         * @param text Message body text.
         * @param time Epoch timestamp in milliseconds when the message was sent.
         */
        public data class Message(
            val sender: String?,
            val text: String,
            val time: Long,
        )
    }

    /**
     * Determinate or indeterminate progress bar inside the notification.
     *
     * @param current Current progress units (must be non-negative).
     * @param max Maximum progress units (must be non-negative).
     * @param indeterminate `true` for an animated indeterminate progress bar.
     */
    public data class Progress(
        val current: Int = 0,
        val max: Int = 100,
        val indeterminate: Boolean = false,
    ) : NotificationStyle {
        init {
            require(current >= 0) { "Progress current must be non-negative: $current" }
            require(max >= 0) { "Progress max must be non-negative: $max" }
        }
    }
}

/**
 * Declarative notification payload passed to [Notifications.post] (`SYSTEM.md` §1).
 *
 * The stable string [id] is used as Android's notification tag with a fixed integer id of `0`, so
 * posting again with the same [id] updates the existing notification in place.
 *
 * @param id Stable non-blank notification identifier (used as the Android notification tag).
 * @param channel Target channel identifier created via [Notifications.channel] (must not be blank).
 * @param title Primary notification title.
 * @param text Primary notification body text.
 * @param style Presentation style ([NotificationStyle.Default], `BigText`, `Messaging`,
 *   `Progress`).
 * @param onTap Optional deep link URI delivered to `CrowActivity` / `AppHost.onDeepLink` when the
 *   user taps the notification, even if the activity is recreated after process death.
 * @param onlyAlertOnce When `true`, subsequent updates with the same [id] do not buzz or alert
 *   again.
 * @param smallIcon Optional drawable resource id overriding the default small icon
 *   (`ic_notification` drawable if present, otherwise the app's launcher icon). Must not be `0`
 *   when specified.
 * @param actions Interactive buttons or inline-reply actions shown on the notification.
 * @param shortcutId Optional id of a published long-lived conversation shortcut (`SHORTCUTS.md`
 *   §2.2). On Android 11+ (API 30+), linking a [NotificationStyle.Messaging] notification to a
 *   long-lived shortcut places it in the system Conversations shade section.
 */
public data class Notification(
    val id: String,
    val channel: String,
    val title: String,
    val text: String,
    val style: NotificationStyle = NotificationStyle.Default,
    val onTap: String? = null,
    val onlyAlertOnce: Boolean = false,
    val smallIcon: Int? = null,
    val actions: List<NotificationAction> = emptyList(),
    val shortcutId: String? = null,
) {
    init {
        require(id.isNotBlank()) { "Notification id must not be blank" }
        require(channel.isNotBlank()) { "Notification channel must not be blank" }
        require(smallIcon == null || smallIcon != 0) {
            "Notification smallIcon resource id must not be 0"
        }
        require(shortcutId == null || shortcutId.isNotBlank()) {
            "Notification shortcutId must not be blank when provided"
        }
    }
}

/**
 * Process-scoped notification controller (`SYSTEM.md` §1), accessed via
 * [ProcessHost.notifications].
 *
 * Manages channels, posting/updating/cancelling notifications, process-death-safe named action and
 * inline-reply handlers, tap-to-open deep links, and reactive app/channel enablement state.
 */
public interface Notifications {
    /**
     * Reactive notification enablement state for the application.
     *
     * On Android 13+ (API 33+) this is `true` only when `POST_NOTIFICATIONS` is granted and the
     * app's notifications are not blocked in system settings. On API 26–32 it reflects
     * `NotificationManager.areNotificationsEnabled()`. Refreshes automatically on API 28+
     * block-state broadcasts, runtime permission prompt results, and when the app returns to the
     * foreground.
     */
    public val enabled: Read<Boolean>

    /**
     * `true` while the user has Do Not Disturb on (any interruption filter other than "all"). Apps
     * that send proactive notifications can hold them until it turns off instead of posting into
     * silence. Updates live from `ACTION_INTERRUPTION_FILTER_CHANGED` and on return to foreground.
     */
    public val isDoNotDisturb: Read<Boolean>

    /**
     * Creates or idempotently updates a notification channel.
     *
     * Safe to call on every process start. Android ignores [importance] changes once a channel has
     * already been created; only the user can change channel importance in system settings.
     *
     * @param id Stable non-blank channel identifier.
     * @param name Non-blank user-visible channel name.
     * @param importance Initial channel urgency level (defaults to [Importance.Default]).
     * @param description Optional user-visible description shown in system settings.
     */
    public fun channel(
        id: String,
        name: String,
        importance: Importance = Importance.Default,
        description: String? = null,
    )

    /**
     * Deletes the notification channel with [id] (for example, when a per-conversation channel is
     * removed). No-op if the channel does not exist.
     */
    public fun deleteChannel(id: String)

    /**
     * Reactive enablement signal for channel [id].
     *
     * Returns `true` only when app-level [enabled] is `true`, the channel exists, and the user has
     * not blocked it (`IMPORTANCE_NONE`). Refreshes on API 28+ block-state broadcasts, runtime
     * permission results, and return to foreground.
     */
    public fun channelEnabled(id: String): Read<Boolean>

    /**
     * Registers a named suspending handler invoked when the user taps a notification action button
     * or submits an inline reply.
     *
     * **Threading:** handlers start on `Dispatchers.Crow` (the reactive graph / UI thread), so they
     * may write signals directly. Move disk, network, or heavy CPU work to `Dispatchers.IO` or
     * `Dispatchers.Default` so the UI thread stays responsive and the 9-second receiver budget can
     * cancel cleanly (blocking code cannot be interrupted by the timeout).
     *
     * **Process death:** register all handlers at process start (`@CrowApplication` / process
     * entry) so actions firing after the OS killed the process still find their handler.
     * Registering a blank [name] or registering the same [name] twice throws
     * [IllegalArgumentException].
     *
     * **Inline reply:** Android displays a spinner on the notification until it is posted again or
     * cancelled. For [NotificationStyle.Messaging], append the user's reply as a message with
     * `sender = null` and call [post]. If a handler finishes without calling [post] or [cancel] for
     * that notification id, the receiver automatically clears the spinner by re-posting with
     * `onlyAlertOnce = true` (and adds the reply to remote-input history for non-messaging styles).
     */
    public fun onAction(name: String, handler: suspend (ActionEvent) -> Unit)

    /**
     * Posts [notification], or updates the existing notification with the same [Notification.id].
     *
     * In debug builds, throws [IllegalStateException] if any action references an unregistered
     * handler name. Returns `true` when posted, or `false` (logging a warning without throwing)
     * when notifications are disabled or the target channel is blocked.
     */
    public fun post(notification: Notification): Boolean

    /** Cancels the notification with [id] if currently posted. */
    public fun cancel(id: String)
}

/**
 * [ProcessKey] attaching the [Notifications] capability to a [ProcessHost].
 *
 * Tests using `TestProcessHost` can pre-install a [FakeNotifications] under this key before
 * accessing [ProcessHost.notifications], or let [ProcessHost.notifications] attach one
 * automatically on the host's shared [TestSystemClock].
 */
public val NotificationsProcessKey: ProcessKey<Notifications> =
    ProcessKey("crow.system.notifications")

/**
 * Process-scoped [Notifications] capability (`SYSTEM.md` §1).
 *
 * On an Android `CrowApplication`-backed [ProcessHost], this is backed by `NotificationManager` and
 * [CrowNotificationReceiver]. On a non-Android [ProcessHost] (such as `TestProcessHost`), it
 * automatically creates a [FakeNotifications] bound to the host's shared [TestSystemClock].
 */
public val ProcessHost.notifications: Notifications
    get() =
        getOrPut(NotificationsProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) AndroidNotifications(this, ctx) else FakeNotifications(this)
        }
