package crow.lens

import crow.motion.Animatable
import crow.motion.animateFloat
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Crow
import crow.signals.Lane
import crow.signals.derived
import crow.signals.externalSignal
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.symbols.Symbols
import crow.symbols.rounded.CheckCircle
import crow.symbols.rounded.Error
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.DraggableState
import crow.ui.FocusPolicy
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.LiveRegion
import crow.ui.LocalContentColor
import crow.ui.LocalOverlay
import crow.ui.Modifier
import crow.ui.Orientation
import crow.ui.Overlay
import crow.ui.OverlayPlacement
import crow.ui.OverlayProperties
import crow.ui.Row
import crow.ui.SymbolStyle
import crow.ui.Text
import crow.ui.UiClock
import crow.ui.clickable
import crow.ui.consumeTouches
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.draggable
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.interaction
import crow.ui.node.LNode
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.safeDrawingPadding
import crow.ui.semantics
import crow.ui.timeoutScaler
import crow.ui.weight
import crow.ui.widthIn
import crow.ui.wrapContentSize
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay as coroutineDelay
import kotlinx.coroutines.launch

/** Where [Toaster] anchors its toast stack inside the window's safe drawing area. */
public enum class ToastPosition {
    /** Anchored near the top edge; older toasts peek downward and swipe-up dismisses. */
    Top,

    /** Anchored near the bottom edge; older toasts peek upward and swipe-down dismisses. */
    Bottom,
}

/** Semantic appearance of a toast shown by [Toaster]. */
public enum class ToastVariant {
    /** Neutral feedback without a status icon. */
    Default,

    /** Positive confirmation with a green checkmark icon. */
    Success,

    /** Failure or warning with a red error icon. */
    Error,

    /** In-flight work (used by [ToasterState.promise] while awaiting completion). */
    Loading,
}

/**
 * Interactive button displayed on the trailing edge of a toast.
 *
 * Invoking the button runs [onClick] and dismisses the toast.
 */
public data class ToastAction(
    public val label: String,
    public val onClick: () -> Unit,
)

/**
 * A single toast managed by [ToasterState].
 *
 * Its visual fields (`message`, `description`, `action`, `variant`) are backed by immediate-lane
 * signals so [ToasterState.promise] can transition a toast from loading to success or error in
 * place without remounting or losing its position in the stack.
 */
public class ToastEntry
internal constructor(
    public val id: Long,
    message: String,
    description: String?,
    action: ToastAction?,
    variant: ToastVariant,
) {
    private val _message = externalSignal(message, lane = Lane.Immediate)
    private val _description = externalSignal(description, lane = Lane.Immediate)
    private val _action = externalSignal(action, lane = Lane.Immediate)
    private val _variant = externalSignal(variant, lane = Lane.Immediate)

    /** Primary toast text. Tracked signal read. */
    public val message: String
        get() = _message.value

    /** Optional supporting line shown below [message]. Tracked signal read. */
    public val description: String?
        get() = _description.value

    /** Optional trailing action button. Tracked signal read. */
    public val action: ToastAction?
        get() = _action.value

    /** Semantic variant deciding the leading icon. Tracked signal read. */
    public val variant: ToastVariant
        get() = _variant.value

    internal var remainingMs: Long = Long.MAX_VALUE
    internal var timerStartedAtMs: Long = 0L
    internal var timerJob: Job? = null
    internal var promiseJob: Job? = null

    internal fun updateInPlace(
        message: String,
        description: String? = _description.peek(),
        action: ToastAction? = _action.peek(),
        variant: ToastVariant,
    ) {
        _message.value = message
        _description.value = description
        _action.value = action
        _variant.value = variant
    }
}

/** Default constants for [Toaster] and [ToasterState]. */
public object ToasterDefaults {
    /** Maximum number of toasts rendered simultaneously in the stack. */
    public const val MaxVisible: Int = 3

    /** Default auto-dismiss duration before accessibility timeout scaling (4 seconds). */
    public val DefaultDuration: Duration = 4_000.milliseconds
}

