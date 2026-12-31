package crow.agent

import crow.agent.AgentJsonCodec.arr
import crow.agent.AgentJsonCodec.bool
import crow.agent.AgentJsonCodec.num
import crow.agent.AgentJsonCodec.obj
import crow.agent.AgentJsonCodec.optBool
import crow.agent.AgentJsonCodec.optString
import crow.agent.AgentJsonCodec.parseObject
import crow.agent.AgentJsonCodec.reqArray
import crow.agent.AgentJsonCodec.reqBool
import crow.agent.AgentJsonCodec.reqLong
import crow.agent.AgentJsonCodec.reqString
import crow.agent.AgentJsonCodec.str
import crow.agent.AgentJsonCodec.strOrNull
import crow.schema.JsonValue
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Policy limits for always-on agent timers (`RAVEN-R6.md` §4).
 *
 * Shared across [TimerStore], [TimerTools], and platform schedulers so upfront tool validation and
 * runtime wake enforcement always agree.
 */
public object TimerLimits {
    /** Maximum number of [TimerStatus.Active] timers per agent. */
    public const val MAX_TIMERS_PER_AGENT: Int = 16

    /** Maximum number of [TimerStatus.Active] timers across all agents in one app directory. */
    public const val MAX_TIMERS_APP_WIDE: Int = 64

    /** Minimum delay for a one-shot timer, in minutes. */
    public const val MIN_ONE_SHOT_DELAY_MINUTES: Int = 1

    /** Minimum delay for a one-shot timer, in milliseconds. */
    public const val MIN_ONE_SHOT_DELAY_MILLIS: Long = MIN_ONE_SHOT_DELAY_MINUTES * 60_000L

    /** Android `Work` periodic floor for recurring timers, in minutes. */
    public const val MIN_PERIODIC_MINUTES: Int = 15

    /** Rolling maximum timer wake-ups per agent within any 24-hour window. */
    public const val MAX_WAKES_PER_DAY: Int = 24

    /** Number of minutes in one 24-hour rolling budget window. */
    public const val MINUTES_PER_DAY: Int = 24 * 60

    /** Length of one 24-hour rolling budget window in milliseconds. */
    public const val ROLLING_WINDOW_MILLIS: Long = MINUTES_PER_DAY * 60_000L

    /** Consecutive failed runs after which a recurring timer is automatically paused. */
    public const val MAX_CONSECUTIVE_FAILURES: Int = 3
}

/**
 * Pure schedule and rolling 24-hour wake-budget calculations for agent timers (`RAVEN-R6.md` §4).
 *
 * Used both for upfront rejection in [TimerTools] and for runtime budget / phase advancement in
 * [TimerStore] and platform schedulers.
 */
public object TimerBudget {
    /**
     * Worst-case number of wake-ups a recurring timer with period [everyMinutes] can produce inside
     * any half-open rolling 24-hour window `[t, t + 24h)`.
     *
     * Uses ceiling division (`ceil(1440 / everyMinutes)`) because a window starting on a firing can
     * contain `ceil(1440 / p)` firings; floor division would allow sets of recurring timers whose
     * combined phase exceeds [TimerLimits.MAX_WAKES_PER_DAY].
     */
    public fun wakesPerDay(everyMinutes: Int): Int {
        require(everyMinutes > 0) { "everyMinutes must be positive: $everyMinutes" }
        val period = everyMinutes.toLong()
        return ((TimerLimits.MINUTES_PER_DAY.toLong() + period - 1L) / period).toInt()
    }

    /**
     * Shortest recurring interval in minutes that fits inside [remainingDailyWakes] without
     * exceeding [TimerLimits.MAX_WAKES_PER_DAY], or `null` when [remainingDailyWakes] is `<= 0`.
     */
    public fun shortestAllowedIntervalMinutes(remainingDailyWakes: Int): Int? {
        if (remainingDailyWakes <= 0) return null
        val wakes = remainingDailyWakes.coerceAtMost(TimerLimits.MAX_WAKES_PER_DAY)
        val raw = (TimerLimits.MINUTES_PER_DAY + wakes - 1) / wakes
        return maxOf(TimerLimits.MIN_PERIODIC_MINUTES, raw)
    }

    /**
     * Maximum number of timestamps in [oneShotTimestampsMillis] that fall inside any single
     * half-open rolling 24-hour window `[t, t + 24h)`.
     */
    public fun maxOneShotsInRollingDay(oneShotTimestampsMillis: Collection<Long>): Int {
        if (oneShotTimestampsMillis.isEmpty()) return 0
        val sorted = oneShotTimestampsMillis.sorted()
        var best = 0
        var left = 0
        for (right in sorted.indices) {
            while (sorted[right] - sorted[left] >= TimerLimits.ROLLING_WINDOW_MILLIS) {
                left++
            }
            val count = right - left + 1
            if (count > best) best = count
        }
        return best
    }

    /**
     * Worst-case number of wake-ups scheduled by the [TimerStatus.Active] entries in [timers]
     * inside any single rolling 24-hour window.
     */
    public fun scheduledDailyWakes(timers: Collection<AgentTimer>): Int {
        var recurring = 0
        val oneShots = ArrayList<Long>()
        for (timer in timers) {
            if (timer.status != TimerStatus.Active) continue
            when (val sched = timer.schedule) {
                is TimerSchedule.Recurring -> recurring += wakesPerDay(sched.everyMinutes)
                is TimerSchedule.OneShot -> oneShots += sched.atMillis
            }
        }
        return recurring + maxOneShotsInRollingDay(oneShots)
    }

    /** Remaining daily wake budget available before hitting [TimerLimits.MAX_WAKES_PER_DAY]. */
    public fun remainingDailyWakes(timers: Collection<AgentTimer>): Int =
        (TimerLimits.MAX_WAKES_PER_DAY - scheduledDailyWakes(timers)).coerceAtLeast(0)

