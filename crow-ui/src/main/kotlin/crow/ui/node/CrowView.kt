package crow.ui.node

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.ui.ChangeOrigin
import crow.ui.SemanticWindow
import crow.ui.withChangeOrigin

/** Longer than a tap, shorter than a long press: what waits behind it is only a menu. */
private const val MENU_HOLD_MS = 220L

/**
 * Android [ViewGroup] hosting a Crow UI render tree (RFC §8.1, §8.5, §8.6, §8.8, §10).
 *
 * One host per window keeps IME, accessibility (`AccessibilityNodeProvider`), window insets,
 * predictive back, and native `View` interop (`crow.ui.NativeView`) on standard Android paths.
 *
 * Lifecycle and frame rules:
 * - On attach, installs [AndroidScheduler] (if `Reactivity.scheduler` is still `Scheduler.Manual`)
 *   and [ChoreographerFrameClock] (syncing `Motion.timeScale` with the system animator duration
 *   scale).
 * - Flushes the reactive graph synchronously at the start of [onMeasure] and after input/back
 *   handlers (RFC §5.5), and batches dirty single-line [TextNode] shaping through [ParallelShaper].
 * - Records the tree into a `RenderNode` on API 29+ so layer-only animations skip re-recording.
 *
 * Main-thread only, like all Android views.
 */
public open class CrowView(context: Context) : ViewGroup(context) {
    /**
     * Root [LNode] of the Crow UI tree hosted by this view, or `null` when empty.
     *
     * Assigning a new root detaches the previous root's host link, binds the new root to this host,
     * and requests layout and redraw. Main-thread only.
     */
    public var root: LNode? = null
        set(value) {
            field?.host = null
            field = value
            value?.host = this
            requestLayout()
            invalidate()
        }

    /** Receives the window insets dispatched to this view (the UI layer's insets state). */
    internal var insetsListener: ((WindowInsets) -> Unit)? = null
        set(value) {
            field = value
            requestApplyInsets()
            if (android.os.Build.VERSION.SDK_INT >= 30 && value != null)
                installImeAnimationCallback()
        }

    /**
     * Notified on API 30+ as the IME keyboard animates in or out (`animating`, `progress 0f..1f`).
     */
    internal var imeAnimationListener: ((animating: Boolean, progress: Float) -> Unit)? = null

    private var imeCallbackInstalled = false
    private var imeAnimating = false
    private var imeOpening = true
    private var pendingWindowInsets: WindowInsets? = null

