package crow.media

import crow.runtime.LocalAppHost
import crow.runtime.LocalBackLayer
import crow.runtime.Once
import crow.runtime.PipAction
import crow.runtime.PipConfig
import crow.runtime.PipRect
import crow.runtime.Ui
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.fillMaxSize
import crow.ui.onGloballyPositioned

/**
 * Renders decoded video frames from [player] using either a display-list composited surface
 * ([VideoSurfaceType.Texture], default — supports rounded clipping, glass overlays, and
 * zero-black-frame `sharedElement` flights) or a hardware overlay ([VideoSurfaceType.Surface],
 * explicit opt-in for Widevine L1 DRM / HDR10+ / 4K60 fullscreen) (MEDIA.md §3.3 & §3.6).
 *
 * When [enablePip] is `true` and an `AppHost` is present via [LocalAppHost], automatically tracks
 * the surface's live window bounds via [Modifier.onGloballyPositioned], combines them with
 * [CrowPlayer.videoSize] and play/pause/skip [PipAction]s, and registers a stack-aware [PipConfig]
 * with `WindowController.registerPipConfig` scoped to the current owner.
 *
 * @param player The [CrowPlayer] whose video frames are rendered.
 * @param modifier Layout, sizing, clipping, and `sharedElement` modifiers.
 * @param surfaceType Backing surface type ([VideoSurfaceType.Texture] or
 *   [VideoSurfaceType.Surface]).
 * @param contentScale Live scaling mode ([VideoContentScale.Fit] or [VideoContentScale.Crop]).
 * @param enablePip Whether this surface contributes a Picture-in-Picture configuration to
 *   `WindowController`.
 */
@Ui
public fun VideoSurface(
    @Once player: CrowPlayer,
    @Once modifier: Modifier = Modifier,
    @Once surfaceType: VideoSurfaceType = VideoSurfaceType.Texture,
    contentScale: VideoContentScale = VideoContentScale.Fit,
    @Once enablePip: Boolean = true,
) {
    val surfaceBounds = externalSignal<PipRect?>(null, Equality.Structural, Lane.Immediate)

    if (enablePip) {
        val host = LocalAppHost.current
        if (host != null) {
            val layer = LocalBackLayer.current?.order ?: 0L
            host.window.registerPipConfig(owner = currentOwner(), layer = layer) {
                val state = player.playbackState.value
                val playing = player.isPlaying.value
                val videoSize = player.videoSize.value
                val rect = surfaceBounds.value
                val hasMultiple = player.queue.value.size > 1
                val queueIndex = player.currentQueueIndex.value
                val queueLast = player.queue.value.lastIndex

                val actions = buildList {
                    if (hasMultiple) {
                        add(
                            PipAction(
                                id = "previous",
                                title = "Previous",
                                contentDescription = "Skip to previous",
                                iconName = "skip_previous",
                                enabled = queueIndex > 0,
                                onTrigger = { player.skipToPrevious() },
                            )
                        )
                    }
                    add(
                        PipAction(
                            id = if (playing) "pause" else "play",
                            title = if (playing) "Pause" else "Play",
                            contentDescription = if (playing) "Pause playback" else "Play",
                            iconName = if (playing) "pause" else "play",
                            enabled = state !is PlaybackState.Error,
                            onTrigger = { player.togglePlayPause() },
                        )
                    )
                    if (hasMultiple) {
                        add(
                            PipAction(
                                id = "next",
                                title = "Next",
                                contentDescription = "Skip to next",
                                iconName = "skip_next",
                                enabled = queueIndex in 0 until queueLast,
                                onTrigger = { player.skipToNext() },
                            )
                        )
                    }
                }

                val enabled =
                    playing || state is PlaybackState.Ready || state is PlaybackState.Buffering
                PipConfig(
                    enabled = enabled,
                    aspectRatioNumerator = if (videoSize.isValid) videoSize.width else 16,
                    aspectRatioDenominator = if (videoSize.isValid) videoSize.height else 9,
                    sourceRect = rect,
                    autoEnterEnabled = playing,
                    seamlessResizeEnabled = true,
                    actions = actions,
                )
            }
        }
    }

    Box(
        modifier =
            modifier.onGloballyPositioned { rootX, rootY, width, height ->
                val next =
                    if (width > 0 && height > 0) {
                        PipRect(rootX, rootY, rootX + width, rootY + height)
                    } else {
                        null
                    }
                if (surfaceBounds.peek() != next) {
                    surfaceBounds.value = next
                }
            }
    ) {
        PlatformVideoSurface(
            player = player,
            surfaceType = surfaceType,
            contentScale = { contentScale },
            modifier = Modifier.fillMaxSize(),
        )
    }
}
