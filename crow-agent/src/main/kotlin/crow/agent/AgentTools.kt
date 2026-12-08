package crow.agent

import crow.schema.ParseResult
import crow.schema.Schema
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * A mistake in the model's own tool arguments (no such file, text not found, a bad pattern), shown
 * to the model as a tool error it can fix. Its message must quote only those arguments, so it's
 * returned [Provenance.Trusted]; a message from any other exception is [Provenance.Untrusted],
 * since it might quote outside data.
 */
public class ToolArgumentException(message: String) : IllegalArgumentException(message)

/**
 * Throws [ToolArgumentException] with [message] unless [value] holds: `require` for a tool's
 * argument checks.
 */
@OptIn(ExperimentalContracts::class)
public inline fun requireArgument(value: Boolean, message: () -> String) {
    // Like `require`: after it returns, the compiler knows [value] held (smart casts work).
    contract { returns() implies value }
    if (!value) throw ToolArgumentException(message())
}

/** Risk classification governing approval gating under [AgentScope] (`RAVEN.md` §§4–5). */
public enum class ToolRisk {
    /** Reads local or public information without mutating state or reaching external parties. */
    ReadOnly,

    /** Performs an action with observable side effects; gated by approval when tainted. */
    SideEffect,

    /** Performs an irreversible, financial, credential, or external-messaging action; always gated. */
    Destructive,
}

/**
 * What kind of action always pauses for the person, whatever the raven's scopes or the run's taint
 * (`RAVEN-R7.md` §5). Approvals for these accept only Once.
 *
 * @property requiresBiometricsByDefault whether confirming needs the person's biometrics or screen
 *   lock unless the tool says otherwise ([AgentTool.requiresBiometrics]).
 */
public enum class AlwaysAskCategory(public val requiresBiometricsByDefault: Boolean) {
    /** Payments, transfers, checkout. */
    Money(true),

    /** Sending messages, emails, posts or calls as the person. */
    ActingAsPerson(true),

    /** Bulk or destructive actions that can't be undone; the default for [ToolRisk.Destructive]. */
    Irreversible(false),

    /** Using, handing off, creating or submitting credentials. */
    Credentials(true),

    /**
     * Opening another app's screen while this app is in the background (`RAVEN-R8.md` §5). Android
     * blocks background activity starts, so the call waits for the person to open the app and
     * allow it there.
     */
    OpensApp(false),
}

/**
 * How carefully one call must be confirmed ([AgentTool.callSafety]), so a tool can escalate by
 * argument: a browser tool filling a password field becomes [AlwaysAskCategory.Credentials].
 */
public data class ToolCallSafety(
    /** Why this call always asks, or `null` when the tool's scopes decide. */
    val alwaysAskCategory: AlwaysAskCategory? = null,
    /** `true` when only the person's biometrics or screen lock may approve this call. */
    val requiresBiometrics: Boolean = alwaysAskCategory?.requiresBiometricsByDefault == true,
)

/**
 * Crash-recovery replay policy for an [AgentTool] (`RAVEN-R6.md` §2).
 *
 * Governs what [AgentRunner] does on resume when [AgentEvent.ToolCallStarted] was recorded for a
 * call without a matching [AgentEvent.ToolResult].
 */
public enum class ToolReplayPolicy {
    /** Safe to execute again after an interrupted attempt (pure reads or idempotent mutations). */
    AtLeastOnce,

    /**
     * Must never execute twice automatically (non-idempotent edits, paid calls, external effects).
     * On resume, [AgentRunner] calls [AgentTool.recoverAfterInterrupt] first and otherwise records
     * an interrupted error so the model inspects state before retrying.
     */
    AtMostOnce,
}

/** Context passed into [AgentTool.execute] and [AgentTool.recoverAfterInterrupt]. */
public data class ToolCallContext(
    /** Current durable run identifier. */
    val runId: String,
    /** Unique tool call identifier from the model. */
    val callId: String,
    /** `true` when the enclosing run has observed [Provenance.Untrusted] data. */
    val tainted: Boolean,
    /** Vault for resolving `{{vault:...}}` placeholders at outbound execution boundaries. */
    val vault: SecretVault,
    /** Clock used for timestamps inside tool execution. */
    val clock: AgentClock,
    /**
     * Stable key identifying this tool call across crash and resume (`"$runId:$turnSeq:$callId"`),
     * suitable for keyed idempotency and artifact recovery (`RAVEN-R6.md` §2).
     */
    val idempotencyKey: String,
    /**
     * Maximum cross-raven relay hop count absorbed by the enclosing run (`RAVEN-R8.md` §7). `0`
     * for runs started directly by the person or non-raven events.
     */
    val hopCount: Int = 0,
    /**
     * Number of times this tool already completed without error earlier in [runId] (replayed
     * durably from the event log plus earlier calls in the same turn), enabling per-run caps such
     * as [InterAgentTools.MAX_SENDS_PER_RUN] to hold across approval pauses and crash recovery.
     */
    val priorSuccessfulCallsInRun: Int = 0,
)

