package crow.ui

import crow.motion.Animatable
import crow.motion.Motion
import crow.motion.Spring
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.UiScope
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.signals.Owner
import crow.signals.currentOwner
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.untrack
import crow.ui.node.LNode
import crow.ui.node.contentInsetBottom
import crow.ui.node.contentInsetRight
import crow.ui.node.measure
import crow.ui.node.moveTo
import crow.ui.node.place
import kotlin.jvm.JvmInline
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

// --- Integer geometry (zero-allocation packed value classes) -----------------------------

private fun packInts(a: Int, b: Int): Long = (a.toLong() shl 32) or (b.toLong() and 0xFFFFFFFFL)

/**
 * A 2D size in pixels, packed into a single [Long] so [SizeTransform] and enter/exit offset lambdas
 * allocate nothing.
 *
 * @param packedValue Bit-packed `(width, height)` pair (`width` in upper 32 bits, `height` in lower
 *   32 bits).
 */
@JvmInline
public value class IntSize(public val packedValue: Long) {
    /** Width in pixels. */
    public val width: Int
        get() = (packedValue shr 32).toInt()

    /** Height in pixels. */
    public val height: Int
        get() = (packedValue and 0xFFFFFFFFL).toInt()

    override fun toString(): String = "${width}x${height}"

    /** Common [IntSize] constants. */
    public companion object {
        /** Zero width and zero height (`0x0`). */
        public val Zero: IntSize = IntSize(0L)
    }
}

/** Creates an [IntSize] of [width] × [height] px. */
public fun IntSize(width: Int, height: Int): IntSize = IntSize(packInts(width, height))

/**
 * A 2D offset in pixels, packed into a single [Long] so slide transitions allocate nothing.
 *
 * @param packedValue Bit-packed `(x, y)` pair (`x` in upper 32 bits, `y` in lower 32 bits).
 */
@JvmInline
public value class IntOffset(public val packedValue: Long) {
    /** Horizontal offset in pixels. */
    public val x: Int
        get() = (packedValue shr 32).toInt()

    /** Vertical offset in pixels. */
    public val y: Int
        get() = (packedValue and 0xFFFFFFFFL).toInt()

    /** Returns the component-wise sum of this offset and [other]. */
    public operator fun plus(other: IntOffset): IntOffset = IntOffset(x + other.x, y + other.y)

    /** Returns the component-wise difference of this offset minus [other]. */
    public operator fun minus(other: IntOffset): IntOffset = IntOffset(x - other.x, y - other.y)

    /** Returns the negated offset `(-x, -y)`. */
    public operator fun unaryMinus(): IntOffset = IntOffset(-x, -y)

    override fun toString(): String = "($x, $y)"

    /** Common [IntOffset] constants. */
    public companion object {
        /** Zero offset (`(0, 0)`). */
        public val Zero: IntOffset = IntOffset(0L)
    }
}

/** Creates an [IntOffset] of ([x], [y]) px. */
public fun IntOffset(x: Int, y: Int): IntOffset = IntOffset(packInts(x, y))

// --- Transition specs --------------------------------------------------------------------

internal class FadeSpec(
    val alpha: Float,
    val spring: Spring,
)

internal class SlideSpec(
    val offset: (fullSize: IntSize) -> IntOffset,
    val spring: Spring,
)

internal class ScaleSpec(
    val scale: Float,
    val spring: Spring,
)

internal class BlurSpec(
    val radius: Dp,
    val spring: Spring,
)

internal class ChangeSizeSpec(
    val alignment: Alignment,
    val clip: Boolean,
    val size: (fullSize: IntSize) -> IntSize,
    val spring: Spring,
)

/**
 * Describes how arriving content enters in [AnimatedContent]. Combine specs with `+` (`fadeIn() +
 * slideInVertically { it } + scaleIn(initialScale = 0.92f)`).
 *
 * Fade, slide, scale and blur animate layer properties only (no re-record or re-measure); expand animates
 * the entering slot's bounds in the layout phase.
 */
public class EnterTransition
internal constructor(
    internal val fade: FadeSpec? = null,
    internal val slide: SlideSpec? = null,
    internal val scale: ScaleSpec? = null,
    internal val changeSize: ChangeSizeSpec? = null,
    internal val blur: BlurSpec? = null,
) {
    /**
     * Combines this transition with [enter]. When both specify the same channel (for example, two
     * fades), [enter]'s spec wins.
     */
    public operator fun plus(enter: EnterTransition): EnterTransition =
        EnterTransition(
            fade = enter.fade ?: fade,
            slide = enter.slide ?: slide,
            scale = enter.scale ?: scale,
            changeSize = enter.changeSize ?: changeSize,
            blur = enter.blur ?: blur,
        )

    internal val isNone: Boolean
        get() =
            fade == null && slide == null && scale == null && changeSize == null && blur == null

    /** Built-in [EnterTransition] constants. */
    public companion object {
        /** No enter animation: arriving content appears immediately at rest. */
        public val None: EnterTransition = EnterTransition()
    }
}

/**
 * Describes how departing content exits in [AnimatedContent] (RFC §7.3 & §12). Combine specs with
 * `+` (`fadeOut() + slideOutVertically { -it }`).
 *
 * Departing content stays mounted as an inert *ghost* (no input, excluded from accessibility) until
 * every channel of its exit transition settles, and is then disposed.
 */
public class ExitTransition
internal constructor(
    internal val fade: FadeSpec? = null,
    internal val slide: SlideSpec? = null,
    internal val scale: ScaleSpec? = null,
    internal val changeSize: ChangeSizeSpec? = null,
    internal val blur: BlurSpec? = null,
) {
    /**
     * Combines this transition with [exit]. When both specify the same channel, [exit]'s spec wins.
     */
    public operator fun plus(exit: ExitTransition): ExitTransition =
        ExitTransition(
            fade = exit.fade ?: fade,
            slide = exit.slide ?: slide,
            scale = exit.scale ?: scale,
            changeSize = exit.changeSize ?: changeSize,
            blur = exit.blur ?: blur,
        )

    internal val isNone: Boolean
        get() =
            fade == null && slide == null && scale == null && changeSize == null && blur == null

    /** Built-in [ExitTransition] constants. */
    public companion object {
        /** No exit animation: departing content is disposed immediately. */
        public val None: ExitTransition = ExitTransition()
    }
}

