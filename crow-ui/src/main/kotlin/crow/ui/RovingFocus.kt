package crow.ui

import android.view.KeyEvent
import crow.signals.Lane
import crow.signals.Owner
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.ui.node.LNode
import crow.ui.node.LazyListNode
import crow.ui.node.RovingGroupDelegate
import crow.ui.node.SemanticsTree
import crow.ui.node.addOnFocusChangedWithOwner
import crow.ui.node.addOnKeyEventWithOwner
import crow.ui.node.addOnPlaced
import crow.ui.node.hostFocus
import crow.ui.node.invokeClickHandler
import java.util.IdentityHashMap

/** Directional axis for arrow and D-pad navigation inside a [RovingFocusState] composite group. */
public enum class RovingOrientation {
    /** Left/Right arrows (mirrored in RTL); vertical arrows pass through unhandled. */
    Horizontal,

    /** Up/Down arrows; horizontal arrows pass through unhandled. */
    Vertical,

    /**
     * All four directional arrows (`Left`/`Up` move backward, `Right`/`Down` move forward, with
     * horizontal arrows mirrored in RTL). Standard for WAI-ARIA radio groups and wrapping toolbars.
     */
    Both,
}

/** Why focus moved inside a [RovingFocusState] group (reported to [RovingFocusState.onMove]). */
public enum class RovingMoveReason {
    /** Directional arrow or D-pad key press. */
    Arrow,

    /** `Home` key jump to the first enabled item. */
    Home,

    /** `End` key jump to the last enabled item. */
    End,

    /** Printable keystroke matched via [TypeaheadState]. */
    Typeahead,

    /** Focus recovered to a neighbor after the focused item became disabled or unmounted. */
    Recovery,

    /** Imperative call to [RovingFocusState.focus], [RovingFocusState.focusFirst], etc. */
    Programmatic,
}

internal fun rovingDirectionDelta(
    keyCode: Int,
    orientation: RovingOrientation,
    rtl: Boolean,
    reverseVertical: Boolean = false,
    reverseHorizontal: Boolean = false,
): Int =
    when (keyCode) {
        KeyCodes.DPAD_RIGHT ->
            if (
                orientation == RovingOrientation.Horizontal || orientation == RovingOrientation.Both
            ) {
                if (rtl != reverseHorizontal) -1 else 1
            } else {
                0
            }
        KeyCodes.DPAD_LEFT ->
            if (
                orientation == RovingOrientation.Horizontal || orientation == RovingOrientation.Both
            ) {
                if (rtl != reverseHorizontal) 1 else -1
            } else {
                0
            }
        KeyCodes.DPAD_DOWN ->
            if (
                orientation == RovingOrientation.Vertical || orientation == RovingOrientation.Both
            ) {
                if (reverseVertical) -1 else 1
            } else {
                0
            }
        KeyCodes.DPAD_UP ->
            if (
                orientation == RovingOrientation.Vertical || orientation == RovingOrientation.Both
            ) {
                if (reverseVertical) 1 else -1
            } else {
                0
            }
        else -> 0
    }

internal fun rovingEdgeIndex(
    count: Int,
    first: Boolean,
    isEnabledAt: (Int) -> Boolean,
): Int {
    if (count <= 0) return -1
    if (first) {
        for (i in 0 until count) if (isEnabledAt(i)) return i
    } else {
        for (i in count - 1 downTo 0) if (isEnabledAt(i)) return i
    }
    return -1
}

internal fun rovingStepIndex(
    count: Int,
    currentIndex: Int,
    delta: Int,
    loop: Boolean,
    isEnabledAt: (Int) -> Boolean,
): Int {
    if (count <= 0) return -1
    if (delta == 0) {
        return if (currentIndex in 0 until count && isEnabledAt(currentIndex)) currentIndex else -1
    }
    val sign = if (delta > 0) 1 else -1
    if (currentIndex !in 0 until count) {
        return rovingEdgeIndex(count, first = sign > 0, isEnabledAt = isEnabledAt)
    }
    if (loop) {
        for (step in 1..count) {
            val idx = Math.floorMod(currentIndex + step * sign, count)
            if (isEnabledAt(idx)) return idx
        }
        return -1
    }
    var idx = currentIndex + sign
    while (idx in 0 until count) {
        if (isEnabledAt(idx)) return idx
        idx += sign
    }
    return if (isEnabledAt(currentIndex)) currentIndex else -1
}

internal fun rovingRecoveryIndex(
    count: Int,
    lostIndex: Int,
    isEnabledAt: (Int) -> Boolean,
): Int {
    if (count <= 0) return -1
    val clamped = lostIndex.coerceIn(0, count)
    for (i in clamped until count) {
        if (isEnabledAt(i)) return i
    }
    for (i in (clamped - 1) downTo 0) {
        if (isEnabledAt(i)) return i
    }
    return -1
}

