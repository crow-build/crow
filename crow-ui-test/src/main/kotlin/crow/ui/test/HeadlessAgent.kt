package crow.ui.test

import crow.agent.bridge.AgentActResult
import crow.agent.bridge.AgentBridge
import crow.agent.bridge.AgentKind
import crow.agent.bridge.AgentSnapshot
import crow.agent.bridge.AgentStep
import crow.agent.bridge.agentBridge
import crow.agent.bridge.createPrivateAgentBridge
import crow.ui.CrowSemanticsSpi
import crow.ui.Role
import crow.ui.SemanticNode
import crow.ui.SemanticNodeKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * Returns a [HeadlessAgent] bound to this [HeadlessApp]'s window (AGENT-BRIDGE.md §9).
 *
 * Uses the screen's installed [AgentBridge] when the mounted UI called `installAgentBridge(...)`,
 * or falls back to a private bridge with the default restrictive policy (no `allow` hook).
 */
public fun HeadlessApp.agent(): HeadlessAgent {
    val bridge = semanticWindow.agentBridge ?: createPrivateAgentBridge(semanticWindow)
    return HeadlessAgent(this, bridge)
}

/**
 * Synchronous and handle-based driver for operating an [AgentBridge] inside a [headless] test.
 *
 * - Use [act] for ordinary steps whose policy does not suspend waiting for test interaction. It
 *   advances [HeadlessApp.frame] deterministically until animations settle and returns the
 *   [AgentActResult].
 * - Use [start] when the installed [crow.agent.bridge.AgentPolicy.allow] hook suspends waiting on
 *   an in-app approval dialog or sheet that the test itself must tap.
 */
public class HeadlessAgent internal constructor(
    private val app: HeadlessApp,
    /** The underlying [AgentBridge] being driven. */
    public val bridge: AgentBridge,
) {
    /** Returns a redacted, paginated snapshot of the window's active semantic components. */
    public fun snapshot(from: Int = 0): AgentSnapshot = bridge.snapshot(from)

    /** Queries the redacted snapshot by optional [text], [within], and [kind]. */
    public fun query(
        text: String? = null,
        within: String? = null,
        kind: AgentKind? = null,
        from: Int = 0,
    ): AgentSnapshot = bridge.query(text = text, within = within, kind = kind, from = from)

    /**
     * Runs [steps] on [bridge], advancing [HeadlessApp.frame] until every step settles and
     * returning the final [AgentActResult].
     *
     * Throws [IllegalStateException] if `act` suspends with no pending frames (for example, inside
     * a suspending `AgentPolicy.allow` waiting for test input) and points the caller to [start].
     */
    public fun act(steps: List<AgentStep>): AgentActResult {
        val handle = start(steps)
        return handle.result(failOnIdleSuspension = true)
    }

    /** Convenience vararg overload of [act]. */
    public fun act(vararg steps: AgentStep): AgentActResult = act(steps.toList())

    /**
     * Starts [steps] on [bridge] and drains the initial frame without blocking on a suspending
     * `AgentPolicy.allow`. Drive the UI (for example `app.tap("Approve")`), then call
     * [HeadlessActHandle.result] to finish stepping and read the result.
     */
    public fun start(steps: List<AgentStep>): HeadlessActHandle {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Unconfined)
        val deferred = scope.async(Dispatchers.Unconfined) { bridge.act(steps) }
        // Flush any immediate synchronous state changes (such as opening an approval sheet).
        if (!deferred.isCompleted) {
            app.frame(dtMillis = 0L)
        }
        return HeadlessActHandle(app, job, deferred, stepCount = steps.size.coerceAtLeast(1))
    }

    /** Convenience vararg overload of [start]. */
    public fun start(vararg steps: AgentStep): HeadlessActHandle = start(steps.toList())

    /**
     * Runs one model tool call (`agent_snapshot`, `agent_query`, or `agent_act`) via
     * [AgentBridge.call], advancing [HeadlessApp.frame] until animations settle and returning the
     * JSON result string.
     *
     * Throws [IllegalStateException] if the call suspends with no pending UI frames (for example,
     * inside a suspending `AgentPolicy.allow` waiting for test input) and points to [startCall].
     */
    public fun call(tool: String, argumentsJson: String): String {
        val handle = startCall(tool, argumentsJson)
        return handle.result(failOnIdleSuspension = true)
    }

    /**
     * Starts a model tool call via [AgentBridge.call] and drains the initial frame without
     * blocking on a suspending `AgentPolicy.allow`. Interact with the UI (for example tapping an
     * approval sheet), then call [HeadlessCallHandle.result] to finish stepping and read the JSON
     * reply.
     */
    public fun startCall(tool: String, argumentsJson: String): HeadlessCallHandle {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Unconfined)
        val deferred = scope.async(Dispatchers.Unconfined) { bridge.call(tool, argumentsJson) }
        if (!deferred.isCompleted) {
            app.frame(dtMillis = 0L)
        }
        return HeadlessCallHandle(app, job, deferred)
    }
}

