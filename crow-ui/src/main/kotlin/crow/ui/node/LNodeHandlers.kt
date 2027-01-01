package crow.ui.node

import crow.ui.node.LNode.Companion.F_FOCUSABLE
import crow.ui.node.LNode.Companion.ROLE_BUTTON
import crow.ui.node.LNode.Companion.ROLE_NONE

// Input handlers on a node: clicks, drags, transforms, press/hover/focus/key listeners, and the
// signal owner each of them runs under.

/**
 * Follows a live [crow.style.Interaction.DISABLED] change: [isEnabled] and [focusable] already read
 * the interaction, so this only drops focus when disabled and tells TalkBack. It never writes the
 * explicit [isDisabled] flag, so an explicit disable can't be undone by an interaction.
 */
internal fun LNode.onInteractionDisabledChanged(disabled: Boolean) {
    if (disabled) hostOf(this)?.hostFocus?.release(this)
    notifyAccessibilityChange()
}

/**
 * Links this node to its unstyled component's [interaction] so accessibility and focus follow
 * disabled state.
 */
internal fun LNode.setInteraction(
    interaction: crow.style.Interaction,
    feedInput: Boolean = false,
) {
    val e = ext()
    if (feedInput) e.feedsInteraction = true
    val prev = e.interaction
    if (prev === interaction) return
    prev?.detachAccessibilityNode(this)
    e.interaction = interaction
    interaction.attachAccessibilityNode(this)
    if (crow.signals.currentOwner() != null) {
        crow.signals.onCleanup { interaction.detachAccessibilityNode(this) }
    }
}

/** Attaches a drag gesture handler on this node for [horizontal] (true = X, false = Y). */
internal fun LNode.setDragHandler(horizontal: Boolean, handler: DragHandler) {
    val e = ext()
    if (horizontal) e.horizontalDrag = handler else e.verticalDrag = handler
}

/** Returns the enabled drag gesture handler on this node for [horizontal], or null. */
internal fun LNode.dragHandlerFor(horizontal: Boolean): DragHandler? {
    val h = if (horizontal) extOrNull?.horizontalDrag else extOrNull?.verticalDrag
    return if (h != null && h.isEnabled) h else null
}

/** Attaches a free 2D single-finger drag handler on this node (`Modifier.draggable2D`). */
internal fun LNode.setDrag2DHandler(handler: Drag2DHandler) {
    ext().drag2D = handler
}

/** Returns the enabled 2D drag handler on this node, or null. */
internal val LNode.drag2DHandler: Drag2DHandler?
    get() = extOrNull?.drag2D?.takeIf { it.enabled }

/** Attaches [connection] to this node in outer-to-inner modifier chain order. */
internal fun LNode.addNestedScrollConnection(connection: crow.ui.NestedScrollConnection) {
    val e = ext()
    val list =
        e.nestedScrollConnections
            ?: ArrayList<crow.ui.NestedScrollConnection>(1).also {
                e.nestedScrollConnections = it
            }
    list.add(connection)
}

/** Nested scroll connections on this node in outer-to-inner chain order, or null. */
internal val LNode.nestedScrollConnections: ArrayList<crow.ui.NestedScrollConnection>?
    get() = extOrNull?.nestedScrollConnections

/** Whether this node or any ancestor has a [crow.ui.NestedScrollConnection]. */
internal fun LNode.hasNestedScrollConnectionInChain(): Boolean {
    var node: LNode? = this
    while (node != null) {
        if (node.extOrNull?.nestedScrollConnections != null) return true
        node = node.parent
    }
    return false
}

internal val LNode.clickOwner: crow.signals.Owner?
    get() = extOrNull?.clickOwner

/**
 * Records [owner] (or the current one) as this node's handler owner if it has none, and returns it
 * when it differs, so a callback added by another modifier on the same node still runs under the
 * owner it was created in (`CORE-COMPLETION.md` §3.2).
 */
internal fun NodeExt.adoptHandlerOwner(owner: crow.signals.Owner?): crow.signals.Owner? {
    val resolved = owner ?: crow.signals.currentOwner()
    if (handlerOwner == null) handlerOwner = resolved
    return resolved?.takeIf { it !== handlerOwner }
}

internal inline fun <R> runOwned(owner: crow.signals.Owner, crossinline block: () -> R): R =
    if (owner.isDisposed) block() else crow.signals.runWithOwner(owner) { block() }

/** Sets only the click handler: not focusable, no role (an overlay's outside-tap catcher). */
internal fun LNode.setClickHandler(onClick: (() -> Unit)?) {
    val e = ext()
    e.onClick = onClick
    if (onClick != null) e.clickOwner = crow.signals.currentOwner()
}