/**
 * State controller for [Toaster]: manages active toasts, stack ordering (newest first),
 * accessibility-scaled auto-dismiss timers that pause while touched, and in-place promise toasts.
 *
 * Create one per screen (or share it through a context) and pass it to [Toaster].
 *
 * **Lifetime:** [ToasterState] owns a `CoroutineScope` for auto-dismiss timers and [promise] jobs.
 * A [ToasterState] created inside a screen should be closed from `onCleanup { state.close() }`; one
 * held app-wide never needs closing. [Toaster] does not close the [ToasterState] it receives — the
 * caller owns its lifetime.
 *
 * @param maxVisible maximum number of toasts rendered simultaneously (defaults to 3).
 * @param timeoutScaler optional duration scaler; when `null`, [Toaster] attaches the host's
 *   accessibility timeout scaler (`androidTimeoutScaler` on Android) on mount.
 * @param nowMillis monotonic clock in milliseconds used to track elapsed time across pauses;
 *   override alongside `delay` in deterministic tests.
 * @param delay suspension function used for auto-dismiss timers; defaults to
 *   `kotlinx.coroutines.delay`.
 */
public class ToasterState(
    public val maxVisible: Int = ToasterDefaults.MaxVisible,
    timeoutScaler: ((duration: Duration, hasControls: Boolean) -> Duration)? = null,
    private val nowMillis: () -> Long = { UiClock.uptimeMillis() },
    private val delay: suspend (Duration) -> Unit = { coroutineDelay(it) },
) : AutoCloseable {
    init {
        require(maxVisible >= 1) { "maxVisible must be at least 1, was $maxVisible" }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Crow)
    private var closed = false
    private var nextId = 1L

    // Immediate lane + external so feedback shows during held transitions and survives action
    // rollbacks.
    private val _toasts = externalSignal<List<ToastEntry>>(emptyList(), lane = Lane.Immediate)
    private val _paused = externalSignal(false, lane = Lane.Immediate)

    /**
     * Scales finite display durations before timing out. On Android, [Toaster] sets this to
     * `androidTimeoutScaler(appContext())` when none was supplied at construction.
     */
    public var timeoutScaler: ((duration: Duration, hasControls: Boolean) -> Duration)? =
        timeoutScaler

    /** All active toasts, newest first. Tracked signal read. */
    public val toasts: List<ToastEntry>
        get() = _toasts.value

    /** The up-to-[maxVisible] newest toasts currently visible in the stack, newest first. */
    public val visibleToasts: List<ToastEntry>
        get() = _toasts.value.take(maxVisible)

    /**
     * Whether auto-dismiss timers are currently paused (for example, while the stack is touched).
     */
    public val isPaused: Boolean
        get() = _paused.value

    /** Enqueues a neutral toast and returns its unique identifier for [dismiss]. */
    public fun toast(
        message: String,
        description: String? = null,
        action: ToastAction? = null,
        duration: Duration = ToasterDefaults.DefaultDuration,
    ): Long = add(message, description, action, ToastVariant.Default, duration)

    /** Enqueues a success toast and returns its unique identifier for [dismiss]. */
    public fun success(
        message: String,
        description: String? = null,
        action: ToastAction? = null,
        duration: Duration = ToasterDefaults.DefaultDuration,
    ): Long = add(message, description, action, ToastVariant.Success, duration)

    /** Enqueues an error toast and returns its unique identifier for [dismiss]. */
    public fun error(
        message: String,
        description: String? = null,
        action: ToastAction? = null,
        duration: Duration = ToasterDefaults.DefaultDuration,
    ): Long = add(message, description, action, ToastVariant.Error, duration)

    /**
     * Shows a loading toast for [job] and updates that same toast in place when [job] succeeds or
     * throws, then starts its auto-dismiss timer for [duration].
     *
     * Cancelling [job] dismisses the toast. If the user dismisses the toast before [job] finishes,
     * its completion is ignored.
     */
    public fun <T> promise(
        job: suspend () -> T,
        loading: String,
        success: (T) -> String,
        error: (Throwable) -> String = { it.message ?: "Something went wrong" },
        description: String? = null,
        duration: Duration = ToasterDefaults.DefaultDuration,
    ): Long {
        check(!closed) { "ToasterState has been closed" }
        val entry = createEntry(loading, description, action = null, variant = ToastVariant.Loading)
        entry.remainingMs = Long.MAX_VALUE
        _toasts.value = listOf(entry) + _toasts.peek()
        entry.promiseJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val result = job()
                    if (isEntryActive(entry)) {
                        entry.updateInPlace(
                            message = success(result),
                            variant = ToastVariant.Success,
                        )
                        armTimer(entry, duration, hasControls = false)
                    }
                } catch (e: CancellationException) {
                    dismiss(entry.id)
                    throw e
                } catch (e: Throwable) {
                    if (isEntryActive(entry)) {
                        entry.updateInPlace(message = error(e), variant = ToastVariant.Error)
                        armTimer(entry, duration, hasControls = false)
                    }
                }
            }
        return entry.id
    }

    /**
     * Overload of [promise] for an already-launched [Deferred]. Updates the same toast in place
     * when [job] completes or fails.
     */
    public fun <T> promise(
        job: Deferred<T>,
        loading: String,
        success: (T) -> String,
        error: (Throwable) -> String = { it.message ?: "Something went wrong" },
        description: String? = null,
        duration: Duration = ToasterDefaults.DefaultDuration,
    ): Long =
        promise(
            job = { job.await() },
            loading = loading,
            success = success,
            error = error,
            description = description,
            duration = duration,
        )

    /** Dismisses the toast with [id], if it is still active. */
    public fun dismiss(id: Long) {
        val current = _toasts.peek()
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return
        val entry = current[index]
        entry.timerJob?.cancel()
        entry.timerJob = null
        entry.promiseJob = null
        _toasts.value = current.filterNot { it.id == id }
    }

    /** Dismisses every active toast and cancels all pending auto-dismiss timers. */
    public fun dismissAll() {
        val current = _toasts.peek()
        if (current.isEmpty()) return
        for (entry in current) {
            entry.timerJob?.cancel()
            entry.timerJob = null
        }
        _toasts.value = emptyList()
    }

    /**
     * Pauses or resumes all active auto-dismiss timers. Called automatically by [Toaster] while the
     * stack is touched, and exposed so callers or tests can coordinate pause state explicitly.
     */
    public fun setPaused(paused: Boolean) {
        if (_paused.peek() == paused) return
        _paused.value = paused
        val now = nowMillis()
        val entries = _toasts.peek()
        if (paused) {
            for (entry in entries) {
                val job = entry.timerJob ?: continue
                job.cancel()
                entry.timerJob = null
                if (entry.remainingMs != Long.MAX_VALUE) {
                    val elapsed = (now - entry.timerStartedAtMs).coerceAtLeast(0L)
                    entry.remainingMs = (entry.remainingMs - elapsed).coerceAtLeast(0L)
                }
            }
        } else {
            for (entry in entries) {
                if (entry.remainingMs != Long.MAX_VALUE) {
                    scheduleTimer(entry)
                }
            }
        }
    }

    /**
     * Cancels this state's internal coroutine scope (stopping all pending auto-dismiss timers and
     * in-flight [promise] jobs) and clears active toasts.
     *
     * Idempotent: calling [close] more than once is a no-op. Enqueueing new toasts after [close]
     * throws [IllegalStateException].
     */
    override fun close() {
        if (closed) return
        closed = true
        val current = _toasts.peek()
        for (entry in current) {
            entry.timerJob?.cancel()
            entry.timerJob = null
            entry.promiseJob?.cancel()
            entry.promiseJob = null
        }
        scope.cancel()
        if (current.isNotEmpty()) _toasts.value = emptyList()
    }

    private fun add(
        message: String,
        description: String?,
        action: ToastAction?,
        variant: ToastVariant,
        duration: Duration,
    ): Long {
        check(!closed) { "ToasterState has been closed" }
        val entry = createEntry(message, description, action, variant)
        _toasts.value = listOf(entry) + _toasts.peek()
        armTimer(entry, duration, hasControls = action != null)
        return entry.id
    }

    private fun createEntry(
        message: String,
        description: String?,
        action: ToastAction?,
        variant: ToastVariant,
    ): ToastEntry =
        ToastEntry(
            id = nextId++,
            message = message,
            description = description,
            action = action,
            variant = variant,
        )

    private fun isEntryActive(entry: ToastEntry): Boolean = _toasts.peek().any { it.id == entry.id }

    private fun armTimer(entry: ToastEntry, duration: Duration, hasControls: Boolean) {
        entry.timerJob?.cancel()
        entry.timerJob = null
        val effective = resolveDuration(duration, hasControls)
        if (effective.isInfinite()) {
            entry.remainingMs = Long.MAX_VALUE
            return
        }
        entry.remainingMs = effective.inWholeMilliseconds.coerceAtLeast(0L)
        if (!_paused.peek()) {
            scheduleTimer(entry)
        }
    }

    private fun scheduleTimer(entry: ToastEntry) {
        val ms = entry.remainingMs
        if (ms == Long.MAX_VALUE) return
        if (ms <= 0L) {
            dismiss(entry.id)
            return
        }
        entry.timerStartedAtMs = nowMillis()
        entry.timerJob?.cancel()
        entry.timerJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                delay(ms.milliseconds)
                if (!_paused.peek() && isEntryActive(entry)) {
                    dismiss(entry.id)
                }
            }
    }

    private fun resolveDuration(duration: Duration, hasControls: Boolean): Duration {
        if (duration.isInfinite()) return Duration.INFINITE
        val scaled = timeoutScaler?.invoke(duration, hasControls) ?: duration
        return when {
            scaled.isInfinite() -> Duration.INFINITE
            scaled < Duration.ZERO -> Duration.ZERO
            else -> scaled
        }
    }
}