/**
 * Result returned by [AgentTool.execute].
 *
 * Defaults to [Provenance.Untrusted] so external tool outputs automatically taint subsequent
 * guarded actions unless the tool explicitly declares [Provenance.Trusted].
 */
public data class ToolExecutionResult(
    /** Output text returned to the model (automatically scrubbed of known vault secret values). */
    val output: String,
    /** `true` if tool execution failed with a recoverable error message. */
    val isError: Boolean = false,
    /** Trust classification of [output] for provenance propagation. */
    val provenance: Provenance = Provenance.Untrusted,
    /**
     * Optional normalized label naming the untrusted origin of [output] (for example
     * `"file:memory/clip.md"`, `"timer:Stretch"`, or `"web:example.com"`), carried into approval
     * prompts when [provenance] is [Provenance.Untrusted] (`RAVEN-R7.md` §4). Never contains file
     * contents or secrets.
     */
    val source: String? = null,
    /**
     * Counts of sensitive tokens redacted by [SensitiveContentFilter] from [output] (either at an
     * upstream capture boundary or by [AgentToolRegistry] when [provenance] is
     * [Provenance.Untrusted], `RAVEN-R8.md` §2.1). Never contains matched plaintext.
     */
    val hiddenItems: List<HiddenItem> = emptyList(),
)

/**
 * Strongly typed tool registered with [AgentToolRegistry] and validated with `crow-schema`.
 *
 * Model JSON arguments are parsed through [Schema.safeParseJson]; schema errors are formatted into
 * clear model-fixable messages and returned as tool errors without crashing the harness loop.
 */
public interface AgentTool<A> {
    /** Unique tool identifier exposed to models (e.g. `"send_email"`). */
    public val name: String

    /** Human- and model-readable description of what this tool does. */
    public val description: String

    /** `crow-schema` schema validating and decoding untrusted JSON arguments. */
    public val parameters: Schema<A>

    /** Risk class used by [AgentScope] for taint and approval gating. */
    public val risk: ToolRisk
        get() = ToolRisk.ReadOnly

    /** Explicit override requiring person approval even when untainted. */
    public val requiresApproval: Boolean
        get() = risk == ToolRisk.Destructive || alwaysAskCategory != null || requiresBiometrics

    /**
     * Why every call to this tool pauses for the person (`RAVEN-R7.md` §5). Defaults to
     * [AlwaysAskCategory.Irreversible] for [ToolRisk.Destructive] tools and `null` otherwise.
     */
    public val alwaysAskCategory: AlwaysAskCategory?
        get() = if (risk == ToolRisk.Destructive) AlwaysAskCategory.Irreversible else null

    /**
     * `true` when only the person's biometrics or screen lock may approve a call, never a plain tap
     * (`RAVEN-R7.md` §5). Defaults to the category's [AlwaysAskCategory.requiresBiometricsByDefault].
     */
    public val requiresBiometrics: Boolean
        get() = alwaysAskCategory?.requiresBiometricsByDefault == true

    /**
     * Safety for one validated call with [args]; override to escalate by argument. Defaults to
     * [alwaysAskCategory] and [requiresBiometrics].
     */
    public fun callSafety(args: A): ToolCallSafety =
        ToolCallSafety(alwaysAskCategory = alwaysAskCategory, requiresBiometrics = requiresBiometrics)

    /** Optional human-readable approval prompt template; falls back to tool name and summary. */
    public val approvalReason: String?
        get() = null

    /**
     * Capabilities required to invoke this tool (`RAVEN-R7.md` §2). Defaults to empty for pure
     * utility tools with no phone-pool or scope-store gate.
     */
    public val requiredCapabilities: Set<Capability>
        get() = emptySet()

    /**
     * Capabilities required for a specific validated invocation with [args] (`RAVEN-R7.md` §2).
     * Defaults to [requiredCapabilities]; override when optional arguments request additional
     * capabilities.
     */
    public fun callCapabilities(args: A): Set<Capability> = requiredCapabilities

