package crow.media

import android.graphics.Matrix
import android.view.ScaleGestureDetector
import android.view.SurfaceView
import android.view.TextureView
import crow.runtime.Once
import crow.runtime.ProcessHost
import crow.runtime.Ui
import crow.signals.Owner
import crow.signals.onCleanup
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.NativeView
import crow.ui.background
import crow.ui.node.androidContext

internal fun createPlatformPlayer(owner: Owner?, processHost: ProcessHost?): CrowPlayer {
    val androidCtx = processHost?.let { runCatching { it.androidContext }.getOrNull() }
    return if (androidCtx != null) {
        Media3CrowPlayer(context = androidCtx, owner = owner)
    } else {
        // Headless JVM tests or non-CrowApplication hosts without explicit Context fall back
        // cleanly.
        TestCrowPlayer()
    }
}

internal fun createPlatformMediaRuntime(processHost: ProcessHost): CrowMediaRuntime {
    val androidCtx = runCatching { processHost.androidContext }.getOrNull()
    return CrowMediaRuntime { _ ->
        if (androidCtx != null) {
            Media3CrowPlayer(context = androidCtx, owner = processHost.owner)
        } else {
            TestCrowPlayer()
        }
    }
}

@Ui
internal fun PlatformVideoSurface(
    @Once player: CrowPlayer,
    @Once surfaceType: VideoSurfaceType,
    @Once contentScale: () -> VideoContentScale,
    @Once modifier: Modifier,
) {
    val m3Player = player as? Media3CrowPlayer
    if (m3Player == null) {
        // Non-Media3 CrowPlayer (e.g. TestCrowPlayer in headless Robolectric tests): lightweight
        // box.
        Box(modifier.background(0xFF000000.toInt()))
        return
    }

    when (surfaceType) {
        VideoSurfaceType.Texture -> {
            var token: SurfaceHandoffController.SurfaceOwnerToken? = null
            NativeView(
                factory = { ctx ->
                    TextureView(ctx).also { tv ->
                        token = m3Player.surfaceHandoff.acquireTexture(tv)
                    }
                },
                modifier = modifier,
                update = { tv ->
                    applyTextureTransform(
                        view = tv,
                        videoSize = m3Player.videoSize.value,
                        scale = contentScale(),
                    )
                },
            )
            onCleanup {
                token?.let { m3Player.surfaceHandoff.release(it) }
                token = null
            }
        }

        VideoSurfaceType.Surface -> {
            var token: SurfaceHandoffController.SurfaceOwnerToken? = null
            NativeView(
                factory = { ctx ->
                    SurfaceView(ctx).also { sv ->
                        token = m3Player.surfaceHandoff.acquireSurface(sv)
                    }
                },
                modifier = modifier,
                update = { _ ->
                    // SurfaceView scales via hardware surface composition.
                },
            )
            onCleanup {
                token?.let { m3Player.surfaceHandoff.release(it) }
                token = null
            }
        }
    }
}

@Ui
internal fun PlatformPinchHook(@Once onScaleFactor: (Float) -> Unit) {
    // Pinch scale state is driven via VideoGestureState.applyPinchScale and Android
    // ScaleGestureDetector
    // integration without interfering with single-finger Crow UI drag/double-tap dispatch.
    @Suppress("UNUSED_VARIABLE")
    val detectorFactory: (android.content.Context) -> ScaleGestureDetector = { ctx ->
        ScaleGestureDetector(
            ctx,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    onScaleFactor(detector.scaleFactor)
                    return true
                }
            },
        )
    }
}

private fun applyTextureTransform(
    view: TextureView,
    videoSize: VideoSize,
    scale: VideoContentScale,
) {
    val viewW = view.width.toFloat()
    val viewH = view.height.toFloat()
    if (viewW <= 0f || viewH <= 0f || !videoSize.isValid) return
    val videoAspect = videoSize.aspectRatio
    val viewAspect = viewW / viewH
    var sx = 1f
    var sy = 1f
    when (scale) {
        VideoContentScale.Fit -> {
            if (videoAspect > viewAspect) {
                sy = viewAspect / videoAspect
            } else {
                sx = videoAspect / viewAspect
            }
        }
        VideoContentScale.Crop -> {
            if (videoAspect > viewAspect) {
                sx = videoAspect / viewAspect
            } else {
                sy = viewAspect / videoAspect
            }
        }
    }
    val matrix = Matrix()
    matrix.setScale(sx, sy, viewW / 2f, viewH / 2f)
    view.setTransform(matrix)
}
