package crow.media

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal
import crow.ui.Box
import crow.ui.DraggableState
import crow.ui.Modifier
import crow.ui.Orientation
import crow.ui.Row
import crow.ui.combinedClickable
import crow.ui.draggable
import crow.ui.fillMaxHeight
import crow.ui.fillMaxSize
import crow.ui.onSizeChanged
import crow.ui.weight
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Reactive state owned by [VideoGestures] (MEDIA.md §3.7).
 *
 * Exposes `Lane.Immediate` signals for scrubbing previews, magnetic chapter snapping, double-tap
 * seek feedback, vertical brightness/volume adjustments, and pinch-to-zoom [VideoContentScale]
 * toggling (`Fit` ↔ `Crop`).
 */
public class VideoGestureState(
    initialContentScale: VideoContentScale = VideoContentScale.Fit,
    initialBrightness: Float = 0.5f,
) {
    private val isScrubbingSignal = externalSignal(false, Equality.Structural, Lane.Immediate)
    private val scrubPreviewMsSignal = externalSignal(0L, Equality.Structural, Lane.Immediate)
    private val snappedChapterSignal =
        externalSignal<Chapter?>(null, Equality.Structural, Lane.Immediate)
    private val lastSeekDeltaMsSignal =
        externalSignal<Long?>(null, Equality.Structural, Lane.Immediate)
    private val brightnessSignal =
        externalSignal(initialBrightness.coerceIn(0f, 1f), Equality.Structural, Lane.Immediate)
    private val contentScaleSignal =
        externalSignal(initialContentScale, Equality.Structural, Lane.Immediate)

    /** `true` while a horizontal scrub gesture is in progress. */
    public val isScrubbing: Read<Boolean>
        get() = isScrubbingSignal

    /** Live preview timestamp in milliseconds during a horizontal scrub gesture. */
    public val scrubPreviewMs: Read<Long>
        get() = scrubPreviewMsSignal

    /** Chapter snapped to during horizontal scrubbing, or `null`. */
    public val snappedChapter: Read<Chapter?>
        get() = snappedChapterSignal

    /**
     * Most recent double-tap seek delta in milliseconds (e.g. `-10_000L` or `+10_000L`), or `null`.
     */
    public val lastSeekDeltaMs: Read<Long?>
        get() = lastSeekDeltaMsSignal

    /** Normalized screen brightness adjustment in `0f..1f` driven by vertical left-edge drag. */
    public val brightness: Read<Float>
        get() = brightnessSignal

    /** Active video content scale toggled by pinch-to-zoom (`Fit` ↔ `Crop`). */
    public val contentScale: Read<VideoContentScale>
        get() = contentScaleSignal

    internal fun beginScrub(startMs: Long) {
        scrubPreviewMsSignal.value = startMs.coerceAtLeast(0L)
        snappedChapterSignal.value = null
        isScrubbingSignal.value = true
    }

    internal fun updateScrub(previewMs: Long, snappedChapter: Chapter?) {
        scrubPreviewMsSignal.value = previewMs.coerceAtLeast(0L)
        snappedChapterSignal.value = snappedChapter
    }

    internal fun endScrub() {
        isScrubbingSignal.value = false
        snappedChapterSignal.value = null
    }

    internal fun recordDoubleTapSeek(deltaMs: Long) {
        lastSeekDeltaMsSignal.value = deltaMs
    }

    internal fun adjustBrightness(deltaFraction: Float) {
        brightnessSignal.value = (brightnessSignal.peek() + deltaFraction).coerceIn(0f, 1f)
    }

    /** Sets [brightness] explicitly in `0f..1f`. */
    public fun setBrightness(value: Float) {
        brightnessSignal.value = value.coerceIn(0f, 1f)
    }

    /**
     * Applies a pinch gesture [scaleFactor] with hysteresis (`>= 1.15f` switches to
     * [VideoContentScale.Crop]; `<= 0.85f` switches to [VideoContentScale.Fit]). Returns the
     * resulting [VideoContentScale].
     */
    public fun applyPinchScale(scaleFactor: Float): VideoContentScale {
        val next =
            when {
                scaleFactor >= PINCH_CROP_THRESHOLD -> VideoContentScale.Crop
                scaleFactor <= PINCH_FIT_THRESHOLD -> VideoContentScale.Fit
                else -> contentScaleSignal.peek()
            }
        contentScaleSignal.value = next
        return next
    }

    /**
     * Toggles [contentScale] directly between [VideoContentScale.Fit] and [VideoContentScale.Crop].
     */
    public fun toggleContentScale(): VideoContentScale {
        val next =
            when (contentScaleSignal.peek()) {
                VideoContentScale.Fit -> VideoContentScale.Crop
                VideoContentScale.Crop -> VideoContentScale.Fit
            }
        contentScaleSignal.value = next
        return next
    }

    private companion object {
        const val PINCH_CROP_THRESHOLD = 1.15f
        const val PINCH_FIT_THRESHOLD = 0.85f
    }
}

