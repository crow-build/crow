package crow.ui

import crow.runtime.For
import crow.runtime.LayoutDirection
import crow.runtime.LazyItems
import crow.runtime.Once
import crow.runtime.SavedItems
import crow.runtime.Ui
import crow.runtime.UiScope
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.runtime.savedItems
import crow.signals.Bindable
import crow.signals.Owner
import crow.signals.Prop
import crow.signals.Read
import crow.signals.Signal
import crow.signals.bind
import crow.signals.currentOwner
import crow.signals.derived
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.setValue
import crow.signals.signal
import crow.ui.node.LNode
import crow.ui.node.LazyListNode
import crow.ui.node.discardLayers

/**
 * Receiver scope for [LazyListScope.stickyHeader].
 *
 * Exposes tracked reactive state so sticky headers can elevate, draw a hairline divider, apply a
 * backdrop tint, or fade smoothly as they transition from resting inline in the list to pinned at
 * the viewport start and finally pushed off by the next sticky header.
 */
public class StickyHeaderScope
internal constructor(
    private val pinnedRead: Read<Boolean>,
    private val pushProgressRead: Read<Float>,
) {
    /**
     * `true` while this header is pinned at the viewport start (directly below any
     * [LazyListScope.pinnedHeader]), `false` while resting inline in the scrolling list flow.
     * Tracked.
     */
    public val isPinned: Boolean
        get() = pinnedRead.value

    /**
     * Progress in `0f..1f` describing how far the next [LazyListScope.stickyHeader] has pushed this
     * pinned header off the viewport start (`0f` when resting or solidly pinned, rising smoothly to
     * `1f` as it exits). Tracked.
     */
    public val pushProgress: Float
        get() = pushProgressRead.value
}

/**
 * Receiver scope for [LazyListScope.pinnedHeader].
 *
 * Exposes tracked scroll state of the scrollable list beneath this always-pinned header so search
 * bars, filter strips, or table headers can elevate or reveal a divider as soon as the list scrolls
 * underneath them.
 */
public class PinnedHeaderScope internal constructor(private val state: LazyListState) {
    /**
     * `true` whenever the scrollable list beneath this pinned header is scrolled past its start.
     * Tracked.
     */
    public val isScrolled: Boolean
        get() = state.canScrollBackward

    /** Index of the first currently visible scrollable item beneath this pinned header. Tracked. */
    public val firstVisibleItemIndex: Int
        get() = state.firstVisibleItemIndex

    /**
     * Scroll offset in pixels of [firstVisibleItemIndex] from the start of the scrollable viewport.
     * Tracked.
     */
    public val firstVisibleItemScrollOffset: Int
        get() = state.firstVisibleItemScrollOffset
}

/**
 * Receiver scope for heterogeneous [LazyColumn] and [LazyRow] builders (RFC §11.1).
 *
 * Inside the builder block, reactive signal reads (such as reading a list signal passed to [items])
 * are tracked automatically: when the list changes, items with matching keys stay mounted and
 * receive updated values in place without remounting.
 *
 * ```kotlin
 * LazyColumn(Modifier.fillMaxSize()) {
 *     pinnedHeader("search") { SearchBar(elevated = isScrolled) }
 *     stickyHeader("recent") { SectionHeader("Recent", elevated = isPinned) }
 *     items(brews, key = { it.id }) { brew -> BrewCard(brew) }
 *     empty { EmptyState("No brews match") }
 * }
 * ```
 */
public interface LazyListScope {
    /**
     * Adds an always-pinned header at the start of the viewport (top for [LazyColumn], start for
     * [LazyRow]) that stays permanently mounted above scrolling content and above any
     * [stickyHeader] overlays.
     *
     * Multiple [pinnedHeader] calls stack in declaration order. Kept keys stay mounted in place
     * across list updates (preserving text field focus and cursor state).
     */
    public fun pinnedHeader(key: Any? = null, content: @Ui PinnedHeaderScope.() -> Unit)

    /**
     * Adds a single lazy item identified by [key] (defaults to its slot position and content: a
     * different item at the same position remounts).
     */
    public fun item(key: Any? = null, content: @Ui () -> Unit)

    /** Adds [count] indexed lazy items, optionally keyed by [key]. */
    public fun items(
        count: Int,
        key: ((index: Int) -> Any)? = null,
        itemContent: @Ui (index: Int) -> Unit,
    )

    /**
     * Adds a list of typed [items], keyed by [key] so kept items update in place without
     * remounting.
     */
    public fun <T> items(
        items: List<T>,
        key: ((item: T) -> Any)? = null,
        itemContent: @Ui (item: T) -> Unit,
    )

