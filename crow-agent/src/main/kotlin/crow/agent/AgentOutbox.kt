package crow.agent

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.io.File

/** What an [OutboxItem] asks of the person. */
public enum class OutboxKind {
    /** A reply or a message from an agent; the notification offers Reply. */
    Message,

    /** An agent waits for an approval; the notification offers Review and Deny, never Allow. */
    Approval,
}

/**
 * Something an agent wants the person to see while they aren't looking (`RAVEN-R6.md` §5).
 *
 * @property key Dedupe key, unique across agents (`AgentNotifier.messageKey` and `approvalKey`
 *   include the agent, since run and approval ids are per agent). Enqueuing a key twice, even
 *   after delivery, does nothing.
 * @property agentId The agent it comes from.
 * @property kind Message or approval.
 * @property title Who it's from, as shown (the agent's name).
 * @property text What it says (a reply, or what the approval is for).
 * @property createdAtMillis When the agent produced it.
 * @property proactive `false` for a direct answer to something the person just asked (it goes out
 *   at once and spends no budget); `true` for anything the agent starts on its own (a timer, a
 *   background run), which waits for Do Not Disturb and quiet hours, and for messages also the
 *   daily budget and pacing gap.
 * @property requiresBiometrics `true` when this [OutboxKind.Approval] needs biometric or
 *   screen-lock confirmation inside the app (`RAVEN-R7.md` §5).
 */
public data class OutboxItem(
    val key: String,
    val agentId: String,
    val kind: OutboxKind,
    val title: String,
    val text: String,
    val createdAtMillis: Long,
    val proactive: Boolean,
    val requiresBiometrics: Boolean = false,
) {
    init {
        require(key.isNotBlank()) { "OutboxItem key must not be blank" }
        require(agentId.isNotBlank()) { "OutboxItem agentId must not be blank" }
    }
}

/** How many proactive alerts an agent may send per day (`RAVEN-R6.md` §5). */
public enum class NotificationLevel(
    /** Proactive alerts allowed in any 24 hours. */
    public val dailyAlerts: Int,
) {
    /** Never alerts on its own; messages wait in the app. */
    Muted(0),

    /** Two a day. */
    Quiet(2),

    /** Six a day, the default. */
    Balanced(6),

    /** Twenty a day. */
    Chatty(20),
}

/**
 * Hours with no proactive alerts, as minutes after local midnight; [startMinute] after
 * [endMinute] wraps past midnight (22:00–07:00 is `1320` to `420`).
 */
public data class QuietHours(val startMinute: Int, val endMinute: Int) {
    init {
        require(startMinute in 0 until MINUTES_PER_DAY) { "startMinute out of range: $startMinute" }
        require(endMinute in 0 until MINUTES_PER_DAY) { "endMinute out of range: $endMinute" }
        require(startMinute != endMinute) { "Quiet hours must not be empty or the whole day" }
    }

    /** Whether [minuteOfDay] falls inside. */
    public fun contains(minuteOfDay: Int): Boolean =
        if (startMinute < endMinute) minuteOfDay in startMinute until endMinute
        else minuteOfDay >= startMinute || minuteOfDay < endMinute

    /** Minutes from [minuteOfDay] (inside) until quiet hours end. */
    internal fun minutesLeft(minuteOfDay: Int): Int =
        (endMinute - minuteOfDay + MINUTES_PER_DAY) % MINUTES_PER_DAY

    private companion object {
        const val MINUTES_PER_DAY = 24 * 60
    }
}

/**
 * One agent's notification rules: [level] sets the daily budget, [quietHours] (off by default; the
 * phone's Do Not Disturb usually covers it) holds proactive alerts, and [minIntervalMillis] is the
 * least time between two alerts from the same agent, so a burst becomes one notification.
 */
public data class OutboxPolicy(
    val level: NotificationLevel = NotificationLevel.Balanced,
    val quietHours: QuietHours? = null,
    val minIntervalMillis: Long = DEFAULT_MIN_INTERVAL_MILLIS,
) {
    init {
        require(minIntervalMillis >= 0) { "minIntervalMillis must not be negative" }
    }

    /** Defaults for [OutboxPolicy]. */
    public companion object {
        /** Five minutes between two alerts from one agent. */
        public const val DEFAULT_MIN_INTERVAL_MILLIS: Long = 5 * 60 * 1000L
    }
}

/**
 * The world as the outbox sees it at one moment.
 *
 * @property nowMillis Wall-clock time.
 * @property minuteOfDay Local minutes after midnight, for [QuietHours].
 * @property viewingAgentId The agent whose conversation is on screen right now, if any: its items
 *   count as seen and never notify.
 * @property doNotDisturb The phone's Do Not Disturb; it holds proactive items.
 */