/** Fades content in from [initialAlpha] to `1f` on [spring]. */
public fun fadeIn(
    spring: Spring = Spring.Default,
    initialAlpha: Float = 0f,
): EnterTransition = EnterTransition(fade = FadeSpec(initialAlpha.coerceIn(0f, 1f), spring))

/** Fades content out from its current alpha to [targetAlpha] on [spring]. */
public fun fadeOut(
    spring: Spring = Spring.Default,
    targetAlpha: Float = 0f,
): ExitTransition = ExitTransition(fade = FadeSpec(targetAlpha.coerceIn(0f, 1f), spring))

/**
 * Brings content into focus: blurred by [initialRadius] to sharp, on [spring]. Pair it with
 * [fadeIn], so the first frame isn't a smudge at full strength. The blur needs Android 12; below it
 * the other parts of the transition run alone.
 */
public fun blurIn(
    spring: Spring = Spring.Default,
    initialRadius: Dp = 8.dp,
): EnterTransition = EnterTransition(blur = BlurSpec(initialRadius, spring))

/** Takes content out of focus, sharp to blurred by [targetRadius], on [spring] ([blurIn]). */
public fun blurOut(
    spring: Spring = Spring.Default,
    targetRadius: Dp = 8.dp,
): ExitTransition = ExitTransition(blur = BlurSpec(targetRadius, spring))

/**
 * One piece of content turning into another in place: the old one shrinks out of focus while the
 * new one comes into it, and the container goes to the new size. For a label, a badge or a status
 * that changes where it stands; nothing travels, so it says "this is now that", not "next".
 *
 * ```kotlin
 * AnimatedContent(status, transitionSpec = { blurReplace() }) { Text(it.label) }
 * ```
 */
public fun blurReplace(
    spring: Spring = Spring(350.milliseconds),
    radius: Dp = 8.dp,
): ContentTransform =
    (fadeIn(spring) + blurIn(spring, radius) + scaleIn(spring, 0.9f)) togetherWith
        (fadeOut(spring) + blurOut(spring, radius) + scaleOut(spring, 0.9f)) using
        SizeTransform(clip = false)

/** Slides content in from [initialOffset] (given the content's measured [IntSize]) to `(0, 0)`. */
public fun slideIn(
    spring: Spring = Spring.Default,
    initialOffset: (fullSize: IntSize) -> IntOffset,
): EnterTransition = EnterTransition(slide = SlideSpec(initialOffset, spring))

/** Slides content out to [targetOffset] (given the content's measured [IntSize]). */
public fun slideOut(
    spring: Spring = Spring.Default,
    targetOffset: (fullSize: IntSize) -> IntOffset,
): ExitTransition = ExitTransition(slide = SlideSpec(targetOffset, spring))

/** Slides content in horizontally from [initialOffsetX] (default: `-fullWidth / 2`) to `0`. */
public fun slideInHorizontally(
    spring: Spring = Spring.Default,
    initialOffsetX: (fullWidth: Int) -> Int = { -it / 2 },
): EnterTransition = slideIn(spring) { IntOffset(initialOffsetX(it.width), 0) }

/** Slides content out horizontally to [targetOffsetX] (default: `-fullWidth / 2`). */
public fun slideOutHorizontally(
    spring: Spring = Spring.Default,
    targetOffsetX: (fullWidth: Int) -> Int = { -it / 2 },
): ExitTransition = slideOut(spring) { IntOffset(targetOffsetX(it.width), 0) }

/** Slides content in vertically from [initialOffsetY] (default: `-fullHeight / 2`) to `0`. */
public fun slideInVertically(
    spring: Spring = Spring.Default,
    initialOffsetY: (fullHeight: Int) -> Int = { -it / 2 },
): EnterTransition = slideIn(spring) { IntOffset(0, initialOffsetY(it.height)) }

/** Slides content out vertically to [targetOffsetY] (default: `-fullHeight / 2`). */
public fun slideOutVertically(
    spring: Spring = Spring.Default,
    targetOffsetY: (fullHeight: Int) -> Int = { -it / 2 },
): ExitTransition = slideOut(spring) { IntOffset(0, targetOffsetY(it.height)) }

/** Scales content in around its center from [initialScale] to `1f` on [spring]. */
public fun scaleIn(
    spring: Spring = Spring.Default,
    initialScale: Float = 0f,
): EnterTransition = EnterTransition(scale = ScaleSpec(initialScale.coerceAtLeast(0f), spring))

/** Scales content out around its center to [targetScale] on [spring]. */
public fun scaleOut(
    spring: Spring = Spring.Default,
    targetScale: Float = 0f,
): ExitTransition = ExitTransition(scale = ScaleSpec(targetScale.coerceAtLeast(0f), spring))

/**
 * Expands content from [initialSize] to its full measured size on [spring], aligned by [expandFrom]
 * and clipped to the animated bounds when [clip] is true.
 */
public fun expandIn(
    spring: Spring = Spring.Default,
    expandFrom: Alignment = Alignment.BottomEnd,
    clip: Boolean = true,
    initialSize: (fullSize: IntSize) -> IntSize = { IntSize.Zero },
): EnterTransition =
    EnterTransition(changeSize = ChangeSizeSpec(expandFrom, clip, initialSize, spring))

/**
 * Expands content horizontally from [initialWidth] to its full width on [spring], keeping full
 * height and aligning horizontally by [expandFrom].
 */
public fun expandHorizontally(
    spring: Spring = Spring.Default,
    expandFrom: Alignment.Horizontal = Alignment.End,
    clip: Boolean = true,
    initialWidth: (fullWidth: Int) -> Int = { 0 },
): EnterTransition =
    expandIn(
        spring = spring,
        expandFrom = horizontalAlignment(expandFrom),
        clip = clip,
        initialSize = { IntSize(initialWidth(it.width), it.height) },
    )

/**
 * Expands content vertically from [initialHeight] to its full height on [spring], keeping full
 * width and aligning vertically by [expandFrom].
 */
public fun expandVertically(
    spring: Spring = Spring.Default,
    expandFrom: Alignment.Vertical = Alignment.Bottom,
    clip: Boolean = true,
    initialHeight: (fullHeight: Int) -> Int = { 0 },
): EnterTransition =
    expandIn(
        spring = spring,
        expandFrom = verticalAlignment(expandFrom),
        clip = clip,
        initialSize = { IntSize(it.width, initialHeight(it.height)) },
    )

