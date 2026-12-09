package crow.ui

import android.view.inputmethod.EditorInfo
import crow.runtime.HostLifecycle
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.signals.Disposable
import crow.signals.flush
import crow.ui.node.CrowView
import crow.ui.node.ImageNode
import crow.ui.node.LNode
import crow.ui.node.LazyGridNode
import crow.ui.node.LazyListNode
import crow.ui.node.NativeViewNode
import crow.ui.node.OverlayCatcherNode
import crow.ui.node.OverlayEntryNode
import crow.ui.node.SemanticsTree
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNode

/**
 * Low-level `crow-ui` semantics SPI for framework modules such as `crow-agent-bridge` and
 * `crow-ui-test`.
 *
 * Opt-in is required at error level so ordinary application code cannot bypass the agent bridge
 * policy or depend on internal node snapshot details.
 */
@RequiresOptIn(
    message = "Low-level crow-ui semantics SPI for framework modules; not part of the stable app API.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
public annotation class CrowSemanticsSpi

/** Structural node category reported on [SemanticNode]. */
@CrowSemanticsSpi
public enum class SemanticNodeKind {
    /** Synthetic root node of a [SemanticWindow]. */
    Root,

    /** Generic layout or control container. */
    Container,

    /** Static text node (`Text`). */
    Text,

    /** Editable text field (`TextField`). */
    TextField,

    /** Lazy vertical or horizontal list (`LazyColumn` / `LazyRow`). */
    LazyList,

    /** Lazy grid (`LazyVerticalGrid`). */
    LazyGrid,

    /** Non-lazy scrollable container (`VerticalScroll` / `HorizontalScroll`). */
    ScrollContainer,

    /** Embedded Android platform view (`NativeView`). */
    NativeView,

    /** Overlay pane container (`DialogBase`, `SheetBase`, `PopupBase`). */
    OverlayEntry,

    /** Image node (`Image`). */
    Image,
}

/** Standard or custom semantics action advertised on a [SemanticNode]. */
@CrowSemanticsSpi
public data class SemanticActionInfo(
    /** Platform accessibility action id (e.g. expand/collapse/dismiss or custom id). */
    public val id: Int,
    /** Human-readable action label, or `null` for standard unlabeled actions. */
    public val label: String?,
    /** Whether this is a custom `SemanticsScope.action` rather than a standard action. */
    public val isCustom: Boolean,
)

/**
 * Immutable raw snapshot of one node in a [SemanticWindow]'s semantics tree.
 *
 * Includes hidden (`isAgentHidden`), secret (`isAgentSecret`), and inert (`isInert`) nodes — all
 * explicitly flagged — so consumers like `crow-agent-bridge` can redact secrets, skip hidden
 * subtrees, and distinguish inert nodes under a modal from detached nodes.
 */
@CrowSemanticsSpi
public class SemanticNode(
    /** Stable virtual accessibility ID (`-1` for the synthetic window root). */
    public val id: Int,
    /** Parent node's ID (`-1` for top-level children and root). */
    public val parentId: Int,
    /** Visual-order child semantic nodes. */
    public val children: List<SemanticNode>,
    /** Structural category of the underlying node. */
    public val nodeKind: SemanticNodeKind,
    /** Explicit [Role] constant (`Role.None` when unset). */
    public val role: Int,
    /** Overlay pane kind (`Dialog`, `Sheet`, `Popup`, `Menu`), or `null`. */
    public val paneKind: PaneKind?,
    /** Overlay pane title, or `null`. */
    public val paneTitle: String?,
    /** `true` if this node is a modal overlay pane. */
    public val isModalPane: Boolean,
    /** Platform view class name when [nodeKind] is [SemanticNodeKind.NativeView], else `null`. */
    public val nativeViewClass: String?,
    /** Raw text or merged text (unredacted; bridge redacts when [isAgentSecret]). */
    public val text: String?,
    /** Raw or merged content description. */
    public val contentDescription: String?,
    /** Field label from `SemanticsScope.label` or `labelFrom`, or `null`. */
    public val fieldLabel: String?,
    /** Placeholder hint text for a `TextField`, or `null`. */
    public val hintText: String?,
    /** Custom state description, or `null`. */
    public val stateDescription: String?,
    /** Active validation error message, or `null`. */
    public val error: String?,
    /** `true` when marked with `SemanticsScope.heading()`. */
    public val isHeading: Boolean,
    /** `true` when interactive input is enabled. */
    public val isEnabled: Boolean,
    /** `true` when the node can receive input focus. */
    public val isFocusable: Boolean,
    /** `true` when the node currently holds input focus. */
    public val isFocused: Boolean,
    /** `true` when the node accepts click actions. */
    public val isClickable: Boolean,
    /** `true` when the node accepts long-click actions. */
    public val isLongClickable: Boolean,
    /** `true` when the node accepts double-click actions. */
    public val isDoubleClickable: Boolean,
    /** `true` for password text fields. */
    public val isPassword: Boolean,
    /** `true` for non-editable or read-only text fields. */
    public val isReadOnly: Boolean,
    /** Checked state (`true`/`false`), or `null` when not checkable. */
    public val checked: Boolean?,
    /** Selection state (`true` for selected tabs/items). */
    public val selected: Boolean,
    /** Expanded state (`true`/`false`), or `null` when not expandable. */
    public val expanded: Boolean?,
    /** `true` when activating this control opens a popup or menu. */
    public val hasPopup: Boolean,
    /** `true` when intersecting the visible clipped viewport. */
    public val isVisibleToUser: Boolean,
    /** Left bound in host coordinates (px). */
    public val boundsLeft: Int,
    /** Top bound in host coordinates (px). */
    public val boundsTop: Int,
    /** Right bound in host coordinates (px). */
    public val boundsRight: Int,
    /** Bottom bound in host coordinates (px). */
    public val boundsBottom: Int,
    /** `true` when inert (for example behind a modal overlay). */
    public val isInert: Boolean,
    /** `true` when inside an `agentSecret()` subtree or a password text field. */
    public val isAgentSecret: Boolean,
    /** `true` when inside an `agentHidden()` subtree. */
    public val isAgentHidden: Boolean,
    /** Nearest inherited `agentConfirm(...)` sentence, or `null`. */
    public val agentConfirmReason: String?,
    /** Current value of a single-value range (`Slider` / `Progress`), or `null`. */
    public val rangeValue: Float?,
    /** Minimum bound of a single-value range, or `null`. */
    public val rangeMin: Float?,
    /** Maximum bound of a single-value range, or `null`. */
    public val rangeMax: Float?,
    /** Discrete step of a single-value range (`0f` when continuous), or `null`. */
    public val rangeStep: Float?,
    /** `true` when the single-value range accepts `SetProgress`. */
    public val isRangeAdjustable: Boolean,
    /** Current start value of a two-thumb range slider, or `null`. */
    public val rangeBoundsStart: Float?,
    /** Current end value of a two-thumb range slider, or `null`. */
    public val rangeBoundsEnd: Float?,
    /** Minimum bound of a two-thumb range slider, or `null`. */
    public val rangeBoundsMin: Float?,
    /** Maximum bound of a two-thumb range slider, or `null`. */
    public val rangeBoundsMax: Float?,
    /** Discrete step of a two-thumb range slider (`0f` when continuous), or `null`. */
    public val rangeBoundsStep: Float?,
    /** `true` when the two-thumb range slider accepts atomic `SetRange`. */
    public val isRangeBoundsAdjustable: Boolean,
    /** Row index inside an enclosing lazy list/grid/tab list, or `-1`. */
    public val collectionRow: Int,
    /** Column index inside an enclosing lazy list/grid/tab list, or `-1`. */
    public val collectionColumn: Int,
    /** Total item count of a lazy list/grid, or `null`. */
    public val collectionCount: Int?,
    /** First placed item index of a lazy list/grid, or `null`. */
    public val visibleFirstIndex: Int?,
    /** Last placed item index of a lazy list/grid, or `null`. */
    public val visibleLastIndex: Int?,
    /** `true` when this node is a scroll container capable of scrolling. */
    public val isScrollable: Boolean,
    /** `true` when scrolling horizontally, `false` vertically. */
    public val scrollsHorizontally: Boolean,
    /** `true` when this scroll container can scroll further forward. */
    public val canScrollForward: Boolean,
    /** `true` when this scroll container can scroll further backward. */
    public val canScrollBackward: Boolean,
    /** Total page count when `role == Role.Pager`, or `null`. */
    public val pagerCount: Int?,
    /** Current zero-based page index when `role == Role.Pager`, or `null`. */
    public val pagerCurrentPage: Int?,
    /** Optional per-page labels from `HorizontalPager`/`VerticalPager`, or `null`. */
    public val pagerLabels: List<String>?,
    /** `true` when this pager accepts `SelectPage`. */
    public val canSelectPage: Boolean,
    /** Currently available semantics actions (`expand`, `collapse`, `dismiss`, custom). */
    public val actions: List<SemanticActionInfo>,
)

/** Action dispatched through [SemanticWindow.perform], always running as [ChangeOrigin.Agent]. */
@CrowSemanticsSpi
public sealed interface SemanticAction {
    /** Activates a clickable node or focuses a text field. */
    public data object Click : SemanticAction

    /** Invokes a node's long-click handler. */
    public data object LongClick : SemanticAction

    /** Invokes a node's double-click handler. */
    public data object DoubleClick : SemanticAction

    /** Replaces the text of a text field, optionally submitting its IME action afterward. */
    public data class SetText(val text: String, val submit: Boolean = false) : SemanticAction

    /** Sets a slider's value (clamped and snapped in core). */
    public data class SetProgress(val value: Float) : SemanticAction

    /** Sets both endpoints of a range slider atomically. */
    public data class SetRange(val start: Float, val end: Float) : SemanticAction

    /** Animates a pager to zero-based [page]. */
    public data class SelectPage(val page: Int) : SemanticAction

    /** Invokes the standard `expand` semantics action (`0x00040000`). */
    public data object Expand : SemanticAction

    /** Invokes the standard `collapse` semantics action (`0x00080000`). */
    public data object Collapse : SemanticAction

    /** Invokes the standard `dismiss` semantics action (`0x00100000`). */
    public data object Dismiss : SemanticAction

    /** Scrolls a scroll container forward by one viewport page. */
    public data object ScrollForward : SemanticAction

    /** Scrolls a scroll container backward by one viewport page. */
    public data object ScrollBackward : SemanticAction

    /** Scrolls a scroll container by [deltaPx] pixels along its primary axis. */
    public data class ScrollBy(val deltaPx: Int) : SemanticAction

    /** Invokes a custom `SemanticsScope.action(label)` by exact [label]. */
    public data class Custom(val label: String) : SemanticAction

    /** Dispatches a committed window back press as [ChangeOrigin.Agent]. */
    public data object Back : SemanticAction
}

/** Frame notification delivered to [SemanticWindow.watch] listeners. */
@CrowSemanticsSpi
public data class SemanticFrame(
    /** Monotonic frame timestamp in nanoseconds (`System.nanoTime()`). */
    public val frameNanos: Long,
    /** Monotonically increasing counter incremented whenever semantics or layout changed. */
    public val semanticsVersion: Long,
    /** `true` if the host view still has a pending layout pass. */
    public val layoutPending: Boolean,
    /** `true` when delivered after the host finished drawing a frame (outside reactive flush). */
    public val isPostDraw: Boolean = false,
)

/** Tracks globally whether any [SemanticWindow] currently has active post-frame watchers. */
internal object SemanticWindowWatchers {
    @Volatile
    var count: Int = 0
        private set

    @Volatile
    var originSeq: Long = 0L
        private set

    @Volatile
    var lastNonAppOrigin: ChangeOrigin = ChangeOrigin.App
        private set

    private val activeWindows = ArrayList<SemanticWindow>(0)

    val anyActive: Boolean
        get() = count > 0

    fun register(window: SemanticWindow) {
        if (window !in activeWindows) activeWindows.add(window)
        count = activeWindows.size
    }

    fun unregister(window: SemanticWindow) {
        activeWindows.remove(window)
        count = activeWindows.size
    }

    fun recordNonAppOrigin(origin: ChangeOrigin) {
        lastNonAppOrigin = origin
        originSeq++
        if (activeWindows.isEmpty()) return
        val snap = activeWindows.toTypedArray()
        for (i in snap.indices) {
            snap[i].onOriginRecorded()
        }
    }
}

/**
 * Window-scoped semantic handle obtained via [semanticWindow].
 *
 * The handle itself is ordinary public API (so `SemanticWindow.agentBridge` can be read without
 * opt-in); every raw tree/action member is behind [CrowSemanticsSpi]. When no watchers are
 * registered, `SemanticWindow` installs no listeners and performs zero per-frame work.
 */
public class SemanticWindow internal constructor(internal val host: CrowView) {
    private val walkSnapshot = SemanticsTree.WalkSnapshot()
    private val singleNodeSnapshot = SemanticsTree.WalkSnapshot()
    private val scratchBox = IntArray(4)
    @OptIn(CrowSemanticsSpi::class)
    private val watchers = ArrayList<(SemanticFrame) -> Unit>(0)
    private var semanticsVersion: Long = 0L

    /**
     * Attached `AgentBridge` instance for this window (managed by `crow-agent-bridge`'s single
     * install guard so it is scoped to this window and collected with the `CrowView`).
     */
    @CrowSemanticsSpi
    public var attachedAgentBridge: Any? = null

    /**
     * Set during [SemanticAction.SetText]: `true` if `TextState.maxLength` or an
     * `InputTransformation` reverted the most recent text edit, allowing callers to detect
     * rejection on secret fields without reading or comparing text values.
     */
    @CrowSemanticsSpi
    public var lastSetTextReverted: Boolean = false
        private set

    @OptIn(CrowSemanticsSpi::class)
    internal val hasWatchers: Boolean
        get() = watchers.isNotEmpty()

    /** `true` while a launch splash overlay or an API 31+ `SplashHold` is blocking input. */
    @CrowSemanticsSpi
    public val inputBlocked: Boolean
        get() =
            host.splashBlocksInput || host.uiEnv?.appHost?.window?.isSplashHeld?.peek() == true

    /** Number of touch pointers currently down on this window (including over native views). */
    @CrowSemanticsSpi
    public val activePointers: Int
        get() = host.activePointerCount

    /** `true` while a predictive-back or interactive edge-swipe gesture is in progress. */
    @CrowSemanticsSpi
    public val isBackGestureInProgress: Boolean
        get() = host.backDispatcher?.isGestureInProgress == true

    /** `true` while the host window is in [HostLifecycle.Active]. */
    @CrowSemanticsSpi
    public val isWindowActive: Boolean
        get() = (host.uiEnv?.appHost?.lifecycle?.peek() ?: HostLifecycle.Active) == HostLifecycle.Active

    /** `true` when the host view has a pending layout pass. */
    @CrowSemanticsSpi
    public val isLayoutPending: Boolean
        get() = host.isLayoutRequested

    /**
     * Monotonic sequence counter incremented whenever a non-[ChangeOrigin.App] input origin
     * (`Person` or `Agent`) runs while at least one watcher is active. Zero work when idle.
     */
    @CrowSemanticsSpi
    public val originSeq: Long
        get() = SemanticWindowWatchers.originSeq

    /** Most recent non-[ChangeOrigin.App] origin recorded while watchers are active. */
    @CrowSemanticsSpi
    public val lastNonAppOrigin: ChangeOrigin
        get() = SemanticWindowWatchers.lastNonAppOrigin

    /**
     * Current monotonic semantics/layout version counter matching [SemanticFrame.semanticsVersion].
     * Advances only while at least one [watch] listener is active.
     */
    @CrowSemanticsSpi
    public val currentSemanticsVersion: Long
        get() = semanticsVersion

    /**
     * Returns `true` if an active pointer is currently interacting with the node identified by
     * [id] (pressed, scrolling, focused field under finger, or under the last touch point).
     */
    @CrowSemanticsSpi
    public fun isNodeTouched(id: Int): Boolean {
        if (host.activePointerCount <= 0) return false
        val target = findNodeById(id) ?: return false
        return host.isNodeCurrentlyTouched(target)
    }

    /** Schedules [callback] on the host's next animation frame on the UI thread. */
    @CrowSemanticsSpi
    public fun requestFrame(callback: () -> Unit) {
        val clock = crow.motion.Motion.clock
        if (clock != null) {
            clock.requestFrame { callback() }
        } else {
            android.os.Handler(android.os.Looper.getMainLooper()).post(callback)
        }
    }

    /**
     * Captures a raw [SemanticNode] tree of this window using the shared [SemanticsTree] walk.
     *
     * Includes hidden, secret, and inert nodes (all flagged) so the agent bridge can redact
     * secrets and distinguish inert nodes under a modal from detached nodes.
     */
    @CrowSemanticsSpi
    public fun root(): SemanticNode {
        val rootNode = host.root
        if (rootNode == null || inputBlocked) {
            return emptyRoot()
        }
        SemanticsTree.walk(
            host = host,
            root = rootNode,
            out = walkSnapshot,
            includeInert = true,
            stitchNativeViews = false,
            scratchBox = scratchBox,
        )
        val topChildren = ArrayList<SemanticNode>(walkSnapshot.rootChildren.size)
        for (childId in walkSnapshot.rootChildren) {
            buildSemanticNode(childId, walkSnapshot)?.let { topChildren += it }
        }
        val vw = if (host.width > 0) host.width else rootNode.measuredWidth
        val vh = if (host.height > 0) host.height else rootNode.measuredHeight
        return SemanticNode(
            id = SemanticsTree.ROOT_PARENT_ID,
            parentId = SemanticsTree.ROOT_PARENT_ID,
            children = topChildren,
            nodeKind = SemanticNodeKind.Root,
            role = Role.None,
            paneKind = null,
            paneTitle = null,
            isModalPane = false,
            nativeViewClass = null,
            text = null,
            contentDescription = null,
            fieldLabel = null,
            hintText = null,
            stateDescription = null,
            error = null,
            isHeading = false,
            isEnabled = true,
            isFocusable = false,
            isFocused = false,
            isClickable = false,
            isLongClickable = false,
            isDoubleClickable = false,
            isPassword = false,
            isReadOnly = false,
            checked = null,
            selected = false,
            expanded = null,
            hasPopup = false,
            isVisibleToUser = true,
            boundsLeft = 0,
            boundsTop = 0,
            boundsRight = vw,
            boundsBottom = vh,
            isInert = false,
            isAgentSecret = false,
            isAgentHidden = false,
            agentConfirmReason = null,
            rangeValue = null,
            rangeMin = null,
            rangeMax = null,
            rangeStep = null,
            isRangeAdjustable = false,
            rangeBoundsStart = null,
            rangeBoundsEnd = null,
            rangeBoundsMin = null,
            rangeBoundsMax = null,
            rangeBoundsStep = null,
            isRangeBoundsAdjustable = false,
            collectionRow = -1,
            collectionColumn = -1,
            collectionCount = null,
            visibleFirstIndex = null,
            visibleLastIndex = null,
            isScrollable = false,
            scrollsHorizontally = false,
            canScrollForward = false,
            canScrollBackward = false,
            pagerCount = null,
            pagerCurrentPage = null,
            pagerLabels = null,
            canSelectPage = false,
            actions = emptyList(),
        )
    }

    /**
     * Inspects a single node by its accessibility [id] using the shared [SemanticsTree] walk over
     * only that node's subtree and ancestor chain (inheriting `isInert`, `isAgentSecret`,
     * `isAgentHidden`, and `agentConfirmReason`).
     *
     * Returns `null` when the node is detached, unplaced, hidden, pruned by an ancestor's
     * `clearSemantics`, or blocked by a splash screen. Inert nodes covered by a modal overlay are
     * returned with `isInert == true` so `waitUntil` watchers can tell inertness from detachment
     * without walking the entire window tree.
     */
    @CrowSemanticsSpi
    public fun nodeById(id: Int): SemanticNode? {
        val rootNode = host.root ?: return null
        if (inputBlocked) return null
        var target = walkSnapshot.entries[id]?.node
        if (target == null && walkSnapshot.entries.isEmpty()) {
            SemanticsTree.walk(
                host = host,
                root = rootNode,
                out = walkSnapshot,
                includeInert = true,
                stitchNativeViews = false,
                scratchBox = scratchBox,
            )
            target = walkSnapshot.entries[id]?.node
        }
        val node = target ?: return null

        var cur: LNode? = node
        var reachedRoot = false
        var inheritedInert = false
        var inheritedSecret = false
        var inheritedHidden = false
        var inheritedConfirm: String? = null
        while (cur != null) {
            if (
                cur.isHidden ||
                    cur.isDormant ||
                    cur.isUnplaced ||
                    cur.isSemanticsHidden ||
                    cur is OverlayCatcherNode
            ) {
                return null
            }
            if (cur !== node && cur.clearSemantics) {
                return null
            }
            if (cur.isInert) inheritedInert = true
            if (cur.isAgentSecret || (cur is TextFieldNode && cur.isPassword)) {
                inheritedSecret = true
            }
            if (cur.isAgentHidden) inheritedHidden = true
            if (inheritedConfirm == null && cur.agentConfirmReason != null) {
                inheritedConfirm = cur.agentConfirmReason
            }
            if (cur === rootNode) {
                reachedRoot = true
                break
            }
            val parent = cur.parent
            if (parent is LazyListNode && parent.layout.placed.none { parent.nodes[it.key] === cur }) {
                return null
            }
            if (parent is LazyGridNode && parent.layout.placed.none { parent.nodes[it.key] === cur }) {
                return null
            }
            cur = parent
        }
        if (!reachedRoot) return null

        SemanticsTree.walkSubtree(
            host = host,
            node = node,
            out = singleNodeSnapshot,
            includeInert = true,
            scratchBox = scratchBox,
            inheritedInert = inheritedInert,
            inheritedSecret = inheritedSecret,
            inheritedHidden = inheritedHidden,
            inheritedConfirm = inheritedConfirm,
        )
        return buildSemanticNode(id, singleNodeSnapshot)
    }

    /**
     * Performs [action] on the node with accessibility [id] (or any id for [SemanticAction.Back]),
     * always executing the handler with [ChangeOrigin.Agent] and flushing outside the origin scope.
     */
    @CrowSemanticsSpi
    public fun perform(id: Int, action: SemanticAction): Boolean {
        if (inputBlocked) return false
        if (action is SemanticAction.Back) {
            return host.dispatchBackWithOrigin(ChangeOrigin.Agent)
        }
        val node = findNodeById(id) ?: return false
        if (node.isHidden || node.isDormant || node.isInert || node.isUnplaced) return false
        return when (action) {
            SemanticAction.Click -> performClick(node)
            SemanticAction.LongClick -> performLongClick(node)
            SemanticAction.DoubleClick -> performDoubleClick(node)
            is SemanticAction.SetText -> performSetText(node, action.text, action.submit)
            is SemanticAction.SetProgress -> performSetProgress(node, action.value)
            is SemanticAction.SetRange -> performSetRange(node, action.start, action.end)
            is SemanticAction.SelectPage -> performSelectPage(node, action.page)
            SemanticAction.Expand -> performStandardAction(node, ACTION_EXPAND_ID)
            SemanticAction.Collapse -> performStandardAction(node, ACTION_COLLAPSE_ID)
            SemanticAction.Dismiss -> performStandardAction(node, ACTION_DISMISS_ID)
            SemanticAction.ScrollForward -> performScrollPage(node, +1)
            SemanticAction.ScrollBackward -> performScrollPage(node, -1)
            is SemanticAction.ScrollBy -> performScrollBy(node, action.deltaPx)
            is SemanticAction.Custom -> performCustomAction(node, action.label)
            SemanticAction.Back -> host.dispatchBackWithOrigin(ChangeOrigin.Agent)
        }
    }

    /**
     * Subscribes [listener] to post-frame semantic notifications. Disposing the returned handle
     * removes the listener and restores zero per-frame cost once no watchers remain.
     */
    @CrowSemanticsSpi
    public fun watch(listener: (SemanticFrame) -> Unit): Disposable {
        val wasEmpty = watchers.isEmpty()
        watchers.add(listener)
        if (wasEmpty) SemanticWindowWatchers.register(this)
        var disposed = false
        return Disposable {
            if (!disposed) {
                disposed = true
                if (watchers.remove(listener) && watchers.isEmpty()) {
                    SemanticWindowWatchers.unregister(this)
                }
            }
        }
    }

    @OptIn(CrowSemanticsSpi::class)
    internal fun onOriginRecorded() {
        if (watchers.isEmpty()) return
        notifyWatchers(isPostDraw = false)
    }

    @OptIn(CrowSemanticsSpi::class)
    internal fun onSemanticsOrLayoutUpdated() {
        if (watchers.isEmpty()) return
        semanticsVersion++
        notifyWatchers(isPostDraw = false)
    }

    @OptIn(CrowSemanticsSpi::class)
    internal fun onPostDrawFrame() {
        if (watchers.isEmpty()) return
        notifyWatchers(isPostDraw = true)
    }

    @OptIn(CrowSemanticsSpi::class)
    private fun notifyWatchers(isPostDraw: Boolean) {
        if (watchers.isEmpty()) return
        val frame =
            SemanticFrame(
                frameNanos = System.nanoTime(),
                semanticsVersion = semanticsVersion,
                layoutPending = host.isLayoutRequested,
                isPostDraw = isPostDraw,
            )
        val snapshot = watchers.toTypedArray()
        for (i in snapshot.indices) {
            snapshot[i].invoke(frame)
        }
    }

    private fun findNodeById(id: Int): LNode? {
        val cached = walkSnapshot.entries[id]?.node
        if (cached != null && isAttached(cached)) return cached
        val rootNode = host.root ?: return null
        SemanticsTree.walk(
            host = host,
            root = rootNode,
            out = walkSnapshot,
            includeInert = true,
            stitchNativeViews = false,
            scratchBox = scratchBox,
        )
        return walkSnapshot.entries[id]?.node
    }

    private fun isAttached(node: LNode): Boolean {
        val rootNode = host.root ?: return false
        var cur: LNode? = node
        while (cur != null) {
            if (cur === rootNode) return true
            cur = cur.parent
        }
        return false
    }

    private fun performClick(node: LNode): Boolean {
        if (!node.isEnabled) return false
        if (node is TextFieldNode) {
            withChangeOrigin(ChangeOrigin.Agent) { host.focus.requestFocus(node) }
            flush()
            return true
        }
        val onClick = node.onClick ?: return false
        withChangeOrigin(ChangeOrigin.Agent) { node.invokeClickHandler(onClick) }
        flush()
        return true
    }

    private fun performLongClick(node: LNode): Boolean {
        if (!node.isEnabled) return false
        val onLongClick = node.onLongClick ?: return false
        withChangeOrigin(ChangeOrigin.Agent) { node.invokeClickHandler(onLongClick) }
        flush()
        return true
    }

    private fun performDoubleClick(node: LNode): Boolean {
        if (!node.isEnabled) return false
        val onDoubleClick = node.onDoubleClick ?: return false
        withChangeOrigin(ChangeOrigin.Agent) { node.invokeClickHandler(onDoubleClick) }
        flush()
        return true
    }

    @OptIn(CrowSemanticsSpi::class)
    private fun performSetText(node: LNode, text: String, submit: Boolean): Boolean {
        lastSetTextReverted = false
        if (node !is TextFieldNode || !node.isEnabled) return false
        val state = node.state ?: return false
        var reverted = false
        val stop = state.addChangeListener { change -> if (change.reverted) reverted = true }
        try {
            withChangeOrigin(ChangeOrigin.Agent) {
                state.edit {
                    replace(0, length, text)
                    select(length)
                }
            }
        } finally {
            stop()
        }
        lastSetTextReverted = reverted
        flush()
        if (submit && !reverted) {
            val action = node.imeOptions and EditorInfo.IME_MASK_ACTION
            val effectiveAction =
                if (action == EditorInfo.IME_ACTION_UNSPECIFIED) EditorInfo.IME_ACTION_DONE
                else action
            host.imeActionWithOrigin(node, effectiveAction, ChangeOrigin.Agent)
        }
        return true
    }

    private fun performSetProgress(node: LNode, value: Float): Boolean {
        if (!node.isEnabled) return false
        val set = node.rangeSetValue ?: return false
        val r = node.rangeInfo ?: return false
        if (r.size < 3 || r[2] <= r[1]) return false
        val snapped = node.clampAndSnapRangeValue(value)
        withChangeOrigin(ChangeOrigin.Agent) { node.invokeHandler { set(snapped) } }
        flush()
        return true
    }

    private fun performSetRange(node: LNode, start: Float, end: Float): Boolean {
        if (!node.isEnabled) return false
        if (start > end) return false
        val set = node.rangeSetBounds ?: return false
        val r = node.rangeBoundsInfo ?: return false
        if (r.size < 4 || r[3] <= r[2]) return false
        withChangeOrigin(ChangeOrigin.Agent) { node.invokeHandler { set(start, end) } }
        flush()
        return true
    }

    private fun performSelectPage(node: LNode, page: Int): Boolean {
        if (!node.isEnabled) return false
        val select = node.pagerSelectPage ?: return false
        val acted = withChangeOrigin(ChangeOrigin.Agent) { node.invokeHandler { select(page) } }
        flush()
        return acted
    }

    private fun performStandardAction(node: LNode, actionId: Int): Boolean {
        if (!node.isEnabled) return false
        val a = node.semanticsActions?.firstOrNull { it.id == actionId } ?: return false
        if (!a.isAvailable()) return false
        val acted = withChangeOrigin(ChangeOrigin.Agent) { node.invokeHandler { a.perform() } }
        flush()
        return acted
    }

    private fun performCustomAction(node: LNode, label: String): Boolean {
        if (!node.isEnabled) return false
        val a =
            node.semanticsActions?.firstOrNull { it.isCustom && it.label == label } ?: return false
        if (!a.isAvailable()) return false
        val acted = withChangeOrigin(ChangeOrigin.Agent) { node.invokeHandler { a.perform() } }
        flush()
        return acted
    }

    private fun performScrollPage(node: LNode, direction: Int): Boolean {
        if (!node.isScrollContainer) return false
        val dir = node.logicalForwardScrollDirection() * direction
        if (!node.canScroll(dir)) return false
        val viewport =
            if (node.scrollsHorizontally) {
                node.measuredWidth - node.marginLeft - node.marginRight
            } else {
                node.measuredHeight - node.marginTop - node.marginBottom
            }
        val step = maxOf(1, (viewport * 0.8f).toInt()) * dir
        return performScrollBy(node, step)
    }

    private fun performScrollBy(node: LNode, deltaPx: Int): Boolean {
        if (!node.isScrollContainer || deltaPx == 0) return false
        val moved = withChangeOrigin(ChangeOrigin.Agent) { node.scrollBy(deltaPx) }
        if (moved == 0) return false
        flush()
        host.accessibilityProvider?.onScrolled(node)
        onSemanticsOrLayoutUpdated()
        return true
    }

    @OptIn(CrowSemanticsSpi::class)
    private fun buildSemanticNode(
        id: Int,
        snapshot: SemanticsTree.WalkSnapshot = walkSnapshot,
    ): SemanticNode? {
        val entry = snapshot.entries[id] ?: return null
        val node = entry.node
        val childNodes = ArrayList<SemanticNode>(entry.children.size)
        for (childId in entry.children) {
            buildSemanticNode(childId, snapshot)?.let { childNodes += it }
        }
        val nodeKind =
            when (node) {
                is TextFieldNode -> SemanticNodeKind.TextField
                is LazyGridNode -> SemanticNodeKind.LazyGrid
                is LazyListNode -> SemanticNodeKind.LazyList
                is NativeViewNode -> SemanticNodeKind.NativeView
                is OverlayEntryNode -> SemanticNodeKind.OverlayEntry
                is ImageNode -> SemanticNodeKind.Image
                is TextNode -> SemanticNodeKind.Text
                else ->
                    if (node.isScrollContainer) SemanticNodeKind.ScrollContainer
                    else SemanticNodeKind.Container
            }
        val rawText =
            when {
                node is TextFieldNode -> (node.state?.text ?: node.textNode.text.toString())
                node.clearSemantics -> null
                entry.mergedText != null -> entry.mergedText
                node is TextNode -> node.text.toString()
                else -> null
            }
        val rawDesc =
            when {
                node.contentDescription != null -> node.contentDescription
                entry.mergedText == null -> entry.mergedDescription
                else -> null
            }
        val hintText =
            (node as? TextFieldNode)?.placeholderNode?.let { SemanticsTree.collectPlainText(it) }
        val r = node.rangeInfo
        val rb = node.rangeBoundsInfo
        val isScrollable = node.isScrollContainer
        val forwardDir = if (isScrollable) node.logicalForwardScrollDirection() else 1
        val canFwd = isScrollable && node.canScroll(forwardDir)
        val canBwd = isScrollable && node.canScroll(-forwardDir)

        var collectionCount: Int? = null
        var visibleFirst: Int? = null
        var visibleLast: Int? = null
        when (node) {
            is LazyListNode -> {
                val placed = node.layout.placed
                collectionCount = node.items?.count ?: placed.size
                if (placed.isNotEmpty()) {
                    visibleFirst = placed.first().index
                    visibleLast = placed.last().index
                }
            }
            is LazyGridNode -> {
                val placed = node.layout.placed
                collectionCount = node.items?.count ?: placed.size
                if (placed.isNotEmpty()) {
                    visibleFirst = placed.first().index
                    visibleLast = placed.last().index
                }
            }
        }

        val pagerCount = node.pagerCount.takeIf { it >= 0 }
        val pagerLabels =
            if (pagerCount != null) {
                val provider = node.pagerLabelProvider
                if (provider != null) List(pagerCount) { i -> provider(i) } else null
            } else {
                null
            }

        val actionsList =
            node.semanticsActions
                ?.filter { it.isAvailable() }
                ?.map { SemanticActionInfo(id = it.id, label = it.label, isCustom = it.isCustom) }
                ?: emptyList()

        return SemanticNode(
            id = entry.id,
            parentId = entry.parentId,
            children = childNodes,
            nodeKind = nodeKind,
            role = node.role,
            paneKind = (node as? OverlayEntryNode)?.paneKind,
            paneTitle = (node as? OverlayEntryNode)?.paneTitle,
            isModalPane = (node as? OverlayEntryNode)?.isModalPane == true,
            nativeViewClass = (node as? NativeViewNode)?.view?.javaClass?.simpleName,
            text = rawText,
            contentDescription = rawDesc,
            fieldLabel = SemanticsTree.resolveFieldLabel(node),
            hintText = hintText,
            stateDescription = node.stateDescription,
            error = SemanticsTree.resolveFieldError(node),
            isHeading = node.isHeading,
            isEnabled = node.isEnabled,
            isFocusable = node.focusable,
            isFocused = host.focus.focused === node,
            isClickable = node.onClick != null || node is TextFieldNode,
            isLongClickable = node.onLongClick != null || node is TextFieldNode,
            isDoubleClickable = node.onDoubleClick != null,
            isPassword = (node as? TextFieldNode)?.isPassword == true,
            isReadOnly = (node as? TextFieldNode)?.let { !it.isEnabled || it.state == null } == true,
            checked =
                when (node.checked) {
                    LNode.CHECKED -> true
                    LNode.UNCHECKED -> false
                    else -> null
                },
            selected = node.selected,
            expanded =
                when (node.expanded) {
                    LNode.EXPANDED -> true
                    LNode.COLLAPSED -> false
                    else -> null
                },
            hasPopup = node.hasPopup,
            isVisibleToUser = entry.visibleToUser,
            boundsLeft = entry.boundsInHost.left,
            boundsTop = entry.boundsInHost.top,
            boundsRight = entry.boundsInHost.right,
            boundsBottom = entry.boundsInHost.bottom,
            isInert = entry.isInert,
            isAgentSecret = entry.isAgentSecret,
            isAgentHidden = entry.isAgentHidden,
            agentConfirmReason = entry.agentConfirmReason,
            rangeValue = r?.takeIf { it.size >= 3 }?.get(0),
            rangeMin = r?.takeIf { it.size >= 3 }?.get(1),
            rangeMax = r?.takeIf { it.size >= 3 }?.get(2),
            rangeStep = if (r != null && r.size >= 3) node.rangeStep else null,
            isRangeAdjustable = node.rangeSetValue != null,
            rangeBoundsStart = rb?.takeIf { it.size >= 4 }?.get(0),
            rangeBoundsEnd = rb?.takeIf { it.size >= 4 }?.get(1),
            rangeBoundsMin = rb?.takeIf { it.size >= 4 }?.get(2),
            rangeBoundsMax = rb?.takeIf { it.size >= 4 }?.get(3),
            rangeBoundsStep = if (rb != null && rb.size >= 4) node.rangeBoundsStep else null,
            isRangeBoundsAdjustable = node.rangeSetBounds != null,
            collectionRow = entry.collectionRow,
            collectionColumn = entry.collectionColumn,
            collectionCount = collectionCount,
            visibleFirstIndex = visibleFirst,
            visibleLastIndex = visibleLast,
            isScrollable = isScrollable && (canFwd || canBwd),
            scrollsHorizontally = node.scrollsHorizontally,
            canScrollForward = canFwd,
            canScrollBackward = canBwd,
            pagerCount = pagerCount,
            pagerCurrentPage = if (pagerCount != null) node.pagerCurrentPage else null,
            pagerLabels = pagerLabels,
            canSelectPage = node.pagerSelectPage != null,
            actions = actionsList,
        )
    }

    @OptIn(CrowSemanticsSpi::class)
    private fun emptyRoot(): SemanticNode =
        SemanticNode(
            id = SemanticsTree.ROOT_PARENT_ID,
            parentId = SemanticsTree.ROOT_PARENT_ID,
            children = emptyList(),
            nodeKind = SemanticNodeKind.Root,
            role = Role.None,
            paneKind = null,
            paneTitle = null,
            isModalPane = false,
            nativeViewClass = null,
            text = null,
            contentDescription = null,
            fieldLabel = null,
            hintText = null,
            stateDescription = null,
            error = null,
            isHeading = false,
            isEnabled = true,
            isFocusable = false,
            isFocused = false,
            isClickable = false,
            isLongClickable = false,
            isDoubleClickable = false,
            isPassword = false,
            isReadOnly = false,
            checked = null,
            selected = false,
            expanded = null,
            hasPopup = false,
            isVisibleToUser = true,
            boundsLeft = 0,
            boundsTop = 0,
            boundsRight = host.width,
            boundsBottom = host.height,
            isInert = false,
            isAgentSecret = false,
            isAgentHidden = false,
            agentConfirmReason = null,
            rangeValue = null,
            rangeMin = null,
            rangeMax = null,
            rangeStep = null,
            isRangeAdjustable = false,
            rangeBoundsStart = null,
            rangeBoundsEnd = null,
            rangeBoundsMin = null,
            rangeBoundsMax = null,
            rangeBoundsStep = null,
            isRangeBoundsAdjustable = false,
            collectionRow = -1,
            collectionColumn = -1,
            collectionCount = null,
            visibleFirstIndex = null,
            visibleLastIndex = null,
            isScrollable = false,
            scrollsHorizontally = false,
            canScrollForward = false,
            canScrollBackward = false,
            pagerCount = null,
            pagerCurrentPage = null,
            pagerLabels = null,
            canSelectPage = false,
            actions = emptyList(),
        )

    internal companion object {
        private const val ACTION_EXPAND_ID: Int = 0x00040000
        private const val ACTION_COLLAPSE_ID: Int = 0x00080000
        private const val ACTION_DISMISS_ID: Int = 0x00100000
    }
}

/**
 * Returns the [SemanticWindow] for the enclosing host view. Must be called inside a `@Ui` scope
 * mounted by `CrowView.setContent`.
 */
@Ui
public fun semanticWindow(): SemanticWindow {
    val scope = currentUiScope() as UiNodeScope
    val host =
        scope.env.host
            ?: throw IllegalStateException("semanticWindow() requires a host created by CrowView.setContent")
    return host.semanticWindow()
}

/**
 * Returns the [SemanticWindow] bound to [host], creating it lazily on first access.
 *
 * Behind [CrowSemanticsSpi] for debug dev agents (`crow-live-android`) that hold a [CrowView]
 * outside a `@Ui` scope so they can reach an app's installed bridge or create a private one.
 */
@CrowSemanticsSpi
public fun semanticWindowOf(host: CrowView): SemanticWindow = host.semanticWindow()
