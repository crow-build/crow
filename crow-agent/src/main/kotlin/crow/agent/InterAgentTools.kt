package crow.agent

import crow.schema.Schema
import crow.schema.Schemas
import java.util.concurrent.ConcurrentHashMap

/**
 * Outcome of delivering a cross-raven message via [RavenRelay] (`RAVEN-R8.md` §7).
 *
 * Carries no raw OS exception text so tool errors built from it always stay [Provenance.Trusted].
 */
public sealed interface RavenRelayOutcome {
    /**
     * The event was durably written to the target raven's inbox and a wake-up was scheduled.
     * [targetName] is the recipient's display name when known.
     */
    public data class Delivered(val targetName: String? = null) : RavenRelayOutcome

    /** No raven with the requested id exists in the directory. */
    public data object UnknownTarget : RavenRelayOutcome

    /** The target raven could not accept delivery right now (closing, host closed, or I/O error). */
    public data object Unavailable : RavenRelayOutcome
}

/**
 * Delivery seam used by [InterAgentTools] to write a cross-raven [InboxEvent.ExternalEvent]
 * durably into another raven's inbox and schedule its wake-up (`RAVEN-R8.md` §7).
 *
 * On Android, `AgentHost.deliverToAgent` implements this contract; pure-JVM tests supply an
 * in-memory or file-backed relay.
 */
public fun interface RavenRelay {
    /**
     * Durably persists [event] into [toAgentId]'s inbox and wakes that raven. Returns
     * [RavenRelayOutcome.UnknownTarget] if [toAgentId] does not exist, or
     * [RavenRelayOutcome.Unavailable] if persistence or scheduling failed.
     */
    public suspend fun deliver(
        toAgentId: String,
        event: InboxEvent.ExternalEvent,
    ): RavenRelayOutcome
}

/**
 * Strictly bounded cross-raven messaging tool (`send_to_raven`, `RAVEN-R8.md` §7).
 *
 * Enforces every zero-privilege-escalation and anti-loop invariant at the pure-JVM boundary before
 * handing off to [relay]:
 * - [ToolRisk.SideEffect], [ToolReplayPolicy.AtMostOnce], [VaultConsumerMode.Forbidden], and empty
 *   `requiredCapabilities` (governed by taint gating + relay bounds, zero extra capability knobs).
 * - Rejects invalid ids, self-sends (`to_raven_id == currentAgentId`), unknown targets, and
 *   messages longer than [MAX_MESSAGE_LENGTH] (4,000 characters).
 * - Hard hop cap ([MAX_HOPS] = 2): when the enclosing run absorbed an event with `hopCount >= 2`
 *   (chain A → B → C), refuses synchronously so two ravens can never ping-pong.
 * - Per-run send cap ([MAX_SENDS_PER_RUN] = 3), durable across approval pauses and crash recovery
 *   via [ToolCallContext.priorSuccessfulCallsInRun].
 * - Scrubs known vault secrets and runs [SensitiveContentFilter] (respecting [filterMode]) on
 *   `message` before delivery, always constructing an [InboxEvent.ExternalEvent] with
 *   [Provenance.Untrusted], `source = "raven:<currentAgentId>"`, `id = "raven:<idempotencyKey>"`,
 *   `hiddenItems` from the filter, and `hopCount = currentHop + 1`.
 */
