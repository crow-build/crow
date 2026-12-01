package crow.media

import crow.runtime.LocalAppHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.externalSignal

/**
 * Headless reactive state & command controller shared by player controls overlays, scrubbers, and
 * transport buttons (MEDIA.md §3.1 & §3.6).
 *
 * Design system modules (Material 3, Lens Liquid Glass, or custom app chrome) bind to these
 * `Lane.Immediate` signals without re-implementing scrubbing math, chapter snapping, or
 * Picture-in-Picture auto-hide.
 */
public class PlayerControlsScope(
    /** The underlying [CrowPlayer] controlled by this scope. */
    public val player: CrowPlayer,
    private val inPipRead: Read<Boolean>,
    private val onToggleFullscreen: () -> Unit = {},
    private val onEnterPip: () -> Boolean = { false },
    initialControlsVisible: Boolean = true,
    initialContentScale: VideoContentScale = VideoContentScale.Fit,
    isFullscreenInitial: Boolean = false,
) {
    private val controlsVisibleSignal =
        externalSignal(initialControlsVisible, Equality.Structural, Lane.Immediate)
    private val scrubbingSignal = externalSignal(false, Equality.Structural, Lane.Immediate)
    private val scrubPositionMsSignal = externalSignal(0L, Equality.Structural, Lane.Immediate)
    private val snappedChapterSignal =
        externalSignal<Chapter?>(null, Equality.Structural, Lane.Immediate)
    private val contentScaleSignal =
        externalSignal(initialContentScale, Equality.Structural, Lane.Immediate)
    private val fullscreenSignal =
        externalSignal(isFullscreenInitial, Equality.Structural, Lane.Immediate)

    /** `true` while the host window is in Picture-in-Picture mode. */
    public val isInPictureInPicture: Read<Boolean>
        get() = inPipRead

    /**
     * `true` while player controls should be shown. Automatically resolves to `false` whenever
     * [isInPictureInPicture] is `true` so PiP windows stay chrome-free (MEDIA.md §3.6).
     */
    public val isControlsVisible: Read<Boolean> = derived {
        controlsVisibleSignal.value && !inPipRead.value
    }

    /** `true` while the user is actively dragging the scrubber or gesture-scrubbing. */
    public val isScrubbing: Read<Boolean>
        get() = scrubbingSignal

    /** Current preview timestamp in milliseconds while [isScrubbing] is `true`. */
    public val scrubPositionMs: Read<Long>
        get() = scrubPositionMsSignal

    /** Chapter snapped to during an active scrub, or `null`. */
    public val snappedChapter: Read<Chapter?>
        get() = snappedChapterSignal

    /**
     * Timestamp to display in transport labels (`scrubPositionMs` while scrubbing, else
     * `player.positionMs`).
     */
    public val displayPositionMs: Read<Long> = derived {
        if (scrubbingSignal.value) scrubPositionMsSignal.value else player.positionMs.value
    }

    /** Normalized playback/scrub progress in `0f..1f`. */
    public val progressFraction: Read<Float> = derived {
        val dur = player.durationMs.value
        if (dur <= 0L) 0f else (displayPositionMs.value.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
    }

    /** Normalized buffered progress in `0f..1f`. */
    public val bufferedFraction: Read<Float> = derived {
        val dur = player.durationMs.value
        if (dur <= 0L) 0f
        else (player.bufferedPositionMs.value.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
    }

    /** Active video scaling mode ([VideoContentScale.Fit] or [VideoContentScale.Crop]). */
    public val contentScale: Read<VideoContentScale>
        get() = contentScaleSignal

    /** Whether this controls scope is currently hosted in fullscreen mode. */
    public val isFullscreen: Read<Boolean>
        get() = fullscreenSignal

    /** Chapter covering [displayPositionMs], or `null` if none. */
    public val activeChapter: Read<Chapter?> = derived {
        val pos = displayPositionMs.value
        player.chapters.value.firstOrNull { pos >= it.startMs && pos < it.endMs }
    }

    /** Shows transport controls (still suppressed while in PiP). */
    public fun showControls() {
        controlsVisibleSignal.value = true
    }

    /** Hides transport controls. */
    public fun hideControls() {
        controlsVisibleSignal.value = false
    }

    /** Toggles transport control visibility. */
    public fun toggleControls() {
        controlsVisibleSignal.value = !controlsVisibleSignal.peek()
    }

    /** Begins an interactive scrub starting from [initialMs]. */
    public fun beginScrub(initialMs: Long = player.positionMs.peek()) {
        scrubPositionMsSignal.value = clampToDuration(initialMs)
        snappedChapterSignal.value = null
        scrubbingSignal.value = true
    }

    /**
     * Updates the in-flight scrub preview timestamp to [targetMs], optionally applying magnetic
     * chapter snapping via [snapToChapter].
     */
    public fun updateScrub(
        targetMs: Long,
        snapToChapters: Boolean = true,
        chapterSnapThresholdMs: Long = 2_000L,
    ) {
        val clamped = clampToDuration(targetMs)
        if (snapToChapters) {
            val (snappedMs, chapter) =
                snapToChapter(clamped, player.chapters.peek(), chapterSnapThresholdMs)
            scrubPositionMsSignal.value = snappedMs
            snappedChapterSignal.value = chapter
        } else {
            scrubPositionMsSignal.value = clamped
            snappedChapterSignal.value = null
        }
    }

    /** Commits the active scrub by seeking [player] to [scrubPositionMs]. */
    public fun commitScrub() {
        if (!scrubbingSignal.peek()) return
        val target = scrubPositionMsSignal.peek()
        scrubbingSignal.value = false
        snappedChapterSignal.value = null
        player.seekTo(target)
    }

    /** Cancels an active scrub without seeking [player]. */
    public fun cancelScrub() {
        scrubbingSignal.value = false
        snappedChapterSignal.value = null
    }

    /** Updates [contentScale] explicitly. */
    public fun setContentScale(scale: VideoContentScale) {
        contentScaleSignal.value = scale
    }

    /** Toggles [contentScale] between [VideoContentScale.Fit] and [VideoContentScale.Crop]. */
    public fun toggleContentScale() {
        contentScaleSignal.value =
            when (contentScaleSignal.peek()) {
                VideoContentScale.Fit -> VideoContentScale.Crop
                VideoContentScale.Crop -> VideoContentScale.Fit
            }
    }

    /** Updates whether fullscreen mode is active (synced by [FullscreenVideoOverlay]). */
    public fun setFullscreen(fullscreen: Boolean) {
        fullscreenSignal.value = fullscreen
    }

    /** Invokes the caller's fullscreen toggle callback. */
    public fun toggleFullscreen() {
        onToggleFullscreen()
    }

    /** Requests entering Picture-in-Picture mode via the active `WindowController`. */
    public fun enterPictureInPicture(): Boolean = onEnterPip()

    private fun clampToDuration(ms: Long): Long {
        val dur = player.durationMs.peek()
        return if (dur > 0L) ms.coerceIn(0L, dur) else ms.coerceAtLeast(0L)
    }
}

private val AlwaysFalsePip: Read<Boolean> =
    object : Read<Boolean> {
        override val value: Boolean
            get() = false

        override fun peek(): Boolean = false
    }

/** Ambient [PlayerControlsScope] provided by [PlayerControlsOverlay]. */
public val LocalPlayerControls: Context<PlayerControlsScope?> = contextOf(null)

/** Creates a [PlayerControlsScope] wired to [LocalAppHost]'s Picture-in-Picture state. */
@Ui
public fun rememberPlayerControlsScope(
    @Once player: CrowPlayer,
    @Once onToggleFullscreen: () -> Unit = {},
    @Once initialControlsVisible: Boolean = true,
    @Once initialContentScale: VideoContentScale = VideoContentScale.Fit,
    @Once isFullscreen: Boolean = false,
): PlayerControlsScope {
    val host = LocalAppHost.current
    return PlayerControlsScope(
        player = player,
        inPipRead = host?.isInPictureInPicture ?: AlwaysFalsePip,
        onToggleFullscreen = onToggleFullscreen,
        onEnterPip = { host?.window?.enterPictureInPicture() ?: false },
        initialControlsVisible = initialControlsVisible,
        initialContentScale = initialContentScale,
        isFullscreenInitial = isFullscreen,
    )
}

/**
 * Headless transport-controls container that provides [LocalPlayerControls] and automatically hides
 * [content] whenever `LocalAppHost.current?.isInPictureInPicture?.value` is `true` or
 * [PlayerControlsScope.isControlsVisible] is `false` (MEDIA.md §3.1 & §3.6).
 */
@Ui
public fun PlayerControlsOverlay(
    @Once player: CrowPlayer,
    @Once scope: PlayerControlsScope? = null,
    @Once onToggleFullscreen: () -> Unit = {},
    @Once initialVisible: Boolean = true,
    @Once content: @Ui PlayerControlsScope.() -> Unit,
) {
    val activeScope =
        scope
            ?: rememberPlayerControlsScope(
                player = player,
                onToggleFullscreen = onToggleFullscreen,
                initialControlsVisible = initialVisible,
            )
    LocalPlayerControls(activeScope) {
        if (activeScope.isControlsVisible.value) {
            activeScope.content()
        }
    }
}