    /** Adds a list of typed [items] with their zero-based index inside the section. */
    public fun <T> itemsIndexed(
        items: List<T>,
        key: ((index: Int, item: T) -> Any)? = null,
        itemContent: @Ui (index: Int, item: T) -> Unit,
    )

    /**
     * Adds a sticky section header that scrolls in flow until it reaches the start of the
     * scrollable viewport (below any [pinnedHeader]), then pins there with
     * [StickyHeaderScope.isPinned] set to `true` and slides smoothly out as the next [stickyHeader]
     * pushes it (tracked by [StickyHeaderScope.pushProgress]).
     *
     * At most one live instance of a sticky header's `@Ui` subtree is ever mounted at once (the
     * inline slot becomes a size-locked spacer before the pinned overlay mounts), so single-owner
     * modifiers such as [Modifier.anchor], `tourTarget`, and [Modifier.focusRequester] work safely
     * inside sticky headers.
     */
    public fun stickyHeader(key: Any? = null, content: @Ui StickyHeaderScope.() -> Unit)

    /**
     * Declares placeholder content rendered inside the scrollable viewport whenever this list
     * contains zero scrollable items or sticky headers (any [pinnedHeader] stays visible above it).
     */
    public fun empty(content: @Ui () -> Unit)
}

/**
 * A heterogeneous vertically scrolling lazy list built with [LazyListScope] (`pinnedHeader`,
 * `item`, `items`, `itemsIndexed`, `stickyHeader`, and `empty`).
 *
 * Only visible (and near-viewport) items are mounted; [LazyListScope.pinnedHeader] blocks stay
 * permanently anchored above scrolling content, and [LazyListScope.stickyHeader] blocks pin cleanly
 * beneath them in the layer phase (`Modifier.graphicsLayer`) with live [StickyHeaderScope.isPinned]
 * and [StickyHeaderScope.pushProgress] signals.
 */
@Ui
public fun LazyColumn(
    @Once modifier: Modifier = Modifier,
    @Once state: LazyListState = LazyListState(),
    @Once contentPadding: PaddingValues = NoPadding,
    @Once reverseLayout: Boolean = false,
    @Once content: LazyListScope.() -> Unit,
) {
    DslLazyList(
        horizontal = false,
        modifier = modifier,
        state = state,
        contentPadding = contentPadding,
        reverseLayout = reverseLayout,
        content = content,
    )
}

/**
 * A heterogeneous horizontally scrolling lazy list built with [LazyListScope] (`pinnedHeader`,
 * `item`, `items`, `itemsIndexed`, `stickyHeader`, and `empty`).
 */
@Ui
public fun LazyRow(
    @Once modifier: Modifier = Modifier,
    @Once state: LazyListState = LazyListState(),
    @Once contentPadding: PaddingValues = NoPadding,
    @Once reverseLayout: Boolean = false,
    @Once content: LazyListScope.() -> Unit,
) {
    DslLazyList(
        horizontal = true,
        modifier = modifier,
        state = state,
        contentPadding = contentPadding,
        reverseLayout = reverseLayout,
        content = content,
    )
}

private val ConstantFalse: Read<Boolean> = signal(false)
private val ConstantTrue: Read<Boolean> = signal(true)
private val ConstantZeroFloat: Read<Float> = signal(0f)
private val InlineStickyScope: StickyHeaderScope =
    StickyHeaderScope(ConstantFalse, ConstantZeroFloat)

/**
 * The key of an item given no key: its position and its content's call site (the lambda's class),
 * so a different item at a position (`if (showBanner) item { Banner() }` going away) gets a new key
 * and mounts its own content instead of keeping the old one's.
 */
private class AutoSlotKey(val ordinal: Int, val content: Class<*>) {
    override fun equals(other: Any?): Boolean =
        other is AutoSlotKey && ordinal == other.ordinal && content == other.content

    override fun hashCode(): Int = 31 * ordinal + content.hashCode()

    override fun toString(): String = "LazySlot($ordinal, ${content.simpleName})"
}

/** [AutoSlotKey] for pinned headers: position and content call site. */
private class AutoPinnedKey(val ordinal: Int, val content: Class<*>) {
    override fun equals(other: Any?): Boolean =
        other is AutoPinnedKey && ordinal == other.ordinal && content == other.content

    override fun hashCode(): Int = 31 * ordinal + content.hashCode()

    override fun toString(): String = "LazyPinnedHeader($ordinal, ${content.simpleName})"
}

private class PinnedHeaderEntry(
    val key: Any,
    val render: (PinnedHeaderScope, UiScope) -> Unit,
)

private class EmptySlotEntry(val render: (UiScope) -> Unit)