internal class MountedRovingItem<K : Any>(
    val key: K,
    val node: LNode,
    val enabled: (() -> Boolean)?,
    val preferred: (() -> Boolean)?,
    val label: (() -> String?)?,
    val onActivate: (() -> Unit)?,
) {
    fun isEnabledNow(): Boolean {
        if (!node.isEnabled || !node.canTakeFocus) return false
        return enabled?.invoke() != false
    }

    fun resolveLabel(): String? =
        label?.invoke() ?: node.contentDescription ?: SemanticsTree.collectPlainText(node)
}

internal class LazyRovingCatalog<K : Any>(
    val lazyListState: LazyListState,
    val count: () -> Int,
    val keyAt: (Int) -> K,
    val enabledAt: (Int) -> Boolean,
    val labelAt: (Int) -> String?,
)

/**
 * Signal-native roving-focus controller for composite widgets (tabs, segmented controls, radio
 * groups, menus, toolbars, and listboxes), modeled after `ui-sdk`'s `createRovingFocus`.
 *
 * Collapses the entire group to a single Tab stop in [crow.ui.node.FocusManager] while keeping
 * every enabled item focusable for directional keys, `Home`/`End`, typeahead, programmatic focus,
 * and TalkBack swipe exploration.
 *
 * Attach [Modifier.rovingFocus] to the composite container and [Modifier.rovingItem] to each item.
 * For virtualized lists (`LazyColumn` / `LazyRow`), use the `LazyListState` overload of
 * [Modifier.rovingFocus] so off-screen items scroll into view and receive focus on the same frame.
 *
 * @param K Stable item key type (e.g., `String`, `Int`, or opaque `Any` for slot-based groups).
 * @param orientation Arrow/D-pad axis handled by this group (horizontal arrows mirror in RTL).
 * @param loop Whether stepping past the first or last enabled item wraps around.
 * @param remember When `true` (default), focusing an item remembers it as the Tab re-entry stop.
 *   When `false` (radio groups, single-choice tabs), Tab re-entry always lands on the preferred
 *   item ([preferredKey] or an item's `preferred` predicate).
 * @param selectionFollowsFocus When `true` (automatic activation), arrow/`Home`/`End`/typeahead
 *   moves within the group immediately activate the target item; Tab-entering the group never
 *   auto-activates. When `false` (manual activation), `Enter`/`Space`/`DPAD_CENTER` activate.
 * @param typeahead Optional [TypeaheadState] enabling printable-character jump matching.
 * @param initialActiveKey Optional initial [activeKey] before any item receives focus.
 * @param preferredKey Optional live provider returning the preferred Tab-entry key (for example the
 *   selected tab or radio option).
 * @param onMove Optional callback invoked after focus moves inside the group with the target key
 *   and [RovingMoveReason].
 */