/**
 * Shrinks content from its full measured size to [targetSize] on [spring], aligned by
 * [shrinkTowards] and clipped to the animated bounds when [clip] is true.
 */
public fun shrinkOut(
    spring: Spring = Spring.Default,
    shrinkTowards: Alignment = Alignment.BottomEnd,
    clip: Boolean = true,
    targetSize: (fullSize: IntSize) -> IntSize = { IntSize.Zero },
): ExitTransition =
    ExitTransition(changeSize = ChangeSizeSpec(shrinkTowards, clip, targetSize, spring))

/**
 * Shrinks content horizontally to [targetWidth] on [spring], keeping full height and aligning
 * horizontally by [shrinkTowards].
 */
public fun shrinkHorizontally(
    spring: Spring = Spring.Default,
    shrinkTowards: Alignment.Horizontal = Alignment.End,
    clip: Boolean = true,
    targetWidth: (fullWidth: Int) -> Int = { 0 },
): ExitTransition =
    shrinkOut(
        spring = spring,
        shrinkTowards = horizontalAlignment(shrinkTowards),
        clip = clip,
        targetSize = { IntSize(targetWidth(it.width), it.height) },
    )

/**
 * Shrinks content vertically to [targetHeight] on [spring], keeping full width and aligning
 * vertically by [shrinkTowards].
 */
public fun shrinkVertically(
    spring: Spring = Spring.Default,
    shrinkTowards: Alignment.Vertical = Alignment.Bottom,
    clip: Boolean = true,
    targetHeight: (fullHeight: Int) -> Int = { 0 },
): ExitTransition =
    shrinkOut(
        spring = spring,
        shrinkTowards = verticalAlignment(shrinkTowards),
        clip = clip,
        targetSize = { IntSize(it.width, targetHeight(it.height)) },
    )

private fun horizontalAlignment(horizontal: Alignment.Horizontal): Alignment =
    when {
        horizontal.bias < 0f -> Alignment.CenterStart
        horizontal.bias > 0f -> Alignment.CenterEnd
        else -> Alignment.Center
    }

private fun verticalAlignment(vertical: Alignment.Vertical): Alignment =
    when {
        vertical.bias < 0f -> Alignment.TopCenter
        vertical.bias > 0f -> Alignment.BottomCenter
        else -> Alignment.Center
    }

// --- ContentTransform & SizeTransform ----------------------------------------------------

/**
 * Controls how [AnimatedContent]'s container animates its size in the layout phase when switching
 * between states of different sizes (RFC §12).
 *
 * @param clip Whether to clip overflowing content to the container's animated bounds while
 *   resizing.
 * @param sizeAnimationSpec Returns the [Spring] used to animate from `initialSize` to `targetSize`.
 */
public class SizeTransform(
    public val clip: Boolean = true,
    public val sizeAnimationSpec: (initialSize: IntSize, targetSize: IntSize) -> Spring = { _, _ ->
        Spring.Default
    },
)

/**
 * Pairs an [EnterTransition] for the arriving state with an [ExitTransition] for the departing
 * state, plus optional draw order (`targetContentZIndex`) and container resize (`sizeTransform`).
 *
 * Build one with [togetherWith] and [using]:
 * ```kotlin
 * fadeIn() + slideInVertically { it } togetherWith
 *     fadeOut() + slideOutVertically { -it } using
 *     SizeTransform(clip = false)
 * ```
 *
 * @param targetContentEnter Transition played by the newly entering state.
 * @param initialContentExit Transition played by the departing state before disposal.
 * @param targetContentZIndex Relative z-order of the arriving content (higher draws on top).
 * @param sizeTransform Optional container size animation between states, or `null` to resize
 *   immediately.
 */
public class ContentTransform(
    public val targetContentEnter: EnterTransition,
    public val initialContentExit: ExitTransition,
    public val targetContentZIndex: Float = 0f,
    public val sizeTransform: SizeTransform? = SizeTransform(),
)

/** Pairs this [EnterTransition] with [exit] into a [ContentTransform] (default [SizeTransform]). */
public infix fun EnterTransition.togetherWith(exit: ExitTransition): ContentTransform =
    ContentTransform(this, exit)

/**
 * Returns a copy of this [ContentTransform] with [sizeTransform] (pass `null` to disable size
 * animation).
 */
public infix fun ContentTransform.using(sizeTransform: SizeTransform?): ContentTransform =
    ContentTransform(targetContentEnter, initialContentExit, targetContentZIndex, sizeTransform)

/**
 * Receiver scope for [AnimatedContent]'s `transitionSpec`, exposing `initialState` and
 * `targetState` so transitions can depend on direction (for example, incrementing vs decrementing a
 * counter, or moving to a higher vs lower tab index).
 */
public class AnimatedContentTransitionScope<S>
internal constructor(
    /** The state being left. */
    public val initialState: S,
    /** The state being entered. */
    public val targetState: S,
)

// --- AnimatedContent & Crossfade ---------------------------------------------------------

/**
 * Animates between different values of [targetState] using the [ContentTransform] returned by
 * [transitionSpec] (RFC §7.3 & §12).
 *
 * - Nothing animates on the first frame.
 * - Only the newly arriving state mounts; departing content stays mounted as an inert *ghost*
 *   (preserving state, ignoring input, excluded from accessibility) until every channel of its exit
 *   transition settles, then its child owner is disposed.
 * - Mid-transition state changes are interruptible: retargeting back to a key that is still exiting
 *   revives that exact mounted entry with its state and velocity intact (never mounting two live
 *   copies of the same key).
 * - [contentKey] groups states that share one mounted subtree (no transition or remount when the
 *   key does not change; note [content] receives a frozen `@Once` snapshot of the state that
 *   mounted that key).
 *
 * [targetState] is live; [modifier], [transitionSpec], [contentAlignment], and [contentKey] are
 * captured once at mount. Fade, slide, scale, and blur run in the layer phase; expand/shrink and
 * [SizeTransform] run in the layout phase. Must be called on the UI thread inside a `@Ui` scope;
 * owner cleanup cancels running size transforms and unmounts all active entries.
 *
 * ```kotlin
 * AnimatedContent(
 *     targetState = count,
 *     transitionSpec = {
 *         if (targetState > initialState) {
 *             (fadeIn() + slideInVertically { it }) togetherWith (fadeOut() + slideOutVertically { -it })
 *         } else {
 *             (fadeIn() + slideInVertically { -it }) togetherWith (fadeOut() + slideOutVertically { it })
 *         } using SizeTransform(clip = false)
 *     },
 * ) { value ->
 *     Text("$value")
 * }
 * ```
 */
