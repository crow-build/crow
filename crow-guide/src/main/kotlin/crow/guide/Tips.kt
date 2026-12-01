package crow.guide

import crow.signals.Context
import crow.signals.contextOf
import crow.signals.signal
import crow.signals.untrack
import crow.ui.UiClock
import kotlin.time.Duration

/**
 * Typed identifier for a user or app event tracked by [TipCenter] (for example, `val searched =
 * TipEvent("searched")`).
 *
 * @param id Stable persisted key for this event.
 */
public class TipEvent(public val id: String) {
    init {
        require(id.isNotBlank()) { "TipEvent id must not be blank" }
    }

    override fun equals(other: Any?): Boolean = other is TipEvent && other.id == id

    override fun hashCode(): Int = id.hashCode()

    override fun toString(): String = "TipEvent($id)"
}

/**
 * Read-only view of recorded occurrences of a [TipEvent], evaluated inside a [TipRule.EventRule].
 *
 * @param timestamps Epoch-millisecond timestamps of every recorded occurrence (oldest first).
 * @param nowMs Current wall-clock timestamp in epoch milliseconds.
 */
public class EventWindow
internal constructor(
    private val timestamps: List<Long>,
    private val nowMs: Long,
) {
    /** Total number of times this event has been recorded. */
    public val count: Int
        get() = timestamps.size

    /** Timestamp of the most recent occurrence in epoch milliseconds, or `0L` if never recorded. */
    public val lastAtMs: Long
        get() = timestamps.lastOrNull() ?: 0L

    /** Number of occurrences recorded within the trailing [window] ending at `nowMs`. */
    public fun countWithin(window: Duration): Int {
        val cutoff = nowMs - window.inWholeMilliseconds
        var n = 0
        for (i in timestamps.indices.reversed()) {
            if (timestamps[i] >= cutoff) n++ else break
        }
        return n
    }
}

/**
 * Declarative eligibility condition for a [Tip] or [Tour] (TipKit-style rules, GUIDES.md §3 & §8).
 */
public sealed class TipRule {
    /**
     * Satisfied when recorded occurrences of `event` match `predicate`.
     *
     * @param event Tracked [TipEvent] to inspect.
     * @param predicate Condition evaluated against the event's [EventWindow].
     */
    public class EventRule(
        public val event: TipEvent,
        public val predicate: EventWindow.() -> Boolean,
    ) : TipRule()

    /**
     * Reactive parameter rule (TipKit `Parameter` equivalent): reads any Crow signal or derived
     * inside `predicate`, automatically re-evaluating tip eligibility when those signals change.
     *
     * @param predicate Tracked predicate that must return `true` for the tip to be eligible.
     */
    public class StateRule(public val predicate: () -> Boolean) : TipRule()

    /**
     * Caps the number of times a tip may be displayed across sessions.
     *
     * @param max Maximum allowed displays (must be `>= 1`).
     */
    public class MaxDisplays(public val max: Int) : TipRule() {
        init {
            require(max >= 1) { "maxDisplays must be >= 1, was $max" }
        }
    }

    /**
     * Delays display until at least `delay` has elapsed since app install (when `sinceInstall` is
     * `true`) or since the tip's previous display (when `sinceInstall` is `false`).
     *
     * @param delay Minimum elapsed duration required.
     * @param sinceInstall `true` to measure from first install; `false` to measure from last
     *   display.
     */
    public class NotBefore(
        public val delay: Duration,
        public val sinceInstall: Boolean = true,
    ) : TipRule()
}

/** DSL builder for declaring a [Tip]'s or [Tour]'s list of [TipRule]s. */
public class TipRuleBuilder internal constructor() {
    private val list = ArrayList<TipRule>()

    /** Requires recorded occurrences of [event] to satisfy [predicate]. */
    public fun event(event: TipEvent, predicate: EventWindow.() -> Boolean) {
        list += TipRule.EventRule(event, predicate)
    }

    /** Requires reactive [predicate] (reading any Crow signal/derived) to return `true`. */
    public fun state(predicate: () -> Boolean) {
        list += TipRule.StateRule(predicate)
    }

    /** Caps how many times the tip can be shown across all sessions. */
    public fun maxDisplays(count: Int) {
        list += TipRule.MaxDisplays(count)
    }

    /** Delays display until [delay] has passed since install (or since the tip's last display). */
    public fun notBefore(delay: Duration, sinceInstall: Boolean = true) {
        list += TipRule.NotBefore(delay, sinceInstall)
    }