    /**
     * Whether this tool may accept `{{vault:...}}` placeholders (`RAVEN-R7.md` §§6, 9).
     *
     * Defaults to [VaultConsumerMode.Forbidden], causing [AgentRunner] to reject any invocation
     * referencing a `{{vault:...}}` placeholder with an immediate trusted error before approval or
     * execution.
     */
    public val vaultConsumer: VaultConsumerMode
        get() = VaultConsumerMode.Forbidden

    /**
     * Crash-recovery policy when a process dies after this tool started executing (`RAVEN-R6.md`
     * §2). Defaults to [ToolReplayPolicy.AtLeastOnce] for [ToolRisk.ReadOnly] tools and
     * [ToolReplayPolicy.AtMostOnce] for [ToolRisk.SideEffect] and [ToolRisk.Destructive] tools.
     */
    public val replayPolicy: ToolReplayPolicy
        get() =
            if (risk == ToolRisk.ReadOnly) ToolReplayPolicy.AtLeastOnce
            else ToolReplayPolicy.AtMostOnce

    /**
     * Optional recovery hook invoked on resume when this [ToolReplayPolicy.AtMostOnce] tool was
     * started before a crash without a recorded [AgentEvent.ToolResult] (`RAVEN-R6.md` §2).
     *
     * Return a [ToolExecutionResult] if durable local state (for example an artifact keyed by
     * [ToolCallContext.idempotencyKey]) proves the interrupted call already completed, or `null` to
     * record an interrupted error so the model inspects state before retrying.
     */
    public suspend fun recoverAfterInterrupt(
        args: A,
        context: ToolCallContext,
    ): ToolExecutionResult? = null

    /** Executes the tool with validated [args] and [context]. */
    public suspend fun execute(args: A, context: ToolCallContext): ToolExecutionResult
}

/** Registry of [AgentTool]s available to an [AgentRunner]. */
public class AgentToolRegistry(initial: Collection<AgentTool<*>> = emptyList()) {
    private val tools = LinkedHashMap<String, AgentTool<*>>()

    init {
        for (tool in initial) register(tool)
    }

    /** Registers [tool], rejecting blank or duplicate tool names. */
    public fun register(tool: AgentTool<*>) {
        require(tool.name.isNotBlank()) { "Tool name must not be blank" }
        require(tool.name !in tools) { "Duplicate tool name: '${tool.name}'" }
        tools[tool.name] = tool
    }

    /** Returns the registered tool named [name], or `null`. */
    public fun find(name: String): AgentTool<*>? = tools[name]

    /** Returns all registered tools in registration order. */
    public fun all(): List<AgentTool<*>> = tools.values.toList()

    /** Exports every allowed tool as a [ModelToolDefinition] with its JSON Schema. */
    public fun definitions(scope: AgentScope): List<ModelToolDefinition> =
        definitions(scope = scope, scopeStore = null, agentId = "")

    /**
     * Exports every allowed tool as a [ModelToolDefinition] with its JSON Schema, omitting any
     * tool whose [AgentTool.requiredCapabilities] contains a [CapabilityGrantState.Denied]
     * capability for [agentId] in [scopeStore] (`RAVEN-R7.md` §2).
     */
    public fun definitions(
        scope: AgentScope,
        scopeStore: ScopeStore?,
        agentId: String,
    ): List<ModelToolDefinition> =
        tools.values
            .filter { tool ->
                scope.isToolAllowed(tool.name) &&
                    (scopeStore == null ||
                        tool.requiredCapabilities.none { cap ->
                            scopeStore.grantState(agentId, cap) == CapabilityGrantState.Denied
                        })
            }
            .map { tool ->
                ModelToolDefinition(
                    name = tool.name,
                    description = tool.description,
                    parametersJsonSchema = tool.parameters.toJsonSchema(),
                )
            }

    /** Parses and validates [argumentsJson] against [tool]'s [AgentTool.parameters] schema. */
    internal fun <A> parseArguments(
        tool: AgentTool<A>,
        argumentsJson: String,
    ): ParseResult<A> {
        val raw = argumentsJson.trim().ifEmpty { "{}" }
        return tool.parameters.safeParseJson(raw)
    }