internal fun LNode.setClickable(
    role: Int = ROLE_BUTTON,
    onClick: () -> Unit,
    owner: crow.signals.Owner? = crow.signals.currentOwner(),
) {
    val e = ext()
    e.onClick = onClick
    e.clickOwner = owner ?: crow.signals.currentOwner()
    if (this is TextNode && tapsText) return
    if (e.role == ROLE_NONE) e.role = role
    set(F_FOCUSABLE, true)
}

/** Configures combined-click options (long click, double click, labels, enabled state). */
internal fun LNode.setCombinedClickOptions(
    enabled: Boolean,
    clickLabel: String?,
    onLongClick: (() -> Unit)?,
    longClickLabel: String?,
    onDoubleClick: (() -> Unit)?,
    doubleClickLabel: String?,
    hapticOnLongClick: Boolean,
    owner: crow.signals.Owner? = crow.signals.currentOwner(),
) {
    val e = ext()
    if (e.clickOwner == null && (onLongClick != null || onDoubleClick != null)) {
        e.clickOwner = owner ?: crow.signals.currentOwner()
    }
    isDisabled = !enabled
    e.clickLabel = clickLabel
    if (onLongClick != null) {
        e.onLongClick = onLongClick
        e.longClickLabel = longClickLabel
        e.touchLongClick = true
        e.hapticOnLongClick = hapticOnLongClick
    }
    if (onDoubleClick != null) {
        e.onDoubleClick = onDoubleClick
        e.doubleClickLabel = doubleClickLabel
    }
    notifyAccessibilityChange()
}

internal fun LNode.captureHandlerOwner() {
    val e = ext()
    if (e.handlerOwner == null) e.handlerOwner = crow.signals.currentOwner()
}

/**
 * Runs a click, long-click, or double-click callback for this node in the committed
 * [crow.signals.handlerView] under the [crow.signals.Owner] captured by its click modifier (if
 * still live), falling back to [NodeExt.handlerOwner] when only general handlers were set.
 */
internal inline fun <R> LNode.invokeClickHandler(crossinline block: () -> R): R {
    val owner = extOrNull?.let { it.clickOwner ?: it.handlerOwner }
    return if (owner != null && !owner.isDisposed) {
        crow.signals.runWithOwner(owner) { crow.signals.handlerView { block() } }
    } else {
        crow.signals.handlerView { block() }
    }
}

/**
 * Runs an input, layout, or accessibility callback for this node in the committed
 * [crow.signals.handlerView] under the [crow.signals.Owner] that attached its handlers (if still
 * live), so context lookups such as `router()` or `LocalQueryClient.current` work inside event
 * handlers without capturing.
 */
internal inline fun <R> LNode.invokeHandler(crossinline block: () -> R): R {
    val owner = extOrNull?.let { it.handlerOwner ?: it.clickOwner }
    return if (owner != null && !owner.isDisposed) {
        crow.signals.runWithOwner(owner) { crow.signals.handlerView { block() } }
    } else {
        crow.signals.handlerView { block() }
    }
}

/** X coordinate of the most recent tap or long-press in this node's box coordinates. */
/**
 * The selection of the text in this node, when it can be selected ([crow.ui.SelectionContainer]).
 */
internal var LNode.textSelection: TextSelectionController?
    get() = extOrNull?.textSelection
    set(value) {
        ext().textSelection = value
    }

/** Whether the text in this node stays out of a selection around it. */
internal var LNode.selectionDisabled: Boolean
    get() = extOrNull?.selectionDisabled == true
    set(value) {
        ext().selectionDisabled = value
    }

/** The selection that covers this text, or null when it can't be selected. */
internal fun TextNode.enclosingSelection(): TextSelectionController? {
    var node: LNode = this
    while (true) {
        node.textSelection?.let {
            return it
        }
        if (node.selectionDisabled || (node !== this && node.onClick != null)) return null
        node = node.parent ?: return null
    }
}

/**
 * Whether a click does something wherever it lands: false for a text that only looks for a link
 * under the finger, which isn't a button to TalkBack or a stop for the keyboard.
 */
internal val LNode.isClickAction: Boolean
    get() = onClick != null && (this !is TextNode || !tapsText || tapOpensLink)

internal val LNode.lastPointerLocalX: Float
    get() = extOrNull?.lastPointerLocalX ?: Float.NaN

/** Y coordinate of the most recent tap or long-press in this node's box coordinates. */
internal val LNode.lastPointerLocalY: Float
    get() = extOrNull?.lastPointerLocalY ?: Float.NaN

internal fun LNode.setLastPointerLocal(x: Float, y: Float) {
    val e = ext()
    e.lastPointerLocalX = x
    e.lastPointerLocalY = y
}

/** Multi-touch transform handler installed on this node, or `null`. */
internal val LNode.transformHandler: TransformHandler?
    get() = extOrNull?.transformHandler

