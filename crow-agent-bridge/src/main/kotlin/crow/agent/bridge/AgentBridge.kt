package crow.agent.bridge

import android.os.Looper
import crow.motion.CrowMotionSpi
import crow.motion.Motion
import crow.motion.MotionObserver
import crow.motion.MotionSpi
import crow.runtime.Ui
import crow.schema.ParseResult
import crow.signals.Disposable
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.untrack
import crow.ui.ChangeOrigin
import crow.ui.CrowSemanticsSpi
import crow.ui.SemanticAction
import crow.ui.SemanticFrame
import crow.ui.SemanticNode
import crow.ui.SemanticWindow
import crow.ui.UiClock
import crow.ui.UiThread
import crow.ui.semanticWindow
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.round
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Installs an [AgentBridge] on the enclosing [SemanticWindow] for as long as the calling
 * [crow.signals.Owner] lives (AGENT-BRIDGE.md §2).
 *
 * Uninstalls automatically on owner cleanup so hot reload and remounts work cleanly. Throws
 * [IllegalStateException] if a bridge is already installed on this window: no code may silently
 * replace or weaken an installed policy.
 */
@Ui
@OptIn(CrowSemanticsSpi::class)
public fun installAgentBridge(policy: AgentPolicy = AgentPolicy()): AgentBridge {
    val window = semanticWindow()
    val existing = window.attachedAgentBridge
    check(existing == null) {
        "An AgentBridge is already installed on this window; uninstall it before installing another"
    }
    val resolvedPolicy = untrack { policy }
    val bridge = AgentBridge(window, resolvedPolicy)
    window.attachedAgentBridge = bridge
    if (currentOwner() != null) {
        onCleanup {
            bridge.dispose()
            if (window.attachedAgentBridge === bridge) {
                window.attachedAgentBridge = null
            }
        }
    }
    return bridge
}

/**
 * The [AgentBridge] currently installed on this [SemanticWindow], or `null` if none is installed.
 * Access only; the installed policy cannot be replaced through this property.
 */
@OptIn(CrowSemanticsSpi::class)
public val SemanticWindow.agentBridge: AgentBridge?
    get() = attachedAgentBridge as? AgentBridge

/**
 * Creates a private, non-installed [AgentBridge] for [window] with the default restrictive policy
 * (no `allow` hook, so `agentConfirm`-marked steps fail). Used by headless tests and dev tools
 * when the app has not installed its own bridge; never occupies the window's single install slot.
 */
public fun createPrivateAgentBridge(window: SemanticWindow): AgentBridge =
    AgentBridge(window, AgentPolicy())

/**
 * Creates a private, non-installed [AgentBridge] for [window] with custom [policy],
 * [maxSettleFrames] (for example 125 frames = 2 s virtual in a fast-forwarding headless session),
 * and optional wall-time deadlines ([useWallClockDeadlines] = `true` in live headless sessions so
 * fast-forwarded animation frames never spend the wall-time act/wait deadline while
 * `HeadlessApp.agent()` unit tests keep deterministic virtual time).
 */
public fun createPrivateAgentBridge(
    window: SemanticWindow,
    policy: AgentPolicy,
    maxSettleFrames: Int = 600,
    useWallClockDeadlines: Boolean = false,
): AgentBridge =
    AgentBridge(
        window = window,
        policy = policy,
        maxSettleFrames = maxSettleFrames.coerceAtLeast(1),
        useWallClockDeadlines = useWallClockDeadlines,
    )

/**
 * In-process semantic agent bridge for a Crow UI window (AGENT-BRIDGE.md).
 *
 * Reads the window's semantics tree through [SemanticWindow], resolves targets in a Unicode-aware
 * tiered matcher, enforces [AgentPolicy], settles finite animations started by each step via
 * `@CrowMotionSpi`, verifies read-back, redacts secret subtrees without side-channel oracles, and
 * emits redacted audit records.
 */