/**
 * In-flight handle returned by [HeadlessAgent.startCall] for driving UI interactions (such as
 * approval sheets) while a model tool call via [AgentBridge.call] is suspended.
 */
public class HeadlessCallHandle internal constructor(
    private val app: HeadlessApp,
    private val job: kotlinx.coroutines.CompletableJob,
    private val deferred: Deferred<String>,
) {
    /** `true` once the underlying [AgentBridge.call] coroutine has completed or been cancelled. */
    public val isDone: Boolean
        get() = deferred.isCompleted

    /** Cancels the in-flight tool call and drains one zero-time frame for cleanup. */
    public fun cancel() {
        job.cancel()
        app.frame(dtMillis = 0L)
    }

    /**
     * Advances [HeadlessApp.frame] until the started [AgentBridge.call] completes and returns its
     * JSON result string. Throws if it remains suspended with no pending UI work.
     */
    public fun result(): String = result(failOnIdleSuspension = true)

    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun result(failOnIdleSuspension: Boolean): String {
        val maxFrames = 6_500
        var totalFrames = 0
        var idleFrames = 0
        while (!deferred.isCompleted) {
            if (totalFrames >= maxFrames) {
                job.cancel()
                throw IllegalStateException(
                    "AgentBridge.call() did not finish within $maxFrames frames"
                )
            }
            val hadWork = app.hasPendingWork()
            app.frame()
            totalFrames++
            if (deferred.isCompleted) break
            if (hadWork || app.hasPendingWork()) {
                idleFrames = 0
            } else {
                idleFrames++
                if (failOnIdleSuspension && idleFrames >= 3) {
                    job.cancel()
                    throw IllegalStateException(
                        "AgentBridge.call() suspended with no pending UI frames " +
                            "(likely waiting on a suspending AgentPolicy.allow or waitUntil). " +
                            "Use agent.startCall(tool, args) to interact with the UI or advance time while waiting."
                    )
                }
            }
        }
        job.cancel()
        return deferred.getCompleted()
    }
}

/**
 * In-flight handle returned by [HeadlessAgent.start] for tests that interact with the UI while an
 * agent act is suspended (for example, tapping an approval dialog in `AgentPolicy.allow`).
 */
public class HeadlessActHandle internal constructor(
    private val app: HeadlessApp,
    private val job: kotlinx.coroutines.CompletableJob,
    private val deferred: Deferred<AgentActResult>,
    private val stepCount: Int,
) {
    /** `true` once the underlying `AgentBridge.act` call has completed or been cancelled. */
    public val isDone: Boolean
        get() = deferred.isCompleted

    /** Cancels the in-flight `act` coroutine and drains one zero-time frame for cleanup. */
    public fun cancel() {
        job.cancel()
        app.frame(dtMillis = 0L)
    }

    /**
     * Advances [HeadlessApp.frame] until the started `act` completes and returns its
     * [AgentActResult]. Throws if the act remains suspended with no pending UI work.
     */
    public fun result(): AgentActResult = result(failOnIdleSuspension = true)

    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun result(failOnIdleSuspension: Boolean): AgentActResult {
        val maxFrames = stepCount * 650
        var totalFrames = 0
        var idleFrames = 0
        while (!deferred.isCompleted) {
            if (totalFrames >= maxFrames) {
                job.cancel()
                throw IllegalStateException(
                    "AgentBridge.act() did not finish within $maxFrames frames"
                )
            }
            val hadWork = app.hasPendingWork()
            app.frame()
            totalFrames++
            if (deferred.isCompleted) break
            if (hadWork || app.hasPendingWork()) {
                idleFrames = 0
            } else {
                idleFrames++
                if (failOnIdleSuspension && idleFrames >= 3) {
                    job.cancel()
                    throw IllegalStateException(
                        "AgentBridge.act() suspended with no pending UI frames " +
                            "(likely waiting on a suspending AgentPolicy.allow or waitUntil). " +
                            "Use agent.start(steps) to interact with the UI or advance time while waiting."
                    )
                }
            }
        }
        job.cancel()
        return deferred.getCompleted()
    }
}

/**
 * Audits the currently mounted screen for agent readiness (AGENT-BRIDGE.md §9):
 * 1. Every active, non-hidden actionable node has a non-blank name (label, contentDescription,
 *    fieldLabel, hintText, or text).
 * 2. No two sibling actionable nodes inside the same container share the exact same label.
 * 3. No custom semantics action has a blank label.
 *
 * Throws [AssertionError] listing every violation with kind, ref, bounds in dp, and a concrete fix.
 */