@Ui
public fun <S> AnimatedContent(
    targetState: S,
    modifier: Modifier = Modifier,
    @Once
    transitionSpec: AnimatedContentTransitionScope<S>.() -> ContentTransform = {
        fadeIn() togetherWith fadeOut() using SizeTransform()
    },
    @Once contentAlignment: Alignment = Alignment.TopStart,
    @Once contentKey: (targetState: S) -> Any? = { it },
    content: @Ui (targetState: @Once S) -> Unit,
) {
    animatedContent(
        scope = currentUiScope(),
        targetState = { targetState },
        modifier = modifier,
        transitionSpec = transitionSpec,
        contentAlignment = contentAlignment,
        contentKey = contentKey,
    ) { state, scope ->
        invokeUi({ content(state) }, scope)
    }
}

/**
 * [AnimatedContent] for code that builds UI without the compiler (and what [AnimatedContent] lowers
 * to).
 */
public fun <S> animatedContent(
    scope: UiScope,
    targetState: () -> S,
    modifier: Modifier = Modifier,
    transitionSpec: AnimatedContentTransitionScope<S>.() -> ContentTransform = {
        fadeIn() togetherWith fadeOut() using SizeTransform()
    },
    contentAlignment: Alignment = Alignment.TopStart,
    contentKey: (targetState: S) -> Any? = { it },
    content: (state: S, scope: UiScope) -> Unit,
) {
    val parent: Owner? = currentOwner()
    val nodeScope = scope as UiNodeScope
    val container = AnimatedContentNode(contentAlignment, nodeScope.env)
    if (hasDrawModifier(modifier)) {
        val wrapper = LNode(LNode.BOX)
        emit(nodeScope, wrapper, modifier)
        val innerScope =
            UiNodeScope(
                wrapper,
                nodeScope.env,
                anchor = null,
                region = null,
                depth = nodeScope.depth + 1,
            )
        emit(innerScope, container, Modifier)
    } else {
        emit(nodeScope, container, modifier)
    }
    val containerScope =
        UiNodeScope(
            container,
            nodeScope.env,
            anchor = null,
            region = null,
            depth = nodeScope.depth + 1,
        )
    val rootRegion = containerScope.openRegion() as NodeRegion

    val entriesByKey = LinkedHashMap<Any?, MountedContentEntry<S>>()
    val orderedEntries = ArrayList<MountedContentEntry<S>>()
    var activeEntry: MountedContentEntry<S>? = null
    var hasInitialState = false
    @Suppress("UNCHECKED_CAST") var currentState: S = null as S
    var currentKey: Any? = null
    var mountOrder = 0L

    fun findInsertBefore(
        zIndex: Float,
        order: Long,
        exclude: MountedContentEntry<S>? = null,
    ): NodeRegion? {
        for (existing in orderedEntries) {
            if (existing === exclude) continue
            if (existing.zIndex > zIndex || (existing.zIndex == zIndex && existing.order > order)) {
                return existing.region
            }
        }
        return null
    }

    fun insertOrdered(entry: MountedContentEntry<S>) {
        orderedEntries.remove(entry)
        var idx = orderedEntries.size
        for (i in orderedEntries.indices) {
            val e = orderedEntries[i]
            if (e.zIndex > entry.zIndex || (e.zIndex == entry.zIndex && e.order > entry.order)) {
                idx = i
                break
            }
        }
        orderedEntries.add(idx, entry)
    }

    fun unmountEntry(entry: MountedContentEntry<S>) {
        if (entry.disposed) return
        entry.disposed = true
        entry.stopBindings()
        entry.disposeOwner?.invoke()
        entry.disposeOwner = null
        entriesByKey.remove(entry.key)
        orderedEntries.remove(entry)
        rootRegion.removeChild(entry.region)
        if (activeEntry === entry) {
            activeEntry = null
            container.activeSlot = null
        }
        container.invalidateLayout()
    }

    fun mountEntry(state: S, key: Any?, zIndex: Float): MountedContentEntry<S> {
        val order = ++mountOrder
        val before = findInsertBefore(zIndex, order)
        val entryRegion = rootRegion.openChild(before) as NodeRegion
        val slot = ContentSlotNode(nodeScope.env)
        emit(entryRegion.scope as UiNodeScope, slot, Modifier)
        val slotScope =
            UiNodeScope(
                slot,
                nodeScope.env,
                anchor = null,
                region = null,
                depth = nodeScope.depth + 2,
            )
        val entry =
            MountedContentEntry(
                key = key,
                state = state,
                region = entryRegion,
                slot = slot,
                zIndex = zIndex,
                order = order,
                density = nodeScope.env.density,
                onExitSettled = { settled ->
                    if (settled.exiting && !settled.isAnimating) {
                        if (container.measuring) {
                            container.deferAfterMeasure {
                                if (settled.exiting && !settled.isAnimating) unmountEntry(settled)
                            }
                        } else {
                            unmountEntry(settled)
                        }
                    }
                },
            )
        slot.onMeasured = { w, h -> entry.onSlotMeasured(w, h) }
        entriesByKey[key] = entry
        insertOrdered(entry)
        runWithOwner(parent) {
            root { d ->
                entry.disposeOwner = d
                slot.animationOwner = currentOwner()
                entry.attachBindings()
                content(state, slotScope)
            }
        }
        return entry
    }

    renderEffect({ targetState() }) { nextState, _ ->
        untrack {
            val nextKey = contentKey(nextState)
            if (!hasInitialState) {
                hasInitialState = true
                currentState = nextState
                currentKey = nextKey
                val entry = mountEntry(nextState, nextKey, zIndex = 0f)
                activeEntry = entry
                container.activeSlot = entry.slot
                return@untrack
            }
            if (nextKey == currentKey) {
                currentState = nextState
                return@untrack
            }

            val prevState = currentState
            val prevEntry = activeEntry
            currentState = nextState
            currentKey = nextKey

            val transform = AnimatedContentTransitionScope(prevState, nextState).transitionSpec()

            // Start exit on the previously active entry (becomes an inert exit ghost).
            if (prevEntry != null) {
                prevEntry.startExit(transform.initialContentExit)
                if (prevEntry.exiting && !prevEntry.isAnimating) {
                    unmountEntry(prevEntry)
                }
            }

            // Revive an existing exiting entry for nextKey if still mounted, else mount fresh.
            val existing = entriesByKey[nextKey]
            val targetEntry =
                if (existing != null) {
                    val newOrder = ++mountOrder
                    existing.zIndex = transform.targetContentZIndex
                    existing.order = newOrder
                    val before =
                        findInsertBefore(existing.zIndex, existing.order, exclude = existing)
                    rootRegion.moveChild(existing.region, before)
                    insertOrdered(existing)
                    existing.revive(transform.targetContentEnter)
                    existing
                } else {
                    val mounted = mountEntry(nextState, nextKey, transform.targetContentZIndex)
                    mounted.startEnter(transform.targetContentEnter)
                    mounted
                }

            activeEntry = targetEntry
            container.activeSlot = targetEntry.slot
            container.beginSizeTransform(transform.sizeTransform)
        }
    }

    onCleanup {
        container.cancelSizeTransform()
        val snapshot = orderedEntries.toList()
        for (entry in snapshot) unmountEntry(entry)
    }
}

