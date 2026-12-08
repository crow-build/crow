package crow.agent.android

import crow.agent.AgentOutbox
import crow.agent.OutboxConditions
import crow.agent.OutboxItem
import crow.agent.OutboxKind
import crow.agent.OutboxPlan
import crow.agent.OutboxPost
import crow.runtime.ProcessHost
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.signals.Disposable
import crow.signals.Read
import crow.signals.effect
import crow.signals.runWithOwner
import crow.system.Importance
import crow.system.Notification
import crow.system.NotificationAction
import crow.system.NotificationStyle
import crow.system.ReplyInput
import crow.system.Work
import crow.system.WorkResult
import crow.system.WorkSchedule
import crow.system.notifications
import crow.system.shortcuts
import crow.system.work
import java.time.LocalTime
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Names, links and channels an [AgentNotifier] uses for one app (`RAVEN-R6.md` §5).
 *
 * @property channelPrefix Each agent's channel is `"<channelPrefix><agentId>"`.
 * @property agentLink Deep link opening an agent's conversation (the notification's tap).
 * @property approvalLink Deep link opening the approval card (the Review button).
 * @property replyHandler Handler name for inline replies (registered by the notifier).
 * @property denyHandler Handler name for Deny (registered by the notifier).
 * @property replyLabel Label of the Reply button and its input.
 * @property reviewLabel Label of the Review button.
 * @property denyLabel Label of the Deny button.
 * @property biometricNote Line appended to an approval notification's body when
 *   [OutboxItem.requiresBiometrics] is `true` (`RAVEN-R7.md` §5).
 * @property outboxWork Work name and handler of the durable wake that re-checks held items
 *   (registered by the notifier; `RAVEN-R8.md` §1).
 * @property shortcutId Optional conversation shortcut id for an agent (for example,
 *   `"raven:$agentId"`). When non-blank, attached to the agent's `MessagingStyle` notification so
 *   Android 11+ places it in the Conversations shade, and evicted (and disabled if pinned) by
 *   [AgentNotifier.deleteAgent] (`SHORTCUTS.md` §6).
 * @property shortcutDisabledMessage Message shown by launchers if the user taps a pinned shortcut
 *   for a deleted agent (`SHORTCUTS.md` §6).
 */
public data class AgentNotificationNames(
    val channelPrefix: String = "agent:",
    val agentLink: (agentId: String) -> String,
    val approvalLink: (agentId: String, approvalId: String) -> String,
    val replyHandler: String = "crow.agent.reply",
    val denyHandler: String = "crow.agent.deny",
    val replyLabel: String = "Reply",
    val reviewLabel: String = "Review",
    val denyLabel: String = "Deny",
    val biometricNote: String = "Biometric confirmation required in app.",
    val outboxWork: String = "crow.agent.outbox",
    val shortcutId: (agentId: String) -> String? = { null },
    val shortcutDisabledMessage: String = "Agent deleted",
)

/**
 * Shows what an [AgentOutbox] lets through as Android notifications, and turns their buttons back
 * into agent input (`RAVEN-R6.md` §5).
 *
 * - **Messages:** one conversation notification per agent (`MessagingStyle`, the unseen messages
 *   oldest first), with an inline Reply that needs an unlocked phone. Tapping opens the agent.
 * - **Approvals:** one notification each with **Review** (opens the approval card) and **Deny**
 *   (needs an unlocked phone). There is no Allow on a notification: allowing happens in the app,
 *   with the full details in front of the person.
 * - **Holds:** re-checks when Do Not Disturb, the screen or [viewingAgentId] change, and at the
 *   outbox's next due time via both an in-process timer and a durable `Work` wake
 *   ([AgentNotificationNames.outboxWork]), cancelling that wake when nothing is held. A held item waiting across a
 *   process death also goes out at the next [evaluate], which the constructor runs.
 *
 * Construct once at process start (before any notification action can arrive), with the agents'
 * channels created through [syncChannel].
 *
 * @param process The process; its notifications and its foreground state are used.
 * @param outbox The durable outbox.
 * @param names Channels, links, handler names and labels.
 * @param viewingAgentId The agent whose conversation is on screen (counted only while the app is in
 *   the foreground).
 * @param onReply Delivers an inline reply to the agent (for example, `AgentHost.enqueue` and
 *   `wake`). Runs inside the notification receiver's 9-second budget.
 * @param onDeny Delivers a Deny to the agent's pending approval.
 * @param scope Where the notifier's work runs (the process's Crow-thread scope).
 * @param io Where the outbox's disk work runs.
 * @param clock Wall-clock milliseconds.
 * @param minuteOfDay Local minutes after midnight, for quiet hours.
 */