private class DslEntry(
    val key: Any?,
    val sticky: Boolean,
    val payload: Any?,
    val mount: (payload: Read<Any?>, scope: UiScope) -> Unit,
    val mountStatic: (payload: Any?, scope: UiScope) -> Unit,
    val renderPinned: ((stickyScope: StickyHeaderScope, scope: UiScope) -> Unit)? = null,
)

private class DslSnapshot(
    val entries: List<DslEntry>,
    val pinnedHeaders: List<PinnedHeaderEntry>,
    val emptySlot: EmptySlotEntry?,
    val stickyIndices: List<Int>,
) {
    companion object {
        val Empty = DslSnapshot(emptyList(), emptyList(), null, emptyList())
    }
}

private class LazyListScopeImpl : LazyListScope {
    val entries = ArrayList<DslEntry>()
    val pinnedHeaders = ArrayList<PinnedHeaderEntry>()
    var emptySlot: EmptySlotEntry? = null
    val stickyIndices = ArrayList<Int>()

    override fun pinnedHeader(key: Any?, content: @Ui PinnedHeaderScope.() -> Unit) {
        val k = key ?: AutoPinnedKey(pinnedHeaders.size, content.javaClass)
        pinnedHeaders +=
            PinnedHeaderEntry(
                key = k,
                render = { pinnedScope, scope -> invokeUi({ pinnedScope.content() }, scope) },
            )
    }

    override fun item(key: Any?, content: @Ui () -> Unit) {
        val k = key ?: AutoSlotKey(entries.size, content.javaClass)
        val mountStatic: (Any?, UiScope) -> Unit = { _, scope -> invokeUi(content, scope) }
        entries +=
            DslEntry(
                key = k,
                sticky = false,
                payload = Unit,
                mount = { _, scope -> invokeUi(content, scope) },
                mountStatic = mountStatic,
            )
    }

    override fun items(
        count: Int,
        key: ((index: Int) -> Any)?,
        itemContent: @Ui (index: Int) -> Unit,
    ) {
        // All rows in one section use the same content. Only the payload varies by row.
        val mount: (Read<Any?>, UiScope) -> Unit = { p, scope ->
            invokeUi({ itemContent(p.value as Int) }, scope)
        }
        val mountStatic: (Any?, UiScope) -> Unit = { v, scope ->
            invokeUi({ itemContent(v as Int) }, scope)
        }
        for (i in 0 until count) {
            val k = key?.invoke(i) ?: AutoSlotKey(entries.size, itemContent.javaClass)
            entries +=
                DslEntry(
                    key = k,
                    sticky = false,
                    payload = i,
                    mount = mount,
                    mountStatic = mountStatic,
                )
        }
    }

    override fun <T> items(
        items: List<T>,
        key: ((item: T) -> Any)?,
        itemContent: @Ui (item: T) -> Unit,
    ) {
        val mount: (Read<Any?>, UiScope) -> Unit = { p, scope ->
            invokeUi(
                {
                    @Suppress("UNCHECKED_CAST") // This section stores a T in every payload.
                    itemContent(p.value as T)
                },
                scope,
            )
        }
        val mountStatic: (Any?, UiScope) -> Unit = { v, scope ->
            invokeUi(
                {
                    @Suppress("UNCHECKED_CAST") // This section stores a T in every payload.
                    itemContent(v as T)
                },
                scope,
            )
        }
        for (elem in items) {
            val k = key?.invoke(elem) ?: AutoSlotKey(entries.size, itemContent.javaClass)
            entries +=
                DslEntry(
                    key = k,
                    sticky = false,
                    payload = elem,
                    mount = mount,
                    mountStatic = mountStatic,
                )
        }
    }

    override fun <T> itemsIndexed(
        items: List<T>,
        key: ((index: Int, item: T) -> Any)?,
        itemContent: @Ui (index: Int, item: T) -> Unit,
    ) {
        val mount: (Read<Any?>, UiScope) -> Unit = { p, scope ->
            invokeUi(
                {
                    @Suppress("UNCHECKED_CAST") // This section stores a Pair<Int, T> per row.
                    itemContent((p.value as Pair<Int, T>).first, (p.value as Pair<Int, T>).second)
                },
                scope,
            )
        }
        val mountStatic: (Any?, UiScope) -> Unit = { v, scope ->
            invokeUi(
                {
                    @Suppress("UNCHECKED_CAST") // This section stores a Pair<Int, T> per row.
                    itemContent((v as Pair<Int, T>).first, v.second)
                },
                scope,
            )
        }
        for ((i, elem) in items.withIndex()) {
            val k = key?.invoke(i, elem) ?: AutoSlotKey(entries.size, itemContent.javaClass)
            entries +=
                DslEntry(
                    key = k,
                    sticky = false,
                    payload = i to elem,
                    mount = mount,
                    mountStatic = mountStatic,
                )
        }
    }

