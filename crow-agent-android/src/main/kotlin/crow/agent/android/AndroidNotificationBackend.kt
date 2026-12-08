package crow.agent.android

import crow.agent.NotificationBackend
import crow.agent.NotificationListOutcome
import crow.agent.NotificationReadOutcome
import crow.agent.NotificationReplyOutcome
import crow.system.NotificationReplyResult
import kotlinx.coroutines.CancellationException

/**
 * Android [NotificationBackend] backed by [AndroidNotificationStore] and
 * `crow-system`'s `NotificationListener.reply` (`RAVEN-R8.md` §§3.3–3.4).
 *
 * Enforces that:
 * - Every call fails safely with [NotificationListOutcome.ListenerDisconnected] /
 *   [NotificationReadOutcome.ListenerDisconnected] / [NotificationReplyOutcome.ListenerDisconnected]
 *   when Notification Access is not granted/connected.
 * - Inline replies only dispatch when the notification's internal key is still active in the shade,
 *   still exposes a free-form `RemoteInput` action, and still belongs to an allow-listed
 *   non-excluded package.
 *
 * @param store Bounded, pre-redacted notification store subscribed to the process's listener.
 */
public class AndroidNotificationBackend(
    private val store: AndroidNotificationStore,
) : NotificationBackend {

    override suspend fun list(
        appFilter: String?,
        sinceMillis: Long?,
        limit: Int,
    ): NotificationListOutcome {
        if (!store.listener.connected.peek()) return NotificationListOutcome.ListenerDisconnected
        return try {
            NotificationListOutcome.Found(store.list(appFilter, sinceMillis, limit))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            NotificationListOutcome.Unavailable
        }
    }

    override suspend fun read(ids: List<String>): NotificationReadOutcome {
        if (!store.listener.connected.peek()) return NotificationReadOutcome.ListenerDisconnected
        return try {
            NotificationReadOutcome.Found(store.read(ids))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            NotificationReadOutcome.Unavailable
        }
    }

    override suspend fun reply(id: String, text: String): NotificationReplyOutcome {
        if (!store.listener.connected.peek()) return NotificationReplyOutcome.ListenerDisconnected
        val target =
            try {
                store.resolveReplyTarget(id)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                return NotificationReplyOutcome.Failed
            }
        val key =
            when (target) {
                is AndroidNotificationStore.ReplyTarget.Ready -> target.key
                AndroidNotificationStore.ReplyTarget.NotActive -> return NotificationReplyOutcome.NotActive
                AndroidNotificationStore.ReplyTarget.NoReplyAction -> return NotificationReplyOutcome.NoReplyAction
                AndroidNotificationStore.ReplyTarget.NotAllowed -> return NotificationReplyOutcome.NotAllowed
            }
        return try {
            when (store.listener.reply(key, text)) {
                NotificationReplyResult.Sent -> NotificationReplyOutcome.Sent
                NotificationReplyResult.NotActive -> NotificationReplyOutcome.NotActive
                NotificationReplyResult.NoReplyAction -> NotificationReplyOutcome.NoReplyAction
                is NotificationReplyResult.Failed -> NotificationReplyOutcome.Failed
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            NotificationReplyOutcome.Failed
        }
    }
}