public data class OutboxConditions(
    val nowMillis: Long,
    val minuteOfDay: Int,
    val viewingAgentId: String? = null,
    val doNotDisturb: Boolean = false,
)

/**
 * What to show for one agent after [AgentOutbox.evaluate].
 *
 * @property agentId The agent.
 * @property messages Every message the person hasn't seen yet, oldest first, for one conversation
 *   notification (empty when there's nothing to show).
 * @property newApprovals Approvals to show now, one notification each.
 * @property alert `true` when this update should sound or buzz.
 */
public data class OutboxPost(
    val agentId: String,
    val messages: List<OutboxItem>,
    val newApprovals: List<OutboxItem>,
    val alert: Boolean,
)

/**
 * The result of [AgentOutbox.evaluate]: notifications to post, and keys whose notification should
 * go away because the person saw them.
 */
public data class OutboxPlan(
    val posts: List<OutboxPost> = emptyList(),
    /** Agents whose conversation notification should be cancelled. */
    val clearAgents: List<String> = emptyList(),
    /** Approval keys whose notification should be cancelled. */
    val clearApprovals: List<String> = emptyList(),
) {
    /** `true` when there is nothing to do. */
    val isEmpty: Boolean
        get() = posts.isEmpty() && clearAgents.isEmpty() && clearApprovals.isEmpty()
}

/**
 * The durable outbox behind an agent app's notifications (`RAVEN-R6.md` §5): what each agent wants
 * the person to see, and which of it may notify now.
 *
 * Direct replies go out at once. Proactive items wait while the phone is in Do Not Disturb or quiet
 * hours; proactive messages also keep [OutboxPolicy.minIntervalMillis] between two alerts from one
 * agent (a burst becomes one notification) and spend the agent's daily budget ([NotificationLevel]).
 * Approvals skip the pacing gap and never spend the daily budget, because an agent waiting on an
 * approval cannot make progress until the person is asked. Items for the agent on screen count as
 * seen. Everything is kept in [file] (written atomically after every change), so a kill loses
 * nothing and never sends a key twice.
 *
 * Pure and clock-free: callers pass [OutboxConditions]. Safe to call from any thread.
 *
 * @param file Where the outbox lives, outside every directory an agent's tools can write.
 * @param policyFor Each agent's rules, read at every [evaluate].
 */
