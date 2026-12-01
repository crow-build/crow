package crow.system

import crow.runtime.ProcessHost
import crow.signals.Disposable
import crow.signals.Read
import crow.signals.flush
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Snapshot of a pending alarm recorded in [FakeAlarms.pending] for test assertions.
 *
 * @param alarm The scheduled [Alarm] descriptor.
 * @param exact `true` when currently armed as an exact alarm; `false` when downgraded to inexact or
 *   scheduled for catch-up delivery as a missed alarm.
 * @param missed `true` when [Alarm.at] passed while the process was stopped or the device was
 *   rebooted and the alarm is queued for spread-out catch-up delivery with
 *   `AlarmScope.canStartForeground == false`.
 */
public data class ScheduledAlarm(
    public val alarm: Alarm,
    public val exact: Boolean,
    public val missed: Boolean = false,
)

/**
 * Deterministic test double for [Alarms] driven by the [ProcessHost]'s shared [TestSystemClock]
 * (`SYSTEM.md` "Testing").
 *
 * Attached automatically when [ProcessHost.alarms] is accessed on a non-Android [ProcessHost] (such
 * as `TestProcessHost`). Tests can:
 * - advance time with [advanceBy] (firing due alarms in chronological order and staying in step
 *   with other `crow-system` fakes on the same clock);
 * - flip exact-alarm permission with [setExactAllowed] and observe pending alarms downgrade or
 *   upgrade via [pending] and [exactAllowed];
 * - simulate process restarts ([restart]) and device reboots ([reboot]) that preserve the persisted
 *   alarm table, require handlers to be registered again, re-arm future alarms, and spread out
 *   missed alarms with `AlarmScope.canStartForeground == false`.
 *
 * @param process The non-Android [ProcessHost] owning this fake.
 * @param initialExactAllowed Initial value of [exactAllowed] (defaults to `true`).
 */
