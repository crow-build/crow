package crow.agent

import crow.schema.ParseResult
import crow.schema.Schema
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
public inline fun requireArgument(value: Boolean, message: () -> String) {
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
    val idempotencyKey: String = "$runId:0:$callId",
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
        get() = risk == ToolRisk.Destructive

    /** Optional human-readable approval prompt template; falls back to tool name and summary. */
    public val approvalReason: String?
        get() = null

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
        tools.values
            .filter { scope.isToolAllowed(it.name) }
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
    ): ToolExecutionResult =
        try {
            val result = tool.execute(args, context)
            val scrubbed =
                VaultPlaceholders.redactSecrets(
                    result.output,
                    context.vault.knownSecretValues(),
                )
            result.copy(output = scrubbed)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            // A tool interrupted by a Stop may throw an I/O error: it didn't finish.
            currentCoroutineContext().ensureActive()
            val safeMsg =
                VaultPlaceholders.redactSecrets(
                    e.message ?: e::class.simpleName ?: "Tool execution failed",
                    context.vault.knownSecretValues(),
                )
            ToolExecutionResult(
                output = "Tool '${tool.name}' failed: $safeMsg",
                isError = true,
                // Only the tool's own argument errors are known to quote nothing from
                // outside; any other message might (an HTTP body, a parser's excerpt).
                provenance =
                    if (e is ToolArgumentException) Provenance.Trusted else Provenance.Untrusted,
            )
        }

    /**
     * Runs [AgentTool.recoverAfterInterrupt] with already-validated [args], scrubbing secrets and
     * catching non-cancel errors. Returns `null` if the tool cannot recover a prior outcome.
     */
    internal suspend fun <A> recoverParsed(
        tool: AgentTool<A>,
        args: A,
        context: ToolCallContext,
    ): ToolExecutionResult? =
        try {
            tool.recoverAfterInterrupt(args, context)?.let { result ->
                val scrubbed =
                    VaultPlaceholders.redactSecrets(
                        result.output,
                        context.vault.knownSecretValues(),
                    )
                result.copy(output = scrubbed)
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val safeMsg =
                VaultPlaceholders.redactSecrets(
                    e.message ?: e::class.simpleName ?: "Tool recovery failed",
                    context.vault.knownSecretValues(),
                )
            ToolExecutionResult(
                output = "Tool '${tool.name}' recovery failed: $safeMsg",
                isError = true,
                provenance =
                    if (e is ToolArgumentException) Provenance.Trusted else Provenance.Untrusted,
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
    ): ToolExecutionResult =
        when (val parsed = parseArguments(tool, argumentsJson)) {
            is ParseResult.Failure -> invalidArgumentsResult(tool.name, parsed)
            is ParseResult.Success -> executeParsed(tool, parsed.value, context)
        }
}