    /** Formats a schema validation failure as a trusted model-fixable error result. */
    internal fun invalidArgumentsResult(
        toolName: String,
        failure: ParseResult.Failure,
    ): ToolExecutionResult {
        val formatted = failure.formatErrors() ?: "Invalid JSON arguments"
        return ToolExecutionResult(
            output = "Invalid arguments for tool '$toolName': $formatted. Fix the arguments and retry.",
            isError = true,
            provenance = Provenance.Trusted,
        )
    }

    /** Executes [tool] with already-validated [args], scrubbing secrets and catching non-cancel errors. */
    internal suspend fun <A> executeParsed(
        tool: AgentTool<A>,
        args: A,
        context: ToolCallContext,
        filterMode: SensitiveFilterMode = SensitiveFilterMode.ExternalOnly,
    ): ToolExecutionResult =
        runGuarded(
            toolName = tool.name,
            context = context,
            filterMode = filterMode,
            failureLabel = "failed",
            defaultError = "Tool execution failed",
        ) {
            tool.execute(args, context)
        } ?: error("Tool '${tool.name}' returned null")

    /**
     * Runs [AgentTool.recoverAfterInterrupt] with already-validated [args], scrubbing secrets and
     * catching non-cancel errors. Returns `null` if the tool cannot recover a prior outcome.
     */
    internal suspend fun <A> recoverParsed(
        tool: AgentTool<A>,
        args: A,
        context: ToolCallContext,
        filterMode: SensitiveFilterMode = SensitiveFilterMode.ExternalOnly,
    ): ToolExecutionResult? =
        runGuarded(
            toolName = tool.name,
            context = context,
            filterMode = filterMode,
            failureLabel = "recovery failed",
            defaultError = "Tool recovery failed",
        ) {
            tool.recoverAfterInterrupt(args, context)
        }

    private suspend fun runGuarded(
        toolName: String,
        context: ToolCallContext,
        filterMode: SensitiveFilterMode,
        failureLabel: String,
        defaultError: String,
        block: suspend () -> ToolExecutionResult?,
    ): ToolExecutionResult? =
        try {
            block()?.let { result ->
                val scrubbed =
                    VaultPlaceholders.redactSecrets(
                        result.output,
                        context.vault.knownSecretValues(),
                    )
                if (result.provenance == Provenance.Untrusted) {
                    val filtered =
                        SensitiveContentFilter.filter(
                            text = scrubbed,
                            source = result.source,
                            mode = filterMode,
                        )
                    val mergedHidden =
                        if (result.hiddenItems.isEmpty()) {
                            filtered.hiddenItems
                        } else if (filtered.hiddenItems.isEmpty()) {
                            result.hiddenItems
                        } else {
                            SensitiveContentFilter.mergeHiddenItems(
                                result.hiddenItems + filtered.hiddenItems
                            )
                        }
                    result.copy(output = filtered.text, hiddenItems = mergedHidden)
                } else {
                    result.copy(output = scrubbed)
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            // A tool interrupted by a Stop may throw an I/O error: it didn't finish.
            currentCoroutineContext().ensureActive()
            val safeMsg =
                VaultPlaceholders.redactSecrets(
                    e.message ?: e::class.simpleName ?: defaultError,
                    context.vault.knownSecretValues(),
                )
            // Only the tool's own argument errors are known to quote nothing from
            // outside; any other message might (an HTTP body, a parser's excerpt).
            val provenance =
                if (e is ToolArgumentException) Provenance.Trusted else Provenance.Untrusted
            val filtered =
                if (provenance == Provenance.Untrusted) {
                    SensitiveContentFilter.filter(text = safeMsg, source = null, mode = filterMode)
                } else {
                    SensitiveFilterResult(text = safeMsg)
                }
            ToolExecutionResult(
                output = "Tool '$toolName' $failureLabel: ${filtered.text}",
                isError = true,
                provenance = provenance,
                hiddenItems = filtered.hiddenItems,
            )
        }

    /**
     * Parses and validates [argumentsJson] against [tool]'s [AgentTool.parameters] schema, then
     * executes [tool] or returns a model-fixable validation error without throwing.
     */
    internal suspend fun <A> validateAndExecute(
        tool: AgentTool<A>,
        argumentsJson: String,
        context: ToolCallContext,
        filterMode: SensitiveFilterMode = SensitiveFilterMode.ExternalOnly,
    ): ToolExecutionResult =
        when (val parsed = parseArguments(tool, argumentsJson)) {
            is ParseResult.Failure -> invalidArgumentsResult(tool.name, parsed)
            is ParseResult.Success -> executeParsed(tool, parsed.value, context, filterMode)
        }
}
