package crow.ui.node

import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.flush

/**
 * Exposes Crow UI's [LNode] render tree to Android accessibility services (TalkBack, UI Automator,
 * Switch Access) as virtual views under [CrowView] (RFC §8.8).
 *
 * Non-interactive text and descriptions inside a clickable ancestor are merged into that ancestor,
 * matching Compose's merged semantics. Hidden, dormant and inert subtrees (unrevealed `Loading`
 * regions, covered screens, screens behind a modal dialog, exit ghosts) are omitted entirely so
 * services can never reach them.
 *
 * Virtual view IDs are assigned lazily per exposed [LNode] and remain stable across layout and
 * content updates, so TalkBack keeps accessibility focus on the same control when its text or
 * position changes.
 */
internal class NodeAccessibilityProvider(private val host: CrowView) : AccessibilityNodeProvider() {
    private val semanticBoxScratch = IntArray(4)

    private val manager: AccessibilityManager? =
        host.context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager

    private val entries = HashMap<Int, SemanticEntry>()
    private val rootChildren = ArrayList<Int>()
    /** Native child views stitched into the semantic tree, addressed by sentinel `-(index + 2)`. */
    private val nativeViews = ArrayList<android.view.View>()
    private var snapshotDirty = true

    private var accessibilityFocusedId: Int = UNDEFINED_ID
    private var hoveredId: Int = UNDEFINED_ID

    private var contentChangeScheduled = false
    private val sendContentChange = Runnable {
        contentChangeScheduled = false
        sendContentChangedNow()
    }

    private var pendingScrollNode: LNode? = null
    private val sendScrollEvent = Runnable {
        val node = pendingScrollNode ?: return@Runnable
        pendingScrollNode = null
        sendScrollEventNow(node)
    }

    private val hostLocation = IntArray(2)
    private val scratchRect = Rect()

    init {
        anyActive = true
    }

    private class SemanticEntry(
        val id: Int,
        val node: LNode,
        val parentId: Int,
        val children: ArrayList<Int> = ArrayList(),
        var mergedText: String? = null,
        var mergedDescription: String? = null,
        val boundsInHost: Rect = Rect(),
        var visibleToUser: Boolean = false,
        var collectionRow: Int = -1,
        var collectionColumn: Int = -1,
    )

    // --- AccessibilityNodeProvider ----------------------------------------------------------