    internal fun build(): List<TipRule> = list.toList()
}

/** Builds a list of [TipRule]s using [TipRuleBuilder]. */
public fun tipRules(block: TipRuleBuilder.() -> Unit): List<TipRule> =
    TipRuleBuilder().apply(block).build()

/**
 * Descriptor for a contextual tip evaluated by [TipCenter] (GUIDES.md §3 & §8).
 *
 * Subclass as an `object` (for example, `object FilterTip : Tip(id = "filter", priority = 10)`) or
 * instantiate directly. Higher `priority` tips win when multiple tips become eligible at the same
 * time.
 *
 * @param id Stable persisted identifier for display counts and invalidation.
 * @param priority Arbitration priority when multiple mounted tips are eligible simultaneously
 *   (higher wins; equal priority breaks ties by mount order).
 * @param rules Eligibility rules; all must pass for the tip to show.
 */
public open class Tip(
    public val id: String,
    public val priority: Int = 0,
    public open val rules: List<TipRule> = emptyList(),
) {
    init {
        require(id.isNotBlank()) { "Tip id must not be blank" }
    }

    override fun equals(other: Any?): Boolean = other is Tip && other.id == id

    override fun hashCode(): Int = id.hashCode()

    override fun toString(): String = "Tip($id)"
}

/** Global debug/test override mode on [TipCenter] (GUIDES.md §8). */
public enum class TipOverride {
    /** Evaluate rules, frequency limits, and invalidations normally. */
    None,

    /** Force every mounted tip eligible (ignores rules, limits, and prior invalidations). */
    ShowAll,

    /** Suppress every automatic tip (useful for clean screenshot/benchmark runs). */
    HideAll,
}

/**
 * Central reactive coordinator for [Tip] rules, event history, display frequency, priority
 * arbitration, gesture quiet-window gating, and [Tour] persistence (GUIDES.md §3 & §8).
 *
 * Preloads its [TipStore] synchronously in `init`, so [isEligible] and [shouldShow] reflect
 * persisted state on the very first frame with zero asynchronous pop-in. Provide a single instance
 * near the app root via [LocalTipCenter].
 *
 * **Threading:** Confined to the UI/graph thread.
 *
 * @param store Persistence backend (defaults to [InMemoryTipStore]; pass `FileTipStore` on
 *   Android).
 * @param clock Wall-clock epoch millisecond source (injectable for deterministic tests).
 * @param uptimeClock Monotonic uptime millisecond source for gesture quiet-window checks.
 * @param maxTipsPerSession Maximum automatic tips displayed per session (`Int.MAX_VALUE` for
 *   unlimited).
 * @param minIntervalMs Minimum elapsed milliseconds between displaying any two automatic tips.
 * @param quietWindowMs Minimum milliseconds of touch inactivity required before auto-showing a
 *   floating tip (prevents balloons popping up mid-tap or mid-scroll).
 * @param initialOverride Initial [TipOverride] mode (defaults to [TipOverride.None]).
 */