@OptIn(CrowSemanticsSpi::class, CrowMotionSpi::class)
public class AgentBridge internal constructor(
    private val window: SemanticWindow,
    private val policy: AgentPolicy,
    private val maxSettleFrames: Int = MAX_SETTLE_FRAMES,
    private val useWallClockDeadlines: Boolean = false,
) {
    private class ActQueueWaiter(
        val cont: CancellableContinuation<Boolean>,
        var cancelTimer: (() -> Unit)? = null,
    )

    private val actQueue = ArrayDeque<ActQueueWaiter>()
    private var actLocked: Boolean = false
    private val activeWaitCancels = ArrayList<() -> Unit>(0)
    private val activeStepSignal = externalSignal<AgentStep?>(null)
    private val activeComponentSignal = externalSignal<AgentComponent?>(null)

    private val subscribers = ArrayList<(AgentChange) -> Unit>(0)
    private var watchDisposable: Disposable? = null
    private var motionStopObserving: (() -> Unit)? = null
    private val subscriberActiveMotions = LinkedHashSet<Any>()
    private var lastSettledScreen: ResolvedScreen? = null
    private var lastObservedSemanticsVersion: Long = -1L
    private var lastObservedOriginSeq: Long = 0L
    private var pendingChangeOrigin: ChangeOrigin = ChangeOrigin.App
    private var subscriberDirty: Boolean = false
    private var settleCheckScheduled: Boolean = false
    private var disposed: Boolean = false

    /**
     * Last 500 refs handed out, mapped to their redacted label strings only (zero node references).
     */
    private val tombstones =
        object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
                size > MAX_TOMBSTONES
        }

    /**
     * The [AgentStep] currently executing on this bridge, or `null` when idle. Tracked so an app
     * can highlight the control being operated (secrets are redacted).
     */
    public val activeStep: Read<AgentStep?>
        get() = activeStepSignal

    /**
     * The redacted [AgentComponent] currently targeted by [activeStep], or `null` when idle or
     * running a window-level action (`Back`). Enables highlight rings to follow steps even when the
     * caller addressed a control by ref (`c12`), `kind:`, or place syntax.
     */
    public val activeComponent: Read<AgentComponent?>
        get() = activeComponentSignal

    /** Overall policy timeout budget in milliseconds configured on this bridge's [AgentPolicy]. */
    public val timeoutMillis: Long
        get() = policy.timeoutMillis

    /**
     * Resolves [target] through the bridge's exact tiered resolver and returns its host-coordinate
     * pixel bounds (used for node-cropped screenshots so ambiguous, hidden, missing, or off-screen
     * targets produce the same actionable errors as `act`). Must be called on the UI thread.
     */
    public fun resolveBounds(target: String): AgentResolveResult {
        val screen = captureAndRecord()
        return when (val resolved = AgentResolver.resolve(target, screen, tombstones)) {
            is AgentResolver.Resolution.Failed -> AgentResolveResult.Failed(resolved.message)
            is AgentResolver.Resolution.Found -> {
                val rec = resolved.record
                val comp = rec.component
                val raw = rec.rawNode
                if (comp.offScreen || !raw.isVisibleToUser) {
                    AgentResolveResult.Failed(
                        "${describe(comp)} is off-screen and cannot be captured"
                    )
                } else if (raw.boundsRight <= raw.boundsLeft || raw.boundsBottom <= raw.boundsTop) {
                    AgentResolveResult.Failed(
                        "${describe(comp)} has empty bounds (${raw.boundsLeft},${raw.boundsTop}..${raw.boundsRight},${raw.boundsBottom})"
                    )
                } else {
                    AgentResolveResult.Found(
                        component = comp,
                        boundsLeft = raw.boundsLeft,
                        boundsTop = raw.boundsTop,
                        boundsRight = raw.boundsRight,
                        boundsBottom = raw.boundsBottom,
                    )
                }
            }
        }
    }

    private fun currentDeadlineClockMs(): Long =
        if (useWallClockDeadlines) {
            System.nanoTime() / 1_000_000L
        } else {
            UiClock.uptimeMillis()
        }

    private fun scheduleDeadlineCallback(delayMs: Long, block: () -> Unit): () -> Unit {
        val clamped = delayMs.coerceAtLeast(0L)
        if (!useWallClockDeadlines) {
            return UiThread.postDelayed(clamped, block)
        }
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val future =
            wallClockScheduler.schedule(
                {
                    if (!cancelled.get()) {
                        UiThread.post {
                            if (!cancelled.get()) block()
                        }
                    }
                },
                clamped,
                TimeUnit.MILLISECONDS,
            )
        return {
            cancelled.set(true)
            future.cancel(false)
        }
    }

    /**
     * Model-facing tool descriptors (`agent_snapshot`, `agent_query`, `agent_act`) with JSON Schema
     * Draft 2020-12 parameter schemas generated via `crow-schema`.
     */
    public val tools: List<AgentTool> by lazy {
        listOf(
            AgentTool(
                name = AgentTool.SNAPSHOT,
                description =
                    "Capture a redacted, paginated semantic snapshot of the active window's interactive components (on-screen first, up to 100 per page).",
                parametersJsonSchema = AgentToolsCodec.snapshotJsonSchema,
                execute = { args -> call(AgentTool.SNAPSHOT, args) },
            ),
            AgentTool(
                name = AgentTool.QUERY,
                description =
                    "Search the active window's redacted semantic components by optional text, enclosing container/section/row ('within'), or component 'kind'.",
                parametersJsonSchema = AgentToolsCodec.queryJsonSchema,
                execute = { args -> call(AgentTool.QUERY, args) },
            ),
            AgentTool(
                name = AgentTool.ACT,
                description =
                    "Execute an ordered list of semantic UI steps on the active window (optionally starting with leading waitUntil triggers), settling finite animations between steps and stopping at the first failure.",
                parametersJsonSchema = AgentToolsCodec.actJsonSchema,
                execute = { args -> call(AgentTool.ACT, args) },
            ),
        )
    }

    /**
     * Executes one model tool call (`agent_snapshot`, `agent_query`, or `agent_act`): validates
     * [argumentsJson] strictly via `crow-schema`, dispatches onto the UI thread when needed, and
     * returns an RFC 8259 JSON result string. Errors are encoded in the returned JSON, never thrown
     * (except coroutine [CancellationException]).
     */
    public suspend fun call(tool: String, argumentsJson: String): String {
        return try {
            when (tool) {
                AgentTool.SNAPSHOT -> {
                    when (val parsed = AgentToolsCodec.parseSnapshotArgs(argumentsJson)) {
                        is ParseResult.Failure -> AgentToolsCodec.encodeValidationFailure(parsed)
                        is ParseResult.Success ->
                            onUiThread {
                                AgentToolsCodec.encodeSnapshot(snapshot(from = parsed.value.from))
                            }
                    }
                }
                AgentTool.QUERY -> {
                    when (val parsed = AgentToolsCodec.parseQueryArgs(argumentsJson)) {
                        is ParseResult.Failure -> AgentToolsCodec.encodeValidationFailure(parsed)
                        is ParseResult.Success -> {
                            val args = parsed.value
                            val kind = args.kind?.let { AgentKind.fromSerialName(it) }
                            onUiThread {
                                AgentToolsCodec.encodeSnapshot(
                                    query(
                                        text = args.text,
                                        within = args.within,
                                        kind = kind,
                                        from = args.from,
                                    )
                                )
                            }
                        }
                    }
                }
                AgentTool.ACT -> {
                    when (val parsed = AgentToolsCodec.parseActArgs(argumentsJson)) {
                        is ParseResult.Failure -> AgentToolsCodec.encodeValidationFailure(parsed)
                        is ParseResult.Success -> {
                            val result = act(parsed.value.steps)
                            AgentToolsCodec.encodeActResult(result)
                        }
                    }
                }
                else ->
                    AgentToolsCodec.encodeToolError(
                        "Unknown tool '$tool'. Available tools: " +
                            "${AgentTool.SNAPSHOT}, ${AgentTool.QUERY}, ${AgentTool.ACT}"
                    )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            AgentToolsCodec.encodeToolError(t.message ?: t::class.simpleName ?: "Tool call failed")
        }
    }

    /**
     * Subscribes [listener] to settled, redacted state changes caused by people, agents, and the
     * app (AGENT-BRIDGE.md §2).
     *
     * Attaches the underlying [SemanticWindow.watch] and `@CrowMotionSpi` observers lazily on the
     * first subscriber and detaches them as soon as the last returned [Disposable] is disposed,
     * keeping idle cost at zero. Must be called on the UI thread; listeners run synchronously on
     * the UI thread. Secret values and `agentHidden()` subtrees never emit entries.
     */
    public fun subscribe(listener: (AgentChange) -> Unit): Disposable {
        if (disposed) return Disposable {}
        val wasEmpty = subscribers.isEmpty()
        subscribers.add(listener)
        if (wasEmpty) {
            startSubscriberWatch()
        }
        var handleDisposed = false
        return Disposable {
            if (!handleDisposed) {
                handleDisposed = true
                if (subscribers.remove(listener) && subscribers.isEmpty()) {
                    stopSubscriberWatch()
                }
            }
        }
    }

    internal fun dispose() {
        disposed = true
        subscribers.clear()
        stopSubscriberWatch()
        val cancels = activeWaitCancels.toTypedArray()
        activeWaitCancels.clear()
        for (cancel in cancels) cancel()
    }

    /**
     * Returns a redacted, paginated snapshot of the window's active semantic components
     * (on-screen components first, then off-screen, up to 100 per page).
     */
    public fun snapshot(from: Int = 0): AgentSnapshot {
        val screen = captureAndRecord()
        return AgentSnapshotBuilder.paginate(screen.components, from)
    }

    /**
     * Filters the redacted snapshot by optional [text], enclosing [within] place/section/ref, and
     * [kind], paginated from [from]. Never matches redacted secret text.
     */
    public fun query(
        text: String? = null,
        within: String? = null,
        kind: AgentKind? = null,
        from: Int = 0,
    ): AgentSnapshot {
        val screen = captureAndRecord()
        var pool: List<ComponentRecord> = screen.byRef.values.toList()

        if (!within.isNullOrBlank()) {
            val resolved = AgentResolver.resolve(within, screen, tombstones)
            pool =
                when (resolved) {
                    is AgentResolver.Resolution.Found -> {
                        val container = resolved.record
                        val desc = pool.filter { it.rawNode.id in container.descendantIds }
                        if (desc.isNotEmpty()) desc
                        else if (!container.component.row.isNullOrBlank()) {
                            pool.filter { it.component.row == container.component.row }
                        } else {
                            listOf(container)
                        }
                    }
                    is AgentResolver.Resolution.Failed -> {
                        // Also allow `within` to name a section heading or row directly.
                        val bySectionOrRow =
                            pool.filter { rec ->
                                !rec.component.secret &&
                                    (AgentTextMatch.matches(rec.component.section, within) ||
                                        AgentTextMatch.matches(rec.component.row, within))
                            }
                        bySectionOrRow
                    }
                }
        }

        if (kind != null) {
            pool = pool.filter { it.component.kind == kind }
        }

        if (!text.isNullOrBlank()) {
            pool =
                pool.filter { rec ->
                    val c = rec.component
                    val labelHit =
                        c.label != null &&
                            c.label != REDACTED_TEXT &&
                            AgentTextMatch.matches(c.label, text)
                    val rowHit = !c.secret && AgentTextMatch.matches(c.row, text)
                    val sectionHit = !c.secret && AgentTextMatch.matches(c.section, text)
                    val itemHit =
                        !c.secret &&
                            c.items.any {
                                AgentTextMatch.matches(it.label, text) ||
                                    AgentTextMatch.matches(it.value, text)
                            }
                    labelHit || rowHit || sectionHit || itemHit
                }
        }

        // Preserve on-screen-first ordering.
        val ordered =
            pool.sortedWith(compareBy<ComponentRecord> { it.component.offScreen }).map {
                it.component
            }
        return AgentSnapshotBuilder.paginate(ordered, from)
    }

    /**
     * Executes [steps] sequentially on the UI thread, settling animations between steps and
     * stopping at the first failure. Calls on one bridge run in strict FIFO order.
     *
     * Leading [AgentAction.WaitUntil] steps act as a trigger outside the bridge's FIFO queue until
     * all conditions hold simultaneously, then join the tail of the queue and re-check when their
     * turn arrives under a fixed, non-resetting [AgentPolicy.timeoutMillis] deadline
     * (AGENT-BRIDGE.md §8).
     */
    public suspend fun act(steps: List<AgentStep>): AgentActResult =
        onUiThread {
            if (steps.isEmpty()) {
                lockAct()
                try {
                    return@onUiThread AgentActResult(
                        ok = true,
                        results = emptyList(),
                        changes = emptyList(),
                    )
                } finally {
                    unlockAct()
                }
            }

            // Leading-only rule (§8): WaitUntil and WaitFor steps may only appear as a leading prefix.
            var waitCount = 0
            while (waitCount < steps.size && isLeadingWaitAction(steps[waitCount].action)) {
                waitCount++
            }
            for (i in waitCount until steps.size) {
                val a = steps[i].action
                if (isLeadingWaitAction(a)) {
                    val name = if (a is AgentAction.WaitFor) "waitFor" else "waitUntil"
                    val msg = "$name steps may only come first in an act"
                    return@onUiThread failPreFlight(
                        index = i,
                        step = steps[i],
                        ref = null,
                        label = null,
                        confirm = null,
                        isSecret = false,
                        before = emptyMap(),
                        message = msg,
                        totalSteps = steps.size,
                    )
                }
            }

            if (waitCount > 0) {
                return@onUiThread actWithLeadingWaits(steps, waitCount)
            }

            lockAct()
            try {
                runStepsHoldingLock(
                    steps = steps,
                    startIndex = 0,
                    priorResults = emptyList(),
                    waitedFor = emptyList(),
                )
            } finally {
                setActiveStep(null, null)
                unlockAct()
            }
        }

    private suspend fun runStepsHoldingLock(
        steps: List<AgentStep>,
        startIndex: Int,
        priorResults: List<AgentStepResult>,
        waitedFor: List<AgentStep>,
    ): AgentActResult {
        val initialScreen = captureAndRecord()
        val results = ArrayList<AgentStepResult>(steps.size)
        results.addAll(priorResults)
        var failure: AgentError? = null

        for (index in startIndex until steps.size) {
            currentCoroutineContext().ensureActive()
            val step = steps[index]

            val outcome = executeStep(index, step, waitedFor = waitedFor)
            results += outcome.result
            if (!outcome.result.ok) {
                failure =
                    AgentError(
                        step = index,
                        message = outcome.result.message ?: "Step $index failed",
                        notRun = steps.size - index - 1,
                    )
                break
            }
        }

        val finalScreen = captureAndRecord()
        val changes =
            if (startIndex < steps.size) {
                diffRedactedScreens(initialScreen, finalScreen, ChangeOrigin.Agent)
            } else {
                emptyList()
            }
        if (
            subscribers.isNotEmpty() &&
                !window.isLayoutPending &&
                window.activePointers == 0 &&
                subscriberActiveMotions.isEmpty()
        ) {
            if (changes.isNotEmpty()) {
                pendingChangeOrigin = ChangeOrigin.Agent
                lastObservedOriginSeq = window.originSeq
            }
            flushSettledSubscriberDiff(overrideScreen = finalScreen)
        }
        return AgentActResult(
            ok = failure == null,
            results = results,
            changes = changes,
            error = failure,
        )
    }

    private fun isLeadingWaitAction(action: AgentAction): Boolean =
        action is AgentAction.WaitUntil || action is AgentAction.WaitFor

    private sealed class WatchedCondition {
        abstract val stepIndex: Int
        abstract val step: AgentStep
        abstract val ref: String?
        abstract val label: String?
        abstract val confirm: String?
        abstract val initialBefore: Map<AgentKey, AgentValue>

        class Until(
            override val stepIndex: Int,
            override val step: AgentStep,
            val action: AgentAction.WaitUntil,
            val nodeId: Int,
            override val ref: String,
            override val label: String?,
            val kind: AgentKind,
            override val confirm: String?,
            override val initialBefore: Map<AgentKey, AgentValue>,
        ) : WatchedCondition()

        class For(
            override val stepIndex: Int,
            override val step: AgentStep,
            val action: AgentAction.WaitFor,
        ) : WatchedCondition() {
            override val ref: String? = null
            override val label: String? = action.text ?: action.kind?.serialName
            override val confirm: String? = null
            override val initialBefore: Map<AgentKey, AgentValue> = emptyMap()
        }
    }

    private sealed class ConditionCheckResult {
        data class Satisfied(val states: List<Map<AgentKey, AgentValue>>) : ConditionCheckResult()

        data class StillWaiting(
            val firstUnmet: WatchedCondition,
            val inert: Boolean,
            val lastActual: AgentValue?,
        ) : ConditionCheckResult()

        data class Failed(
            val condition: WatchedCondition,
            val isSecret: Boolean,
            val message: String,
        ) : ConditionCheckResult()
    }

    private sealed class WaitOutcome {
        data object Satisfied : WaitOutcome()

        data class Failed(
            val condition: WatchedCondition,
            val isSecret: Boolean,
            val message: String,
        ) : WaitOutcome()
    }

    private suspend fun actWithLeadingWaits(
        steps: List<AgentStep>,
        waitCount: Int,
    ): AgentActResult {
        // Fixed deadline captured once at entry; never resets across watch -> queue -> re-check (§8).
        val budgetMs = policy.timeoutMillis.coerceAtLeast(0L)
        val deadlineMs = currentDeadlineClockMs() + budgetMs

        // 1. Validate arguments of every step before watching or executing (§4).
        for (i in steps.indices) {
            val step = steps[i]
            validateStepArguments(step)?.let { err ->
                return failPreFlight(
                    index = i,
                    step = step,
                    ref = null,
                    label = null,
                    confirm = null,
                    isSecret = step.action is AgentAction.SetText,
                    before = emptyMap(),
                    message = err,
                    totalSteps = steps.size,
                )
            }
        }

        // 2. Window-state & splash gating on entry (pointers are checked when follow-up steps run).
        if (window.inputBlocked) {
            return failPreFlight(
                index = 0,
                step = steps[0],
                ref = null,
                label = null,
                confirm = null,
                isSecret = false,
                before = emptyMap(),
                message = "Splash screen is blocking input",
                totalSteps = steps.size,
            )
        }
        if (!window.isWindowActive && !policy.actWhenInactive) {
            return failPreFlight(
                index = 0,
                step = steps[0],
                ref = null,
                label = null,
                confirm = null,
                isSecret = false,
                before = emptyMap(),
                message =
                    "Window is not active (set AgentPolicy(actWhenInactive = true) to act in the background)",
                totalSteps = steps.size,
            )
        }

        // 3. Resolve all leading WaitUntil targets immediately (and register WaitFor predicates) (§7, §8).
        var resolveScreen: ResolvedScreen? = null
        val watched = ArrayList<WatchedCondition>(waitCount)
        for (i in 0 until waitCount) {
            val step = steps[i]
            when (val action = step.action) {
                is AgentAction.WaitUntil -> {
                    val screen = resolveScreen ?: captureAndRecord().also { resolveScreen = it }
                    val resolved = AgentResolver.resolve(step.target, screen, tombstones)
                    if (resolved is AgentResolver.Resolution.Failed) {
                        return failPreFlight(
                            index = i,
                            step = step,
                            ref = null,
                            label = null,
                            confirm = null,
                            isSecret = false,
                            before = emptyMap(),
                            message = resolved.message,
                            totalSteps = steps.size,
                        )
                    }
                    val rec = (resolved as AgentResolver.Resolution.Found).record
                    val comp = rec.component
                    val beforeState = extractStateMap(comp)
                    if (isRedactedKey(comp, action.key)) {
                        val msg = "Can't inspect a secret (${describe(comp)})"
                        return failPreFlight(
                            index = i,
                            step = step,
                            ref = comp.ref,
                            label = comp.label,
                            confirm = comp.confirm,
                            isSecret = true,
                            before = beforeState,
                            message = msg,
                            totalSteps = steps.size,
                        )
                    }
                    watched +=
                        WatchedCondition.Until(
                            stepIndex = i,
                            step = step,
                            action = action,
                            nodeId = rec.rawNode.id,
                            ref = comp.ref,
                            label = comp.label,
                            kind = comp.kind,
                            confirm = comp.confirm,
                            initialBefore = beforeState,
                        )
                }
                is AgentAction.WaitFor -> {
                    watched += WatchedCondition.For(stepIndex = i, step = step, action = action)
                }
                else -> error("Unexpected non-wait step in leading wait prefix: $action")
            }
        }

        val waitedForSteps = steps.subList(0, waitCount).toList()

        // 4. Watch outside queue -> join FIFO tail -> re-check at turn (looping on mismatch until deadline).
        while (true) {
            currentCoroutineContext().ensureActive()
            if (disposed) {
                return failWaitCondition(
                    cond = watched[0],
                    isSecret = false,
                    message = "AgentBridge was disposed while waiting",
                    totalSteps = steps.size,
                )
            }

            when (val waitOutcome = awaitConditions(watched, deadlineMs, budgetMs)) {
                is WaitOutcome.Satisfied -> Unit
                is WaitOutcome.Failed -> {
                    return failWaitCondition(
                        cond = waitOutcome.condition,
                        isSecret = waitOutcome.isSecret,
                        message = waitOutcome.message,
                        totalSteps = steps.size,
                    )
                }
            }

            // Join the tail of the FIFO queue, bounded by the same non-resetting deadline.
            val acquired = lockActWithDeadline(deadlineMs)
            if (!acquired) {
                val msg =
                    when (val check = evaluateWatchedConditions(watched)) {
                        is ConditionCheckResult.Failed -> check.message
                        is ConditionCheckResult.StillWaiting -> formatTimeoutMessage(check, budgetMs)
                        is ConditionCheckResult.Satisfied ->
                            "Timed out after ${budgetMs}ms waiting for turn after waitUntil"
                    }
                return failWaitCondition(
                    cond = watched[0],
                    isSecret = false,
                    message = msg,
                    totalSteps = steps.size,
                )
            }

            var releasedEarly = false
            try {
                currentCoroutineContext().ensureActive()
                if (disposed) {
                    return failWaitCondition(
                        cond = watched[0],
                        isSecret = false,
                        message = "AgentBridge was disposed while waiting",
                        totalSteps = steps.size,
                    )
                }

                // Mandatory re-check when turn arrives (§8).
                when (val recheck = evaluateWatchedConditions(watched)) {
                    is ConditionCheckResult.Failed -> {
                        return failWaitCondition(
                            cond = recheck.condition,
                            isSecret = recheck.isSecret,
                            message = recheck.message,
                            totalSteps = steps.size,
                        )
                    }
                    is ConditionCheckResult.StillWaiting -> {
                        // Conditions no longer hold (or a watched node became inert): leave the
                        // queue and go back to watching with the SAME deadline.
                        releasedEarly = true
                        unlockAct()
                        if (currentDeadlineClockMs() >= deadlineMs) {
                            return failWaitCondition(
                                cond = recheck.firstUnmet,
                                isSecret = false,
                                message = formatTimeoutMessage(recheck, budgetMs),
                                totalSteps = steps.size,
                            )
                        }
                    }
                    is ConditionCheckResult.Satisfied -> {
                        val waitResults = ArrayList<AgentStepResult>(waitCount)
                        for (i in watched.indices) {
                            val cond = watched[i]
                            emitAudit(
                                step = cond.step,
                                ref = cond.ref,
                                label = cond.label,
                                confirm = cond.confirm,
                                approved = true,
                                ok = true,
                                isSecret = false,
                                before = cond.initialBefore,
                                after = recheck.states[i],
                            )
                            waitResults +=
                                AgentStepResult(
                                    step = cond.stepIndex,
                                    target = cond.step.target,
                                    ref = cond.ref,
                                    ok = true,
                                )
                        }
                        return runStepsHoldingLock(
                            steps = steps,
                            startIndex = waitCount,
                            priorResults = waitResults,
                            waitedFor = waitedForSteps,
                        )
                    }
                }
            } finally {
                setActiveStep(null, null)
                if (!releasedEarly) unlockAct()
            }
        }
    }

    private suspend fun awaitConditions(
        watched: List<WatchedCondition>,
        deadlineMs: Long,
        budgetMs: Long,
    ): WaitOutcome {
        val initialCheck = evaluateWatchedConditions(watched)
        when (initialCheck) {
            is ConditionCheckResult.Satisfied -> return WaitOutcome.Satisfied
            is ConditionCheckResult.Failed ->
                return WaitOutcome.Failed(
                    initialCheck.condition,
                    initialCheck.isSecret,
                    initialCheck.message,
                )
            is ConditionCheckResult.StillWaiting -> {
                val remainingMs = deadlineMs - currentDeadlineClockMs()
                if (remainingMs <= 0L) {
                    return WaitOutcome.Failed(
                        condition = initialCheck.firstUnmet,
                        isSecret = false,
                        message = formatTimeoutMessage(initialCheck, budgetMs),
                    )
                }
                return suspendCancellableCoroutine { cont ->
                    var finished = false
                    var watchHandle: Disposable? = null
                    var cancelTimeout: (() -> Unit)? = null
                    var disposeHook: (() -> Unit)? = null
                    var lastCheckedVersion = window.currentSemanticsVersion
                    var pendingSemanticsCheck = false
                    var frameCheckScheduled = false

                    fun cleanup() {
                        watchHandle?.dispose()
                        watchHandle = null
                        cancelTimeout?.invoke()
                        cancelTimeout = null
                        disposeHook?.let { activeWaitCancels.remove(it) }
                        disposeHook = null
                    }

                    fun finish(outcome: WaitOutcome, deferToNextFrame: Boolean) {
                        if (finished) return
                        finished = true
                        cleanup()
                        if (!cont.isActive) return
                        if (deferToNextFrame) {
                            window.requestFrame {
                                if (cont.isActive) cont.resume(outcome)
                            }
                        } else {
                            cont.resume(outcome)
                        }
                    }

                    fun runCheck(fromPostDraw: Boolean) {
                        if (finished) return
                        if (disposed) {
                            finish(
                                WaitOutcome.Failed(
                                    watched[0],
                                    isSecret = false,
                                    message = "AgentBridge was disposed while waiting",
                                ),
                                deferToNextFrame = fromPostDraw,
                            )
                            return
                        }
                        when (val check = evaluateWatchedConditions(watched)) {
                            is ConditionCheckResult.Satisfied ->
                                finish(WaitOutcome.Satisfied, deferToNextFrame = fromPostDraw)
                            is ConditionCheckResult.Failed ->
                                finish(
                                    WaitOutcome.Failed(
                                        check.condition,
                                        check.isSecret,
                                        check.message,
                                    ),
                                    deferToNextFrame = fromPostDraw,
                                )
                            is ConditionCheckResult.StillWaiting -> {
                                if (currentDeadlineClockMs() >= deadlineMs) {
                                    finish(
                                        WaitOutcome.Failed(
                                            check.firstUnmet,
                                            isSecret = false,
                                            message = formatTimeoutMessage(check, budgetMs),
                                        ),
                                        deferToNextFrame = fromPostDraw,
                                    )
                                }
                            }
                        }
                    }

                    fun scheduleFrameCheck() {
                        if (frameCheckScheduled || finished) return
                        frameCheckScheduled = true
                        window.requestFrame {
                            frameCheckScheduled = false
                            if (finished || !pendingSemanticsCheck) return@requestFrame
                            pendingSemanticsCheck = false
                            lastCheckedVersion = window.currentSemanticsVersion
                            runCheck(fromPostDraw = false)
                        }
                    }

                    val hook: () -> Unit = {
                        finish(
                            WaitOutcome.Failed(
                                watched[0],
                                isSecret = false,
                                message = "AgentBridge was disposed while waiting",
                            ),
                            deferToNextFrame = false,
                        )
                    }
                    disposeHook = hook
                    activeWaitCancels += hook

                    cancelTimeout =
                        scheduleDeadlineCallback(remainingMs) {
                            if (finished) return@scheduleDeadlineCallback
                            when (val finalCheck = evaluateWatchedConditions(watched)) {
                                is ConditionCheckResult.Satisfied ->
                                    finish(WaitOutcome.Satisfied, deferToNextFrame = false)
                                is ConditionCheckResult.Failed ->
                                    finish(
                                        WaitOutcome.Failed(
                                            finalCheck.condition,
                                            finalCheck.isSecret,
                                            finalCheck.message,
                                        ),
                                        deferToNextFrame = false,
                                    )
                                is ConditionCheckResult.StillWaiting ->
                                    finish(
                                        WaitOutcome.Failed(
                                            finalCheck.firstUnmet,
                                            isSecret = false,
                                            message = formatTimeoutMessage(finalCheck, budgetMs),
                                        ),
                                        deferToNextFrame = false,
                                    )
                            }
                        }

                    watchHandle =
                        window.watch { frame ->
                            if (finished) return@watch
                            if (frame.semanticsVersion != lastCheckedVersion) {
                                if (frame.isPostDraw && !frame.layoutPending) {
                                    lastCheckedVersion = frame.semanticsVersion
                                    pendingSemanticsCheck = false
                                    runCheck(fromPostDraw = true)
                                } else {
                                    pendingSemanticsCheck = true
                                    scheduleFrameCheck()
                                }
                            } else if (
                                frame.isPostDraw && !frame.layoutPending && pendingSemanticsCheck
                            ) {
                                pendingSemanticsCheck = false
                                runCheck(fromPostDraw = true)
                            }
                        }

                    cont.invokeOnCancellation {
                        finished = true
                        cleanup()
                    }
                }
            }
        }
    }

    private fun evaluateWatchedConditions(watched: List<WatchedCondition>): ConditionCheckResult {
        val states = ArrayList<Map<AgentKey, AgentValue>>(watched.size)
        var firstUnmet: WatchedCondition? = null
        var firstUnmetInert = false
        var firstUnmetActual: AgentValue? = null

        var rootSnapshot: SemanticNode? = null
        for (cond in watched) {
            when (cond) {
                is WatchedCondition.Until -> {
                    val raw = window.nodeById(cond.nodeId)
                    if (raw == null || raw.isAgentHidden) {
                        return ConditionCheckResult.Failed(
                            condition = cond,
                            isSecret = false,
                            message = "${describeWatched(cond)} disappeared while waiting",
                        )
                    }
                    val comp = AgentSnapshotBuilder.buildSingle(raw)
                    if (comp == null) {
                        return ConditionCheckResult.Failed(
                            condition = cond,
                            isSecret = false,
                            message = "${describeWatched(cond)} disappeared while waiting",
                        )
                    }
                    if (isRedactedKey(comp, cond.action.key)) {
                        return ConditionCheckResult.Failed(
                            condition = cond,
                            isSecret = true,
                            message = "Can't inspect a secret (${describe(comp)})",
                        )
                    }
                    if (raw.isInert) {
                        if (firstUnmet == null) {
                            firstUnmet = cond
                            firstUnmetInert = true
                            firstUnmetActual = null
                        }
                        continue
                    }
                    val actual = readKey(comp, cond.action.key)
                    if (!evaluateCondition(actual, cond.action.op, cond.action.value)) {
                        if (firstUnmet == null) {
                            firstUnmet = cond
                            firstUnmetInert = false
                            firstUnmetActual = actual
                        }
                    } else if (firstUnmet == null) {
                        states += extractStateMap(comp)
                    }
                }
                is WatchedCondition.For -> {
                    val root = rootSnapshot ?: window.root().also { rootSnapshot = it }
                    val match = scanTreeForWaitFor(root, cond.action)
                    if (match.foundInertOnly) {
                        if (firstUnmet == null) {
                            firstUnmet = cond
                            firstUnmetInert = true
                            firstUnmetActual = null
                        }
                        continue
                    }
                    val satisfied = if (cond.action.absent) !match.foundActive else match.foundActive
                    if (!satisfied) {
                        if (firstUnmet == null) {
                            firstUnmet = cond
                            firstUnmetInert = false
                            firstUnmetActual = null
                        }
                    } else if (firstUnmet == null) {
                        states += emptyMap()
                    }
                }
            }
        }

        return if (firstUnmet == null) {
            ConditionCheckResult.Satisfied(states)
        } else {
            ConditionCheckResult.StillWaiting(firstUnmet, firstUnmetInert, firstUnmetActual)
        }
    }

    private data class WaitForScanResult(val foundActive: Boolean, val foundInertOnly: Boolean)

    private fun scanTreeForWaitFor(
        root: SemanticNode,
        action: AgentAction.WaitFor,
    ): WaitForScanResult {
        var foundActive = false
        var foundInert = false

        fun visit(node: SemanticNode) {
            if (foundActive) return
            // Skip agentSecret and agentHidden subtrees completely (zero secret oracles).
            if (node.isAgentHidden || node.isAgentSecret || node.isPassword) return

            val kindMatches =
                if (action.kind == null) {
                    true
                } else {
                    AgentSnapshotBuilder.buildSingle(node)?.kind == action.kind
                }
            val textMatches =
                if (action.text == null) {
                    true
                } else {
                    nodeMatchesFoldedText(node, action.text)
                }

            if (kindMatches && textMatches && (action.kind != null || node.id >= 0)) {
                if (node.isInert) {
                    foundInert = true
                } else {
                    foundActive = true
                    return
                }
            }
            for (child in node.children) {
                visit(child)
                if (foundActive) return
            }
        }

        visit(root)
        return WaitForScanResult(
            foundActive = foundActive,
            foundInertOnly = !foundActive && foundInert,
        )
    }

    private fun nodeMatchesFoldedText(node: SemanticNode, query: String): Boolean {
        if (AgentTextMatch.matches(node.text, query)) return true
        if (AgentTextMatch.matches(node.contentDescription, query)) return true
        if (AgentTextMatch.matches(node.fieldLabel, query)) return true
        if (AgentTextMatch.matches(node.paneTitle, query)) return true
        if (AgentTextMatch.matches(node.stateDescription, query)) return true
        if (AgentTextMatch.matches(node.error, query)) return true
        return false
    }

    private fun formatTimeoutMessage(
        unmet: ConditionCheckResult.StillWaiting,
        budgetMs: Long,
    ): String {
        return when (val cond = unmet.firstUnmet) {
            is WatchedCondition.Until ->
                if (unmet.inert) {
                    "Timed out after ${budgetMs}ms waiting for ${describeWatched(cond)}: target is inert under a modal"
                } else {
                    val actualDesc =
                        unmet.lastActual?.let { " (last value: ${formatValue(it)})" }.orEmpty()
                    "Timed out after ${budgetMs}ms waiting for ${cond.action.key.serialName} on " +
                        "${describeWatched(cond)} ${cond.action.op.symbol} ${formatValue(cond.action.value)}$actualDesc"
                }
            is WatchedCondition.For -> {
                val subject = describeWaitForPredicate(cond.action)
                if (unmet.inert) {
                    "Timed out after ${budgetMs}ms waiting for $subject: matching node is inert under a modal"
                } else if (cond.action.absent) {
                    "Timed out after ${budgetMs}ms waiting for $subject to disappear"
                } else {
                    "Timed out after ${budgetMs}ms waiting for $subject to appear"
                }
            }
        }
    }

    private fun describeWaitForPredicate(action: AgentAction.WaitFor): String =
        when {
            action.text != null && action.kind != null ->
                "${action.kind.serialName} matching \"${action.text}\""
            action.text != null -> "\"${action.text}\""
            action.kind != null -> "kind:${action.kind.serialName}"
            else -> "target"
        }

    private fun describeWatched(cond: WatchedCondition.Until): String =
        if (!cond.label.isNullOrBlank() && cond.label != REDACTED_TEXT) {
            "${cond.label} (${cond.ref})"
        } else {
            "${cond.kind.serialName} (${cond.ref})"
        }

    private fun failPreFlight(
        index: Int,
        step: AgentStep,
        ref: String?,
        label: String?,
        confirm: String?,
        isSecret: Boolean,
        before: Map<AgentKey, AgentValue>,
        message: String,
        totalSteps: Int,
    ): AgentActResult {
        emitAudit(
            step = step,
            ref = ref,
            label = label,
            confirm = confirm,
            approved = false,
            ok = false,
            isSecret = isSecret,
            before = before,
            after = before,
            error = message,
        )
        return AgentActResult(
            ok = false,
            results = listOf(AgentStepResult(index, step.target, ref, ok = false, message = message)),
            changes = emptyList(),
            error = AgentError(step = index, message = message, notRun = (totalSteps - 1).coerceAtLeast(0)),
        )
    }

    private fun failWaitCondition(
        cond: WatchedCondition,
        isSecret: Boolean,
        message: String,
        totalSteps: Int,
    ): AgentActResult =
        failPreFlight(
            index = cond.stepIndex,
            step = cond.step,
            ref = cond.ref,
            label = cond.label,
            confirm = cond.confirm,
            isSecret = isSecret,
            before = cond.initialBefore,
            message = message,
            totalSteps = totalSteps,
        )

    private suspend fun lockAct() {
        if (!actLocked) {
            actLocked = true
            return
        }
        val acquired = suspendCancellableCoroutine<Boolean> { cont ->
            val waiter = ActQueueWaiter(cont)
            actQueue.addLast(waiter)
            cont.invokeOnCancellation { actQueue.remove(waiter) }
        }
        check(acquired)
    }

    private suspend fun lockActWithDeadline(deadlineMs: Long): Boolean {
        if (!actLocked) {
            actLocked = true
            return true
        }
        val remainingMs = deadlineMs - currentDeadlineClockMs()
        if (remainingMs <= 0L) return false
        return suspendCancellableCoroutine { cont ->
            val waiter = ActQueueWaiter(cont)
            actQueue.addLast(waiter)
            val cancelTimer =
                scheduleDeadlineCallback(remainingMs) {
                    if (actQueue.remove(waiter) && cont.isActive) {
                        cont.resume(false)
                    }
                }
            waiter.cancelTimer = cancelTimer
            cont.invokeOnCancellation {
                cancelTimer()
                actQueue.remove(waiter)
            }
        }
    }

    private fun unlockAct() {
        while (actQueue.isNotEmpty()) {
            val next = actQueue.removeFirst()
            next.cancelTimer?.invoke()
            if (next.cont.isActive) {
                next.cont.resume(true) { _, _, _ -> unlockAct() }
                return
            }
        }
        actLocked = false
    }

    private data class StepOutcome(val result: AgentStepResult)

    private suspend fun executeStep(
        index: Int,
        step: AgentStep,
        waitedFor: List<AgentStep> = emptyList(),
    ): StepOutcome {
        // 0. Validate arguments before any mutation or policy call.
        // Redact SetText in pre-resolution audit records since we cannot yet prove the target isn't secret.
        val preResolutionSecret = step.action is AgentAction.SetText
        validateStepArguments(step)?.let { err ->
            return failStep(index, step, null, null, null, approved = false, isSecret = preResolutionSecret, before = emptyMap(), error = err)
        }

        // 1. Window-state & splash gating (pointer check runs after target resolution so direct touches name the target).
        checkWindowReady(targetNodeId = null, targetLabel = null, checkPointers = step.action is AgentAction.Back)?.let { err ->
            return failStep(index, step, null, null, null, approved = false, isSecret = preResolutionSecret, before = emptyMap(), error = err)
        }

        val screenBefore = captureAndRecord()
        val action = step.action

        // 2. Window-level Back action.
        if (action is AgentAction.Back) {
            setActiveStep(step, null)
            val request =
                AgentStepRequest(
                    step = step,
                    component = null,
                    confirm = null,
                    waitedFor = waitedFor,
                )
            val gateError = runPolicyGate(request, targetRef = null)
            if (gateError != null) {
                return failStep(index, step, null, null, null, approved = false, isSecret = false, before = emptyMap(), error = gateError)
            }
            val settleResult = runAndSettle { window.perform(-1, SemanticAction.Back) }
            if (!settleResult.performed) {
                val msg = "No back handler consumed back"
                emitAudit(step, null, null, null, approved = true, ok = false, isSecret = false, before = emptyMap(), after = emptyMap(), error = msg)
                return StepOutcome(AgentStepResult(index, step.target, null, ok = false, message = msg))
            }
            emitAudit(step, null, null, null, approved = true, ok = true, isSecret = false, before = emptyMap(), after = emptyMap())
            return StepOutcome(AgentStepResult(index, step.target, null, ok = true))
        }

        // 3. Target resolution over redacted view.
        val resolved = AgentResolver.resolve(step.target, screenBefore, tombstones)
        if (resolved is AgentResolver.Resolution.Failed) {
            return failStep(index, step, null, null, null, approved = false, isSecret = preResolutionSecret, before = emptyMap(), error = resolved.message)
        }
        var targetRecord = (resolved as AgentResolver.Resolution.Found).record

        // For Press(item != null) and non-Pager Select(item), resolve the child item inside the
        // container BEFORE policy so the child's own `agentConfirm`, `secret`, `disabled`, and
        // touch state govern `allow` and audit!
        var selectParentKind: AgentKind? = null
        val childItemQuery: String? =
            when {
                action is AgentAction.Press && action.item != null -> action.item
                action is AgentAction.Select && targetRecord.component.kind != AgentKind.Pager -> {
                    selectParentKind = targetRecord.component.kind
                    action.item
                }
                else -> null
            }
        if (childItemQuery != null) {
            val childRes = AgentResolver.resolveChildItem(targetRecord, childItemQuery, screenBefore)
            if (childRes is AgentResolver.Resolution.Failed) {
                return failStep(
                    index,
                    step,
                    targetRecord.component.ref,
                    targetRecord.component.label,
                    targetRecord.component.confirm,
                    approved = false,
                    isSecret = targetRecord.component.secret || preResolutionSecret,
                    before = extractStateMap(targetRecord.component),
                    error = childRes.message,
                )
            }
            targetRecord = (childRes as AgentResolver.Resolution.Found).record
        }

        var comp = targetRecord.component
        setActiveStep(redactStep(step, comp.secret), comp)
        val beforeState = extractStateMap(comp)

        // 4. Non-mutating Expect skips policy `allow`.
        if (action is AgentAction.Expect) {
            val expectErr = evaluateExpect(comp, action)
            return if (expectErr == null) {
                emitAudit(step, comp.ref, comp.label, comp.confirm, approved = true, ok = true, isSecret = comp.secret, before = beforeState, after = beforeState)
                StepOutcome(AgentStepResult(index, step.target, comp.ref, ok = true))
            } else {
                emitAudit(step, comp.ref, comp.label, comp.confirm, approved = true, ok = false, isSecret = comp.secret, before = beforeState, after = beforeState, error = expectErr)
                StepOutcome(AgentStepResult(index, step.target, comp.ref, ok = false, message = expectErr))
            }
        }

        // 5. Person-first check (naming the target when touched directly!).
        checkWindowReady(targetRecord.rawNode.id, comp.label ?: comp.ref)?.let { err ->
            return failStep(index, step, comp.ref, comp.label, comp.confirm, approved = false, isSecret = comp.secret, before = beforeState, error = err)
        }

        // 6. Disabled check before policy/mutation (except Dismiss which checks action availability).
        if (comp.disabled && action !is AgentAction.Dismiss) {
            val msg =
                if (comp.secret && action is AgentAction.SetText) {
                    "refused: ${describe(comp)} is disabled"
                } else {
                    "${describe(comp)} is disabled"
                }
            return failStep(index, step, comp.ref, comp.label, comp.confirm, approved = false, isSecret = comp.secret, before = beforeState, error = msg)
        }

        // 7. Policy `allow` gating (with post-allow settle and target re-check!).
        val request =
            AgentStepRequest(
                step = redactStep(step, comp.secret),
                component = comp,
                confirm = comp.confirm,
                waitedFor = waitedFor,
            )
        val gateError = runPolicyGate(request, targetRef = comp.ref)
        if (gateError != null) {
            return failStep(index, step, comp.ref, comp.label, comp.confirm, approved = false, isSecret = comp.secret, before = beforeState, error = gateError)
        }

        // Re-read target after policy `allow` (in case `allow` suspended and settled).
        if (policy.allow != null) {
            val refreshed = captureAndRecord()
            val recheck = refreshed.byRef[comp.ref]
            if (recheck == null) {
                val msg = "${describe(comp)} disappeared while waiting for approval"
                emitAudit(step, comp.ref, comp.label, comp.confirm, approved = true, ok = false, isSecret = comp.secret, before = beforeState, after = emptyMap(), error = msg)
                return StepOutcome(AgentStepResult(index, step.target, comp.ref, ok = false, message = msg))
            }
            if (recheck.rawNode.isInert) {
                val msg = "${describe(comp)} became inert while waiting for approval"
                emitAudit(step, comp.ref, comp.label, comp.confirm, approved = true, ok = false, isSecret = comp.secret, before = beforeState, after = extractStateMap(recheck.component), error = msg)
                return StepOutcome(AgentStepResult(index, step.target, comp.ref, ok = false, message = msg))
            }
            if (recheck.component.disabled && action !is AgentAction.Dismiss) {
                val msg = "${describe(comp)} became disabled while waiting for approval"
                emitAudit(step, comp.ref, comp.label, comp.confirm, approved = true, ok = false, isSecret = comp.secret, before = beforeState, after = extractStateMap(recheck.component), error = msg)
                return StepOutcome(AgentStepResult(index, step.target, comp.ref, ok = false, message = msg))
            }
            checkWindowReady(recheck.rawNode.id, recheck.component.label ?: recheck.component.ref)?.let { err ->
                emitAudit(step, comp.ref, comp.label, comp.confirm, approved = true, ok = false, isSecret = comp.secret, before = beforeState, after = extractStateMap(recheck.component), error = err)
                return StepOutcome(AgentStepResult(index, step.target, comp.ref, ok = false, message = err))
            }
            targetRecord = recheck
            comp = recheck.component
        }

        // 8. Dispatch action & verify read-back.
        val screenForAction = captureAndRecord()
        return dispatchAndReadBack(index, step, targetRecord, screenForAction, beforeState, selectParentKind)
    }

    private suspend fun runPolicyGate(request: AgentStepRequest, targetRef: String?): String? {
        val allowFn = policy.allow
        val confirm = request.confirm
        if (allowFn == null) {
            if (confirm != null) {
                val verb = actionVerb(request.step.action)
                val label = request.component?.label ?: request.step.target
                return "Needs a person: \"$confirm\". Ask them to $verb \"$label\" themselves."
            }
            return null
        }

        // Capture any animations started while `allow` is running (e.g. an approval sheet closing).
        val tracker = MotionCaptureWindow()
        val approved =
            try {
                allowFn(request)
            } catch (t: Throwable) {
                tracker.close()
                throw t
            }
        if (!approved) {
            tracker.close()
            return "The person said no to \"${confirm ?: request.step.target}\""
        }
        // Flush any reactive state changes made inside `allow` (e.g. closing an approval sheet/dialog)
        // so layout dirty flags and exit animations are captured before settling.
        flush()
        // Settle animations triggered while `allow` ran (e.g. approval sheet dismissing).
        tracker.settleAfterBlock(window, maxSettleFrames)
        return null
    }

    private suspend fun dispatchAndReadBack(
        index: Int,
        step: AgentStep,
        targetRecord: ComponentRecord,
        screenBefore: ResolvedScreen,
        beforeState: Map<AgentKey, AgentValue>,
        selectParentKind: AgentKind?,
    ): StepOutcome {
        val comp = targetRecord.component
        val node = targetRecord.rawNode
        val action = step.action

        fun finishOk(transformed: Boolean = false, message: String? = null): StepOutcome {
            val afterComp = captureAndRecord().byRef[comp.ref]?.component
            val afterState = afterComp?.let { extractStateMap(it) } ?: emptyMap()
            emitAudit(step, comp.ref, comp.label, comp.confirm, approved = true, ok = true, isSecret = comp.secret, before = beforeState, after = afterState)
            return StepOutcome(
                AgentStepResult(
                    step = index,
                    target = step.target,
                    ref = comp.ref,
                    ok = true,
                    transformed = transformed,
                    message = message,
                )
            )
        }

        fun finishFail(msg: String): StepOutcome {
            val afterComp = captureAndRecord().byRef[comp.ref]?.component
            val afterState = afterComp?.let { extractStateMap(it) } ?: emptyMap()
            emitAudit(step, comp.ref, comp.label, comp.confirm, approved = true, ok = false, isSecret = comp.secret, before = beforeState, after = afterState, error = msg)
            return StepOutcome(
                AgentStepResult(
                    step = index,
                    target = step.target,
                    ref = comp.ref,
                    ok = false,
                    message = msg,
                )
            )
        }

        return when (action) {
            is AgentAction.Press -> {
                val res = runAndSettle { window.perform(node.id, SemanticAction.Click) }
                if (!res.performed) finishFail("press on ${describe(comp)} is not supported")
                else finishOk()
            }
            is AgentAction.LongPress -> {
                val res = runAndSettle { window.perform(node.id, SemanticAction.LongClick) }
                if (!res.performed) finishFail("longPress on ${describe(comp)} is not supported")
                else finishOk()
            }
            is AgentAction.DoublePress -> {
                val res = runAndSettle { window.perform(node.id, SemanticAction.DoubleClick) }
                if (!res.performed) finishFail("doublePress on ${describe(comp)} is not supported")
                else finishOk()
            }
            is AgentAction.SetChecked -> {
                val current = comp.checked
                if (current == null) {
                    return finishFail("${describe(comp)} is not checkable")
                }
                if (current == action.checked) {
                    return finishOk() // Idempotent!
                }
                val res = runAndSettle { window.perform(node.id, SemanticAction.Click) }
                if (!res.performed) {
                    return finishFail("setChecked on ${describe(comp)} could not activate control")
                }
                val afterComp = captureAndRecord().byRef[comp.ref]?.component
                val afterChecked = afterComp?.checked
                if (afterChecked == action.checked) {
                    finishOk()
                } else {
                    val actualStr = if (afterChecked == true) "on" else "off"
                    val animNote = if (res.timedOut) " (target was still animating)" else ""
                    finishFail(
                        "setChecked on ${describe(comp)} didn't take: it is still $actualStr$animNote"
                    )
                }
            }
            is AgentAction.SetText -> {
                if (comp.kind != AgentKind.TextField) {
                    return finishFail("${describe(comp)} is not a textField")
                }
                if (node.isReadOnly) {
                    return finishFail("refused: ${describe(comp)} is read-only")
                }
                if (comp.secret) {
                    // Secret field: ZERO text read or comparison! Rely solely on perform + lastSetTextReverted.
                    val res = runAndSettle {
                        window.perform(node.id, SemanticAction.SetText(action.text, action.submit))
                    }
                    if (!res.performed || window.lastSetTextReverted) {
                        return finishFail("refused: ${describe(comp)} rejected the input")
                    }
                    return finishOk(message = "set")
                }
                val beforeText = (comp.value as? AgentValue.Text)?.value ?: ""
                val res = runAndSettle {
                    window.perform(node.id, SemanticAction.SetText(action.text, action.submit))
                }
                if (!res.performed) {
                    return finishFail("setText on ${describe(comp)} failed")
                }
                if (window.lastSetTextReverted) {
                    return finishFail("setText on ${describe(comp)} was refused")
                }
                val afterComp = captureAndRecord().byRef[comp.ref]?.component
                if (afterComp == null) {
                    return if (action.submit) finishOk(message = "submitted")
                    else finishFail("setText on ${describe(comp)}: field disappeared")
                }
                val afterText = (afterComp.value as? AgentValue.Text)?.value ?: ""
                when {
                    afterText == action.text -> finishOk()
                    afterText != beforeText ->
                        finishOk(transformed = true, message = "transformed to \"$afterText\"")
                    else -> {
                        val animNote = if (res.timedOut) " (target was still animating)" else ""
                        finishFail(
                            "setText on ${describe(comp)} didn't take: value is still \"$afterText\"$animNote"
                        )
                    }
                }
            }
            is AgentAction.SetNumber -> {
                if (!node.isRangeAdjustable || comp.min == null || comp.max == null) {
                    return finishFail("${describe(comp)} is not an adjustable slider")
                }
                val expected = expectedSnapped(action.value, comp.min, comp.max, comp.step ?: 0.0)
                val res = runAndSettle {
                    window.perform(node.id, SemanticAction.SetProgress(action.value.toFloat()))
                }
                if (!res.performed) {
                    return finishFail("setNumber on ${describe(comp)} failed")
                }
                val afterComp = captureAndRecord().byRef[comp.ref]?.component
                val actual = (afterComp?.value as? AgentValue.Number)?.value
                val span = (comp.max - comp.min).coerceAtLeast(0.0)
                val tol = 1e-4 * max(1.0, span)
                if (actual != null && abs(actual - expected) <= tol) {
                    finishOk()
                } else {
                    val animNote = if (res.timedOut) " (target was still animating)" else ""
                    finishFail(
                        "setNumber on ${describe(comp)} didn't take: expected $expected, got $actual$animNote"
                    )
                }
            }
            is AgentAction.SetRange -> {
                if (!node.isRangeBoundsAdjustable || comp.min == null || comp.max == null) {
                    return finishFail("${describe(comp)} is not an adjustable rangeSlider")
                }
                val expStart = expectedSnapped(action.start, comp.min, comp.max, comp.step ?: 0.0)
                val expEnd = expectedSnapped(action.end, comp.min, comp.max, comp.step ?: 0.0)
                val res = runAndSettle {
                    window.perform(
                        node.id,
                        SemanticAction.SetRange(action.start.toFloat(), action.end.toFloat()),
                    )
                }
                if (!res.performed) {
                    return finishFail("setRange on ${describe(comp)} failed")
                }
                val afterComp = captureAndRecord().byRef[comp.ref]?.component
                val actualStart = (afterComp?.value as? AgentValue.Number)?.value
                val actualEnd = afterComp?.rangeEnd
                val span = (comp.max - comp.min).coerceAtLeast(0.0)
                val tol = 1e-4 * max(1.0, span)
                if (
                    actualStart != null &&
                        actualEnd != null &&
                        abs(actualStart - expStart) <= tol &&
                        abs(actualEnd - expEnd) <= tol
                ) {
                    finishOk()
                } else {
                    val animNote = if (res.timedOut) " (target was still animating)" else ""
                    finishFail(
                        "setRange on ${describe(comp)} didn't take: expected $expStart..$expEnd, got $actualStart..$actualEnd$animNote"
                    )
                }
            }
            is AgentAction.Select -> {
                if (comp.kind == AgentKind.Pager) {
                    val count = comp.count ?: 0
                    val targetPage = resolvePagerPage(comp, action.item, count)
                        ?: return finishFail("No page matching \"${action.item}\" in ${describe(comp)}")
                    val res = runAndSettle {
                        window.perform(node.id, SemanticAction.SelectPage(targetPage))
                    }
                    if (!res.performed) {
                        return finishFail("select on ${describe(comp)} failed")
                    }
                    val afterNode = captureAndRecord().allNodesById[node.id]
                    if (afterNode?.pagerCurrentPage == targetPage) {
                        finishOk()
                    } else {
                        val animNote = if (res.timedOut) " (target was still animating)" else ""
                        finishFail(
                            "select on ${describe(comp)} didn't take: current page is ${afterNode?.pagerCurrentPage}$animNote"
                        )
                    }
                } else {
                    // Non-Pager Select already resolved `targetRecord` to the child item in Step 3
                    // so policy gating, confirm marks, and disabled checks ran against the item.
                    val alreadySelected = comp.selected == true || comp.checked == true
                    if (alreadySelected) {
                        return finishOk()
                    }
                    val res = runAndSettle {
                        window.perform(node.id, SemanticAction.Click)
                    }
                    if (!res.performed) {
                        return finishFail("select(\"${action.item}\") on ${describe(comp)} failed")
                    }
                    // For menus, clicking an item normally dismisses the menu; for tabs/radios, verify selected/checked.
                    if (selectParentKind == AgentKind.Menu) {
                        finishOk()
                    } else {
                        val afterItem = captureAndRecord().byRef[comp.ref]?.component
                        if (afterItem != null && (afterItem.selected == true || afterItem.checked == true)) {
                            finishOk()
                        } else {
                            val animNote = if (res.timedOut) " (target was still animating)" else ""
                            finishFail(
                                "select(\"${action.item}\") on ${describe(comp)} didn't take$animNote"
                            )
                        }
                    }
                }
            }
            is AgentAction.Expand -> {
                if (comp.expanded == true) return finishOk()
                val res = runAndSettle { window.perform(node.id, SemanticAction.Expand) }
                if (!res.performed) {
                    return finishFail("expand on ${describe(comp)} is not available")
                }
                val afterComp = captureAndRecord().byRef[comp.ref]?.component
                if (afterComp?.expanded == true) {
                    finishOk()
                } else {
                    val animNote = if (res.timedOut) " (target was still animating)" else ""
                    finishFail("expand on ${describe(comp)} didn't take$animNote")
                }
            }
            is AgentAction.Collapse -> {
                if (comp.expanded == false) return finishOk()
                val res = runAndSettle { window.perform(node.id, SemanticAction.Collapse) }
                if (!res.performed) {
                    return finishFail("collapse on ${describe(comp)} is not available")
                }
                val afterComp = captureAndRecord().byRef[comp.ref]?.component
                if (afterComp?.expanded == false) {
                    finishOk()
                } else {
                    val animNote = if (res.timedOut) " (target was still animating)" else ""
                    finishFail("collapse on ${describe(comp)} didn't take$animNote")
                }
            }
            is AgentAction.Dismiss -> {
                val res = runAndSettle { window.perform(node.id, SemanticAction.Dismiss) }
                if (!res.performed) {
                    return finishFail("dismiss on ${describe(comp)} is not available")
                }
                val afterRec = captureAndRecord().byRef[comp.ref]
                if (afterRec == null || afterRec.rawNode.isInert) {
                    finishOk()
                } else {
                    val animNote = if (res.timedOut) " (target was still animating)" else ""
                    finishFail("dismiss on ${describe(comp)} didn't close the pane$animNote")
                }
            }
            is AgentAction.ScrollTo -> {
                if (!node.isScrollable && !node.canScrollForward && !node.canScrollBackward) {
                    // Item might already be composed in a non-scrollable short list!
                    val existing = AgentResolver.resolveChildItem(targetRecord, action.item, screenBefore)
                    if (existing is AgentResolver.Resolution.Found) return finishOk()
                    return finishFail("${describe(comp)} is not scrollable and does not contain \"${action.item}\"")
                }
                var currentScreen = screenBefore
                var currentRec = targetRecord
                var stepsDone = 0
                while (stepsDone < MAX_SCROLL_VIEWPORTS) {
                    val found = AgentResolver.resolveChildItem(currentRec, action.item, currentScreen)
                    if (found is AgentResolver.Resolution.Found) {
                        return finishOk()
                    }
                    if (window.activePointers > 0) {
                        return finishFail("Stopped scrolling: someone is touching the screen")
                    }
                    if (window.isBackGestureInProgress) {
                        return finishFail("Stopped scrolling: someone is performing a back gesture")
                    }
                    val res = runAndSettle {
                        window.perform(currentRec.rawNode.id, SemanticAction.ScrollForward)
                    }
                    if (!res.performed) break
                    stepsDone++
                    currentScreen = captureAndRecord()
                    currentRec = currentScreen.byRef[comp.ref] ?: break
                }
                // Final check at the end of scroll.
                val finalCheck = AgentResolver.resolveChildItem(currentRec, action.item, currentScreen)
                if (finalCheck is AgentResolver.Resolution.Found) {
                    finishOk()
                } else {
                    finishFail(
                        "Item \"${action.item}\" not found in ${describe(comp)} after scrolling $stepsDone viewports"
                    )
                }
            }
            is AgentAction.Perform -> {
                val res = runAndSettle {
                    window.perform(node.id, SemanticAction.Custom(action.name))
                }
                if (!res.performed) {
                    finishFail("Custom action \"${action.name}\" on ${describe(comp)} is not available")
                } else {
                    finishOk()
                }
            }
            is AgentAction.Back,
            is AgentAction.Expect,
            is AgentAction.WaitUntil,
            is AgentAction.WaitFor -> finishFail("Unsupported action ${action::class.simpleName}")
        }
    }

    private fun validateStepArguments(step: AgentStep): String? =
        when (val a = step.action) {
            is AgentAction.SetNumber ->
                if (!a.value.isFinite()) "setNumber value must be finite" else null
            is AgentAction.SetRange ->
                when {
                    !a.start.isFinite() || !a.end.isFinite() -> "setRange bounds must be finite"
                    a.start > a.end -> "setRange start (${a.start}) must not exceed end (${a.end})"
                    else -> null
                }
            is AgentAction.Select ->
                if (a.item.isBlank()) "select item must not be blank" else null
            is AgentAction.ScrollTo ->
                if (a.item.isBlank()) "scrollTo item must not be blank" else null
            is AgentAction.Perform ->
                if (a.name.isBlank()) "perform action name must not be blank" else null
            is AgentAction.WaitUntil ->
                when {
                    a.value is AgentValue.Number && !a.value.value.isFinite() ->
                        "waitUntil numeric value must be finite"
                    !AgentToolsCodec.isValidWaitValue(a.op, a.value) ->
                        when (a.op) {
                            AgentOp.Contains ->
                                "waitUntil 'contains' operator requires a text value"
                            else ->
                                "waitUntil '${a.op.symbol}' operator requires a finite numeric value"
                        }
                    else -> null
                }
            is AgentAction.WaitFor ->
                if (a.text.isNullOrBlank() && a.kind == null) {
                    "waitFor requires at least one of 'text' or 'kind'"
                } else {
                    null
                }
            else -> null
        }

    private fun checkWindowReady(
        targetNodeId: Int?,
        targetLabel: String?,
        checkPointers: Boolean = true,
    ): String? {
        if (window.inputBlocked) {
            return "Splash screen is blocking input"
        }
        if (!window.isWindowActive && !policy.actWhenInactive) {
            return "Window is not active (set AgentPolicy(actWhenInactive = true) to act in the background)"
        }
        if (window.isBackGestureInProgress) {
            return "Someone is performing a back gesture"
        }
        if (checkPointers && window.activePointers > 0) {
            if (targetNodeId != null && window.isNodeTouched(targetNodeId)) {
                return "Someone is using ${targetLabel ?: "c$targetNodeId"}"
            }
            return "Someone is touching the screen"
        }
        return null
    }

    private fun isRedactedKey(comp: AgentComponent, key: AgentKey): Boolean =
        comp.secret &&
            (key == AgentKey.Value ||
                key == AgentKey.Checked ||
                key == AgentKey.Selected ||
                key == AgentKey.Expanded ||
                key == AgentKey.Error)

    private fun evaluateExpect(comp: AgentComponent, action: AgentAction.Expect): String? {
        if (isRedactedKey(comp, action.key)) {
            return "Can't inspect a secret (${describe(comp)})"
        }
        val actual = readKey(comp, action.key)
        return if (valuesMatch(actual, action.value)) {
            null
        } else {
            "Expected ${action.key.serialName} on ${describe(comp)} to be ${formatValue(action.value)}, but was ${formatValue(actual)}"
        }
    }

    private fun evaluateCondition(
        actual: AgentValue,
        op: AgentOp,
        expected: AgentValue,
    ): Boolean =
        when (op) {
            AgentOp.Eq -> valuesMatch(actual, expected)
            AgentOp.Ne -> !valuesMatch(actual, expected)
            AgentOp.Lt ->
                actual is AgentValue.Number &&
                    expected is AgentValue.Number &&
                    actual.value < expected.value - numericTolerance(expected.value)
            AgentOp.Le ->
                actual is AgentValue.Number &&
                    expected is AgentValue.Number &&
                    actual.value <= expected.value + numericTolerance(expected.value)
            AgentOp.Gt ->
                actual is AgentValue.Number &&
                    expected is AgentValue.Number &&
                    actual.value > expected.value + numericTolerance(expected.value)
            AgentOp.Ge ->
                actual is AgentValue.Number &&
                    expected is AgentValue.Number &&
                    actual.value >= expected.value - numericTolerance(expected.value)
            AgentOp.Contains ->
                actual is AgentValue.Text &&
                    expected is AgentValue.Text &&
                    actual.value.contains(expected.value)
        }

    private fun numericTolerance(reference: Double): Double = 1e-4 * max(1.0, abs(reference))

    private fun readKey(comp: AgentComponent, key: AgentKey): AgentValue =
        when (key) {
            AgentKey.Value ->
                if (comp.secret) AgentValue.Text(REDACTED_TEXT) else (comp.value ?: AgentValue.Null)
            AgentKey.Checked -> comp.checked?.let { AgentValue.Bool(it) } ?: AgentValue.Null
            AgentKey.Selected -> {
                if (comp.selected != null) AgentValue.Bool(comp.selected)
                else comp.items.firstOrNull { it.selected }?.let { AgentValue.Text(it.label) }
                    ?: AgentValue.Null
            }
            AgentKey.Expanded -> comp.expanded?.let { AgentValue.Bool(it) } ?: AgentValue.Null
            AgentKey.Disabled -> AgentValue.Bool(comp.disabled)
            AgentKey.Error ->
                if (comp.secret) AgentValue.Text(REDACTED_TEXT)
                else comp.error?.let { AgentValue.Text(it) } ?: AgentValue.Null
        }

    private fun valuesMatch(actual: AgentValue, expected: AgentValue): Boolean =
        when {
            actual is AgentValue.Number && expected is AgentValue.Number ->
                abs(actual.value - expected.value) <= numericTolerance(expected.value)
            else -> actual == expected
        }

    private fun extractStateMap(comp: AgentComponent): Map<AgentKey, AgentValue> {
        val map = LinkedHashMap<AgentKey, AgentValue>()
        map[AgentKey.Value] = readKey(comp, AgentKey.Value)
        if (comp.checked != null) map[AgentKey.Checked] = readKey(comp, AgentKey.Checked)
        if (comp.selected != null || comp.items.isNotEmpty()) {
            map[AgentKey.Selected] = readKey(comp, AgentKey.Selected)
        }
        if (comp.expanded != null) map[AgentKey.Expanded] = readKey(comp, AgentKey.Expanded)
        map[AgentKey.Disabled] = AgentValue.Bool(comp.disabled)
        if (comp.error != null) map[AgentKey.Error] = readKey(comp, AgentKey.Error)
        return map
    }

    private fun diffRedactedScreens(
        before: ResolvedScreen,
        after: ResolvedScreen,
        origin: ChangeOrigin = ChangeOrigin.Agent,
    ): List<AgentChange> {
        val changes = ArrayList<AgentChange>()
        val keys =
            listOf(
                AgentKey.Value,
                AgentKey.Checked,
                AgentKey.Selected,
                AgentKey.Expanded,
                AgentKey.Disabled,
                AgentKey.Error,
            )
        for ((ref, afterRec) in after.byRef) {
            val afterComp = afterRec.component
            val beforeComp = before.byRef[ref]?.component
            if (beforeComp == null) continue
            for (k in keys) {
                val b = readKey(beforeComp, k)
                val a = readKey(afterComp, k)
                if (b != a) {
                    changes +=
                        AgentChange(
                            ref = ref,
                            label = afterComp.label,
                            kind = afterComp.kind,
                            key = k,
                            before = b,
                            after = a,
                            origin = origin,
                        )
                }
            }
        }
        return changes
    }

    private fun setActiveStep(step: AgentStep?, component: AgentComponent?) {
        activeStepSignal.value = step
        activeComponentSignal.value = component
        flush()
    }

    private suspend inline fun <T> onUiThread(crossinline block: suspend () -> T): T {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        return if (mainLooper == null || Looper.myLooper() === mainLooper) {
            block()
        } else {
            withContext(UiThread.dispatcher) { block() }
        }
    }

    private fun startSubscriberWatch() {
        lastSettledScreen = captureAndRecord()
        lastObservedOriginSeq = window.originSeq
        lastObservedSemanticsVersion = -1L
        pendingChangeOrigin = ChangeOrigin.App
        subscriberActiveMotions.clear()
        subscriberDirty = false
        settleCheckScheduled = false

        motionStopObserving =
            MotionSpi.observe { token, running, _ ->
                latchWindowOrigin()
                if (running) {
                    subscriberActiveMotions += token
                } else {
                    subscriberActiveMotions.remove(token)
                    if (subscriberActiveMotions.isEmpty()) {
                        subscriberDirty = true
                        scheduleSettleCheck()
                    }
                }
            }

        watchDisposable =
            window.watch { frame: SemanticFrame ->
                latchWindowOrigin()
                if (frame.semanticsVersion != lastObservedSemanticsVersion) {
                    lastObservedSemanticsVersion = frame.semanticsVersion
                    subscriberDirty = true
                }
                if (frame.isPostDraw) {
                    if (
                        !frame.layoutPending &&
                            window.activePointers == 0 &&
                            subscriberActiveMotions.isEmpty()
                    ) {
                        if (subscriberDirty || pendingChangeOrigin != ChangeOrigin.App) {
                            flushSettledSubscriberDiff()
                        }
                    } else if (subscriberDirty) {
                        scheduleSettleCheck()
                    }
                } else {
                    scheduleSettleCheck()
                }
            }
    }

    private fun stopSubscriberWatch() {
        watchDisposable?.dispose()
        watchDisposable = null
        motionStopObserving?.invoke()
        motionStopObserving = null
        subscriberActiveMotions.clear()
        lastSettledScreen = null
        lastObservedSemanticsVersion = -1L
        pendingChangeOrigin = ChangeOrigin.App
        subscriberDirty = false
        settleCheckScheduled = false
    }

    private fun latchWindowOrigin() {
        val seq = window.originSeq
        if (seq != lastObservedOriginSeq) {
            lastObservedOriginSeq = seq
            pendingChangeOrigin = window.lastNonAppOrigin
        }
    }

    private fun scheduleSettleCheck() {
        if (settleCheckScheduled || subscribers.isEmpty() || disposed) return
        settleCheckScheduled = true
        window.requestFrame {
            settleCheckScheduled = false
            if (subscribers.isEmpty() || disposed) return@requestFrame
            latchWindowOrigin()
            if (
                !window.isLayoutPending &&
                    window.activePointers == 0 &&
                    subscriberActiveMotions.isEmpty()
            ) {
                if (subscriberDirty || pendingChangeOrigin != ChangeOrigin.App) {
                    flushSettledSubscriberDiff()
                }
            } else if (
                subscriberDirty ||
                    subscriberActiveMotions.isNotEmpty() ||
                    window.activePointers > 0
            ) {
                scheduleSettleCheck()
            }
        }
    }

    private fun flushSettledSubscriberDiff(overrideScreen: ResolvedScreen? = null) {
        subscriberDirty = false
        latchWindowOrigin()
        val origin = pendingChangeOrigin
        pendingChangeOrigin = ChangeOrigin.App
        val previous = lastSettledScreen
        val current = overrideScreen ?: captureAndRecord()
        lastSettledScreen = current
        if (previous == null || subscribers.isEmpty()) return
        val changes = diffRedactedScreens(previous, current, origin)
        if (changes.isEmpty()) return
        val snapshotListeners = subscribers.toTypedArray()
        for (change in changes) {
            for (listener in snapshotListeners) {
                listener(change)
            }
        }
    }

    private fun resolvePagerPage(comp: AgentComponent, item: String, count: Int): Int? {
        if (count <= 0) return null
        val trimmed = item.trim()
        trimmed.toIntOrNull()?.let { idx -> if (idx in 0 until count) return idx }
        val matches =
            comp.items.filter {
                AgentTextMatch.matches(it.label, trimmed) || it.value == trimmed
            }
        return if (matches.size == 1) matches[0].value.toIntOrNull() else null
    }

    private fun expectedSnapped(raw: Double, min: Double, max: Double, step: Double): Double {
        if (max <= min) return min
        val clamped = raw.coerceIn(min, max)
        if (step <= 0.0) return clamped
        val idx = round((clamped - min) / step)
        val snapped = (min + idx * step).coerceIn(min, max)
        return if (abs(snapped - max) <= step * 1e-4) max else snapped
    }

    private fun captureAndRecord(): ResolvedScreen {
        val screen = AgentSnapshotBuilder.build(window.root())
        for (c in screen.components) {
            val safeLabel = c.label?.takeIf { it != REDACTED_TEXT } ?: c.kind.serialName
            tombstones[c.ref] = safeLabel
        }
        return screen
    }

    private fun redactStep(step: AgentStep, isSecret: Boolean): AgentStep =
        if (!isSecret) {
            step
        } else {
            when (val a = step.action) {
                is AgentAction.SetText ->
                    step.copy(action = AgentAction.SetText(REDACTED_TEXT, a.submit))
                is AgentAction.Expect ->
                    step.copy(action = a.copy(value = AgentValue.Text(REDACTED_TEXT)))
                is AgentAction.WaitUntil ->
                    step.copy(action = a.copy(value = AgentValue.Text(REDACTED_TEXT)))
                else -> step
            }
        }

    private fun failStep(
        index: Int,
        step: AgentStep,
        ref: String?,
        label: String?,
        confirm: String?,
        approved: Boolean,
        isSecret: Boolean,
        before: Map<AgentKey, AgentValue>,
        error: String,
    ): StepOutcome {
        emitAudit(step, ref, label, confirm, approved = approved, ok = false, isSecret = isSecret, before = before, after = before, error = error)
        return StepOutcome(AgentStepResult(index, step.target, ref, ok = false, message = error))
    }

    private fun emitAudit(
        step: AgentStep,
        ref: String?,
        label: String?,
        confirm: String?,
        approved: Boolean,
        ok: Boolean,
        isSecret: Boolean,
        before: Map<AgentKey, AgentValue>,
        after: Map<AgentKey, AgentValue>,
        error: String? = null,
    ) {
        policy.onStep?.invoke(
            AgentStepRecord(
                step = redactStep(step, isSecret),
                ref = ref,
                label = label,
                confirm = confirm,
                approved = approved,
                ok = ok,
                before = before,
                after = after,
                error = error,
            )
        )
    }

    private data class SettleOutcome(val performed: Boolean, val timedOut: Boolean)

    private suspend fun runAndSettle(action: () -> Boolean): SettleOutcome {
        val tracker = MotionCaptureWindow()
        val performed =
            try {
                action()
            } catch (t: Throwable) {
                tracker.close()
                throw t
            }
        if (!performed) {
            tracker.close()
            return SettleOutcome(performed = false, timedOut = false)
        }
        val timedOut = tracker.settleAfterBlock(window, maxSettleFrames)
        return SettleOutcome(performed = true, timedOut = timedOut)
    }

    /**
     * Tracks finite spring animations touched during an action (and through its subsequent layout
     * passes) via `@CrowMotionSpi`, waiting until every touched spring stops or the scaled cap
     * expires (AGENT-BRIDGE.md §6).
     */
    private class MotionCaptureWindow {
        private val active = LinkedHashSet<Any>()
        private val inFlightBefore = HashSet<Any>()
        private var blockDone = false
        private var startedSinceCheck = false
        private var closed = false
        private val observer = MotionObserver { token, running, retarget ->
            if (running) {
                // A retarget after the block, of an animation this window never saw start, was
                // in flight before the step: app work such as a timed fade moving a slider
                // thumb every frame. Counting it would hold the step until that work ends.
                if (token in inFlightBefore || (blockDone && retarget && token !in active)) {
                    inFlightBefore += token
                    return@MotionObserver
                }
                active += token
                startedSinceCheck = true
            } else {
                active.remove(token)
                inFlightBefore.remove(token)
            }
        }
        private val stopObserving: () -> Unit = MotionSpi.observe(observer)

        fun close() {
            if (!closed) {
                closed = true
                stopObserving()
            }
        }

        suspend fun settleAfterBlock(window: SemanticWindow, maxFrames: Int): Boolean {
            blockDone = true
            try {
                val timeScale = Motion.timeScale
                if (timeScale <= 0f || Motion.clock == null) {
                    // Animations disabled or no frame clock: settle layout passes cleanly.
                    var layoutFrames = 0
                    while (window.isLayoutPending && layoutFrames < 10) {
                        currentCoroutineContext().ensureActive()
                        awaitFrame(window)
                        layoutFrames++
                    }
                    return false
                }
                if (!window.isLayoutPending && active.isEmpty() && !startedSinceCheck) {
                    return false
                }
                val capMs = ((3_000.0 / timeScale.toDouble()).toLong()).coerceIn(100L, 30_000L)
                val deadlineNanos = System.nanoTime() + capMs * 1_000_000L
                var frames = 0
                var captureOpen = true

                while (frames < maxFrames && System.nanoTime() < deadlineNanos) {
                    currentCoroutineContext().ensureActive()
                    startedSinceCheck = false
                    val layoutPending = awaitFrameEnd(window)
                    val started = startedAtFrameEnd
                    frames++
                    if (captureOpen && !layoutPending && !started) {
                        captureOpen = false
                    }
                    if (!captureOpen && active.isEmpty() && !layoutPending) {
                        return false
                    }
                }
                return active.isNotEmpty()
            } finally {
                close()
            }
        }

        private suspend fun awaitFrame(window: SemanticWindow) {
            suspendCancellableCoroutine<Unit> { cont ->
                window.requestFrame {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }

        /** [startedSinceCheck] as sampled by the last [awaitFrameEnd]. */
        private var startedAtFrameEnd = false

        /**
         * Waits for the next frame and returns whether a layout was still pending once that frame
         * had laid out and drawn, sampling [startedSinceCheck] at the same moment.
         *
         * The sample is taken inside the frame, not when this coroutine resumes. On a device the
         * resume is dispatched after the frame, behind the reactive flush of app writes made during
         * it (a timed fade moving a slider). That flush requests the next frame's layout, so a
         * sample at resume would see a layout pending on every frame for as long as the app work
         * runs, and the step would wait for it.
         */
        private suspend fun awaitFrameEnd(window: SemanticWindow): Boolean =
            suspendCancellableCoroutine { cont ->
                var watch: Disposable? = null
                fun finish(layoutPending: Boolean) {
                    watch?.dispose()
                    watch = null
                    startedAtFrameEnd = startedSinceCheck
                    if (cont.isActive) cont.resume(layoutPending)
                }
                cont.invokeOnCancellation {
                    watch?.dispose()
                    watch = null
                }
                window.requestFrame {
                    if (!cont.isActive) return@requestFrame
                    if (!window.isLayoutPending) {
                        finish(layoutPending = false)
                        return@requestFrame
                    }
                    // This frame lays out next: judge it once it has drawn.
                    watch = window.watch { frame -> if (frame.isPostDraw) finish(window.isLayoutPending) }
                    // A frame that never draws (window hidden) falls back to the next frame.
                    window.requestFrame { if (watch != null) finish(window.isLayoutPending) }
                }
            }
    }

    private fun actionVerb(action: AgentAction): String =
        when (action) {
            is AgentAction.Press -> "press"
            is AgentAction.LongPress -> "long-press"
            is AgentAction.DoublePress -> "double-press"
            is AgentAction.SetChecked -> if (action.checked) "turn on" else "turn off"
            is AgentAction.SetText -> "fill in"
            is AgentAction.SetNumber -> "adjust"
            is AgentAction.SetRange -> "adjust"
            is AgentAction.Select -> "select"
            is AgentAction.Expand -> "expand"
            is AgentAction.Collapse -> "collapse"
            is AgentAction.Dismiss -> "dismiss"
            is AgentAction.ScrollTo -> "scroll"
            is AgentAction.Perform -> action.name
            is AgentAction.Back -> "go back"
            is AgentAction.Expect -> "check"
            is AgentAction.WaitUntil -> "wait for"
            is AgentAction.WaitFor -> "wait for"
        }

    private fun describe(c: AgentComponent): String =
        if (!c.label.isNullOrBlank() && c.label != REDACTED_TEXT) "${c.label} (${c.ref})"
        else "${c.kind.serialName} (${c.ref})"

    private fun formatValue(v: AgentValue): String =
        when (v) {
            is AgentValue.Text -> "\"${v.value}\""
            is AgentValue.Number -> v.value.toString()
            is AgentValue.Bool -> v.value.toString()
            AgentValue.Null -> "null"
        }

    private companion object {
        private const val MAX_TOMBSTONES = 500
        private const val MAX_SCROLL_VIEWPORTS = 50
        private const val MAX_SETTLE_FRAMES = 600

        private val wallClockScheduler: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "crow-agent-bridge-deadline").apply { isDaemon = true }
            }
        }
    }
}