private val ToastOverlayProperties: OverlayProperties =
    OverlayProperties(
        modal = false,
        dismissOnBack = false,
        dismissOnOutsideTap = false,
        consumeOutsideTaps = false,
        dismissOnEscape = false,
        focusPolicy = FocusPolicy.None,
        tier = crow.ui.OverlayTier.ToastOrSnackbar,
    )

private const val SWIPE_VELOCITY_THRESHOLD = 500f
private const val SWIPE_HORIZONTAL_FRACTION = 0.35f
private const val SWIPE_VERTICAL_FRACTION = 0.40f
private const val STACK_PEEK_DP = 8f
private const val STACK_GAP_DP = 8f
private const val DEFAULT_CARD_HEIGHT_DP = 64f

/**
 * Renders the Sonner-style toast stack managed by [state] in a non-modal [Overlay].
 *
 * Place once per screen. Up to [ToasterState.maxVisible] (default 3) toasts are shown as a stack
 * with the newest in front and older toasts scaled (`0.95`, `0.90`) and peeking 8 dp behind.
 * Touching or dragging the stack fans all visible toasts out and pauses auto-dismiss timers until
 * released. Swiping down (or up when [position] is [ToastPosition.Top]) or sideways dismisses a
 * toast with velocity. Touches outside the toast cards pass through to the screen below, toasts
 * never steal focus, and TalkBack announces them politely.
 */
