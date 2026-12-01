package crow.media

import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.BackEvent
import crow.runtime.BackPreview
import crow.runtime.Once
import crow.runtime.OrientationLock
import crow.runtime.Ui
import crow.runtime.onBack
import crow.signals.onCleanup
import crow.ui.Box
import crow.ui.KeepScreenOn
import crow.ui.Modifier
import crow.ui.Overlay
import crow.ui.OverlayPlacement
import crow.ui.OverlayProperties
import crow.ui.ScreenOrientation
import crow.ui.SystemBars
import crow.ui.background
import crow.ui.consumeTouches
import crow.ui.fillMaxSize
import crow.ui.graphicsLayer
import crow.ui.sharedElement

/**
 * Single-Activity seamless fullscreen video overlay (MEDIA.md §3.4).
 *
 * Mounts in Crow's host [Overlay] layer without launching a second Android `Activity`, sharing the
 * exact same live [CrowPlayer] instance and handing off the surface with zero decoder restart:
 * - Coordinates `Modifier.sharedElement(sharedKey)` with the inline video card.
 * - Composes `KeepScreenOn { player.isPlaying.value }`, `ScreenOrientation { orientationLock }`,
 *   and `SystemBars(darkIcons = false, visible = controlsScope.isControlsVisible.value)`.
 * - Handles predictive back via `onBack(preview = ...)`: swiping back smoothly shrinks and
 *   translates the fullscreen surface toward inline playback, animating back to full scale on
 *   cancel or invoking [onDismiss] on commit.
 * - Automatically hides controls while `isInPictureInPicture` is `true`.
 *
 * @param sharedKey Shared-element key matching the inline `VideoSurface` container.
 * @param player Live [CrowPlayer] rendered in fullscreen.
 * @param onDismiss Invoked when the user exits fullscreen (back press, predictive back commit,
 *   Escape key, or fullscreen toggle button).
 * @param open Controls overlay visibility (defaults to `true` so callers can either write `if
 *   (fullscreen) FullscreenVideoOverlay(...)` or `FullscreenVideoOverlay(open = fullscreen, ...)`).
 * @param surfaceType Backing surface type ([VideoSurfaceType.Texture] or
 *   [VideoSurfaceType.Surface]).
 * @param orientationLock Desired fullscreen orientation lock (defaults to
 *   [OrientationLock.Landscape]).
 * @param gestureState Optional [VideoGestureState] shared with gestures and pinch-to-zoom.
 * @param subtitleStyle Visual styling for [SubtitleOverlay].
 * @param controls Optional custom unstyled controls slot receiving [PlayerControlsScope].
 */
@Ui
public fun FullscreenVideoOverlay(
    @Once sharedKey: Any,
    @Once player: CrowPlayer,
    @Once onDismiss: () -> Unit,
    open: Boolean = true,
    @Once surfaceType: VideoSurfaceType = VideoSurfaceType.Texture,
    @Once orientationLock: OrientationLock = OrientationLock.Landscape,
    @Once gestureState: VideoGestureState = VideoGestureState(),
    @Once subtitleStyle: SubtitleStyle = SubtitleStyle(),
    @Once controls: (@Ui PlayerControlsScope.() -> Unit)? = null,
) {
    Overlay(
        open = open,
        onDismissRequest = onDismiss,
        properties =
            OverlayProperties(
                modal = true,
                // Fullscreen registers its own predictive onBack(preview = ...) handler inside the
                // overlay layer.
                dismissOnBack = false,
                dismissOnOutsideTap = false,
                consumeOutsideTaps = true,
                dismissOnEscape = true,
                paneTitle = "Fullscreen video player",
            ),
        placement = OverlayPlacement.Window,
        scrim = null,
    ) {
        val controlsScope =
            rememberPlayerControlsScope(
                player = player,
                onToggleFullscreen = onDismiss,
                initialControlsVisible = true,
                initialContentScale = gestureState.contentScale.peek(),
                isFullscreen = true,
            )

        val backProgress = Animatable(0f, threshold = 0.002f)
        onCleanup { backProgress.snapTo(0f) }

        KeepScreenOn { player.isPlaying.value }
        ScreenOrientation { orientationLock }
        SystemBars(darkIcons = false, visible = controlsScope.isControlsVisible.value)

        onBack(
            enabled = { true },
            preview = {
                object : BackPreview {
                    override fun progress(event: BackEvent) {
                        backProgress.snapTo(event.progress.coerceIn(0f, 1f))
                    }

                    override fun cancel() {
                        backProgress.animateTo(0f, Spring.Snappy)
                    }

                    override fun commit() {
                        backProgress.snapTo(1f)
                    }
                }
            },
        ) {
            onDismiss()
        }

        // Backdrop scrim fades smoothly during predictive back gesture.
        Box(
            Modifier.fillMaxSize().consumeTouches().background(0xFF000000.toInt()).graphicsLayer {
                alpha = (1f - backProgress.value * 0.55f).coerceIn(0f, 1f)
            }
        )

        // Fullscreen video surface + gestures + subtitles + controls morph smoothly on predictive
        // back.
        Box(
            Modifier.fillMaxSize().sharedElement(sharedKey).graphicsLayer {
                val p = backProgress.value.coerceIn(0f, 1f)
                val s = 1f - p * 0.2f
                scaleX = s
                scaleY = s
                translationY = p * 56f
            }
        ) {
            VideoSurface(
                player = player,
                surfaceType = surfaceType,
                contentScale = controlsScope.contentScale.value,
                enablePip = true,
                modifier = Modifier.fillMaxSize(),
            )
            VideoGestures(
                player = player,
                state = gestureState,
                onSingleTap = { controlsScope.toggleControls() },
                onContentScaleChange = { scale -> controlsScope.setContentScale(scale) },
                modifier = Modifier.fillMaxSize(),
            )
            SubtitleOverlay(
                player = player,
                style = subtitleStyle,
                modifier = Modifier.fillMaxSize(),
            )
            PlayerControlsOverlay(
                player = player,
                scope = controlsScope,
            ) {
                if (controls != null) {
                    controls()
                }
            }
        }
    }
}