public class RovingFocusState<K : Any>(
    public val orientation: RovingOrientation = RovingOrientation.Vertical,
    public val loop: Boolean = false,
    public val remember: Boolean = true,
    public val selectionFollowsFocus: Boolean = false,
    public val typeahead: TypeaheadState? = null,
    initialActiveKey: K? = null,
    public val preferredKey: (() -> K?)? = null,
    public val onMove: ((key: K, reason: RovingMoveReason) -> Unit)? = null,
) {
    private val activeKeySignal = externalSignal<K?>(initialActiveKey, lane = Lane.Immediate)
    private val focusedKeySignal = externalSignal<K?>(null, lane = Lane.Immediate)

    private val mountedByKey = LinkedHashMap<K, MountedRovingItem<K>>()
    private val mountedByNode = IdentityHashMap<LNode, MountedRovingItem<K>>()

    private var containerNode: LNode? = null
    private var containerOwner: Owner? = null
    private var lazyCatalog: LazyRovingCatalog<K>? = null

    private var pendingFocusKey: K? = null
    private var pendingFocusFromKeyboard: Boolean = false
    private var pendingActivate: Boolean = false
    private var pendingGeneration: Int = 0

    private var sentinelTargetIndex: Int = -1
    private var sentinelTargetKey: K? = null

    /**
     * Key of the remembered active item (the Tab re-entry stop when [remember] is `true`), or
     * `null` if no item has been active yet. Tracked.
     */
    public val activeKey: K?
        get() = activeKeySignal.value

    /**
     * Key of the item that currently holds input focus, or `null` when focus is outside. Tracked.
     */
    public val focusedKey: K?
        get() = focusedKeySignal.value

    /**
     * Updates [activeKey] without moving input focus (for example, synchronizing the Tab re-entry
     * stop after a pointer tap).
     */
    public fun setActive(key: K?) {
        if (activeKeySignal.peek() != key) activeKeySignal.value = key
    }

    /**
     * Moves input focus to the enabled item identified by [key].
     *
     * For virtualized lists (`LazyColumn`/`LazyRow`), scrolls [key] into view if unmounted and
     * focuses it once placed. Returns `true` if [key] exists and is enabled, or `false` otherwise.
     * Must be called on the UI thread.
     */
    public fun focus(key: K, fromKeyboard: Boolean = false): Boolean {
        val catalog = lazyCatalog
        if (catalog != null) {
            val n = catalog.count()
            for (i in 0 until n) {
                if (catalog.keyAt(i) == key) {
                    if (!isLazyIndexEnabled(catalog, i)) return false
                    return focusLazyIndex(
                        catalog,
                        index = i,
                        fromKeyboard = fromKeyboard,
                        reason = RovingMoveReason.Programmatic,
                    )
                }
            }
            return false
        }
        val item = mountedByKey[key] ?: return false
        if (!item.isEnabledNow()) return false
        return focusMountedItem(
            item,
            fromKeyboard = fromKeyboard,
            reason = RovingMoveReason.Programmatic,
        )
    }

    /**
     * Moves input focus to the first enabled item in the group. Returns `true` if one exists. Must
     * be called on the UI thread.
     */
    public fun focusFirst(fromKeyboard: Boolean = false): Boolean =
        moveToEdge(
            first = true,
            fromKeyboard = fromKeyboard,
            reason = RovingMoveReason.Programmatic,
        )

    /**
     * Moves input focus to the last enabled item in the group. Returns `true` if one exists. Must
     * be called on the UI thread.
     */
    public fun focusLast(fromKeyboard: Boolean = false): Boolean =
        moveToEdge(
            first = false,
            fromKeyboard = fromKeyboard,
            reason = RovingMoveReason.Programmatic,
        )

    /**
     * Moves input focus by [delta] steps (`> 0` forward, `< 0` backward), skipping disabled items
     * and honoring [loop]. Returns `true` if a target enabled item was resolved. Must be called on
     * the UI thread.
     */
    public fun move(delta: Int, fromKeyboard: Boolean = true): Boolean =
        moveBy(delta = delta, fromKeyboard = fromKeyboard, reason = RovingMoveReason.Programmatic)

    internal val delegate: RovingGroupDelegate =
        object : RovingGroupDelegate {
            override fun tabStopForEntry(forward: Boolean): LNode? = resolveTabStopForEntry(forward)

            override fun recoverFocusFrom(node: LNode, focusVisible: Boolean): Boolean =
                recoverFocusFromNode(node, focusVisible)

            override fun onSentinelFocused(fromKeyboard: Boolean): Boolean =
                handleSentinelFocused(fromKeyboard)

            override fun focusEdge(first: Boolean, fromKeyboard: Boolean): Boolean =
                moveToEdge(first, fromKeyboard, RovingMoveReason.Programmatic)
        }

    internal fun attachContainer(
        node: LNode,
        owner: Owner?,
        catalog: LazyRovingCatalog<K>?,
    ) {
        containerNode = node
        containerOwner = owner
        lazyCatalog = catalog
        node.rovingContainer = delegate
    }

    internal fun detachContainer(node: LNode) {
        if (containerNode === node) {
            node.rovingContainer = null
            containerNode = null
            containerOwner = null
            lazyCatalog = null
            clearPendingFocus()
        }
    }

    internal fun registerItem(item: MountedRovingItem<K>) {
        mountedByKey[item.key] = item
        mountedByNode[item.node] = item
        item.node.rovingGroup = delegate
        item.node.setFocusable(true)
    }

    internal fun onItemPlaced(key: K, node: LNode) {
        if (pendingFocusKey != key) return
        val item = mountedByNode[node] ?: return
        if (!item.isEnabledNow()) return
        val fromKb = pendingFocusFromKeyboard
        val shouldActivate = pendingActivate
        val gen = pendingGeneration
        clearPendingFocus()
        val hostFocus = node.hostOf(node)?.hostFocus ?: return
        hostFocus.requestFocus(node, fromKeyboard = fromKb)
        if (shouldActivate && pendingGeneration == gen) {
            if (fromKb) {
                withChangeOrigin(ChangeOrigin.Person) { activateMountedItem(item) }
            } else {
                activateMountedItem(item)
            }
        }
    }

    internal fun onItemFocusChanged(item: MountedRovingItem<K>, focused: Boolean) {
        if (focused) {
            if (focusedKeySignal.peek() != item.key) focusedKeySignal.value = item.key
            if (remember && activeKeySignal.peek() != item.key) activeKeySignal.value = item.key
        } else {
            val currentFocused = item.node.hostOf(item.node)?.hostFocus?.focused
            if (currentFocused?.rovingGroup !== delegate) {
                if (focusedKeySignal.peek() != null) focusedKeySignal.value = null
                typeahead?.reset()
            }
        }
    }

    internal fun onItemEnabledChanged(item: MountedRovingItem<K>, enabled: Boolean) {
        if (enabled) return
        val hostFocus = item.node.hostOf(item.node)?.hostFocus ?: return
        if (hostFocus.focused === item.node) {
            hostFocus.release(item.node)
        }
    }

    internal fun unregisterItem(item: MountedRovingItem<K>) {
        val hostFocus = item.node.hostOf(item.node)?.hostFocus
        val wasFocused = hostFocus?.focused === item.node
        val wasVisible = hostFocus?.focusedVisible == true

        val catalog = lazyCatalog
        val isLazyRecycle = catalog != null && findLazyIndexOfKey(catalog, item.key) >= 0

        // Capture ordered index before removing the item so recovery lands on its next sibling.
        val eagerSnapshot =
            if (wasFocused && !isLazyRecycle && catalog == null && !isGroupDisposing()) {
                orderedMountedItems()
            } else {
                null
            }
        val lostEagerIndex = eagerSnapshot?.indexOfFirst { it.node === item.node } ?: -1

        val removedFromKeyMap = mountedByKey[item.key] === item
        if (removedFromKeyMap) mountedByKey.remove(item.key)
        mountedByNode.remove(item.node)
        if (item.node.rovingGroup === delegate) item.node.rovingGroup = null

        if (!wasFocused) return

        if (isGroupDisposing() || isLazyRecycle) {
            // Disposing whole group, or lazy item recycled while scrolling: clear focus without
            // stealing it back (and preserve activeKey so Tab re-entry scrolls back to it).
            hostFocus.clearFocus()
            return
        }

        if (catalog != null) {
            val n = catalog.count()
            val nextIdx = rovingEdgeIndex(n, first = true) { isLazyIndexEnabled(catalog, it) }
            if (nextIdx >= 0) {
                focusLazyIndex(
                    catalog,
                    index = nextIdx,
                    fromKeyboard = wasVisible,
                    reason = RovingMoveReason.Recovery,
                )
            } else {
                hostFocus.clearFocus()
            }
            return
        }

        if (eagerSnapshot != null && lostEagerIndex >= 0) {
            val remaining = eagerSnapshot.filter { it.node !== item.node }
            val nextIdx =
                rovingRecoveryIndex(remaining.size, lostEagerIndex) { remaining[it].isEnabledNow() }
            if (nextIdx >= 0) {
                focusMountedItem(
                    remaining[nextIdx],
                    fromKeyboard = wasVisible,
                    reason = RovingMoveReason.Recovery,
                )
                return
            }
        }
        hostFocus.clearFocus()
    }

    internal fun handleKeyEvent(event: PlatformKeyEvent, container: LNode): Boolean {
        val hostFocus = container.hostOf(container)?.hostFocus ?: return false
        val focused = hostFocus.focused ?: return false
        if (focused.rovingGroup !== delegate) return false
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false

        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyCodes.MOVE_HOME -> {
                    typeahead?.reset()
                    moveToEdge(first = true, fromKeyboard = true, reason = RovingMoveReason.Home)
                    return true
                }
                KeyCodes.MOVE_END -> {
                    typeahead?.reset()
                    moveToEdge(first = false, fromKeyboard = true, reason = RovingMoveReason.End)
                    return true
                }
                KeyEvent.KEYCODE_ESCAPE -> {
                    typeahead?.reset()
                    return false
                }
                KeyCodes.DPAD_LEFT,
                KeyCodes.DPAD_RIGHT,
                KeyCodes.DPAD_UP,
                KeyCodes.DPAD_DOWN -> {
                    val lazyNode = lazyCatalog?.lazyListState?.node
                    val reverseV =
                        lazyNode != null && !lazyNode.horizontal && lazyNode.reverseLayout
                    val reverseH = lazyNode != null && lazyNode.horizontal && lazyNode.reverseLayout
                    val delta =
                        rovingDirectionDelta(
                            keyCode = event.keyCode,
                            orientation = orientation,
                            rtl = container.effectiveRtl(),
                            reverseVertical = reverseV,
                            reverseHorizontal = reverseH,
                        )
                    if (delta != 0) {
                        typeahead?.reset()
                        moveBy(delta = delta, fromKeyboard = true, reason = RovingMoveReason.Arrow)
                        return true
                    }
                    return false
                }
            }
        }

        val ta = typeahead ?: return false
        val text = extractTypeaheadText(event, allowSpace = ta.isActive) ?: return false
        handleTypeahead(ta, text, focused)
        return true
    }

    private fun handleTypeahead(ta: TypeaheadState, text: String, focusedNode: LNode) {
        val catalog = lazyCatalog
        if (catalog != null) {
            val n = catalog.count()
            if (n <= 0) return
            val curKey = mountedByNode[focusedNode]?.key ?: activeKeySignal.peek()
            val curIdx = if (curKey != null) findLazyIndexOfKey(catalog, curKey) else -1
            val matchIdx =
                ta.match(
                    text = text,
                    count = n,
                    currentIndex = curIdx,
                    labelAt = { idx ->
                        catalog.labelAt(idx) ?: mountedByKey[catalog.keyAt(idx)]?.resolveLabel()
                    },
                    isEnabledAt = { idx -> isLazyIndexEnabled(catalog, idx) },
                )
            if (matchIdx >= 0) {
                focusLazyIndex(
                    catalog,
                    index = matchIdx,
                    fromKeyboard = true,
                    reason = RovingMoveReason.Typeahead,
                )
            }
            return
        }

        val items = orderedMountedItems()
        if (items.isEmpty()) return
        val curIdx = items.indexOfFirst { it.node === focusedNode }
        val matchIdx =
            ta.match(
                text = text,
                count = items.size,
                currentIndex = curIdx,
                labelAt = { items[it].resolveLabel() },
                isEnabledAt = { items[it].isEnabledNow() },
            )
        if (matchIdx >= 0) {
            focusMountedItem(
                items[matchIdx],
                fromKeyboard = true,
                reason = RovingMoveReason.Typeahead,
            )
        }
    }

    private fun moveToEdge(
        first: Boolean,
        fromKeyboard: Boolean,
        reason: RovingMoveReason,
    ): Boolean {
        val catalog = lazyCatalog
        if (catalog != null) {
            val n = catalog.count()
            val idx = rovingEdgeIndex(n, first = first) { isLazyIndexEnabled(catalog, it) }
            if (idx < 0) return false
            return focusLazyIndex(
                catalog,
                index = idx,
                fromKeyboard = fromKeyboard,
                reason = reason,
            )
        }
        val items = orderedMountedItems()
        val idx = rovingEdgeIndex(items.size, first = first) { items[it].isEnabledNow() }
        if (idx < 0) return false
        return focusMountedItem(items[idx], fromKeyboard = fromKeyboard, reason = reason)
    }

    private fun moveBy(
        delta: Int,
        fromKeyboard: Boolean,
        reason: RovingMoveReason,
    ): Boolean {
        val container = containerNode
        val focusedNode = container?.hostOf(container)?.hostFocus?.focused
        val catalog = lazyCatalog
        if (catalog != null) {
            val n = catalog.count()
            val curKey =
                focusedNode?.let { mountedByNode[it]?.key }
                    ?: pendingFocusKey
                    ?: activeKeySignal.peek()
            val curIdx = if (curKey != null) findLazyIndexOfKey(catalog, curKey) else -1
            val nextIdx =
                rovingStepIndex(
                    count = n,
                    currentIndex = curIdx,
                    delta = delta,
                    loop = loop,
                    isEnabledAt = { isLazyIndexEnabled(catalog, it) },
                )
            if (nextIdx < 0) return false
            return focusLazyIndex(
                catalog,
                index = nextIdx,
                fromKeyboard = fromKeyboard,
                reason = reason,
            )
        }

        val items = orderedMountedItems()
        val curIdx =
            if (focusedNode != null && focusedNode.rovingGroup === delegate) {
                items.indexOfFirst { it.node === focusedNode }
            } else {
                val active = activeKeySignal.peek()
                if (active != null) items.indexOfFirst { it.key == active } else -1
            }
        val nextIdx =
            rovingStepIndex(
                count = items.size,
                currentIndex = curIdx,
                delta = delta,
                loop = loop,
                isEnabledAt = { items[it].isEnabledNow() },
            )
        if (nextIdx < 0) return false
        return focusMountedItem(items[nextIdx], fromKeyboard = fromKeyboard, reason = reason)
    }

    private fun resolveTabStopForEntry(forward: Boolean): LNode? {
        val catalog = lazyCatalog
        if (catalog != null) {
            val n = catalog.count()
            if (n <= 0) return null
            val targetIdx = resolveLazyEntryIndex(catalog, forward)
            if (targetIdx < 0) return null
            val targetKey = catalog.keyAt(targetIdx)
            val mounted = mountedByKey[targetKey]
            if (mounted != null && mounted.isEnabledNow()) {
                return mounted.node
            }
            sentinelTargetIndex = targetIdx
            sentinelTargetKey = targetKey
            return containerNode
        }

        val items = orderedMountedItems()
        if (items.isEmpty()) return null

        if (remember) {
            val remembered = activeKeySignal.peek()
            if (remembered != null) {
                items
                    .firstOrNull { it.key == remembered && it.isEnabledNow() }
                    ?.let {
                        return it.node
                    }
            }
        }

        val prefKey = preferredKey?.invoke()
        if (prefKey != null) {
            items
                .firstOrNull { it.key == prefKey && it.isEnabledNow() }
                ?.let {
                    return it.node
                }
        }

        items
            .firstOrNull { it.preferred?.invoke() == true && it.isEnabledNow() }
            ?.let {
                return it.node
            }

        val fallbackIdx = rovingEdgeIndex(items.size, first = forward) { items[it].isEnabledNow() }
        return if (fallbackIdx >= 0) items[fallbackIdx].node else null
    }

    private fun resolveLazyEntryIndex(catalog: LazyRovingCatalog<K>, forward: Boolean): Int {
        val n = catalog.count()
        if (remember) {
            val remembered = activeKeySignal.peek()
            if (remembered != null) {
                val idx = findLazyIndexOfKey(catalog, remembered)
                if (idx >= 0 && isLazyIndexEnabled(catalog, idx)) return idx
            }
        }
        val prefKey = preferredKey?.invoke()
        if (prefKey != null) {
            val idx = findLazyIndexOfKey(catalog, prefKey)
            if (idx >= 0 && isLazyIndexEnabled(catalog, idx)) return idx
        }
        for ((k, item) in mountedByKey) {
            if (item.preferred?.invoke() == true) {
                val idx = findLazyIndexOfKey(catalog, k)
                if (idx >= 0 && isLazyIndexEnabled(catalog, idx)) return idx
            }
        }
        return rovingEdgeIndex(n, first = forward) { isLazyIndexEnabled(catalog, it) }
    }

    private fun handleSentinelFocused(fromKeyboard: Boolean): Boolean {
        val catalog = lazyCatalog ?: return false
        val key = sentinelTargetKey ?: return false
        val idx = sentinelTargetIndex
        if (idx !in 0 until catalog.count() || catalog.keyAt(idx) != key) {
            val resolved = resolveLazyEntryIndex(catalog, forward = true)
            if (resolved < 0) return false
            return scheduleLazyFocus(
                catalog,
                index = resolved,
                key = catalog.keyAt(resolved),
                fromKeyboard = fromKeyboard,
                activateOnPlace = false,
            )
        }
        return scheduleLazyFocus(
            catalog,
            index = idx,
            key = key,
            fromKeyboard = fromKeyboard,
            activateOnPlace = false,
        )
    }

    private fun recoverFocusFromNode(node: LNode, focusVisible: Boolean): Boolean {
        if (isGroupDisposing()) return false
        val lostItem = mountedByNode[node] ?: return false

        val catalog = lazyCatalog
        if (catalog != null) {
            val n = catalog.count()
            val lostIdx = findLazyIndexOfKey(catalog, lostItem.key)
            val nextIdx =
                rovingRecoveryIndex(n, if (lostIdx >= 0) lostIdx else 0) { idx ->
                    idx != lostIdx && isLazyIndexEnabled(catalog, idx)
                }
            if (nextIdx < 0) return false
            return focusLazyIndex(
                catalog,
                index = nextIdx,
                fromKeyboard = focusVisible,
                reason = RovingMoveReason.Recovery,
            )
        }

        val items = orderedMountedItems()
        val lostIdx = items.indexOfFirst { it.node === node }
        if (lostIdx < 0) return false
        val nextIdx =
            rovingRecoveryIndex(items.size, lostIdx) { idx ->
                idx != lostIdx && items[idx].isEnabledNow()
            }
        if (nextIdx < 0) return false
        return focusMountedItem(
            items[nextIdx],
            fromKeyboard = focusVisible,
            reason = RovingMoveReason.Recovery,
        )
    }

    private fun focusMountedItem(
        item: MountedRovingItem<K>,
        fromKeyboard: Boolean,
        reason: RovingMoveReason,
    ): Boolean {
        val hostFocus = item.node.hostOf(item.node)?.hostFocus ?: return false
        if (!item.isEnabledNow()) return false
        clearPendingFocus()
        if (activeKeySignal.peek() != item.key) activeKeySignal.value = item.key
        bringNodeIntoView(item.node)
        hostFocus.requestFocus(item.node, fromKeyboard = fromKeyboard)
        onMove?.invoke(item.key, reason)
        if (selectionFollowsFocus && isInteractiveMove(reason)) {
            activateMountedItem(item)
        }
        return true
    }

    private fun focusLazyIndex(
        catalog: LazyRovingCatalog<K>,
        index: Int,
        fromKeyboard: Boolean,
        reason: RovingMoveReason,
    ): Boolean {
        if (index !in 0 until catalog.count()) return false
        val key = catalog.keyAt(index)
        val mounted = mountedByKey[key]
        if (mounted != null && mounted.isEnabledNow()) {
            clearPendingFocus()
            if (activeKeySignal.peek() != key) activeKeySignal.value = key
            ensureLazyItemVisible(catalog.lazyListState, index)
            val hostFocus = mounted.node.hostOf(mounted.node)?.hostFocus ?: return false
            hostFocus.requestFocus(mounted.node, fromKeyboard = fromKeyboard)
            onMove?.invoke(key, reason)
            if (selectionFollowsFocus && isInteractiveMove(reason)) {
                activateMountedItem(mounted)
            }
            return true
        }
        if (activeKeySignal.peek() != key) activeKeySignal.value = key
        onMove?.invoke(key, reason)
        return scheduleLazyFocus(
            catalog = catalog,
            index = index,
            key = key,
            fromKeyboard = fromKeyboard,
            activateOnPlace = selectionFollowsFocus && isInteractiveMove(reason),
        )
    }

    private fun scheduleLazyFocus(
        catalog: LazyRovingCatalog<K>,
        index: Int,
        key: K,
        fromKeyboard: Boolean,
        activateOnPlace: Boolean,
    ): Boolean {
        pendingGeneration++
        pendingFocusKey = key
        pendingFocusFromKeyboard = fromKeyboard
        pendingActivate = activateOnPlace
        catalog.lazyListState.scrollToItem(index)
        return true
    }

    private fun clearPendingFocus() {
        pendingFocusKey = null
        pendingFocusFromKeyboard = false
        pendingActivate = false
    }

    private fun ensureLazyItemVisible(state: LazyListState, index: Int) {
        val lazyNode: LazyListNode = state.node ?: return
        val placed = lazyNode.layout.placed
        val entry = placed.firstOrNull { it.index == index }
        if (entry == null) {
            state.scrollToItem(index)
            return
        }
        val viewStart = lazyNode.layout.padStart
        val viewEnd = lazyNode.lastViewportSize - lazyNode.layout.padEnd
        if (viewEnd <= viewStart) return
        val itemStart = entry.offset
        val itemEnd = entry.offset + entry.size
        when {
            itemStart < viewStart -> lazyNode.scrollLayoutBy(itemStart - viewStart)
            itemEnd > viewEnd -> lazyNode.scrollLayoutBy(itemEnd - viewEnd)
        }
    }

    private fun activateMountedItem(item: MountedRovingItem<K>) {
        val explicit = item.onActivate
        if (explicit != null) {
            explicit()
            return
        }
        val click = item.node.onClick ?: return
        if (item.node.isEnabled) {
            item.node.invokeClickHandler(click)
        }
    }

    private fun isInteractiveMove(reason: RovingMoveReason): Boolean =
        reason == RovingMoveReason.Arrow ||
            reason == RovingMoveReason.Home ||
            reason == RovingMoveReason.End ||
            reason == RovingMoveReason.Typeahead

    private fun isLazyIndexEnabled(catalog: LazyRovingCatalog<K>, index: Int): Boolean {
        if (!catalog.enabledAt(index)) return false
        val mounted = mountedByKey[catalog.keyAt(index)] ?: return true
        return mounted.isEnabledNow()
    }

    private fun findLazyIndexOfKey(catalog: LazyRovingCatalog<K>, key: K): Int {
        val n = catalog.count()
        for (i in 0 until n) {
            if (catalog.keyAt(i) == key) return i
        }
        return -1
    }

    private fun isGroupDisposing(): Boolean {
        val own = containerOwner
        if (own != null && own.isDisposed) return true
        val c = containerNode ?: return true
        return c.isHidden || c.isDormant
    }

    private fun orderedMountedItems(): List<MountedRovingItem<K>> {
        val root = containerNode ?: return mountedByKey.values.toList()
        if (mountedByNode.isEmpty()) return emptyList()
        val out = ArrayList<MountedRovingItem<K>>(mountedByNode.size)
        fun walk(n: LNode) {
            if (n.isHidden || n.isDormant || n.isInert || n.isUnplaced) return
            mountedByNode[n]?.let { out += it }
            SemanticsTree.forEachVisualChild(n) { child -> walk(child) }
        }
        walk(root)
        return out
    }
}