    /**
     * Advances a recurring timer's [currentNextAtMillis] in whole multiples of [intervalMillis]
     * strictly past [nowMillis] so missed occurrences are skipped without a catch-up storm while
     * preserving wall-clock phase (`RAVEN-R6.md` §4).
     */
    public fun advanceNextAtPast(
        currentNextAtMillis: Long,
        intervalMillis: Long,
        nowMillis: Long,
    ): Long {
        require(intervalMillis > 0L) { "intervalMillis must be positive: $intervalMillis" }
        return if (nowMillis >= currentNextAtMillis) {
            val steps = ((nowMillis - currentNextAtMillis) / intervalMillis) + 1L
            currentNextAtMillis + steps * intervalMillis
        } else {
            currentNextAtMillis + intervalMillis
        }
    }

    /**
     * Returns the canonical deduplication key (`"timer:<timerId>:<dueAtMillis>"`) matching
     * [AgentRunner]'s [AgentEvent.SystemNote.id] for [InboxEvent.TimerFired] (`RAVEN-R6.md` §4).
     */
    public fun dedupKey(timerId: String, dueAtMillis: Long): String = "timer:$timerId:$dueAtMillis"

    /**
     * Extracts the `timerId` from a canonical [dedupKey] (`"timer:<timerId>:<dueAtMillis>"`), or
     * returns `null` if [key] does not match that format.
     */
    public fun parseTimerIdFromDedupKey(key: String): String? {
        if (!key.startsWith("timer:")) return null
        val rest = key.removePrefix("timer:")
        val sep = rest.lastIndexOf(':')
        if (sep <= 0 || sep == rest.lastIndex) return null
        val duePart = rest.substring(sep + 1)
        if (duePart.toLongOrNull() == null) return null
        return rest.substring(0, sep)
    }
}

/** When an [AgentTimer] fires (`RAVEN-R6.md` §4). */
public sealed interface TimerSchedule {
    /** Wall-clock epoch timestamp in milliseconds of the next scheduled firing. */
    public val nextAtMillis: Long

    /** Fires once at [atMillis]. */
    public data class OneShot(
        public val atMillis: Long,
    ) : TimerSchedule {
        override val nextAtMillis: Long
            get() = atMillis
    }

    /**
     * Fires repeatedly every [everyMinutes] minutes; [nextAtMillis] records the next scheduled
     * wall-clock firing timestamp.
     */
    public data class Recurring(
        public val everyMinutes: Int,
        override val nextAtMillis: Long,
    ) : TimerSchedule {
        init {
            require(everyMinutes >= TimerLimits.MIN_PERIODIC_MINUTES) {
                "Recurring timer interval must be at least ${TimerLimits.MIN_PERIODIC_MINUTES} minutes: $everyMinutes"
            }
        }
    }
}

/** Lifecycle status of a persisted [AgentTimer] (`RAVEN-R6.md` §4). */
public enum class TimerStatus {
    /** Scheduled and eligible to fire. */
    Active,

    /**
     * Automatically paused after [TimerLimits.MAX_CONSECUTIVE_FAILURES] consecutive failed runs;
     * does not count toward active limits or ongoing daily wake budget.
     */
    Paused,
}

/**
 * Durable timer definition stored in `AgentHome/timers.json` (`RAVEN-R6.md` §4).
 *
 * @property id Stable per-agent timer identifier (for example `"tmr_1"`).
 * @property agentId Owning agent identifier.
 * @property label Short human-readable label displayed in pills and timer lists.
 * @property prompt Instructions delivered to the agent when the timer fires.
 * @property schedule One-shot or recurring firing schedule.
 * @property exact When `true` on a recurring timer, schedules chained one-shot alarms instead of
 *   flexible periodic work; on one-shot timers, records the model's exact-timing request.
 * @property provenance Trust classification captured at creation time; a timer created while
 *   tainted stores [Provenance.Untrusted] so it cannot launder tainted instructions into a clean
 *   future run.
 * @property status Current lifecycle state ([TimerStatus.Active] or [TimerStatus.Paused]).
 * @property createdAtMillis Epoch timestamp when this timer was created.
 * @property lastFiredAtMillis Epoch timestamp of the most recent firing, or `null` if never fired.
 * @property consecutiveFailures Number of consecutive failed runs triggered by this timer.
 * @property pauseReason Human-readable explanation when [status] is [TimerStatus.Paused].
 * @property idempotencyKey Optional tool-call idempotency key used for crash-safe replay of
 *   `set_timer`.
 */
public data class AgentTimer(
    public val id: String,
    public val agentId: String,
    public val label: String,
    public val prompt: String,
    public val schedule: TimerSchedule,
    public val exact: Boolean = false,
    public val provenance: Provenance = Provenance.Trusted,
    public val status: TimerStatus = TimerStatus.Active,
    public val createdAtMillis: Long,
    public val lastFiredAtMillis: Long? = null,
    public val consecutiveFailures: Int = 0,
    public val pauseReason: String? = null,
    public val idempotencyKey: String? = null,
)

/** Outcome of [TimerStore.create]. */
public data class CreateTimerResult(
    /** Created or previously created timer. */
    public val timer: AgentTimer,
    /** `true` when an existing timer was returned via [AgentTimer.idempotencyKey] replay. */
    public val deduplicated: Boolean,
)

/** Outcome of [TimerStore.recordFire] when a scheduled timer becomes due (`RAVEN-R6.md` §4). */
public sealed interface FireTimerOutcome {
    /**
     * Timer firing was recorded; caller should arm [rescheduled] (when recurring and exact) and
     * wake the agent with [InboxEvent.TimerFired] carrying [dueAtMillis] and [timer]'s
     * [AgentTimer.provenance].
     */
    public data class Fired(
        public val timer: AgentTimer,
        public val dueAtMillis: Long,
        public val rescheduled: AgentTimer?,
    ) : FireTimerOutcome

    /** Timer was already cancelled, paused, finished, or already fired for this `(timerId, dueAt)`. */
    public data object DuplicateOrInactive : FireTimerOutcome