    override fun stickyHeader(key: Any?, content: @Ui StickyHeaderScope.() -> Unit) {
        val k = key ?: AutoSlotKey(entries.size, content.javaClass)
        stickyIndices += entries.size
        entries +=
            DslEntry(
                key = k,
                sticky = true,
                payload = Unit,
                mount = { _, scope -> invokeUi({ InlineStickyScope.content() }, scope) },
                mountStatic = { _, scope -> invokeUi({ InlineStickyScope.content() }, scope) },
                renderPinned = { stickyScope, scope -> invokeUi({ stickyScope.content() }, scope) },
            )
    }

    override fun empty(content: @Ui () -> Unit) {
        emptySlot = EmptySlotEntry { scope -> invokeUi(content, scope) }
    }
}

private fun crossAxisPadding(horizontal: Boolean, contentPadding: PaddingValues): PaddingValues =
    if (horizontal) {
        object : PaddingValues {
            override val start: Dp
                get() = 0.dp

            override val top: Dp
                get() = contentPadding.top

            override val end: Dp
                get() = 0.dp

            override val bottom: Dp
                get() = contentPadding.bottom
        }
    } else {
        object : PaddingValues {
            override val start: Dp
                get() = contentPadding.start

            override val top: Dp
                get() = 0.dp

            override val end: Dp
                get() = contentPadding.end

            override val bottom: Dp
                get() = 0.dp
        }
    }

private class StickyHandoffBridge {
    var onPinnedKeyChanged: ((key: Any?, fallbackMainPx: Int) -> Unit)? = null

    /** The list's saved values: a header keeps its own as it moves between its slot and the pin. */
    var saved: SavedItems? = null
}

@Ui
private fun DslLazyList(
    @Once horizontal: Boolean,
    @Once modifier: Modifier,
    @Once state: LazyListState,
    @Once contentPadding: PaddingValues,
    @Once reverseLayout: Boolean,
    @Once content: LazyListScope.() -> Unit,
) {
    // Evaluate content() once via bind(), which calls dropIfConstant() when the builder reads no
    // signals. Static lists with no pinned/sticky/empty chrome then mount directly onto one
    // LazyListNode with zero wrapper nodes, zero sticky/pinned machinery, and zero per-row signals.
    var latestSnap = DslSnapshot.Empty
    var onUpdate: ((DslSnapshot) -> Unit)? = null
    val binding =
        bind(
            Prop {
                val builder = LazyListScopeImpl()
                builder.content()
                DslSnapshot(
                    builder.entries,
                    builder.pinnedHeaders,
                    builder.emptySlot,
                    builder.stickyIndices,
                )
            },
            object : Bindable<DslSnapshot> {
                override fun apply(slot: Int, value: DslSnapshot) {
                    latestSnap = value
                    onUpdate?.invoke(value)
                }
            },
        )
    val isStatic = (binding as? Owner)?.isDisposed == true
    val initialSnap = latestSnap
    val canMountDirect =
        isStatic &&
            initialSnap.pinnedHeaders.isEmpty() &&
            initialSnap.stickyIndices.isEmpty() &&
            !(initialSnap.entries.isEmpty() && initialSnap.emptySlot != null)
    // Pass `direct` as `@Once` so crow-compiler keeps `if (direct)` as a plain Kotlin branch
    // (zero Switch anchor node, zero Derived, zero RenderEffect).
    DslLazyListBody(
        direct = canMountDirect,
        isStatic = isStatic,
        horizontal = horizontal,
        modifier = modifier,
        state = state,
        contentPadding = contentPadding,
        reverseLayout = reverseLayout,
        initialSnap = initialSnap,
        setOnUpdate = { onUpdate = it },
    )
}