/** Default spring for [Crossfade] (200 ms). */
public val CrossfadeDefaultSpring: Spring = Spring(200.milliseconds)

/**
 * Switches between layouts for [targetState] with a layer-phase crossfade (`fadeIn` together with
 * `fadeOut`, no container size animation; RFC §12).
 *
 * [targetState] is live; [modifier], [spring], and [contentKey] are captured at mount; [content]
 * receives a frozen `@Once` state snapshot for each mounted key. Must be called on the UI thread
 * inside a `@Ui` scope.
 */
@Ui
public fun <S> Crossfade(
    targetState: S,
    modifier: Modifier = Modifier,
    @Once spring: Spring = CrossfadeDefaultSpring,
    @Once contentKey: (targetState: S) -> Any? = { it },
    content: @Ui (targetState: @Once S) -> Unit,
) {
    crossfade(
        scope = currentUiScope(),
        targetState = { targetState },
        modifier = modifier,
        spring = spring,
        contentKey = contentKey,
    ) { state, scope ->
        invokeUi({ content(state) }, scope)
    }
}

/** [Crossfade] for code that builds UI without the compiler (and what [Crossfade] lowers to). */
public fun <S> crossfade(
    scope: UiScope,
    targetState: () -> S,
    modifier: Modifier = Modifier,
    spring: Spring = CrossfadeDefaultSpring,
    contentKey: (targetState: S) -> Any? = { it },
    content: (state: S, scope: UiScope) -> Unit,
) {
    animatedContent(
        scope = scope,
        targetState = targetState,
        modifier = modifier,
        transitionSpec = { fadeIn(spring) togetherWith fadeOut(spring) using null },
        contentKey = contentKey,
        content = content,
    )
}

private fun hasDrawModifier(modifier: Modifier): Boolean {
    var m: Modifier? = modifier
    while (m != null) {
        if (m is DrawModifier) return true
        m = m.outer
    }
    return false
}

// --- Internal runtime nodes & per-entry animation state ----------------------------------

private class SizeChannels {
    val width = Animatable(0f, threshold = 0.5f)
    val height = Animatable(0f, threshold = 0.5f)

    val running: Boolean
        get() = width.isRunning || height.isRunning

    fun stop() {
        width.snapTo(width.target)
        height.snapTo(height.target)
    }
}

// Fades, slides and scales need only layer bindings. Create size springs and a clipping draw
// reaction on first use, under the mounting owner even when first requested during measurement.
private abstract class AnimatedBoundsNode(private val env: UiEnv) : LNode(BOX) {
    var animationOwner: Owner? = currentOwner()
    var channels: SizeChannels? = null
        private set
    private var clipActive = false
    private var clipDrawAttached = false

    fun sizeChannels(): SizeChannels {
        channels?.let { return it }
        val size = SizeChannels()
        channels = size
        runWithOwner(animationOwner) {
            renderEffect({
                size.width.value
                size.height.value
            }) { _, prev ->
                if (prev != null) {
                    onSizeFrame(size.width.peek().roundToInt(), size.height.peek().roundToInt())
                }
            }
        }
        return size
    }

    protected abstract fun onSizeFrame(w: Int, h: Int)

    fun setClipActive(active: Boolean) {
        if (clipActive == active) return
        clipActive = active
        if (active && !clipDrawAttached) {
            clipDrawAttached = true
            runWithOwner(animationOwner) {
                Modifier.drawWithContent {
                        if (clipActive) clipRect { drawContent() } else drawContent()
                    }
                    .applyTo(this, env)
            }
        } else {
            invalidateDraw()
        }
    }
}

