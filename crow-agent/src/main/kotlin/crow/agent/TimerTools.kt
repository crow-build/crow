package crow.agent

import crow.schema.Schema
import crow.schema.Schemas
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.time.format.DateTimeParseException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * An agent's timer tools (`RAVEN-R6.md` §§2, 4): `set_timer`, `list_timers`, and `cancel_timer`,
 * backed by [store] for [agentId].
 *
 * Safety & crash-recovery semantics:
 * - `set_timer` is [ToolRisk.SideEffect] with [ToolReplayPolicy.AtLeastOnce] keyed on
 *   [ToolCallContext.idempotencyKey]: clean runs schedule timers without asking, tainted runs
 *   pause for person approval via [AgentRunner]'s standard taint gate, and a timer created while
 *   tainted (even after approval) records [Provenance.Untrusted] so it cannot launder untrusted
 *   instructions into a future clean run.
 * - `set_timer` rejects schedules exceeding [TimerLimits.MAX_WAKES_PER_DAY] wakes per rolling
 *   24 hours upfront (alone or combined with existing timers) via [ToolArgumentException] stating
 *   remaining daily wakes and the shortest allowed interval.
 * - `list_timers` is [ToolRisk.ReadOnly] (`AtLeastOnce`) and returns [Provenance.Untrusted] if any
 *   listed timer carries [Provenance.Untrusted] so tainted labels or prompts never leak into a
 *   clean run.
 * - `cancel_timer` is [ToolRisk.SideEffect] with [ToolReplayPolicy.AtLeastOnce] (idempotent delete).
 */