private class RovingFocusModifier<K : Any>(
    outer: Modifier,
    private val state: RovingFocusState<K>,
    private val catalog: LazyRovingCatalog<K>?,
    private val owner: Owner? = currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val resolvedOwner = owner ?: currentOwner()
        state.attachContainer(node, resolvedOwner, catalog)
        val removeKeyListener =
            node.addOnKeyEventWithOwner(
                { event -> state.handleKeyEvent(event, node) },
                resolvedOwner,
            )
        if (resolvedOwner != null) {
            onCleanup {
                removeKeyListener()
                state.detachContainer(node)
            }
        }
    }
}

private class RovingItemModifier<K : Any>(
    outer: Modifier,
    private val state: RovingFocusState<K>,
    private val key: K,
    private val enabled: (() -> Boolean)?,
    private val preferred: (() -> Boolean)?,
    private val label: (() -> String?)?,
    private val onActivate: (() -> Unit)?,
    private val owner: Owner? = currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val resolvedOwner = owner ?: currentOwner()
        val item =
            MountedRovingItem(
                key = key,
                node = node,
                enabled = enabled,
                preferred = preferred,
                label = label,
                onActivate = onActivate,
            )
        state.registerItem(item)
        val removeFocus =
            node.addOnFocusChangedWithOwner(
                { focused, _ -> state.onItemFocusChanged(item, focused) },
                resolvedOwner,
            )
        node.addOnPlaced({ _, _, _, _ -> state.onItemPlaced(key, node) }, resolvedOwner)
        if (enabled != null) {
            renderEffect({ enabled() }) { isOn, prev ->
                if (prev != null && prev != isOn) {
                    state.onItemEnabledChanged(item, isOn)
                }
            }
        }
        if (resolvedOwner != null) {
            onCleanup {
                removeFocus()
                state.unregisterItem(item)
            }
        }
    }
}