@Ui
private fun DslLazyListBody(
    @Once direct: Boolean,
    @Once isStatic: Boolean,
    @Once horizontal: Boolean,
    @Once modifier: Modifier,
    @Once state: LazyListState,
    @Once contentPadding: PaddingValues,
    @Once reverseLayout: Boolean,
    @Once initialSnap: DslSnapshot,
    @Once setOnUpdate: (((DslSnapshot) -> Unit)?) -> Unit,
) {
    if (direct) {
        mountStaticDslLazyList(
            scope = currentUiScope() as UiNodeScope,
            horizontal = horizontal,
            reverseLayout = reverseLayout,
            modifier = modifier,
            state = state,
            contentPadding = contentPadding,
            initialEntries = initialSnap.entries,
        )
        return
    }

    var snapshot by signal(initialSnap)
    val handoffBridge = StickyHandoffBridge()
    val pinnedBarScope = PinnedHeaderScope(state)
    val stickyCrossPadding = crossAxisPadding(horizontal, contentPadding)
    val hasStickies = derived { !reverseLayout && snapshot.stickyIndices.isNotEmpty() }

    val emptySlots = derived {
        val snap = snapshot
        val slot = snap.emptySlot
        if (snap.entries.isEmpty() && slot != null) listOf(slot) else emptyList()
    }

    val outerModifier = modifier.withoutSemantics()
    val listSemanticsModifier = modifier.semanticsOnly()

    if (horizontal) {
        Row(outerModifier) {
            For(snapshot.pinnedHeaders, key = { it.key }) { header ->
                Box(Modifier.fillMaxHeight()) { MountPinnedBar(header, pinnedBarScope) }
            }
            Box(Modifier.fillMaxHeight().weight(1f).clip(RectangleShape)) {
                DslLazyViewport(
                    horizontal = true,
                    reverseLayout = reverseLayout,
                    staticEntries = isStatic,
                    initialEntries = initialSnap.entries,
                    semanticsModifier = listSemanticsModifier,
                    state = state,
                    contentPadding = contentPadding,
                    stickyCrossPadding = stickyCrossPadding,
                    snapshotRead = { snapshot },
                    hasStickies = { hasStickies.value },
                    handoffBridge = handoffBridge,
                    emptySlots = emptySlots,
                    registerUpdate = { cb ->
                        setOnUpdate { next ->
                            cb(next)
                            snapshot = next
                        }
                    },
                )
            }
        }
    } else {
        Column(outerModifier) {
            For(snapshot.pinnedHeaders, key = { it.key }) { header ->
                Box(Modifier.fillMaxWidth()) { MountPinnedBar(header, pinnedBarScope) }
            }
            Box(Modifier.fillMaxWidth().weight(1f).clip(RectangleShape)) {
                DslLazyViewport(
                    horizontal = false,
                    reverseLayout = reverseLayout,
                    staticEntries = isStatic,
                    initialEntries = initialSnap.entries,
                    semanticsModifier = listSemanticsModifier,
                    state = state,
                    contentPadding = contentPadding,
                    stickyCrossPadding = stickyCrossPadding,
                    snapshotRead = { snapshot },
                    hasStickies = { hasStickies.value },
                    handoffBridge = handoffBridge,
                    emptySlots = emptySlots,
                    registerUpdate = { cb ->
                        setOnUpdate { next ->
                            cb(next)
                            snapshot = next
                        }
                    },
                )
            }
        }
    }
}

@Ui
private fun DslLazyViewport(
    @Once horizontal: Boolean,
    @Once reverseLayout: Boolean,
    @Once staticEntries: Boolean,
    @Once initialEntries: List<DslEntry>,
    @Once semanticsModifier: Modifier,
    @Once state: LazyListState,
    @Once contentPadding: PaddingValues,
    @Once stickyCrossPadding: PaddingValues,
    @Once snapshotRead: () -> DslSnapshot,
    @Once hasStickies: () -> Boolean,
    @Once handoffBridge: StickyHandoffBridge,
    @Once emptySlots: Read<List<EmptySlotEntry>>,
    @Once registerUpdate: ((DslSnapshot) -> Unit) -> Unit,
) {
    DslLazyListCore(
        horizontal = horizontal,
        reverseLayout = reverseLayout,
        staticEntries = staticEntries,
        initialEntries = initialEntries,
        semanticsModifier = semanticsModifier,
        state = state,
        contentPadding = contentPadding,
        handoffBridge = handoffBridge,
        registerUpdate = registerUpdate,
    )

    // Mount sticky overlay chrome and deriveds only when the list actually declares sticky headers.
    if (hasStickies()) {
        StickyOverlayHost(
            horizontal = horizontal,
            stickyCrossPadding = stickyCrossPadding,
            state = state,
            snapshotRead = snapshotRead,
            handoffBridge = handoffBridge,
        )
    }

    // Optional empty placeholder rendered whenever the list has zero scrollable entries.
    For(emptySlots.value, key = { "empty" }) { slot ->
        Box(Modifier.fillMaxSize()) { MountEmptySlot(slot) }
    }
}