public class TimerTools(
    /** Identifier of the agent whose timers these tools manage. */
    public val agentId: String,
    private val store: TimerStore,
    /**
     * The person's time zone, read on each call (it changes when they travel). The tools show times
     * and "now" in it, since the model otherwise has no idea what time it is where the person is.
     */
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    /** The timer tools, in the order models see them. */
    public fun all(): List<AgentTool<*>> =
        listOf(
            SetTimerTool(),
            ListTimersTool(),
            CancelTimerTool(),
        )

    // --- set_timer ----------------------------------------------------------------------------

    private data class SetTimerArgs(
        val label: String,
        val prompt: String,
        val at: String?,
        val inMinutes: Int?,
        val everyMinutes: Int?,
        val exact: Boolean,
    )

    private inner class SetTimerTool : AgentTool<SetTimerArgs> {
        override val name: String = "set_timer"
        override val description: String =
            "Schedules a timer that wakes this agent later with prompt. Give either 'at' " +
                "(ISO-8601 timestamp with timezone offset or Z), 'in_minutes' (one-shot delay, " +
                "at least 1 minute), or 'every_minutes' (recurring interval, subject to the 24 " +
                "wakes per 24 hours budget; at least 60 minutes alone). Combine 'at' with " +
                "'every_minutes' only when exact is true to anchor a wall-clock recurring timer. " +
                "Set exact=true for wall-clock precision; leave exact=false for flexible battery-friendly work. " +
                "Its result and list_timers give the current time in the person's time zone."
        override val risk: ToolRisk = ToolRisk.SideEffect
        override val requiredCapabilities: Set<Capability> = setOf(Capability.Timers)
        // Keyed on ToolCallContext.idempotencyKey in TimerStore so crash replay returns the
        // existing timer id without creating a duplicate (RAVEN-R6.md §2).
        override val replayPolicy: ToolReplayPolicy = ToolReplayPolicy.AtLeastOnce
        override val parameters: Schema<SetTimerArgs> = Schemas.objectOf {
            field("label", SetTimerArgs::label, Schemas.string().trim().nonBlank())
            field("prompt", SetTimerArgs::prompt, Schemas.string().trim().nonBlank())
            field(
                "at",
                SetTimerArgs::at,
                Schemas.string().trim().nonBlank().nullable(),
                required = false,
            )
            field(
                "in_minutes",
                SetTimerArgs::inMinutes,
                Schemas.int().nullable(),
                required = false,
            )
            field(
                "every_minutes",
                SetTimerArgs::everyMinutes,
                Schemas.int().nullable(),
                required = false,
            )
            field(
                "exact",
                SetTimerArgs::exact,
                Schemas.boolean().default(false),
                required = false,
            )
            construct { m ->
                SetTimerArgs(
                    label = m["label"] as String,
                    prompt = m["prompt"] as String,
                    at = m["at"] as String?,
                    inMinutes = m["in_minutes"] as Int?,
                    everyMinutes = m["every_minutes"] as Int?,
                    exact = m["exact"] as Boolean,
                )
            }
        }

        override suspend fun execute(
            args: SetTimerArgs,
            context: ToolCallContext,
        ): ToolExecutionResult =
            withContext(Dispatchers.IO) {
                val now = context.clock.nowMillis()
                val schedule = buildSchedule(args, now)
                val provenance =
                    if (context.tainted) Provenance.Untrusted else Provenance.Trusted
                val result =
                    store.create(
                        agentId = agentId,
                        label = args.label,
                        prompt = args.prompt,
                        schedule = schedule,
                        exact = args.exact,
                        provenance = provenance,
                        idempotencyKey = context.idempotencyKey,
                        nowMillis = now,
                    )
                val timer = result.timer
                val remaining = TimerBudget.remainingDailyWakes(store.list(agentId))
                val summary = formatCreated(timer, remaining, result.deduplicated) + " " + nowLine(now)
                ToolExecutionResult(output = summary, provenance = Provenance.Trusted)
            }

        private fun buildSchedule(args: SetTimerArgs, nowMillis: Long): TimerSchedule {
            val hasAt = args.at != null
            val hasIn = args.inMinutes != null
            val hasEvery = args.everyMinutes != null

            requireArgument(hasAt || hasIn || hasEvery) {
                "Specify one of 'at', 'in_minutes', or 'every_minutes'."
            }
            requireArgument(!(hasAt && hasIn)) {
                "Specify either 'at' or 'in_minutes', not both."
            }
            requireArgument(!(hasIn && hasEvery)) {
                "Specify either 'in_minutes' or 'every_minutes', not both."
            }

            if (hasEvery) {
                val every = requireNotNull(args.everyMinutes)
                if (every < TimerLimits.MIN_PERIODIC_MINUTES) {
                    val remaining = TimerBudget.remainingDailyWakes(store.list(agentId))
                    val shortest = TimerBudget.shortestAllowedIntervalMinutes(remaining)
                    val guidance =
                        if (shortest != null) {
                            "Remaining daily wakes: $remaining; shortest allowed interval: $shortest minutes."
                        } else {
                            "Remaining daily wakes: 0; cancel an existing timer first."
                        }
                    throw ToolArgumentException(
                        "Recurring timers require every_minutes >= ${TimerLimits.MIN_PERIODIC_MINUTES} " +
                            "(got $every). $guidance"
                    )
                }
                if (hasAt && !args.exact) {
                    throw ToolArgumentException(
                        "Combine 'at' with 'every_minutes' only when exact is true; " +
                            "flexible recurring timers start after their interval."
                    )
                }
                val firstAt =
                    if (hasAt) {
                        parseIsoTimestamp(requireNotNull(args.at))
                    } else {
                        safeAddMinutes(nowMillis, every, "every_minutes")
                    }
                return TimerSchedule.Recurring(everyMinutes = every, nextAtMillis = firstAt)
            }

            if (hasIn) {
                val delay = requireNotNull(args.inMinutes)
                requireArgument(delay >= TimerLimits.MIN_ONE_SHOT_DELAY_MINUTES) {
                    "in_minutes must be at least ${TimerLimits.MIN_ONE_SHOT_DELAY_MINUTES} minute (got $delay)."
                }
                return TimerSchedule.OneShot(safeAddMinutes(nowMillis, delay, "in_minutes"))
            }

            val atMillis = parseIsoTimestamp(requireNotNull(args.at))
            return TimerSchedule.OneShot(atMillis)
        }
    }

    // --- list_timers --------------------------------------------------------------------------

    private inner class ListTimersTool : AgentTool<Unit> {
        override val name: String = "list_timers"
        override val description: String =
            "Lists this agent's scheduled and paused timers with their IDs, labels, next run " +
                "times, and remaining daily wake budget, and the current time in the person's time zone."
        override val risk: ToolRisk = ToolRisk.ReadOnly
        override val requiredCapabilities: Set<Capability> = setOf(Capability.Timers)
        override val parameters: Schema<Unit> = Schemas.objectOf { construct {} }

        override suspend fun execute(
            args: Unit,
            context: ToolCallContext,
        ): ToolExecutionResult =
            withContext(Dispatchers.IO) {
                val timers = store.list(agentId)
                val active = timers.count { it.status == TimerStatus.Active }
                val remaining = TimerBudget.remainingDailyWakes(timers)
                val firstUntrusted = timers.firstOrNull { it.provenance == Provenance.Untrusted }
                val provenance =
                    if (firstUntrusted != null) {
                        Provenance.Untrusted
                    } else {
                        Provenance.Trusted
                    }
                val source = firstUntrusted?.let { TaintSources.timer(it.label) }
                val text = buildString {
                    appendLine(nowLine(context.clock.nowMillis()))
                    if (timers.isEmpty()) {
                        append(
                            "No timers scheduled (0/${TimerLimits.MAX_TIMERS_PER_AGENT} active; " +
                                "$remaining/${TimerLimits.MAX_WAKES_PER_DAY} daily wakes remaining)."
                        )
                    } else {
                        appendLine(
                            "Timers ($active/${TimerLimits.MAX_TIMERS_PER_AGENT} active; " +
                                "$remaining/${TimerLimits.MAX_WAKES_PER_DAY} daily wakes remaining):"
                        )
                        for (timer in timers) {
                            append("- ")
                            append(timer.id)
                            append(" | ")
                            append(timer.label)
                            append(" | ")
                            append(formatSchedule(timer.schedule, timer.exact))
                            append(" | next: ")
                            append(local(timer.schedule.nextAtMillis))
                            append(" | ")
                            append(timer.status.name.lowercase())
                            if (timer.pauseReason != null) {
                                append(" (")
                                append(timer.pauseReason)
                                append(')')
                            }
                            appendLine()
                        }
                    }
                }.trimEnd()
                ToolExecutionResult(output = text, provenance = provenance, source = source)
            }
    }

    /** [millis] as an ISO-8601 time with the person's offset, to the minute. */
    private fun local(millis: Long): String =
        Instant.ofEpochMilli(millis).atZone(zone()).toOffsetDateTime().truncatedTo(ChronoUnit.MINUTES).toString()

    private fun nowLine(nowMillis: Long): String = "Now: ${local(nowMillis)} (${zone().id})."

    private fun formatCreated(
        timer: AgentTimer,
        remainingDailyWakes: Int,
        deduplicated: Boolean,
    ): String {
        val prefix = if (deduplicated) "Timer already scheduled" else "Scheduled timer"
        return "$prefix '${timer.id}' (${timer.label}): " +
            "${formatSchedule(timer.schedule, timer.exact)}, " +
            "next at ${local(timer.schedule.nextAtMillis)}. " +
            "Remaining daily wakes: $remainingDailyWakes/${TimerLimits.MAX_WAKES_PER_DAY}."
    }

    // --- cancel_timer -------------------------------------------------------------------------

    private data class CancelTimerArgs(val id: String)

    private inner class CancelTimerTool : AgentTool<CancelTimerArgs> {
        override val name: String = "cancel_timer"
        override val description: String =
            "Cancels a timer by its ID. Safe to call again if the timer was already cancelled."
        override val risk: ToolRisk = ToolRisk.SideEffect
        override val requiredCapabilities: Set<Capability> = setOf(Capability.Timers)
        // Idempotent delete is safe to repeat after a crash (RAVEN-R6.md §2).
        override val replayPolicy: ToolReplayPolicy = ToolReplayPolicy.AtLeastOnce
        override val parameters: Schema<CancelTimerArgs> = Schemas.objectOf {
            field("id", CancelTimerArgs::id, Schemas.string().trim().nonBlank())
            construct { m -> CancelTimerArgs(m["id"] as String) }
        }

        override suspend fun execute(
            args: CancelTimerArgs,
            context: ToolCallContext,
        ): ToolExecutionResult =
            withContext(Dispatchers.IO) {
                val removed = store.cancel(agentId, args.id)
                val msg =
                    if (removed) "Cancelled timer '${args.id}'."
                    else "Timer '${args.id}' is not active (already cancelled or finished)."
                ToolExecutionResult(output = msg, provenance = Provenance.Trusted)
            }
    }

    private companion object {
        private fun parseIsoTimestamp(raw: String): Long {
            try {
                return Instant.parse(raw).toEpochMilli()
            } catch (_: DateTimeParseException) {
                // Try offset/zoned ISO-8601 forms next.
            }
            try {
                return OffsetDateTime.parse(raw).toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {
                // Try zoned ISO-8601 form next.
            }
            try {
                return ZonedDateTime.parse(raw).toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {
                throw ToolArgumentException(
                    "Invalid 'at' timestamp '$raw': use ISO-8601 with timezone offset or Z " +
                        "(for example '2026-12-07T09:00:00Z')."
                )
            }
        }

        private fun safeAddMinutes(nowMillis: Long, minutes: Int, fieldName: String): Long =
            try {
                val delta = Math.multiplyExact(minutes.toLong(), 60_000L)
                Math.addExact(nowMillis, delta)
            } catch (_: ArithmeticException) {
                throw ToolArgumentException("'$fieldName' is too large: $minutes.")
            }

        private fun formatSchedule(schedule: TimerSchedule, exact: Boolean): String =
            when (schedule) {
                is TimerSchedule.OneShot -> if (exact) "one-shot (exact)" else "one-shot"
                is TimerSchedule.Recurring -> {
                    val mode = if (exact) "exact" else "flexible"
                    "every ${schedule.everyMinutes}m ($mode)"
                }
            }
    }
}
