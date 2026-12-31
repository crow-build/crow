@file:OptIn(InternalUiTestApi::class)

package crow.ui.test

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Insets
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View.MeasureSpec
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ApplicationProvider
import crow.motion.Animatable
import crow.motion.FrameClock
import crow.motion.Motion
import crow.runtime.LayoutDirection
import crow.runtime.LocalProcessHost
import crow.runtime.ProcessHost
import crow.runtime.TestAppHost
import crow.runtime.Ui
import crow.signals.Owner
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.ui.Dp
import crow.ui.SemanticWindow
import crow.ui.attachHeadlessSplash
import crow.ui.semanticWindow
import crow.ui.node.CrowView
import crow.ui.node.InternalUiTestApi
import crow.ui.node.LNode
import crow.ui.node.LazyGridNode
import crow.ui.node.LazyListNode
import crow.ui.node.SpinnerNode
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNode
import crow.ui.node.resetNodeAnimations
import crow.ui.node.resetShaderClock
import crow.ui.setContent
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import org.robolectric.shadows.ShadowLooper

/**
 * Axis-aligned node bounds in density-independent pixels, relative to the host's top-left corner.
 * Returned by [HeadlessApp.find], [HeadlessApp.findOrNull], and [HeadlessApp.findAll] so tests can
 * assert layout geometry or target [HeadlessApp.tap] / [HeadlessApp.drag] coordinates.
 */
public data class Bounds(
    public val left: Float,
    public val top: Float,
    public val right: Float,
    public val bottom: Float,
) {
    /** Box width in dp (`right - left`). */
    public val width: Float
        get() = right - left

    /** Box height in dp (`bottom - top`). */
    public val height: Float
        get() = bottom - top

    /** Horizontal midpoint in dp, suitable for [HeadlessApp.tap]. */
    public val centerX: Float
        get() = (left + right) / 2f

    /** Vertical midpoint in dp, suitable for [HeadlessApp.tap]. */
    public val centerY: Float
        get() = (top + bottom) / 2f
}

/**
 * Launch splash overlay configuration for [headless] (`SPLASH.md` §5).
 *
 * Lets JVM tests render and step through held splash frames, default spring exits, solid-color
 * background fades (`icon == null`), `Modifier.splashTarget()` shared-element flights, and
 * reduced-motion crossfades deterministically without a device.
 *
 * @param backgroundColor Full-screen splash background ARGB color.
 * @param icon Optional splash icon [Drawable]; `null` renders a solid-color background fade only.
 * @param iconBackgroundColor Optional circular backdrop ARGB color behind [icon] (also selects
 *   Android 12's 240 dp canvas / 160 dp visible circle geometry instead of 288 dp / 192 dp when
 *   [iconVisiblePx] is `null`).
 * @param iconVisiblePx Optional bounds of the visible icon in host pixels, as Android 12+'s
 *   `SplashScreenView.iconView` reports them (the canvas's middle two thirds); `null` uses centered
 *   Android 12 geometry.
 */
public data class HeadlessSplash(
    public val backgroundColor: Int,
    public val icon: Drawable? = null,
    public val iconBackgroundColor: Int? = null,
    public val iconVisiblePx: Rect? = null,
)

/**
 * Mounts [content] in a [CrowView] under Robolectric with a deterministic scheduler and animation
 * clock, and runs the initial layout and draw pass.
 *
 * Pass [splash] to attach Crow's launch splash overlay (`SPLASH.md` §§3 & 5) before the initial
 * frame so hold, exit, shared-element flight, and reduced-motion frames can be rendered and
 * inspected deterministically.
 *
 * Close the returned [HeadlessApp] (or wrap it in `use { }`) when done so the mounted [Owner] is
 * disposed and the process-global [Reactivity.scheduler] and [Motion.clock] are restored.
 */
public fun headless(
    widthDp: Int = 411,
    heightDp: Int = 891,
    density: Float = 2.625f,
    fontScale: Float = 1f,
    processHost: ProcessHost? = null,
    layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    reducedMotion: Boolean = false,
    splash: HeadlessSplash? = null,
    darkTheme: Boolean = false,
    content: @Ui () -> Unit,
): HeadlessApp {
    FirstImageDecode.finish()
    val app =
        HeadlessApp(
            widthDp = widthDp,
            heightDp = heightDp,
            density = density,
            fontScale = fontScale,
            initialLayoutDirection = layoutDirection,
            initialReducedMotion = reducedMotion,
            initialDarkTheme = darkTheme,
        )
    app.appHost.attachProcessHost(processHost)
    val owner =
        app.host.setContent(savedInstanceState = null, appHost = app.appHost) {
            app.semanticWindow = semanticWindow()
            LocalProcessHost(processHost) {
                content()
            }
        }
    if (splash != null) {
        app.host.attachHeadlessSplash(
            backgroundColor = splash.backgroundColor,
            icon = splash.icon,
            iconBackgroundColor = splash.iconBackgroundColor,
            iconVisiblePx = splash.iconVisiblePx,
        )
    }
    app.mount(owner)
    return app
}