@Ui
public fun Toaster(
    @Once state: ToasterState,
    @Once position: ToastPosition = ToastPosition.Bottom,
    @Once modifier: Modifier = Modifier,
) {
    if (state.timeoutScaler == null) {
        state.timeoutScaler = timeoutScaler()
    }

    // Track per-toast touched states and measured heights so fan-out offsets match real card sizes.
    var touchedIds by signal<Set<Long>>(emptySet())
    var cardHeights by signal<Map<Long, Int>>(emptyMap())
    val expanded by { touchedIds.isNotEmpty() }

    renderEffect({ expanded }) { isExpanded, _ ->
        state.setPaused(isExpanded)
    }
    onCleanup {
        state.setPaused(false)
    }

    val alignment =
        if (position == ToastPosition.Bottom) Alignment.BottomCenter else Alignment.TopCenter

    Overlay(
        open = state.toasts.isNotEmpty(),
        onDismissRequest = {},
        properties = ToastOverlayProperties,
        placement = OverlayPlacement.Window,
    ) {
        val overlay = LocalOverlay.current
        Box(
            Modifier.fillMaxSize()
                .safeDrawingPadding()
                .wrapContentSize(alignment)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .then(modifier)
        ) {
            // Render back-to-front so the newest toast (index 0) is drawn last (on top) and
            // hit-tested first.
            val backToFront by { state.visibleToasts.asReversed() }
            For(backToFront, key = { it.id }) { entry ->
                ToastCard(
                    entry = entry,
                    state = state,
                    position = position,
                    expanded = expanded,
                    overlayProgress = { overlay?.progress?.value ?: 1f },
                    cardHeights = { cardHeights },
                    onHeightMeasured = { h ->
                        if (cardHeights[entry.id] != h) {
                            cardHeights = cardHeights + (entry.id to h)
                        }
                    },
                    onHeightDisposed = {
                        if (entry.id in cardHeights) {
                            cardHeights = cardHeights - entry.id
                        }
                    },
                    onTouchedChanged = { touched ->
                        val next = if (touched) touchedIds + entry.id else touchedIds - entry.id
                        if (next != touchedIds) touchedIds = next
                    },
                )
            }
        }
    }
}

