package crow.raven.notify

import crow.agent.AgentEvent
import crow.agent.AgentOutbox
import crow.agent.AgentProfile
import crow.agent.AgentRunResult
import crow.agent.AgentRunStatus
import crow.agent.InboxEvent
import crow.agent.NotificationLevel
import crow.agent.OutboxItem
import crow.agent.OutboxKind
import crow.agent.OutboxPolicy
import crow.agent.PendingApproval
import crow.agent.Provenance
import crow.agent.QuietHours
import crow.agent.android.AgentHostEvent
import crow.agent.android.AgentNotificationNames
import crow.agent.android.AgentNotifier
import crow.raven.conversation.ConversationState
import crow.raven.data.ChatSettings
import crow.raven.data.RavenNotificationOverride
import crow.raven.data.resolveOutboxPolicy
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.Ravens
import crow.runtime.ProcessHost
import crow.signals.Disposable
import crow.signals.Read
import crow.signals.derived
import crow.signals.effect
import crow.signals.runWithOwner
import crow.store.ReactiveStore
import java.io.File
import java.time.LocalTime
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * Process-scoped bridge wiring Raven's `AgentHost`, [Ravens], [ConversationState], and
 * [ChatSettings] to `crow-agent`'s durable [AgentOutbox] and `crow-agent-android`'s
 * [AgentNotifier] (`RAVEN-R6.md` §5).
 *
 * Responsibilities:
 * - Persists outgoing notification items atomically at `files/raven/outbox.json` with per-raven
 *   [OutboxPolicy] derived from [ChatSettings] (app-wide default + per-raven editor override).
 * - Maintains per-raven Android notification channels `"raven:<ravenId>"` (primary at
 *   `Importance.Default`, new ravens at `Importance.Low`), syncing creates, renames, and deletes.
 * - Derives `viewingAgentId` from [ConversationState.activeConversationId] while
 *   [ProcessHost.isForeground] is `true`, so the watched raven never notifies and opening a raven
 *   clears its active notifications.
 * - Subscribes to `ravenReplies.host.onRunEvent` (and inspects already-recovered approvals on
 *   start) to enqueue completed replies (`"msg:<runId>"`) and pending approvals
 *   (`"apr:<approvalId>"`), deduplicating across restarts and never notifying for failed/stopped
 *   runs.
 * - Handles notification inline replies (`raven.reply`) by saving the user message into the
 *   raven's conversation and enqueueing [InboxEvent.UserMessage], and `Deny` (`raven.deny`) by
 *   enqueueing [InboxEvent.ApprovalDecision] (`approved = false`). There is never an `Allow`
 *   action on notifications.
 */