public class InterAgentTools(
    /** Stable identifier of the sending raven (cannot message itself). */
    public val currentAgentId: String,
    private val relay: RavenRelay,
    /**
     * Optional hop-count supplier when invoked outside [AgentRunner]; combined with
     * [ToolCallContext.hopCount] via `maxOf(...)`.
     */
    private val currentHopCount: () -> Int = { 0 },
    /**
     * Controls whether [SensitiveContentFilter] redacts 2FA codes, money amounts, card numbers,
     * and raw credentials before cross-raven delivery (`RAVEN-R8.md` §§2.1, 7).
     */
    private val filterMode: () -> SensitiveFilterMode = { SensitiveFilterMode.ExternalOnly },
) {
    private val sendsByRun = ConcurrentHashMap<String, Int>()

    /** The inter-agent tools, in the order models see them. */
    public fun all(): List<AgentTool<*>> = listOf(SendToRavenTool())

    private data class SendArgs(
        val toRavenId: String,
        val message: String,
    )

    private inner class SendToRavenTool : AgentTool<SendArgs> {
        override val name: String = TOOL_SEND_TO_RAVEN
        override val description: String =
            "Sends an asynchronous message to another raven by its id (from the list of other " +
                "ravens in your prompt). The recipient runs in its own conversation and treats " +
                "messages from other ravens as untrusted external input. Capped at " +
                "$MAX_MESSAGE_LENGTH characters, at most $MAX_SENDS_PER_RUN sends per run, and " +
                "$MAX_HOPS relay hops."
        override val risk: ToolRisk = ToolRisk.SideEffect
        override val replayPolicy: ToolReplayPolicy = ToolReplayPolicy.AtMostOnce
        override val vaultConsumer: VaultConsumerMode = VaultConsumerMode.Forbidden
        override val requiredCapabilities: Set<Capability> = emptySet()
        override val parameters: Schema<SendArgs> = Schemas.objectOf {
            field(
                "to_raven_id",
                SendArgs::toRavenId,
                Schemas.string().trim().nonBlank().max(MAX_AGENT_ID_LENGTH),
            )
            field(
                "message",
                SendArgs::message,
                Schemas.string().trim().nonBlank().max(MAX_MESSAGE_LENGTH),
            )
            construct { m ->
                SendArgs(
                    toRavenId = m["to_raven_id"] as String,
                    message = m["message"] as String,
                )
            }
        }

        override suspend fun execute(
            args: SendArgs,
            context: ToolCallContext,
        ): ToolExecutionResult {
            requireArgument(AgentDirectory.isValidId(args.toRavenId)) {
                "Invalid raven id '${args.toRavenId}'."
            }
            requireArgument(args.toRavenId != currentAgentId) {
                "Cannot send a message to yourself ('$currentAgentId')."
            }

            val hop = maxOf(context.hopCount, currentHopCount()).coerceAtLeast(0)
            if (hop >= MAX_HOPS) {
                return ToolExecutionResult(
                    output = HOP_LIMIT_MESSAGE,
                    isError = true,
                    provenance = Provenance.Trusted,
                )
            }

            val runKey = context.runId
            val used = maxOf(sendsByRun[runKey] ?: 0, context.priorSuccessfulCallsInRun)
            if (used >= MAX_SENDS_PER_RUN) {
                return ToolExecutionResult(
                    output = SEND_LIMIT_MESSAGE,
                    isError = true,
                    provenance = Provenance.Trusted,
                )
            }

            val secretValues = context.vault.knownSecretValues()
            val source = TaintSources.raven(currentAgentId, secretValues)
            val scrubbed = VaultPlaceholders.redactSecrets(args.message, secretValues)
            val filtered =
                SensitiveContentFilter.filter(
                    text = scrubbed,
                    source = source,
                    mode = filterMode(),
                )
            val event =
                InboxEvent.ExternalEvent(
                    id = "${TaintSources.PREFIX_RAVEN}${context.idempotencyKey}",
                    source = source,
                    text = filtered.text,
                    provenance = Provenance.Untrusted,
                    createdAtMillis = context.clock.nowMillis(),
                    hiddenItems = filtered.hiddenItems,
                    hopCount = hop + 1,
                )

            return when (val outcome = relay.deliver(args.toRavenId, event)) {
                is RavenRelayOutcome.Delivered -> {
                    if (sendsByRun.size > 64) {
                        sendsByRun.keys.retainAll(setOf(runKey))
                    }
                    sendsByRun[runKey] = used + 1
                    val targetLabel =
                        outcome.targetName?.trim()?.takeIf { it.isNotEmpty() } ?: args.toRavenId
                    ToolExecutionResult(
                        output =
                            "Message sent to $targetLabel (${args.toRavenId}). " +
                                "It will reply in its own conversation.",
                        provenance = Provenance.Trusted,
                    )
                }
                RavenRelayOutcome.UnknownTarget ->
                    throw ToolArgumentException("No raven with id '${args.toRavenId}'.")
                RavenRelayOutcome.Unavailable ->
                    ToolExecutionResult(
                        output = "Could not deliver message to '${args.toRavenId}' right now.",
                        isError = true,
                        provenance = Provenance.Trusted,
                    )
            }
        }
    }

    public companion object {
        /** Tool name exposed to models (`RAVEN-R8.md` §7). */
        public const val TOOL_SEND_TO_RAVEN: String = "send_to_raven"

        /** Maximum cross-raven relay hops allowed before refusing further relays (`RAVEN-R8.md` §7). */
        public const val MAX_HOPS: Int = 2

        /** Maximum successful cross-raven sends allowed within a single run (`RAVEN-R8.md` §7). */
        public const val MAX_SENDS_PER_RUN: Int = 3

        /** Maximum message length accepted by `send_to_raven`, in characters (`RAVEN-R8.md` §7). */
        public const val MAX_MESSAGE_LENGTH: Int = 4_000

        /** Exact synchronous refusal message returned when [MAX_HOPS] is reached (`RAVEN-R8.md` §7). */
        public const val HOP_LIMIT_MESSAGE: String =
            "Cross-raven hop limit ($MAX_HOPS) reached; reply to the person instead"

        private const val SEND_LIMIT_MESSAGE: String =
            "Cross-raven send limit ($MAX_SENDS_PER_RUN) reached for this run; reply to the person instead."

        private const val MAX_AGENT_ID_LENGTH: Int = 40
    }
}