public class AgentNotifier(
    private val process: ProcessHost,
    private val outbox: AgentOutbox,
    private val names: AgentNotificationNames,
    private val viewingAgentId: Read<String?>,
    private val onReply: suspend (agentId: String, text: String) -> Unit,
    private val onDeny: suspend (agentId: String, approvalId: String) -> Unit,
    private val scope: CoroutineScope,
    private val io: CoroutineContext = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val minuteOfDay: () -> Int = { LocalTime.now().let { it.hour * 60 + it.minute } },
) : AutoCloseable {
    private val notifications = process.notifications
    private val work = process.work
    private val mutex = Mutex()
    private var timer: Job? = null
    private var observerDisposable: Disposable? = null
    @Volatile private var closed: Boolean = false

    init {
        work.register(names.outboxWork) {
            if (!closed) {
                scope.launch { mutex.withLock { evaluateLocked(fromWork = true) } }.join()
            }
            WorkResult.Success
        }
        notifications.onAction(names.replyHandler) { event ->
            if (closed) return@onAction
            val agentId = event.payload
            val text = event.replyText?.trim().orEmpty()
            if (agentId.isNotEmpty() && text.isNotEmpty()) {
                onReply(agentId, text)
                showReply(agentId, text)
            }
        }
        notifications.onAction(names.denyHandler) { event ->
            if (closed) return@onAction
            val target = DenyTarget.decode(event.payload) ?: return@onAction
            onDeny(target.agentId, target.approvalId)
            resolve(approvalKey(target.agentId, target.approvalId))
        }
        if (!process.owner.isDisposed) {
            observerDisposable =
                runWithOwner(process.owner) {
                    effect({
                        Triple(
                            notifications.isDoNotDisturb.value,
                            process.isForeground.value,
                            viewingAgentId.value,
                        )
                    }) { _, _ ->
                        if (!closed) evaluate()
                    }
                }
        } else {
            evaluate()
        }
    }

    /**
     * Releases reactive signal subscriptions and cancels any pending pacing/quiet-hours timer.
     * Idempotent.
     */
    override fun close() {
        if (closed) return
        closed = true
        observerDisposable?.dispose()
        observerDisposable = null
        timer?.cancel()
        timer = null
    }

    /**
     * Creates or renames [agentId]'s channel: `Default` importance for the [primary] agent, `Low`
     * for others, so a new agent starts quiet (the person raises it in system settings).
     */
    public fun syncChannel(agentId: String, name: String, primary: Boolean) {
        notifications.channel(
            id = names.channelPrefix + agentId,
            name = name,
            importance = if (primary) Importance.Default else Importance.Low,
        )
    }

    /**
     * Removes [agentId]'s channel, notifications, conversation shortcut (including cached long-lived
     * entries, disabling any pinned copy with [AgentNotificationNames.shortcutDisabledMessage]),
     * and outbox entries (the agent was deleted).
     */
    public fun deleteAgent(agentId: String) {
        notifications.cancel(conversationId(agentId))
        notifications.deleteChannel(names.channelPrefix + agentId)
        val shortcutId = names.shortcutId(agentId)?.takeIf { it.isNotBlank() }
        if (shortcutId != null) {
            val shortcuts = process.shortcuts
            val ids = listOf(shortcutId)
            shortcuts.remove(ids, includeLongLived = true)
            if (shortcutId in shortcuts.pinnedIds.peek()) {
                shortcuts.disable(
                    ids,
                    names.shortcutDisabledMessage.ifBlank { DEFAULT_SHORTCUT_DISABLED_MESSAGE },
                )
            }
        }
        scope.launch {
            mutex.withLock {
                withContext(io) { outbox.forget(agentId) }
                evaluateLocked()
            }
        }
    }

    /** Adds [item] to the outbox and shows it if it may notify now. */
    public fun enqueue(item: OutboxItem) {
        scope.launch {
            mutex.withLock {
                withContext(io) { outbox.enqueue(item) }
                evaluateLocked()
            }
        }
    }

    /** Drops [key] (an approval decided in the app, say) and its notification. */
    public fun resolve(key: String) {
        scope.launch {
            mutex.withLock {
                val wasShown = withContext(io) { outbox.resolve(key) }
                if (wasShown) notifications.cancel(key)
                evaluateLocked()
            }
        }
    }

    /** Re-checks the outbox now (also done on every change it watches). */
    public fun evaluate() {
        scope.launch { mutex.withLock { evaluateLocked() } }
    }

    private suspend fun evaluateLocked(fromWork: Boolean = false) {
        if (closed) return
        val conditions = conditions()
        val (plan, next) = withContext(io) { outbox.evaluate(conditions) to outbox.nextCheckAt(conditions) }
        if (closed) return
        apply(plan)
        timer?.cancel()
        if (next != null) {
            val delayMillis = (next - clock()).coerceAtLeast(0L)
            timer =
                scope.launch {
                    delay(delayMillis)
                    if (!closed) evaluate()
                }
            work.enqueue(
                Work(
                    name = names.outboxWork,
                    handler = names.outboxWork,
                    schedule = WorkSchedule.Once(delay = delayMillis.milliseconds),
                )
            )
        } else {
            timer = null
            if (!fromWork) {
                work.cancel(names.outboxWork)
            }
        }
    }

    private fun conditions(): OutboxConditions =
        OutboxConditions(
            nowMillis = clock(),
            minuteOfDay = minuteOfDay(),
            viewingAgentId = if (process.isForeground.peek()) viewingAgentId.peek() else null,
            doNotDisturb = notifications.isDoNotDisturb.peek(),
        )

    private fun apply(plan: OutboxPlan) {
        for (agentId in plan.clearAgents) notifications.cancel(conversationId(agentId))
        for (key in plan.clearApprovals) notifications.cancel(key)
        for (post in plan.posts) {
            if (post.messages.isNotEmpty()) postConversation(post)
            for (approval in post.newApprovals) postApproval(approval)
        }
    }

    private fun postConversation(post: OutboxPost, reply: String? = null) {
        val messages =
            post.messages.map { NotificationStyle.Messaging.Message(it.title, it.text, it.createdAtMillis) } +
                listOfNotNull(reply?.let { NotificationStyle.Messaging.Message(null, it, clock()) })
        val last = post.messages.last()
        val shortcutId = names.shortcutId(post.agentId)?.takeIf { it.isNotBlank() }
        notifications.post(
            Notification(
                id = conversationId(post.agentId),
                channel = names.channelPrefix + post.agentId,
                title = last.title,
                text = reply ?: last.text,
                style = NotificationStyle.Messaging(messages),
                onTap = names.agentLink(post.agentId),
                onlyAlertOnce = !post.alert,
                actions =
                    listOf(
                        NotificationAction(
                            label = names.replyLabel,
                            handler = names.replyHandler,
                            payload = post.agentId,
                            reply = ReplyInput(names.replyLabel),
                            requireUnlocked = true,
                        )
                    ),
                shortcutId = shortcutId,
            )
        )
    }

    /** The person's inline reply joins the conversation notification, which clears the spinner. */
    private suspend fun showReply(agentId: String, text: String) {
        val messages = withContext(io) { outbox.shown.filter { it.agentId == agentId && it.kind == OutboxKind.Message } }
        if (messages.isEmpty()) return
        postConversation(OutboxPost(agentId, messages, emptyList(), alert = false), reply = text)
    }

    private fun postApproval(item: OutboxItem) {
        val approvalId = item.key.removePrefix(approvalKey(item.agentId, ""))
        val review = names.approvalLink(item.agentId, approvalId)
        val body =
            if (item.requiresBiometrics && names.biometricNote.isNotBlank()) {
                if (item.text.isBlank()) names.biometricNote else "${item.text}\n${names.biometricNote}"
            } else {
                item.text
            }
        notifications.post(
            Notification(
                id = item.key,
                channel = names.channelPrefix + item.agentId,
                title = item.title,
                text = body,
                style = NotificationStyle.BigText(),
                onTap = review,
                actions =
                    listOf(
                        NotificationAction(names.reviewLabel, open = review),
                        NotificationAction(
                            label = names.denyLabel,
                            handler = names.denyHandler,
                            payload = DenyTarget(item.agentId, approvalId).encode(),
                            requireUnlocked = true,
                        ),
                    ),
            )
        )
    }

    private fun conversationId(agentId: String): String = CONVERSATION_ID_PREFIX + agentId

    /** The agent and approval a Deny button is for, carried in its payload. */
    internal data class DenyTarget(val agentId: String, val approvalId: String) {
        fun encode(): String =
            JsonValue.Obj(linkedMapOf("agent" to JsonValue.Str(agentId), "approval" to JsonValue.Str(approvalId)))
                .toJsonString()

        companion object {
            fun decode(payload: String): DenyTarget? {
                val obj = (JsonParser.parse(payload) as? ParseResult.Success)?.value as? JsonValue.Obj ?: return null
                val agent = (obj["agent"] as? JsonValue.Str)?.value ?: return null
                val approval = (obj["approval"] as? JsonValue.Str)?.value ?: return null
                return DenyTarget(agent, approval)
            }
        }
    }

    /** Key and id prefixes the notifier shares with the app. */
    public companion object {
        /**
         * The outbox key of [agentId]'s approval [approvalId] (`RAVEN-R6.md` §5). The agent is part
         * of it because ids are per agent: every agent's first approval and first run share theirs.
         */
        public fun approvalKey(agentId: String, approvalId: String): String = "apr:$agentId:$approvalId"

        /** The outbox key of the message [agentId]'s run [runId] left. */
        public fun messageKey(agentId: String, runId: String): String = "msg:$agentId:$runId"

        /** Notification id of an agent's conversation: `"conversation:<agentId>"`. */
        public const val CONVERSATION_ID_PREFIX: String = "conversation:"

        private const val DEFAULT_SHORTCUT_DISABLED_MESSAGE: String = "Agent deleted"
    }
}
