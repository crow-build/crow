package crow.system

import android.app.KeyguardManager
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import crow.ui.node.crowProcessHost
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Manifest-declared non-exported [BroadcastReceiver] that delivers notification button actions and
 * inline replies to handlers registered via [Notifications.onAction] (`SYSTEM.md` §1).
 *
 * Declared automatically in `crow-system`'s library `AndroidManifest.xml` with
 * `android:exported="false"`. Public solely so Android can instantiate it from the manifest; apps
 * do not construct or invoke this receiver directly.
 *
 * Runs each handler on the process host's `systemScope` (`Dispatchers.Crow`) using [goAsync]
 * with a 9-second timeout budget and always calls `PendingResult.finish()` in `finally`. If an inline
 * reply handler completes without posting or cancelling that notification id, the receiver clears
 * Android's reply spinner via `activeNotifications` + `Notification.Builder.recoverBuilder`.
 */
public class CrowNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null || intent.action != ACTION_NOTIFICATION_ACTION) return

        val notificationId = intent.getStringExtra(EXTRA_NOTIFICATION_ID)
        val handlerName = intent.getStringExtra(EXTRA_HANDLER_NAME)
        val payload = intent.getStringExtra(EXTRA_PAYLOAD) ?: ""
        if (notificationId.isNullOrBlank() || handlerName.isNullOrBlank()) {
            SystemLog.warn(
                TAG,
                "Ignoring malformed notification action intent (notificationId=$notificationId, handler=$handlerName).",
            )
            return
        }

        val isReply = intent.getBooleanExtra(EXTRA_IS_REPLY, false)
        val isMessagingStyle = intent.getBooleanExtra(EXTRA_IS_MESSAGING, false)
        val replyText =
            if (isReply) {
                RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(REMOTE_INPUT_KEY)
                    ?.toString()
            } else {
                null
            }

        if (intent.getBooleanExtra(EXTRA_REQUIRE_UNLOCKED, false) && isDeviceLocked(context)) {
            refuseWhileLocked(context, notificationId, isReply, isMessagingStyle)
            return
        }

        val processHost = context.crowProcessHost
        if (processHost == null) {
            SystemLog.error(
                TAG,
                "Cannot deliver notification action '$handlerName' for '$notificationId': " +
                    "Application is not a CrowApplication. Add @CrowApplication or @CrowApp(process = ...) " +
                    "so crow-system can wake the process entry.",
            )
            return
        }

        val androidNotifications = processHost.notifications as? AndroidNotifications
        if (androidNotifications == null) {
            SystemLog.error(
                TAG,
                "Cannot deliver notification action '$handlerName' for '$notificationId': " +
                    "ProcessHost.notifications is not backed by AndroidNotifications.",
            )
            return
        }

        val event =
            ActionEvent(
                notificationId = notificationId,
                handler = handlerName,
                payload = payload,
                replyText = replyText,
            )

        val pendingResult = goAsync()
        val finished = AtomicBoolean(false)
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) {
                pendingResult?.finish()
            }
        }

        val mutationEpochBefore = androidNotifications.mutationEpoch(notificationId)
        val timeoutMs = actionTimeoutMillis

        var launched = false
        try {
            val job =
                processHost.systemScope.launch {
                    try {
                        withTimeout(timeoutMs) {
                            androidNotifications.deliverAction(event)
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
                    } finally {
                        if (
                            isReply &&
                                androidNotifications.mutationEpoch(notificationId) ==
                                    mutationEpochBefore
                        ) {
                            androidNotifications.clearReplySpinner(
                                notificationId = notificationId,
                                replyText = replyText,
                                isMessagingStyle = isMessagingStyle,
                            )
                        }
                        finishOnce()
                    }
                }
            launched = true
            job.invokeOnCompletion { finishOnce() }
        } finally {
            if (!launched) {
                finishOnce()
            }
        }
    }

    /**
     * Android 8–11 deliver an action tapped on the lock screen without asking to unlock. Refuse it:
     * the handler doesn't run, an inline reply's spinner clears, and a toast says why.
     */
    private fun refuseWhileLocked(
        context: Context,
        notificationId: String,
        isReply: Boolean,
        isMessagingStyle: Boolean,
    ) {
        SystemLog.warn(TAG, "Refused notification action on '$notificationId': the device is locked.")
        if (isReply) {
            (context.crowProcessHost?.notifications as? AndroidNotifications)?.clearReplySpinner(
                notificationId = notificationId,
                replyText = null,
                isMessagingStyle = isMessagingStyle,
            )
        }
        val message =
            if (isReply) R.string.crow_system_unlock_to_reply
            else R.string.crow_system_unlock_to_continue
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    internal companion object {
        internal const val TAG: String = "CrowSystem"
        internal const val ACTION_NOTIFICATION_ACTION: String = "crow.system.NOTIFICATION_ACTION"
        internal const val REMOTE_INPUT_KEY: String = "crow.system.REMOTE_INPUT_REPLY"
        internal const val EXTRA_NOTIFICATION_ID: String = "crow.system.extra.NOTIFICATION_ID"
        internal const val EXTRA_HANDLER_NAME: String = "crow.system.extra.HANDLER_NAME"
        internal const val EXTRA_PAYLOAD: String = "crow.system.extra.PAYLOAD"
        internal const val EXTRA_IS_REPLY: String = "crow.system.extra.IS_REPLY"
        internal const val EXTRA_IS_MESSAGING: String = "crow.system.extra.IS_MESSAGING"
        internal const val EXTRA_REQUIRE_UNLOCKED: String = "crow.system.extra.REQUIRE_UNLOCKED"

        /** Locked behind a PIN, pattern or password; a swipe-only keyguard protects nothing. */
        internal fun isDeviceLocked(context: Context): Boolean =
            context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true
        internal const val DEFAULT_ACTION_TIMEOUT_MILLIS: Long = 9_000L

        /** Overridable in tests to verify timeout cancellation without waiting 9 real seconds. */
        @Volatile internal var actionTimeoutMillis: Long = DEFAULT_ACTION_TIMEOUT_MILLIS
    }
}