/**
 * Turns this eager composite container (`Row`, `Column`, `VerticalScroll`, `HorizontalScroll`, or
 * overlay menu panel) into a single-tab-stop roving focus group managed by [state].
 *
 * Pair with [Modifier.rovingItem] on each interactive item inside the container. Directional keys,
 * `Home`, `End`, and optional typeahead ([RovingFocusState.typeahead]) move focus among enabled
 * items in tree order and scroll enclosing scroll containers to reveal the focused item.
 */
public fun <K : Any> Modifier.rovingFocus(state: RovingFocusState<K>): Modifier =
    RovingFocusModifier(this, state, catalog = null)

/**
 * Turns this virtualized `LazyColumn` or `LazyRow` into a single-tab-stop roving focus group
 * managed by [state] and backed by [lazyListState].
 *
 * Because off-screen lazy items are not mounted, [count], [keyAt], [enabledAt], and [labelAt]
 * provide the logical item catalog so arrow keys, `Home`, `End`, typeahead, and Tab re-entry can
 * target uncomposed items, scroll them into view via [LazyListState.scrollToItem], and focus them
 * on the same frame once placed.
 */
public fun <K : Any> Modifier.rovingFocus(
    state: RovingFocusState<K>,
    lazyListState: LazyListState,
    count: () -> Int,
    keyAt: (index: Int) -> K,
    enabledAt: (index: Int) -> Boolean = { true },
    labelAt: (index: Int) -> String? = { null },
): Modifier =
    RovingFocusModifier(
        this,
        state,
        catalog = LazyRovingCatalog(lazyListState, count, keyAt, enabledAt, labelAt),
    )