public class AgentOutbox(
    private val file: File,
    private val policyFor: (agentId: String) -> OutboxPolicy = { OutboxPolicy() },
) {
    private val lock = Any()
    private var state: State = load()

    /** Items waiting to notify or be seen, oldest first. */
    public val pending: List<OutboxItem>
        get() = synchronized(lock) { state.pending.toList() }

    /** Items notified but not yet seen, oldest first. */
    public val shown: List<OutboxItem>
        get() = synchronized(lock) { state.shown.toList() }

    /**
     * Adds [item] unless its key was seen before. Returns `false` for a duplicate. Call [evaluate]
     * after.
     */
    public fun enqueue(item: OutboxItem): Boolean =
        synchronized(lock) {
            if (item.key in state.knownKeys) return false
            val next = state.copy(pending = state.pending + item).remember(item.key).capPerAgent()
            commit(next)
            true
        }

    /**
     * Drops the approval or message with [key] (decided, withdrawn, or answered in the app). Returns
     * whether it had been shown, so its notification should go.
     */
    public fun resolve(key: String): Boolean =
        synchronized(lock) {
            val wasShown = state.shown.any { it.key == key }
            val next =
                state.copy(
                    pending = state.pending.filterNot { it.key == key },
                    shown = state.shown.filterNot { it.key == key },
                )
            if (next != state) commit(next)
            wasShown
        }

    /** Forgets everything about [agentId] (the agent was deleted). */
    public fun forget(agentId: String): Unit =
        synchronized(lock) {
            commit(
                state.copy(
                    pending = state.pending.filterNot { it.agentId == agentId },
                    shown = state.shown.filterNot { it.agentId == agentId },
                    alerts = state.alerts - agentId,
                    lastAlert = state.lastAlert - agentId,
                )
            )
        }

    /**
     * Decides what may notify under [conditions], records it as shown (and the alerts it spends),
     * and returns the plan to carry out. Call after every [enqueue], when Do Not Disturb, the
     * screen or the agent on view changes, and at [nextCheckAt].
     */
    public fun evaluate(conditions: OutboxConditions): OutboxPlan =
        synchronized(lock) {
            val now = conditions.nowMillis
            var pending = state.pending
            var shown = state.shown
            val alerts = HashMap(state.alerts.mapValues { (_, times) -> times.filter { now - it < DAY_MILLIS } })
            val lastAlert = HashMap(state.lastAlert)
            val posts = ArrayList<OutboxPost>()
            val clearAgents = ArrayList<String>()
            val clearApprovals = ArrayList<String>()

            // The agent on screen: everything it has is seen.
            val viewing = conditions.viewingAgentId
            if (viewing != null) {
                val seenShown = shown.filter { it.agentId == viewing }
                if (seenShown.any { it.kind == OutboxKind.Message }) clearAgents += viewing
                clearApprovals += seenShown.filter { it.kind == OutboxKind.Approval }.map { it.key }
                shown = shown - seenShown.toSet()
                pending = pending.filterNot { it.agentId == viewing }
            }

            for (agentId in pending.map { it.agentId }.distinct()) {
                val mine = pending.filter { it.agentId == agentId }
                val policy = policyFor(agentId)
                val direct = mine.any { !it.proactive }
                val quietOrDnd =
                    conditions.doNotDisturb ||
                        policy.quietHours?.contains(conditions.minuteOfDay) == true
                if (!direct && quietOrDnd) continue
                val inPacingGap =
                    now - (lastAlert[agentId] ?: Long.MIN_VALUE / 2) < policy.minIntervalMillis
                val spent = alerts[agentId].orEmpty()
                val budgetLeft = spent.size < policy.level.dailyAlerts
                val going =
                    when {
                        direct -> mine
                        !inPacingGap && budgetLeft -> mine
                        else -> mine.filter { it.kind == OutboxKind.Approval }
                    }
                if (going.isEmpty()) continue
                val spendsBudget =
                    !direct && going.any { it.kind == OutboxKind.Message }
                if (spendsBudget) alerts[agentId] = spent + now
                lastAlert[agentId] = now
                pending = pending - going.toSet()
                shown = shown + going
                val messages = going.filter { it.kind == OutboxKind.Message }
                posts +=
                    OutboxPost(
                        agentId = agentId,
                        messages =
                            if (messages.isEmpty()) emptyList()
                            else shown.filter { it.agentId == agentId && it.kind == OutboxKind.Message },
                        newApprovals = going.filter { it.kind == OutboxKind.Approval },
                        alert = true,
                    )
            }

            val next =
                state.copy(
                    pending = pending,
                    shown = shown,
                    alerts = alerts.filterValues { it.isNotEmpty() },
                    lastAlert = lastAlert,
                ).capPerAgent()
            if (next != state) commit(next)
            OutboxPlan(posts, clearAgents, clearApprovals)
        }

    /**
     * The earliest time a held item could go out on its own (pacing ends, a budget slot frees,
     * quiet hours end), or `null` when nothing waits on time. Do Not Disturb and the screen aren't
     * time: evaluate again when they change.
     */
    public fun nextCheckAt(conditions: OutboxConditions): Long? =
        synchronized(lock) {
            // Do Not Disturb isn't time: evaluate again when it turns off.
            if (conditions.doNotDisturb) return null
            val now = conditions.nowMillis
            state.pending
                .filter { it.agentId != conditions.viewingAgentId }
                .map { it.agentId }
                .distinct()
                .mapNotNull { agentId ->
                    val policy = policyFor(agentId)
                    val mine = state.pending.filter { it.agentId == agentId }
                    val onlyMessages = mine.none { it.kind == OutboxKind.Approval }
                    val spent = state.alerts[agentId].orEmpty().filter { now - it < DAY_MILLIS }
                    if (onlyMessages && policy.level.dailyAlerts == 0) return@mapNotNull null
                    var at = now
                    if (onlyMessages) {
                        state.lastAlert[agentId]?.let { at = maxOf(at, it + policy.minIntervalMillis) }
                    }
                    if (onlyMessages && spent.size >= policy.level.dailyAlerts) {
                        // The oldest alert that has to age out for a slot to free.
                        val sorted = spent.sorted()
                        at = maxOf(at, sorted[spent.size - policy.level.dailyAlerts] + DAY_MILLIS)
                    }
                    policy.quietHours?.let { quiet ->
                        val minuteAt = minuteOfDayAt(conditions, at)
                        if (quiet.contains(minuteAt)) at += quiet.minutesLeft(minuteAt) * MINUTE_MILLIS
                    }
                    at
                }
                .minOrNull()
        }

    private fun minuteOfDayAt(conditions: OutboxConditions, at: Long): Int =
        ((conditions.minuteOfDay + (at - conditions.nowMillis) / MINUTE_MILLIS) % (24 * 60)).toInt()

    private data class State(
        val pending: List<OutboxItem> = emptyList(),
        val shown: List<OutboxItem> = emptyList(),
        /** Alert times inside the last day, per agent (the budget). */
        val alerts: Map<String, List<Long>> = emptyMap(),
        /** Last alert per agent, budgeted or not (the pacing gap). */
        val lastAlert: Map<String, Long> = emptyMap(),
        /** Recent keys, newest last, so a replayed event never notifies twice. */
        val knownKeys: List<String> = emptyList(),
    ) {
        fun remember(key: String): State =
            copy(knownKeys = (knownKeys + key).takeLast(MAX_KNOWN_KEYS))

        /** Old messages fall off; the app's conversation still has them. Approvals always stay. */
        fun capPerAgent(): State {
            fun List<OutboxItem>.capped(): List<OutboxItem> {
                val dropped =
                    filter { it.kind == OutboxKind.Message }
                        .groupBy { it.agentId }
                        .values
                        .flatMap { it.dropLast(MAX_MESSAGES_PER_AGENT) }
                        .toSet()
                return if (dropped.isEmpty()) this else this - dropped
            }
            return copy(pending = pending.capped(), shown = shown.capped())
        }
    }

    private fun commit(next: State) {
        writeAtomically(file, encode(next))
        state = next
    }

    private fun load(): State {
        val text = file.readTextOrEmpty()
        if (text.isBlank()) return State()
        val root = (JsonParser.parse(text) as? ParseResult.Success)?.value as? JsonValue.Obj ?: return State()
        val f = root.fields
        fun items(name: String): List<OutboxItem> =
            (f[name] as? JsonValue.Arr)?.elements.orEmpty().mapNotNull { decodeItem(it) }
        fun longs(v: JsonValue?): List<Long> =
            (v as? JsonValue.Arr)?.elements.orEmpty().mapNotNull { (it as? JsonValue.Number)?.asLongOrNull() }
        return State(
            pending = items("pending"),
            shown = items("shown"),
            alerts = (f["alerts"] as? JsonValue.Obj)?.fields.orEmpty().mapValues { longs(it.value) },
            lastAlert =
                (f["lastAlert"] as? JsonValue.Obj)?.fields.orEmpty().mapNotNull { (k, v) ->
                    (v as? JsonValue.Number)?.asLongOrNull()?.let { k to it }
                }.toMap(),
            knownKeys =
                (f["knownKeys"] as? JsonValue.Arr)?.elements.orEmpty().mapNotNull { (it as? JsonValue.Str)?.value },
        )
    }

    private fun encode(s: State): String =
        JsonValue.Obj(
                linkedMapOf(
                    "version" to JsonValue.Number("1"),
                    "pending" to JsonValue.Arr(s.pending.map { encodeItem(it) }),
                    "shown" to JsonValue.Arr(s.shown.map { encodeItem(it) }),
                    "alerts" to
                        JsonValue.Obj(
                            s.alerts.mapValues { (_, t) -> JsonValue.Arr(t.map { JsonValue.Number(it.toString()) }) }
                        ),
                    "lastAlert" to JsonValue.Obj(s.lastAlert.mapValues { JsonValue.Number(it.value.toString()) }),
                    "knownKeys" to JsonValue.Arr(s.knownKeys.map { JsonValue.Str(it) }),
                )
            )
            .toJsonString()

    private fun encodeItem(i: OutboxItem): JsonValue {
        val fields =
            linkedMapOf<String, JsonValue>(
                "key" to JsonValue.Str(i.key),
                "agent" to JsonValue.Str(i.agentId),
                "kind" to JsonValue.Str(i.kind.name),
                "title" to JsonValue.Str(i.title),
                "text" to JsonValue.Str(i.text),
                "at" to JsonValue.Number(i.createdAtMillis.toString()),
                "proactive" to JsonValue.Bool(i.proactive),
            )
        if (i.requiresBiometrics) {
            fields["biometrics"] = JsonValue.Bool(true)
        }
        return JsonValue.Obj(fields)
    }

    private fun decodeItem(v: JsonValue): OutboxItem? {
        val f = (v as? JsonValue.Obj)?.fields ?: return null
        fun str(name: String) = (f[name] as? JsonValue.Str)?.value
        return runCatching {
                OutboxItem(
                    key = str("key") ?: return null,
                    agentId = str("agent") ?: return null,
                    kind = OutboxKind.valueOf(str("kind") ?: return null),
                    title = str("title").orEmpty(),
                    text = str("text").orEmpty(),
                    createdAtMillis = (f["at"] as? JsonValue.Number)?.asLongOrNull() ?: 0L,
                    proactive = (f["proactive"] as? JsonValue.Bool)?.value ?: true,
                    requiresBiometrics = (f["biometrics"] as? JsonValue.Bool)?.value ?: false,
                )
            }
            .getOrNull()
    }

    private companion object {
        const val MINUTE_MILLIS = 60_000L
        const val DAY_MILLIS = 24 * 60 * MINUTE_MILLIS
        const val MAX_KNOWN_KEYS = 512
        const val MAX_MESSAGES_PER_AGENT = 20
    }
}
