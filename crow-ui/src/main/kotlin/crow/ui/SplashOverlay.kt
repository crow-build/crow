package crow.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.util.TypedValue
import crow.motion.Motion
import crow.motion.Spring
import crow.motion.SpringMotion
import crow.runtime.AppHost
import crow.runtime.SystemBarStyle
import crow.signals.detachedRoot
import crow.signals.renderEffect
import crow.ui.node.CORNERS
import crow.ui.node.CrowView
import crow.ui.node.InternalUiTestApi
import crow.ui.node.LNode
import crow.ui.node.layerDx
import crow.ui.node.layerDy
import kotlin.math.min
import kotlin.math.pow
import kotlin.time.Duration.Companion.milliseconds

/**
 * Theme attributes resolved from `Crow.Theme` (`crowSplashBackground`, `crowSplashIcon`,
 * `crowSplashIconBackground`; SPLASH.md §1). `null` when the active theme defines no Crow splash.
 */
internal data class SplashThemeConfig(
    val backgroundColor: Int,
    val iconResId: Int,
    val iconBackgroundColor: Int?,
)

/**
 * Reads Crow's splash theme attributes from [context]'s current theme. Returns `null` when the
 * active theme does not define `crowSplashBackground` (for example, a custom `android.theme`
 * without Crow splash attributes or an app that did not configure `android.splash`).
 */
internal fun readSplashThemeConfig(context: Context): SplashThemeConfig? {
    val theme = context.theme ?: return null
    val tv = TypedValue()
    if (!theme.resolveAttribute(R.attr.crowSplashBackground, tv, true)) return null
    val bgColor = resolveThemeColor(context, tv) ?: return null
    val iconResId =
        if (theme.resolveAttribute(R.attr.crowSplashIcon, tv, true) && tv.resourceId != 0) {
            tv.resourceId
        } else {
            0
        }
    val iconBgColor =
        if (theme.resolveAttribute(R.attr.crowSplashIconBackground, tv, true)) {
            resolveThemeColor(context, tv)
        } else {
            null
        }
    return SplashThemeConfig(
        backgroundColor = bgColor,
        iconResId = iconResId,
        iconBackgroundColor = iconBgColor,
    )
}

private fun resolveThemeColor(context: Context, tv: TypedValue): Int? =
    when {
        tv.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT -> tv.data
        tv.resourceId != 0 -> runCatching { context.getColor(tv.resourceId) }.getOrNull()
        else -> null
    }

/**
 * WCAG 2.1 contrast check matching `CrowThemeResources.isLightBackground`: returns `true` when dark
 * system-bar icons have higher contrast against [argb] than light icons.
 */
internal fun isLightBackgroundColor(argb: Int): Boolean {
    val r = srgbToLinear(((argb ushr 16) and 0xFF) / 255.0)
    val g = srgbToLinear(((argb ushr 8) and 0xFF) / 255.0)
    val b = srgbToLinear((argb and 0xFF) / 255.0)
    val y = 0.2126 * r + 0.7152 * g + 0.0722 * b
    return (y + 0.05) / 0.05 > 1.05 / (y + 0.05)
}

private fun srgbToLinear(c: Double): Double =
    if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

/** Runtime parameters driving one [SplashOverlayController] instance on a [CrowView]. */
internal data class SplashOverlayConfig(
    val backgroundColor: Int,
    val icon: Drawable? = null,
    val iconBackgroundColor: Int? = null,
    /**
     * Where the platform splash shows the icon, in the host's pixels: Android 12+'s
     * `SplashScreenView.iconView`, which is the visible icon (192 dp without an icon background,
     * 160 dp with one, on AOSP API 37 and MIUI API 33 alike), not the larger canvas it is cut from.
     */
    val iconVisiblePx: Rect? = null,
    val onFirstFrameDrawn: (() -> Unit)? = null,
)

/** Lifecycle phase of Crow's launch splash overlay (`SPLASH.md` §3). */
internal enum class SplashPhase {
    /** API 31+ first frame painted underneath `SplashScreenView` before removing it. */
    Handover,