/**
 * Registers a multi-touch transform handler (pinch-to-zoom, 2-finger pan, rotation) on this node.
 */
internal fun LNode.setTransformHandler(handler: TransformHandler?) {
    ext().transformHandler = handler
}

/**
 * Adds an additional press-state listener without clobbering [setOnPressedChanged]; returns a
 * remover.
 */
internal fun LNode.addOnPressedChanged(listener: (pressed: Boolean) -> Unit): () -> Unit {
    val e = ext()
    if (e.handlerOwner == null) e.handlerOwner = crow.signals.currentOwner()
    val list =
        e.extraPressedChanged ?: ArrayList<(Boolean) -> Unit>(1).also { e.extraPressedChanged = it }
    list += listener
    return { extOrNull?.extraPressedChanged?.remove(listener) }
}

internal fun LNode.notifyPressed(
    pressed: Boolean,
    localX: Float = Float.NaN,
    localY: Float = Float.NaN,
) {
    val e = extOrNull ?: return
    if (pressed && localX.isFinite() && localY.isFinite()) {
        e.interactionState?.setPendingPressPoint(localX, localY)
    }
    if (e.feedsInteraction) {
        e.interaction?.let { inter ->
            invokeHandler {
                inter.set(
                    crow.style.Interaction.PRESSED,
                    pressed && !inter.peek(crow.style.Interaction.DISABLED),
                )
            }
        }
    }
    e.onPressedChanged?.let { cb -> invokeHandler { cb(pressed) } }
    val extras = e.extraPressedChanged ?: return
    for (i in extras.indices.reversed()) {
        val cb = extras.getOrNull(i) ?: continue
        invokeHandler { cb(pressed) }
    }
}

/**
 * Calls [listener] when a pointer (mouse, stylus, trackpad) enters or leaves this node; nodes with
 * listeners take hover whether or not they're clickable, and an ancestor stays hovered while the
 * pointer is over its child. Several modifiers can listen on one node (a control's interaction
 * state and a tooltip trigger): call the returned function to stop.
 */
internal fun LNode.addOnHoveredChanged(listener: (hovered: Boolean) -> Unit): () -> Unit =
    addOnHoveredChangedWithOwner(listener, crow.signals.currentOwner())

internal fun LNode.addOnHoveredChangedWithOwner(
    listener: (hovered: Boolean) -> Unit,
    owner: crow.signals.Owner?,
): () -> Unit {
    val e = ext()
    val own = e.adoptHandlerOwner(owner)
    val bound: (Boolean) -> Unit =
        if (own == null) listener else { hovered -> runOwned(own) { listener(hovered) } }
    val list =
        e.onHoveredChanged ?: ArrayList<(Boolean) -> Unit>(2).also { e.onHoveredChanged = it }
    list += bound
    return { extOrNull?.onHoveredChanged?.remove(bound) }
}

/** Whether something listens for hover on this node ([addOnHoveredChanged] or interaction). */
internal val LNode.hasHoverListeners: Boolean
    get() {
        val e = extOrNull ?: return false
        return e.feedsInteraction || e.onHoveredChanged?.isNotEmpty() == true
    }

internal fun LNode.notifyHovered(hovered: Boolean) {
    val e = extOrNull ?: return
    if (e.feedsInteraction) {
        e.interaction?.let { inter ->
            invokeHandler {
                inter.set(
                    crow.style.Interaction.HOVERED,
                    hovered && !inter.peek(crow.style.Interaction.DISABLED),
                )
            }
        }
    }
    val list = e.onHoveredChanged ?: return
    for (i in list.indices.reversed()) {
        val cb = list.getOrNull(i) ?: continue
        invokeHandler { cb(hovered) }
    }
}

internal fun LNode.addOnFocusChangedWithOwner(
    listener: (focused: Boolean, visible: Boolean) -> Unit,
    owner: crow.signals.Owner?,
): () -> Unit {
    val e = ext()
    val own = e.adoptHandlerOwner(owner)
    val bound: (Boolean, Boolean) -> Unit =
        if (own == null) listener
        else { focused, visible -> runOwned(own) { listener(focused, visible) } }
    val list =
        e.onFocusChanged ?: ArrayList<(Boolean, Boolean) -> Unit>(2).also { e.onFocusChanged = it }
    list += bound
    return { extOrNull?.onFocusChanged?.remove(bound) }
}

internal fun LNode.notifyFocused(focused: Boolean, visible: Boolean) {
    val e = extOrNull ?: return
    if (e.feedsInteraction) {
        e.interaction?.let { inter ->
            invokeHandler {
                inter.set(crow.style.Interaction.FOCUSED, focused)
                inter.set(crow.style.Interaction.FOCUS_VISIBLE, focused && visible)
            }
        }
    }
    val list = e.onFocusChanged ?: return
    for (i in list.indices.reversed()) {
        val listener = list.getOrNull(i) ?: continue
        invokeHandler { listener(focused, visible) }
    }
}