    @android.annotation.TargetApi(30)
    private fun installImeAnimationCallback() {
        if (imeCallbackInstalled) return
        imeCallbackInstalled = true
        setWindowInsetsAnimationCallback(
            object :
                android.view.WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onPrepare(animation: android.view.WindowInsetsAnimation) {
                    if (animation.typeMask and WindowInsets.Type.ime() != 0) {
                        imeAnimating = true
                        pendingWindowInsets = null
                    }
                }

                override fun onStart(
                    animation: android.view.WindowInsetsAnimation,
                    bounds: android.view.WindowInsetsAnimation.Bounds,
                ): android.view.WindowInsetsAnimation.Bounds {
                    if (animation.typeMask and WindowInsets.Type.ime() != 0) {
                        val endVisible =
                            pendingWindowInsets?.isVisible(WindowInsets.Type.ime())
                                ?: !(lastWindowInsets?.isVisible(WindowInsets.Type.ime()) == true)
                        imeOpening = endVisible
                        imeAnimationListener?.invoke(true, if (imeOpening) 0f else 1f)
                        flush()
                    }
                    return bounds
                }

                override fun onProgress(
                    insets: WindowInsets,
                    runningAnimations: MutableList<android.view.WindowInsetsAnimation>,
                ): WindowInsets {
                    lastWindowInsets = insets
                    insetsListener?.invoke(insets)
                    val imeAnim = runningAnimations.firstOrNull {
                        it.typeMask and WindowInsets.Type.ime() != 0
                    }
                    if (imeAnim != null) {
                        val raw = imeAnim.interpolatedFraction.coerceIn(0f, 1f)
                        val progress = if (imeOpening) raw else 1f - raw
                        imeAnimationListener?.invoke(true, progress)
                    }
                    flush()
                    return insets
                }

                override fun onEnd(animation: android.view.WindowInsetsAnimation) {
                    if (animation.typeMask and WindowInsets.Type.ime() != 0) {
                        imeAnimating = false
                        val pending = pendingWindowInsets
                        pendingWindowInsets = null
                        if (pending != null) {
                            lastWindowInsets = pending
                            insetsListener?.invoke(pending)
                        }
                        val visible = lastWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
                        imeAnimationListener?.invoke(false, if (visible) 1f else 0f)
                        flush()
                    }
                }
            }
        )
    }

    private var lastWindowInsets: WindowInsets? = null

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (imeAnimating) {
            pendingWindowInsets = insets
            return insets
        }
        lastWindowInsets = insets
        insetsListener?.invoke(insets)
        return insets
    }

    override fun dispatchApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (imeAnimating) {
            pendingWindowInsets = insets
        } else {
            lastWindowInsets = insets
            insetsListener?.invoke(insets)
        }
        for (i in 0 until childCount) {
            dispatchChildInsets(getChildAt(i), insets)
        }
        return insets
    }

    /** Re-dispatches trimmed insets to [child] after its bounds are laid out inside this host. */
    internal fun dispatchChildInsetsIfReady(child: View) {
        val insets = lastWindowInsets ?: return
        dispatchChildInsets(child, insets)
    }

    private fun dispatchChildInsets(child: View, insets: WindowInsets) {
        if (android.os.Build.VERSION.SDK_INT >= 29 && width > 0 && height > 0) {
            val l = child.left.coerceAtLeast(0)
            val t = child.top.coerceAtLeast(0)
            val r = (width - child.right).coerceAtLeast(0)
            val b = (height - child.bottom).coerceAtLeast(0)
            child.dispatchApplyWindowInsets(insets.inset(l, t, r, b))
        } else {
            child.dispatchApplyWindowInsets(insets)
        }
    }

    /** What `savedState` values save into (set by setContent; see saveInstanceState). */
    internal var savedStateRegistry: crow.runtime.SavedStateRegistry? = null

    /** Mounted [crow.ui.UiEnv] for this host (set by setContent, cleared on root disposal). */
    internal var uiEnv: crow.ui.UiEnv? = null

    /** Active launch splash overlay controller attached to this view, or `null` once exited. */
    internal var splashController: crow.ui.SplashOverlayController? = null
        private set

    internal val splashBlocksInput: Boolean
        get() = splashController?.isBlockingInput == true

    /**
     * `true` while a launch splash overlay is attached to this host (headless & Robolectric tests).
     */
    @InternalUiTestApi
    public val isSplashOverlayActive: Boolean
        get() = splashController != null

    internal fun attachSplashController(controller: crow.ui.SplashOverlayController) {
        splashController?.finishExit()
        splashController = controller
        onSplashInputBlockingChanged(controller.isBlockingInput)
        invalidateEffects()
    }

    internal fun detachSplashController(controller: crow.ui.SplashOverlayController) {
        if (splashController === controller) {
            splashController = null
            onSplashInputBlockingChanged(false)
        }
    }

    internal fun onSplashInputBlockingChanged(blocking: Boolean) {
        if (blocking) {
            cancelTouches()
            focus.clearFocus()
        }
        syncWantsBack()
        notifyAccessibilityContentChanged()
    }

    /**
     * Single source of truth for this host's [crow.runtime.LayoutDirection]: drives both
     * [crow.ui.layoutDirection] (outside explicit islands) and [PlatformHost.hostIsRtl] (so the
     * root node and composition reads can never disagree).
     */
    internal val layoutDirectionSignal: crow.signals.Signal<crow.runtime.LayoutDirection> =
        crow.signals.externalSignal(
            if (
                layoutDirection == LAYOUT_DIRECTION_RTL ||
                    resources.configuration.layoutDirection == LAYOUT_DIRECTION_RTL
            ) {
                crow.runtime.LayoutDirection.Rtl
            } else {
                crow.runtime.LayoutDirection.Ltr
            }
        )

    private var lastViewLayoutDirection: Int = layoutDirection

    internal fun syncHostLayoutDirection(direction: crow.runtime.LayoutDirection) {
        if (layoutDirectionSignal.peek() == direction) return
        layoutDirectionSignal.value = direction
        root?.onHostDirectionChanged()
    }

    /**
     * Told about configuration changes the activity handles itself (dark mode, font scale): see
     * UiEnv.
     */
    internal var configurationListener: ((android.content.res.Configuration) -> Unit)? = null

    /** Told when the host window's measured or laid-out pixel size changes (see `windowSize()`). */
    internal var sizeListener: ((widthPx: Int, heightPx: Int) -> Unit)? = null

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        splashController?.onConfigurationChanged()
        configurationListener?.invoke(newConfig)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && oldh > 0 && (w != oldw || h != oldh)) {
            splashController?.onHostResized()
        }
        if (w > 0 && h > 0) sizeListener?.invoke(w, h)
    }

    // --- Back -------------------------------------------------------------------------------

    /**
     * Dispatches a system back press to the mounted UI's active back handler (RFC §16).
     *
     * Sets no [ChangeOrigin] of its own (stays [ChangeOrigin.App] when called directly by app
     * code). Platform back callbacks use [dispatchBackWithOrigin] with [ChangeOrigin.Person]; the
     * semantic seam uses [ChangeOrigin.Agent].
     *
     * Returns `true` if the UI consumed the event, or `false` to let the enclosing `Activity` or
     * system handle it. Main-thread only.
     */
    public fun handleBack(): Boolean = dispatchBackWithOrigin(ChangeOrigin.App)

    internal fun dispatchBackWithOrigin(origin: ChangeOrigin): Boolean {
        if (splashBlocksInput) return true
        val back = backDispatcher
        if (back != null) {
            val handled = withChangeOrigin(origin) { back.dispatch() }
            flush()
            return handled
        }
        return withChangeOrigin(origin) { backHandler?.invoke() == true }
    }

    internal var backHandler: (() -> Boolean)? = null

    /**
     * [crow.runtime.BackDispatcher] receiving back presses and API 34+ predictive-back gesture
     * callbacks for the currently mounted content, or `null` before content is mounted.
     */
    public var backDispatcher: crow.runtime.BackDispatcher? = null
        internal set

    private var gestureActive = false

    private var backCallback: Any? = null
    private var backCallbackDispatcher: Any? = null
    private var _wantsBack = false
    private var lastReportedWantsBack = false

    /**
     * Whether the mounted UI currently has at least one active back handler (untracked read).
     * Observe changes via [onWantsBackChanged].
     */
    public val wantsBack: Boolean
        get() = _wantsBack || splashBlocksInput

    /**
     * When true, an external host (such as AndroidX `OnBackPressedDispatcher` in Compose interop)
     * bridges back and predictive-back gestures into [backDispatcher], so this view skips
     * registering its own `OnBackInvokedCallback` on the window.
     */
    public var useExternalBackBridge: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                if (value) unregisterBackCallback() else updateBackCallback()
            }
        }

    /**
     * Notified whenever [wantsBack] flips (used by external back bridges to toggle their callback).
     */
    public var onWantsBackChanged: ((Boolean) -> Unit)? = null

    /**
     * Whether the UI currently consumes back. On API 33+ the platform callback is registered only
     * then, so the system's predictive back-to-home animation plays when nothing would consume it.
     */
    internal fun setWantsBack(wants: Boolean) {
        _wantsBack = wants
        syncWantsBack()
    }

    private fun syncWantsBack() {
        val effective = wantsBack
        val changed = lastReportedWantsBack != effective
        lastReportedWantsBack = effective
        if (changed) onWantsBackChanged?.invoke(effective)
        if (!useExternalBackBridge && android.os.Build.VERSION.SDK_INT >= 33) updateBackCallback()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(beforeWindowDraws)
        if (Reactivity.scheduler === Scheduler.Manual) AndroidScheduler.install()
        glassRegistry?.windowStateChanged()
        ChoreographerFrameClock.install(
            context
        ) // re-read on attach: the duration scale may have changed
        if (!useExternalBackBridge && android.os.Build.VERSION.SDK_INT >= 33) updateBackCallback()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) activePointerCount = 0
        glassRegistry?.windowStateChanged()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        glassRegistry?.windowStateChanged()
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(beforeWindowDraws)
        removeCallbacks(nextFrame)
        removeCallbacks(laterFrame)
        redrawNext.clear()
        redrawLater.clear()
        isOnlyRootDrawn = false
        glassRegistry?.windowStateChanged()
        pressed = null // cancels a pending press and releases a shown one
        removeCallbacks(longPress)
        mainHandler.removeCallbacks(nodeLongPress)
        mainHandler.removeCallbacks(pendingSingleClick)
        pendingDoubleTapTarget = null
        doubleTapCandidate = null
        finishActiveDragCancelled()
        downField = null
        activePointerId = MotionEvent.INVALID_POINTER_ID
        handedOverWithoutDrag = false
        tapDrag = null
        longPressTarget = null
        dragging = false
        scrollTarget = null
        horizontalScrollTarget = null
        verticalScrollTarget = null
        transformTarget = null
        transforming = false
        transformedInGesture = false
        transformPointerId0 = MotionEvent.INVALID_POINTER_ID
        transformPointerId1 = MotionEvent.INVALID_POINTER_ID
        blockedTouch = false
        actionMode?.finish()
        actionMode = null
        textSelectionTouchOrNull?.clear()
        scroller.stop()
        flingTarget = null
        velocity?.recycle()
        velocity = null
        stopImeSync?.invoke()
        stopImeSync = null
        imeAnimating = false
        pendingWindowInsets = null
        splashBlockedGesture = false
        splashController?.finishExit()
        accessibilityProvider?.onDetached()
        activePointerCount = 0
        if (android.os.Build.VERSION.SDK_INT >= 33) unregisterBackCallback()
        super.onDetachedFromWindow()
    }

    @android.annotation.TargetApi(33)
    private fun updateBackCallback() {
        if (useExternalBackBridge) return
        val dispatcher = findOnBackInvokedDispatcher() ?: return
        if (wantsBack && backCallback == null) {
            val callback =
                if (android.os.Build.VERSION.SDK_INT >= 34) predictiveBackCallback()
                else
                    android.window.OnBackInvokedCallback {
                        dispatchBackWithOrigin(ChangeOrigin.Person)
                    }
            dispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback,
            )
            backCallback = callback
            backCallbackDispatcher = dispatcher
        } else if (!wantsBack) {
            unregisterBackCallback()
        }
    }

    /**
     * Android 14+: the back gesture's progress drives the UI's preview (the screen below peeking in
     * as the user swipes); letting go commits or cancels it. Input handlers flush synchronously.
     */
    @android.annotation.TargetApi(34)
    private fun predictiveBackCallback(): android.window.OnBackInvokedCallback =
        object : android.window.OnBackAnimationCallback {
            private var startX = 0f
            private var startY = 0f
            private var lastX = 0f
            private var lastY = 0f
            private var lastNanos = 0L
            private var velX = 0f
            private var velY = 0f

            private fun resolveEdge(swipeEdge: Int): crow.runtime.BackEdge {
                val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
                return when (swipeEdge) {
                    android.window.BackEvent.EDGE_LEFT ->
                        if (rtl) crow.runtime.BackEdge.End else crow.runtime.BackEdge.Start
                    android.window.BackEvent.EDGE_RIGHT ->
                        if (rtl) crow.runtime.BackEdge.Start else crow.runtime.BackEdge.End
                    else -> crow.runtime.BackEdge.None
                }
            }

            override fun onBackStarted(backEvent: android.window.BackEvent) {
                if (splashBlocksInput) {
                    gestureActive = false
                    return
                }
                startX = backEvent.touchX
                startY = backEvent.touchY
                lastX = startX
                lastY = startY
                lastNanos = System.nanoTime()
                velX = 0f
                velY = 0f
                val initial =
                    crow.runtime.BackEvent(
                        progress = 0f,
                        systemProgress = backEvent.progress,
                        edge = resolveEdge(backEvent.swipeEdge),
                        touchX = backEvent.touchX,
                        touchY = backEvent.touchY,
                        startX = startX,
                        startY = startY,
                    )
                gestureActive =
                    withChangeOrigin(ChangeOrigin.Person) {
                        backDispatcher?.startGesture(initial) == true
                    }
                flush()
            }

            override fun onBackProgressed(backEvent: android.window.BackEvent) {
                if (!gestureActive) return
                // The finger's own distance, not BackEvent.progress: the system's progress is eased
                // and
                // saturates early, so a preview driven by it lags and then outruns the thumb.
                val w = width.coerceAtLeast(1)
                val now = System.nanoTime()
                val dt = (now - lastNanos) / 1e9f
                if (dt > 0f) {
                    val vx = (backEvent.touchX - lastX) / dt
                    val vy = (backEvent.touchY - lastY) / dt
                    velX = 0.6f * vx + 0.4f * velX
                    velY = 0.6f * vy + 0.4f * velY
                }
                lastX = backEvent.touchX
                lastY = backEvent.touchY
                lastNanos = now
                val event =
                    crow.runtime.BackEvent(
                        progress = kotlin.math.abs(backEvent.touchX - startX) / w,
                        systemProgress = backEvent.progress,
                        edge = resolveEdge(backEvent.swipeEdge),
                        touchX = backEvent.touchX,
                        touchY = backEvent.touchY,
                        startX = startX,
                        startY = startY,
                        velocityX = velX,
                        velocityY = velY,
                    )
                withChangeOrigin(ChangeOrigin.Person) { backDispatcher?.gestureProgress(event) }
                flush()
            }

            override fun onBackCancelled() {
                if (!gestureActive) return
                gestureActive = false
                withChangeOrigin(ChangeOrigin.Person) { backDispatcher?.cancelGesture() }
                flush()
            }

            override fun onBackInvoked() {
                if (splashBlocksInput) {
                    gestureActive = false
                    return
                }
                if (gestureActive) {
                    gestureActive = false
                    withChangeOrigin(ChangeOrigin.Person) { backDispatcher?.commitGesture() }
                    flush()
                } else {
                    dispatchBackWithOrigin(ChangeOrigin.Person)
                }
            }
        }

    @android.annotation.TargetApi(33)
    private fun unregisterBackCallback() {
        val callback = backCallback as android.window.OnBackInvokedCallback? ?: return
        val dispatcher =
            (backCallbackDispatcher as android.window.OnBackInvokedDispatcher?)
                ?: findOnBackInvokedDispatcher()
        dispatcher?.unregisterOnBackInvokedCallback(callback)
        backCallback = null
        backCallbackDispatcher = null
    }

    /** The node a finger went down on (a click target); null once it moved into a drag or ended. */
    private var pressed: LNode? = null
        set(value) {
            if (field === value) return
            releasePress()
            pressLeft = false
            field = value
        }

    /** Whether the finger is off the [pressed] node: letting go there is no click. */
    private var pressLeft = false

    /** The node currently shown pressed (see LNode.setOnPressedChanged). */
    private var pressShown: LNode? = null
    private val pressPoint = FloatArray(2)
    private var pressLocalX: Float = Float.NaN
    private var pressLocalY: Float = Float.NaN
    /** The nodes under the pointer that listen for hover, deepest first. */
    private var hovered = ArrayList<LNode>(4)
    private var hoverScratch = ArrayList<LNode>(4)
    private val showPress = Runnable { pressed?.let(::showPressed) }

    private fun showPressed(node: LNode) {
        if (pressShown === node) return
        pressShown = node
        node.notifyPressed(true, pressLocalX, pressLocalY)
        flush() // input handlers flush synchronously (RFC §5.5)
    }

    private fun releasePress() {
        mainHandler.removeCallbacks(showPress)
        val shown = pressShown ?: return
        pressShown = null
        shown.notifyPressed(false)
        flush()
    }

    /** The press shows while the finger is on its node and comes back with it. */
    private fun followPress(root: LNode, x: Float, y: Float) {
        val target = pressed ?: return
        val left = !isOver(root, target, x, y)
        if (left == pressLeft) return
        pressLeft = left
        if (left) releasePress() else showPressed(target)
    }

    /** Whether ([x], [y]) is on [target], or beside it by no more than the touch slop. */
    private fun isOver(root: LNode, target: LNode, x: Float, y: Float): Boolean {
        if (root.hitTest(x.toInt(), y.toInt()) === target) return true
        val at = nodeBoxOffset(target, x, y)
        val right = (target.measuredWidth - 1).coerceAtLeast(0).toFloat()
        val bottom = (target.measuredHeight - 1).coerceAtLeast(0).toFloat()
        val dx = at.x - at.x.coerceIn(0f, right)
        val dy = at.y - at.y.coerceIn(0f, bottom)
        if (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop) return false
        // Unless something else covers it by now.
        return root.hitTest((x - dx).toInt(), (y - dy).toInt()) === target
    }

    /**
     * Moves hover to [chain] (deepest first): nodes no longer under the pointer exit, new ones
     * enter.
     */
    private fun setHovered(chain: ArrayList<LNode>) {
        val old = hovered
        if (old.size == chain.size && old.indices.all { old[it] === chain[it] }) return
        var changed = false
        for (n in old) if (chain.none { it === n }) {
            n.notifyHovered(false)
            changed = true
        }
        for (i in chain.indices.reversed()) {
            val n = chain[i]
            if (old.none { it === n }) {
                n.notifyHovered(true)
                changed = true
            }
        }
        hovered = chain
        hoverScratch = old
        if (changed) flush()
    }

    private var drawRequested = false
    private var animationInvalidated = false

    /**
     * True while a redraw, animation frame or fling is pending on this host (headless test
     * harness).
     */
    @InternalUiTestApi
    public val hasPendingFrame: Boolean
        get() =
            drawRequested ||
                animationInvalidated ||
                afterDraw.isNotEmpty() ||
                flingTarget != null ||
                (splashController?.isAnimating == true)

    /**
     * Drawn over the tree every frame while present (shared elements in flight): direct drawing, so
     * they move without re-recording anything.
     */
    internal val overlays: ArrayList<(Canvas) -> Unit> = ArrayList()
    private var overlaySnapshot: Array<((Canvas) -> Unit)?> = emptyArray()

    /** Nodes whose own layer must be re-recorded before the next draw. */
    internal var dirtyLayers: ArrayList<LNode> = ArrayList()
        private set

    private var spareDirtyLayers = ArrayList<LNode>()

    /** Root node of the window's overlay layer (set by OverlayHost), above the main screen tree. */
    internal var overlayLayerRoot: LNode? = null

    /**
     * Counts changes to what the tree draws (any node redrawn, re-laid out, moved or scrolled), not
     * redraws the host asks for itself: glass re-records what's beneath it only when this moved,
     * never for the tilt light or a touch highlight alone.
     */
    internal var contentGeneration: Long = 0L
        private set

    /**
     * Counts changes strictly outside [overlayLayerRoot]: glass surfaces in the main tree (such as
     * a TabBar or NavigationBar behind an animating Sheet or Toast) ignore overlay-only updates.
     */
    internal var mainContentGeneration: Long = 0L
        private set

    /**
     * Counts structural or non-layer draw changes (layout or inline redraws, not layer-only
     * updates). Glass backdrops whose recorded siblings are all hardware layers need not re-record
     * when only referenced layers updated.
     */
    internal var structureGeneration: Long = 0L
        private set

    internal var mainStructureGeneration: Long = 0L
        private set

    /** Counts the changes that can be anywhere: all but those [glassChanges] has a node for. */
    internal var unplacedGeneration: Long = 0L
        private set

    internal var mainUnplacedGeneration: Long = 0L
        private set

    /** The layers that changed, kept only while there is glass to care. */
    internal var glassChanges: GlassChanges? = null

    private fun structureChanged(fromOverlay: Boolean) {
        contentGeneration++
        structureGeneration++
        unplacedGeneration++
        if (fromOverlay) return
        mainContentGeneration++
        mainStructureGeneration++
        mainUnplacedGeneration++
    }

    /** Requests layout at most once per pass, however many nodes change. */
    internal fun requestLayoutOnce(fromOverlay: Boolean = false) {
        structureChanged(fromOverlay)
        if (!isLayoutRequested) requestLayout()
    }

    /** Requests a redraw at most once per frame, however many nodes change. */
    internal fun invalidateOnce(fromOverlay: Boolean = false) {
        structureChanged(fromOverlay)
        rootDirty = true
        if (drawRequested) return
        drawRequested = true
        invalidate()
    }

    // The host records its tree into its own RenderNode (API 29+) and re-records it only when
    // something it draws directly changed. A frame that only changes layers (a re-recorded node
    // layer, an animated alpha or translation) redraws without visiting the tree: per-frame
    // animation costs the same whatever the screen's size.
    private var rootLayer: android.graphics.RenderNode? = null
    private var rootDirty = true
    private var layersOnly = false

    /**
     * Requests a frame in which only node layers changed (their recordings or properties), nobody
     * says which; [invalidateLayersOf] does.
     */
    internal fun invalidateLayers(fromOverlay: Boolean = false) {
        unplacedGeneration++
        if (!fromOverlay) mainUnplacedGeneration++
        layersChanged(fromOverlay)
    }

    private fun layersChanged(fromOverlay: Boolean) {
        contentGeneration++
        if (!fromOverlay) mainContentGeneration++
        if (drawRequested) return
        drawRequested = true
        layersOnly = true
        try {
            invalidate()
        } finally {
            layersOnly = false
        }
    }

    /**
     * Requests a frame for visual-only effect updates (glass tilt light, touch highlight/swell)
     * that neither change tree content nor require re-recording the root layer or glass backdrops.
     */
    internal fun invalidateEffects() {
        if (drawRequested) return
        drawRequested = true
        layersOnly = true
        try {
            invalidate()
        } finally {
            layersOnly = false
        }
    }

    /**
     * Requests a frame after [node]'s layer changed (its recording or its place). A blur or a
     * shader effect around it carries the change further than its own bounds: all of that is
     * repainted too.
     */
    internal fun invalidateLayersOf(node: LNode) {
        val overlay = overlayLayerRoot
        var fromOverlay = false
        var n: LNode? = node
        while (n != null) {
            if (n === overlay) fromOverlay = true
            val e = n.extOrNull
            if (
                n !== node &&
                    e != null &&
                    (e.layerBlurRadiusPx > 0f || e.layerRenderEffect != null) &&
                    android.os.Build.VERSION.SDK_INT >= 29
            )
                e.layer?.let { touchLayer(it) }
            n = n.parent
        }
        glassChanges?.add(node)
        layersChanged(fromOverlay)
    }

    /** Any other redraw request (scrolling, the platform) re-records the tree. */
    override fun invalidate() {
        drawRequested = true
        if (!layersOnly) rootDirty = true
        if (!viewDirty && canRepaintPart()) {
            partRequested = true
            // A frame, without this view marked as changed: that would repaint the whole window.
            // What did change says so itself (RenderNodes), and only their bounds are repainted.
            parent.onDescendantInvalidated(this, this)
        } else {
            invalidateView()
        }
    }

    /** Requests a frame that draws this view again, so repaints all of it ([onDraw]). */
    private fun invalidateView() {
        viewDirty = true
        super.invalidate()
    }

    private var viewDirty = false
    private var partRequested = false
    private var framePrepared = false
    private var frameFinished = false

    /**
     * Whether everything on screen is in [rootLayer], as last drawn: then a frame needs no
     * [onDraw]. Shared elements in flight, a splash and embedded views are drawn beside it.
     */
    private fun canRepaintPart(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 29) return false
        val rl = rootLayer ?: return false // also while the superclass constructor runs
        return isOnlyRootDrawn &&
            childCount == 0 &&
            overlays.isEmpty() &&
            splashController == null &&
            rl.hasDisplayList() &&
            rl.width == width &&
            rl.height == height &&
            isHardwareAccelerated &&
            layerType != LAYER_TYPE_SOFTWARE &&
            isShown
    }

    /** Whether the last [onDraw] drew nothing but [rootLayer]. */
    private var isOnlyRootDrawn = false

    /** Does the work of a frame that [onDraw] has no part in, just before the window draws. */
    private val beforeWindowDraws =
        android.view.ViewTreeObserver.OnPreDrawListener {
            framePrepared = false
            frameFinished = false
            // First: what this frame's work asks for is the next frame's.
            val part = partRequested && !viewDirty
            partRequested = false
            if (part && android.os.Build.VERSION.SDK_INT >= 29) {
                prepareFrame(hw = true)
                framePrepared = true
                if (canRepaintPart()) {
                    recordRoot()
                    finishFrame()
                    frameFinished = true
                } else {
                    invalidateView() // the work added something only onDraw draws: in this frame
                }
            }
            true
        }

    private val redrawNext = ArrayList<LNode>()
    private val redrawLater = ArrayList<LNode>()
    private val nextFrame = Runnable {
        redrawAll(redrawNext)
        invalidateEffects()
    }
    private val laterFrame = Runnable { redrawAll(redrawLater) }
    private var laterAt = 0L

    private fun redrawAll(nodes: ArrayList<LNode>) {
        for (i in nodes.indices) nodes[i].invalidateDraw()
        nodes.clear()
    }

    /** Requests a frame at the next refresh for effects that keep moving (glass). */
    internal fun requestEffectsFrame() {
        animationInvalidated = true
        removeCallbacks(nextFrame)
        postOnAnimation(nextFrame)
    }

    /** Draws [node], and nothing else, again at the next refresh: what a spinner asks for. */
    internal fun redrawNextFrame(node: LNode) {
        if (node !in redrawNext) redrawNext.add(node)
        requestEffectsFrame()
    }

    /** Draws [node], and nothing else, again in [delayMillis] or a little sooner (a caret). */
    internal fun redrawLater(node: LNode, delayMillis: Long) {
        val at = android.os.SystemClock.uptimeMillis() + delayMillis
        val isSooner = redrawLater.isEmpty() || at < laterAt
        if (node !in redrawLater) redrawLater.add(node)
        if (!isSooner) return
        laterAt = at
        removeCallbacks(laterFrame)
        postDelayed(laterFrame, delayMillis)
    }

    override fun postInvalidateOnAnimation() {
        animationInvalidated = true
        super.postInvalidateOnAnimation()
    }

    private var shapeBatch: ArrayList<TextNode>? = null

    /**
     * Native child view nodes attached to this host, laid out in [onLayout] and drawn in tree
     * order.
     */
    private val nativeViewNodes = ArrayList<NativeViewNode>()

    /**
     * Controls whether embedded native child `View`s (`crow.ui.NativeView`) are drawn in exact Crow
     * UI tree order during [onDraw] (`true`, the default) so Crow overlays paint above them, or via
     * standard [ViewGroup.dispatchDraw] on top of the Crow tree (`false`).
     */
    public var zOrderDrawNativeViews: Boolean = true

    internal fun registerNativeView(node: NativeViewNode) {
        if (node !in nativeViewNodes) nativeViewNodes += node
    }

    internal fun unregisterNativeView(node: NativeViewNode) {
        nativeViewNodes.remove(node)
    }

    /**
     * Draws [child] in exact tree order during [onDraw] (invoked by [NativeViewNode.drawContent]).
     */
    internal fun drawNativeChildInTree(child: View, canvas: Canvas, ox: Float, oy: Float) {
        if (child.parent !== this || child.visibility != View.VISIBLE) return
        val dx = ox - child.left
        val dy = oy - child.top
        if (dx != 0f || dy != 0f) {
            val saved = canvas.save()
            canvas.translate(dx, dy)
            drawChild(canvas, child, drawingTime)
            canvas.restoreToCount(saved)
        } else {
            drawChild(canvas, child, drawingTime)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)
        // Update windowSize() before flush() when measured with exact window dimensions so
        // adaptive chrome (e.g. NavigationSuiteScaffold) switches in the same frame with zero
        // flash.
        if (
            wMode == MeasureSpec.EXACTLY && hMode == MeasureSpec.EXACTLY && wSize > 0 && hSize > 0
        ) {
            sizeListener?.invoke(wSize, hSize)
        }
        flush() // a frame never measures stale state (RFC §5.5)
        val w = if (wMode == MeasureSpec.UNSPECIFIED) LNode.INFINITE else wSize
        val h = if (hMode == MeasureSpec.UNSPECIFIED) LNode.INFINITE else hSize
        val node = root
        if (node == null) {
            setMeasuredDimension(
                if (wMode == MeasureSpec.EXACTLY) wSize else 0,
                if (hMode == MeasureSpec.EXACTLY) hSize else 0,
            )
            return
        }
        // Honor AT_MOST and UNSPECIFIED on the host's root node so wrapContentSize() in Compose
        // or wrap_content in XML doesn't expand to maxWidth or collapse to 0px.
        val desiredRootW = if (wMode == MeasureSpec.EXACTLY) LNode.FILL else LNode.WRAP
        val desiredRootH = if (hMode == MeasureSpec.EXACTLY) LNode.FILL else LNode.WRAP
        if (node.width != desiredRootW) node.width = desiredRootW
        if (node.height != desiredRootH) node.height = desiredRootH
        // Sync RTL layout direction if Android changed the View's resolved direction before
        // measure.
        val viewDir = layoutDirection
        if (viewDir != lastViewLayoutDirection) {
            lastViewLayoutDirection = viewDir
            syncHostLayoutDirection(
                if (viewDir == LAYOUT_DIRECTION_RTL) crow.runtime.LayoutDirection.Rtl
                else crow.runtime.LayoutDirection.Ltr
            )
        }
        // Optional worker-thread pre-shaping when ParallelShaper.workers > 0; by default shaping
        // runs inline during measureContent to avoid an extra tree walk and Minikin lock
        // contention.
        if (ParallelShaper.workers > 0) {
            val toShape = shapeBatch ?: ArrayList<TextNode>().also { shapeBatch = it }
            node.collectTextToShape(toShape, w, node.effectiveRtl())
            ParallelShaper.shape(toShape)
            toShape.clear()
        }
        node.measure(w, h)
        node.place()
        accessibilityProvider?.onTreeUpdated()
        semanticWindowInstance?.onSemanticsOrLayoutUpdated()
        val measuredW =
            if (wMode == MeasureSpec.EXACTLY) wSize
            else resolveSize(node.measuredWidth, widthMeasureSpec)
        val measuredH =
            if (hMode == MeasureSpec.EXACTLY) hSize
            else resolveSize(node.measuredHeight, heightMeasureSpec)
        setMeasuredDimension(measuredW, measuredH)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until nativeViewNodes.size) {
            nativeViewNodes[i].syncLayout()
        }
    }

    override fun onDescendantInvalidated(child: View, target: View) {
        super.onDescendantInvalidated(child, target)
        rootDirty = true
        invalidate()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && nativeViewNodes.isNotEmpty()) {
            val node = root ?: return false
            val x = ev.x.toInt()
            val y = ev.y.toInt()
            // If an overlay, modal dialog, or scrim covers a native view at (x, y) — or the
            // native view is inert — intercept so Crow's overlay handles the touch instead.
            for (i in 0 until nativeViewNodes.size) {
                val nv = nativeViewNodes[i]
                val v = nv.view
                if (
                    v.parent === this &&
                        v.visibility == View.VISIBLE &&
                        x >= v.left &&
                        x < v.right &&
                        y >= v.top &&
                        y < v.bottom
                ) {
                    nv.syncVisibilityAndA11y()
                    if (
                        v.importantForAccessibility ==
                            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    )
                        return true
                    val hit = node.hitTest(x, y, pressPoint)
                    if (hit != null && hit !== nv && !isAncestorOf(hit, nv)) return true
                }
            }
        }
        return false
    }

    private fun isAncestorOf(ancestor: LNode, descendant: LNode): Boolean {
        var cur: LNode? = descendant.parent
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent
        }
        return false
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!zOrderDrawNativeViews) {
            super.dispatchDraw(canvas)
        }
    }

    override fun onRtlPropertiesChanged(layoutDirection: Int) {
        super.onRtlPropertiesChanged(layoutDirection)
        lastViewLayoutDirection = layoutDirection
        syncHostLayoutDirection(
            if (layoutDirection == LAYOUT_DIRECTION_RTL) crow.runtime.LayoutDirection.Rtl
            else crow.runtime.LayoutDirection.Ltr
        )
    }

    /**
     * Run at the start of every draw, before anything is recorded: overlays anchored to a node
     * follow it here, in the frame it moved (a scroll moves nodes without a layout pass).
     */
    internal val beforeDraw: ArrayList<() -> Unit> = ArrayList()

    private var hookSnapshot: Array<(() -> Unit)?> = emptyArray()

    /**
     * One-shot hooks run at the end of the next draw, after layout and layer recording complete.
     * Used by navigation transitions to start a newly mounted screen's spring on the first frame
     * after its mount/layout/record work finishes.
     */
    internal val afterDraw: ArrayList<() -> Unit> = ArrayList()
    private var afterDrawSnapshot: Array<(() -> Unit)?> = emptyArray()

    /** True after [onDraw] has run at least once on this host. */
    internal var hasDrawnOnce: Boolean = false
        private set

    private fun runAfterDrawHooks() {
        val count = afterDraw.size
        if (count == 0) return
        if (afterDrawSnapshot.size < count) afterDrawSnapshot = arrayOfNulls(count)
        for (i in 0 until count) afterDrawSnapshot[i] = afterDraw[i]
        afterDraw.clear()
        try {
            for (i in 0 until count) afterDrawSnapshot[i]?.invoke()
        } finally {
            afterDrawSnapshot.fill(null, 0, count)
        }
    }

    private fun recordDirtyLayers() {
        val batch = dirtyLayers
        if (batch.isEmpty()) return
        // A recording can invalidate another layer. Queue those writes for the next pass.
        dirtyLayers = spareDirtyLayers
        spareDirtyLayers = batch
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                for (i in batch.indices) batch[i].recordLayerIfDirty()
            }
        } finally {
            batch.clear()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (!hasDrawnOnce) {
            hasDrawnOnce = true
            RenderWarmup.appIsDrawing = true
        }
        val hw = canvas.isHardwareAccelerated
        viewDirty = false
        if (!hw || !framePrepared) prepareFrame(hw)
        val overlayCount = overlays.size
        isOnlyRootDrawn = false
        if (android.os.Build.VERSION.SDK_INT >= 29 && hw && childCount == 0) {
            canvas.drawRenderNode(recordRoot())
            isOnlyRootDrawn = overlayCount == 0 && splashController == null
        } else {
            root?.draw(canvas, 0f, 0f)
        }
        if (overlayCount > 0) {
            if (overlaySnapshot.size < overlayCount) overlaySnapshot = arrayOfNulls(overlayCount)
            for (i in 0 until overlayCount) overlaySnapshot[i] = overlays[i]
            for (i in 0 until overlayCount) {
                val overlay = overlaySnapshot[i]
                overlaySnapshot[i] = null
                overlay?.invoke(canvas)
            }
        }
        splashController?.draw(canvas)
        if (!hw || !frameFinished) finishFrame()
        framePrepared = false
        frameFinished = false
    }

    /** Brings layers and glass up to date for this frame. */
    private fun prepareFrame(hw: Boolean) {
        // Glass sees fresh content. Hooks can add/remove hooks, or dirty more layers.
        if (hw) recordDirtyLayers()
        val hookCount = beforeDraw.size
        if (hookCount > 0) {
            if (hookSnapshot.size < hookCount) hookSnapshot = arrayOfNulls(hookCount)
            for (i in 0 until hookCount) hookSnapshot[i] = beforeDraw[i]
            try {
                for (i in 0 until hookCount) hookSnapshot[i]?.invoke()
            } finally {
                hookSnapshot.fill(null, 0, hookCount)
            }
        }
        drawRequested = false
        animationInvalidated = false
        if (!hw) return
        recordDirtyLayers()
        // A layer that grew may need a larger one around it, and that one another. Only for those:
        // a drawing that dirties itself each time waits for the next frame.
        var passes = 0
        while (isRoomNeeded && passes++ < MOST_ROOM_PASSES) {
            isRoomNeeded = false
            recordDirtyLayers()
        }
    }

    /** A queued layer is there only to get larger bounds (see [DrawReach]). */
    internal var isRoomNeeded = false

    /** The tree's own recording, made again if something it draws directly changed. */
    @android.annotation.TargetApi(29)
    private fun recordRoot(): android.graphics.RenderNode {
        val rl = rootLayer ?: android.graphics.RenderNode("crow-root").also { rootLayer = it }
        if (rootDirty || !rl.hasDisplayList() || rl.width != width || rl.height != height) {
            // Before recording: a node asking for another frame meanwhile sets it again.
            rootDirty = false
            activeMountProbe?.onRootLayerRecorded()
            rl.setPosition(0, 0, width, height)
            val recording = rl.beginRecording()
            val outer = DrawReach.current
            val reach = DrawReach.begin(null, 0f, 0f, 0f, 0f) // the window bounds it
            try {
                root?.draw(recording, 0f, 0f)
            } finally {
                DrawReach.end(reach, outer)
                rl.endRecording()
            }
        }
        return rl
    }

    private fun finishFrame() {
        semanticWindowInstance?.onPostDrawFrame()
        runAfterDrawHooks()
    }

    // --- Input: clicks, drags and flings ----------------------------------------------------

    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private val minFling = android.view.ViewConfiguration.get(context).scaledMinimumFlingVelocity
    private val maxFling = android.view.ViewConfiguration.get(context).scaledMaximumFlingVelocity
    private val doubleTapTimeout = android.view.ViewConfiguration.getDoubleTapTimeout().toLong()
    private val doubleTapSlop = android.view.ViewConfiguration.get(context).scaledDoubleTapSlop
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var velocity: android.view.VelocityTracker? = null

    /** The touch in progress landed on a node that blocks hits (see LNode.blocksHits). */
    private var blockedTouch = false

    private var activeDragHandler: DragHandler? = null
    private var customDragDelegatedToNested = false
    private var drag2DTarget: LNode? = null
    private var activeDrag2DHandler: Drag2DHandler? = null
    private var lastDrag2DX = 0f
    private var lastDrag2DY = 0f
    private var pendingDoubleTapTarget: LNode? = null
    private var pendingDoubleTapX = 0f
    private var pendingDoubleTapY = 0f
    private var doubleTapCandidate: LNode? = null

    private fun isAttachedToRoot(target: LNode): Boolean {
        val currentRoot = root ?: return false
        var n: LNode? = target
        while (n != null) {
            if (n === currentRoot) return true
            n = n.parent
        }
        return false
    }

    /**
     * What a long press of the current touch would go to: the deepest long-clickable node under the
     * finger, which needn't be clickable (an icon with a tooltip inside a clickable card), but not
     * an ancestor of the pressed node (the pressed node's click owns the touch).
     */
    private var longPressTarget: LNode? = null
    private val longPressPoint = IntArray(2)

    private fun longPressTargetAt(root: LNode, x: Int, y: Int, pressed: LNode?): LNode? {
        val found =
            root.nodeAt(x, y, longPressPoint) {
                it.hasTouchLongClick && it.onLongClick != null && it.isEnabled
            } ?: return null
        if (pressed == null || found === pressed) return found
        var n: LNode? = pressed.parent
        while (n != null) {
            if (n === found) return null // an ancestor of the pressed node
            n = n.parent
        }
        return found
    }

    /**
     * What holds the selectable text at ([x], [y]), when a long press there would pick a word: not
     * on a button inside it, nor under something that covers it.
     */
    private fun selectableTextAt(root: LNode, x: Int, y: Int, pressed: LNode?): LNode? {
        val found =
            root.nodeAt(x, y, longPressPoint) { it.textSelection != null || it.blocksHits }
                ?: return null
        if (found.textSelection == null) return null
        if (pressed == null || (pressed is TextNode && pressed.tapsText)) return found
        // Text on something clickable (a message that shows its actions on a tap) is selectable;
        // a button among the text isn't.
        var n: LNode? = found
        while (n != null) {
            if (n === pressed) return found
            n = n.parent
        }
        return null
    }

    /**
     * A draggable that starts immediately but waits because a scroll on the other axis may want the
     * touch: a tap (lifting before the touch slop) still starts and ends a drag on it.
     */
    private var tapDrag: LNode? = null
    private var tapDragHorizontal = false
    private val localScratch = IntArray(2)

    /**
     * ([x], [y]) in the host as an offset from [node]'s box top-left corner (including margins).
     */
    private fun nodeBoxOffset(node: LNode, x: Float, y: Float): crow.ui.Offset {
        node.positionInRoot(localScratch)
        return crow.ui.Offset(x - localScratch[0], y - localScratch[1])
    }

    /** ([x], [y]) in the host as an offset from [node]'s top-left corner (inside its margins). */
    private fun localOffset(node: LNode, x: Float, y: Float): crow.ui.Offset {
        node.positionInRoot(localScratch)
        return crow.ui.Offset(
            x - localScratch[0] - node.marginLeft,
            y - localScratch[1] - node.marginTop,
        )
    }

    /**
     * `Modifier.draggable(startDragImmediately = true)` under the finger: its drag starts at the
     * touch down (a slider's thumb jumps to the finger), unless a scroll on the other axis is under
     * the finger too, which still gets to scroll: then it starts at the touch slop, or on a tap.
     * Android's SeekBar does the same in a scrolling container.
     */
    private fun startDragImmediately(ex: Float, ey: Float) {
        val target2D = drag2DTarget
        val handler2D = target2D?.drag2DHandler?.takeIf { it.startImmediately }
        if (target2D != null && handler2D != null) {
            pressed = null
            longPressTarget = null
            mainHandler.removeCallbacks(nodeLongPress)
            dragging = true
            scrollTarget = target2D
            activeDrag2DHandler = handler2D
            downField = null
            parent?.requestDisallowInterceptTouchEvent(true)
            lastDrag2DX = ex
            lastDrag2DY = ey
            handler2D.interaction?.set(crow.style.Interaction.DRAGGED, true)
            handler2D.onDragStarted?.let { started ->
                val at = localOffset(target2D, ex, ey)
                withChangeOrigin(ChangeOrigin.Person) { handler2D.invoke { started(at) } }
            }
            flush()
            return
        }
        for (horizontal in booleanArrayOf(true, false)) {
            val target =
                (if (horizontal) horizontalScrollTarget else verticalScrollTarget) ?: continue
            val handler =
                target.dragHandlerFor(horizontal)?.takeIf { it.startImmediately } ?: continue
            val cross = if (horizontal) verticalScrollTarget else horizontalScrollTarget
            // The drag owns the touch now: no click or long press of what's under it.
            pressed = null
            longPressTarget = null
            mainHandler.removeCallbacks(nodeLongPress)
            if (cross != null && cross !== target) {
                tapDrag = target
                tapDragHorizontal = horizontal
                return
            }
            dragging = true
            dragHorizontal = horizontal
            scrollTarget = target
            activeDragHandler = handler
            downField = null
            parent?.requestDisallowInterceptTouchEvent(true)
            lastPos = if (horizontal) ex else ey
            handler.interaction?.set(crow.style.Interaction.DRAGGED, true)
            handler.onDragStarted?.let { started ->
                val at = localOffset(target, ex, ey)
                withChangeOrigin(ChangeOrigin.Person) { handler.invoke { started(at) } }
            }
            flush()
            return
        }
    }

    private fun withinTapSlop(ex: Float, ey: Float): Boolean {
        val dx = ex - downX
        val dy = ey - downY
        return dx * dx + dy * dy <= touchSlop.toFloat() * touchSlop
    }

    /**
     * Ends a gesture that never dragged, for the pointer that lifted at ([ex], [ey]) over the tree
     * [node]: a slider seek, a field tap, a click or double click, or dismissing the keyboard on a
     * tap on nothing. Called on the last pointer's up, and on the active pointer's up while others
     * stay down.
     */
    private fun finishTap(node: LNode, ex: Float, ey: Float) {
        val seek = tapDrag
        if (seek != null) {
            // A tap on a draggable that starts immediately but sits in a scroll on the other
            // axis: a drag that starts and ends where the finger lifted (a slider's seek).
            // Not when it lifted far away with no move between (a lagging system can
            // deliver a swipe as just a down and an up).
            tapDrag = null
            val drag = seek.dragHandlerFor(tapDragHorizontal)
            if (drag != null && withinTapSlop(ex, ey)) {
                val at = localOffset(seek, ex, ey)
                withChangeOrigin(ChangeOrigin.Person) {
                    drag.onDragStarted?.let { started -> drag.invoke { started(at) } }
                    drag.onDragStopped?.let { stopped -> drag.invoke { stopped(0f) } }
                }
                flush()
            }
            return
        }
        if (sliding) {
            slideTo(ex, ey)
            val item = pressed ?: return // let go beside the menu: it stays open
            val at = nodeBoxOffset(item, ex, ey)
            item.setLastPointerLocal(at.x, at.y)
            item.onClick?.let {
                withChangeOrigin(ChangeOrigin.Person) { item.invokeClickHandler(it) }
            }
            flush()
            return
        }
        // The long press already acted (node long-click or text selection menu).
        if (longPressFired) return
        val selecting = textSelectionTouchOrNull
        if (selecting?.isDragging == true) return
        if (selecting?.isSelecting == true && withinTapSlop(ex, ey)) {
            // A tap drops the selection; on text that's all it does.
            selecting.clear()
            if ((pressed as? TextNode)?.tapsText == true) return
        }
        val field = downField
        if (field != null) {
            if (withinTapSlop(ex, ey)) tapField(field, fieldPoint[0], fieldPoint[1])
            return
        }
        val target = pressed
        if (target != null && target.isEnabled && isOver(node, target, ex, ey)) {
            val boxPos = nodeBoxOffset(target, ex, ey)
            target.setLastPointerLocal(boxPos.x, boxPos.y)
            showPressed(target) // a tap shorter than the tap timeout still shows a press
            if (target.onDoubleClick != null) {
                if (doubleTapCandidate === target) {
                    doubleTapCandidate = null
                    target.onDoubleClick?.let {
                        withChangeOrigin(ChangeOrigin.Person) { target.invokeClickHandler(it) }
                    }
                    flush()
                } else {
                    pendingDoubleTapTarget = target
                    pendingDoubleTapX = ex
                    pendingDoubleTapY = ey
                    mainHandler.postDelayed(pendingSingleClick, doubleTapTimeout)
                }
            } else {
                // Handlers act on what the user saw (RFC §5.4), then flush synchronously.
                target.onClick?.let {
                    withChangeOrigin(ChangeOrigin.Person) { target.invokeClickHandler(it) }
                }
                flush() // input handlers flush synchronously (RFC §5.5)
            }
        } else if (target == null && !handedOverWithoutDrag && focus.focused is TextFieldNode) {
            focus.clearFocus() // a tap on nothing interactive dismisses the keyboard
        }
    }

    /**
     * Whether the finger picks from an open menu by sliding: what it is over is pressed, and
     * letting go clicks it. Starts in a menu that has nothing to scroll, or from the press that
     * opened the menu ([holdOpensMenu], a long press), so one touch opens it and picks.
     */
    private var sliding = false

    /** Whether the touch in progress is a hold that has already done what it does. */
    internal val isHolding: Boolean
        get() = longPressFired && activePointerId != MotionEvent.INVALID_POINTER_ID

    /** The open menu, if any: the topmost one that takes touches. */
    private fun openMenu(): OverlayEntryNode? {
        fun LNode.search(): OverlayEntryNode? {
            if (isHidden || isInert || isDormant) return null
            if (this is OverlayEntryNode) return takeIf { paneKind == crow.ui.PaneKind.Menu }
            val list = children ?: return null
            for (i in list.indices.reversed()) list[i].search()?.let {
                return it
            }
            return null
        }
        return root?.search()
    }

    private fun openWithArrow(button: LNode, last: Boolean): Boolean {
        val click = button.onClick ?: return false
        if (!button.opensMenu || !button.isEnabled || button.expanded != LNode.COLLAPSED)
            return false
        withChangeOrigin(ChangeOrigin.Person) { button.invokeClickHandler(click) }
        flush()
        fun LNode.items(): RovingGroupDelegate? =
            rovingContainer ?: children?.firstNotNullOfOrNull { it.items() }
        openMenu()?.items()?.focusEdge(first = !last, fromKeyboard = true)
        return true
    }

    /** A drag on an overlay that has nothing to scroll doesn't scroll the screen beneath it. */
    private fun keepDragsInOverlay(root: LNode, x: Int, y: Int) {
        if (horizontalScrollTarget == null && verticalScrollTarget == null && drag2DTarget == null)
            return
        val hit = root.hitTest(x, y) ?: return
        // Beside a popup the screen is free to scroll, unless what is open is modal.
        if (hit is OverlayCatcherNode) return
        val overlay = overlayOf(hit) ?: return
        if (horizontalScrollTarget?.let(::overlayOf) !== overlay) horizontalScrollTarget = null
        if (verticalScrollTarget?.let(::overlayOf) !== overlay) verticalScrollTarget = null
        if (drag2DTarget?.let(::overlayOf) !== overlay) drag2DTarget = null
    }

    private fun overlayOf(node: LNode): OverlayEntryNode? {
        var n: LNode? = node
        while (n != null) {
            if (n is OverlayEntryNode) return n
            n = n.parent
        }
        return null
    }

    /** The item of [menu] at ([x], [y]), if it can be picked. */
    private fun menuItemAt(menu: LNode, x: Float, y: Float): LNode? {
        val hit = root?.hitTest(x.toInt(), y.toInt(), pressPoint) ?: return null
        // What closes the menu from outside is a click target in it too, but nothing to press.
        if (hit.onClick == null || !hit.isEnabled || hit is OverlayCatcherNode) return null
        var n: LNode? = hit
        while (n != null) {
            if (n === menu) return hit
            n = n.parent
        }
        return null
    }

    /** Called as a touch leaves its tap slop: whether it slides over a menu from here on. */
    private fun startSliding(): Boolean {
        val menu = openMenu() ?: return false
        if (!longPressFired) {
            menuItemAt(menu, downX, downY) ?: return false
            val scroll = verticalScrollTarget
            if (scroll != null && (scroll.canScroll(1) || scroll.canScroll(-1))) return false
        }
        sliding = true
        horizontalScrollTarget = null
        verticalScrollTarget = null
        drag2DTarget = null
        downField = null
        longPressTarget = null
        glassTouches?.touchEnd()
        parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    private fun slideTo(x: Float, y: Float) {
        val item = openMenu()?.let { menuItemAt(it, x, y) }
        if (item === pressed) return
        pressed = item
        if (item == null) return
        pressLocalX = pressPoint[0] + (x - x.toInt())
        pressLocalY = pressPoint[1] + (y - y.toInt())
        performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        showPressed(item)
    }

    /**
     * A press held on a button that opens a menu opens it without waiting for the finger to lift.
     * The release would click anyway, so a hold only makes it sooner; a button with a long click of
     * its own keeps it.
     */
    private val holdOpensMenu = Runnable {
        val target = pressed ?: return@Runnable
        val click = target.onClick ?: return@Runnable
        if (!target.isEnabled || dragging) return@Runnable
        longPressFired = true
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        pressed = null
        val at = nodeBoxOffset(target, downX, downY)
        target.setLastPointerLocal(at.x, at.y)
        withChangeOrigin(ChangeOrigin.Person) { target.invokeClickHandler(click) }
        flush()
    }

    private val nodeLongPress = Runnable {
        val target = longPressTarget ?: return@Runnable
        val selection = target.textSelection
        if (selection != null && target.onLongClick == null) {
            if (textSelectionTouch().longPress(selection, downX, downY)) {
                longPressFired = true
                pressed = null
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            return@Runnable
        }
        if (!target.isEnabled || !target.hasTouchLongClick) return@Runnable
        val handler = target.onLongClick ?: return@Runnable
        longPressFired = true
        if (pendingDoubleTapTarget === target) {
            mainHandler.removeCallbacks(pendingSingleClick)
            pendingDoubleTapTarget = null
        }
        doubleTapCandidate = null
        if (target.hapticOnLongClick) {
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }
        pressed = null // long press owns the gesture; ACTION_UP must not also fire onClick
        val boxPos = nodeBoxOffset(target, downX, downY)
        target.setLastPointerLocal(boxPos.x, boxPos.y)
        withChangeOrigin(ChangeOrigin.Person) { target.invokeClickHandler(handler) }
        flush()
    }

    private val pendingSingleClick = Runnable {
        val target = pendingDoubleTapTarget ?: return@Runnable
        pendingDoubleTapTarget = null
        if (target.isEnabled && isAttachedToRoot(target)) {
            target.onClick?.let {
                withChangeOrigin(ChangeOrigin.Person) { target.invokeClickHandler(it) }
            }
            flush()
        }
    }

    private fun finishActiveDragCancelled() {
        val drag2D = activeDrag2DHandler
        if (drag2D != null) {
            activeDrag2DHandler = null
            drag2D.interaction?.set(crow.style.Interaction.DRAGGED, false)
            drag2D.onDragStopped?.let { stopped ->
                withChangeOrigin(ChangeOrigin.Person) {
                    drag2D.invoke { stopped(crow.ui.Velocity.Zero) }
                }
            }
            flush()
        }
        val drag = activeDragHandler ?: return
        val dragTarget = scrollTarget
        val delegated = customDragDelegatedToNested
        customDragDelegatedToNested = false
        activeDragHandler = null
        drag.interaction?.set(crow.style.Interaction.DRAGGED, false)
        drag.onDragStopped?.let { stopped ->
            withChangeOrigin(ChangeOrigin.Person) { drag.invoke { stopped(0f) } }
        }
        if (delegated && dragTarget != null) {
            endGestureWithoutFling(dragTarget, 0f)
        }
        flush()
    }

    /**
     * Ends the touch in progress as if it were cancelled (`ACTION_CANCEL`): no click, no drag, no
     * long press. A modal overlay opening mid-touch calls it, so nothing below stays pressed or
     * keeps scrolling under the finger. The rest of that touch's events are ignored.
     */
    internal fun cancelTouches() {
        releasePress()
        pressed = null
        textSelectionTouchOrNull?.up()
        mainHandler.removeCallbacks(showPress)
        removeCallbacks(longPress)
        mainHandler.removeCallbacks(holdOpensMenu)
        sliding = false
        mainHandler.removeCallbacks(nodeLongPress)
        mainHandler.removeCallbacks(pendingSingleClick)
        pendingDoubleTapTarget = null
        doubleTapCandidate = null
        finishActiveDragCancelled()
        scrollTarget?.releaseOverscroll()
        endExternalNestedScroll()
        downField = null
        tapDrag = null
        longPressTarget = null
        activePointerId = MotionEvent.INVALID_POINTER_ID
        handedOverWithoutDrag = false
        dragging = false
        scrollTarget = null
        horizontalScrollTarget = null
        verticalScrollTarget = null
        transformTarget = null
        transforming = false
        transformedInGesture = false
        transformPointerId0 = MotionEvent.INVALID_POINTER_ID
        transformPointerId1 = MotionEvent.INVALID_POINTER_ID
        blockedTouch = false
    }

    private val scroller = Fling(context)
    private val scrollAncestors = ArrayList<LNode>(8)

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var handedOverWithoutDrag = false
    private var horizontalScrollTarget: LNode? = null
    private var verticalScrollTarget: LNode? = null
    private var scrollTarget: LNode? = null
    private var flingTarget: LNode? = null
    private var transformTarget: LNode? = null
    private var transforming = false
    private var transformedInGesture = false
    private var transformPointerId0 = MotionEvent.INVALID_POINTER_ID
    private var transformPointerId1 = MotionEvent.INVALID_POINTER_ID
    private var prevTransformCentroidX = 0f
    private var prevTransformCentroidY = 0f
    private var prevTransformSpan = 0f
    private var prevTransformAngle = 0f

    private fun captureTransformBaseline(event: MotionEvent, idx0: Int, idx1: Int) {
        transformPointerId0 = event.getPointerId(idx0)
        transformPointerId1 = event.getPointerId(idx1)
        val x0 = event.getX(idx0)
        val y0 = event.getY(idx0)
        val x1 = event.getX(idx1)
        val y1 = event.getY(idx1)
        prevTransformCentroidX = (x0 + x1) * 0.5f
        prevTransformCentroidY = (y0 + y1) * 0.5f
        val dx = x1 - x0
        val dy = y1 - y0
        prevTransformSpan = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        prevTransformAngle = kotlin.math.atan2(dy.toDouble(), dx.toDouble()).toFloat()
    }

    private fun normalizeAngleDegrees(radDelta: Float): Float {
        var deg = Math.toDegrees(radDelta.toDouble()).toFloat()
        while (deg > 180f) deg -= 360f
        while (deg < -180f) deg += 360f
        return deg
    }

    private var dragging = false
    private var dragHorizontal = false
    private var flingHorizontal = false
    private var downX = 0f
    private var downY = 0f
    private var lastPos = 0f
    private var pendingDelta = 0f
    private var ancestorPendingDelta = 0f
    private var lastFlingPos = 0
    private var flingInitialAxisVelocity = 0f
    private var flingScrolledAny = false

    /**
     * Monotonic uptime timestamp (`SystemClock.uptimeMillis`) of the most recent touch event on
     * this host.
     */
    internal var lastUserInteractionUptimeMillis: Long = 0L

    private var splashBlockedGesture = false

    /** Number of touch pointers currently down on this window (tracked across native views too). */
    internal var activePointerCount: Int = 0
        private set

    /** Where the finger is, or last was; NaN before the first touch. */
    internal var lastTouchX: Float = Float.NaN
        private set

    internal var lastTouchY: Float = Float.NaN
        private set

    internal fun isNodeCurrentlyTouched(target: LNode): Boolean {
        if (activePointerCount <= 0) return false
        fun matchesOrDescendant(candidate: LNode?): Boolean {
            var cur = candidate
            while (cur != null) {
                if (cur === target) return true
                cur = cur.parent
            }
            return false
        }
        if (
            matchesOrDescendant(pressed) ||
                matchesOrDescendant(scrollTarget) ||
                matchesOrDescendant(downField) ||
                matchesOrDescendant(transformTarget) ||
                matchesOrDescendant(longPressTarget)
        )
            return true
        val rootNode = root ?: return false
        if (!lastTouchX.isNaN() && !lastTouchY.isNaN()) {
            val hit = rootNode.hitTest(lastTouchX.toInt(), lastTouchY.toInt())
            if (matchesOrDescendant(hit)) return true
        }
        return false
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                activePointerCount = ev.pointerCount
                lastTouchX = ev.x
                lastTouchY = ev.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                activePointerCount = ev.pointerCount
            }
            MotionEvent.ACTION_MOVE -> {
                if (ev.pointerCount > 0) {
                    lastTouchX = ev.x
                    lastTouchY = ev.y
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                activePointerCount = (ev.pointerCount - 1).coerceAtLeast(0)
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                activePointerCount = 0
            }
        }
        if (splashBlocksInput) {
            if (action == MotionEvent.ACTION_DOWN) splashBlockedGesture = true
            else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)
                splashBlockedGesture = false
            return true
        }
        if (splashBlockedGesture) {
            if (action == MotionEvent.ACTION_DOWN) {
                splashBlockedGesture = false
            } else {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    splashBlockedGesture = false
                }
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val node = root ?: return false
        lastUserInteractionUptimeMillis = android.os.SystemClock.uptimeMillis()
        val tracker = velocity ?: android.view.VelocityTracker.obtain().also { velocity = it }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                handedOverWithoutDrag = false
                val ex = event.getX(0)
                val ey = event.getY(0)
                tracker.clear()
                tracker.addMovement(event)
                // A touch during a fling stops it, and is not a click.
                val stoppedFling = !scroller.isFinished
                scroller.stop()
                flingTarget = null
                val x = ex.toInt()
                val y = ey.toInt()
                withChangeOrigin(ChangeOrigin.Person) { touchDownListener?.invoke(x, y) }
                if (touchDownHooks.isNotEmpty()) for (hook in touchDownHooks.toTypedArray()) hook()
                val glassTook = glassTouches?.touchDown(node, x, y) == true
                horizontalScrollTarget =
                    node.dragOrScrollTargetAt(x, y, horizontal = true)
                        ?: node.nestedScrollContainerAt(x, y, horizontal = true)
                verticalScrollTarget =
                    node.dragOrScrollTargetAt(x, y, horizontal = false)
                        ?: node.nestedScrollContainerAt(x, y, horizontal = false)
                drag2DTarget = node.drag2DTargetAt(x, y)
                activeDrag2DHandler = null
                keepDragsInOverlay(node, x, y)
                transformTarget = node.transformTargetAt(x, y)
                transforming = false
                transformedInGesture = false
                transformPointerId0 = MotionEvent.INVALID_POINTER_ID
                transformPointerId1 = MotionEvent.INVALID_POINTER_ID
                val caughtHorizontal = horizontalScrollTarget?.catchOverscroll(ey) == true
                val caughtVertical = verticalScrollTarget?.catchOverscroll(ex) == true
                val caughtOverscroll = caughtHorizontal || caughtVertical
                val stoppedAnim =
                    interruptScrollAnimations(horizontalScrollTarget) or
                        interruptScrollAnimations(verticalScrollTarget)
                val hit =
                    if (stoppedFling || stoppedAnim || caughtOverscroll) null
                    else node.hitTest(x, y, pressPoint)
                blockedTouch = hit != null && hit.onClick == null // an overlay's surface took it
                pressed = hit?.takeIf { it.onClick != null && it.isEnabled }
                longPressTarget =
                    if (stoppedFling || caughtOverscroll) null
                    else
                        longPressTargetAt(node, x, y, pressed)
                            ?: selectableTextAt(node, x, y, pressed)
                if (pressed != null) {
                    pressLocalX = pressPoint[0] + (ex - x)
                    pressLocalY = pressPoint[1] + (ey - y)
                } else {
                    pressLocalX = Float.NaN
                    pressLocalY = Float.NaN
                }
                val prevPending = pendingDoubleTapTarget
                doubleTapCandidate = null
                if (prevPending != null) {
                    mainHandler.removeCallbacks(pendingSingleClick)
                    pendingDoubleTapTarget = null
                    val ddx = ex - pendingDoubleTapX
                    val ddy = ey - pendingDoubleTapY
                    if (
                        pressed === prevPending &&
                            ddx * ddx + ddy * ddy <= doubleTapSlop * doubleTapSlop
                    ) {
                        doubleTapCandidate = prevPending
                    } else if (prevPending.isEnabled && isAttachedToRoot(prevPending)) {
                        prevPending.onClick?.let {
                            withChangeOrigin(ChangeOrigin.Person) {
                                prevPending.invokeClickHandler(it)
                            }
                        }
                        flush()
                    }
                }
                pressed?.let {
                    // Inside a scrollable or draggable, wait to see whether this is a drag before
                    // showing a press.
                    if (
                        horizontalScrollTarget == null &&
                            verticalScrollTarget == null &&
                            drag2DTarget == null
                    )
                        showPressed(it)
                    else
                        mainHandler.postDelayed(
                            showPress,
                            android.view.ViewConfiguration.getTapTimeout().toLong(),
                        )
                }
                // Respect draw-order occlusion: a clickable or touch-consuming node painted in
                // front
                // of a TextField (such as a floating glass Back pill over a scrolled form) must win
                // the tap instead of focusing the occluded field beneath it.
                downField =
                    if (stoppedFling || caughtOverscroll) {
                        null
                    } else {
                        node.nodeAt(x, y, fieldPoint) {
                            (it is TextFieldNode && it.isEnabled) ||
                                it.onClick != null ||
                                it.blocksHits
                        } as? TextFieldNode
                    }
                // Check if the touch grabbed an active selection handle on the currently focused
                // TextFieldNode.
                draggingHandleField = null
                draggingHandle = TextFieldNode.HANDLE_NONE
                val focusedField = focus.focused as? TextFieldNode
                if (
                    !stoppedFling &&
                        !caughtOverscroll &&
                        focusedField != null &&
                        focusedField.isEnabled &&
                        focusedField.showSelectionHandles
                ) {
                    val pos = IntArray(2)
                    focusedField.positionInRoot(pos)
                    val hitHandle = focusedField.hitTestSelectionHandle(x - pos[0], y - pos[1])
                    if (hitHandle != TextFieldNode.HANDLE_NONE) {
                        draggingHandleField = focusedField
                        draggingHandle = hitHandle
                        actionMode?.finish()
                        pressed = null
                        longPressTarget = null
                        downField = null
                        horizontalScrollTarget = null
                        verticalScrollTarget = null
                        removeCallbacks(longPress)
                        mainHandler.removeCallbacks(nodeLongPress)
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
                longPressFired = false
                sliding = false
                removeCallbacks(longPress)
                mainHandler.removeCallbacks(nodeLongPress)
                mainHandler.removeCallbacks(holdOpensMenu)
                val selecting = textSelectionTouchOrNull?.takeIf { it.isSelecting }
                if (
                    selecting != null &&
                        !stoppedFling &&
                        !caughtOverscroll &&
                        selecting.down(ex, ey, hit)
                ) {
                    pressed = null
                    longPressTarget = null
                    downField = null
                    horizontalScrollTarget = null
                    verticalScrollTarget = null
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                if (downField != null) {
                    postDelayed(
                        longPress,
                        android.view.ViewConfiguration.getLongPressTimeout().toLong(),
                    )
                } else if (longPressTarget != null) {
                    mainHandler.postDelayed(
                        nodeLongPress,
                        android.view.ViewConfiguration.getLongPressTimeout().toLong(),
                    )
                }
                val opener = pressed
                if (
                    opener != null &&
                        opener.opensMenu &&
                        opener.onDoubleClick == null &&
                        (longPressTarget == null || longPressTarget?.textSelection != null)
                ) {
                    longPressTarget = null
                    mainHandler.removeCallbacks(nodeLongPress)
                    mainHandler.postDelayed(holdOpensMenu, MENU_HOLD_MS)
                }
                downX = ex
                downY = ey
                pendingDelta = 0f
                ancestorPendingDelta = 0f
                activeDragHandler = null
                customDragDelegatedToNested = false
                if (caughtOverscroll) {
                    // Catching a springing-back stretch grabs it immediately on that axis.
                    dragging = true
                    dragHorizontal = caughtHorizontal && !caughtVertical
                    scrollTarget =
                        if (dragHorizontal) horizontalScrollTarget else verticalScrollTarget
                    lastPos = if (dragHorizontal) ex else ey
                    beginExternalNestedScroll(dragHorizontal)
                    parent?.requestDisallowInterceptTouchEvent(true)
                } else {
                    dragging = false
                    scrollTarget = null
                    lastPos = 0f
                }
                tapDrag = null
                if (!caughtOverscroll && !stoppedFling && !glassTook) startDragImmediately(ex, ey)
                val consumed =
                    glassTook ||
                        pressed != null ||
                        longPressTarget != null ||
                        blockedTouch ||
                        horizontalScrollTarget != null ||
                        verticalScrollTarget != null ||
                        drag2DTarget != null ||
                        transformTarget != null ||
                        downField != null ||
                        stoppedFling ||
                        focus.focused is TextFieldNode
                if (!consumed) {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    selecting?.clear() // the rest of this tap doesn't come here
                }
                return consumed
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                // Record the secondary pointer so VelocityTracker has its history if it later takes
                // over on ACTION_POINTER_UP, but never start new presses or hijack the active
                // pointer.
                tracker.addMovement(event)
                val tTarget = transformTarget
                if (
                    tTarget != null &&
                        tTarget.transformHandler?.enabled == true &&
                        event.pointerCount >= 2 &&
                        !transforming
                ) {
                    transforming = true
                    transformedInGesture = true
                    captureTransformBaseline(event, 0, 1)
                    // Multi-touch transform takes exclusive ownership of the gesture until all
                    // fingers lift.
                    pressed = null
                    longPressTarget = null
                    downField = null
                    horizontalScrollTarget = null
                    verticalScrollTarget = null
                    drag2DTarget = null
                    removeCallbacks(longPress)
                    mainHandler.removeCallbacks(nodeLongPress)
                    doubleTapCandidate = null
                    tapDrag = null
                    if (dragging) {
                        finishActiveDragCancelled()
                        scrollTarget?.releaseOverscroll()
                        endExternalNestedScroll()
                        dragging = false
                        scrollTarget = null
                    }
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                tracker.addMovement(event)
                val pointerIndex = event.actionIndex
                if (transforming || transformedInGesture) {
                    if (transforming) {
                        if (event.pointerCount <= 2) {
                            transforming = false
                            transformPointerId0 = MotionEvent.INVALID_POINTER_ID
                            transformPointerId1 = MotionEvent.INVALID_POINTER_ID
                        } else {
                            val liftedId = event.getPointerId(pointerIndex)
                            if (
                                liftedId == transformPointerId0 || liftedId == transformPointerId1
                            ) {
                                var first = -1
                                var second = -1
                                for (i in 0 until event.pointerCount) {
                                    if (i == pointerIndex) continue
                                    if (first < 0) first = i
                                    else if (second < 0) {
                                        second = i
                                        break
                                    }
                                }
                                if (first >= 0 && second >= 0)
                                    captureTransformBaseline(event, first, second)
                            }
                        }
                    }
                    val liftedId = event.getPointerId(pointerIndex)
                    if (liftedId == activePointerId && event.pointerCount >= 2) {
                        val nextIdx = if (pointerIndex == 0) 1 else 0
                        activePointerId = event.getPointerId(nextIdx)
                        downX = event.getX(nextIdx)
                        downY = event.getY(nextIdx)
                    }
                    return true
                }
                val pointerId = event.getPointerId(pointerIndex)
                if (pointerId == activePointerId) {
                    if (event.pointerCount < 2) {
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                        return false
                    }
                    if (!dragging) {
                        // Before a drag, the lifting pointer ends its own tap where it lifted (a
                        // click,
                        // a field tap, a slider seek), as Android's split touches give each view
                        // its
                        // own up: a second finger resting on the screen doesn't swallow the tap.
                        // The
                        // remaining pointers only scroll from here. Before the rebase below,
                        // because
                        // the tap slop is measured from this pointer's down.
                        glassTouches?.touchEnd()
                        finishTap(node, event.getX(pointerIndex), event.getY(pointerIndex))
                        handedOverWithoutDrag = true
                        pressed = null
                        longPressTarget = null
                        removeCallbacks(longPress)
                        mainHandler.removeCallbacks(nodeLongPress)
                        doubleTapCandidate = null
                        downField = null
                        tapDrag = null
                    }
                    // Hand over to a remaining pointer and rebase coordinates so the content never
                    // jumps.
                    val newIndex = if (pointerIndex == 0) 1 else 0
                    val newX = event.getX(newIndex)
                    val newY = event.getY(newIndex)
                    activePointerId = event.getPointerId(newIndex)
                    downX = newX
                    downY = newY
                    if (dragging) {
                        if (activeDrag2DHandler != null) {
                            lastDrag2DX = newX
                            lastDrag2DY = newY
                        } else {
                            lastPos = if (dragHorizontal) newX else newY
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (transforming) {
                    val handler = transformTarget?.transformHandler
                    if (handler != null && handler.enabled && event.pointerCount >= 2) {
                        val idx0 = event.findPointerIndex(transformPointerId0)
                        val idx1 = event.findPointerIndex(transformPointerId1)
                        if (idx0 >= 0 && idx1 >= 0) {
                            val x0 = event.getX(idx0)
                            val y0 = event.getY(idx0)
                            val x1 = event.getX(idx1)
                            val y1 = event.getY(idx1)
                            val cx = (x0 + x1) * 0.5f
                            val cy = (y0 + y1) * 0.5f
                            val dx = x1 - x0
                            val dy = y1 - y0
                            val span = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
                            val angle = kotlin.math.atan2(dy.toDouble(), dx.toDouble()).toFloat()
                            val zoomChange =
                                if (prevTransformSpan > 1f && span > 1f) span / prevTransformSpan
                                else 1f
                            val panChange =
                                crow.ui.Offset(
                                    cx - prevTransformCentroidX,
                                    cy - prevTransformCentroidY,
                                )
                            val rotationChange =
                                if (handler.lockRotationOnZoomPan) 0f
                                else normalizeAngleDegrees(angle - prevTransformAngle)
                            prevTransformCentroidX = cx
                            prevTransformCentroidY = cy
                            prevTransformSpan = span
                            prevTransformAngle = angle
                            if (
                                zoomChange != 1f ||
                                    panChange.x != 0f ||
                                    panChange.y != 0f ||
                                    rotationChange != 0f
                            ) {
                                withChangeOrigin(ChangeOrigin.Person) {
                                    handler.invoke {
                                        handler.onTransform(zoomChange, panChange, rotationChange)
                                    }
                                }
                                flush()
                            }
                        }
                    }
                    return true
                }
                if (transformedInGesture) return true
                val index = event.findPointerIndex(activePointerId)
                if (index < 0) return false
                val ex = event.getX(index)
                val ey = event.getY(index)
                val handleField = draggingHandleField
                if (handleField != null && draggingHandle != TextFieldNode.HANDLE_NONE) {
                    val pos = IntArray(2)
                    handleField.positionInRoot(pos)
                    draggingHandle =
                        withChangeOrigin(ChangeOrigin.Person) {
                            handleField.dragSelectionHandle(
                                draggingHandle,
                                ex.toInt() - pos[0],
                                ey.toInt() - pos[1],
                            )
                        }
                    flush()
                    invalidate()
                    return true
                }
                val selecting = textSelectionTouchOrNull
                if (selecting?.isDragging == true) {
                    selecting.move(ex, ey)
                    return true
                }
                if (sliding) {
                    slideTo(ex, ey)
                    return true
                }
                tracker.addMovement(event)
                glassTouches?.touchMove(ex, ey)
                if (!dragging) {
                    val dx = kotlin.math.abs(ex - downX)
                    val dy = kotlin.math.abs(ey - downY)
                    if (dx > touchSlop || dy > touchSlop) {
                        // Moving past touch slop always cancels pending long-press and double-tap.
                        removeCallbacks(longPress)
                        mainHandler.removeCallbacks(nodeLongPress)
                        mainHandler.removeCallbacks(holdOpensMenu)
                        doubleTapCandidate = null
                        if (startSliding()) {
                            slideTo(ex, ey)
                            return true
                        }
                        if (
                            horizontalScrollTarget == null &&
                                verticalScrollTarget == null &&
                                drag2DTarget == null
                        ) {
                            followPress(node, ex, ey)
                            return pressed != null || glassTouches?.holding == true
                        }
                        val target2D = drag2DTarget
                        val handler2D = target2D?.drag2DHandler
                        if (target2D != null && handler2D != null) {
                            dragging = true
                            scrollTarget = target2D
                            activeDrag2DHandler = handler2D
                            pressed = null
                            longPressTarget = null
                            downField = null
                            parent?.requestDisallowInterceptTouchEvent(true)
                            lastDrag2DX = ex
                            lastDrag2DY = ey
                            handler2D.interaction?.set(crow.style.Interaction.DRAGGED, true)
                            tapDrag = null
                            handler2D.onDragStarted?.let { started ->
                                val at = localOffset(target2D, ex, ey)
                                withChangeOrigin(ChangeOrigin.Person) {
                                    handler2D.invoke { started(at) }
                                }
                            }
                            flush()
                        } else {
                            // Lock to the axis whose movement first exceeds the touch slop; the
                            // innermost
                            // draggable or scrollable for that axis under the finger takes the
                            // drag.
                            val horizontal = dx > dy
                            val target =
                                if (horizontal) horizontalScrollTarget else verticalScrollTarget
                            if (target != null) {
                                dragging = true
                                glassTouches
                                    ?.touchEnd() // a scroll took the touch: the glass lets go
                                dragHorizontal = horizontal
                                scrollTarget = target
                                pressed = null // a drag is not a click
                                longPressTarget = null
                                downField = null
                                beginExternalNestedScroll(horizontal)
                                parent?.requestDisallowInterceptTouchEvent(true)
                                lastPos = if (horizontal) ex else ey
                                val dragHandler = target.dragHandlerFor(horizontal)
                                activeDragHandler = dragHandler
                                if (dragHandler != null) {
                                    dragHandler.interaction?.set(
                                        crow.style.Interaction.DRAGGED,
                                        true,
                                    )
                                    tapDrag = null
                                    dragHandler.onDragStarted?.let { started ->
                                        val at = localOffset(target, ex, ey)
                                        withChangeOrigin(ChangeOrigin.Person) {
                                            dragHandler.invoke { started(at) }
                                        }
                                    }
                                    flush()
                                }
                            } else if (pressed != null) {
                                // Nothing moves that way: a press stays one while the finger is on
                                // it, and the other axis can still take over.
                                followPress(node, ex, ey)
                                return true
                            } else {
                                // Nothing moves that way and nothing is pressed: stop watching.
                                longPressTarget = null
                                downField = null
                                horizontalScrollTarget = null
                                verticalScrollTarget = null
                                drag2DTarget = null
                                return false
                            }
                        }
                    } else if (
                        horizontalScrollTarget == null &&
                            verticalScrollTarget == null &&
                            drag2DTarget == null
                    ) {
                        followPress(node, ex, ey)
                        return pressed != null
                    } else {
                        followPress(node, ex, ey)
                    }
                }
                if (dragging) {
                    val drag2D = activeDrag2DHandler
                    if (drag2D != null) {
                        val dx2 = ex - lastDrag2DX
                        val dy2 = ey - lastDrag2DY
                        lastDrag2DX = ex
                        lastDrag2DY = ey
                        if (dx2 != 0f || dy2 != 0f) {
                            withChangeOrigin(ChangeOrigin.Person) {
                                drag2D.invoke { drag2D.onDelta(crow.ui.Offset(dx2, dy2)) }
                            }
                            flush()
                        }
                    } else {
                        val target = scrollTarget ?: return false
                        val pos = if (dragHorizontal) ex else ey
                        val crossPos = if (dragHorizontal) ey else ex
                        val drag = activeDragHandler
                        if (drag != null) {
                            val composeDelta = pos - lastPos
                            lastPos = pos
                            dispatchCustomDragStep(target, drag, composeDelta, dragHorizontal)
                        } else {
                            var nodeDelta = lastPos - pos
                            lastPos = pos
                            // 1. Unwind any active stretch opposing this drag before scrolling (API
                            // 31+).
                            if (nodeDelta != 0f) {
                                nodeDelta -= target.consumeOverscroll(nodeDelta, crossPos)
                            }
                            // 2. Nested scroll pipeline: ancestors' onPreScroll (outermost first),
                            //    innermost scroller, ancestors' onPostScroll & same-axis hand-off
                            // (innermost first).
                            val composeDelta = -nodeDelta
                            val unconsumedCompose =
                                dispatchNestedScrollStep(
                                    target,
                                    composeDelta,
                                    dragHorizontal,
                                    crow.ui.NestedScrollSource.Drag,
                                )
                            // 3. Only what remains after all ancestors decline pulls overscroll on
                            // the innermost scroller.
                            if (
                                unconsumedCompose != 0f &&
                                    unconsumedCompose * composeDelta > 0f &&
                                    target.isScrollable
                            ) {
                                target.pullOverscroll(context, -unconsumedCompose, crossPos)
                            }
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val selecting = textSelectionTouchOrNull
                if (selecting?.isDragging == true) {
                    selecting.up()
                    longPressFired = true // a handle's touch is no tap on what's under it
                }
                val finishedHandleField = draggingHandleField
                if (finishedHandleField != null) {
                    draggingHandleField = null
                    draggingHandle = TextFieldNode.HANDLE_NONE
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (finishedHandleField.state?.selection?.collapsed == false) {
                        showTextMenu(finishedHandleField)
                    }
                    return true
                }
                val pointerId = activePointerId
                val index = event.findPointerIndex(pointerId)
                if (index >= 0) {
                    tracker.addMovement(event)
                    val ex = event.getX(index)
                    val ey = event.getY(index)
                    glassTouches?.touchEnd()
                    if (dragging) {
                        val drag2D = activeDrag2DHandler
                        val drag = activeDragHandler
                        if (drag2D != null) {
                            tracker.computeCurrentVelocity(1000, maxFling.toFloat())
                            val vx = tracker.getXVelocity(pointerId)
                            val vy = tracker.getYVelocity(pointerId)
                            drag2D.interaction?.set(crow.style.Interaction.DRAGGED, false)
                            activeDrag2DHandler = null
                            drag2D.onDragStopped?.let { stopped ->
                                drag2D.invoke { stopped(crow.ui.Velocity(vx, vy)) }
                            }
                            flush()
                        } else if (drag != null) {
                            tracker.computeCurrentVelocity(1000, maxFling.toFloat())
                            val rawVel =
                                if (dragHorizontal) tracker.getXVelocity(pointerId)
                                else tracker.getYVelocity(pointerId)
                            val directedVel = if (drag.reverseDirection) -rawVel else rawVel
                            val dragTarget = scrollTarget
                            val delegated = customDragDelegatedToNested
                            customDragDelegatedToNested = false
                            drag.interaction?.set(crow.style.Interaction.DRAGGED, false)
                            activeDragHandler = null
                            drag.onDragStopped?.let { stopped ->
                                withChangeOrigin(ChangeOrigin.Person) {
                                    drag.invoke { stopped(directedVel) }
                                }
                            }
                            if (delegated && dragTarget != null) {
                                endGestureWithoutFling(dragTarget, rawVel)
                            }
                            flush()
                        } else {
                            val target = scrollTarget
                            val wasStretched = target?.isOverscrollStretched == true
                            target?.releaseOverscroll()
                            tracker.computeCurrentVelocity(1000, maxFling.toFloat())
                            val axisVel =
                                if (dragHorizontal) tracker.getXVelocity(pointerId)
                                else tracker.getYVelocity(pointerId)
                            var flingHandled = false
                            if (
                                target != null &&
                                    !wasStretched &&
                                    kotlin.math.abs(axisVel) > minFling
                            ) {
                                flingHandled = true
                                val initialVel = axisVelocity(axisVel, dragHorizontal)
                                val preConsumed = dispatchPreFling(target, initialVel)
                                val remainingVel = initialVel - preConsumed
                                val remAxis = axisOf(remainingVel, dragHorizontal)
                                val nodeDir = if (remAxis < 0f) 1 else -1
                                val sameDir = remAxis * axisVel > 0f
                                val hasConnections = target.hasNestedScrollConnectionInChain()
                                val canScroll =
                                    canAnySameAxisScrollerScroll(target, dragHorizontal, nodeDir)
                                if (
                                    sameDir &&
                                        kotlin.math.abs(remAxis) > minFling &&
                                        (canScroll || hasConnections)
                                ) {
                                    // Relative: lazy lists don't know their total length, so a
                                    // fling feeds
                                    // deltas until it ends or no scroller/connection in the chain
                                    // can consume further.
                                    val nodeVel = (-remAxis).toInt()
                                    scroller.start(nodeVel.toFloat())
                                    lastFlingPos = 0
                                    pendingDelta = 0f
                                    ancestorPendingDelta = 0f
                                    flingTarget = target
                                    flingHorizontal = dragHorizontal
                                    flingInitialAxisVelocity = remAxis
                                    flingScrolledAny = false
                                    requestFlingFrame()
                                } else if (hasConnections) {
                                    dispatchPostFling(target, crow.ui.Velocity.Zero, remainingVel)
                                }
                            }
                            if (!flingHandled && target != null)
                                endGestureWithoutFling(target, if (wasStretched) 0f else axisVel)
                        }
                    } else if (!transformedInGesture) {
                        finishTap(node, ex, ey)
                    }
                } else {
                    glassTouches?.touchEnd()
                    finishActiveDragCancelled()
                    scrollTarget?.releaseOverscroll()
                    if (dragging) scrollTarget?.let { endGestureWithoutFling(it, 0f) }
                }
                activePointerId = MotionEvent.INVALID_POINTER_ID
                handedOverWithoutDrag = false
                tapDrag = null
                longPressTarget = null
                removeCallbacks(longPress)
                mainHandler.removeCallbacks(holdOpensMenu)
                sliding = false
                mainHandler.removeCallbacks(nodeLongPress)
                doubleTapCandidate = null
                downField = null
                pressed = null
                horizontalScrollTarget = null
                verticalScrollTarget = null
                drag2DTarget = null
                scrollTarget = null
                activeDragHandler = null
                activeDrag2DHandler = null
                pendingDelta = 0f
                ancestorPendingDelta = 0f
                dragging = false
                draggingHandleField = null
                draggingHandle = TextFieldNode.HANDLE_NONE
                transformTarget = null
                transforming = false
                transformedInGesture = false
                transformPointerId0 = MotionEvent.INVALID_POINTER_ID
                transformPointerId1 = MotionEvent.INVALID_POINTER_ID
                blockedTouch = false
                endExternalNestedScroll()
                return index >= 0
            }
            MotionEvent.ACTION_CANCEL -> {
                textSelectionTouchOrNull?.up()
                activePointerId = MotionEvent.INVALID_POINTER_ID
                handedOverWithoutDrag = false
                tapDrag = null
                longPressTarget = null
                glassTouches?.touchEnd()
                finishActiveDragCancelled()
                scrollTarget?.releaseOverscroll()
                if (dragging) scrollTarget?.let { endGestureWithoutFling(it, 0f) }
                endExternalNestedScroll()
                removeCallbacks(longPress)
                mainHandler.removeCallbacks(holdOpensMenu)
                sliding = false
                mainHandler.removeCallbacks(nodeLongPress)
                doubleTapCandidate = null
                downField = null
                pressed = null
                horizontalScrollTarget = null
                verticalScrollTarget = null
                drag2DTarget = null
                scrollTarget = null
                activeDrag2DHandler = null
                pendingDelta = 0f
                ancestorPendingDelta = 0f
                dragging = false
                draggingHandleField = null
                draggingHandle = TextFieldNode.HANDLE_NONE
                transformTarget = null
                transforming = false
                transformedInGesture = false
                transformPointerId0 = MotionEvent.INVALID_POINTER_ID
                transformPointerId1 = MotionEvent.INVALID_POINTER_ID
                blockedTouch = false
            }
        }
        return pressed != null
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        val node = root ?: return false
        return when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_MOVE -> {
                val chain = hoverScratch
                node.hoverChainAt(event.x.toInt(), event.y.toInt(), chain)
                setHovered(chain)
                hovered.isNotEmpty()
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                hoverScratch.clear()
                setHovered(hoverScratch)
                false
            }
            else -> super.onHoverEvent(event)
        }
    }

    /**
     * A drag ended without a fling (too slow, cancelled, or released while stretched): connections
     * still hear the gesture end, with the little velocity there was, as Compose's do, so a
     * half-collapsed bar or a pulled refresh indicator can settle.
     */
    private fun endGestureWithoutFling(target: LNode, axisVel: Float) {
        if (!target.hasNestedScrollConnectionInChain()) return
        val v = axisVelocity(axisVel, dragHorizontal)
        val pre = dispatchPreFling(target, v)
        dispatchPostFling(target, crow.ui.Velocity.Zero, v - pre)
    }

    /** Cancels an active fling targeting [node] so programmatic scrolls never fight it. */
    internal fun cancelFling(node: LNode) {
        if (flingTarget === node) {
            scroller.stop()
            flingTarget = null
        }
    }

    /** Stops any programmatic scroll animation along [target]'s ancestor chain on touch down. */
    private fun interruptScrollAnimations(target: LNode?): Boolean {
        var interrupted = false
        var cur = target
        while (cur != null) {
            if (cur.interruptScrollAnimation()) interrupted = true
            cur = cur.parent
        }
        return interrupted
    }

    private var flingFramePosted = false

    /**
     * Steps the fling at the start of a frame, before layout. Leaving that to [computeScroll] would
     * be too late: the platform calls it while drawing, so a list would be laid out at its new
     * position only in the next frame, one refresh behind.
     */
    private val flingFrame: (Long) -> Unit = {
        flingFramePosted = false
        if (flingTarget != null) {
            computeScroll()
            flush()
        }
    }

    private fun requestFlingFrame() {
        val clock = crow.motion.Motion.clock
        if (clock == null) {
            postInvalidateOnAnimation()
        } else if (!flingFramePosted) {
            flingFramePosted = true
            clock.requestFrame(flingFrame)
        }
    }

    /**
     * Moves a running fling to the current frame's time. Does nothing the second time in a frame,
     * so the platform calling it again while drawing is harmless.
     */
    override fun computeScroll() {
        val target = flingTarget ?: return
        if (target.isUnshownInTree() || target.hostOf(target) !== this) {
            cancelFling(target)
            return
        }
        if (!scroller.advance()) {
            flingTarget = null
            pendingDelta = 0f
            ancestorPendingDelta = 0f
            val consumed = axisVelocity(flingInitialAxisVelocity, flingHorizontal)
            dispatchPostFling(target, consumed, crow.ui.Velocity.Zero)
            return
        }
        val curr = scroller.position
        val nodeDelta = curr - lastFlingPos
        lastFlingPos = curr
        if (nodeDelta != 0) {
            val composeDelta = -nodeDelta.toFloat()
            val unconsumedCompose =
                dispatchNestedScrollStep(
                    target,
                    composeDelta,
                    flingHorizontal,
                    crow.ui.NestedScrollSource.Fling,
                )
            if (kotlin.math.abs(unconsumedCompose) < kotlin.math.abs(composeDelta)) {
                flingScrolledAny = true
            }
            if (unconsumedCompose != 0f && unconsumedCompose * composeDelta > 0f) {
                val leftoverAxis =
                    if (!flingScrolledAny) {
                        flingInitialAxisVelocity
                    } else {
                        val rawSpeed = scroller.speed
                        val speed =
                            if (rawSpeed.isNaN() || rawSpeed < 0f) 0f
                            else minOf(rawSpeed, kotlin.math.abs(flingInitialAxisVelocity))
                        if (flingInitialAxisVelocity > 0f) speed else -speed
                    }
                val consumedAxis = flingInitialAxisVelocity - leftoverAxis
                val consumedVel = axisVelocity(consumedAxis, flingHorizontal)
                val leftoverVel = axisVelocity(leftoverAxis, flingHorizontal)
                scroller.stop() // reached an end
                flingTarget = null
                pendingDelta = 0f
                ancestorPendingDelta = 0f
                val postConsumed = dispatchPostFling(target, consumedVel, leftoverVel)
                val afterPostAxis = axisOf(leftoverVel - postConsumed, flingHorizontal)
                if (
                    afterPostAxis != 0f &&
                        afterPostAxis * flingInitialAxisVelocity > 0f &&
                        target.isScrollable
                ) {
                    target.absorbOverscroll(
                        context,
                        if (nodeDelta > 0) 1 else -1,
                        kotlin.math.abs(afterPostAxis),
                    )
                }
                return
            }
        }
        requestFlingFrame()
    }

    // --- Nested-scroll boundary hooks (AndroidX-free; overridden by interop subclasses) -----

    private val externalNestedConsumed = FloatArray(2)
    private var externalNestedScrollActive = false

    /**
     * Called when a scroll drag begins on [horizontal]; return true if an external parent
     * participates.
     */
    protected open fun onStartNestedScrollHook(horizontal: Boolean): Boolean = false

    /** Called when a scroll drag ends or is cancelled. */
    protected open fun onStopNestedScrollHook() {}

    /**
     * Gives an external nested-scroll parent first refusal on `(dx, dy)` (Compose sign: positive
     * right/down). Write what the parent consumed into `consumed[0]` (x) and `consumed[1]` (y).
     */
    protected open fun onNestedPreScrollHook(dx: Float, dy: Float, consumed: FloatArray) {}

    /**
     * Offers unconsumed scroll deltas `(unconsumedX, unconsumedY)` (Compose sign: positive
     * right/down) to an external nested-scroll parent after Crow's scrollers and connections ran.
     * Add any extra consumption into `consumed[0]` (X) and `consumed[1]` (Y).
     */
    protected open fun onNestedPostScrollHook(
        consumedX: Float,
        consumedY: Float,
        unconsumedX: Float,
        unconsumedY: Float,
        consumed: FloatArray,
    ) {}

    /**
     * Offers a fling velocity `(vx, vy)` to an external parent before Crow flings; true if
     * consumed.
     */
    protected open fun onNestedPreFlingHook(vx: Float, vy: Float): Boolean = false

    /** Reports a finished fling velocity `(vx, vy)` to an external parent. */
    protected open fun onNestedPostFlingHook(vx: Float, vy: Float, consumed: Boolean): Boolean =
        false

    /**
     * Finds the nearest enclosing Crow scroll container along [horizontal] for an embedded [child]
     * View.
     */
    protected fun findOuterScrollerForChild(child: View, horizontal: Boolean): LNode? {
        val nv =
            nativeViewNodes.firstOrNull { it.view === child || isDescendantView(it.view, child) }
                ?: return null
        var cur: LNode? = nv.parent
        while (cur != null) {
            if (cur.isScrollContainer && cur.scrollsHorizontally == horizontal) return cur
            cur = cur.parent
        }
        return null
    }

    /**
     * Scrolls a Crow [LNode] by [deltaPx] pixels along its scroll axis and notifies active
     * accessibility services if it moved. Returns the pixels reported as scrolled by
     * [LNode.scrollBy].
     */
    protected fun scrollNodeBy(node: LNode, deltaPx: Int): Int {
        val scrolled = node.scrollBy(deltaPx)
        if (scrolled != 0) accessibilityProvider?.onScrolled(node)
        return scrolled
    }

    /** Whether [node] can scroll further along [direction] (> 0 toward end, < 0 toward start). */
    protected fun canNodeScroll(node: LNode, direction: Int): Boolean = node.canScroll(direction)

    private fun isDescendantView(root: View, candidate: View): Boolean {
        var cur: android.view.ViewParent? = candidate.parent
        while (cur != null) {
            if (cur === root) return true
            cur = cur.parent
        }
        return false
    }

    private fun beginExternalNestedScroll(horizontal: Boolean) {
        if (!externalNestedScrollActive) {
            externalNestedScrollActive = onStartNestedScrollHook(horizontal)
        }
    }

    private fun endExternalNestedScroll() {
        if (externalNestedScrollActive) {
            externalNestedScrollActive = false
            onStopNestedScrollHook()
        }
    }

    private fun collectScrollAncestors(target: LNode) {
        scrollAncestors.clear()
        var node: LNode? = target
        while (node != null) {
            // Only connection owners participate in the outer-to-inner pre-scroll pass.
            if (node.nestedScrollConnections != null) scrollAncestors.add(node)
            node = node.parent
        }
    }

    private fun axisOffset(delta: Float, horizontal: Boolean): crow.ui.Offset =
        if (horizontal) crow.ui.Offset(delta, 0f) else crow.ui.Offset(0f, delta)

    private fun axisOf(offset: crow.ui.Offset, horizontal: Boolean): Float =
        if (horizontal) offset.x else offset.y

    private fun axisVelocity(vel: Float, horizontal: Boolean): crow.ui.Velocity =
        if (horizontal) crow.ui.Velocity(vel, 0f) else crow.ui.Velocity(0f, vel)

    private fun axisOf(vel: crow.ui.Velocity, horizontal: Boolean): Float =
        if (horizontal) vel.x else vel.y

    private fun canAnySameAxisScrollerScroll(
        target: LNode,
        horizontal: Boolean,
        nodeDirection: Int,
    ): Boolean {
        var node: LNode? = target
        while (node != null) {
            if (
                node.isScrollContainer &&
                    node.scrollsHorizontally == horizontal &&
                    node.canScroll(nodeDirection)
            ) {
                return true
            }
            node = node.parent
        }
        return false
    }

    /**
     * Scrolls [target] up or down by [by] pixels to follow a selection: a finger holding a handle
     * at the edge, or text that was looked for. Everything that follows a drag hears it, so a chat
     * pinned to its newest line lets go.
     */
    internal fun scrollForDrag(target: LNode, by: Int) {
        pendingDelta = 0f
        dispatchNestedScrollStep(target, -by.toFloat(), false, crow.ui.NestedScrollSource.Drag)
    }

    /**
     * Dispatches one scroll delta [composeDelta] (Compose sign: positive when finger moves
     * right/down, negative when finger moves left/up):
     * 1. Ancestors' `onPreScroll` (outermost first).
     * 2. [target]'s own `scrollBy`.
     * 3. Ancestors' `onPostScroll` and same-axis ancestor scroll containers (innermost first).
     *
     * Returns the unconsumed axis delta in Compose sign (0f when fully consumed or held as
     * sub-pixel remainder on a scroll container that has not hit its end).
     */
    private fun dispatchNestedScrollStep(
        target: LNode,
        composeDelta: Float,
        horizontal: Boolean,
        source: crow.ui.NestedScrollSource,
    ): Float {
        if (composeDelta == 0f) return 0f
        var connectionInvoked = false

        // 0. External nested-scroll parent pre-scroll (e.g. Compose AndroidViewHolder).
        var availOffset = axisOffset(composeDelta, horizontal)
        if (externalNestedScrollActive) {
            externalNestedConsumed[0] = 0f
            externalNestedConsumed[1] = 0f
            onNestedPreScrollHook(availOffset.x, availOffset.y, externalNestedConsumed)
            availOffset -= crow.ui.Offset(externalNestedConsumed[0], externalNestedConsumed[1])
        }

        // 1. Pre-scroll: outermost ancestor -> target's own connections (outer-to-inner chain
        // order).
        collectScrollAncestors(target)
        for (i in scrollAncestors.size - 1 downTo 0) {
            val conns = scrollAncestors[i].nestedScrollConnections ?: continue
            for (j in 0 until conns.size) {
                (conns[j] as? crow.ui.ScrollCoordinator)?.onScrollSource(target, horizontal)
                val c = conns[j].onPreScroll(availOffset, source)
                connectionInvoked = true
                availOffset -= c
            }
        }

        // 2. Innermost scroller (target).
        val forTargetCompose = axisOf(availOffset, horizontal)
        var targetConsumedCompose = 0f
        val postAvailCompose: Float
        if (forTargetCompose != 0f) {
            val nodeTotal = pendingDelta - forTargetCompose
            val whole = nodeTotal.toInt()
            val scrolled = if (whole != 0) target.scrollBy(whole) else 0
            if (scrolled != 0) {
                accessibilityProvider?.onScrolled(target)
                ancestorPendingDelta = 0f
            }
            val leftoverNode = nodeTotal - scrolled
            val hitEnd =
                (whole != 0 && scrolled != whole) ||
                    (leftoverNode != 0f && !target.canScroll(if (leftoverNode > 0f) 1 else -1))
            targetConsumedCompose = -scrolled.toFloat()
            if (hitEnd) {
                pendingDelta = 0f
                postAvailCompose = -leftoverNode
            } else {
                pendingDelta = leftoverNode
                postAvailCompose = 0f
            }
        } else {
            postAvailCompose = 0f
        }

        // 3. Post-scroll & same-axis ancestor hand-off: innermost -> outermost.
        var runningConsumed = axisOffset(targetConsumedCompose, horizontal)
        var runningAvail = axisOffset(postAvailCompose, horizontal)
        // A fully consumed step with no parent hooks has no post-scroll work.
        if (!connectionInvoked && !externalNestedScrollActive && postAvailCompose == 0f) return 0f
        var node: LNode? = target
        while (node != null) {
            if (
                node !== target && node.isScrollContainer && node.scrollsHorizontally == horizontal
            ) {
                val ancAvailCompose = axisOf(runningAvail, horizontal)
                if (ancAvailCompose != 0f) {
                    val ancNodeTotal = ancestorPendingDelta - ancAvailCompose
                    val ancWhole = ancNodeTotal.toInt()
                    val ancScrolled = if (ancWhole != 0) node.scrollBy(ancWhole) else 0
                    if (ancScrolled != 0) accessibilityProvider?.onScrolled(node)
                    val ancLeftoverNode = ancNodeTotal - ancScrolled
                    val ancHitEnd =
                        (ancWhole != 0 && ancScrolled != ancWhole) ||
                            (ancLeftoverNode != 0f &&
                                !node.canScroll(if (ancLeftoverNode > 0f) 1 else -1))
                    val ancConsumedCompose = -ancScrolled.toFloat()
                    runningConsumed += axisOffset(ancConsumedCompose, horizontal)
                    if (ancHitEnd) {
                        ancestorPendingDelta = 0f
                        runningAvail = axisOffset(-ancLeftoverNode, horizontal)
                    } else {
                        ancestorPendingDelta = ancLeftoverNode
                        runningAvail = crow.ui.Offset.Zero
                    }
                }
            }
            val conns = node.nestedScrollConnections
            if (conns != null) {
                for (j in conns.size - 1 downTo 0) {
                    val c = conns[j].onPostScroll(runningConsumed, runningAvail, source)
                    connectionInvoked = true
                    runningConsumed += c
                    runningAvail -= c
                }
            }
            node = node.parent
        }

        // 4. External nested-scroll parent post-scroll.
        if (externalNestedScrollActive) {
            externalNestedConsumed[0] = 0f
            externalNestedConsumed[1] = 0f
            onNestedPostScrollHook(
                runningConsumed.x,
                runningConsumed.y,
                runningAvail.x,
                runningAvail.y,
                externalNestedConsumed,
            )
            runningAvail -= crow.ui.Offset(externalNestedConsumed[0], externalNestedConsumed[1])
        }

        if (connectionInvoked) flush()
        return axisOf(runningAvail, horizontal)
    }

    /**
     * Dispatches one drag delta [composeDelta] for a `Modifier.draggable` target, cooperating with
     * enclosing `NestedScrollConnection`s (pre-scroll outermost-first, post-scroll innermost-first)
     * and same-axis ancestor scroll containers for any delta the drag handler declines to consume.
     */
    private fun dispatchCustomDragStep(
        target: LNode,
        drag: DragHandler,
        composeDelta: Float,
        horizontal: Boolean,
    ) {
        if (composeDelta == 0f) return

        // 1. Pre-scroll: outermost ancestor -> target's own connections.
        collectScrollAncestors(target)
        var availOffset = axisOffset(composeDelta, horizontal)
        for (i in scrollAncestors.size - 1 downTo 0) {
            val conns = scrollAncestors[i].nestedScrollConnections ?: continue
            for (j in 0 until conns.size) {
                val c = conns[j].onPreScroll(availOffset, crow.ui.NestedScrollSource.Drag)
                availOffset -= c
            }
        }

        // 2. The drag handler itself.
        val forDrag = axisOf(availOffset, horizontal)
        val dragConsumedCompose: Float
        val postAvailCompose: Float
        if (forDrag != 0f) {
            val directed = if (drag.reverseDirection) -forDrag else forDrag
            val consumedDirected =
                withChangeOrigin(ChangeOrigin.Person) { drag.invoke { drag.onDelta(directed) } }
            dragConsumedCompose = if (drag.reverseDirection) -consumedDirected else consumedDirected
            postAvailCompose = forDrag - dragConsumedCompose
        } else {
            dragConsumedCompose = 0f
            postAvailCompose = 0f
        }

        // 3. Post-scroll & same-axis ancestor scroll hand-off: innermost -> outermost.
        var runningConsumed = axisOffset(dragConsumedCompose, horizontal)
        var runningAvail = axisOffset(postAvailCompose, horizontal)
        var node: LNode? = target
        while (node != null) {
            if (
                node !== target && node.isScrollContainer && node.scrollsHorizontally == horizontal
            ) {
                val ancAvailCompose = axisOf(runningAvail, horizontal)
                if (ancAvailCompose != 0f) {
                    val ancNodeTotal = ancestorPendingDelta - ancAvailCompose
                    val ancWhole = ancNodeTotal.toInt()
                    val ancScrolled = if (ancWhole != 0) node.scrollBy(ancWhole) else 0
                    if (ancScrolled != 0) accessibilityProvider?.onScrolled(node)
                    val ancLeftoverNode = ancNodeTotal - ancScrolled
                    val ancHitEnd =
                        (ancWhole != 0 && ancScrolled != ancWhole) ||
                            (ancLeftoverNode != 0f &&
                                !node.canScroll(if (ancLeftoverNode > 0f) 1 else -1))
                    val ancConsumedCompose = -ancScrolled.toFloat()
                    runningConsumed += axisOffset(ancConsumedCompose, horizontal)
                    if (ancHitEnd) {
                        ancestorPendingDelta = 0f
                        runningAvail = axisOffset(-ancLeftoverNode, horizontal)
                    } else {
                        ancestorPendingDelta = ancLeftoverNode
                        runningAvail = crow.ui.Offset.Zero
                    }
                }
            }
            val conns = node.nestedScrollConnections
            if (conns != null) {
                for (j in conns.size - 1 downTo 0) {
                    val c =
                        conns[j].onPostScroll(
                            runningConsumed,
                            runningAvail,
                            crow.ui.NestedScrollSource.Drag,
                        )
                    if (c.x != 0f || c.y != 0f) customDragDelegatedToNested = true
                    runningConsumed += c
                    runningAvail -= c
                }
            }
            node = node.parent
        }

        // 4. What nobody wanted: something elastic at its end gives to it.
        val leftover = axisOf(runningAvail, horizontal)
        val stretch = drag.onLeftover
        if (leftover != 0f && stretch != null) {
            withChangeOrigin(ChangeOrigin.Person) {
                drag.invoke { stretch(if (drag.reverseDirection) -leftover else leftover) }
            }
        }

        flush()
    }

    private fun dispatchPreFling(target: LNode, available: crow.ui.Velocity): crow.ui.Velocity {
        if (externalNestedScrollActive && onNestedPreFlingHook(available.x, available.y)) {
            return available
        }
        collectScrollAncestors(target)
        var consumed = crow.ui.Velocity.Zero
        var remaining = available
        var invoked = false
        for (i in scrollAncestors.size - 1 downTo 0) {
            val conns = scrollAncestors[i].nestedScrollConnections ?: continue
            for (j in 0 until conns.size) {
                val c = conns[j].onPreFling(remaining)
                invoked = true
                consumed += c
                remaining -= c
            }
        }
        if (invoked) flush()
        return consumed
    }

    private fun dispatchPostFling(
        target: LNode,
        consumed: crow.ui.Velocity,
        available: crow.ui.Velocity,
    ): crow.ui.Velocity {
        var totalConsumed = crow.ui.Velocity.Zero
        var runningConsumed = consumed
        var runningAvailable = available
        var invoked = false
        var node: LNode? = target
        while (node != null) {
            val conns = node.nestedScrollConnections
            if (conns != null) {
                for (j in conns.size - 1 downTo 0) {
                    val c = conns[j].onPostFling(runningConsumed, runningAvailable)
                    invoked = true
                    totalConsumed += c
                    runningConsumed += c
                    runningAvailable -= c
                }
            }
            node = node.parent
        }
        if (invoked) flush()
        if (externalNestedScrollActive) {
            onNestedPostFlingHook(
                runningAvailable.x,
                runningAvailable.y,
                runningConsumed != crow.ui.Velocity.Zero,
            )
        }
        return totalConsumed
    }

    // --- Accessibility (RFC §8.8) -----------------------------------------------------------

    internal var accessibilityProvider: NodeAccessibilityProvider? = null
        private set

    override fun getAccessibilityNodeProvider():
        android.view.accessibility.AccessibilityNodeProvider =
        accessibilityProvider ?: NodeAccessibilityProvider(this).also { accessibilityProvider = it }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        if (splashBlocksInput) return true
        val provider =
            accessibilityProvider
                ?: run {
                    val am =
                        context.getSystemService(Context.ACCESSIBILITY_SERVICE)
                            as? android.view.accessibility.AccessibilityManager
                    if (am?.isTouchExplorationEnabled == true) {
                        NodeAccessibilityProvider(this).also { accessibilityProvider = it }
                    } else {
                        null
                    }
                }
        if (provider != null && provider.dispatchHoverEvent(event)) return true
        return super.dispatchHoverEvent(event)
    }

    internal var semanticWindowInstance: SemanticWindow? = null
        private set

    internal fun semanticWindow(): SemanticWindow =
        semanticWindowInstance ?: SemanticWindow(this).also { semanticWindowInstance = it }

    internal fun notifyAccessibilityContentChanged() {
        accessibilityProvider?.onTreeUpdated()
        semanticWindowInstance?.onSemanticsOrLayoutUpdated()
    }

    // --- Focus, text input and the IME (RFC §10) --------------------------------------------

    /**
     * Manages single-node input focus and IME attachment for this host's [LNode] tree (RFC §8.5).
     */
    public val focus: FocusManager = FocusManager(this)

    private val imm: android.view.inputmethod.InputMethodManager
        get() =
            context.getSystemService(Context.INPUT_METHOD_SERVICE)
                as android.view.inputmethod.InputMethodManager

    private var downField: TextFieldNode? = null
    private var draggingHandleField: TextFieldNode? = null
    private var draggingHandle: Int = TextFieldNode.HANDLE_NONE
    private val fieldPoint = IntArray(2)
    private var longPressFired = false
    private var stopImeSync: (() -> Unit)? = null
    private var actionMode: android.view.ActionMode? = null
    private var textSelectionTouchOrNull: TextSelectionTouch? = null

    /** The window's text selection, made the first time there is one. */
    internal fun textSelectionTouch(): TextSelectionTouch =
        textSelectionTouchOrNull ?: TextSelectionTouch(this).also { textSelectionTouchOrNull = it }

    init {
        RenderWarmup.start()
        setWillNotDraw(false)
        isFocusable = true
        isFocusableInTouchMode = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    override fun onFocusChanged(
        gainFocus: Boolean,
        direction: Int,
        previouslyFocusedRect: android.graphics.Rect?,
    ) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) {
            focus.onHostFocusLost()
            flush()
        } else if (
            focus.focused == null && (direction == FOCUS_FORWARD || direction == FOCUS_BACKWARD)
        ) {
            if (focus.focusEdge(first = direction == FOCUS_FORWARD)) flush()
        }
    }

    override fun requestChildFocus(child: View?, focused: View?) {
        super.requestChildFocus(child, focused)
        // A native child (EditText, WebView, ComposeView) took focus: drop any Crow caret
        // without hiding the keyboard.
        focus.onHostFocusLost()
        flush()
    }

    private val longPress = Runnable {
        val field = downField ?: return@Runnable
        longPressFired = true
        withChangeOrigin(ChangeOrigin.Person) {
            focus.requestFocus(field)
            val state = field.state ?: return@withChangeOrigin
            val text = state.text
            val at = field.offsetAt(fieldPoint[0], fieldPoint[1]).coerceIn(0, text.length)
            // Select the word under the finger (or keep the caret on blank/empty text), then offer
            // the menu.
            if (text.isNotEmpty()) {
                val words = android.icu.text.BreakIterator.getWordInstance()
                words.setText(text)
                val end = if (at >= text.length) text.length else words.following(at)
                val start = if (end > 0) words.preceding(end).coerceAtLeast(0) else 0
                if (end > start && text.substring(start, end).isNotBlank())
                    state.edit { select(start, end) }
                else state.edit { select(at) }
            } else {
                state.edit { select(0) }
            }
        }
        flush()
        showTextMenu(field)
    }

    private fun tapField(field: TextFieldNode, x: Int, y: Int) {
        actionMode?.finish()
        withChangeOrigin(ChangeOrigin.Person) {
            focus.requestFocus(field)
            val state = field.state ?: return@withChangeOrigin
            val at = field.offsetAt(x, y)
            state.edit { select(at) }
        }
        flush()
    }

    override fun onCheckIsTextEditor(): Boolean = focus.focused is TextFieldNode

    override fun onCreateInputConnection(
        outAttrs: android.view.inputmethod.EditorInfo
    ): android.view.inputmethod.InputConnection? {
        val field = focus.focused as? TextFieldNode ?: return null
        val state = field.state ?: return null
        val secret = field.isPassword
        outAttrs.inputType = field.keyboardInputType
        // No fullscreen extract mode: the field stays visible above the keyboard.
        outAttrs.imeOptions =
            field.imeOptions or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN or
                if (secret) {
                    android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                } else {
                    0
                }
        outAttrs.initialSelStart = state.selection.start
        outAttrs.initialSelEnd = state.selection.end
        if (android.os.Build.VERSION.SDK_INT >= 30) outAttrs.setInitialSurroundingText(state.text)
        return CrowInputConnection(this, field, state)
    }

    internal fun focusMoved(old: LNode?, new: LNode?) {
        actionMode?.finish()
        stopImeSync?.invoke()
        stopImeSync = null
        if (new != null) {
            focusedChild?.clearFocus()
        }
        if (new is TextFieldNode) {
            val state = new.state
            if (state != null) {
                // Tell the IME about every change: the selection, or a restart when its view is
                // wrong.
                stopImeSync = state.addChangeListener { change ->
                    if (change.needsRestart) {
                        imm.restartInput(this)
                    } else {
                        val sel = state.selection
                        val composition = state.composition
                        imm.updateSelection(
                            this,
                            sel.min,
                            sel.max,
                            composition?.min ?: -1,
                            composition?.max ?: -1,
                        )
                    }
                }
            }
            requestFocus()
            imm.restartInput(this) // a new field: new EditorInfo, without hiding the keyboard
            imm.showSoftInput(this, 0)
        } else if (old is TextFieldNode) {
            imm.hideSoftInputFromWindow(windowToken, 0)
            imm.restartInput(this)
        }
        accessibilityProvider?.onFocusChanged(old, new)
    }

    /** Called by [FocusManager.onHostFocusLost] when focus moved to an external/child View. */
    internal fun focusLostToExternalView(old: LNode) {
        actionMode?.finish()
        stopImeSync?.invoke()
        stopImeSync = null
        accessibilityProvider?.onFocusChanged(old, null)
    }

    internal fun hideSoftInput() {
        imm.hideSoftInputFromWindow(windowToken, 0)
    }

    internal fun focusRefreshed(node: LNode) {
        // The IME hides itself on back while focus stays: tapping the field again must show it.
        if (node is TextFieldNode) imm.showSoftInput(this, 0)
    }

    internal fun imeAction(field: TextFieldNode, action: Int) {
        imeActionWithOrigin(field, action, ChangeOrigin.Person)
    }

    internal fun imeActionWithOrigin(field: TextFieldNode, action: Int, origin: ChangeOrigin) {
        withChangeOrigin(origin) {
            if (field.onImeAction?.let { cb -> field.invokeHandler { cb(action) } } != true) {
                when (action) {
                    android.view.inputmethod.EditorInfo.IME_ACTION_NEXT ->
                        if (!focus.moveFocus(forward = true)) focus.clearFocus()
                    android.view.inputmethod.EditorInfo.IME_ACTION_PREVIOUS ->
                        focus.moveFocus(forward = false)
                    else -> focus.clearFocus() // Done, Go, Search, Send
                }
            }
        }
        flush()
    }

    /**
     * Escape for the topmost overlay that dismisses on it; true when one took it (set by the
     * overlay host).
     */
    internal var escapeHandler: (() -> Boolean)? = null

    /**
     * Told of every touch-down, before hit testing (overlays that dismiss on a tap outside without
     * taking it).
     */
    internal var touchDownListener: ((x: Int, y: Int) -> Unit)? = null

    /** The glass surfaces on this host (made by the first `Modifier.glass`). */
    internal var glassRegistry: GlassRegistry? = null

    /**
     * Where touches go for interactive glass's swell and highlight (set while any glass exists).
     */
    internal var glassTouches: GlassRegistry? = null

    /**
     * Run on every touch down, before it is dispatched: a settle in progress stops under the
     * finger.
     */
    internal val touchDownHooks: ArrayList<() -> Unit> = ArrayList()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (splashBlocksInput) return true
        if (focusedChild != null && super.dispatchKeyEvent(event)) return true
        // ViewGroup.dispatchKeyEvent skips onKeyDown/onKeyUp when PFLAG_FOCUSED isn't set (e.g.
        // headless hosts or before window focus). Dispatch directly to this host like View did.
        return event.dispatch(this, keyDispatcherState, this)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (
            keyCode == KeyEvent.KEYCODE_ESCAPE &&
                withChangeOrigin(ChangeOrigin.Person) { escapeHandler?.invoke() == true }
        ) {
            flush() // input handlers flush synchronously (RFC §5.5)
            return true
        }
        val focused = focus.focused
        if (focused is TextFieldNode && editKey(focused, event)) return true
        val selecting = textSelectionTouchOrNull
        if (
            keyCode == KeyEvent.KEYCODE_C &&
                event.isCtrlPressed &&
                selecting?.act(android.R.id.copy) == true
        )
            return true
        if (
            focused != null &&
                withChangeOrigin(ChangeOrigin.Person) { focused.dispatchKeyEvent(event) }
        ) {
            flush()
            return true
        }
        when (keyCode) {
            // An arrow on a menu's button opens it, with the first or the last item focused.
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_UP ->
                if (
                    focused != null &&
                        event.hasNoModifiers() &&
                        openWithArrow(focused, last = keyCode == KeyEvent.KEYCODE_DPAD_UP)
                )
                    return true
            // Tab from anywhere (a text field handles its own in editKey).
            KeyEvent.KEYCODE_TAB ->
                if (event.hasNoModifiers() || event.isShiftPressed) {
                    if (focus.moveFocus(forward = !event.isShiftPressed)) return true
                }
            // Enter or Space presses a focused clickable; the click comes on key up, as for Views.
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_SPACE ->
                if (
                    focused != null &&
                        focused !is TextFieldNode &&
                        focused.onClick != null &&
                        focused.isEnabled
                ) {
                    if (event.repeatCount == 0) {
                        keyPressed = focused
                        focused.notifyPressed(true)
                        flush()
                    }
                    return true
                }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** The node pressed by Enter or Space, clicked when the key comes up. */
    private var keyPressed: LNode? = null

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val focused = focus.focused
        val pressedByKey = keyPressed
        if (
            pressedByKey != null &&
                (keyCode == KeyEvent.KEYCODE_ENTER ||
                    keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
                    keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                    keyCode == KeyEvent.KEYCODE_SPACE)
        ) {
            keyPressed = null
            pressedByKey.notifyPressed(false)
            if (pressedByKey === focused && pressedByKey.isEnabled && !event.isCanceled) {
                pressedByKey.onClick?.let {
                    withChangeOrigin(ChangeOrigin.Person) { pressedByKey.invokeClickHandler(it) }
                }
            }
            flush()
            return true
        }
        if (
            focused != null &&
                withChangeOrigin(ChangeOrigin.Person) { focused.dispatchKeyEvent(event) }
        ) {
            flush()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
        val focused = focus.focused
        if (
            focused != null &&
                withChangeOrigin(ChangeOrigin.Person) { focused.dispatchKeyEvent(event) }
        ) {
            flush()
            return true
        }
        return super.onKeyMultiple(keyCode, repeatCount, event)
    }

    /** Hardware keys (and key events sent by IMEs) for a focused text field. */
    internal fun editKey(field: TextFieldNode, event: KeyEvent): Boolean {
        val state = field.state ?: return false
        val text = state.text
        val sel = state.selection
        val handled =
            when {
                event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_A -> {
                    withChangeOrigin(ChangeOrigin.Person) { state.edit { select(0, length) } }
                    true
                }
                event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_C ->
                    contextMenuActionWithOrigin(field, android.R.id.copy, ChangeOrigin.Person)
                event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_X ->
                    contextMenuActionWithOrigin(field, android.R.id.cut, ChangeOrigin.Person)
                event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_V ->
                    contextMenuActionWithOrigin(field, android.R.id.paste, ChangeOrigin.Person)
                event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_Z -> {
                    withChangeOrigin(ChangeOrigin.Person) {
                        if (event.isShiftPressed) state.redo() else state.undo()
                    }
                    true
                }
                event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_Y -> {
                    withChangeOrigin(ChangeOrigin.Person) { state.redo() }
                    true
                }
                event.keyCode == KeyEvent.KEYCODE_DEL -> {
                    withChangeOrigin(ChangeOrigin.Person) {
                        if (!sel.collapsed) state.deleteRange(sel.min, sel.max)
                        else if (sel.min > 0)
                            state.deleteRange(graphemeBefore(text, sel.min), sel.min)
                    }
                    true
                }
                event.keyCode == KeyEvent.KEYCODE_FORWARD_DEL -> {
                    withChangeOrigin(ChangeOrigin.Person) {
                        if (!sel.collapsed) state.deleteRange(sel.min, sel.max)
                        else if (sel.max < text.length)
                            state.deleteRange(sel.max, graphemeAfter(text, sel.max))
                    }
                    true
                }
                event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                    event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val forward = event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                    val moved =
                        if (forward) graphemeAfter(text, sel.end) else graphemeBefore(text, sel.end)
                    withChangeOrigin(ChangeOrigin.Person) {
                        state.edit {
                            if (event.isShiftPressed) select(sel.start, moved)
                            else
                                select(
                                    if (sel.collapsed) moved else if (forward) sel.max else sel.min
                                )
                        }
                    }
                    true
                }
                event.keyCode == KeyEvent.KEYCODE_MOVE_HOME -> {
                    withChangeOrigin(ChangeOrigin.Person) {
                        state.edit { select(if (event.isShiftPressed) sel.start else 0, 0) }
                    }
                    true
                }
                event.keyCode == KeyEvent.KEYCODE_MOVE_END -> {
                    withChangeOrigin(ChangeOrigin.Person) {
                        state.edit {
                            select(if (event.isShiftPressed) sel.start else length, length)
                        }
                    }
                    true
                }
                event.keyCode == KeyEvent.KEYCODE_TAB ->
                    withChangeOrigin(ChangeOrigin.Person) {
                        focus.moveFocus(forward = !event.isShiftPressed)
                    }
                event.keyCode == KeyEvent.KEYCODE_ENTER ||
                    event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (field.singleLine) {
                        imeActionWithOrigin(
                            field,
                            field.imeOptions and
                                android.view.inputmethod.EditorInfo.IME_MASK_ACTION,
                            ChangeOrigin.Person,
                        )
                    } else {
                        withChangeOrigin(ChangeOrigin.Person) { state.commitText("\n", 1) }
                    }
                    true
                }
                event.unicodeChar != 0 && !event.isCtrlPressed -> {
                    withChangeOrigin(ChangeOrigin.Person) {
                        state.commitText(String(Character.toChars(event.unicodeChar)), 1)
                    }
                    true
                }
                else -> false
            }
        if (handled) flush()
        return handled
    }

    /** Clipboard and selection commands from the menu, the IME or shortcuts. */
    internal fun contextMenuAction(field: TextFieldNode, id: Int): Boolean =
        contextMenuActionWithOrigin(field, id, ChangeOrigin.Person)

    internal fun contextMenuActionWithOrigin(
        field: TextFieldNode,
        id: Int,
        origin: ChangeOrigin,
    ): Boolean {
        val state = field.state ?: return false
        val clipboard =
            context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val sel = state.selection
        val selected = state.text.substring(sel.min, sel.max)
        when (id) {
            android.R.id.selectAll -> withChangeOrigin(origin) { state.edit { select(0, length) } }
            android.R.id.copy -> {
                if (field.isPassword) return false
                if (selected.isNotEmpty())
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText(null, selected))
            }
            android.R.id.cut -> {
                if (field.isPassword) return false
                if (selected.isNotEmpty()) {
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText(null, selected))
                    withChangeOrigin(origin) { state.edit { delete(sel.min, sel.max) } }
                }
            }
            android.R.id.paste -> {
                val clip =
                    clipboard.primaryClip
                        ?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)
                        ?.coerceToText(context)
                        ?.toString() ?: return true
                withChangeOrigin(origin) {
                    state.edit {
                        replace(sel.min, sel.max, clip)
                        select(sel.min + clip.length)
                    }
                }
            }
            else -> return false
        }
        flush()
        return true
    }

    internal fun populateTextMenu(field: TextFieldNode, menu: android.view.Menu) {
        if (!field.isPassword) {
            menu.add(0, android.R.id.cut, 0, android.R.string.cut)
            menu.add(0, android.R.id.copy, 1, android.R.string.copy)
        }
        menu.add(0, android.R.id.paste, 2, android.R.string.paste)
        menu.add(0, android.R.id.selectAll, 3, android.R.string.selectAll)
    }

    internal fun showTextMenu(field: TextFieldNode) {
        actionMode?.finish()
        val bounds = IntArray(3)
        val origin = IntArray(2)
        actionMode =
            startActionMode(
                object : android.view.ActionMode.Callback2() {
                    override fun onCreateActionMode(
                        mode: android.view.ActionMode,
                        menu: android.view.Menu,
                    ): Boolean {
                        populateTextMenu(field, menu)
                        return true
                    }

                    override fun onPrepareActionMode(
                        mode: android.view.ActionMode,
                        menu: android.view.Menu,
                    ): Boolean = false

                    override fun onActionItemClicked(
                        mode: android.view.ActionMode,
                        item: android.view.MenuItem,
                    ): Boolean {
                        contextMenuAction(field, item.itemId)
                        if (item.itemId != android.R.id.selectAll) mode.finish()
                        return true
                    }

                    override fun onDestroyActionMode(mode: android.view.ActionMode) {
                        if (actionMode === mode) actionMode = null
                    }

                    override fun onGetContentRect(
                        mode: android.view.ActionMode,
                        view: View,
                        outRect: android.graphics.Rect,
                    ) {
                        field.positionInRoot(origin)
                        field.caretBounds(bounds)
                        outRect.set(
                            origin[0] + bounds[0],
                            origin[1] + bounds[1],
                            origin[0] + bounds[0] + 1,
                            origin[1] + bounds[2],
                        )
                    }
                },
                android.view.ActionMode.TYPE_FLOATING,
            )
    }

    private fun graphemeBefore(text: String, offset: Int): Int {
        val it = android.icu.text.BreakIterator.getCharacterInstance()
        it.setText(text)
        return it.preceding(offset).coerceAtLeast(0)
    }

    private fun graphemeAfter(text: String, offset: Int): Int {
        val it = android.icu.text.BreakIterator.getCharacterInstance()
        it.setText(text)
        val next = it.following(offset)
        return if (next == android.icu.text.BreakIterator.DONE) text.length else next
    }
}

/** How many layers around one that grew get their room in the same frame. */
private const val MOST_ROOM_PASSES = 4