public class RavenNotifications(
    private val process: ProcessHost,
    outboxFile: File,
    private val ravens: Ravens,
    private val ravenReplies: RavenReplies,
    private val conversation: ConversationState,
    private val store: ReactiveStore,
    private val settings: ChatSettings,
    scope: CoroutineScope = process.owner.coroutineScope,
    io: CoroutineContext = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    minuteOfDay: () -> Int = { LocalTime.now().let { it.hour * 60 + it.minute } },
    private val minIntervalMillis: Long = OutboxPolicy.DEFAULT_MIN_INTERVAL_MILLIS,
) : AutoCloseable {

    private data class PolicySnapshot(
        val defaultLevel: NotificationLevel,
        val defaultQuietHours: QuietHours?,
        val overrides: Map<String, RavenNotificationOverride>,
    )

    private class RunOrigin(
        var hasUserMessage: Boolean = false,
        var hasAutonomousEvent: Boolean = false,
    )

    @Volatile private var closed: Boolean = false

    /** Thread-safe snapshot read from [AgentOutbox.evaluate] on `io` without touching signals. */
    @Volatile private var policySnapshot: PolicySnapshot = readPolicySnapshot()

    /** Known ravens (`id -> (name, primary)`) used to diff creates, renames, and deletes. */
    private val knownRavens = HashMap<String, Pair<String, Boolean>>()

    /** Active run id per raven for classifying logged inbox events; touched on `scope`'s thread. */
    private val activeRunByAgent = HashMap<String, String>()

    /** Origin classification per `(agentId, runId)` to distinguish direct replies from proactive runs. */
    private val runOrigins = HashMap<Pair<String, String>, RunOrigin>()

    /** Pending approval id per `(agentId, runId)` so stopping or resolving clears the notification. */
    private val pendingApprovals = HashMap<Pair<String, String>, String>()

    /** Lazy so closing [notifier] releases [ConversationState.activeConversationId] immediately. */
    private val viewingAgentId: Read<String?> =
        derived(lazy = true) { conversation.activeConversationId.value?.let(Ravens::ravenIdOf) }

    /** Durable outbox persisted at `files/raven/outbox.json`. */
    public val outbox: AgentOutbox =
        AgentOutbox(file = outboxFile) { agentId -> policyFor(agentId) }

    /** Android notification dispatcher managing channels, posting, holds, and actions. */
    public val notifier: AgentNotifier =
        AgentNotifier(
            process = process,
            outbox = outbox,
            names =
                AgentNotificationNames(
                    channelPrefix = CHANNEL_PREFIX,
                    agentLink = ::agentDeepLink,
                    approvalLink = ::approvalDeepLink,
                    replyHandler = REPLY_HANDLER,
                    denyHandler = DENY_HANDLER,
                ),
            viewingAgentId = viewingAgentId,
            onReply = { agentId, text -> handleReply(agentId, text) },
            onDeny = { agentId, approvalId -> handleDeny(agentId, approvalId) },
            scope = scope,
            io = io,
            clock = clock,
            minuteOfDay = minuteOfDay,
        )

    private val unsubscribeHost: () -> Unit
    private var ravensDisposable: Disposable? = null
    private var settingsDisposable: Disposable? = null

    init {
        syncChannels(ravens.list.peek())

        if (!process.owner.isDisposed) {
            ravensDisposable =
                runWithOwner(process.owner) {
                    effect({ ravens.list.value }) { profiles, _ ->
                        if (!closed) {
                            syncChannels(profiles)
                        }
                    }
                }
            settingsDisposable =
                runWithOwner(process.owner) {
                    effect({
                        listOf(
                            settings.notificationLevel.value,
                            settings.quietHoursEnabled.value,
                            settings.quietHoursStartMinute.value,
                            settings.quietHoursEndMinute.value,
                            settings.ravenNotifications.value,
                        )
                    }) { _, _ ->
                        if (!closed) {
                            val next = readPolicySnapshot()
                            if (next != policySnapshot) {
                                policySnapshot = next
                                notifier.evaluate()
                            }
                        }
                    }
                }
        }

        unsubscribeHost = ravenReplies.host.onRunEvent(::onHostEvent)

        // If AgentHost.recoverOpenRuns() already settled a WaitingForApproval state before this
        // listener subscribed, enqueue it now; AgentOutbox deduplicates by "apr:<approvalId>".
        for (profile in ravens.list.peek()) {
            val live = ravenReplies.host.observe(profile.id).peek()
            val pending = live?.pendingApproval
            if (live?.status == AgentRunStatus.WaitingForApproval && pending != null) {
                enqueueApproval(profile.id, live.runId.orEmpty(), pending, proactive = true)
            }
        }
    }

    /** Removes [ravenId]'s channel, notifications, outbox state, and notification override. */
    public fun deleteRaven(ravenId: String) {
        if (closed) return
        val existed = knownRavens.remove(ravenId) != null
        clearAgentTracking(ravenId)
        settings.clearRavenNotificationOverride(ravenId)
        if (existed) {
            notifier.deleteAgent(ravenId)
        }
    }

    /** Re-evaluates the outbox immediately against current settings, time, and viewing state. */
    public fun evaluate() {
        if (closed) return
        policySnapshot = readPolicySnapshot()
        notifier.evaluate()
    }

    /**
     * Releases all reactive subscribers (`ravens.list`, `settings.*`, `activeConversationId`,
     * `isForeground`, `isDoNotDisturb`), unsubscribes from `AgentHost`, and cancels any pending
     * outbox timer. Idempotent.
     */
    override fun close() {
        if (closed) return
        closed = true
        unsubscribeHost()
        ravensDisposable?.dispose()
        ravensDisposable = null
        settingsDisposable?.dispose()
        settingsDisposable = null
        notifier.close()
        activeRunByAgent.clear()
        runOrigins.clear()
        pendingApprovals.clear()
    }

    private fun readPolicySnapshot(): PolicySnapshot =
        PolicySnapshot(
            defaultLevel = settings.notificationLevel.peek(),
            defaultQuietHours = settings.defaultQuietHours(),
            overrides = settings.ravenNotifications.peek(),
        )

    private fun policyFor(agentId: String): OutboxPolicy {
        val snap = policySnapshot
        return resolveOutboxPolicy(
            defaultLevel = snap.defaultLevel,
            defaultQuietHours = snap.defaultQuietHours,
            override = snap.overrides[agentId],
            minIntervalMillis = minIntervalMillis,
        )
    }

    private fun syncChannels(profiles: List<AgentProfile>) {
        val currentIds = HashSet<String>(profiles.size)
        for (profile in profiles) {
            currentIds += profile.id
            val next = profile.identity.name to profile.primary
            val prev = knownRavens[profile.id]
            if (prev != next) {
                notifier.syncChannel(profile.id, profile.identity.name, primary = profile.primary)
                knownRavens[profile.id] = next
            }
        }
        val removed = knownRavens.keys.filter { it !in currentIds }
        for (id in removed) {
            knownRavens.remove(id)
            clearAgentTracking(id)
            settings.clearRavenNotificationOverride(id)
            notifier.deleteAgent(id)
        }
    }

    private fun clearAgentTracking(agentId: String) {
        activeRunByAgent.remove(agentId)
        runOrigins.keys.removeAll { it.first == agentId }
        pendingApprovals.keys.removeAll { it.first == agentId }
    }

    private fun onHostEvent(agentId: String, event: AgentHostEvent) {
        if (closed) return
        when (event) {
            is AgentHostEvent.RunStarted -> {
                activeRunByAgent[agentId] = event.runId
                val key = agentId to event.runId
                if (!event.resumed) {
                    runOrigins[key] = RunOrigin()
                }
                pendingApprovals.remove(key)?.let { approvalId ->
                    notifier.resolve(approvalKey(agentId, approvalId))
                }
            }
            is AgentHostEvent.Logged -> onLogged(agentId, event.event)
            is AgentHostEvent.RunSettled -> onRunSettled(agentId, event.result)
            is AgentHostEvent.Stream,
            is AgentHostEvent.WakeDeferred,
            is AgentHostEvent.Error -> Unit
        }
    }

    private fun onLogged(agentId: String, event: AgentEvent) {
        when (event) {
            is AgentEvent.UserMessage -> {
                val runId = activeRunByAgent[agentId] ?: return
                val origin = runOrigins.getOrPut(agentId to runId) { RunOrigin() }
                if (event.provenance == Provenance.Trusted) {
                    origin.hasUserMessage = true
                } else {
                    origin.hasAutonomousEvent = true
                }
            }
            is AgentEvent.SystemNote -> {
                val runId = activeRunByAgent[agentId] ?: return
                val origin = runOrigins.getOrPut(agentId to runId) { RunOrigin() }
                origin.hasAutonomousEvent = true
            }
            is AgentEvent.ApprovalResolved -> {
                notifier.resolve(approvalKey(agentId, event.approvalId))
                val matchingKey =
                    pendingApprovals.entries
                        .firstOrNull { (k, v) -> k.first == agentId && v == event.approvalId }
                        ?.key
                if (matchingKey != null) pendingApprovals.remove(matchingKey)
            }
            else -> Unit
        }
    }

    private fun onRunSettled(agentId: String, result: AgentRunResult) {
        val key = agentId to result.runId
        val origin = runOrigins[key]
        val isDirect = origin != null && origin.hasUserMessage && !origin.hasAutonomousEvent
        val proactive = !isDirect

        when (result.status) {
            AgentRunStatus.Completed -> {
                runOrigins.remove(key)
                pendingApprovals.remove(key)?.let { approvalId ->
                    notifier.resolve(approvalKey(agentId, approvalId))
                }
                val finalText = result.finalText?.trim().orEmpty()
                if (result.runId.isNotEmpty() && finalText.isNotEmpty()) {
                    notifier.enqueue(
                        OutboxItem(
                            key = messageKey(agentId, result.runId),
                            agentId = agentId,
                            kind = OutboxKind.Message,
                            title = ravenName(agentId),
                            text = finalText,
                            createdAtMillis = clock(),
                            proactive = proactive,
                        )
                    )
                }
            }
            AgentRunStatus.WaitingForApproval -> {
                val pending = result.pendingApproval ?: return
                enqueueApproval(agentId, result.runId, pending, proactive = proactive)
            }
            AgentRunStatus.Stopped,
            AgentRunStatus.Failed -> {
                runOrigins.remove(key)
                pendingApprovals.remove(key)?.let { approvalId ->
                    notifier.resolve(approvalKey(agentId, approvalId))
                }
                // Spec does not notify for failed or stopped runs.
            }
            AgentRunStatus.Idle,
            AgentRunStatus.Running -> Unit
        }
    }

    private fun enqueueApproval(
        agentId: String,
        runId: String,
        pending: PendingApproval,
        proactive: Boolean,
    ) {
        pendingApprovals[agentId to runId] = pending.approvalId
        notifier.enqueue(
            OutboxItem(
                key = approvalKey(agentId, pending.approvalId),
                agentId = agentId,
                kind = OutboxKind.Approval,
                title = ravenName(agentId),
                text = formatApprovalText(pending),
                createdAtMillis = clock(),
                proactive = proactive,
            )
        )
    }

    private fun handleReply(agentId: String, text: String) {
        if (closed) return
        if (ravens.list.peek().none { it.id == agentId }) return
        val conversationId = Ravens.conversationId(agentId)
        val user = conversation.recordExternalUserMessage(conversationId, text) ?: return
        store.flushDisk()
        ravenReplies.host.enqueue(
            agentId = agentId,
            event =
                InboxEvent.UserMessage(
                    id = user.id,
                    text = user.text.peek(),
                    provenance = Provenance.Trusted,
                    createdAtMillis = user.createdAtMs,
                ),
            wake = true,
            canStartForeground = true,
        )
    }

    private fun handleDeny(agentId: String, approvalId: String) {
        if (closed) return
        if (ravens.list.peek().none { it.id == agentId }) return
        ravenReplies.host.enqueue(
            agentId = agentId,
            event =
                InboxEvent.ApprovalDecision(
                    approvalId = approvalId,
                    approved = false,
                    createdAtMillis = clock(),
                ),
            wake = true,
            canStartForeground = true,
        )
    }

    private fun ravenName(agentId: String): String =
        ravens.list.peek().firstOrNull { it.id == agentId }?.identity?.name ?: "Raven"

    public companion object {
        /** Channel prefix for per-raven channels (`"raven:<ravenId>"`, `RAVEN-R6.md` §5). */
        public const val CHANNEL_PREFIX: String = "raven:"

        /** Registered notification action handler for inline replies (`RAVEN-R6.md` §5). */
        public const val REPLY_HANDLER: String = "raven.reply"

        /** Registered notification action handler for approval denial (`RAVEN-R6.md` §5). */
        public const val DENY_HANDLER: String = "raven.deny"

        /** Android 13+ runtime permission required to post notifications. */
        public const val POST_NOTIFICATIONS_PERMISSION: String =
            "android.permission.POST_NOTIFICATIONS"

        /** Outbox dedup key for a completed run message (`"msg:<agentId>:<runId>"`). */
        internal fun messageKey(agentId: String, runId: String): String =
            "${AgentNotifier.MESSAGE_KEY_PREFIX}$agentId:$runId"

        /** Outbox dedup key for a pending approval (`"apr:<agentId>:<approvalId>"`). */
        internal fun approvalKey(agentId: String, approvalId: String): String =
            "${AgentNotifier.APPROVAL_KEY_PREFIX}$agentId:$approvalId"

        /** Formats [pending] into concise notification body text matching the in-app approval card. */
        internal fun formatApprovalText(pending: PendingApproval): String {
            val formatted = RavenReplies.approvalFor(pending, filesUntrusted = false)
            val summary = formatted.summary.trim()
            return if (summary.isEmpty()) formatted.title else "${formatted.title}\n$summary"
        }
    }
}