    /**
     * Rolling 24-hour wake budget ([TimerLimits.MAX_WAKES_PER_DAY]) is exhausted for this agent.
     *
     * For recurring timers, [rescheduled] has already been advanced past `now` so there is no
     * catch-up storm; [retryAfterMillis] indicates how long until the oldest recorded wake leaves
     * the 24-hour window.
     */
    public data class BudgetExhausted(
        public val timer: AgentTimer,
        public val rescheduled: AgentTimer?,
        public val retryAfterMillis: Long,
    ) : FireTimerOutcome
}

/** Mutation event emitted by [TimerStore] after a durable change lands on disk. */
public sealed interface TimerStoreChange {
    /** Agent whose timers changed. */
    public val agentId: String

    /** A timer was created or updated (for example, auto-paused). */
    public data class Upserted(
        override val agentId: String,
        public val timer: AgentTimer,
    ) : TimerStoreChange

    /** A timer was cancelled and removed from the store. */
    public data class Removed(
        override val agentId: String,
        public val timerId: String,
    ) : TimerStoreChange

    /** All timers for [agentId] were cancelled and cleared. */
    public data class ClearedAgent(
        override val agentId: String,
        /** Identifiers of the timers that were removed. */
        public val timerIds: List<String> = emptyList(),
    ) : TimerStoreChange
}

/**
 * Durable store for agent timers supporting per-agent and app-wide limits, keyed idempotent
 * creation, rolling 24-hour wake budgets, firing deduplication, and failure auto-pause
 * (`RAVEN-R6.md` §4).
 */
public interface TimerStore {
    /** Returns all timers (active and paused) for [agentId], ordered by next firing time. */
    public fun list(agentId: String): List<AgentTimer>

    /** Returns all timers across every agent in this store, ordered by next firing time. */
    public fun listAll(): List<AgentTimer>

    /** Returns the timer [timerId] owned by [agentId], or `null` if absent. */
    public fun find(agentId: String, timerId: String): AgentTimer?

    /** Returns the count of [TimerStatus.Active] timers owned by [agentId]. */
    public fun activeCount(agentId: String): Int

    /** Returns the total count of [TimerStatus.Active] timers across all agents in the app. */
    public fun totalActiveCount(): Int

    /** Returns the number of recorded timer wakes for [agentId] in `(nowMillis - 24h, nowMillis]`. */
    public fun recentWakeCount(agentId: String, nowMillis: Long): Int

    /**
     * Creates and persists a timer for [agentId], enforcing keyed idempotency ([idempotencyKey]),
     * per-agent ([TimerLimits.MAX_TIMERS_PER_AGENT]) and app-wide
     * ([TimerLimits.MAX_TIMERS_APP_WIDE]) limits, minimum delays, and upfront rolling 24-hour
     * budget validation (`RAVEN-R6.md` §4).
     *
     * @throws ToolArgumentException when any argument, limit, or upfront daily budget rule is
     *   violated.
     */
    public fun create(
        agentId: String,
        label: String,
        prompt: String,
        schedule: TimerSchedule,
        exact: Boolean = false,
        provenance: Provenance = Provenance.Trusted,
        idempotencyKey: String? = null,
        nowMillis: Long,
    ): CreateTimerResult

    /**
     * Cancels and removes [timerId] for [agentId]. Idempotent: returns `true` if a timer was
     * removed, or `false` if no such timer existed.
     */
    public fun cancel(agentId: String, timerId: String): Boolean

    /**
     * Cancels and removes every timer for [agentId], returning the removed timer IDs. Safe to call
     * when deleting an agent.
     */
    public fun cancelAll(agentId: String): List<String>

    /**
     * Records a due firing for [timerId] owned by [agentId] at [nowMillis]: each occurrence fires
     * once, however often the OS delivers it, within the rolling 24-hour wake budget.
     *
     * Pass [dueAtMillis] from the alarm payload for one-shot and exact recurring alarms, or `null`
     * for flexible periodic `Work` deliveries.
     */
    public fun recordFire(
        agentId: String,
        timerId: String,
        dueAtMillis: Long?,
        nowMillis: Long,
    ): FireTimerOutcome

    /**
     * Updates failure tracking for [timerId] after a timer-triggered run settles: a [succeeded]
     * run resets [AgentTimer.consecutiveFailures] to `0`; a failed run increments it and
     * auto-pauses the timer at [TimerLimits.MAX_CONSECUTIVE_FAILURES].
     *
     * Returns the updated [AgentTimer], or `null` if [timerId] is no longer present (for example a
     * completed one-shot or a cancelled timer).
     */
    public fun recordRunOutcome(
        agentId: String,
        timerId: String,
        succeeded: Boolean,
    ): AgentTimer?

    /**
     * Starts [timerId] of [agentId] again after it paused itself, with a clean failure count: once
     * what made it fail is fixed, nobody has to set it up a second time. A repeating timer keeps its
     * place in the day and goes on from its next time after [nowMillis]; a one-shot whose time has
     * passed runs [TimerLimits.MIN_ONE_SHOT_DELAY_MINUTES] minute from then.
     *
     * Returns the timer, unchanged when it wasn't paused, or `null` when there is no such timer.
     *
     * @throws ToolArgumentException when there's no room for another active timer: the same limits
     *   and daily budget as [create].
     */
    public fun resume(agentId: String, timerId: String, nowMillis: Long): AgentTimer?

    /**
     * Subscribes [listener] to durable [TimerStoreChange] mutations (invoked outside store locks).
     * Returns an idempotent unsubscribe handle.
     */
    public fun addListener(listener: (TimerStoreChange) -> Unit): () -> Unit
}

/**
 * Atomic file-backed [TimerStore] persisting each agent's timers in `AgentHome/timers.json` under
 * [directory] (`RAVEN-R6.md` §4).
 *
 * Scoped to [AgentDirectory] so both the per-agent limit ([TimerLimits.MAX_TIMERS_PER_AGENT]) and
 * the cross-agent app-wide limit ([TimerLimits.MAX_TIMERS_APP_WIDE]) are enforced atomically under
 * a per-directory monitor lock. Every write uses synced temp-file + atomic rename
 * ([writeAtomically]), leaving no partial files or leftover `.tmp` files on crash.
 */