/**
 * Calls [handler] with hardware key events (down and up) while this node or a descendant has focus,
 * the focused node first, then outwards to its ancestors until one returns true. A focused text
 * field edits first and passes on only keys it doesn't use.
 */
internal fun LNode.addOnKeyEvent(handler: (crow.ui.PlatformKeyEvent) -> Boolean): () -> Unit =
    addOnKeyEventWithOwner(handler, crow.signals.currentOwner())

internal fun LNode.addOnKeyEventWithOwner(
    handler: (crow.ui.PlatformKeyEvent) -> Boolean,
    owner: crow.signals.Owner?,
): () -> Unit {
    val e = ext()
    val own = e.adoptHandlerOwner(owner)
    val bound: (crow.ui.PlatformKeyEvent) -> Boolean =
        if (own == null) handler else { event -> runOwned(own) { handler(event) } }
    val list =
        e.onKeyEvent
            ?: ArrayList<(crow.ui.PlatformKeyEvent) -> Boolean>(1).also { e.onKeyEvent = it }
    list += bound
    return { extOrNull?.onKeyEvent?.remove(bound) }
}

/** Offers [event] to this node's key handlers, then its ancestors'; true when one took it. */
internal fun LNode.dispatchKeyEvent(event: crow.ui.PlatformKeyEvent): Boolean {
    var node: LNode? = this
    while (node != null) {
        val list = node.extOrNull?.onKeyEvent
        if (list != null) {
            for (i in list.indices.reversed()) {
                val handler = list.getOrNull(i) ?: continue
                if (node.invokeHandler { handler(event) }) return true
            }
        }
        node = node.parent
    }
    return false
}

/** Gesture drag handler attached to an [LNode] by `Modifier.draggable`. */
internal class DragHandler(
    val onDelta: (Float) -> Float,
    val onDragStarted: ((crow.ui.Offset) -> Unit)?,
    val onDragStopped: ((Float) -> Unit)?,
    val enabled: Boolean,
    val reverseDirection: Boolean,
    val interaction: crow.style.Interaction?,
    /** `Modifier.draggable(startDragImmediately = true)`: the drag starts at the touch down. */
    val startImmediately: Boolean = false,
    /**
     * Optional dynamic enablement predicate (e.g. `Pager`'s live `userScrollEnabled` prop),
     * evaluated untracked on gesture hit-test.
     */
    val enabledProvider: (() -> Boolean)? = null,
    /** Gets what neither [onDelta] nor anything around the node took of a drag step. */
    val onLeftover: ((Float) -> Unit)? = null,
    /**
     * Mounting owner captured so drag callbacks resolve contexts such as `router()` or theme
     * locals.
     */
    val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) {
    val isEnabled: Boolean
        get() = enabledProvider?.let { crow.signals.untrack(it) } ?: enabled

    inline fun <R> invoke(crossinline block: () -> R): R {
        val o = owner
        return if (o != null && !o.isDisposed) {
            crow.signals.runWithOwner(o) { crow.signals.handlerView { block() } }
        } else {
            crow.signals.handlerView { block() }
        }
    }
}

/** Single-finger 2D drag gesture handler attached to an [LNode] by `Modifier.draggable2D`. */
internal class Drag2DHandler(
    val onDelta: (crow.ui.Offset) -> crow.ui.Offset,
    val onDragStarted: ((crow.ui.Offset) -> Unit)?,
    val onDragStopped: ((crow.ui.Velocity) -> Unit)?,
    val enabled: Boolean,
    val interaction: crow.style.Interaction?,
    val startImmediately: Boolean = false,
    val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) {
    inline fun <R> invoke(crossinline block: () -> R): R {
        val o = owner
        return if (o != null && !o.isDisposed) {
            crow.signals.runWithOwner(o) { crow.signals.handlerView { block() } }
        } else {
            crow.signals.handlerView { block() }
        }
    }
}

/** Multi-touch transform gesture handler attached to an [LNode] by `Modifier.transformable`. */
internal class TransformHandler(
    val onTransform: (zoomChange: Float, panChange: crow.ui.Offset, rotationChange: Float) -> Unit,
    val lockRotationOnZoomPan: Boolean = false,
    val enabled: Boolean = true,
    /**
     * Mounting owner captured so multi-touch callbacks resolve contexts such as theme locals or
     * router.
     */
    val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) {
    inline fun <R> invoke(crossinline block: () -> R): R {
        val o = owner
        return if (o != null && !o.isDisposed) {
            crow.signals.runWithOwner(o) { crow.signals.handlerView { block() } }
        } else {
            crow.signals.handlerView { block() }
        }
    }
}