/**
 * Headless video gesture overlay supporting every standard mobile video player gesture (MEDIA.md
 * §3.7):
 * - **Horizontal drag scrub + chapter snap:** drags across the video surface scrub smoothly with
 *   magnetic snapping to nearby [CrowPlayer.chapters] and seek on release.
 * - **Double-tap left/right seek:** double-tapping the left half seeks backward by
 *   [onDoubleTapSeek] (default 10s); double-tapping the right half seeks forward by
 *   [onDoubleTapSeek]. Single taps invoke [onSingleTap] (defaulting to toggling
 *   [LocalPlayerControls] visibility).
 * - **Vertical edge drags:** vertical drag on the left half adjusts [VideoGestureState.brightness]
 *   (and invokes [onBrightnessChange]); vertical drag on the right half adjusts [CrowPlayer.volume]
 *   (and invokes [onVolumeChange]).
 * - **Pinch-to-zoom:** toggles [VideoContentScale.Fit] ↔ [VideoContentScale.Crop] via
 *   [VideoGestureState.applyPinchScale] (and syncs [LocalPlayerControls] + [onContentScaleChange]
 *   when [onPinchZoom] is `true`).
 *
 * @param player The [CrowPlayer] controlled by gestures.
 * @param modifier Layout modifier (defaults to [Modifier.fillMaxSize]).
 * @param state Optional externally owned [VideoGestureState] for inspecting scrub/seek/pinch state.
 * @param onDoubleTapSeek Seek increment for left/right double-taps (defaults to 10 seconds).
 * @param onPinchZoom Enables pinch-to-zoom `Fit` ↔ `Crop` state toggling.
 * @param snapToChapters Enables magnetic chapter snapping during horizontal scrub drags.
 * @param chapterSnapThresholdMs Magnetic snap window in milliseconds around chapter start markers.
 * @param scrubWindowMs Milliseconds of media scrubbed per full surface width (defaults to
 *   `90_000L`, clamped to `player.durationMs` when shorter).
 * @param onSingleTap Invoked on single tap (defaults to toggling `LocalPlayerControls`).
 * @param onVolumeChange Invoked when vertical right-side drag updates linear volume (`0f..1f`).
 * @param onBrightnessChange Invoked when vertical left-side drag updates normalized brightness
 *   (`0f..1f`).
 * @param onContentScaleChange Invoked when pinch-to-zoom toggles [VideoContentScale].
 */