@Ui
private fun StickyOverlayHost(
    @Once horizontal: Boolean,
    @Once stickyCrossPadding: PaddingValues,
    @Once state: LazyListState,
    @Once snapshotRead: () -> DslSnapshot,
    @Once handoffBridge: StickyHandoffBridge,
) {
    var pinnedStickySizePx by signal(0)
    val stickyIndices = derived { snapshotRead().stickyIndices }
    val activeStickyIndex = derived {
        val stickies = stickyIndices.value
        if (stickies.isEmpty()) return@derived -1
        val info = state.layoutInfo
        val visible = info.visibleItems
        val firstVisible = visible.firstOrNull()
        val firstIdx = firstVisible?.index ?: state.firstVisibleItemIndex
        var active = -1
        for (idx in stickies) {
            if (idx < firstIdx) {
                active = idx
            } else {
                val item = visible.firstOrNull { it.index == idx }
                if (item != null && item.offset < 0) {
                    active = idx
                } else {
                    break
                }
            }
        }
        active
    }
    val activeStickyEntry = derived {
        val idx = activeStickyIndex.value
        val entry = snapshotRead().entries.getOrNull(idx)
        if (entry != null && entry.renderPinned != null) entry else null
    }
    val activePushPx = derived {
        val activeIdx = activeStickyIndex.value
        if (activeIdx < 0 || pinnedStickySizePx <= 0) return@derived 0f
        val nextStickyIdx = stickyIndices.value.firstOrNull { it > activeIdx } ?: return@derived 0f
        val nextItem =
            state.layoutInfo.visibleItems.firstOrNull { it.index == nextStickyIdx }
                ?: return@derived 0f
        val distFromStart = nextItem.offset
        if (distFromStart < pinnedStickySizePx) {
            (distFromStart - pinnedStickySizePx).coerceAtLeast(-pinnedStickySizePx).toFloat()
        } else {
            0f
        }
    }
    val activePushProgress = derived {
        val size = pinnedStickySizePx
        if (size <= 0) 0f else (-activePushPx.value / size.toFloat()).coerceIn(0f, 1f)
    }
    val pinnedStickyScope = StickyHeaderScope(ConstantTrue, activePushProgress)

    val scope = currentUiScope() as UiNodeScope
    val dir = layoutDirection()
    val hostNode = LNode(if (horizontal) LNode.ROW else LNode.COLUMN)
    emit(
        scope,
        hostNode,
        Modifier.let { m -> if (horizontal) m.fillMaxHeight() else m.fillMaxWidth() }
            .padding(stickyCrossPadding)
            .onSizeChanged { w, h ->
                val measured = if (horizontal) w else h
                if (measured > 0) pinnedStickySizePx = measured
            }
            .graphicsLayer {
                val push = activePushPx.value
                if (horizontal) {
                    translationX = if (dir.value == LayoutDirection.Rtl) -push else push
                } else {
                    translationY = push
                }
            },
    )

    val parentOwner = currentOwner()
    var mountedKey: Any? = null
    var mountedOwner: Owner? = null

    fun unmountOverlay() {
        mountedOwner?.let { owner ->
            handoffBridge.saved?.keep(mountedKey)
            owner.dispose()
        }
        mountedOwner = null
        mountedKey = null
        while (hostNode.childCount > 0) {
            hostNode.remove(hostNode.child(hostNode.childCount - 1))
        }
        hostNode.invalidateLayout()
    }

    renderEffect({ activeStickyEntry.value }) { entry, _ ->
        val nextKey = entry?.key
        if (nextKey == mountedKey && (entry == null || mountedOwner != null)) return@renderEffect

        // 1. Dispose any previously pinned overlay BEFORE its inline slot can be restored.
        unmountOverlay()

        // 2. Synchronously convert the incoming sticky header's inline slot to a size-locked spacer
        //    (disposing its inline @Ui tree) and restore any newly unpinned header's inline slot.
        handoffBridge.onPinnedKeyChanged?.invoke(nextKey, pinnedStickySizePx)

        // 3. Mount the pinned overlay cleanly as the sole live instance of this sticky header.
        if (entry != null && entry.renderPinned != null) {
            mountedKey = nextKey
            runWithOwner(parentOwner) {
                fun mount() {
                    mountedOwner = currentOwner()
                    entry.renderPinned.invoke(
                        pinnedStickyScope,
                        UiNodeScope(hostNode, scope.env, null, null, 0),
                    )
                }
                val saved = handoffBridge.saved
                if (saved != null) saved.item(nextKey) { mount() } else root { mount() }
            }
            hostNode.invalidateLayout()
        }
    }

    onCleanup {
        unmountOverlay()
        handoffBridge.onPinnedKeyChanged?.invoke(null, 0)
    }
}

@Ui
private fun MountPinnedBar(
    @Once entry: PinnedHeaderEntry,
    @Once pinnedScope: PinnedHeaderScope,
) {
    val scope = currentUiScope()
    entry.render(pinnedScope, scope)
}

@Ui
private fun MountEmptySlot(@Once slot: EmptySlotEntry) {
    slot.render(currentUiScope())
}