private class AnimatedContentNode(private val alignment: Alignment, env: UiEnv) :
    AnimatedBoundsNode(env) {
    var activeSlot: ContentSlotNode? = null
    private var sizeAnimating = false
    private var lastMaxWidth = 0
    private var lastMaxHeight = 0

    override fun onSizeFrame(w: Int, h: Int) {
        if (!sizeAnimating) return
        if (
            w.coerceIn(0, lastMaxWidth) != lastReportedSize.width ||
                h.coerceIn(0, lastMaxHeight) != lastReportedSize.height
        ) {
            invalidateLayout()
        }
    }

    var measuring: Boolean = false
        private set

    private var deferredAfterMeasure: ArrayList<() -> Unit>? = null

    fun deferAfterMeasure(action: () -> Unit) {
        (deferredAfterMeasure ?: ArrayList<() -> Unit>(2).also { deferredAfterMeasure = it }).add(
            action
        )
    }

    private var hasMeasured = false
    private var lastReportedSize = IntSize.Zero
    private var activeSizeTransform: SizeTransform? = null
    private var pendingSizeTransform: SizeTransform? = null
    private var sizeTargetW = 0
    private var sizeTargetH = 0
    private var launchingSize = false

    override val placesOwnChildren: Boolean
        get() = true

    fun beginSizeTransform(transform: SizeTransform?) {
        activeSizeTransform = transform
        if (transform == null) {
            pendingSizeTransform = null
            cancelSizeTransform()
            invalidateLayout()
            return
        }
        pendingSizeTransform = transform
        invalidateLayout()
    }

    fun cancelSizeTransform() {
        sizeAnimating = false
        setClipActive(false)
        channels?.stop()
    }

    private fun onSizeChannelEnd(finished: Boolean) {
        if (!finished || launchingSize) return
        if (channels?.running != true) {
            sizeAnimating = false
            setClipActive(false)
            invalidateLayout()
        }
    }

    override fun measureContent(maxWidth: Int, maxHeight: Int) {
        measuring = true
        try {
            val list = children
            if (list != null) {
                for (i in 0 until list.size) list[i].measure(maxWidth, maxHeight)
            }
        } finally {
            measuring = false
        }
        deferredAfterMeasure?.let { pending ->
            if (pending.isNotEmpty()) {
                val actions = pending.toTypedArray()
                pending.clear()
                for (a in actions) a()
            }
        }
        val slot = activeSlot
        val targetW =
            when {
                slot == null -> 0
                activeSizeTransform != null -> slot.naturalWidth
                else -> slot.measuredWidth
            }
        val targetH =
            when {
                slot == null -> 0
                activeSizeTransform != null -> slot.naturalHeight
                else -> slot.measuredHeight
            }

        val pending = pendingSizeTransform
        pendingSizeTransform = null
        val retarget = sizeAnimating && (targetW != sizeTargetW || targetH != sizeTargetH)
        if (pending != null || retarget) {
            val transform = pending ?: activeSizeTransform
            val target = IntSize(targetW, targetH)
            val canAnimate = hasMeasured && Motion.clock != null && Motion.timeScale > 0f
            if (transform != null && canAnimate && (lastReportedSize != target || sizeAnimating)) {
                val size = sizeChannels()
                if (!sizeAnimating) {
                    size.width.snapTo(lastReportedSize.width.toFloat())
                    size.height.snapTo(lastReportedSize.height.toFloat())
                }
                val start =
                    if (pending != null) lastReportedSize
                    else IntSize(size.width.peek().roundToInt(), size.height.peek().roundToInt())
                val spring = transform.sizeAnimationSpec(start, target)
                sizeTargetW = targetW
                sizeTargetH = targetH
                sizeAnimating = true
                setClipActive(transform.clip)
                launchingSize = true
                try {
                    size.width.animateTo(targetW.toFloat(), spring, ::onSizeChannelEnd)
                    size.height.animateTo(targetH.toFloat(), spring, ::onSizeChannelEnd)
                } finally {
                    launchingSize = false
                }
                if (!size.running) {
                    sizeAnimating = false
                    setClipActive(false)
                }
            } else {
                cancelSizeTransform()
            }
        }

        lastMaxWidth = maxWidth
        lastMaxHeight = maxHeight
        val size = if (sizeAnimating) channels else null
        val outW = (size?.width?.peek()?.roundToInt() ?: targetW).coerceIn(0, maxWidth)
        val outH = (size?.height?.peek()?.roundToInt() ?: targetH).coerceIn(0, maxHeight)
        contentWidth = outW
        contentHeight = outH
        lastReportedSize = IntSize(outW, outH)
        hasMeasured = true
    }

    override fun placeCustomChildren(left: Int, top: Int) {
        val list = children ?: return
        val innerW = measuredWidth - left - contentInsetRight
        val innerH = measuredHeight - top - contentInsetBottom
        for (c in list) {
            if (c.isAnchor) {
                c.moveTo(left, top)
                c.place()
                continue
            }
            val dx =
                ((innerW - c.measuredWidth) / 2f * (1f + alignment.horizontalBias)).roundToInt()
            val dy = ((innerH - c.measuredHeight) / 2f * (1f + alignment.verticalBias)).roundToInt()
            c.moveTo(left + dx, top + dy)
            c.place()
        }
    }
}

private class ContentSlotNode(env: UiEnv) : AnimatedBoundsNode(env) {
    var naturalWidth: Int = 0
        private set

    var naturalHeight: Int = 0
        private set

    var hasMeasuredOnce: Boolean = false
        private set

    var onMeasured: ((Int, Int) -> Unit)? = null

    var changeSizeActive: Boolean = false
    var animatedWidth: Int = 0
    var animatedHeight: Int = 0
    var changeSizeAlignment: Alignment = Alignment.TopStart
    override val placesOwnChildren: Boolean
        get() = true

    override fun onSizeFrame(w: Int, h: Int) {
        if (!changeSizeActive) return
        val nextW = w.coerceAtLeast(0)
        val nextH = h.coerceAtLeast(0)
        if (animatedWidth == nextW && animatedHeight == nextH) return
        animatedWidth = nextW
        animatedHeight = nextH
        invalidateLayout()
    }

    override fun measureContent(maxWidth: Int, maxHeight: Int) {
        val list = children
        var w = 0
        var h = 0
        if (list != null) {
            for (c in list) {
                c.measure(maxWidth, maxHeight)
                if (c.measuredWidth > w) w = c.measuredWidth
                if (c.measuredHeight > h) h = c.measuredHeight
            }
        }
        naturalWidth = w
        naturalHeight = h
        if (!hasMeasuredOnce) {
            hasMeasuredOnce = true
            onMeasured?.invoke(w, h)
        }
        if (changeSizeActive) {
            contentWidth = animatedWidth.coerceIn(0, maxWidth)
            contentHeight = animatedHeight.coerceIn(0, maxHeight)
        } else {
            contentWidth = w
            contentHeight = h
        }
    }

    override fun placeCustomChildren(left: Int, top: Int) {
        val list = children ?: return
        val innerW = measuredWidth - left - contentInsetRight
        val innerH = measuredHeight - top - contentInsetBottom
        for (c in list) {
            if (changeSizeActive) {
                val dx =
                    ((innerW - c.measuredWidth) / 2f * (1f + changeSizeAlignment.horizontalBias))
                        .roundToInt()
                val dy =
                    ((innerH - c.measuredHeight) / 2f * (1f + changeSizeAlignment.verticalBias))
                        .roundToInt()
                c.moveTo(left + dx, top + dy)
            } else {
                c.moveTo(left, top)
            }
            c.place()
        }
    }
}