    override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
        if (virtualViewId == HOST_VIEW_ID) return createHostNodeInfo()
        ensureSnapshot()
        val entry = entries[virtualViewId] ?: return null
        return populateNodeInfo(entry)
    }

    override fun findFocus(focus: Int): AccessibilityNodeInfo? =
        when (focus) {
            AccessibilityNodeInfo.FOCUS_ACCESSIBILITY ->
                if (accessibilityFocusedId != UNDEFINED_ID)
                    createAccessibilityNodeInfo(accessibilityFocusedId)
                else null
            AccessibilityNodeInfo.FOCUS_INPUT -> {
                val focused = host.focus.focused ?: return null
                ensureSnapshot()
                val id = focused.accessibilityId()
                if (id != 0 && entries.containsKey(id)) createAccessibilityNodeInfo(id) else null
            }
            else -> null
        }

    override fun findAccessibilityNodeInfosByText(
        text: String?,
        virtualViewId: Int,
    ): List<AccessibilityNodeInfo> {
        if (text.isNullOrEmpty()) return emptyList()
        ensureSnapshot()
        val query = text.lowercase()
        val results = ArrayList<AccessibilityNodeInfo>()
        fun search(id: Int) {
            val entry = entries[id] ?: return
            val label = entryText(entry)?.toString()?.lowercase()
            val desc = entryContentDescription(entry)?.lowercase()
            if ((label != null && query in label) || (desc != null && query in desc)) {
                results += populateNodeInfo(entry)
            }
            for (childId in entry.children) search(childId)
        }
        if (virtualViewId == HOST_VIEW_ID) {
            for (childId in rootChildren) search(childId)
        } else {
            search(virtualViewId)
        }
        return results
    }

    override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
        if (virtualViewId == HOST_VIEW_ID) return host.performAccessibilityAction(action, arguments)
        ensureSnapshot()
        val entry = entries[virtualViewId] ?: return false
        val node = entry.node
        return when (action) {
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                if (accessibilityFocusedId == virtualViewId) return false
                accessibilityFocusedId = virtualViewId
                host.invalidate()
                sendEvent(
                    virtualViewId,
                    AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED,
                    classNameFor(node),
                )
                true
            }
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                if (accessibilityFocusedId != virtualViewId) return false
                accessibilityFocusedId = UNDEFINED_ID
                host.invalidate()
                sendEvent(
                    virtualViewId,
                    AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED,
                    classNameFor(node),
                )
                true
            }
            AccessibilityNodeInfo.ACTION_CLICK -> performClick(virtualViewId, node)
            AccessibilityNodeInfo.ACTION_LONG_CLICK -> performLongClick(virtualViewId, node)
            ACTION_DOUBLE_CLICK -> performDoubleClick(virtualViewId, node)
            AccessibilityNodeInfo.ACTION_FOCUS -> {
                if (!node.focusable || !node.isEnabled || !node.canTakeFocus) return false
                host.focus.requestFocus(node)
                flush()
                true
            }
            AccessibilityNodeInfo.ACTION_CLEAR_FOCUS -> {
                if (host.focus.focused !== node) return false
                host.focus.clearFocus()
                flush()
                true
            }
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ->
                if (node.rangeSetValue != null) adjustRange(node, +1)
                else performScroll(node, node.logicalForwardScrollDirection(), axisFilter = 0)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ->
                if (node.rangeSetValue != null) adjustRange(node, -1)
                else performScroll(node, -node.logicalForwardScrollDirection(), axisFilter = 0)
            ACTION_SET_PROGRESS -> {
                val set = node.rangeSetValue ?: return false
                val r = node.rangeInfo ?: return false
                if (
                    !node.isEnabled ||
                        arguments == null ||
                        !arguments.containsKey(ARG_PROGRESS_VALUE)
                )
                    return false
                node.invokeHandler {
                    set(arguments.getFloat(ARG_PROGRESS_VALUE).coerceIn(r[1], r[2]))
                }
                flush()
                true
            }
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id ->
                performScroll(node, +1, axisFilter = AXIS_VERTICAL)
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id ->
                performScroll(node, -1, axisFilter = AXIS_VERTICAL)
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id ->
                performScroll(node, +1, axisFilter = AXIS_HORIZONTAL)
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id ->
                performScroll(node, -1, axisFilter = AXIS_HORIZONTAL)
            AccessibilityNodeInfo.ACTION_SET_TEXT -> performSetText(virtualViewId, node, arguments)
            AccessibilityNodeInfo.ACTION_SET_SELECTION ->
                performSetSelection(virtualViewId, node, arguments)
            AccessibilityNodeInfo.ACTION_COPY ->
                (node as? TextFieldNode)
                    ?.takeIf { !it.isPassword }
                    ?.let { host.contextMenuAction(it, android.R.id.copy) } ?: false
            AccessibilityNodeInfo.ACTION_CUT ->
                (node as? TextFieldNode)
                    ?.takeIf { !it.isPassword && it.isEnabled }
                    ?.let { host.contextMenuAction(it, android.R.id.cut) } ?: false
            AccessibilityNodeInfo.ACTION_PASTE ->
                (node as? TextFieldNode)
                    ?.takeIf { it.isEnabled }
                    ?.let { host.contextMenuAction(it, android.R.id.paste) } ?: false
            else -> {
                val a = node.semanticsActions?.firstOrNull { it.id == action } ?: return false
                if (!node.isEnabled || !a.isAvailable()) return false
                var acted = false
                node.invokeHandler { acted = a.perform() }
                flush()
                acted
            }
        }
    }

    /** One accessibility step of an adjustable range ([LNode.setRangeAdjust]); false at the end. */
    private fun adjustRange(node: LNode, direction: Int): Boolean {
        val set = node.rangeSetValue ?: return false
        val r = node.rangeInfo ?: return false
        if (!node.isEnabled || r[2] <= r[1]) return false
        val step = node.rangeStep.takeIf { it > 0f } ?: ((r[2] - r[1]) / 20f)
        val next = (r[0] + direction * step).coerceIn(r[1], r[2])
        if (next == r[0]) return false
        node.invokeHandler { set(next) }
        flush()
        return true
    }

    // --- Explore-by-touch (hover events) ----------------------------------------------------

    /** Translates touch-exploration hover events into virtual view hover enter/exit events. */
    internal fun dispatchHoverEvent(event: MotionEvent): Boolean {
        val m = manager ?: return false
        if (!m.isEnabled || !m.isTouchExplorationEnabled) return false
        return when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_MOVE -> {
                ensureSnapshot()
                val hit = hitTestVirtual(event.x.toInt(), event.y.toInt())
                updateHovered(hit)
                hit != UNDEFINED_ID
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                if (hoveredId == UNDEFINED_ID) return false
                updateHovered(UNDEFINED_ID)
                true
            }
            else -> false
        }
    }

    private fun updateHovered(newId: Int) {
        if (newId == hoveredId) return
        val prev = hoveredId
        hoveredId = newId
        if (newId != UNDEFINED_ID) {
            val className = entries[newId]?.let { classNameFor(it.node) }
            sendEvent(newId, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER, className)
        }
        if (prev != UNDEFINED_ID) {
            val className = entries[prev]?.let { classNameFor(it.node) }
            sendEvent(prev, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT, className)
        }
    }

    private fun hitTestVirtual(x: Int, y: Int): Int {
        for (i in rootChildren.indices.reversed()) {
            val childId = rootChildren[i]
            if (childId < HOST_VIEW_ID) continue
            val hit = hitTestEntry(childId, x, y)
            if (hit != UNDEFINED_ID) return hit
        }
        return UNDEFINED_ID
    }

    private fun hitTestEntry(id: Int, x: Int, y: Int): Int {
        val entry = entries[id] ?: return UNDEFINED_ID
        if (!entry.visibleToUser || !entry.boundsInHost.contains(x, y)) return UNDEFINED_ID
        for (i in entry.children.indices.reversed()) {
            val childId = entry.children[i]
            if (childId < HOST_VIEW_ID) continue
            val hit = hitTestEntry(childId, x, y)
            if (hit != UNDEFINED_ID) return hit
        }
        // An overlay entry is a full-window pane container, not an explore-by-touch leaf.
        if (entry.node is OverlayEntryNode) return UNDEFINED_ID
        return id
    }

    // --- Host notifications -----------------------------------------------------------------

    /**
     * Called after layout or semantics changes; invalidates the snapshot and schedules an event.
     */
    internal fun onTreeUpdated() {
        snapshotDirty = true
        scheduleContentChanged()
    }

    /** Called when [FocusManager] moves focus from [old] to [new]. */
    internal fun onFocusChanged(old: LNode?, new: LNode?) {
        snapshotDirty = true
        if (!isEnabled()) return
        if (new != null) {
            ensureSnapshot()
            val id = new.accessibilityId()
            if (id != 0 && entries.containsKey(id)) {
                sendEvent(id, AccessibilityEvent.TYPE_VIEW_FOCUSED, classNameFor(new))
            }
        } else if (old != null) {
            scheduleContentChanged()
        }
    }

    /** Called when [node] scrolled (via touch drag, fling or an accessibility scroll action). */
    internal fun onScrolled(node: LNode) {
        snapshotDirty = true
        if (!isEnabled()) return
        if (pendingScrollNode == null) {
            pendingScrollNode = node
            host.postDelayed(sendScrollEvent, SCROLL_EVENT_DELAY_MS)
        } else {
            pendingScrollNode = node
        }
    }

    /** Cancels pending accessibility callbacks when the host detaches from its window. */
    internal fun onDetached() {
        host.removeCallbacks(sendContentChange)
        host.removeCallbacks(sendScrollEvent)
        contentChangeScheduled = false
        pendingScrollNode = null
        hoveredId = UNDEFINED_ID
        accessibilityFocusedId = UNDEFINED_ID
    }

    /** Returns the node that currently holds accessibility focus, or null. */
    internal fun accessibilityFocusedNode(): LNode? {
        if (accessibilityFocusedId == UNDEFINED_ID) return null
        ensureSnapshot()
        return entries[accessibilityFocusedId]?.node
    }

    /** Announces an overlay pane opening after the overlay stack has updated inertness. */
    internal fun onOverlayOpened(entryNode: OverlayEntryNode) {
        snapshotDirty = true
        if (!isEnabled()) return
        ensureSnapshot()
        clearStaleAccessibilityFocus()
        val id = entryNode.ensureAccessibilityId()
        sendPaneEvent(id, entryNode, appeared = true)
    }

    /** Announces an overlay pane closing after the overlay stack has updated inertness. */
    internal fun onOverlayClosed(entryNode: OverlayEntryNode) {
        snapshotDirty = true
        if (!isEnabled()) return
        ensureSnapshot()
        val id = entryNode.ensureAccessibilityId()
        sendPaneEvent(id, entryNode, appeared = false)
        clearStaleAccessibilityFocus()
    }

    /**
     * Moves accessibility focus to [target] via `ACTION_ACCESSIBILITY_FOCUS` if it is currently
     * exposed in the semantic tree. Returns true if focus is now on [target].
     */
    internal fun requestAccessibilityFocus(target: LNode): Boolean {
        ensureSnapshot()
        val id = target.accessibilityId()
        if (id == 0 || !entries.containsKey(id)) return false
        if (accessibilityFocusedId == id) return true
        return performAction(id, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
    }

    private fun clearStaleAccessibilityFocus() {
        if (
            accessibilityFocusedId != UNDEFINED_ID && !entries.containsKey(accessibilityFocusedId)
        ) {
            val stale = accessibilityFocusedId
            accessibilityFocusedId = UNDEFINED_ID
            sendEvent(stale, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED, null)
        }
    }

    private fun sendPaneEvent(virtualViewId: Int, entryNode: OverlayEntryNode, appeared: Boolean) {
        if (!isEnabled()) return
        val parent = host.parent ?: return
        // A window-state change, as Views (View.notifyViewAccessibilityStateChangedIfNeeded) and
        // Compose send for panes: TalkBack announces panes from those, not from content changes.
        val event = obtainEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        event.packageName = host.context.packageName
        event.className = classNameFor(entryNode)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            event.contentChangeTypes =
                if (appeared) {
                    AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED
                } else {
                    AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED
                }
        } else {
            event.contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
        }
        entryNode.paneTitle?.let { event.text.add(it) }
        event.setSource(host, virtualViewId)
        parent.requestSendAccessibilityEvent(host, event)
    }

    private fun scheduleContentChanged() {
        if (!isEnabled() || contentChangeScheduled) return
        contentChangeScheduled = true
        host.postDelayed(sendContentChange, CONTENT_CHANGE_DELAY_MS)
    }

    private fun sendContentChangedNow() {
        if (!isEnabled()) return
        ensureSnapshot()
        clearStaleAccessibilityFocus()
        val parent = host.parent ?: return
        val event = obtainEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        event.packageName = host.context.packageName
        event.className = host.javaClass.name
        event.contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
        event.setSource(host, HOST_VIEW_ID)
        parent.requestSendAccessibilityEvent(host, event)
    }

    private fun sendScrollEventNow(node: LNode) {
        if (!isEnabled()) return
        ensureSnapshot()
        val id = node.accessibilityId()
        if (id == 0 || !entries.containsKey(id)) return
        val parent = host.parent ?: return
        val event = obtainEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED)
        event.packageName = host.context.packageName
        event.className = classNameFor(node)
        event.setSource(host, id)
        when (node) {
            is LazyListNode -> {
                val placed = node.layout.placed
                event.itemCount = node.items?.count ?: placed.size
                if (placed.isNotEmpty()) {
                    event.fromIndex = placed.first().index
                    event.toIndex = placed.last().index
                }
            }
            is LazyGridNode -> {
                val placed = node.layout.placed
                event.itemCount = node.items?.count ?: placed.size
                if (placed.isNotEmpty()) {
                    event.fromIndex = placed.first().index
                    event.toIndex = placed.last().index
                }
            }
            else -> {
                event.scrollX = node.scrollX
                event.scrollY = node.scrollY
                event.maxScrollX = node.maxScrollX
                event.maxScrollY = node.maxScrollY
            }
        }
        parent.requestSendAccessibilityEvent(host, event)
    }

    private fun sendEvent(virtualViewId: Int, eventType: Int, className: CharSequence?) {
        if (!isEnabled()) return
        val parent = host.parent ?: return
        val event = obtainEvent(eventType)
        event.packageName = host.context.packageName
        if (className != null) event.className = className
        event.setSource(host, virtualViewId)
        parent.requestSendAccessibilityEvent(host, event)
    }

    private fun isEnabled(): Boolean = manager?.isEnabled == true

    // --- Actions ----------------------------------------------------------------------------

    private fun performClick(virtualViewId: Int, node: LNode): Boolean {
        if (!node.isEnabled) return false
        if (node is TextFieldNode) {
            host.focus.requestFocus(node)
            flush()
            sendEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED, classNameFor(node))
            return true
        }
        val onClick = node.onClick ?: return false
        node.invokeHandler(onClick)
        flush()
        snapshotDirty = true
        sendEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED, classNameFor(node))
        scheduleContentChanged()
        return true
    }

    private fun performLongClick(virtualViewId: Int, node: LNode): Boolean {
        if (!node.isEnabled) return false
        val onLongClick = node.onLongClick
        if (onLongClick != null) {
            node.invokeHandler(onLongClick)
            flush()
            snapshotDirty = true
            sendEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED, classNameFor(node))
            scheduleContentChanged()
            return true
        }
        if (node is TextFieldNode) {
            host.focus.requestFocus(node)
            flush()
            host.showTextMenu(node)
            sendEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED, classNameFor(node))
            return true
        }
        return false
    }

    private fun performDoubleClick(virtualViewId: Int, node: LNode): Boolean {
        if (!node.isEnabled) return false
        val onDoubleClick = node.onDoubleClick ?: return false
        node.invokeHandler(onDoubleClick)
        flush()
        snapshotDirty = true
        sendEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED, classNameFor(node))
        scheduleContentChanged()
        return true
    }

    private fun performScroll(node: LNode, direction: Int, axisFilter: Int): Boolean {
        if (!isScrollableContainer(node)) return false
        if (axisFilter == AXIS_VERTICAL && node.scrollsHorizontally) return false
        if (axisFilter == AXIS_HORIZONTAL && !node.scrollsHorizontally) return false
        if (!node.canScroll(direction)) return false
        val viewport =
            if (node.scrollsHorizontally) {
                node.measuredWidth - node.marginLeft - node.marginRight
            } else {
                node.measuredHeight - node.marginTop - node.marginBottom
            }
        val step = maxOf(1, (viewport * SCROLL_PAGE_FRACTION).toInt()) * direction
        val moved = node.scrollBy(step)
        if (moved == 0) return false
        snapshotDirty = true
        onScrolled(node)
        scheduleContentChanged()
        return true
    }

    private fun performSetText(virtualViewId: Int, node: LNode, arguments: Bundle?): Boolean {
        if (node !is TextFieldNode || !node.isEnabled) return false
        val state = node.state ?: return false
        val before = state.text
        val replacement =
            arguments
                ?.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
                ?.toString() ?: ""
        state.edit {
            replace(0, length, replacement)
            select(length)
        }
        flush()
        snapshotDirty = true
        val after = state.text
        if (isEnabled()) {
            val parent = host.parent
            if (parent != null) {
                val password = node.isPassword
                val event = obtainEvent(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)
                event.packageName = host.context.packageName
                event.className = classNameFor(node)
                event.setSource(host, virtualViewId)
                event.isPassword = password
                if (!password) {
                    event.beforeText = before
                    event.text.add(after)
                }
                event.fromIndex = 0
                event.removedCount = before.length
                event.addedCount = after.length
                parent.requestSendAccessibilityEvent(host, event)
            }
        }
        scheduleContentChanged()
        return true
    }

    private fun performSetSelection(virtualViewId: Int, node: LNode, arguments: Bundle?): Boolean {
        if (node !is TextFieldNode || !node.isEnabled) return false
        val state = node.state ?: return false
        val start =
            arguments?.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, -1) ?: -1
        val end =
            arguments?.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, -1) ?: -1
        if (start < 0 || end < 0) {
            state.edit { select(length) }
        } else {
            val len = state.text.length
            state.edit { select(start.coerceIn(0, len), end.coerceIn(0, len)) }
        }
        flush()
        if (isEnabled()) {
            val parent = host.parent
            if (parent != null) {
                val password = node.isPassword
                val sel = state.selection
                val event = obtainEvent(AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED)
                event.packageName = host.context.packageName
                event.className = classNameFor(node)
                event.setSource(host, virtualViewId)
                event.isPassword = password
                if (!password) {
                    event.text.add(state.text)
                }
                event.fromIndex = sel.min
                event.toIndex = sel.max
                event.itemCount = state.text.length
                parent.requestSendAccessibilityEvent(host, event)
            }
        }
        return true
    }

    // --- Semantic tree construction ---------------------------------------------------------

    private fun ensureSnapshot() {
        if (!snapshotDirty) return
        rebuildSnapshot()
    }

    private fun rebuildSnapshot() {
        snapshotDirty = false
        entries.clear()
        rootChildren.clear()
        nativeViews.clear()
        if (host.splashBlocksInput) {
            accessibilityFocusedId = UNDEFINED_ID
            hoveredId = UNDEFINED_ID
            return
        }
        val root = host.root ?: return
        val viewportW = if (host.width > 0) host.width else root.measuredWidth
        val viewportH = if (host.height > 0) host.height else root.measuredHeight
        val rootClip = Rect(0, 0, viewportW, viewportH)
        collectSemantic(
            root,
            parentId = HOST_VIEW_ID,
            originX = root.x,
            originY = root.y,
            clip = rootClip,
        )
    }

    private fun collectSemantic(
        node: LNode,
        parentId: Int,
        originX: Int,
        originY: Int,
        clip: Rect,
        collectionRow: Int = -1,
        collectionColumn: Int = -1,
    ) {
        // An overlay's outside-tap catcher and scrim are decorative: dismissal is back, as for
        // platform dialogs.
        if (
            node.isHidden ||
                node.isDormant ||
                node.isInert ||
                node.isUnplaced ||
                node.isSemanticsHidden ||
                node is OverlayCatcherNode
        )
            return

        // Stitch embedded native child views into the semantic tree in exact visual order.
        if (node is NativeViewNode) {
            val view = node.view
            if (view.parent === host && view.visibility == android.view.View.VISIBLE) {
                val sentinel = -(nativeViews.size + 2)
                nativeViews += view
                node.syncAccessibilityParent(host, parentId)
                if (parentId == HOST_VIEW_ID) {
                    rootChildren += sentinel
                } else {
                    entries[parentId]?.children?.add(sentinel)
                }
            }
            return
        }

        // The node's own box: with a layout chain (asymmetric or start/end padding, padding after a
        // size) the margin fields are zero and the box is a chain stage, not the outer bounds.
        val box = semanticBoxScratch
        node.ownBox(box)
        val boxLeft = originX + box[0]
        val boxTop = originY + box[1]
        val boxRight = originX + box[2]
        val boxBottom = originY + box[3]

        val clipped = Rect(boxLeft, boxTop, boxRight, boxBottom)
        val visible = clipped.intersect(clip) && !clipped.isEmpty

        // A clipping node bounds what its children can show and be touched in (hit testing prunes
        // the
        // same way), so their accessibility bounds — expanded touch targets included — stop at it
        // too.
        val childClip =
            if (isScrollableContainer(node) || node.isClipped) {
                if (visible) Rect(clipped) else Rect()
            } else {
                clip
            }
        val scrollOffsetX = node.childScrollOffsetX
        val scrollOffsetY = if (node.offsetsChildrenY) node.scrollY else 0

        if (!isSemanticNode(node)) {
            if (node.clearSemantics) return
            forEachVisualChild(node) { child ->
                collectSemantic(
                    child,
                    parentId = parentId,
                    originX = originX - scrollOffsetX + child.x + child.offsetX,
                    originY = originY - scrollOffsetY + child.y + child.offsetY,
                    clip = childClip,
                    collectionRow = collectionRow,
                    collectionColumn = collectionColumn,
                )
            }
            return
        }

        val id = node.ensureAccessibilityId()
        val entry =
            SemanticEntry(
                id = id,
                node = node,
                parentId = parentId,
                visibleToUser = visible,
                collectionRow = collectionRow,
                collectionColumn = collectionColumn,
            )
        val minTarget = node.minTouchTargetPx
        if (minTarget > 0) {
            var expLeft = boxLeft
            var expTop = boxTop
            var expRight = boxRight
            var expBottom = boxBottom
            val w = expRight - expLeft
            if (w < minTarget) {
                val extra = minTarget - w
                val leftPad = extra / 2
                expLeft -= leftPad
                expRight += extra - leftPad
            }
            val h = expBottom - expTop
            if (h < minTarget) {
                val extra = minTarget - h
                val topPad = extra / 2
                expTop -= topPad
                expBottom += extra - topPad
            }
            if (visible) {
                entry.boundsInHost.set(expLeft, expTop, expRight, expBottom)
                entry.boundsInHost.intersect(clip)
            } else {
                entry.boundsInHost.set(expLeft, expTop, expRight, expBottom)
            }
        } else if (visible) {
            entry.boundsInHost.set(clipped)
        } else {
            entry.boundsInHost.set(boxLeft, boxTop, boxRight, boxBottom)
        }
        entries[id] = entry
        if (parentId == HOST_VIEW_ID) {
            rootChildren += id
        } else {
            entries[parentId]?.children?.add(id)
        }

        // TextFieldNode owns its internal TextNode; clearAndSetSemantics stops merging and hides
        // descendants.
        if (node is TextFieldNode || node.clearSemantics) return

        if (mergesDescendants(node)) {
            val texts = ArrayList<String>(2)
            val descriptions = ArrayList<String>(1)
            if (node is TextNode && node.text.isNotEmpty()) texts += node.text.toString()
            mergeChildren(
                node,
                ownerId = id,
                originX = originX - scrollOffsetX,
                originY = originY - scrollOffsetY,
                clip = childClip,
                texts = texts,
                descriptions = descriptions,
            )
            if (texts.isNotEmpty()) entry.mergedText = texts.joinToString(", ")
            if (descriptions.isNotEmpty()) entry.mergedDescription = descriptions.joinToString(", ")
        } else {
            when (node) {
                is LazyListNode -> {
                    for (p in node.layout.placed) {
                        val child = node.nodes[p.key] ?: continue
                        val row = if (node.horizontal) 0 else p.index
                        val col = if (node.horizontal) p.index else 0
                        collectSemantic(
                            child,
                            parentId = id,
                            originX = originX - scrollOffsetX + child.x + child.offsetX,
                            originY = originY - scrollOffsetY + child.y + child.offsetY,
                            clip = childClip,
                            collectionRow = row,
                            collectionColumn = col,
                        )
                    }
                }
                is LazyGridNode -> {
                    for (p in node.layout.placed) {
                        val child = node.nodes[p.key] ?: continue
                        collectSemantic(
                            child,
                            parentId = id,
                            originX = originX - scrollOffsetX + child.x + child.offsetX,
                            originY = originY - scrollOffsetY + child.y + child.offsetY,
                            clip = childClip,
                            collectionRow = p.line,
                            collectionColumn = p.column,
                        )
                    }
                }
                else -> {
                    forEachVisualChild(node) { child ->
                        collectSemantic(
                            child,
                            parentId = id,
                            originX = originX - scrollOffsetX + child.x + child.offsetX,
                            originY = originY - scrollOffsetY + child.y + child.offsetY,
                            clip = childClip,
                        )
                    }
                    if (node.role == LNode.ROLE_TAB_LIST) {
                        val vertical = node.kind == LNode.COLUMN
                        var index = 0
                        for (childId in entry.children) {
                            if (childId < 0) continue
                            val tabEntry = entries[childId] ?: continue
                            tabEntry.collectionRow = if (vertical) index else 0
                            tabEntry.collectionColumn = if (vertical) 0 else index
                            index++
                        }
                    }
                }
            }
        }
    }

    /**
     * Merges non-interactive text and content descriptions into [ownerId] while keeping any nested
     * interactive or standalone semantic descendants as separate child virtual views.
     */
    private fun mergeChildren(
        parent: LNode,
        ownerId: Int,
        originX: Int,
        originY: Int,
        clip: Rect,
        texts: ArrayList<String>,
        descriptions: ArrayList<String>,
    ) {
        forEachVisualChild(parent) { child ->
            if (
                child.isHidden ||
                    child.isDormant ||
                    child.isInert ||
                    child.isUnplaced ||
                    child.isSemanticsHidden
            )
                return@forEachVisualChild
            val childOriginX = originX + child.x + child.offsetX
            val childOriginY = originY + child.y + child.offsetY
            if (isStandaloneSemantic(child)) {
                collectSemantic(
                    child,
                    parentId = ownerId,
                    originX = childOriginX,
                    originY = childOriginY,
                    clip = clip,
                )
                return@forEachVisualChild
            }
            if (child.clearSemantics) {
                child.contentDescription?.let { descriptions += it }
                return@forEachVisualChild
            }
            if (child is TextNode && child.text.isNotEmpty()) {
                texts += child.text.toString()
            } else if (child.contentDescription != null) {
                child.contentDescription?.let { descriptions += it }
            }
            val sx = child.childScrollOffsetX
            val sy = if (child.offsetsChildrenY) child.scrollY else 0
            mergeChildren(
                child,
                ownerId,
                childOriginX - sx,
                childOriginY - sy,
                clip,
                texts,
                descriptions,
            )
        }
    }

    /**
     * Iterates children in visual order (placed order for lazy containers, child order otherwise).
     */
    private inline fun forEachVisualChild(node: LNode, action: (LNode) -> Unit) =
        SemanticsTree.forEachVisualChild(node, action)

    private fun isSemanticNode(node: LNode): Boolean =
        SemanticsTree.isSemanticNode(node, isPlatformStandalone = node is NativeViewNode)

    /**
     * Interactive, scrollable, or explicitly-roled nodes that stay distinct even inside a
     * clickable.
     */
    private fun isStandaloneSemantic(node: LNode): Boolean =
        SemanticsTree.isStandaloneSemantic(node, isPlatformStandalone = node is NativeViewNode)

    private fun mergesDescendants(node: LNode): Boolean = SemanticsTree.mergesDescendants(node)

    private fun isScrollableContainer(node: LNode): Boolean =
        SemanticsTree.isScrollableContainer(node)

    // --- AccessibilityNodeInfo population ---------------------------------------------------

    private fun createHostNodeInfo(): AccessibilityNodeInfo {
        ensureSnapshot()
        val info = obtainNodeInfo(host)
        host.onInitializeAccessibilityNodeInfo(info)
        // The host is a container of virtual views; mark it non-focusable ViewGroup so TalkBack
        // descends into its virtual children instead of stopping on the full-screen host.
        info.className = "android.view.ViewGroup"
        info.isFocusable = false
        info.isFocused = false
        info.isClickable = false
        info.isImportantForAccessibility = true
        for (childId in rootChildren) {
            if (childId < HOST_VIEW_ID) info.addChild(nativeViews[-(childId + 2)])
            else info.addChild(host, childId)
        }
        return info
    }

    private fun populateNodeInfo(entry: SemanticEntry): AccessibilityNodeInfo {
        val node = entry.node
        val info = obtainNodeInfo()
        info.packageName = host.context.packageName
        info.className = classNameFor(node)
        info.setSource(host, entry.id)
        info.isImportantForAccessibility = true
        if (
            android.os.Build.VERSION.SDK_INT >= 28 &&
                entry.children.isEmpty() &&
                !isScrollableContainer(node) &&
                node !is OverlayEntryNode
        ) {
            info.isScreenReaderFocusable = true
        }
        if (android.os.Build.VERSION.SDK_INT >= 28 && node is OverlayEntryNode) {
            node.paneTitle?.let { info.paneTitle = it }
        }
        if (entry.parentId == HOST_VIEW_ID) {
            info.setParent(host)
        } else {
            info.setParent(host, entry.parentId)
        }
        for (childId in entry.children) {
            if (childId < HOST_VIEW_ID) info.addChild(nativeViews[-(childId + 2)])
            else info.addChild(host, childId)
        }

        // Role description for tabs (Android has no dedicated Tab class name that TalkBack
        // announces).
        if (node.role == LNode.ROLE_TAB) {
            info.extras.putCharSequence(ROLE_DESCRIPTION_KEY, "Tab")
        }
        // Links neither: TalkBack reads the role description ("Link"), as it does for a web link.
        if (node.role == LNode.ROLE_LINK) {
            info.extras.putCharSequence(ROLE_DESCRIPTION_KEY, "Link")
        }

        // Bounds in parent (host) and screen coordinates.
        @Suppress("DEPRECATION") info.setBoundsInParent(entry.boundsInHost)
        host.getLocationOnScreen(hostLocation)
        scratchRect.set(entry.boundsInHost)
        scratchRect.offset(hostLocation[0], hostLocation[1])
        info.setBoundsInScreen(scratchRect)
        info.isVisibleToUser = entry.visibleToUser

        val enabled = node.isEnabled
        info.isEnabled = enabled

        // Text, content description, state description, heading, live region.
        entryText(entry)?.let { info.text = it }
        entryContentDescription(entry)?.let { info.contentDescription = it }
        node.stateDescription?.let { stateDesc ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                info.stateDescription = stateDesc
            } else {
                info.extras.putCharSequence(STATE_DESCRIPTION_KEY, stateDesc)
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 28 && node.isHeading) {
            info.isHeading = true
        }
        if (node.liveRegion != android.view.View.ACCESSIBILITY_LIVE_REGION_NONE) {
            info.liveRegion = node.liveRegion
        }

        // Checkable / checked (checkbox, switch, radio) and selected (tabs, chips).
        if (node.checked != LNode.NOT_CHECKABLE) {
            info.isCheckable = true
            val checked = node.checked == LNode.CHECKED
            if (android.os.Build.VERSION.SDK_INT >= 36) {
                info.checked =
                    if (checked) AccessibilityNodeInfo.CHECKED_STATE_TRUE
                    else AccessibilityNodeInfo.CHECKED_STATE_FALSE
            } else {
                @Suppress("DEPRECATION")
                info.isChecked = checked
            }
        }
        if (node.selected) {
            info.isSelected = true
        }

        // Range info (determinate progress bars, sliders) announced as a percentage; a null range
        // on
        // ROLE_PROGRESS stays indeterminate (ProgressBar without RangeInfo).
        node.rangeInfo?.let { r ->
            if (r.size >= 3 && r[2] > r[1] && node.rangeSetValue != null && enabled) {
                // Adjustable (a slider): TalkBack's swipe up/down and the volume keys step it.
                if (r[0] < r[2])
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                if (r[0] > r[1])
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
                if (android.os.Build.VERSION.SDK_INT >= 24) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
                }
            }
            if (r.size >= 3 && r[2] > r[1]) {
                @Suppress("DEPRECATION")
                info.rangeInfo =
                    AccessibilityNodeInfo.RangeInfo.obtain(
                        AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT,
                        r[1],
                        r[2],
                        r[0],
                    )
            }
        }

        // CollectionItemInfo for items placed inside a LazyColumn, LazyRow or LazyVerticalGrid.
        if (entry.collectionRow >= 0 && entry.collectionColumn >= 0) {
            @Suppress("DEPRECATION")
            info.collectionItemInfo =
                AccessibilityNodeInfo.CollectionItemInfo.obtain(
                    entry.collectionRow,
                    1,
                    entry.collectionColumn,
                    1,
                    node.isHeading,
                    node.selected,
                )
        }

        // Focus state and actions.
        val isFocused = host.focus.focused === node
        info.isFocusable = node.focusable
        info.isFocused = isFocused
        if (node.focusable && enabled) {
            info.addAction(
                if (isFocused) AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_FOCUS
                else AccessibilityNodeInfo.AccessibilityAction.ACTION_FOCUS
            )
        }

        // Accessibility focus state and actions.
        val isA11yFocused = accessibilityFocusedId == entry.id
        info.isAccessibilityFocused = isA11yFocused
        info.addAction(
            if (isA11yFocused)
                AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
            else AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS
        )

        // Click, long-click, and double-click.
        val clickable = node.onClick != null || node is TextFieldNode
        info.isClickable = clickable
        if (clickable && enabled) {
            val label = node.clickLabel
            if (label != null) {
                info.addAction(
                    AccessibilityNodeInfo.AccessibilityAction(
                        AccessibilityNodeInfo.ACTION_CLICK,
                        label,
                    )
                )
            } else {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            }
        }
        val longClickable = node.onLongClick != null || node is TextFieldNode
        info.isLongClickable = longClickable
        if (longClickable && enabled) {
            val label = node.longClickLabel
            if (label != null) {
                info.addAction(
                    AccessibilityNodeInfo.AccessibilityAction(
                        AccessibilityNodeInfo.ACTION_LONG_CLICK,
                        label,
                    )
                )
            } else {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
            }
        }
        if (node.onDoubleClick != null && enabled) {
            val label = node.doubleClickLabel ?: "Double tap"
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_DOUBLE_CLICK, label))
        }
        // Custom and standard actions from SemanticsScope (expand, collapse, dismiss, "Archive").
        if (enabled)
            node.semanticsActions?.forEach { a ->
                if (a.isAvailable())
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(a.id, a.label))
            }

        // Editable text fields.
        if (node is TextFieldNode) {
            val password = node.isPassword
            info.isEditable = true
            info.isPassword = password
            info.inputType = node.inputType
            info.isMultiLine = !node.singleLine
            node.placeholderNode?.let { holder ->
                val hint = collectPlainText(holder)
                if (hint != null) {
                    info.hintText = hint
                    info.isShowingHintText = node.state?.text.isNullOrEmpty()
                }
            }
            val state = node.state
            if (state != null) {
                val sel = state.selection
                info.setTextSelection(sel.min, sel.max)
                if (state.maxLength != Int.MAX_VALUE) info.maxTextLength = state.maxLength
                if (enabled) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE)
                }
                if (!sel.collapsed && !password) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY)
                    if (enabled)
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CUT)
                }
            }
        }

        // CollectionInfo for non-scrollable TabList containers (announced as a single-selection
        // tab bar with tab counts and per-tab positions via CollectionItemInfo).
        if (node.role == LNode.ROLE_TAB_LIST) {
            val count = entry.children.count { it >= 0 }
            if (count > 0) {
                val vertical = node.kind == LNode.COLUMN
                val rows = if (vertical) count else 1
                val cols = if (vertical) 1 else count
                @Suppress("DEPRECATION")
                info.collectionInfo =
                    AccessibilityNodeInfo.CollectionInfo.obtain(
                        rows,
                        cols,
                        false,
                        AccessibilityNodeInfo.CollectionInfo.SELECTION_MODE_SINGLE,
                    )
            }
        }

        // Scroll containers and lazy lists/grids.
        if (isScrollableContainer(node)) {
            val forwardDir = node.logicalForwardScrollDirection()
            val canForward = node.canScroll(forwardDir)
            val canBackward = node.canScroll(-forwardDir)
            info.isScrollable = canForward || canBackward
            if (canForward) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            }
            if (canBackward) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            }
            if (node.scrollsHorizontally) {
                if (node.canScroll(1))
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT)
                if (node.canScroll(-1))
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT)
            } else {
                if (node.canScroll(1))
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN)
                if (node.canScroll(-1))
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP)
            }
            when (node) {
                is LazyListNode -> {
                    val count = node.items?.count ?: node.layout.placed.size
                    val rows = if (node.horizontal) 1 else count
                    val cols = if (node.horizontal) count else 1
                    @Suppress("DEPRECATION")
                    info.collectionInfo =
                        AccessibilityNodeInfo.CollectionInfo.obtain(rows, cols, false)
                }
                is LazyGridNode -> {
                    val count = node.items?.count ?: node.layout.placed.size
                    val cols = node.layout.columns
                    val rows = if (cols > 0) (count + cols - 1) / cols else 0
                    @Suppress("DEPRECATION")
                    info.collectionInfo =
                        AccessibilityNodeInfo.CollectionInfo.obtain(rows, cols, false)
                }
            }
        }

        return info
    }

    private fun entryText(entry: SemanticEntry): CharSequence? {
        val node = entry.node
        return when {
            node is TextFieldNode ->
                if (node.isPassword) null else (node.state?.text ?: node.textNode.text)
            node.clearSemantics -> null
            entry.mergedText != null -> entry.mergedText
            node is TextNode -> node.text
            else -> null
        }
    }

    private fun collectPlainText(root: LNode): String? {
        val parts = ArrayList<String>(1)
        fun walk(n: LNode) {
            if (n is TextNode && n.text.isNotEmpty()) parts += n.text.toString()
            val list = n.children ?: return
            for (i in 0 until list.size) walk(list[i])
        }
        walk(root)
        return if (parts.isEmpty()) null else parts.joinToString(", ")
    }

    private fun entryContentDescription(entry: SemanticEntry): String? {
        val node = entry.node
        if (node.contentDescription != null) return node.contentDescription
        // Only fall back to merged child image descriptions when there is no text, so TalkBack
        // doesn't suppress a button's text label in favor of an accompanying icon's description.
        if (entry.mergedText == null) return entry.mergedDescription
        return null
    }

    private fun classNameFor(node: LNode): CharSequence =
        when {
            node is TextFieldNode -> "android.widget.EditText"
            node.role == LNode.ROLE_BUTTON -> "android.widget.Button"
            node.role == LNode.ROLE_CHECKBOX -> "android.widget.CheckBox"
            node.role == LNode.ROLE_SWITCH -> "android.widget.Switch"
            node.role == LNode.ROLE_RADIO -> "android.widget.RadioButton"
            node.role == LNode.ROLE_TAB || node.role == LNode.ROLE_LINK -> "android.view.View"
            node.role == LNode.ROLE_TAB_LIST -> "android.widget.TabWidget"
            node.role == LNode.ROLE_RADIO_GROUP -> "android.widget.RadioGroup"
            node.role == LNode.ROLE_PROGRESS -> "android.widget.ProgressBar"
            node.role == LNode.ROLE_SLIDER -> "android.widget.SeekBar"
            node is LazyGridNode -> "android.widget.GridView"
            node is LazyListNode -> "android.widget.ListView"
            node.offsetsChildrenY -> "android.widget.ScrollView"
            node.offsetsChildrenX -> "android.widget.HorizontalScrollView"
            node is ImageNode -> "android.widget.ImageView"
            node is TextNode -> "android.widget.TextView"
            else -> "android.view.View"
        }

    @Suppress("DEPRECATION")
    private fun obtainNodeInfo(): AccessibilityNodeInfo = AccessibilityNodeInfo.obtain()

    @Suppress("DEPRECATION")
    private fun obtainNodeInfo(view: CrowView): AccessibilityNodeInfo =
        AccessibilityNodeInfo.obtain(view)

    @Suppress("DEPRECATION")
    private fun obtainEvent(eventType: Int): AccessibilityEvent =
        AccessibilityEvent.obtain(eventType)

    internal companion object {
        /**
         * Fast gate so [LNode] setters skip host lookups when accessibility has never been queried.
         */
        internal var anyActive: Boolean = false

        /** Custom accessibility action id for `Modifier.combinedClickable`'s `onDoubleClick`. */
        internal const val ACTION_DOUBLE_CLICK: Int = 0x2000_0001

        private const val UNDEFINED_ID = Int.MIN_VALUE
        private const val CONTENT_CHANGE_DELAY_MS = 100L
        private const val SCROLL_EVENT_DELAY_MS = 100L
        private const val SCROLL_PAGE_FRACTION = 0.8f
        private const val AXIS_VERTICAL = 1
        private const val AXIS_HORIZONTAL = 2
        private const val ROLE_DESCRIPTION_KEY = "AccessibilityNodeInfo.roleDescription"

        /**
         * `AccessibilityAction.ACTION_SET_PROGRESS.id` (API 24; a constant, so safe to name below
         * it) and its argument.
         */
        private const val ACTION_SET_PROGRESS = android.R.id.accessibilityActionSetProgress
        private const val ARG_PROGRESS_VALUE = AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE
        private const val STATE_DESCRIPTION_KEY =
            "androidx.view.accessibility.AccessibilityNodeInfoCompat.STATE_DESCRIPTION_KEY"
    }
}