@Ui
private fun DslLazyListCore(
    @Once horizontal: Boolean,
    @Once reverseLayout: Boolean,
    @Once staticEntries: Boolean,
    @Once initialEntries: List<DslEntry>,
    @Once semanticsModifier: Modifier,
    @Once state: LazyListState,
    @Once contentPadding: PaddingValues,
    @Once handoffBridge: StickyHandoffBridge,
    @Once registerUpdate: ((DslSnapshot) -> Unit) -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val node = LazyListNode(horizontal = horizontal, reverseLayout = reverseLayout)
    emit(scope, node, Modifier.fillMaxSize().then(semanticsModifier))
    bindContentPadding(node, scope.env, contentPadding, node::setContentPadding)
    val adapter =
        DslLazyAdapter(
            container = node,
            nodes = node.nodes,
            measureItem = { child, cross -> node.measureItem(child, cross) },
            componentName = if (horizontal) "LazyRow" else "LazyColumn",
            horizontal = horizontal,
            staticEntries = staticEntries,
            env = scope.env,
            parent = currentOwner(),
        )
    handoffBridge.onPinnedKeyChanged = { k, px -> adapter.setPinnedKey(k, px) }
    handoffBridge.saved = adapter.saved
    node.items = adapter
    state.attach(node, scope.env)
    adapter.update(initialEntries)
    registerUpdate { snap -> adapter.update(snap.entries) }
    onCleanup {
        handoffBridge.onPinnedKeyChanged = null
        state.detach(node)
        adapter.disposeAll()
    }
}

private fun mountStaticDslLazyList(
    scope: UiNodeScope,
    horizontal: Boolean,
    reverseLayout: Boolean,
    modifier: Modifier,
    state: LazyListState,
    contentPadding: PaddingValues,
    initialEntries: List<DslEntry>,
) {
    val node = LazyListNode(horizontal = horizontal, reverseLayout = reverseLayout)
    emit(scope, node, modifier)
    bindContentPadding(node, scope.env, contentPadding, node::setContentPadding)
    val adapter =
        DslLazyAdapter(
            container = node,
            nodes = node.nodes,
            measureItem = { child, cross -> node.measureItem(child, cross) },
            componentName = if (horizontal) "LazyRow" else "LazyColumn",
            horizontal = horizontal,
            staticEntries = true,
            env = scope.env,
            parent = currentOwner(),
        )
    node.items = adapter
    state.attach(node, scope.env)
    adapter.update(initialEntries)
    onCleanup {
        state.detach(node)
        adapter.disposeAll()
    }
}