public class FakeAlarms
private constructor(
    private val process: ProcessHost,
    private val clock: TestSystemClock,
    initialExactAllowed: Boolean,
    initialEntries: List<FakeEntry>,
    initialNextGeneration: Long,
) : Alarms, AutoCloseable {
    /** Creates a [FakeAlarms] bound to [process] and its shared [TestSystemClock]. */
    public constructor(
        process: ProcessHost,
        initialExactAllowed: Boolean = true,
    ) : this(
        process = process,
        clock = process.systemClock,
        initialExactAllowed = initialExactAllowed,
        initialEntries = emptyList(),
        initialNextGeneration = 1L,
    )

    private class FakeEntry(
        val alarm: Alarm,
        val generation: Long,
        var exact: Boolean,
        var missed: Boolean,
        var scheduledTriggerAtMillis: Long,
        var clockHandle: Disposable? = null,
    )

    private val lock = Any()
    private val registry = HandlerRegistry<AlarmDeliveryInput, Unit>("alarm")
    /** Shared with `SpecialAccess.ExactAlarms` (SYSTEM.md §5). */
    private val exactSource: ExactAlarmsAllowedSource =
        process.exactAlarmsAllowedSource.also { it.set(initialExactAllowed) }
    private val entries = LinkedHashMap<String, FakeEntry>()
    private var nextGeneration: Long = initialNextGeneration

    @Volatile private var closed: Boolean = false

    init {
        for (entry in initialEntries) {
            entries[entry.alarm.name] = entry
        }
    }

    override val exactAllowed: Read<Boolean>
        get() = exactSource.allowed

    /**
     * Current pending alarms sorted by [Alarm.at] (then by name for deterministic tie-breaking).
     */
    public val pending: List<ScheduledAlarm>
        get() =
            synchronized(lock) {
                entries.values
                    .sortedWith(compareBy<FakeEntry>({ it.alarm.at }, { it.alarm.name }))
                    .map { ScheduledAlarm(alarm = it.alarm, exact = it.exact, missed = it.missed) }
            }

    override fun register(name: String, handler: suspend AlarmScope.(payload: String) -> Unit) {
        registry.register(name) { input ->
            val scope = AlarmScope(canStartForeground = input.canStartForeground)
            scope.handler(input.payload)
        }
    }

    override fun set(alarm: Alarm) {
        registry.checkRegisteredInDebug(process, alarm.handler, "alarms.set")
        synchronized(lock) {
            val previous = entries.remove(alarm.name)
            previous?.clockHandle?.dispose()
            val gen = nextGeneration++
            val exact = exactSource.allowed.peek()
            val triggerAtMillis = alarm.at.toEpochMilli()
            val entry =
                FakeEntry(
                    alarm = alarm,
                    generation = gen,
                    exact = exact,
                    missed = false,
                    scheduledTriggerAtMillis = triggerAtMillis,
                )
            entries[alarm.name] = entry
            armClockLocked(entry)
        }
    }

    override fun cancel(name: String) {
        require(name.isNotBlank()) { "Alarm name must not be blank" }
        synchronized(lock) {
            val removed = entries.remove(name)
            removed?.clockHandle?.dispose()
        }
    }

    /**
     * Advances the shared [TestSystemClock] by [duration], firing every alarm due at or before the
     * new timestamp in chronological order and flushing `Dispatchers.Crow` at each firing.
     *
     * @throws IllegalArgumentException if [duration] is negative.
     */
    public fun advanceBy(duration: Duration) {
        clock.advanceBy(duration)
        flush()
    }

    /**
     * Simulates granting (`true`) or revoking (`false`) exact-alarm permission.
     *
     * Updates [exactAllowed] reactively and immediately downgrades (on `false`) or upgrades (on
     * `true`) every pending non-missed alarm so tests can inspect [pending] and verify
     * [AlarmScope.canStartForeground].
     */
    public fun setExactAllowed(allowed: Boolean) {
        if (exactSource.allowed.peek() != allowed) {
            exactSource.set(allowed)
            flush()
        }
        synchronized(lock) {
            for (entry in entries.values) {
                if (entry.missed) continue
                entry.exact = allowed
            }
        }
    }

    /**
     * Simulates a process restart onto [newProcess] while preserving the persisted alarm table
     * (`SYSTEM.md` "Testing").
     *
     * Disposes the old process's scheduled clock handles, optionally advances the shared clock by
     * [elapsed] while the process is dead (dropping OS alarms during that window), installs the
     * restarted [FakeAlarms] on [newProcess] under [AlarmsProcessKey], invokes [registerHandlers]
     * to mirror `@CrowApplication` startup, and reconciles the persisted table (re-arming future
     * alarms under [exactAllowed] and spreading out any missed alarms with
     * `AlarmScope.canStartForeground == false`).
     *
     * @throws IllegalStateException if [newProcess] already has an [Alarms] capability installed.
     * @throws IllegalArgumentException if [elapsed] is negative.
     */
    public fun restart(
        newProcess: ProcessHost,
        elapsed: Duration = Duration.ZERO,
        exactAllowed: Boolean = this.exactAllowed.peek(),
        registerHandlers: (Alarms) -> Unit = {},
    ): FakeAlarms =
        transitionProcess(
            newProcess = newProcess,
            elapsed = elapsed,
            exactAllowed = exactAllowed,
            registerHandlers = registerHandlers,
        )

    /**
     * Simulates a device reboot onto [newProcess] while preserving the persisted alarm table
     * (`SYSTEM.md` §3 & "Testing").
     *
     * Drops all live OS alarms, advances the shared clock by [elapsed] while powered off without
     * firing alarms during downtime, installs the rebooted [FakeAlarms] on [newProcess] under
     * [AlarmsProcessKey], runs [registerHandlers] (mirroring `@CrowApplication` on
     * `BOOT_COMPLETED`), and runs boot reconciliation: future alarms are re-armed under
     * [exactAllowed], and missed alarms are queued spread out (`1s`, `11s`, `21s`, …) with
     * `AlarmScope.canStartForeground == false`.
     *
     * @throws IllegalStateException if [newProcess] already has an [Alarms] capability installed.
     * @throws IllegalArgumentException if [elapsed] is negative.
     */
    public fun reboot(
        newProcess: ProcessHost,
        elapsed: Duration = Duration.ZERO,
        exactAllowed: Boolean = this.exactAllowed.peek(),
        registerHandlers: (Alarms) -> Unit = {},
    ): FakeAlarms =
        transitionProcess(
            newProcess = newProcess,
            elapsed = elapsed,
            exactAllowed = exactAllowed,
            registerHandlers = registerHandlers,
        )

    override fun close() {
        closed = true
        synchronized(lock) {
            for (entry in entries.values) {
                entry.clockHandle?.dispose()
                entry.clockHandle = null
            }
        }
    }

    private fun transitionProcess(
        newProcess: ProcessHost,
        elapsed: Duration,
        exactAllowed: Boolean,
        registerHandlers: (Alarms) -> Unit,
    ): FakeAlarms {
        require(!elapsed.isNegative()) { "Elapsed time cannot be negative: $elapsed" }
        check(newProcess.get(AlarmsProcessKey) == null) {
            "newProcess already has an Alarms instance installed; pass a fresh ProcessHost."
        }
        val copiedEntries: List<FakeEntry>
        val copiedNextGen: Long
        synchronized(lock) {
            closed = true
            copiedNextGen = nextGeneration
            copiedEntries =
                entries.values.map { entry ->
                    entry.clockHandle?.dispose()
                    entry.clockHandle = null
                    FakeEntry(
                        alarm = entry.alarm,
                        generation = entry.generation,
                        exact = entry.exact,
                        missed = entry.missed,
                        scheduledTriggerAtMillis = entry.scheduledTriggerAtMillis,
                    )
                }
        }

        if (elapsed > Duration.ZERO) {
            clock.advanceBy(elapsed)
        }

        // Bind the shared clock and new FakeAlarms onto newProcess.
        val boundClock = newProcess.getOrPut(SystemClockProcessKey) { clock }
        val next =
            FakeAlarms(
                process = newProcess,
                clock = boundClock,
                initialExactAllowed = exactAllowed,
                initialEntries = copiedEntries,
                initialNextGeneration = copiedNextGen,
            )
        newProcess.getOrPut(AlarmsProcessKey) { next }
        registerHandlers(next)
        next.reconcileOnStart()
        return next
    }

    private fun reconcileOnStart() {
        val now = clock.nowMillis
        val canExact = exactSource.allowed.peek()
        synchronized(lock) {
            val future = ArrayList<FakeEntry>()
            val missed = ArrayList<FakeEntry>()
            for (entry in entries.values) {
                // Skip alarms freshly set inside registerHandlers (they already have a live clock
                // handle).
                if (entry.clockHandle != null) continue
                val due =
                    if (entry.missed) entry.scheduledTriggerAtMillis
                    else entry.alarm.at.toEpochMilli()
                if (due <= now) {
                    missed += entry
                } else {
                    future += entry
                }
            }

            for (entry in future) {
                entry.exact = canExact && !entry.missed
                armClockLocked(entry)
            }

            missed.sortBy { it.alarm.at }
            for ((index, entry) in missed.withIndex()) {
                entry.exact = false
                entry.missed = true
                entry.scheduledTriggerAtMillis =
                    now +
                        AndroidAlarms.MISSED_INITIAL_DELAY_MS +
                        index * AndroidAlarms.MISSED_SPREAD_INTERVAL_MS
                armClockLocked(entry)
            }
        }
    }

    private fun armClockLocked(entry: FakeEntry) {
        entry.clockHandle?.dispose()
        val expectedGeneration = entry.generation
        val alarmName = entry.alarm.name
        entry.clockHandle =
            clock.scheduleAt(entry.scheduledTriggerAtMillis) {
                fireIfCurrent(alarmName, expectedGeneration)
            }
    }

    private fun fireIfCurrent(name: String, expectedGeneration: Long) {
        if (closed) return
        val fired =
            synchronized(lock) {
                val current = entries[name] ?: return@synchronized null
                if (current.generation != expectedGeneration) return@synchronized null
                entries.remove(name)
                current.clockHandle = null
                current
            } ?: return

        val canStartForeground = fired.exact && !fired.missed
        process.systemScope.launch {
            try {
                withContext(AlarmForegroundEligibility.element(canStartForeground)) {
                    registry.deliver(
                        name = fired.alarm.handler,
                        input =
                            AlarmDeliveryInput(
                                payload = fired.alarm.payload,
                                canStartForeground = canStartForeground,
                            ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                SystemLog.error(
                    TAG,
                    "FakeAlarms handler '${fired.alarm.handler}' failed for '$name'",
                    t,
                )
            }
        }
        // Flush immediately so chained alarm -> work/alarm scheduling sees the exact firing
        // timestamp.
        flush()
    }

    internal companion object {
        private const val TAG = "CrowSystem"

        /** Default spread interval between missed alarms after restart/reboot. */
        internal val MISSED_SPREAD_INTERVAL: Duration =
            AndroidAlarms.MISSED_SPREAD_INTERVAL_MS.milliseconds
    }
}