public class FileTimerStore(
    /** Directory locating every agent's home (`AgentHome/timers.json`). */
    public val directory: AgentDirectory,
    /** Clock used by default overload helpers and timestamp fallbacks. */
    public val clock: AgentClock = SystemAgentClock,
) : TimerStore {

    private val lock: Any = lockFor(directory.root)
    private val listeners = CopyOnWriteArrayList<(TimerStoreChange) -> Unit>()

    override fun list(agentId: String): List<AgentTimer> =
        synchronized(lock) {
            readStateLocked(agentId).timers.sortedWith(TIMER_ORDER)
        }

    override fun listAll(): List<AgentTimer> =
        synchronized(lock) {
            val out = ArrayList<AgentTimer>()
            for (agentId in knownAgentIdsLocked()) {
                out += readStateLocked(agentId).timers
            }
            out.sortedWith(TIMER_ORDER)
        }

    override fun find(agentId: String, timerId: String): AgentTimer? =
        synchronized(lock) {
            readStateLocked(agentId).timers.firstOrNull { it.id == timerId }
        }

    override fun activeCount(agentId: String): Int =
        synchronized(lock) {
            readStateLocked(agentId).timers.count { it.status == TimerStatus.Active }
        }

    override fun totalActiveCount(): Int =
        synchronized(lock) {
            totalActiveCountLocked()
        }

    override fun recentWakeCount(agentId: String, nowMillis: Long): Int =
        synchronized(lock) {
            val cutoff = nowMillis - TimerLimits.ROLLING_WINDOW_MILLIS
            readStateLocked(agentId).wakeTimestamps.count { it > cutoff && it <= nowMillis }
        }

    override fun create(
        agentId: String,
        label: String,
        prompt: String,
        schedule: TimerSchedule,
        exact: Boolean,
        provenance: Provenance,
        idempotencyKey: String?,
        nowMillis: Long,
    ): CreateTimerResult {
        val cleanLabel = label.trim()
        val cleanPrompt = prompt.trim()
        requireArgument(cleanLabel.isNotEmpty()) { "Timer label must not be blank." }
        requireArgument(cleanPrompt.isNotEmpty()) { "Timer prompt must not be blank." }

        val created: CreateTimerResult
        var changeToEmit: TimerStoreChange? = null
        synchronized(lock) {
            val state = readStateLocked(agentId)

            // 1. Keyed idempotency FIRST so crash-replayed set_timer returns the existing timer
            //    even if the original creation filled the per-agent, app-wide, or daily budget cap.
            if (!idempotencyKey.isNullOrBlank()) {
                val liveExisting = state.timers.firstOrNull { it.idempotencyKey == idempotencyKey }
                if (liveExisting != null) {
                    return CreateTimerResult(timer = liveExisting, deduplicated = true)
                }
                val recorded = state.idempotencyRecords.firstOrNull { it.key == idempotencyKey }
                if (recorded != null) {
                    return CreateTimerResult(timer = recorded.toTimer(agentId), deduplicated = true)
                }
            }

            // 2. Validate minimum timing constraints.
            when (schedule) {
                is TimerSchedule.OneShot -> {
                    requireArgument(schedule.atMillis >= nowMillis + TimerLimits.MIN_ONE_SHOT_DELAY_MILLIS) {
                        "One-shot timers must be scheduled at least " +
                            "${TimerLimits.MIN_ONE_SHOT_DELAY_MINUTES} minute in the future."
                    }
                }
                is TimerSchedule.Recurring -> {
                    requireArgument(schedule.nextAtMillis >= nowMillis + TimerLimits.MIN_ONE_SHOT_DELAY_MILLIS) {
                        "Timer start time must be at least " +
                            "${TimerLimits.MIN_ONE_SHOT_DELAY_MINUTES} minute in the future."
                    }
                }
            }

            // 3. Enforce the active timer limits and the rolling 24-hour wake budget.
            val prunedWakes = pruneWakes(state.wakeTimestamps, nowMillis)
            requireRoomLocked(state, prunedWakes, schedule, nowMillis)

            // 4. Allocate ID and persist atomically.
            val id = "tmr_${state.nextId}"
            val timer =
                AgentTimer(
                    id = id,
                    agentId = agentId,
                    label = cleanLabel,
                    prompt = cleanPrompt,
                    schedule = schedule,
                    exact = exact,
                    provenance = provenance,
                    status = TimerStatus.Active,
                    createdAtMillis = nowMillis,
                    idempotencyKey = idempotencyKey?.takeIf { it.isNotBlank() },
                )
            val updatedTimers = state.timers + timer
            val updatedRecords =
                if (!idempotencyKey.isNullOrBlank()) {
                    (state.idempotencyRecords + IdempotencyRecord.from(idempotencyKey, timer))
                        .takeLast(MAX_IDEMPOTENCY_RECORDS)
                } else {
                    state.idempotencyRecords
                }
            writeStateLocked(
                agentId,
                state.copy(
                    nextId = state.nextId + 1L,
                    timers = updatedTimers,
                    wakeTimestamps = prunedWakes,
                    idempotencyRecords = updatedRecords,
                ),
            )
            created = CreateTimerResult(timer = timer, deduplicated = false)
            changeToEmit = TimerStoreChange.Upserted(agentId, timer)
        }
        changeToEmit?.let(::notifyListeners)
        return created
    }

    /**
     * Refuses one more active timer on [schedule] past the per-agent (16) and app-wide (64) limits,
     * or past what is left of the rolling 24-hour wake budget (`RAVEN-R6.md` §4).
     */
    private fun requireRoomLocked(
        state: PersistedTimerState,
        recentWakes: List<Long>,
        schedule: TimerSchedule,
        nowMillis: Long,
    ) {
        val agentActive = state.timers.count { it.status == TimerStatus.Active }
        requireArgument(agentActive < TimerLimits.MAX_TIMERS_PER_AGENT) {
            "This agent already has $agentActive active timers " +
                "(maximum ${TimerLimits.MAX_TIMERS_PER_AGENT} per agent). Cancel an existing timer first."
        }
        val appActive = totalActiveCountLocked()
        requireArgument(appActive < TimerLimits.MAX_TIMERS_APP_WIDE) {
            "App-wide limit of ${TimerLimits.MAX_TIMERS_APP_WIDE} active timers reached. " +
                "Cancel an existing timer first."
        }
        validateUpfrontBudget(
            existingTimers = state.timers,
            recentWakeTimestamps = recentWakes,
            candidate = schedule,
            nowMillis = nowMillis,
        )
    }

    override fun resume(agentId: String, timerId: String, nowMillis: Long): AgentTimer? {
        val resumed: AgentTimer
        synchronized(lock) {
            val state = readStateLocked(agentId)
            val index = state.timers.indexOfFirst { it.id == timerId }
            if (index < 0) return null
            val current = state.timers[index]
            if (current.status == TimerStatus.Active) return current
            val schedule =
                when (val paused = current.schedule) {
                    is TimerSchedule.OneShot ->
                        TimerSchedule.OneShot(
                            maxOf(paused.atMillis, nowMillis + TimerLimits.MIN_ONE_SHOT_DELAY_MILLIS)
                        )
                    is TimerSchedule.Recurring ->
                        if (paused.nextAtMillis > nowMillis) {
                            paused
                        } else {
                            paused.copy(
                                nextAtMillis =
                                    TimerBudget.advanceNextAtPast(
                                        paused.nextAtMillis,
                                        paused.everyMinutes * 60_000L,
                                        nowMillis,
                                    )
                            )
                        }
                }
            val wakes = pruneWakes(state.wakeTimestamps, nowMillis)
            requireRoomLocked(state, wakes, schedule, nowMillis)
            resumed =
                current.copy(
                    schedule = schedule,
                    status = TimerStatus.Active,
                    consecutiveFailures = 0,
                    pauseReason = null,
                )
            writeStateLocked(
                agentId,
                state.copy(
                    timers = state.timers.toMutableList().also { it[index] = resumed },
                    wakeTimestamps = wakes,
                ),
            )
        }
        notifyListeners(TimerStoreChange.Upserted(agentId, resumed))
        return resumed
    }

    override fun cancel(agentId: String, timerId: String): Boolean {
        val removed: Boolean
        synchronized(lock) {
            val state = readStateLocked(agentId)
            val filtered = state.timers.filterNot { it.id == timerId }
            if (filtered.size == state.timers.size) return false
            writeStateLocked(agentId, state.copy(timers = filtered))
            removed = true
        }
        if (removed) {
            notifyListeners(TimerStoreChange.Removed(agentId, timerId))
        }
        return removed
    }

    override fun cancelAll(agentId: String): List<String> {
        val removedIds: List<String>
        synchronized(lock) {
            val state = readStateLocked(agentId)
            if (state.timers.isEmpty()) return emptyList()
            removedIds = state.timers.map { it.id }
            writeStateLocked(agentId, state.copy(timers = emptyList()))
        }
        notifyListeners(TimerStoreChange.ClearedAgent(agentId, removedIds))
        return removedIds
    }

    override fun recordFire(
        agentId: String,
        timerId: String,
        dueAtMillis: Long?,
        nowMillis: Long,
    ): FireTimerOutcome =
        synchronized(lock) {
            val state = readStateLocked(agentId)
            val index = state.timers.indexOfFirst { it.id == timerId }
            if (index < 0) return@synchronized FireTimerOutcome.DuplicateOrInactive
            val timer = state.timers[index]
            if (timer.status != TimerStatus.Active) {
                return@synchronized FireTimerOutcome.DuplicateOrInactive
            }

            val prunedWakes = pruneWakes(state.wakeTimestamps, nowMillis)
            val effectiveDueAt: Long =
                when (val sched = timer.schedule) {
                    is TimerSchedule.OneShot -> dueAtMillis ?: sched.atMillis
                    is TimerSchedule.Recurring -> {
                        val intervalMs = sched.everyMinutes * 60_000L
                        if (dueAtMillis != null) {
                            // Already advanced past this exact occurrence on an earlier delivery.
                            if (dueAtMillis < sched.nextAtMillis) {
                                return@synchronized FireTimerOutcome.DuplicateOrInactive
                            }
                            dueAtMillis
                        } else if (nowMillis >= sched.nextAtMillis) {
                            val nextAfter =
                                TimerBudget.advanceNextAtPast(sched.nextAtMillis, intervalMs, nowMillis)
                            nextAfter - intervalMs
                        } else {
                            // Flexible periodic Work fired before nextAtMillis. JobScheduler may run
                            // a periodic job anywhere in its window (the first one right after it's
                            // enqueued), so a run counts for the coming occurrence only within half
                            // an interval of it; earlier runs would fire a timer before it's due.
                            if (sched.nextAtMillis - nowMillis > intervalMs / 2L) {
                                return@synchronized FireTimerOutcome.DuplicateOrInactive
                            }
                            sched.nextAtMillis
                        }
                    }
                }

            // A delivery for an occurrence that already fired never gets here: a fired one-shot is
            // gone, an exact timer's nextAt has moved past it, and a flexible run within half an
            // interval of the last firing was dropped above.

            // Enforce rolling 24-hour wake budget.
            if (prunedWakes.size >= TimerLimits.MAX_WAKES_PER_DAY) {
                val oldest = prunedWakes.min()
                val retryAfter =
                    (oldest + TimerLimits.ROLLING_WINDOW_MILLIS - nowMillis).coerceAtLeast(1_000L)
                val advancedRecurring =
                    when (val sched = timer.schedule) {
                        is TimerSchedule.OneShot -> null
                        is TimerSchedule.Recurring -> {
                            val intervalMs = sched.everyMinutes * 60_000L
                            val base =
                                if (dueAtMillis != null) maxOf(dueAtMillis, sched.nextAtMillis)
                                else sched.nextAtMillis
                            val nextAt = TimerBudget.advanceNextAtPast(base, intervalMs, nowMillis)
                            timer.copy(schedule = sched.copy(nextAtMillis = nextAt))
                        }
                    }
                if (advancedRecurring != null) {
                    val updatedTimers = state.timers.toMutableList().also { it[index] = advancedRecurring }
                    writeStateLocked(
                        agentId,
                        state.copy(timers = updatedTimers, wakeTimestamps = prunedWakes),
                    )
                }
                return@synchronized FireTimerOutcome.BudgetExhausted(
                    timer = timer,
                    rescheduled = advancedRecurring,
                    retryAfterMillis = retryAfter,
                )
            }

            val updatedWakes = prunedWakes + nowMillis

            val rescheduled: AgentTimer?
            val updatedTimers: List<AgentTimer> =
                when (val sched = timer.schedule) {
                    is TimerSchedule.OneShot -> {
                        rescheduled = null
                        state.timers.filterNot { it.id == timerId }
                    }
                    is TimerSchedule.Recurring -> {
                        val intervalMs = sched.everyMinutes * 60_000L
                        val base =
                            if (dueAtMillis != null) maxOf(dueAtMillis, sched.nextAtMillis)
                            else sched.nextAtMillis
                        val nextAt = TimerBudget.advanceNextAtPast(base, intervalMs, nowMillis)
                        val updated =
                            timer.copy(
                                schedule = sched.copy(nextAtMillis = nextAt),
                                lastFiredAtMillis = nowMillis,
                            )
                        rescheduled = updated
                        state.timers.toMutableList().also { it[index] = updated }
                    }
                }

            writeStateLocked(
                agentId,
                state.copy(
                    timers = updatedTimers,
                    wakeTimestamps = updatedWakes,
                ),
            )
            FireTimerOutcome.Fired(
                timer = timer,
                dueAtMillis = effectiveDueAt,
                rescheduled = rescheduled,
            )
        }

    override fun recordRunOutcome(
        agentId: String,
        timerId: String,
        succeeded: Boolean,
    ): AgentTimer? {
        var result: AgentTimer? = null
        var pausedChange: TimerStoreChange? = null
        synchronized(lock) {
            val state = readStateLocked(agentId)
            val index = state.timers.indexOfFirst { it.id == timerId }
            if (index < 0) return null
            val current = state.timers[index]
            val updated =
                if (succeeded) {
                    if (current.consecutiveFailures == 0) {
                        return current
                    }
                    current.copy(consecutiveFailures = 0)
                } else {
                    val failures = current.consecutiveFailures + 1
                    if (failures >= TimerLimits.MAX_CONSECUTIVE_FAILURES) {
                        current.copy(
                            status = TimerStatus.Paused,
                            consecutiveFailures = failures,
                            pauseReason =
                                "Auto-paused after $failures consecutive failed runs",
                        )
                    } else {
                        current.copy(consecutiveFailures = failures)
                    }
                }
            val updatedTimers = state.timers.toMutableList().also { it[index] = updated }
            writeStateLocked(agentId, state.copy(timers = updatedTimers))
            result = updated
            if (updated.status == TimerStatus.Paused && current.status != TimerStatus.Paused) {
                pausedChange = TimerStoreChange.Upserted(agentId, updated)
            }
        }
        pausedChange?.let(::notifyListeners)
        return result
    }

    override fun addListener(listener: (TimerStoreChange) -> Unit): () -> Unit {
        listeners += listener
        return { listeners.remove(listener) }
    }

    private fun notifyListeners(change: TimerStoreChange) {
        for (listener in listeners) {
            listener(change)
        }
    }

    private fun validateUpfrontBudget(
        existingTimers: List<AgentTimer>,
        recentWakeTimestamps: List<Long>,
        candidate: TimerSchedule,
        nowMillis: Long,
    ) {
        var existingRecurring = 0
        val existingOneShotTimes = ArrayList<Long>()
        for (timer in existingTimers) {
            if (timer.status != TimerStatus.Active) continue
            when (val sched = timer.schedule) {
                is TimerSchedule.Recurring -> existingRecurring += TimerBudget.wakesPerDay(sched.everyMinutes)
                is TimerSchedule.OneShot -> existingOneShotTimes += sched.atMillis
            }
        }
        val existingOneShotPeak = TimerBudget.maxOneShotsInRollingDay(existingOneShotTimes)
        val remaining =
            (TimerLimits.MAX_WAKES_PER_DAY - existingRecurring - existingOneShotPeak)
                .coerceAtLeast(0)

        when (candidate) {
            is TimerSchedule.Recurring -> {
                val needed = TimerBudget.wakesPerDay(candidate.everyMinutes)
                if (needed > remaining) {
                    val shortest = TimerBudget.shortestAllowedIntervalMinutes(remaining)
                    val guidance =
                        if (shortest != null) {
                            "Remaining daily wakes: $remaining; shortest allowed interval: $shortest minutes."
                        } else {
                            "Remaining daily wakes: 0; cancel an existing timer before adding another."
                        }
                    throw ToolArgumentException(
                        "Cannot schedule recurring timer every ${candidate.everyMinutes} minutes " +
                            "($needed wakes per 24h): exceeds the ${TimerLimits.MAX_WAKES_PER_DAY} " +
                            "wakes per 24h budget. $guidance"
                    )
                }
            }
            is TimerSchedule.OneShot -> {
                val newOneShotPeak =
                    TimerBudget.maxOneShotsInRollingDay(existingOneShotTimes + candidate.atMillis)
                if (existingRecurring + newOneShotPeak > TimerLimits.MAX_WAKES_PER_DAY) {
                    val shortest = TimerBudget.shortestAllowedIntervalMinutes(remaining)
                    val guidance =
                        if (shortest != null) {
                            "Remaining daily wakes: $remaining; shortest allowed interval: $shortest minutes."
                        } else {
                            "Remaining daily wakes: 0; cancel an existing timer or choose a later 24h window."
                        }
                    throw ToolArgumentException(
                        "Cannot schedule one-shot timer: exceeds the ${TimerLimits.MAX_WAKES_PER_DAY} " +
                            "wakes per 24h budget. $guidance"
                    )
                }
                val windowCutoff = candidate.atMillis - TimerLimits.ROLLING_WINDOW_MILLIS
                val pastInWindow = recentWakeTimestamps.count { it > windowCutoff && it <= nowMillis }
                if (pastInWindow >= TimerLimits.MAX_WAKES_PER_DAY) {
                    throw ToolArgumentException(
                        "Cannot schedule one-shot timer: this agent has already used " +
                            "$pastInWindow/${TimerLimits.MAX_WAKES_PER_DAY} wakes in that rolling 24h window. " +
                            "Remaining daily wakes: 0; schedule it later."
                    )
                }
            }
        }
    }

    private fun pruneWakes(wakes: List<Long>, nowMillis: Long): List<Long> {
        val cutoff = nowMillis - TimerLimits.ROLLING_WINDOW_MILLIS
        return wakes.filter { it > cutoff && it <= nowMillis }
    }

    private fun knownAgentIdsLocked(): List<String> {
        val dir = directory.agentsDir
        val children = dir.listFiles() ?: return emptyList()
        return children
            .asSequence()
            .filter { it.isDirectory && AgentDirectory.isValidId(it.name) }
            .map { it.name }
            .filter { File(directory.home(it).root, "timers.json").isFile }
            .sorted()
            .toList()
    }

    private fun totalActiveCountLocked(): Int {
        var total = 0
        for (agentId in knownAgentIdsLocked()) {
            total += readStateLocked(agentId).timers.count { it.status == TimerStatus.Active }
        }
        return total
    }

    private fun timersFileFor(agentId: String): File = directory.home(agentId).timersFile

    private fun readStateLocked(agentId: String): PersistedTimerState {
        val file = timersFileFor(agentId)
        val raw = file.readTextOrEmpty().trim()
        if (raw.isEmpty()) return PersistedTimerState()
        return decodeState(raw, agentId)
    }

    private fun writeStateLocked(agentId: String, state: PersistedTimerState) {
        val file = timersFileFor(agentId)
        writeAtomically(file, encodeState(state))
    }

    private data class IdempotencyRecord(
        val key: String,
        val timerId: String,
        val label: String,
        val prompt: String,
        val schedule: TimerSchedule,
        val exact: Boolean,
        val provenance: Provenance,
        val createdAtMillis: Long,
    ) {
        fun toTimer(agentId: String): AgentTimer =
            AgentTimer(
                id = timerId,
                agentId = agentId,
                label = label,
                prompt = prompt,
                schedule = schedule,
                exact = exact,
                provenance = provenance,
                status = TimerStatus.Active,
                createdAtMillis = createdAtMillis,
                idempotencyKey = key,
            )

        companion object {
            fun from(key: String, timer: AgentTimer): IdempotencyRecord =
                IdempotencyRecord(
                    key = key,
                    timerId = timer.id,
                    label = timer.label,
                    prompt = timer.prompt,
                    schedule = timer.schedule,
                    exact = timer.exact,
                    provenance = timer.provenance,
                    createdAtMillis = timer.createdAtMillis,
                )
        }
    }

    private data class PersistedTimerState(
        val nextId: Long = 1L,
        val timers: List<AgentTimer> = emptyList(),
        val wakeTimestamps: List<Long> = emptyList(),
        val idempotencyRecords: List<IdempotencyRecord> = emptyList(),
    )

    private companion object {
        private const val FORMAT_VERSION = 1L
        private const val MAX_IDEMPOTENCY_RECORDS = 64

        private val LOCKS = ConcurrentHashMap<String, Any>()

        private fun lockFor(root: File): Any = LOCKS.computeIfAbsent(root.canonicalPath) { Any() }

        private val TIMER_ORDER: Comparator<AgentTimer> =
            compareBy<AgentTimer>({ it.status != TimerStatus.Active }, { it.schedule.nextAtMillis }, { it.id })

        private fun numOrNull(value: Long?): JsonValue =
            if (value == null) JsonValue.Null else num(value)

        private fun JsonValue.Obj.optLong(key: String): Long? =
            when (val v = fields[key]) {
                null, JsonValue.Null -> null
                is JsonValue.Number ->
                    v.asLongOrNull() ?: throw IllegalStateException("Field '$key' is not long")
                else -> throw IllegalStateException("Field '$key' is not long/null")
            }

        private fun encodeTimer(t: AgentTimer): JsonValue.Obj =
            when (val sched = t.schedule) {
                is TimerSchedule.OneShot ->
                    obj(
                        "id" to str(t.id),
                        "agentId" to str(t.agentId),
                        "label" to str(t.label),
                        "prompt" to str(t.prompt),
                        "kind" to str("one_shot"),
                        "nextAtMillis" to num(sched.atMillis),
                        "exact" to bool(t.exact),
                        "provenance" to str(t.provenance.name),
                        "status" to str(t.status.name),
                        "createdAtMillis" to num(t.createdAtMillis),
                        "lastFiredAtMillis" to numOrNull(t.lastFiredAtMillis),
                        "consecutiveFailures" to num(t.consecutiveFailures.toLong()),
                        "pauseReason" to strOrNull(t.pauseReason),
                        "idempotencyKey" to strOrNull(t.idempotencyKey),
                    )
                is TimerSchedule.Recurring ->
                    obj(
                        "id" to str(t.id),
                        "agentId" to str(t.agentId),
                        "label" to str(t.label),
                        "prompt" to str(t.prompt),
                        "kind" to str("recurring"),
                        "everyMinutes" to num(sched.everyMinutes.toLong()),
                        "nextAtMillis" to num(sched.nextAtMillis),
                        "exact" to bool(t.exact),
                        "provenance" to str(t.provenance.name),
                        "status" to str(t.status.name),
                        "createdAtMillis" to num(t.createdAtMillis),
                        "lastFiredAtMillis" to numOrNull(t.lastFiredAtMillis),
                        "consecutiveFailures" to num(t.consecutiveFailures.toLong()),
                        "pauseReason" to strOrNull(t.pauseReason),
                        "idempotencyKey" to strOrNull(t.idempotencyKey),
                    )
            }

        private fun decodeTimer(o: JsonValue.Obj, fallbackAgentId: String): AgentTimer {
            val nextAt = o.reqLong("nextAtMillis")
            val schedule =
                when (val kind = o.reqString("kind")) {
                    "one_shot" -> TimerSchedule.OneShot(nextAt)
                    "recurring" ->
                        TimerSchedule.Recurring(
                            everyMinutes = o.reqLong("everyMinutes").toInt(),
                            nextAtMillis = nextAt,
                        )
                    else -> throw IllegalStateException("Unknown timer kind: '$kind'")
                }
            return AgentTimer(
                id = o.reqString("id"),
                agentId = o.optString("agentId") ?: fallbackAgentId,
                label = o.reqString("label"),
                prompt = o.reqString("prompt"),
                schedule = schedule,
                exact = o.optBool("exact") ?: false,
                provenance =
                    o.optString("provenance")?.let(Provenance::valueOf) ?: Provenance.Untrusted,
                status = o.optString("status")?.let(TimerStatus::valueOf) ?: TimerStatus.Active,
                createdAtMillis = o.reqLong("createdAtMillis"),
                lastFiredAtMillis = o.optLong("lastFiredAtMillis"),
                consecutiveFailures = (o.optLong("consecutiveFailures") ?: 0L).toInt(),
                pauseReason = o.optString("pauseReason"),
                idempotencyKey = o.optString("idempotencyKey"),
            )
        }

        private fun encodeRecord(r: IdempotencyRecord): JsonValue.Obj =
            when (val sched = r.schedule) {
                is TimerSchedule.OneShot ->
                    obj(
                        "key" to str(r.key),
                        "timerId" to str(r.timerId),
                        "label" to str(r.label),
                        "prompt" to str(r.prompt),
                        "kind" to str("one_shot"),
                        "nextAtMillis" to num(sched.atMillis),
                        "exact" to bool(r.exact),
                        "provenance" to str(r.provenance.name),
                        "createdAtMillis" to num(r.createdAtMillis),
                    )
                is TimerSchedule.Recurring ->
                    obj(
                        "key" to str(r.key),
                        "timerId" to str(r.timerId),
                        "label" to str(r.label),
                        "prompt" to str(r.prompt),
                        "kind" to str("recurring"),
                        "everyMinutes" to num(sched.everyMinutes.toLong()),
                        "nextAtMillis" to num(sched.nextAtMillis),
                        "exact" to bool(r.exact),
                        "provenance" to str(r.provenance.name),
                        "createdAtMillis" to num(r.createdAtMillis),
                    )
            }

        private fun decodeRecord(o: JsonValue.Obj): IdempotencyRecord {
            val nextAt = o.reqLong("nextAtMillis")
            val schedule =
                when (val kind = o.reqString("kind")) {
                    "one_shot" -> TimerSchedule.OneShot(nextAt)
                    "recurring" ->
                        TimerSchedule.Recurring(
                            everyMinutes = o.reqLong("everyMinutes").toInt(),
                            nextAtMillis = nextAt,
                        )
                    else -> throw IllegalStateException("Unknown idempotency record kind: '$kind'")
                }
            return IdempotencyRecord(
                key = o.reqString("key"),
                timerId = o.reqString("timerId"),
                label = o.reqString("label"),
                prompt = o.reqString("prompt"),
                schedule = schedule,
                exact = o.reqBool("exact"),
                provenance = Provenance.valueOf(o.reqString("provenance")),
                createdAtMillis = o.reqLong("createdAtMillis"),
            )
        }

        private fun encodeState(state: PersistedTimerState): String =
            obj(
                "version" to num(FORMAT_VERSION),
                "nextId" to num(state.nextId),
                "timers" to arr(state.timers.map(::encodeTimer)),
                "wakeTimestamps" to arr(state.wakeTimestamps.map(::num)),
                "idempotencyRecords" to arr(state.idempotencyRecords.map(::encodeRecord)),
            ).toJsonString()

        private fun decodeState(raw: String, agentId: String): PersistedTimerState {
            val root = parseObject(raw)
            val version = root.optLong("version") ?: FORMAT_VERSION
            check(version == FORMAT_VERSION) { "Unsupported timers.json version: $version" }
            val nextId = root.optLong("nextId") ?: 1L
            val timers =
                root.reqArray("timers").map { elem ->
                    val o =
                        elem as? JsonValue.Obj
                            ?: throw IllegalStateException("Expected timer object in timers.json")
                    decodeTimer(o, agentId)
                }
            val wakes =
                (root.fields["wakeTimestamps"] as? JsonValue.Arr)?.elements?.map { elem ->
                    (elem as? JsonValue.Number)?.asLongOrNull()
                        ?: throw IllegalStateException("Expected long in wakeTimestamps")
                } ?: emptyList()
            val records =
                (root.fields["idempotencyRecords"] as? JsonValue.Arr)?.elements?.map { elem ->
                    val o =
                        elem as? JsonValue.Obj
                            ?: throw IllegalStateException("Expected object in idempotencyRecords")
                    decodeRecord(o)
                } ?: emptyList()
            return PersistedTimerState(
                nextId = nextId,
                timers = timers,
                wakeTimestamps = wakes,
                idempotencyRecords = records,
            )
        }
    }
}