private class DslLazyAdapter(
    private val container: LNode,
    private val nodes: HashMap<Any?, LNode>,
    private val measureItem: (LNode, Int) -> Int,
    private val componentName: String,
    private val horizontal: Boolean,
    private val staticEntries: Boolean,
    private val env: UiEnv,
    private val parent: Owner?,
) : LazyItems {
    private val itemParent: Owner? =
        runWithOwner(parent) {
            if (LocalLazyItemInserted.current == false) parent
            else LocalLazyItemInserted(false) { currentOwner() }
        }
    val saved: SavedItems? = savedItems()
    private val fillCrossWidth: Boolean = !horizontal
    private var entries: List<DslEntry> = emptyList()
    private var indexByKey = HashMap<Any?, Int>()
    private val mounted = HashMap<Any?, Mounted>()
    private val insertions = LazyInsertions()
    private var pinnedKey: Any? = null
    private var pinnedFallbackSizePx: Int = 0

    private class Mounted(
        val key: Any?,
        val sticky: Boolean,
        val node: LNode,
        val payload: Signal<Any?>?,
        var owner: Owner?,
        var lastMainSizePx: Int = 0,
        var pinnedOut: Boolean = false,
    )

    fun setPinnedKey(nextKey: Any?, fallbackMainPx: Int) {
        val prevKey = pinnedKey
        pinnedKey = nextKey
        if (fallbackMainPx > 0) pinnedFallbackSizePx = fallbackMainPx
        if (prevKey == nextKey) return

        // Restore previously pinned item's inline content if it is still mounted in the viewport
        // window.
        if (prevKey != null) {
            val prev = mounted[prevKey]
            val prevEntry = indexByKey[prevKey]?.let { entries.getOrNull(it) }
            if (prev != null && prev.pinnedOut && prevEntry != null) {
                unlockWrapperSpacer(prev.node)
                prev.pinnedOut = false
                mountInlineContent(prev, prevEntry)
                prev.node.invalidateLayout()
                container.invalidateLayout()
            }
        }

        // Convert newly pinned item's inline slot into a size-locked spacer and dispose its inline
        // tree.
        if (nextKey != null) {
            val next = mounted[nextKey]
            if (next != null && !next.pinnedOut) {
                val lockPx =
                    if (next.lastMainSizePx > 0) next.lastMainSizePx else pinnedFallbackSizePx
                disposeInlineContent(next)
                lockWrapperSpacer(next.node, lockPx)
                next.pinnedOut = true
                next.node.invalidateLayout()
                container.invalidateLayout()
            }
        }
    }

    fun update(next: List<DslEntry>) {
        val previous = indexByKey
        val cap = if (next.isEmpty()) 0 else ((next.size / 0.75f).toInt() + 1)
        val nextIndex = HashMap<Any?, Int>(cap)
        val record = insertions.beginUpdate()
        for ((i, entry) in next.withIndex()) {
            nextIndex.put(entry.key, i)?.let { prev ->
                throw IllegalArgumentException(
                    "$componentName: duplicate key '${entry.key}' at indices $prev and $i"
                )
            }
            if (record && !previous.containsKey(entry.key)) insertions.add(entry.key)
        }
        indexByKey = nextIndex
        entries = next
        for ((k, m) in mounted) {
            indexByKey[k]?.let { idx -> m.payload?.value = next[idx].payload }
        }
        saved?.retain { nextIndex.containsKey(it) }
        container.invalidateLayout()
    }

    override val count: Int
        get() = entries.size

    override fun key(index: Int): Any? = entries[index].key

    override fun indexOf(key: Any?): Int = indexByKey[key] ?: -1

    override fun measure(index: Int, crossSize: Int): Int {
        val entry = entries[index]
        val m = mounted[entry.key] ?: mountEntry(entry)
        val measured = measureItem(m.node, crossSize)
        if (!m.pinnedOut && measured > 0) m.lastMainSizePx = measured
        return measured
    }

    private fun mountEntry(entry: DslEntry): Mounted {
        val wrapper = lazyItemWrapper(fillCrossWidth, if (horizontal) LNode.ROW else LNode.COLUMN)
        container.append(wrapper)
        nodes[entry.key] = wrapper
        val payloadSignal = if (staticEntries) null else signal(entry.payload)
        val m =
            Mounted(
                key = entry.key,
                sticky = entry.sticky,
                node = wrapper,
                payload = payloadSignal,
                owner = null,
            )
        mounted[entry.key] = m
        if (entry.sticky && entry.key == pinnedKey) {
            lockWrapperSpacer(wrapper, pinnedFallbackSizePx)
            m.pinnedOut = true
        } else {
            mountInlineContent(m, entry)
        }
        return m
    }

    private fun mountInlineContent(m: Mounted, entry: DslEntry) {
        val inserted = insertions.isInserted(m.key)
        fun mount() {
            m.owner = currentOwner() // the item's own, newly created
            val itemScope = UiNodeScope(m.node, env, null, null, 0)
            // A static DSL entry has no payload signal: it mounts its value as a plain value.
            val payloadSig = m.payload
            if (inserted) {
                LocalLazyItemInserted(true) {
                    if (payloadSig != null) entry.mount(payloadSig, itemScope)
                    else entry.mountStatic(entry.payload, itemScope)
                }
            } else if (payloadSig != null) {
                entry.mount(payloadSig, itemScope)
            } else {
                entry.mountStatic(entry.payload, itemScope)
            }
        }
        runWithOwner(itemParent) {
            if (saved != null) saved.item(m.key) { mount() } else root { mount() }
        }
    }

    private fun disposeInlineContent(m: Mounted) {
        // Scrolled away or pinned, not removed: its saved values wait for it to mount again.
        if (saved != null && !closing && m.owner != null && m.key in indexByKey) saved.keep(m.key)
        m.owner?.dispose()
        m.owner = null
        while (m.node.childCount > 0) {
            val child = m.node.child(m.node.childCount - 1)
            m.node.remove(child)
            child.discardLayers()
        }
    }

    private fun lockWrapperSpacer(wrapper: LNode, mainPx: Int) {
        if (mainPx <= 0) return
        if (horizontal) wrapper.width = mainPx else wrapper.height = mainPx
    }

    private fun unlockWrapperSpacer(wrapper: LNode) {
        if (horizontal) wrapper.width = LNode.WRAP else wrapper.height = LNode.WRAP
    }

    override fun isMounted(index: Int): Boolean = entries[index].key in mounted

    override fun setVisible(key: Any?, visible: Boolean) {
        mounted[key]?.owner?.setActive(visible)
    }

    override fun retainOnly(keep: Set<Any?>) {
        val it = mounted.entries.iterator()
        while (it.hasNext()) {
            val (k, m) = it.next()
            if (k in keep) continue
            disposeInlineContent(m)
            container.remove(m.node)
            m.node.discardLayers()
            nodes.remove(k)
            it.remove()
        }
        insertions
            .endLayout() // called once per layout pass: later mounts are scrolls, not insertions
    }

    private var closing = false

    fun disposeAll() {
        closing = true
        retainOnly(emptySet())
    }
}