public class TipCenter(
    private val store: TipStore = InMemoryTipStore(),
    private val clock: () -> Long = { UiClock.epochMillis() },
    private val uptimeClock: () -> Long = { UiClock.uptimeMillis() },
    public val maxTipsPerSession: Int = 1,
    public val minIntervalMs: Long = 0L,
    public val quietWindowMs: Long = 600L,
    initialOverride: TipOverride = TipOverride.None,
) {
    private val version = signal(0)
    private val overrideSignal = signal(initialOverride)
    private val mountedTips = ArrayList<Tip>()
    private val mountedVersion = signal(0)

    private var installTimeMs: Long
    private val events = LinkedHashMap<String, ArrayList<Long>>()
    private val tips = LinkedHashMap<String, TipRecord>()
    private val tours = LinkedHashMap<String, TourRecord>()
    private var sessionDisplays: Int = 0
    private var lastAnyDisplayAtMs: Long = 0L

    init {
        val loaded = store.load()
        installTimeMs = if (loaded.installTimeMs > 0L) loaded.installTimeMs else clock()
        for ((k, v) in loaded.events) events[k] = ArrayList(v)
        tips.putAll(loaded.tips)
        tours.putAll(loaded.tours)
        if (loaded.installTimeMs <= 0L) persist()
    }

    /**
     * Global test/debug override mode. Reactive: toggling between [TipOverride.None],
     * [TipOverride.ShowAll], and [TipOverride.HideAll] immediately updates every [shouldShow]
     * observer.
     */
    public var overrideMode: TipOverride
        get() = overrideSignal.value
        set(value) {
            overrideSignal.value = value
        }

    /** Records an occurrence of [event] at the current `clock` timestamp and persists it. */
    public fun record(event: TipEvent) {
        events.getOrPut(event.id) { ArrayList() }.add(clock())
        persist()
        bump()
    }

    /**
     * Reactive count of recorded occurrences of [event] (optionally bounded to trailing [within]).
     */
    public fun eventCount(event: TipEvent, within: Duration? = null): Int {
        version.value
        val list = events[event.id] ?: return 0
        if (within == null) return list.size
        return EventWindow(list, clock()).countWithin(within)
    }

    /** Reactive read of [tip]'s persisted [TipRecord]. */
    public fun tipRecord(tip: Tip): TipRecord {
        version.value
        return tips[tip.id] ?: TipRecord()
    }

    /** Reactive read of [tourId]'s persisted [TourRecord]. */
    public fun tourRecord(tourId: String): TourRecord {
        version.value
        return tours[tourId] ?: TourRecord()
    }

    /**
     * Evaluates whether [tip] passes its rules, invalidation state, and session/interval budgets.
     *
     * Tracked against [TipCenter]'s event/record state, [overrideMode], and any Crow signals read
     * inside [TipRule.StateRule] predicates.
     */
    public fun isEligible(tip: Tip): Boolean {
        return when (overrideSignal.value) {
            TipOverride.ShowAll -> true
            TipOverride.HideAll -> false
            TipOverride.None -> {
                version.value
                val rec = tips[tip.id] ?: TipRecord()
                if (rec.invalidatedReason != null) return false
                if (sessionDisplays >= maxTipsPerSession) return false
                val now = clock()
                if (
                    minIntervalMs > 0L &&
                        lastAnyDisplayAtMs > 0L &&
                        now - lastAnyDisplayAtMs < minIntervalMs
                ) {
                    return false
                }
                evaluateRules(tip.rules, rec, now)
            }
        }
    }

    /**
     * Evaluates whether [tip] should be displayed right now: [isEligible] must be `true`, and among
     * all currently mounted tips registered with this center, [tip] must be the winner by highest
     * [Tip.priority] (tie-breaking by registration order).
     */
    public fun shouldShow(tip: Tip): Boolean {
        mountedVersion.value
        if (!isEligible(tip)) return false
        if (overrideSignal.value == TipOverride.ShowAll) return true
        // If no mounted slots registered yet (direct non-UI query), eligibility alone decides.
        if (mountedTips.isEmpty() || mountedTips.none { it.id == tip.id }) return true
        var winner: Tip? = null
        for (candidate in mountedTips) {
            if (!isEligible(candidate)) continue
            if (winner == null || candidate.priority > winner.priority) {
                winner = candidate
            }
        }
        return winner?.id == tip.id
    }

    /**
     * Evaluates whether a mounted UI slot ([InlineTip] / [TipBalloon]) should show or stay shown.
     *
     * When [alreadyShowing] is `false`, applies the full [shouldShow] check (rules, session quota,
     * interval, and priority arbitration). Once already visible, the slot's own [markDisplayed]
     * call does not immediately self-dismiss it; it stays shown until invalidated, hidden via
     * [TipOverride.HideAll], or a live [TipRule.StateRule] turns `false`.
     */
    internal fun evaluateSlot(tip: Tip, alreadyShowing: Boolean): Boolean {
        if (!alreadyShowing) return shouldShow(tip)
        return when (overrideSignal.value) {
            TipOverride.ShowAll -> true
            TipOverride.HideAll -> false
            TipOverride.None -> {
                version.value
                val rec = tips[tip.id] ?: TipRecord()
                if (rec.invalidatedReason != null) return false
                tip.rules.all { rule ->
                    when (rule) {
                        is TipRule.StateRule -> rule.predicate()
                        else -> true
                    }
                }
            }
        }
    }

    /**
     * Returns `true` when at least [quietWindowMs] have elapsed since [lastInteractionUptimeMs] (or
     * when [lastInteractionUptimeMs] is `0L`, meaning no touch has occurred yet).
     */
    public fun isQuiet(lastInteractionUptimeMs: Long): Boolean {
        if (quietWindowMs <= 0L || lastInteractionUptimeMs <= 0L) return true
        return uptimeClock() - lastInteractionUptimeMs >= quietWindowMs
    }

    /** Remaining quiet-window delay in milliseconds (`0L` if already quiet). */
    public fun remainingQuietMs(lastInteractionUptimeMs: Long): Long {
        if (quietWindowMs <= 0L || lastInteractionUptimeMs <= 0L) return 0L
        return (quietWindowMs - (uptimeClock() - lastInteractionUptimeMs)).coerceAtLeast(0L)
    }

    /**
     * Records that [tip] was displayed to the user, updating display count, session budget, and
     * storage.
     */
    public fun markDisplayed(tip: Tip) {
        val now = clock()
        val prev = tips[tip.id] ?: TipRecord()
        tips[tip.id] = prev.copy(displayCount = prev.displayCount + 1, lastDisplayedAtMs = now)
        sessionDisplays++
        lastAnyDisplayAtMs = now
        persist()
        bump()
    }

    /** Permanently retires [tip] with [reason] so it will no longer become eligible. */
    public fun invalidate(
        tip: Tip,
        reason: InvalidationReason = InvalidationReason.ActionPerformed,
    ) {
        val prev = tips[tip.id] ?: TipRecord()
        if (prev.invalidatedReason == reason) return
        tips[tip.id] = prev.copy(invalidatedReason = reason)
        persist()
        bump()
    }

    /** Evaluates a [Tour]'s eligibility rules (for [TourController.startIfNeeded]). */
    internal fun isTourEligible(tour: Tour): Boolean {
        if (overrideSignal.value == TipOverride.HideAll) return false
        version.value
        val rec = tours[tour.id] ?: TourRecord()
        if (rec.completed || rec.skipped) return false
        return evaluateRules(tour.rules, TipRecord(), clock())
    }

    /** Persists a [TourRecord] update. */
    internal fun updateTourRecord(tourId: String, transform: (TourRecord) -> TourRecord) {
        val prev = tours[tourId] ?: TourRecord()
        val next = transform(prev)
        if (next == prev) return
        tours[tourId] = next
        persist()
        bump()
    }

    /**
     * Clears all persisted events, tip records, tour records, and session budgets (for tests/QA).
     */
    public fun reset() {
        events.clear()
        tips.clear()
        tours.clear()
        sessionDisplays = 0
        lastAnyDisplayAtMs = 0L
        installTimeMs = clock()
        overrideSignal.value = TipOverride.None
        persist()
        bump()
    }

    /** Registers a mounted tip UI slot for priority arbitration; returns an unregister callback. */
    internal fun registerMounted(tip: Tip): () -> Unit {
        mountedTips += tip
        untrack { mountedVersion.value = mountedVersion.peek() + 1 }
        return {
            if (mountedTips.remove(tip)) {
                untrack { mountedVersion.value = mountedVersion.peek() + 1 }
            }
        }
    }

    private fun evaluateRules(rules: List<TipRule>, rec: TipRecord, nowMs: Long): Boolean {
        for (rule in rules) {
            val ok =
                when (rule) {
                    is TipRule.EventRule -> {
                        val list = events[rule.event.id] ?: emptyList()
                        EventWindow(list, nowMs).let(rule.predicate)
                    }
                    is TipRule.StateRule -> rule.predicate()
                    is TipRule.MaxDisplays -> rec.displayCount < rule.max
                    is TipRule.NotBefore -> {
                        val origin = if (rule.sinceInstall) installTimeMs else rec.lastDisplayedAtMs
                        origin == 0L || nowMs - origin >= rule.delay.inWholeMilliseconds
                    }
                }
            if (!ok) return false
        }
        return true
    }

    private fun persist() {
        val snapshot =
            TipSnapshot(
                installTimeMs = installTimeMs,
                events = events.mapValues { it.value.toList() },
                tips = HashMap(tips),
                tours = HashMap(tours),
            )
        store.save(snapshot)
    }

    private fun bump() {
        untrack { version.value = version.peek() + 1 }
    }
}

/**
 * Context providing the active [TipCenter] to [TipBalloon], [InlineTip], and [TourHost]. Defaults
 * to a shared in-memory instance; override at the app root with a `FileTipStore`-backed [TipCenter]
 * for persistent tips and tours.
 */
public val LocalTipCenter: Context<TipCenter> = contextOf(TipCenter())