/**
 * A live, deterministically driven Crow UI host for JVM tests and agent verification.
 *
 * Every frame step advances Robolectric's main looper clock, delivers pending [Motion.clock]
 * animation callbacks, advances active [android.widget.OverScroller] flings, flushes the reactive
 * graph, and runs measure/layout/draw when dirty.
 */
public class HeadlessApp
internal constructor(
    widthDp: Int,
    heightDp: Int,
    /** Display density (`px / dp`). */
    public val density: Float,
    fontScale: Float,
    initialLayoutDirection: LayoutDirection = LayoutDirection.Ltr,
    initialReducedMotion: Boolean = false,
    initialDarkTheme: Boolean = false,
) : AutoCloseable {
    /** Viewport width in density-independent pixels (updated by [resize]). */
    public var widthDp: Int = widthDp
        private set

    /** Viewport height in density-independent pixels (updated by [resize]). */
    public var heightDp: Int = heightDp
        private set

    /** Viewport width in physical pixels (updated by [resize]). */
    public var widthPx: Int = (widthDp * density + 0.5f).toInt()
        private set

    /** Viewport height in physical pixels (updated by [resize]). */
    public var heightPx: Int = (heightDp * density + 0.5f).toInt()
        private set

    private val previousScheduler: Scheduler = Reactivity.scheduler
    private val previousClock: FrameClock? = Motion.clock
    private val previousTimeScale: Float = Motion.timeScale

    private val scheduler = TestScheduler()
    private val clock = TestFrameClock()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingSplashTimeouts = LinkedHashSet<Runnable>()

    /** The underlying Android [CrowView] hosting the mounted tree. */
    public val host: CrowView

    /** The window's [SemanticWindow] handle, initialized when [headless] mounts content. */
    public lateinit var semanticWindow: SemanticWindow
        internal set

    /**
     * Controllable [TestAppHost] installed via [crow.runtime.LocalAppHost] for this headless
     * session.
     */
    public val appHost: TestAppHost =
        TestAppHost(
            initialDarkTheme = initialDarkTheme,
            initialFontScale = fontScale,
            initialDensity = density,
            initialLayoutDirection = initialLayoutDirection,
            initialReducedMotion = initialReducedMotion,
        )

    /**
     * Current resolved declarative window state (`SystemBars`, `KeepScreenOn`, `SecureWindow`,
     * `ScreenOrientation`).
     */
    public val windowState: crow.runtime.ResolvedWindowState
        get() = appHost.windowState

    /** Current highest-priority active Picture-in-Picture configuration, or `null`. */
    public val pipConfig: crow.runtime.PipConfig?
        get() = appHost.currentPipConfig()

    /**
     * Updates Picture-in-Picture mode on [appHost] and runs a frame so observers react immediately.
     */
    public fun setInPictureInPicture(inPip: Boolean) {
        checkNotClosed()
        appHost.setInPictureInPicture(inPip)
        frame(dtMillis = 0L)
    }

    /** Updates the host lifecycle state and runs a frame so observers react immediately. */
    public fun setLifecycle(next: crow.runtime.HostLifecycle) {
        checkNotClosed()
        appHost.setLifecycle(next)
        frame(dtMillis = 0L)
    }

    /** Delivers a [crow.runtime.MemoryPressure] notification and runs a frame. */
    public fun trimMemory(pressure: crow.runtime.MemoryPressure) {
        checkNotClosed()
        appHost.trimMemory(pressure)
        frame(dtMillis = 0L)
    }

    /**
     * Updates [crow.runtime.SystemConfig.isDarkTheme] and [crow.ui.systemDarkTheme] in lockstep
     * and runs a frame.
     */
    public fun setDarkTheme(dark: Boolean) {
        checkNotClosed()
        appHost.setDarkTheme(dark)
        val updated =
            Configuration(host.resources.configuration).apply {
                uiMode =
                    (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                        if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            }
        host.dispatchConfigurationChanged(updated)
        frame(dtMillis = 0L)
    }

    /** Updates [crow.runtime.SystemConfig.fontScale] and runs a frame. */
    public fun setFontScale(scale: Float) {
        checkNotClosed()
        appHost.setFontScale(scale)
        frame(dtMillis = 0L)
    }

    /** Updates [crow.runtime.SystemConfig.reducedMotion] and runs a frame. */
    public fun setReducedMotion(reduced: Boolean) {
        checkNotClosed()
        appHost.setReducedMotion(reduced)
        frame(dtMillis = 0L)
    }

    /**
     * Flips the host's [LayoutDirection] live (syncing both [appHost] and [host]'s underlying view
     * direction signal so the root node and `layoutDirection()` stay in lockstep) and runs a frame.
     */
    public fun setLayoutDirection(direction: LayoutDirection) {
        checkNotClosed()
        appHost.setLayoutDirection(direction)
        host.layoutDirection =
            if (direction == LayoutDirection.Rtl) {
                android.view.View.LAYOUT_DIRECTION_RTL
            } else {
                android.view.View.LAYOUT_DIRECTION_LTR
            }
        frame(dtMillis = 0L)
    }

    /** Dispatches an incoming deep link URI to `LocalAppHost` listeners and runs a frame. */
    public fun openDeepLink(uri: String) {
        checkNotClosed()
        appHost.openDeepLink(uri)
        frame(dtMillis = 0L)
    }

    /** Sets the grant status for [permission] (and optional prompt result) on [appHost]. */
    public fun setPermission(
        permission: String,
        status: crow.runtime.PermissionStatus,
        onPromptResult: crow.runtime.PermissionStatus = status,
    ) {
        checkNotClosed()
        appHost.setPermission(permission, status, onPromptResult)
        frame(dtMillis = 0L)
    }

    private var owner: Owner? = null
    private var backingBitmap: Bitmap =
        Bitmap.createBitmap(maxOf(1, widthPx), maxOf(1, heightPx), Bitmap.Config.ARGB_8888)
    private var backingCanvas: Canvas = Canvas(backingBitmap)
    private var nowNanos: Long = SystemClock.uptimeMillis() * 1_000_000L
    private var laidOut: Boolean = false
    private var drawn: Boolean = false
    private var closed: Boolean = false

    /** The mounted root [LNode]. */
    public val root: LNode
        get() = requireNotNull(host.root) { "Host has no root node" }

    init {
        Reactivity.scheduler = scheduler
        Motion.clock = clock
        Motion.timeScale = 1f
        resetNodeAnimations()
        resetShaderClock()
        resetAnimatableDriver()

        appHost.setSplashTimeoutScheduler { delayMillis, onTimeout ->
            val runnable =
                object : Runnable {
                    override fun run() {
                        pendingSplashTimeouts.remove(this)
                        if (!closed) {
                            onTimeout()
                            drainFlush()
                        }
                    }
                }
            pendingSplashTimeouts += runnable
            mainHandler.postDelayed(runnable, delayMillis)
            val cancel: () -> Unit = {
                if (pendingSplashTimeouts.remove(runnable)) {
                    mainHandler.removeCallbacks(runnable)
                }
            }
            cancel
        }

        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        baseContext.applicationInfo.flags =
            baseContext.applicationInfo.flags or
                android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
        val nightModeBits =
            if (initialDarkTheme) {
                Configuration.UI_MODE_NIGHT_YES
            } else {
                Configuration.UI_MODE_NIGHT_NO
            }
        val config =
            Configuration(baseContext.resources.configuration).apply {
                this.fontScale = fontScale
                this.densityDpi = (density * 160f + 0.5f).toInt()
                this.uiMode =
                    (this.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightModeBits
            }
        val themedContext = baseContext.createConfigurationContext(config)
        themedContext.resources.configuration.uiMode =
            (themedContext.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK.inv()) or nightModeBits
        themedContext.resources.displayMetrics.apply {
            this.density = this@HeadlessApp.density
            @Suppress("DEPRECATION")
            this.scaledDensity = this@HeadlessApp.density * fontScale
            this.densityDpi = (this@HeadlessApp.density * 160f + 0.5f).toInt()
            this.widthPixels = widthPx
            this.heightPixels = heightPx
        }

        host =
            CrowView(themedContext).apply {
                layoutDirection =
                    if (initialLayoutDirection == LayoutDirection.Rtl) {
                        android.view.View.LAYOUT_DIRECTION_RTL
                    } else {
                        android.view.View.LAYOUT_DIRECTION_LTR
                    }
            }
    }

    internal fun mount(owner: Owner) {
        this.owner = owner
        frame(dtMillis = 0L)
    }

    /**
     * Resizes the headless viewport to [widthDp] × [heightDp] and runs a frame so
     * [crow.ui.windowSize] and adaptive layouts update synchronously in place.
     */
    public fun resize(widthDp: Int, heightDp: Int) {
        checkNotClosed()
        require(widthDp > 0 && heightDp > 0) { "Viewport must be positive: ${widthDp}x$heightDp" }
        this.widthDp = widthDp
        this.heightDp = heightDp
        this.widthPx = (widthDp * density + 0.5f).toInt()
        this.heightPx = (heightDp * density + 0.5f).toInt()
        host.resources.displayMetrics.apply {
            this.widthPixels = widthPx
            this.heightPixels = heightPx
        }
        backingBitmap.recycle()
        backingBitmap =
            Bitmap.createBitmap(maxOf(1, widthPx), maxOf(1, heightPx), Bitmap.Config.ARGB_8888)
        backingCanvas = Canvas(backingBitmap)
        laidOut = false
        drawn = false
        frame(dtMillis = 0L)
    }

    /**
     * Gives the window the insets a phone reports, then runs a frame: a status bar of [statusBars]
     * at the top, a navigation bar of [navigationBars] at the bottom and, when [ime] is above zero,
     * a keyboard that tall. A headless window has no insets until this is called, so it is how a
     * test checks that edge-to-edge UI stays clear of the system bars (`navigationBarsPadding()`,
     * `safeDrawingPadding()`, a scaffold's padding) and follows the keyboard. The insets go through
     * the same path a device's do; call it again to change them.
     *
     * Needs Robolectric at API 30 or later (`sdk=34` in `robolectric.properties`).
     */
    public fun windowInsets(
        statusBars: Dp = Dp(0f),
        navigationBars: Dp = Dp(0f),
        ime: Dp = Dp(0f),
    ) {
        checkNotClosed()
        check(Build.VERSION.SDK_INT >= 30) {
            "windowInsets needs Robolectric at API 30+ (running ${Build.VERSION.SDK_INT})"
        }
        fun px(dp: Dp): Int = (dp.value * density + 0.5f).toInt()
        host.dispatchApplyWindowInsets(
            WindowInsets.Builder()
                .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, px(statusBars), 0, 0))
                .setInsets(
                    WindowInsets.Type.navigationBars(),
                    Insets.of(0, 0, 0, px(navigationBars)),
                )
                .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, px(ime)))
                .setVisible(WindowInsets.Type.ime(), ime.value > 0f)
                .build()
        )
        frame(dtMillis = 0L)
    }

    /** True while a reactive flush, animation frame, layout pass, redraw or fling is pending. */
    public fun hasPendingWork(): Boolean =
        scheduler.flushRequested ||
            clock.hasPending ||
            host.isLayoutRequested ||
            host.hasPendingFrame

    /**
     * Advances the headless host by one frame ([dtMillis] ms, default one 60 Hz frame): looper
     * timers -> motion clock -> fling scroller -> reactive flush -> layout -> draw.
     */
    public fun frame(dtMillis: Long = FRAME_MILLIS) {
        checkNotClosed()
        if (dtMillis > 0L) {
            ShadowLooper.idleMainLooper(dtMillis, TimeUnit.MILLISECONDS)
            nowNanos += if (dtMillis == FRAME_MILLIS) FRAME_NANOS else dtMillis * 1_000_000L
            clock.tick(nowNanos)
            host.computeScroll()
        } else {
            ShadowLooper.idleMainLooper()
        }
        drainFlush()
        if (!laidOut || host.isLayoutRequested) {
            host.measure(
                MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY),
            )
            host.layout(0, 0, widthPx, heightPx)
            laidOut = true
        }
        if (!drawn || host.hasPendingFrame) {
            backingBitmap.eraseColor(0)
            host.draw(backingCanvas)
            drawn = true
        }
    }

    /** Advances [count] frames in sequence. */
    public fun frames(count: Int) {
        require(count >= 0) { "count must be non-negative: $count" }
        repeat(count) { frame() }
    }

    /**
     * Advances frames until no flush, animation, layout, redraw or fling is pending, returning the
     * number of frames run. Throws if the UI is still requesting frames after [maxFrames] (e.g. an
     * indeterminate spinner; step those with [frames]).
     */
    public fun settle(maxFrames: Int = 600): Int {
        checkNotClosed()
        var count = 0
        while (hasPendingWork()) {
            if (count >= maxFrames) {
                val reasons = buildList {
                    if (scheduler.flushRequested) add("reactive flush")
                    if (clock.hasPending) add("motion clock")
                    if (host.isLayoutRequested) add("layout")
                    if (host.hasPendingFrame) add("draw/fling")
                }
                throw AssertionError(
                    "UI did not settle within $maxFrames frames (pending: ${reasons.joinToString()})"
                )
            }
            frame()
            count++
        }
        return count
    }

    // --- Inspection -------------------------------------------------------------------------

    /**
     * Returns a stable, deterministic text representation of the rendered node tree: kind, bounds
     * in dp, text, semantics (`role=`, `checked`/`unchecked`, `selected`, `disabled`,
     * `contentDescription=`, `range=`), hidden/dormant/inert/focused flags, scroll offsets, and
     * non-identity layer properties. Intended for golden-file and accessibility assertions.
     */
    public fun dump(includeAnchors: Boolean = false): String {
        checkNotClosed()
        val sb = StringBuilder()
        val pos = IntArray(2)
        appendDump(root, 0, includeAnchors, pos, sb)
        return sb.toString().trimEnd()
    }

    /**
     * Renders the host into an ARGB_8888 bitmap via Robolectric's software Canvas (RNG) and writes
     * it to [file] as a PNG. Treat PNGs as structural/layout checks: software canvases do not draw
     * HWUI elevation shadows or RenderNode layer effects identically to a physical device.
     */
    public fun png(file: File): File {
        checkNotClosed()
        if (!laidOut || host.isLayoutRequested) frame(dtMillis = 0L)
        val bitmap =
            Bitmap.createBitmap(maxOf(1, widthPx), maxOf(1, heightPx), Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            host.draw(canvas)
            file.parentFile?.mkdirs()
            file.outputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    "Failed to compress PNG to $file"
                }
            }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    /**
     * Returns the bounds in dp of the first visible, active node matching [text] on its text,
     * editable field value, or `contentDescription` (exact match first, then substring match).
     * Throws [AssertionError] with a tree dump if none matches.
     */
    public fun find(text: String): Bounds =
        findOrNull(text) ?: throw AssertionError("No visible node matching \"$text\"\n\n${dump()}")

    /** Like [find], returning null instead of throwing when no visible node matches [text]. */
    public fun findOrNull(text: String, onScreenOnly: Boolean = false): Bounds? {
        checkNotClosed()
        val exact = findNode(root, onScreenOnly) { node -> nodeText(node) == text }
        val hit =
            exact ?: findNode(root, onScreenOnly) { node -> nodeText(node)?.contains(text) == true }
        return hit?.let(::boundsOf)
    }

    /** Returns true if [bounds] overlaps the host viewport (`0..widthDp`, `0..heightDp`). */
    public fun isOnScreen(bounds: Bounds): Boolean =
        bounds.right > 0f && bounds.left < widthDp && bounds.bottom > 0f && bounds.top < heightDp

    /**
     * Returns the bounds in dp of every visible, active node matching [predicate] in tree order.
     */
    public fun findAll(predicate: (LNode) -> Boolean): List<Bounds> {
        checkNotClosed()
        val out = ArrayList<Bounds>()
        collectNodes(root, predicate, out)
        return out
    }

    // --- Scripted input ---------------------------------------------------------------------

    /** Taps the center of the node returned by [find] for [text] via real [MotionEvent]s. */
    public fun tap(text: String) {
        val bounds = findOrNull(text, onScreenOnly = true) ?: find(text)
        // A zero-size node can't be tapped on a device either: fail here instead of tapping beside
        // it.
        check(bounds.width > 0f && bounds.height > 0f) {
            "Node \"$text\" has no size ($bounds): nothing to tap"
        }
        check(bounds.centerX in 0f..widthDp.toFloat() && bounds.centerY in 0f..heightDp.toFloat()) {
            "Node \"$text\" is outside the viewport ($bounds, viewport ${widthDp}x${heightDp}dp)"
        }
        tap(bounds.centerX, bounds.centerY)
    }

    /**
     * Taps ([xDp], [yDp]) via real `ACTION_DOWN` and `ACTION_UP` [MotionEvent]s, then steps one
     * frame.
     */
    public fun tap(xDp: Float, yDp: Float) {
        checkNotClosed()
        val x = xDp * density
        val y = yDp * density
        val downTime = SystemClock.uptimeMillis()
        dispatchTouch(downTime, downTime, MotionEvent.ACTION_DOWN, x, y)
        ShadowLooper.idleMainLooper(FRAME_MILLIS, TimeUnit.MILLISECONDS)
        val upTime = SystemClock.uptimeMillis()
        dispatchTouch(downTime, upTime, MotionEvent.ACTION_UP, x, y)
        frame(dtMillis = 0L)
    }

    /**
     * Drags from ([fromXDp], [fromYDp]) to ([toXDp], [toYDp]) via real [MotionEvent]s. Holds
     * briefly at the end before releasing so [android.view.VelocityTracker] sees zero release
     * velocity (use [fling] to trigger an [android.widget.OverScroller] fling).
     */
    public fun drag(
        fromXDp: Float,
        fromYDp: Float,
        toXDp: Float,
        toYDp: Float,
        steps: Int = 10,
        durationMs: Long = 200L,
    ) {
        checkNotClosed()
        require(steps >= 1) { "steps must be >= 1: $steps" }
        val x0 = fromXDp * density
        val y0 = fromYDp * density
        val x1 = toXDp * density
        val y1 = toYDp * density
        val stepMs = maxOf(1L, durationMs / steps)
        val downTime = SystemClock.uptimeMillis()
        dispatchTouch(downTime, downTime, MotionEvent.ACTION_DOWN, x0, y0)
        for (i in 1..steps) {
            ShadowLooper.idleMainLooper(stepMs, TimeUnit.MILLISECONDS)
            val t = i.toFloat() / steps
            dispatchTouch(
                downTime,
                SystemClock.uptimeMillis(),
                MotionEvent.ACTION_MOVE,
                x0 + (x1 - x0) * t,
                y0 + (y1 - y0) * t,
            )
        }
        // Pause at the destination so release velocity decays to zero (pure drag, no fling).
        ShadowLooper.idleMainLooper(200L, TimeUnit.MILLISECONDS)
        dispatchTouch(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x1, y1)
        dispatchTouch(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x1, y1)
        frame(dtMillis = 0L)
    }

    /**
     * Swipes quickly from ([fromXDp], [fromYDp]) to ([toXDp], [toYDp]) and releases immediately so
     * [CrowView]'s [android.view.VelocityTracker] and [android.widget.OverScroller] start a real
     * fling. Call [frame] or [settle] afterwards to step the fling to completion.
     */
    public fun fling(
        fromXDp: Float,
        fromYDp: Float,
        toXDp: Float,
        toYDp: Float,
        steps: Int = 5,
        durationMs: Long = 60L,
    ) {
        checkNotClosed()
        require(steps >= 1) { "steps must be >= 1: $steps" }
        val x0 = fromXDp * density
        val y0 = fromYDp * density
        val x1 = toXDp * density
        val y1 = toYDp * density
        val stepMs = maxOf(1L, durationMs / steps)
        val downTime = SystemClock.uptimeMillis()
        dispatchTouch(downTime, downTime, MotionEvent.ACTION_DOWN, x0, y0)
        for (i in 1..steps) {
            ShadowLooper.idleMainLooper(stepMs, TimeUnit.MILLISECONDS)
            val t = i.toFloat() / steps
            dispatchTouch(
                downTime,
                SystemClock.uptimeMillis(),
                MotionEvent.ACTION_MOVE,
                x0 + (x1 - x0) * t,
                y0 + (y1 - y0) * t,
            )
        }
        dispatchTouch(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x1, y1)
        frame(dtMillis = 0L)
    }

    /**
     * Types [text] into the currently focused [TextFieldNode] through the host's real
     * [android.view.inputmethod.InputConnection]. `'\n'` sends `KEYCODE_ENTER` (triggering the
     * field's IME action on single-line fields) and `'\b'` sends `KEYCODE_DEL`.
     */
    public fun type(text: String) {
        checkNotClosed()
        check(host.onCheckIsTextEditor()) {
            "No TextField is focused; tap a TextField before calling type()"
        }
        val info = EditorInfo()
        val ic =
            checkNotNull(host.onCreateInputConnection(info)) {
                "Host returned null InputConnection"
            }
        try {
            for (ch in text) {
                when (ch) {
                    '\n' -> {
                        val now = SystemClock.uptimeMillis()
                        ic.sendKeyEvent(
                            KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0)
                        )
                        ic.sendKeyEvent(
                            KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0)
                        )
                    }
                    '\b' -> {
                        val now = SystemClock.uptimeMillis()
                        ic.sendKeyEvent(
                            KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL, 0)
                        )
                        ic.sendKeyEvent(
                            KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL, 0)
                        )
                    }
                    else -> ic.commitText(ch.toString(), 1)
                }
            }
        } finally {
            ic.closeConnection()
        }
        drainFlush()
        frame(dtMillis = 0L)
    }

    /**
     * Performs an IME editor action (defaults to the focused field's configured action) through
     * [android.view.inputmethod.InputConnection].
     */
    public fun imeAction(action: Int? = null) {
        checkNotClosed()
        check(host.onCheckIsTextEditor()) {
            "No TextField is focused; tap a TextField before calling imeAction()"
        }
        val info = EditorInfo()
        val ic =
            checkNotNull(host.onCreateInputConnection(info)) {
                "Host returned null InputConnection"
            }
        try {
            ic.performEditorAction(action ?: (info.imeOptions and EditorInfo.IME_MASK_ACTION))
        } finally {
            ic.closeConnection()
        }
        drainFlush()
        frame(dtMillis = 0L)
    }

    /** Dispatches a hardware key press (`ACTION_DOWN` + `ACTION_UP`) to the host. */
    public fun key(keyCode: Int, metaState: Int = 0) {
        checkNotClosed()
        val now = SystemClock.uptimeMillis()
        host.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState))
        host.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState))
        drainFlush()
        frame(dtMillis = 0L)
    }

    /**
     * Dispatches a Unicode character string via an Android `ACTION_MULTIPLE` [KeyEvent]
     * (`KEYCODE_UNKNOWN`) to the host—matching how international keyboards and IMEs deliver
     * non-ASCII characters (such as Persian, Arabic, accented Latin, or CJK) for typeahead testing.
     */
    public fun keyChar(text: String) {
        checkNotClosed()
        val now = SystemClock.uptimeMillis()
        @Suppress("DEPRECATION")
        host.dispatchKeyEvent(KeyEvent(now, text, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0))
        drainFlush()
        frame(dtMillis = 0L)
    }

    /** Dispatches a system back press to the host; returns whether the UI consumed it. */
    public fun back(): Boolean {
        checkNotClosed()
        val consumed = host.handleBack()
        drainFlush()
        frame(dtMillis = 0L)
        return consumed
    }

    override fun close() {
        if (closed) return
        closed = true
        for (runnable in pendingSplashTimeouts) {
            mainHandler.removeCallbacks(runnable)
        }
        pendingSplashTimeouts.clear()
        owner?.dispose()
        owner = null
        try {
            // Cancelled jobs' finally blocks run now, in this test, not in the next one's first
            // flush.
            drainFlush()
        } finally {
            resetNodeAnimations()
            resetShaderClock()
            resetAnimatableDriver()
            host.root = null
            backingBitmap.recycle()
            Reactivity.scheduler = previousScheduler
            Motion.clock = previousClock
            Motion.timeScale = previousTimeScale
        }
    }

    // --- Internals --------------------------------------------------------------------------

    /**
     * Drains `crow-motion`'s internal `Driver.requested` and `Driver.lastFrame` when an earlier
     * test closed while an [Animatable] was mid-flight on another [FrameClock].
     */
    private fun resetAnimatableDriver() {
        val probe = Animatable(0f)
        probe.animateTo(1f)
        probe.snapTo(0f)
        clock.tick(nowNanos)
    }

    private fun checkNotClosed() {
        check(!closed) { "HeadlessApp has been closed" }
    }

    private fun drainFlush() {
        scheduler.flushRequested = false
        flush()
    }

    private fun dispatchTouch(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        try {
            host.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun boundsOf(node: LNode): Bounds {
        val pos = IntArray(2)
        node.positionInRoot(pos)
        val left = pos[0] / density
        val top = pos[1] / density
        val right = (pos[0] + node.measuredWidth) / density
        val bottom = (pos[1] + node.measuredHeight) / density
        return Bounds(left, top, right, bottom)
    }

    private fun nodeText(node: LNode): String? =
        when (node) {
            is TextNode -> node.text.toString()
            is TextFieldNode -> node.state?.text
            else -> node.contentDescription
        }

    private fun isNodeVisible(node: LNode): Boolean {
        val b = boundsOf(node)
        var clipL = 0f
        var clipT = 0f
        var clipR = widthDp.toFloat()
        var clipB = heightDp.toFloat()
        var anc = node.parent
        while (anc != null) {
            if (
                anc.kind == LNode.SCROLL ||
                    anc.kind == LNode.HSCROLL ||
                    anc.kind == LNode.LAZY ||
                    anc.scrollsHorizontally ||
                    anc.maxScrollY > 0
            ) {
                val ab = boundsOf(anc)
                if (ab.left > clipL) clipL = ab.left
                if (ab.top > clipT) clipT = ab.top
                if (ab.right < clipR) clipR = ab.right
                if (ab.bottom < clipB) clipB = ab.bottom
            }
            anc = anc.parent
        }
        return b.right > clipL && b.left < clipR && b.bottom > clipT && b.top < clipB
    }

    private fun findNode(
        node: LNode,
        onScreenOnly: Boolean,
        predicate: (LNode) -> Boolean,
    ): LNode? {
        if (node.isHidden || node.isDormant || node.isInert || node.isUnplaced) return null
        if (predicate(node) && (!onScreenOnly || isNodeVisible(node))) return node
        for (i in 0 until node.childCount) {
            findNode(node.child(i), onScreenOnly, predicate)?.let {
                return it
            }
        }
        return null
    }

    private fun collectNodes(node: LNode, predicate: (LNode) -> Boolean, out: MutableList<Bounds>) {
        if (node.isHidden || node.isDormant || node.isInert || node.isUnplaced) return
        if (predicate(node)) out += boundsOf(node)
        for (i in 0 until node.childCount) {
            collectNodes(node.child(i), predicate, out)
        }
    }

    private fun appendDump(
        node: LNode,
        depth: Int,
        includeAnchors: Boolean,
        pos: IntArray,
        sb: StringBuilder,
    ) {
        val layer = node.layerProperties()
        val layerIdentity =
            abs(layer[0] - 1f) <= 0.005f &&
                abs(layer[1]) <= 0.05f &&
                abs(layer[2]) <= 0.05f &&
                abs(layer[3] - 1f) <= 0.005f &&
                abs(layer[4] - 1f) <= 0.005f &&
                abs(layer[5]) <= 0.05f
        if (!includeAnchors && isRegionAnchor(node, layerIdentity)) return

        repeat(depth) { sb.append("  ") }
        sb.append(kindName(node))
        node.positionInRoot(pos)
        sb.append(" (")
        sb.append(formatDp(pos[0] / density))
        sb.append(", ")
        sb.append(formatDp(pos[1] / density))
        sb.append(", ")
        sb.append(formatDp(node.measuredWidth / density))
        sb.append('x')
        sb.append(formatDp(node.measuredHeight / density))
        sb.append(')')

        roleName(node.role)?.let { sb.append(" role=").append(it) }
        when (node.checked) {
            LNode.CHECKED -> sb.append(" checked")
            LNode.UNCHECKED -> sb.append(" unchecked")
        }
        if (node.selected) sb.append(" selected")
        if (!node.isEnabled) sb.append(" disabled")
        node.contentDescription?.let {
            sb.append(" contentDescription=\"").append(escape(it)).append('"')
        }
        node.rangeInfo?.let { r ->
            if (r.size >= 3) {
                sb.append(" range=")
                    .append(formatFloat(r[0]))
                    .append('[')
                    .append(formatFloat(r[1]))
                    .append("..")
                    .append(formatFloat(r[2]))
                    .append(']')
            }
        }
        if (node.isHidden) sb.append(" hidden")
        if (node.isUnplaced) sb.append(" unplaced")
        if (node.isDormant) sb.append(" dormant")
        if (node.isInert) sb.append(" inert")
        if (node is TextFieldNode && node.isFocused) sb.append(" focused")
        if (node.kind == LNode.HSCROLL && node.scrollX != 0)
            sb.append(" scrollX=").append(formatDp(node.scrollX / density))
        if (node.kind == LNode.SCROLL && node.scrollY != 0)
            sb.append(" scrollY=").append(formatDp(node.scrollY / density))
        if (!layerIdentity) {
            if (abs(layer[0] - 1f) > 0.005f)
                sb.append(" alpha=").append(String.format(Locale.US, "%.2f", layer[0]))
            if (abs(layer[1] / density) > 0.05f)
                sb.append(" tx=").append(formatDp(layer[1] / density))
            if (abs(layer[2] / density) > 0.05f)
                sb.append(" ty=").append(formatDp(layer[2] / density))
            if (abs(layer[3] - 1f) > 0.005f || abs(layer[4] - 1f) > 0.005f) {
                sb.append(" scale=").append(String.format(Locale.US, "%.2f", layer[3]))
                if (abs(layer[3] - layer[4]) > 0.005f)
                    sb.append(',').append(String.format(Locale.US, "%.2f", layer[4]))
            }
            if (abs(layer[5]) > 0.05f)
                sb.append(" rotation=").append(String.format(Locale.US, "%.1f", layer[5]))
        }
        when (node) {
            is TextNode -> sb.append(" \"").append(escape(node.text.toString())).append('"')
            is TextFieldNode ->
                node.state?.let { sb.append(" value=\"").append(escape(it.text)).append('"') }
        }
        sb.append('\n')
        for (i in 0 until node.childCount) {
            appendDump(node.child(i), depth + 1, includeAnchors, pos, sb)
        }
    }

    private fun isRegionAnchor(node: LNode, layerIdentity: Boolean): Boolean =
        node::class == LNode::class &&
            node.kind == LNode.BOX &&
            node.width == 0 &&
            node.height == 0 &&
            node.measuredWidth == 0 &&
            node.measuredHeight == 0 &&
            node.childCount == 0 &&
            node.background == 0 &&
            node.role == LNode.ROLE_NONE &&
            node.checked == LNode.NOT_CHECKABLE &&
            !node.selected &&
            node.isEnabled &&
            node.contentDescription == null &&
            node.rangeInfo == null &&
            node.onClick == null &&
            !node.focusable &&
            !node.isHidden &&
            !node.isUnplaced &&
            !node.isDormant &&
            !node.isInert &&
            layerIdentity

    private fun kindName(node: LNode): String =
        when {
            node is LazyGridNode -> "LazyGrid"
            node is LazyListNode -> if (node.scrollsHorizontally) "LazyRow" else "LazyColumn"
            node is SpinnerNode -> "Spinner"
            else ->
                when (node.kind) {
                    LNode.BOX -> "Box"
                    LNode.ROW -> "Row"
                    LNode.COLUMN -> "Column"
                    LNode.SCROLL -> "Scroll"
                    LNode.TEXT -> "Text"
                    LNode.LAZY -> "Lazy"
                    LNode.IMAGE -> "Image"
                    LNode.TEXT_FIELD -> "TextField"
                    LNode.HSCROLL -> "HScroll"
                    else -> "Node(${node.kind})"
                }
        }

    private fun roleName(role: Int): String? =
        when (role) {
            LNode.ROLE_BUTTON -> "button"
            LNode.ROLE_CHECKBOX -> "checkbox"
            LNode.ROLE_SWITCH -> "switch"
            LNode.ROLE_RADIO -> "radio"
            LNode.ROLE_TAB -> "tab"
            LNode.ROLE_RADIO_GROUP -> "radio_group"
            LNode.ROLE_PROGRESS -> "progress"
            LNode.ROLE_SLIDER -> "slider"
            LNode.ROLE_LINK -> "link"
            LNode.ROLE_TAB_LIST -> "tab_list"
            else -> null
        }

    private fun formatDp(v: Float): String {
        val rounded = v.roundToInt()
        return if (abs(v - rounded) < 0.05f) rounded.toString()
        else String.format(Locale.US, "%.1f", v)
    }

    private fun formatFloat(v: Float): String {
        val rounded = v.roundToInt()
        return if (abs(v - rounded) < 0.005f) rounded.toString()
        else String.format(Locale.US, "%.2f", v)
    }

    private fun escape(s: String): String =
        buildString(s.length) {
            for (ch in s) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }

    private class TestScheduler : Scheduler {
        @Volatile var flushRequested: Boolean = false

        override fun requestFlush() {
            flushRequested = true
        }
    }

    private class TestFrameClock : FrameClock {
        private val pending = ArrayList<(Long) -> Unit>()
        val hasPending: Boolean
            get() = pending.isNotEmpty()

        override fun requestFrame(onFrame: (frameTimeNanos: Long) -> Unit) {
            pending += onFrame
        }

        fun tick(frameTimeNanos: Long) {
            if (pending.isEmpty()) return
            val batch = pending.toTypedArray()
            pending.clear()
            for (cb in batch) cb(frameTimeNanos)
        }
    }

    private companion object {
        const val FRAME_MILLIS = 16L
        const val FRAME_NANOS = 16_666_667L
    }
}