    /** At least one `SplashHold` is active: frozen at `t = 0`, input/back/TalkBack blocked. */
    Held,

    /** Exit animation running (`t = 0..1`); touches pass through, system bars stay until done. */
    Exiting,

    /** Exit completed and all resources/subscriptions released. */
    Finished,
}

/** Chosen exit animation mode locked in when the exit begins. */
internal enum class SplashExitMode {
    None,
    SolidColorFade,
    DefaultSpring,
    SharedElementFlight,
    ReducedMotionCrossfade,
}

/**
 * Crow's launch splash overlay and exit controller attached directly to a [CrowView] (`SPLASH.md`
 * §§3 & 5).
 *
 * Shared identically by Android (`CrowActivity`) and headless JVM tests (`crow-ui-test`):
 * - Paints directly in [CrowView.onDraw] above the root tree with zero per-frame allocations.
 * - Drives exit motion via [SpringMotion] + [Motion.clock] without allocating signals or flushing
 *   the reactive graph per frame.
 * - Registers `SystemBars(darkIcons = …)` from the splash background's luminance while active and
 *   releases it as the exit ends.
 * - Blocks touches, back presses, key events, and TalkBack focus while held; lets touches pass
 *   through the moment the exit begins.
 * - Finishes immediately on configuration change or host resize mid-exit.
 */