/**
 * Registers this node as a member of [state]'s roving focus group under stable [key].
 *
 * Keeps the node focusable for keyboard arrows, programmatic focus, and TalkBack exploration while
 * collapsing the group to one Tab stop. If the node is not already clickable or focusable, marks it
 * focusable automatically.
 *
 * @param state Enclosing group's [RovingFocusState].
 * @param key Stable key identifying this item within [state].
 * @param enabled Optional live enabled predicate combined with the node's own enabled state (such
 *   as `Interaction.DISABLED` on `ButtonBase`/`ToggleBase`).
 * @param preferred Optional live predicate marking this item as the preferred Tab-entry stop (used
 *   by radio groups and single-choice tab rows when `remember = false`).
 * @param label Optional typeahead label provider; when omitted, falls back to the node's
 *   `contentDescription` or descendant `Text` content.
 * @param onActivate Optional callback invoked on in-group navigation moves when
 *   [RovingFocusState.selectionFollowsFocus] is `true`; defaults to invoking the node's click
 *   handler.
 */
public fun <K : Any> Modifier.rovingItem(
    state: RovingFocusState<K>,
    key: K,
    enabled: (() -> Boolean)? = null,
    preferred: (() -> Boolean)? = null,
    label: (() -> String?)? = null,
    onActivate: (() -> Unit)? = null,
): Modifier = RovingItemModifier(this, state, key, enabled, preferred, label, onActivate)