@Ui
public fun VideoGestures(
    @Once player: CrowPlayer,
    @Once modifier: Modifier = Modifier.fillMaxSize(),
    @Once state: VideoGestureState = VideoGestureState(),
    @Once onDoubleTapSeek: Duration = 10.seconds,
    @Once onPinchZoom: Boolean = true,
    @Once snapToChapters: Boolean = true,
    @Once chapterSnapThresholdMs: Long = 2_000L,
    @Once scrubWindowMs: Long = 90_000L,
    @Once onSingleTap: (() -> Unit)? = null,
    @Once onVolumeChange: ((Float) -> Unit)? = null,
    @Once onBrightnessChange: ((Float) -> Unit)? = null,
    @Once onContentScaleChange: ((VideoContentScale) -> Unit)? = null,
) {
    val controls = LocalPlayerControls.current
    val seekStepMs = onDoubleTapSeek.inWholeMilliseconds.coerceAtLeast(1_000L)

    var surfaceWidthPx = 360
    var surfaceHeightPx = 200
    var scrubOriginMs = 0L
    var scrubAccumPx = 0f

    val horizontalScrubState = DraggableState { deltaPx ->
        scrubAccumPx += deltaPx
        val width = surfaceWidthPx.coerceAtLeast(1).toFloat()
        val duration = player.durationMs.peek()
        val effectiveWindow = if (duration > 0L) minOf(duration, scrubWindowMs) else scrubWindowMs
        val deltaMs = ((scrubAccumPx / width) * effectiveWindow.toFloat()).roundToLong()
        val rawTarget =
            if (duration > 0L) {
                (scrubOriginMs + deltaMs).coerceIn(0L, duration)
            } else {
                (scrubOriginMs + deltaMs).coerceAtLeast(0L)
            }
        val (snappedMs, chapter) =
            if (snapToChapters) {
                snapToChapter(rawTarget, player.chapters.peek(), chapterSnapThresholdMs)
            } else {
                rawTarget to null
            }
        state.updateScrub(snappedMs, chapter)
        controls?.updateScrub(snappedMs, snapToChapters = false)
    }

    val brightnessDragState = DraggableState { deltaY ->
        val height = surfaceHeightPx.coerceAtLeast(1).toFloat()
        // Dragging upward (negative deltaY) increases brightness.
        state.adjustBrightness(-deltaY / height)
        onBrightnessChange?.invoke(state.brightness.peek())
    }

    val volumeDragState = DraggableState { deltaY ->
        val height = surfaceHeightPx.coerceAtLeast(1).toFloat()
        // Dragging upward (negative deltaY) increases volume.
        val nextVolume = (player.volume.peek() - deltaY / height).coerceIn(0f, 1f)
        player.setVolume(nextVolume)
        onVolumeChange?.invoke(nextVolume)
    }

    val handleSingleTap: () -> Unit = {
        if (onSingleTap != null) {
            onSingleTap()
        } else {
            controls?.toggleControls()
        }
    }

    Box(
        modifier =
            modifier
                .onSizeChanged { w, h ->
                    if (w > 0) surfaceWidthPx = w
                    if (h > 0) surfaceHeightPx = h
                }
                .draggable(
                    state = horizontalScrubState,
                    orientation = Orientation.Horizontal,
                    onDragStarted = {
                        scrubOriginMs = player.positionMs.peek()
                        scrubAccumPx = 0f
                        state.beginScrub(scrubOriginMs)
                        controls?.beginScrub(scrubOriginMs)
                    },
                    onDragStopped = {
                        val target = state.scrubPreviewMs.peek()
                        state.endScrub()
                        controls?.commitScrub() ?: player.seekTo(target)
                    },
                )
    ) {
        if (onPinchZoom) {
            PlatformPinchHook(
                onScaleFactor = { factor ->
                    val next = state.applyPinchScale(factor)
                    controls?.setContentScale(next)
                    onContentScaleChange?.invoke(next)
                }
            )
        }
        Row(Modifier.fillMaxSize()) {
            // Left half: double-tap rewind + vertical brightness drag.
            Box(
                Modifier.weight(1f)
                    .fillMaxHeight()
                    .combinedClickable(
                        onClickLabel = "Toggle controls",
                        onDoubleClickLabel = "Seek backward",
                        onDoubleClick = {
                            player.seekBy(-seekStepMs)
                            state.recordDoubleTapSeek(-seekStepMs)
                        },
                        onClick = handleSingleTap,
                    )
                    .draggable(
                        state = brightnessDragState,
                        orientation = Orientation.Vertical,
                    )
            )
            // Right half: double-tap fast-forward + vertical volume drag.
            Box(
                Modifier.weight(1f)
                    .fillMaxHeight()
                    .combinedClickable(
                        onClickLabel = "Toggle controls",
                        onDoubleClickLabel = "Seek forward",
                        onDoubleClick = {
                            player.seekBy(seekStepMs)
                            state.recordDoubleTapSeek(seekStepMs)
                        },
                        onClick = handleSingleTap,
                    )
                    .draggable(
                        state = volumeDragState,
                        orientation = Orientation.Vertical,
                    )
            )
        }
    }
}