internal class SplashOverlayController(
    private val host: CrowView,
    private val env: UiEnv,
    private val appHost: AppHost?,
    private val config: SplashOverlayConfig,
    startInHandover: Boolean,
) {
    var phase: SplashPhase = SplashPhase.Handover
        private set

    var exitMode: SplashExitMode = SplashExitMode.None
        private set

    private var exitAnimationStarted: Boolean = false
    private var firstFrameDrawn: Boolean = false
    private var frameRequested: Boolean = false
    private var progress: Float = 0f

    // Pre-allocated zero-allocation hot-path drawing and spring scratch state.
    private val springMotion = SpringMotion()
    private val bgPaint = Paint().apply { style = Paint.Style.FILL }
    private val iconBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val clipPath = Path()
    private val startCanvasRect = FloatArray(4)
    private val startCircleRect = FloatArray(4)

    /** The visible icon's start rect (x, y, w, h) as last computed: for tests. */
    internal val startCircle: FloatArray
        get() = startCircleRect.copyOf()

    private val startRadii = FloatArray(CORNERS)
    private val endRect = FloatArray(4)
    private val endInsets = FloatArray(2)
    private val endRadii = FloatArray(CORNERS)
    private val lastValidEndRect = FloatArray(4)
    private val currentRect = FloatArray(4)
    private val currentRadii = FloatArray(CORNERS)
    private val posScratch = IntArray(2)
    private val onFrameCallback: (Long) -> Unit = ::onAnimationFrame

    private var targetNode: LNode? = null
    private var savedTargetAlpha: Float = 1f
    private var unregisterSystemBars: (() -> Unit)? = null
    private var holdObserverDispose: (() -> Unit)? = null
    private var blockingInput: Boolean = false

    val isBlockingInput: Boolean
        get() = blockingInput

    val isAnimating: Boolean
        get() = phase == SplashPhase.Exiting && (frameRequested || !exitAnimationStarted)

    init {
        // Register SystemBars at top priority so bars match the splash background's luminance
        // until the exit finishes and the first screen's own SystemBars takes over seamlessly.
        if (appHost != null) {
            val darkIcons = isLightBackgroundColor(config.backgroundColor)
            val style = SystemBarStyle(darkIcons = darkIcons, visible = true)
            unregisterSystemBars =
                appHost.window.registerSystemBars(
                    owner = null,
                    layer = SPLASH_SYSTEM_BARS_LAYER,
                    statusBar = { style },
                    navigationBar = { style },
                )
        }

        if (startInHandover) {
            phase = SplashPhase.Handover
            setBlockingInput(true)
        } else {
            val initiallyHeld = appHost?.window?.isSplashHeld?.peek() == true
            if (initiallyHeld) {
                phase = SplashPhase.Held
                setBlockingInput(true)
                observeSplashHold()
            } else {
                phase = SplashPhase.Exiting
                setBlockingInput(false)
            }
        }
    }

    /**
     * Called on API 31+ once the handover frame at `t = 0` has been drawn underneath
     * `SplashScreenView` and the platform view has been removed.
     */
    fun completeHandover() {
        if (phase != SplashPhase.Handover) return
        val held = appHost?.window?.isSplashHeld?.peek() == true
        if (held) {
            phase = SplashPhase.Held
            setBlockingInput(true)
            observeSplashHold()
        } else {
            phase = SplashPhase.Exiting
            setBlockingInput(false)
            beginExitAnimation()
        }
    }

    /** Configuration change mid-exit finishes the exit immediately (`SPLASH.md` §3). */
    fun onConfigurationChanged() {
        if (phase == SplashPhase.Exiting || phase == SplashPhase.Handover) {
            finishExit()
        }
    }

    /**
     * Host viewport resize mid-exit finishes the exit immediately so flights never use stale
     * coords.
     */
    fun onHostResized() {
        if (phase == SplashPhase.Exiting || phase == SplashPhase.Handover) {
            finishExit()
        }
    }

    /**
     * Finishes the splash immediately, restoring target visibility, system bars, and detaching all
     * hooks.
     */
    fun finishExit() {
        if (phase == SplashPhase.Finished) return
        phase = SplashPhase.Finished
        springMotion.snap(1f)
        progress = 1f
        frameRequested = false
        setBlockingInput(false)
        disposeHoldObserver()
        val target = targetNode
        if (target != null) {
            targetNode = null
            target.setLayerProperties(alpha = savedTargetAlpha)
            host.invalidateLayers()
        }
        unregisterSystemBars?.invoke()
        unregisterSystemBars = null
        host.detachSplashController(this)
        host.invalidateEffects()
    }

    /** Draws the current splash frame on top of [CrowView] with zero heap allocations. */
    fun draw(canvas: Canvas) {
        if (phase == SplashPhase.Finished) return

        val hostW = host.width.takeIf { it > 0 }?.toFloat() ?: env.widthPx.toFloat()
        val hostH = host.height.takeIf { it > 0 }?.toFloat() ?: env.heightPx.toFloat()
        if (hostW <= 0f || hostH <= 0f) return

        if (!firstFrameDrawn) {
            firstFrameDrawn = true
            config.onFirstFrameDrawn?.invoke()
            // Start the exit right after frame 0 paints at t = 0 so the UI tree has already been
            // measured & laid out (allowing Modifier.splashTarget() to report non-zero bounds).
            if (phase == SplashPhase.Exiting && !exitAnimationStarted) {
                beginExitAnimation()
                if (phase == SplashPhase.Finished) return
            }
        }

        val t = if (phase == SplashPhase.Exiting) progress else 0f
        if (t <= 0f || phase != SplashPhase.Exiting) {
            drawHeldFrame(canvas, hostW, hostH)
            return
        }

        when (exitMode) {
            SplashExitMode.SolidColorFade -> {
                drawBackground(canvas, hostW, hostH, (1f - t).coerceIn(0f, 1f))
            }
            SplashExitMode.ReducedMotionCrossfade -> {
                val alpha = (1f - t).coerceIn(0f, 1f)
                drawBackground(canvas, hostW, hostH, alpha)
                val icon = config.icon
                if (icon != null && alpha > 0f) {
                    val saved = canvas.save()
                    SharedTransitionDraw.clipRoundedRect(
                        canvas,
                        clipPath,
                        startCircleRect,
                        startRadii,
                    )
                    drawSplashIconInRect(canvas, icon, startCircleRect, alpha)
                    canvas.restoreToCount(saved)
                }
            }
            SplashExitMode.DefaultSpring -> {
                val bgAlpha = (1f - t * 1.15f).coerceIn(0f, 1f)
                val iconAlpha = (1f - t * 1.35f).coerceIn(0f, 1f)
                val iconScale = 1f + 0.15f * t
                drawBackground(canvas, hostW, hostH, bgAlpha)
                val icon = config.icon
                if (icon != null && iconAlpha > 0f) {
                    val w = startCircleRect[2] * iconScale
                    val h = startCircleRect[3] * iconScale
                    currentRect[0] = startCircleRect[0] + (startCircleRect[2] - w) * 0.5f
                    currentRect[1] = startCircleRect[1] + (startCircleRect[3] - h) * 0.5f
                    currentRect[2] = w
                    currentRect[3] = h
                    for (i in 0 until 8) currentRadii[i] = startRadii[i] * iconScale
                    val saved = canvas.save()
                    SharedTransitionDraw.clipRoundedRect(
                        canvas,
                        clipPath,
                        currentRect,
                        currentRadii,
                    )
                    drawSplashIconInRect(canvas, icon, currentRect, iconAlpha)
                    canvas.restoreToCount(saved)
                }
            }
            SplashExitMode.SharedElementFlight -> {
                val target = targetNode
                val icon = config.icon
                if (target == null || icon == null) {
                    drawBackground(canvas, hostW, hostH, (1f - t).coerceIn(0f, 1f))
                    return
                }
                SharedTransitionDraw.captureNodeGeometry(
                    target,
                    env,
                    posScratch,
                    endRect,
                    endInsets,
                    endRadii,
                )
                if (endRect[2] > 0f && endRect[3] > 0f) {
                    lastValidEndRect[0] = endRect[0]
                    lastValidEndRect[1] = endRect[1]
                    lastValidEndRect[2] = endRect[2]
                    lastValidEndRect[3] = endRect[3]
                } else {
                    endRect[0] = lastValidEndRect[0]
                    endRect[1] = lastValidEndRect[1]
                    endRect[2] = lastValidEndRect[2]
                    endRect[3] = lastValidEndRect[3]
                }
                val bgAlpha = (1f - t * 1.25f).coerceIn(0f, 1f)
                drawBackground(canvas, hostW, hostH, bgAlpha)
                SharedTransitionDraw.lerpRect(startCircleRect, endRect, t, currentRect)
                if (currentRect[2] <= 0f || currentRect[3] <= 0f) return
                SharedTransitionDraw.lerpRadii8(startRadii, endRadii, t, currentRadii)

                // True crossfade: source fades out (1 -> 0) while target fades in (0 -> 1) so
                // transparent logos never pop or double-stack.
                val crossfadeT = ((t - 0.1f) / 0.8f).coerceIn(0f, 1f)
                val sourceAlpha = 1f - crossfadeT
                val targetAlpha = crossfadeT

                val saved = canvas.save()
                SharedTransitionDraw.clipRoundedRect(canvas, clipPath, currentRect, currentRadii)
                if (sourceAlpha > 0f) {
                    drawSplashIconInRect(canvas, icon, currentRect, sourceAlpha)
                }
                if (targetAlpha > 0f && endRect[2] > 0f && endRect[3] > 0f) {
                    SharedTransitionDraw.drawNodeUniformCrop(
                        canvas = canvas,
                        node = target,
                        containerRect = currentRect,
                        surfaceW = endRect[2],
                        surfaceH = endRect[3],
                        insetX = endInsets[0],
                        insetY = endInsets[1],
                        alpha = targetAlpha,
                    )
                }
                canvas.restoreToCount(saved)
            }
            SplashExitMode.None -> drawHeldFrame(canvas, hostW, hostH)
        }
    }

    private fun drawHeldFrame(canvas: Canvas, hostW: Float, hostH: Float) {
        drawBackground(canvas, hostW, hostH, 1f)
        val icon = config.icon ?: return
        computeStartGeometry(hostW, hostH)
        val saved = canvas.save()
        SharedTransitionDraw.clipRoundedRect(canvas, clipPath, startCircleRect, startRadii)
        drawSplashIconInRect(canvas, icon, startCircleRect, 1f)
        canvas.restoreToCount(saved)
    }

    private fun drawBackground(canvas: Canvas, hostW: Float, hostH: Float, alpha: Float) {
        if (alpha <= 0f) return
        val baseAlpha = (config.backgroundColor ushr 24) and 0xFF
        val outAlpha = ((baseAlpha * alpha) + 0.5f).toInt().coerceIn(0, 255)
        if (outAlpha <= 0) return
        bgPaint.color = (config.backgroundColor and 0x00FFFFFF) or (outAlpha shl 24)
        canvas.drawRect(0f, 0f, hostW, hostH, bgPaint)
    }

    private fun drawSplashIconInRect(
        canvas: Canvas,
        icon: Drawable,
        rect: FloatArray,
        alpha: Float,
    ) {
        val clamped = alpha.coerceIn(0f, 1f)
        if (clamped <= 0f || rect[2] <= 0f || rect[3] <= 0f) return
        val alphaInt = (clamped * 255f + 0.5f).toInt().coerceIn(0, 255)
        val saved = canvas.save()
        if (alphaInt < 255) {
            canvas.saveLayerAlpha(rect[0], rect[1], rect[0] + rect[2], rect[1] + rect[3], alphaInt)
        }
        val iconBg = config.iconBackgroundColor
        if (iconBg != null) {
            iconBgPaint.color = iconBg
            canvas.drawRect(rect[0], rect[1], rect[0] + rect[2], rect[1] + rect[3], iconBgPaint)
        }
        // Visible circle is the central 2/3 of the padded icon canvas (inset by 1/6 on each side),
        // so the full icon canvas is scaled uniformly around rect's center.
        val s =
            maxOf(
                rect[2] / startCircleRect[2].coerceAtLeast(1f),
                rect[3] / startCircleRect[3].coerceAtLeast(1f),
            )
        val canvasW = startCanvasRect[2] * s
        val canvasH = startCanvasRect[3] * s
        val cx = rect[0] + rect[2] * 0.5f
        val cy = rect[1] + rect[3] * 0.5f
        val left = (cx - canvasW * 0.5f).toInt()
        val top = (cy - canvasH * 0.5f).toInt()
        val right = (cx + canvasW * 0.5f + 0.5f).toInt()
        val bottom = (cy + canvasH * 0.5f + 0.5f).toInt()
        icon.setBounds(left, top, right, bottom)
        icon.draw(canvas)
        canvas.restoreToCount(saved)
    }

    private fun computeStartGeometry(hostW: Float, hostH: Float) {
        val visible = config.iconVisiblePx
        if (visible != null && !visible.isEmpty) {
            // The visible icon is the canvas's middle two thirds: the canvas reaches a quarter of
            // the visible size past each side. Taking the view's bounds as the canvas drew the
            // icon at two thirds of the platform's size for the handover frame.
            val padX = visible.width() / 4f
            val padY = visible.height() / 4f
            startCanvasRect[0] = visible.left - padX
            startCanvasRect[1] = visible.top - padY
            startCanvasRect[2] = visible.width() + 2f * padX
            startCanvasRect[3] = visible.height() + 2f * padY
        } else {
            val canvasDp =
                if (config.iconBackgroundColor != null) {
                    ICON_CANVAS_DP_WITH_BACKGROUND
                } else {
                    ICON_CANVAS_DP_NO_BACKGROUND
                }
            val sizePx = canvasDp * env.density
            startCanvasRect[0] = (hostW - sizePx) * 0.5f
            startCanvasRect[1] = (hostH - sizePx) * 0.5f
            startCanvasRect[2] = sizePx
            startCanvasRect[3] = sizePx
        }
        // Visible circle = icon canvas inset by a sixth on each side (2/3 diameter).
        val insetX = startCanvasRect[2] / 6f
        val insetY = startCanvasRect[3] / 6f
        startCircleRect[0] = startCanvasRect[0] + insetX
        startCircleRect[1] = startCanvasRect[1] + insetY
        startCircleRect[2] = startCanvasRect[2] - 2f * insetX
        startCircleRect[3] = startCanvasRect[3] - 2f * insetY
        val radius = min(startCircleRect[2], startCircleRect[3]) * 0.5f
        for (i in 0 until 8) startRadii[i] = radius
    }

    private fun observeSplashHold() {
        val window = appHost?.window ?: return
        if (holdObserverDispose != null) return
        holdObserverDispose = detachedRoot { dispose ->
            renderEffect({ window.isSplashHeld.value }) { held, _ ->
                if (!held && phase == SplashPhase.Held) {
                    phase = SplashPhase.Exiting
                    setBlockingInput(false)
                    beginExitAnimation()
                }
            }
            dispose
        }
    }

    private fun disposeHoldObserver() {
        val dispose = holdObserverDispose ?: return
        holdObserverDispose = null
        dispose()
    }

    private fun beginExitAnimation() {
        if (exitAnimationStarted || phase == SplashPhase.Finished) return
        exitAnimationStarted = true
        disposeHoldObserver()

        val hostW = host.width.takeIf { it > 0 }?.toFloat() ?: env.widthPx.toFloat()
        val hostH = host.height.takeIf { it > 0 }?.toFloat() ?: env.heightPx.toFloat()
        val reducedMotion =
            (appHost?.config?.reducedMotion?.peek() == true) || Motion.timeScale <= 0f

        if (config.icon == null) {
            exitMode =
                if (reducedMotion) SplashExitMode.ReducedMotionCrossfade
                else SplashExitMode.SolidColorFade
        } else {
            computeStartGeometry(hostW, hostH)
            if (reducedMotion) {
                exitMode = SplashExitMode.ReducedMotionCrossfade
            } else {
                val chosen = pickSplashTarget()
                if (chosen != null) {
                    SharedTransitionDraw.captureNodeGeometry(
                        chosen,
                        env,
                        posScratch,
                        endRect,
                        endInsets,
                        endRadii,
                    )
                    if (endRect[2] > 0f && endRect[3] > 0f) {
                        exitMode = SplashExitMode.SharedElementFlight
                        targetNode = chosen
                        lastValidEndRect[0] = endRect[0]
                        lastValidEndRect[1] = endRect[1]
                        lastValidEndRect[2] = endRect[2]
                        lastValidEndRect[3] = endRect[3]
                        savedTargetAlpha = chosen.layerProperties()[0]
                        chosen.setLayerProperties(alpha = 0f)
                        host.invalidateLayers()
                    } else {
                        exitMode = SplashExitMode.DefaultSpring
                    }
                } else {
                    exitMode = SplashExitMode.DefaultSpring
                }
            }
        }

        val spring =
            when (exitMode) {
                SplashExitMode.ReducedMotionCrossfade -> REDUCED_MOTION_SPRING
                SplashExitMode.SolidColorFade -> SOLID_FADE_SPRING
                SplashExitMode.SharedElementFlight -> SHARED_ELEMENT_SPRING
                else -> DEFAULT_EXIT_SPRING
            }
        springMotion.snap(0f)
        progress = 0f
        springMotion.start(target = 1f, spring = spring, threshold = EXIT_SETTLE_THRESHOLD)
        val clock = Motion.clock
        if (clock == null) {
            finishExit()
        } else {
            requestAnimationFrame()
        }
    }

    private fun pickSplashTarget(): LNode? {
        val targets = env.splashTargets
        if (targets.isEmpty()) return null
        val hostW = host.width.takeIf { it > 0 } ?: env.widthPx
        val hostH = host.height.takeIf { it > 0 } ?: env.heightPx
        var best: LNode? = null
        var bestArea = 0f
        for (i in 0 until targets.size) {
            val node = targets[i]
            if (node.isHidden || node.isDormant || node.isUnplaced) continue
            if (node.measuredWidth <= 0 || node.measuredHeight <= 0) continue
            if (node.layerProperties()[0] <= 0.01f) continue
            node.positionInRoot(posScratch)
            var dx = 0
            var dy = 0
            var cur: LNode? = node
            while (cur != null) {
                dx += cur.layerDx
                dy += cur.layerDy
                cur = cur.parent
            }
            val l = (posScratch[0] + dx).coerceAtLeast(0)
            val t = (posScratch[1] + dy).coerceAtLeast(0)
            val r = (posScratch[0] + dx + node.measuredWidth).coerceAtMost(hostW)
            val b = (posScratch[1] + dy + node.measuredHeight).coerceAtMost(hostH)
            val area = if (r > l && b > t) (r - l).toFloat() * (b - t) else 0f
            if (area > bestArea) {
                bestArea = area
                best = node
            }
        }
        return best
    }

    private fun requestAnimationFrame() {
        if (frameRequested || phase != SplashPhase.Exiting) return
        val clock = Motion.clock
        if (clock == null) {
            finishExit()
            return
        }
        frameRequested = true
        clock.requestFrame(onFrameCallback)
    }

    private fun onAnimationFrame(frameTimeNanos: Long) {
        frameRequested = false
        if (phase != SplashPhase.Exiting) return
        val effectiveScale =
            if (exitMode == SplashExitMode.ReducedMotionCrossfade) 1f else Motion.timeScale
        val stillRunning = springMotion.sample(frameTimeNanos, effectiveScale)
        progress = springMotion.value.coerceIn(0f, 1f)
        val visuallyDone =
            exitMode == SplashExitMode.DefaultSpring && progress >= DEFAULT_EXIT_DONE_PROGRESS
        if (stillRunning && !visuallyDone) {
            host.invalidateEffects()
            requestAnimationFrame()
        } else {
            finishExit()
        }
    }

    private fun setBlockingInput(blocking: Boolean) {
        if (blockingInput == blocking) return
        blockingInput = blocking
        host.onSplashInputBlockingChanged(blocking)
    }

    internal companion object {
        // Above all screen (0L) and overlay tier ((tier + 1) shl 48) SystemBars registrations.
        private const val SPLASH_SYSTEM_BARS_LAYER: Long = Long.MAX_VALUE
        private const val ICON_CANVAS_DP_NO_BACKGROUND: Float = 288f
        private const val ICON_CANVAS_DP_WITH_BACKGROUND: Float = 240f
        private const val EXIT_SETTLE_THRESHOLD: Float = 0.008f
        // DefaultSpring fades background via (1 - 1.15*t) and icon via (1 - 1.35*t); both reach
        // 0 alpha at t = 1 / 1.15 (~0.87), so finishing there releases SystemBars with zero tail.
        private const val DEFAULT_EXIT_DONE_PROGRESS: Float = 1f / 1.15f

        private val DEFAULT_EXIT_SPRING: Spring = Spring(380.milliseconds)
        private val SHARED_ELEMENT_SPRING: Spring = Spring(420.milliseconds)
        private val SOLID_FADE_SPRING: Spring = Spring(250.milliseconds)
        private val REDUCED_MOTION_SPRING: Spring = Spring(150.milliseconds)
    }
}

/**
 * Low-level test seam for `crow-ui-test`'s `headless(splash = …)` parameter (`SPLASH.md` §5). Not
 * intended for application code.
 */
@InternalUiTestApi
public fun CrowView.attachHeadlessSplash(
    backgroundColor: Int,
    icon: Drawable? = null,
    iconBackgroundColor: Int? = null,
    iconVisiblePx: Rect? = null,
) {
    val env = uiEnv ?: return
    val controller =
        SplashOverlayController(
            host = this,
            env = env,
            appHost = env.appHost,
            config =
                SplashOverlayConfig(
                    backgroundColor = backgroundColor,
                    icon = icon,
                    iconBackgroundColor = iconBackgroundColor,
                    iconVisiblePx = iconVisiblePx,
                ),
            startInHandover = false,
        )
    attachSplashController(controller)
}