@OptIn(CrowSemanticsSpi::class)
public fun HeadlessApp.assertAgentReady() {
    val rootNode = semanticWindow.root()
    val issues = ArrayList<String>()
    val density = this.density

    fun fmtBounds(n: SemanticNode): String {
        val l = (n.boundsLeft / density).toInt()
        val t = (n.boundsTop / density).toInt()
        val w = ((n.boundsRight - n.boundsLeft) / density).toInt()
        val h = ((n.boundsBottom - n.boundsTop) / density).toInt()
        return "(${l}dp, ${t}dp, ${w}x${h}dp)"
    }

    fun kindLabel(n: SemanticNode): String =
        when {
            n.nodeKind == SemanticNodeKind.TextField -> "textField"
            n.nodeKind == SemanticNodeKind.NativeView -> "nativeView"
            n.role == Role.Button -> "button"
            n.role == Role.Switch -> "switch"
            n.role == Role.Checkbox -> "checkbox"
            n.role == Role.RadioButton -> "radio"
            n.role == Role.Slider -> "slider"
            n.role == Role.RangeSlider -> "rangeSlider"
            n.role == Role.Tab -> "tab"
            n.role == Role.Link -> "link"
            n.expanded != null -> "disclosure"
            else -> "control"
        }

    fun isActionable(n: SemanticNode): Boolean {
        if (n.nodeKind == SemanticNodeKind.Root) return false
        if (n.nodeKind == SemanticNodeKind.OverlayEntry) return false
        if (n.nodeKind == SemanticNodeKind.LazyList || n.nodeKind == SemanticNodeKind.LazyGrid) return false
        if (n.nodeKind == SemanticNodeKind.ScrollContainer) return false
        if (n.role == Role.TabList || n.role == Role.RadioGroup || n.role == Role.Pager) return false
        if (n.role == Role.ProgressIndicator) return false
        return n.nodeKind == SemanticNodeKind.TextField ||
            n.role == Role.Button ||
            n.role == Role.Switch ||
            n.role == Role.Checkbox ||
            n.role == Role.RadioButton ||
            n.role == Role.Slider ||
            n.role == Role.RangeSlider ||
            n.role == Role.Tab ||
            n.role == Role.Link ||
            n.isClickable ||
            n.isLongClickable ||
            n.isDoubleClickable ||
            n.isRangeAdjustable ||
            n.isRangeBoundsAdjustable ||
            n.expanded != null ||
            n.actions.any { it.isCustom }
    }

    fun resolvedName(n: SemanticNode): String? =
        when (n.nodeKind) {
            SemanticNodeKind.TextField -> n.fieldLabel ?: n.contentDescription ?: n.hintText
            else -> n.fieldLabel ?: n.contentDescription ?: n.text
        }?.trim()?.takeIf { it.isNotEmpty() }

    fun walk(node: SemanticNode) {
        if (node.isAgentHidden || node.isInert) return

        // Check custom actions for blank labels.
        for (action in node.actions) {
            if (action.isCustom && action.label.isNullOrBlank()) {
                issues +=
                    "- ${kindLabel(node)} c${node.id} at ${fmtBounds(node)} has a custom action " +
                        "with an empty label (fix: pass a non-blank label to SemanticsScope.action)"
            }
        }

        if (isActionable(node)) {
            val name = resolvedName(node)
            if (name == null) {
                val fix =
                    if (node.nodeKind == SemanticNodeKind.TextField) {
                        "give it a label, placeholder, or contentDescription"
                    } else {
                        "give it a contentDescription or visible Text child"
                    }
                issues +=
                    "- unnamed ${kindLabel(node)} c${node.id} at ${fmtBounds(node)} (fix: $fix)"
            }
        }

        // Check direct actionable children of this container for duplicate sibling names.
        val directActionable =
            node.children.filter { !it.isAgentHidden && !it.isInert && isActionable(it) }
        val byName = LinkedHashMap<String, MutableList<SemanticNode>>()
        for (child in directActionable) {
            val name = resolvedName(child) ?: continue
            byName.getOrPut(name.lowercase()) { ArrayList() }.add(child)
        }
        for ((_, group) in byName) {
            if (group.size > 1) {
                val sampleName = resolvedName(group[0]) ?: ""
                val refs = group.joinToString(", ") { "c${it.id} at ${fmtBounds(it)}" }
                issues +=
                    "- ${group.size} sibling ${kindLabel(group[0])}s named \"$sampleName\" in the " +
                        "same container ($refs) (fix: distinguish their labels or group each in its own row)"
            }
        }

        for (child in node.children) {
            walk(child)
        }
    }

    walk(rootNode)

    if (issues.isNotEmpty()) {
        throw AssertionError(
            "Screen is not agent-ready (${issues.size} issue(s)):\n" + issues.joinToString("\n")
        )
    }
}