@Ui
private fun ToastCard(
    entry: ToastEntry,
    @Once state: ToasterState,
    @Once position: ToastPosition,
    expanded: Boolean,
    @Once overlayProgress: () -> Float,
    @Once cardHeights: () -> Map<Long, Int>,
    @Once onHeightMeasured: (Int) -> Unit,
    @Once onHeightDisposed: () -> Unit,
    @Once onTouchedChanged: (Boolean) -> Unit,
) {
    // Keyed by entry.id in For, so the ToastEntry instance is stable for this card's lifetime.
    val item = untrack { entry }
    val density = displayDensity()
    val cardInteraction = Interaction()
    val actionInteraction = Interaction()

    var cardWidth by signal(0)
    var cardHeight by signal(0)

    val enterAnim = Animatable(0f)
    enterAnim.animateTo(1f, LensMotion.snappy)

    val dragX = Animatable(0f)
    val dragY = Animatable(0f)

    // Stack index: 0 = newest (front), 1 = second, 2 = third.
    val depth by {
        val idx = state.visibleToasts.indexOfFirst { it.id == item.id }
        if (idx < 0) 0 else idx
    }

    val isTouched by {
        cardInteraction.has(Interaction.PRESSED) ||
            cardInteraction.has(Interaction.DRAGGED) ||
            cardInteraction.has(Interaction.HOVERED) ||
            actionInteraction.has(Interaction.PRESSED) ||
            actionInteraction.has(Interaction.HOVERED)
    }
    renderEffect({ isTouched }) { touched, _ -> onTouchedChanged(touched) }
    onCleanup {
        onTouchedChanged(false)
        onHeightDisposed()
    }

    val expandProgress by animateFloat(LensMotion.snappy) { if (expanded) 1f else 0f }
    val contentAlpha by animateFloat(LensMotion.snappy) { if (depth == 0 || expanded) 1f else 0f }
    val targetScale by
        animateFloat(LensMotion.snappy) {
            val collapsed = (1f - depth * 0.05f).coerceAtLeast(0.85f)
            collapsed + (1f - collapsed) * expandProgress
        }

    // Bottom stack peeks and fans upward (negative Y); top stack peeks and fans downward (positive
    // Y).
    val stackSign = if (position == ToastPosition.Bottom) -1f else 1f
    // Dismiss swipe is downward at Bottom, upward at Top.
    val dismissSign = -stackSign

    val targetStackY by
        animateFloat(LensMotion.snappy) {
            val visible = state.visibleToasts
            val idx = visible.indexOfFirst { it.id == item.id }.coerceAtLeast(0)
            val collapsedY = stackSign * idx * STACK_PEEK_DP * density
            val heights = cardHeights()
            var fanDistance = 0f
            val defaultH = DEFAULT_CARD_HEIGHT_DP * density
            for (i in 0 until idx) {
                val h = heights[visible[i].id]?.toFloat() ?: defaultH
                fanDistance += h + STACK_GAP_DP * density
            }
            val expandedY = stackSign * fanDistance
            collapsedY + (expandedY - collapsedY) * expandProgress
        }

    val horizontalDragState = DraggableState { delta ->
        dragX.snapTo(dragX.value + delta)
    }
    val verticalDragState = DraggableState { delta ->
        val next = dragY.value + delta
        // Follow 1:1 in the dismiss direction; rubber-band gently in the opposite direction.
        val resisted =
            if (next * dismissSign < 0f) {
                dragY.value + delta * 0.25f
            } else {
                next
            }
        dragY.snapTo(resisted)
    }

    val shape = ContinuousCornerShape(LensRadius.xl)

    Box(
        Modifier.widthIn(max = 360.dp)
            .fillMaxWidth()
            .consumeTouches()
            .onSizeChanged { w, h ->
                cardWidth = w
                cardHeight = h
                if (h > 0) onHeightMeasured(h)
            }
            .interaction(cardInteraction)
            .clickable {}
            .semantics { role = LNode.ROLE_NONE }
            .draggable(
                state = horizontalDragState,
                orientation = Orientation.Horizontal,
                interaction = cardInteraction,
                onDragStopped = { velocity ->
                    val w = cardWidth.toFloat().coerceAtLeast(240f * density)
                    val offset = dragX.value
                    val pastDistance = abs(offset) > w * SWIPE_HORIZONTAL_FRACTION
                    val pastVelocity =
                        abs(velocity) > SWIPE_VELOCITY_THRESHOLD &&
                            (offset == 0f || offset * velocity >= 0f)
                    if (pastDistance || pastVelocity) {
                        state.dismiss(item.id)
                    } else {
                        dragX.animateTo(0f, LensMotion.snappy)
                    }
                },
            )
            .draggable(
                state = verticalDragState,
                orientation = Orientation.Vertical,
                interaction = cardInteraction,
                onDragStopped = { velocity ->
                    val h = cardHeight.toFloat().coerceAtLeast(DEFAULT_CARD_HEIGHT_DP * density)
                    val directedOffset = dragY.value * dismissSign
                    val directedVelocity = velocity * dismissSign
                    val pastDistance = directedOffset > h * SWIPE_VERTICAL_FRACTION
                    val pastVelocity = directedVelocity > SWIPE_VELOCITY_THRESHOLD
                    if (pastDistance || pastVelocity) {
                        state.dismiss(item.id)
                    } else {
                        dragY.animateTo(0f, LensMotion.snappy)
                    }
                },
            )
            .graphicsLayer {
                val enter = enterAnim.value.coerceIn(0f, 1f)
                val ov = overlayProgress().coerceIn(0f, 1f)
                val dx = dragX.value
                val dy = dragY.value
                val w = cardWidth.toFloat().coerceAtLeast(240f * density)
                val h = cardHeight.toFloat().coerceAtLeast(DEFAULT_CARD_HEIGHT_DP * density)
                val swipeFade =
                    maxOf(
                            abs(dx) / w,
                            (dy * dismissSign).coerceAtLeast(0f) / h,
                        )
                        .coerceIn(0f, 1f)

                scale = targetScale
                translationX = dx
                translationY = targetStackY + dy + (dismissSign * (1f - enter) * 24f * density)
                alpha = (enter * ov * (1f - swipeFade * 0.85f)).coerceIn(0f, 1f)
            }
            .glass({ if (Lens.colors.dark) LensGlass.PanelDark else LensGlass.Panel }, shape)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Row(
            Modifier.fillMaxWidth().graphicsLayer { alpha = contentAlpha },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when {
                item.variant == ToastVariant.Success ->
                    Icon(
                        Symbols.Rounded.CheckCircle,
                        size = 20.dp,
                        tint = Lens.colors.green,
                        style = SymbolStyle.Filled,
                    )
                item.variant == ToastVariant.Error ->
                    Icon(
                        Symbols.Rounded.Error,
                        size = 20.dp,
                        tint = Lens.colors.red,
                        style = SymbolStyle.Filled,
                    )
                item.variant == ToastVariant.Loading ->
                    ActivityIndicator(
                        size = 18.dp,
                        color = Lens.colors.secondaryLabel,
                    )
            }
            Column(
                Modifier.weight(1f).semantics(mergeDescendants = true) {
                    liveRegion = LiveRegion.Polite
                }
            ) {
                LocalContentColor(derived { Lens.colors.label }) {
                    Text(
                        item.message,
                        style = Lens.typography.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
                if (item.description != null) {
                    LocalContentColor(derived { Lens.colors.secondaryLabel }) {
                        Text(
                            item.description ?: "",
                            style = Lens.typography.footnote,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }
            if (item.action != null) {
                Button(
                    onClick = {
                        item.action?.onClick?.invoke()
                        state.dismiss(item.id)
                    },
                    variant = ButtonVariant.Default,
                    size = ButtonSize.Sm,
                    interaction = actionInteraction,
                ) {
                    Text(item.action?.label ?: "")
                }
            }
        }
    }
}