private class MountedContentEntry<S>(
    val key: Any?,
    val state: S,
    val region: NodeRegion,
    val slot: ContentSlotNode,
    var zIndex: Float,
    var order: Long,
    private val density: Float,
    private val onExitSettled: (MountedContentEntry<S>) -> Unit,
) {
    var disposeOwner: (() -> Unit)? = null
    var exiting: Boolean = false
    var disposed: Boolean = false
    private var launchingChannels: Boolean = false

    private val alphaAnim = Animatable(1f, threshold = 0.002f)
    private val scaleAnim = Animatable(1f, threshold = 0.001f)
    private val offsetXAnim = Animatable(0f, threshold = 0.5f)
    private val offsetYAnim = Animatable(0f, threshold = 0.5f)
    private val blurAnim = Animatable(0f, threshold = 0.1f)

    private var pendingEnterSlide: SlideSpec? = null
    private var pendingEnterSize: ChangeSizeSpec? = null
    private var pendingExitSlide: SlideSpec? = null
    private var pendingExitSize: ChangeSizeSpec? = null

    val isAnimating: Boolean
        get() =
            alphaAnim.isRunning ||
                scaleAnim.isRunning ||
                offsetXAnim.isRunning ||
                offsetYAnim.isRunning ||
                blurAnim.isRunning ||
                slot.channels?.running == true ||
                pendingExitSlide != null ||
                pendingExitSize != null

    fun attachBindings() {
        renderEffect({
            // Read all layer channels so any ticking animation updates only the slot's layer.
            alphaAnim.value
            scaleAnim.value
            offsetXAnim.value
            offsetYAnim.value
            blurAnim.value
        }) { _, _ ->
            applyLayer()
        }
    }

    fun stopBindings() {
        pendingEnterSlide = null
        pendingEnterSize = null
        pendingExitSlide = null
        pendingExitSize = null
        alphaAnim.snapTo(alphaAnim.target)
        scaleAnim.snapTo(scaleAnim.target)
        offsetXAnim.snapTo(offsetXAnim.target)
        offsetYAnim.snapTo(offsetYAnim.target)
        blurAnim.snapTo(blurAnim.target)
        slot.channels?.stop()
    }

    private fun applyLayer() {
        val alpha = alphaAnim.peek().coerceIn(0f, 1f)
        val scale = scaleAnim.peek().coerceAtLeast(0f)
        slot.setLayerProperties(
            alpha = alpha,
            translationX = offsetXAnim.peek(),
            translationY = offsetYAnim.peek(),
            scaleX = scale,
            scaleY = scale,
        )
        slot.setLayerBlur(blurAnim.peek())
    }

    private fun onChannelEnd(finished: Boolean) {
        if (!finished || disposed || launchingChannels) return
        if (!exiting && slot.changeSizeActive && slot.channels?.running != true) {
            slot.changeSizeActive = false
            slot.setClipActive(false)
            slot.invalidateLayout()
        }
        if (exiting && !isAnimating) {
            onExitSettled(this)
        }
    }

    fun startEnter(enter: EnterTransition) {
        exiting = false
        region.setInert(false)
        pendingExitSlide = null
        pendingExitSize = null
        if (enter.isNone) {
            alphaAnim.snapTo(1f)
            scaleAnim.snapTo(1f)
            offsetXAnim.snapTo(0f)
            offsetYAnim.snapTo(0f)
            blurAnim.snapTo(0f)
            slot.changeSizeActive = false
            slot.setClipActive(false)
            applyLayer()
            return
        }
        launchingChannels = true
        try {
            val fade = enter.fade
            if (fade != null) {
                alphaAnim.snapTo(fade.alpha)
                alphaAnim.animateTo(1f, fade.spring, ::onChannelEnd)
            } else {
                alphaAnim.snapTo(1f)
            }

            val scale = enter.scale
            if (scale != null) {
                scaleAnim.snapTo(scale.scale)
                scaleAnim.animateTo(1f, scale.spring, ::onChannelEnd)
            } else {
                scaleAnim.snapTo(1f)
            }

            val blur = enter.blur
            if (blur != null) {
                blurAnim.snapTo(blur.radius.value * density)
                blurAnim.animateTo(0f, blur.spring, ::onChannelEnd)
            } else {
                blurAnim.snapTo(0f)
            }

            val slide = enter.slide
            if (slide != null) {
                if (slot.hasMeasuredOnce) {
                    launchEnterSlide(slide, slot.naturalWidth, slot.naturalHeight)
                } else {
                    pendingEnterSlide = slide
                }
            } else {
                offsetXAnim.snapTo(0f)
                offsetYAnim.snapTo(0f)
            }

            val changeSize = enter.changeSize
            if (changeSize != null) {
                if (slot.hasMeasuredOnce) {
                    launchEnterSize(changeSize, slot.naturalWidth, slot.naturalHeight)
                } else {
                    pendingEnterSize = changeSize
                }
            } else {
                slot.changeSizeActive = false
                slot.setClipActive(false)
            }
        } finally {
            launchingChannels = false
        }
        applyLayer()
    }

    /**
     * Revives an exiting ghost back into the active target, continuing every channel from its
     * current position and velocity with zero jump.
     */
    fun revive(enter: EnterTransition) {
        exiting = false
        region.setInert(false)
        pendingExitSlide = null
        pendingExitSize = null
        pendingEnterSlide = null
        pendingEnterSize = null

        launchingChannels = true
        try {
            val fadeSpring = enter.fade?.spring ?: Spring.Default
            if (abs(alphaAnim.peek() - 1f) >= 0.002f || alphaAnim.isRunning) {
                alphaAnim.animateTo(1f, fadeSpring, ::onChannelEnd)
            } else {
                alphaAnim.snapTo(1f)
            }

            val scaleSpring = enter.scale?.spring ?: Spring.Default
            if (abs(scaleAnim.peek() - 1f) >= 0.001f || scaleAnim.isRunning) {
                scaleAnim.animateTo(1f, scaleSpring, ::onChannelEnd)
            } else {
                scaleAnim.snapTo(1f)
            }

            if (blurAnim.peek() >= 0.1f || blurAnim.isRunning) {
                blurAnim.animateTo(0f, enter.blur?.spring ?: Spring.Default, ::onChannelEnd)
            } else {
                blurAnim.snapTo(0f)
            }

            val slideSpring = enter.slide?.spring ?: Spring.Default
            if (abs(offsetXAnim.peek()) >= 0.5f || offsetXAnim.isRunning) {
                offsetXAnim.animateTo(0f, slideSpring, ::onChannelEnd)
            } else {
                offsetXAnim.snapTo(0f)
            }
            if (abs(offsetYAnim.peek()) >= 0.5f || offsetYAnim.isRunning) {
                offsetYAnim.animateTo(0f, slideSpring, ::onChannelEnd)
            } else {
                offsetYAnim.snapTo(0f)
            }

            if (slot.changeSizeActive) {
                val size = slot.sizeChannels()
                val sizeSpring = enter.changeSize?.spring ?: Spring.Default
                size.width.animateTo(slot.naturalWidth.toFloat(), sizeSpring, ::onChannelEnd)
                size.height.animateTo(slot.naturalHeight.toFloat(), sizeSpring, ::onChannelEnd)
                if (!size.running) {
                    slot.changeSizeActive = false
                    slot.setClipActive(false)
                    slot.invalidateLayout()
                }
            }
        } finally {
            launchingChannels = false
        }
    }

    fun startExit(exit: ExitTransition) {
        exiting = true
        region.setInert(true) // exit ghost: visible while leaving, takes no input
        pendingEnterSlide = null
        pendingEnterSize = null

        if (exit.isNone) {
            stopBindings()
            return
        }

        launchingChannels = true
        try {
            val fade = exit.fade
            if (fade != null) {
                alphaAnim.animateTo(fade.alpha, fade.spring, ::onChannelEnd)
            } else {
                alphaAnim.snapTo(alphaAnim.peek())
            }

            val scale = exit.scale
            if (scale != null) {
                scaleAnim.animateTo(scale.scale, scale.spring, ::onChannelEnd)
            } else {
                scaleAnim.snapTo(scaleAnim.peek())
            }

            val blur = exit.blur
            if (blur != null) {
                blurAnim.animateTo(blur.radius.value * density, blur.spring, ::onChannelEnd)
            } else {
                blurAnim.snapTo(blurAnim.peek())
            }

            val slide = exit.slide
            if (slide != null) {
                if (slot.hasMeasuredOnce) {
                    launchExitSlide(slide, slot.naturalWidth, slot.naturalHeight)
                } else {
                    pendingExitSlide = slide
                }
            } else {
                offsetXAnim.snapTo(offsetXAnim.peek())
                offsetYAnim.snapTo(offsetYAnim.peek())
            }

            val changeSize = exit.changeSize
            if (changeSize != null) {
                if (slot.hasMeasuredOnce) {
                    launchExitSize(changeSize, slot.naturalWidth, slot.naturalHeight)
                } else {
                    pendingExitSize = changeSize
                }
            } else if (slot.changeSizeActive) {
                val size = slot.sizeChannels()
                size.width.snapTo(size.width.peek())
                size.height.snapTo(size.height.peek())
            }
        } finally {
            launchingChannels = false
        }
    }

    fun onSlotMeasured(w: Int, h: Int) {
        if (disposed) return
        launchingChannels = true
        try {
            pendingEnterSlide?.let { spec ->
                pendingEnterSlide = null
                if (!exiting) launchEnterSlide(spec, w, h)
            }
            pendingEnterSize?.let { spec ->
                pendingEnterSize = null
                if (!exiting) launchEnterSize(spec, w, h)
            }
            pendingExitSlide?.let { spec ->
                pendingExitSlide = null
                if (exiting) launchExitSlide(spec, w, h)
            }
            pendingExitSize?.let { spec ->
                pendingExitSize = null
                if (exiting) launchExitSize(spec, w, h)
            }
        } finally {
            launchingChannels = false
        }
        if (exiting && !isAnimating) {
            onExitSettled(this)
        }
    }

    private fun launchEnterSlide(spec: SlideSpec, w: Int, h: Int) {
        val start = spec.offset(IntSize(w, h))
        offsetXAnim.snapTo(start.x.toFloat())
        offsetYAnim.snapTo(start.y.toFloat())
        offsetXAnim.animateTo(0f, spec.spring, ::onChannelEnd)
        offsetYAnim.animateTo(0f, spec.spring, ::onChannelEnd)
        applyLayer()
    }

    private fun launchExitSlide(spec: SlideSpec, w: Int, h: Int) {
        val target = spec.offset(IntSize(w, h))
        offsetXAnim.animateTo(target.x.toFloat(), spec.spring, ::onChannelEnd)
        offsetYAnim.animateTo(target.y.toFloat(), spec.spring, ::onChannelEnd)
    }

    private fun launchEnterSize(spec: ChangeSizeSpec, w: Int, h: Int) {
        val start = spec.size(IntSize(w, h))
        slot.changeSizeAlignment = spec.alignment
        val size = slot.sizeChannels()
        slot.setClipActive(spec.clip)
        slot.changeSizeActive = true
        slot.animatedWidth = start.width.coerceAtLeast(0)
        slot.animatedHeight = start.height.coerceAtLeast(0)
        size.width.snapTo(slot.animatedWidth.toFloat())
        size.height.snapTo(slot.animatedHeight.toFloat())
        size.width.animateTo(w.toFloat(), spec.spring, ::onChannelEnd)
        size.height.animateTo(h.toFloat(), spec.spring, ::onChannelEnd)
        if (!size.running) {
            slot.changeSizeActive = false
            slot.setClipActive(false)
        }
    }

    private fun launchExitSize(spec: ChangeSizeSpec, w: Int, h: Int) {
        val target = spec.size(IntSize(w, h))
        slot.changeSizeAlignment = spec.alignment
        val size = slot.sizeChannels()
        slot.setClipActive(spec.clip)
        if (!slot.changeSizeActive) {
            slot.changeSizeActive = true
            slot.animatedWidth = w
            slot.animatedHeight = h
            size.width.snapTo(w.toFloat())
            size.height.snapTo(h.toFloat())
        }
        size.width.animateTo(target.width.coerceAtLeast(0).toFloat(), spec.spring, ::onChannelEnd)
        size.height.animateTo(target.height.coerceAtLeast(0).toFloat(), spec.spring, ::onChannelEnd)
    }
}
