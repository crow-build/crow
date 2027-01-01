package crow.ui

import crow.motion.Animatable
import crow.motion.Motion
import crow.motion.Spring
import crow.runtime.BackEvent
import crow.runtime.NavTransition
import crow.runtime.ScreenChange
import crow.runtime.UiRegion
import crow.signals.detachedRoot
import crow.signals.renderEffect
import crow.ui.node.CORNERS
import crow.ui.node.LNode
import crow.ui.node.PlatformCanvas
import crow.ui.node.PlatformHost
import crow.ui.node.hostAfterDraw
import crow.ui.node.hostHasDrawnOnce
import crow.ui.node.hostInvalidateLayers
import crow.ui.node.hostOverlays
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

/**
 * Crow UI's screen transitions (the default for every `NavHost`): a pushed screen slides in from
 * the edge over the previous one, which drifts a quarter of the way back (parallax); a pop reverses
 * both; a modal screen fades and grows in over the screen below, which stays put.
 *
 * Everything moves layers: during the animation no screen re-records or re-measures, and the host
 * draws each frame without visiting the tree. Each screen's position is one spring, so a back press
 * in the middle of a push reverses both screens from where they are, with their velocity.
 *
 * @param spring the motion of every screen change.
 */
public class SlideNavTransition(private val spring: Spring = Spring.Calm) : NavTransition {

    /**
     * One region's motion. Position: 0 at rest on screen, 1 off past the end edge (entering or
     * leaving), -1 covered (drifted back). Modal screens use 0 shown, 1 hidden.
     */
    private class RegionMotion(val region: NodeRegion, val modal: Boolean) : CancellableMotion {
        val position = Animatable(0f, threshold = 0.0005f)
        var done: (() -> Unit)? = null
        val prime = MountPrimeSlot()
        var pendingLaunch: (() -> Unit)? = null
        var pendingStartPos: Float = 0f
        var pendingStartVel: Float = 0f

        // A back gesture's last sample: the finger's velocity carries into the commit or cancel
        // spring.
        var seekPos = Float.NaN
        var seekNanos = 0L
        var seekVelocity = 0f
        private val nodes = ArrayList<LNode>()
        val stopApplying: () -> Unit = detachedRoot { dispose ->
            renderEffect({ position.value }) { p, _ -> apply(region, p) }
            dispose
        }

        /** Applies [p] now: the end callback runs before the binding would see the final value. */
        fun applyNow(p: Float) = apply(region, p)

        override fun cancel() {
            prime.cancel()
            pendingLaunch = null
            val end = done
            done = null
            position.snapTo(position.peek())
            stopApplying()
            if (region.motion === this) region.motion = null
            end?.invoke()
        }

        private fun apply(region: NodeRegion, p: Float) {
            val width = region.env.widthPx.toFloat()
            nodes.clear()
            region.collectNodes(nodes)
            for (node in nodes) {
                when {
                    modal ->
                        node.setLayerProperties(
                            alpha = 1f - p,
                            scaleX = 1f - MODAL_SHRINK * p,
                            scaleY = 1f - MODAL_SHRINK * p,
                        )
                    p >= 0f -> node.setLayerProperties(translationX = p * width)
                    else -> node.setLayerProperties(translationX = p * width * PARALLAX)
                }
            }
        }
    }

    /** The screen leaving in the change being animated (announced before the arriving one). */
    private var departing: NodeRegion? = null
    private var departingMotion: RegionMotion? = null

    /** Shared elements in flight, by key. */
    private val flights = HashMap<Any, Flight>()

    override fun animate(region: UiRegion, change: ScreenChange, modal: Boolean, done: () -> Unit) {
        val r = region as NodeRegion
        var pairedFrom: NodeRegion? = null
        var pairedDeparting: RegionMotion? = null
        when (change) {
            ScreenChange.Cover,
            ScreenChange.Exit -> {
                departing = r
                departingMotion = null
            }
            ScreenChange.Enter,
            ScreenChange.Reveal -> {
                pairedFrom = departing
                pairedDeparting = departingMotion
                departing = null
                departingMotion = null
                pairedFrom?.let { from -> flyShared(from, r) }
            }
        }
        if (modal && (change == ScreenChange.Cover || change == ScreenChange.Reveal)) {
            done() // the screen under a modal never moves
            return
        }
        val existing = r.motion as? RegionMotion
        if (existing == null && r.motion is CancellableMotion) {
            (r.motion as CancellableMotion).cancel()
        }
        val motion = existing ?: RegionMotion(r, modal).also { r.motion = it }
        motion.prime.cancel()
        motion.pendingLaunch = null
        // Superseded: the previous animation of this region ends now (its owner gets its callback).
        motion.done?.let {
            motion.done = null
            it()
        }
        if (existing == null) {
            // Where a screen with no motion yet starts from.
            val start =
                when (change) {
                    ScreenChange.Enter -> 1f
                    ScreenChange.Reveal -> -1f
                    ScreenChange.Cover,
                    ScreenChange.Exit -> 0f
                }
            motion.position.snapTo(start)
            motion.applyNow(start)
        }
        val target =
            when (change) {
                ScreenChange.Enter,
                ScreenChange.Reveal -> 0f
                ScreenChange.Cover -> if (modal) 0f else -1f
                ScreenChange.Exit -> 1f
            }
        motion.done = done
        // Letting go of a back gesture continues at the finger's speed (seek snapped with it).
        motion.seekPos = Float.NaN
        val startPos = motion.position.peek()
        val startVel = motion.position.velocity
        val launch: () -> Unit = {
            motion.pendingLaunch = null
            motion.position.animateTo(target, spring) { finished ->
                if (!finished) return@animateTo // superseded: handled above
                val end = motion.done
                motion.done = null
                // Settled: apply the final transform and tear down the detached tracking root so
                // covered screens don't leak it if they are later evicted or disposed.
                motion.applyNow(target)
                motion.stopApplying()
                if (r.motion === motion) r.motion = null
                end?.invoke()
            }
        }
        val primeHost =
            if (
                existing == null && (change == ScreenChange.Enter || change == ScreenChange.Reveal)
            ) {
                mountPrimeHost(r)
            } else {
                null
            }
        if (primeHost != null) {
            if (
                pairedDeparting != null &&
                    pairedDeparting.region === pairedFrom &&
                    pairedDeparting.done != null
            ) {
                val depLaunch = pairedDeparting.pendingLaunch
                if (depLaunch != null) {
                    pairedDeparting.pendingLaunch = null
                    pairedDeparting.position.snapTo(
                        pairedDeparting.pendingStartPos,
                        pairedDeparting.pendingStartVel,
                    )
                    pairedDeparting.applyNow(pairedDeparting.pendingStartPos)
                    pairedDeparting.prime.schedule(primeHost, depLaunch)
                }
            }
            motion.prime.schedule(primeHost, launch)
        } else {
            launch()
            if (
                (change == ScreenChange.Cover || change == ScreenChange.Exit) && motion.done != null
            ) {
                motion.pendingStartPos = startPos
                motion.pendingStartVel = startVel
                motion.pendingLaunch = launch
                departingMotion = motion
            }
        }
    }

    /**
     * Predictive back: the top screen follows the finger a little way out, the screen below comes a
     * little way back from behind. Committing or cancelling animates on from here.
     */
    override fun seek(region: UiRegion, change: ScreenChange, modal: Boolean, event: BackEvent) {
        val fraction = event.progress
        val r = region as NodeRegion
        val existing = r.motion as? RegionMotion
        if (existing == null && r.motion is CancellableMotion) {
            (r.motion as CancellableMotion).cancel()
        }
        val motion =
            existing
                ?: RegionMotion(r, modal).also {
                    r.motion = it
                    it.position.snapTo(if (change == ScreenChange.Reveal) -1f else 0f)
                }
        motion.prime.cancel()
        motion.pendingLaunch = null
        motion.done?.let {
            motion.done = null
            it() // a gesture supersedes whatever this screen was doing
        }
        // The fraction is the finger's distance over the width (see the host), so the top screen
        // stays under the finger and the one below drifts in with its parallax.
        val next =
            when (change) {
                ScreenChange.Exit -> if (modal) fraction * MODAL_PEEK else fraction
                ScreenChange.Reveal -> -1f + fraction
                ScreenChange.Enter,
                ScreenChange.Cover -> motion.position.peek()
            }
        val now = UiClock.uptimeNanos()
        if (!motion.seekPos.isNaN() && now > motion.seekNanos) {
            val v = (next - motion.seekPos) / ((now - motion.seekNanos) / 1e9f)
            motion.seekVelocity = 0.6f * v + 0.4f * motion.seekVelocity // smoothed over samples
        } else {
            motion.seekVelocity = 0f
        }
        motion.seekPos = next
        motion.seekNanos = now
        motion.position.snapTo(next, motion.seekVelocity)
    }

    override fun reset(region: UiRegion) {
        resetRegionLayers(region as NodeRegion)
    }

    // --- Shared elements ---------------------------------------------------------------------

    /** Starts a flight for every key shown on both screens. */
    private fun flyShared(from: NodeRegion, to: NodeRegion) {
        val shared = from.env.sharedElements
        if (shared.isEmpty()) return
        val fromNodes =
            HashSet<LNode>().also {
                val l = ArrayList<LNode>()
                from.collectNodes(l)
                it.addAll(l)
            }
        val toNodes =
            HashSet<LNode>().also {
                val l = ArrayList<LNode>()
                to.collectNodes(l)
                it.addAll(l)
            }
        val posScratch = IntArray(2)
        val startRect = FloatArray(4)
        val startInsets = FloatArray(2)
        val startRadii = FloatArray(CORNERS)
        for ((key, nodes) in shared) {
            val source =
                SharedTransitionDraw.pickNode(nodes, from.env) { it.isWithin(fromNodes) }
                    ?: continue
            val target =
                SharedTransitionDraw.pickNode(nodes, from.env) { it.isWithin(toNodes) } ?: continue
            val running = flights.remove(key)
            val rect: FloatArray
            val insets: FloatArray
            val radii: FloatArray
            if (running != null) {
                running.land() // turn around from where it is
                rect = running.currentRect.copyOf()
                insets = FloatArray(2)
                radii = running.currentRadii.copyOf()
            } else {
                SharedTransitionDraw.captureNodeGeometry(
                    source,
                    from.env,
                    posScratch,
                    startRect,
                    startInsets,
                    startRadii,
                )
                rect = startRect.copyOf()
                insets = startInsets.copyOf()
                radii = startRadii.copyOf()
            }
            if (rect[2] <= 0f || rect[3] <= 0f) continue // the source was never laid out
            Flight(key, from.env, source, target, rect, insets, radii)
                .also { flights[key] = it }
                .launch()
        }
    }

    private fun LNode.isWithin(regionNodes: Set<LNode>): Boolean {
        var node: LNode? = this
        while (node != null) {
            if (node in regionNodes) return true
            node = node.parent
        }
        return false
    }

    /**
     * One element flying from [start] (`[x, y, w, h]` in root px) to [target]'s place. Both real
     * nodes are invisible meanwhile (layer alpha 0); the host draws over the tree, each frame, the
     * source's content fading into the target's with uniform crop scaling inside a morphing rounded
     * clip, re-recording nothing. The crossfade also covers an arriving image that is still
     * decoding at its larger size.
     */
    private inner class Flight(
        private val key: Any,
        env: UiEnv,
        private val source: LNode,
        private val target: LNode,
        start: FloatArray,
        startInsets: FloatArray,
        startRadii: FloatArray,
    ) {
        private val progress = Animatable(0f, threshold = 0.0005f)
        private val host = target.hostOf(target)
        private val drawer = SharedFlightDrawer(env, source, target, start, startInsets, startRadii)
        val currentRect: FloatArray
            get() = drawer.currentRect

        val currentRadii: FloatArray
            get() = drawer.currentRadii

        private val draw: (PlatformCanvas) -> Unit = { canvas ->
            drawer.draw(canvas, progress.peek())
        }
        private var stopFollowing: (() -> Unit)? = null
        private var landed = false

        fun launch() {
            source.setLayerProperties(alpha = 0f)
            target.setLayerProperties(alpha = 0f)
            host?.hostOverlays?.add(draw)
            stopFollowing = detachedRoot { dispose ->
                renderEffect({ progress.value }) { _, _ -> host?.hostInvalidateLayers() }
                dispose
            }
            progress.animateTo(1f, spring) { finished -> if (finished) land() }
        }

        /**
         * Ends the flight once: the real nodes show again. A flight turned around lands early, and
         * its spring finishing later must not show nodes the next flight has hidden.
         */
        fun land() {
            if (landed) return
            landed = true
            if (flights[key] === this) flights.remove(key)
            stopFollowing?.invoke()
            stopFollowing = null
            host?.hostOverlays?.remove(draw)
            source.setLayerProperties(alpha = 1f)
            target.setLayerProperties(alpha = 1f)
            host?.hostInvalidateLayers()
        }
    }

    private companion object {
        /** How far a covered screen drifts back, as a fraction of the width. */
        const val PARALLAX = 0.25f

        /** How much smaller a modal screen starts. */
        const val MODAL_SHRINK = 0.06f

        /** How far a back gesture at full progress fades a modal screen. */
        const val MODAL_PEEK = 0.5f
    }
}

/** Axis along which [SharedAxisTransition] moves departing and arriving screens (RFC §12). */
public enum class SharedAxis {
    /** Horizontal slide (steppers, wizards, onboarding flows). */
    X,

    /** Vertical slide (vertical hierarchies, parent/child flows). */
    Y,

    /** Depth scale (zooming into or out of a level). */
    Z,
}

/**
 * Shared-axis screen transition reinforcing a spatial or navigational relationship between two
 * screens along `axis` (RFC §12 & §16).
 *
 * - [SharedAxis.X] / [SharedAxis.Y]: the departing screen slides `slideDistanceDp` (default 30 dp)
 *   and fades out over the first 35% of the travel; the arriving screen fades in over the remaining
 *   65% while sliding `slideDistanceDp` into place.
 * - [SharedAxis.Z]: the departing screen scales to 1.1× (forward) or 0.8× (back) while fading out
 *   over the first 35%; the arriving screen scales from 0.8× (forward) or 1.1× (back) to 1× while
 *   fading in over the remaining 65%.
 *
 * All motion runs in the layer phase on the UI thread (no re-record or re-measure), predictive back
 * seeks both screens with velocity handoff, and [Modifier.sharedElement] pairs fly across. Throws
 * [IllegalArgumentException] if `slideDistanceDp < 0f`.
 *
 * @param axis Spatial axis ([SharedAxis.X], [SharedAxis.Y], or [SharedAxis.Z]).
 * @param slideDistanceDp Slide travel in dp for [SharedAxis.X] and [SharedAxis.Y] (must be `>= 0`).
 * @param spring Spring physics driving each screen change (default: [DefaultSpring], 450 ms).
 */
public class SharedAxisTransition(
    public val axis: SharedAxis = SharedAxis.X,
    public val slideDistanceDp: Float = DEFAULT_SLIDE_DISTANCE_DP,
    spring: Spring = DefaultSpring,
) : NavTransition {
    init {
        require(slideDistanceDp >= 0f) { "slideDistanceDp must be >= 0, was $slideDistanceDp" }
    }

    private val engine =
        LayerTransitionEngine(spring) { region, p, appearing, nodes ->
            val alpha = fadeThroughAlpha(p, appearing)
            when (axis) {
                SharedAxis.X -> {
                    val tx = p * region.env.px(slideDistanceDp).toFloat()
                    for (node in nodes) node.setLayerProperties(alpha = alpha, translationX = tx)
                }
                SharedAxis.Y -> {
                    val ty = p * region.env.px(slideDistanceDp).toFloat()
                    for (node in nodes) node.setLayerProperties(alpha = alpha, translationY = ty)
                }
                SharedAxis.Z -> {
                    // Forward/top side (p >= 0): 0.8 -> 1.0 on enter, 1.0 -> 0.8 on exit.
                    // Behind side (p < 0): 1.0 -> 1.1 on cover, 1.1 -> 1.0 on reveal.
                    val scale =
                        (if (p >= 0f) {
                                1f - (1f - Z_INCOMING_START_SCALE) * p
                            } else {
                                1f + (Z_OUTGOING_END_SCALE - 1f) * (-p)
                            })
                            .coerceAtLeast(MIN_SCALE)
                    for (node in nodes) node.setLayerProperties(
                        alpha = alpha,
                        scaleX = scale,
                        scaleY = scale,
                    )
                }
            }
        }

    override fun animate(
        region: UiRegion,
        change: ScreenChange,
        modal: Boolean,
        done: () -> Unit,
    ): Unit = engine.animate(region, change, modal, done)

    override fun seek(
        region: UiRegion,
        change: ScreenChange,
        modal: Boolean,
        event: BackEvent,
    ): Unit = engine.seek(region, change, modal, event)

    override fun reset(region: UiRegion): Unit = engine.reset(region)

    /** Defaults for [SharedAxisTransition]. */
    public companion object {
        /** Default slide distance in dp for X and Y shared-axis transitions (30 dp). */
        public const val DEFAULT_SLIDE_DISTANCE_DP: Float = 30f

        /** Default incoming scale for Z-axis (`0.8f`). */
        private const val Z_INCOMING_START_SCALE = 0.8f

        /** Default outgoing scale for Z-axis (`1.1f`). */
        private const val Z_OUTGOING_END_SCALE = 1.1f

        /** Default transition spring (450 ms). */
        public val DefaultSpring: Spring = Spring(450.milliseconds)
    }
}

/**
 * Fade-through screen transition for switching between destinations without a strong spatial
 * relationship (such as top-level tabs; RFC §12 & §16).
 *
 * The departing screen fades out over the first 35% of travel at full scale; the arriving screen
 * fades in over the remaining 65% while scaling up from `initialScale` (default `0.92f`) to `1f`.
 * All motion runs in the layer phase on the UI thread, predictive back seeks both screens with
 * velocity handoff, and [Modifier.sharedElement] pairs fly across. Throws
 * [IllegalArgumentException] if `initialScale <= 0f`.
 *
 * @param initialScale Starting uniform scale of the arriving screen (must be `> 0`; default
 *   `0.92f`).
 * @param spring Spring physics driving each screen change (default: [DefaultSpring], 450 ms).
 */
public class FadeThroughTransition(
    public val initialScale: Float = DEFAULT_INITIAL_SCALE,
    spring: Spring = DefaultSpring,
) : NavTransition {
    init {
        require(initialScale > 0f) { "initialScale must be > 0, was $initialScale" }
    }

    private val engine =
        LayerTransitionEngine(spring) { _, p, appearing, nodes ->
            val alpha = fadeThroughAlpha(p, appearing)
            val scale =
                if (appearing) {
                    (1f - (1f - initialScale) * abs(p)).coerceAtLeast(MIN_SCALE)
                } else {
                    1f
                }
            for (node in nodes) node.setLayerProperties(
                alpha = alpha,
                scaleX = scale,
                scaleY = scale,
            )
        }

    override fun animate(
        region: UiRegion,
        change: ScreenChange,
        modal: Boolean,
        done: () -> Unit,
    ): Unit = engine.animate(region, change, modal, done)

    override fun seek(
        region: UiRegion,
        change: ScreenChange,
        modal: Boolean,
        event: BackEvent,
    ): Unit = engine.seek(region, change, modal, event)

    override fun reset(region: UiRegion): Unit = engine.reset(region)

    /** Defaults for [FadeThroughTransition]. */
    public companion object {
        /** Default starting scale of the arriving screen (`0.92f`). */
        public const val DEFAULT_INITIAL_SCALE: Float = 0.92f

        /** Default transition spring (450 ms). */
        public val DefaultSpring: Spring = Spring(450.milliseconds)
    }
}

/**
 * Crossfade screen transition (RFC §12 & §16): the departing screen fades from `1f` to `0f` while
 * the arriving screen fades from `0f` to `1f` in the layer phase, with no translation or scale.
 * Predictive back seeks both screens with velocity handoff, and [Modifier.sharedElement] pairs fly
 * across.
 *
 * @param spring Spring physics driving each screen change (default: [DefaultSpring], 200 ms).
 */
public class FadeTransition(spring: Spring = DefaultSpring) : NavTransition {
    private val engine =
        LayerTransitionEngine(spring) { _, p, _, nodes ->
            val alpha = (1f - abs(p)).coerceIn(0f, 1f)
            for (node in nodes) node.setLayerProperties(alpha = alpha)
        }

    override fun animate(
        region: UiRegion,
        change: ScreenChange,
        modal: Boolean,
        done: () -> Unit,
    ): Unit = engine.animate(region, change, modal, done)

    override fun seek(
        region: UiRegion,
        change: ScreenChange,
        modal: Boolean,
        event: BackEvent,
    ): Unit = engine.seek(region, change, modal, event)

    override fun reset(region: UiRegion): Unit = engine.reset(region)

    /** Defaults for [FadeTransition]. */
    public companion object {
        /** Default transition spring (200 ms). */
        public val DefaultSpring: Spring = Spring(200.milliseconds)
    }
}

/**
 * Slide-over screen transition with parallax and dimming (RFC §12 & §16): the pushed screen slides
 * full-width over the previous one while the covered screen drifts back by `parallax` (default 30%
 * of the display width) and dims by `coveredDim` (alpha down to `0.70f`). Popping reverses both.
 * Predictive back keeps the top screen under the finger with velocity handoff, and
 * [Modifier.sharedElement] pairs fly across. All motion runs in the layer phase on the UI thread.
 * Throws [IllegalArgumentException] if `parallax` or `coveredDim` is outside `0f..1f`.
 *
 * @param parallax Fraction of the display width the covered screen drifts back (`0f..1f`, default
 *   `0.30f`).
 * @param coveredDim Alpha reduction applied to the covered screen when fully behind (`0f..1f`,
 *   default `0.30f`).
 * @param spring Spring physics driving each screen change (default: [DefaultSpring], 350 ms).
 */
public class SlideOverTransition(
    public val parallax: Float = DEFAULT_PARALLAX,
    public val coveredDim: Float = DEFAULT_COVERED_DIM,
    spring: Spring = DefaultSpring,
) : NavTransition {
    init {
        require(parallax in 0f..1f) { "parallax must be in 0..1, was $parallax" }
        require(coveredDim in 0f..1f) { "coveredDim must be in 0..1, was $coveredDim" }
    }

    private val engine =
        LayerTransitionEngine(spring) { region, p, _, nodes ->
            val width = region.env.widthPx.toFloat()
            if (p >= 0f) {
                val tx = p * width
                for (node in nodes) node.setLayerProperties(alpha = 1f, translationX = tx)
            } else {
                val tx = p * width * parallax
                val alpha = (1f + p * coveredDim).coerceIn(0f, 1f)
                for (node in nodes) node.setLayerProperties(alpha = alpha, translationX = tx)
            }
        }

    override fun animate(
        region: UiRegion,
        change: ScreenChange,
        modal: Boolean,
        done: () -> Unit,
    ): Unit = engine.animate(region, change, modal, done)

    override fun seek(
        region: UiRegion,
        change: ScreenChange,
        modal: Boolean,
        event: BackEvent,
    ): Unit = engine.seek(region, change, modal, event)

    override fun reset(region: UiRegion): Unit = engine.reset(region)

    /** Defaults for [SlideOverTransition]. */
    public companion object {
        /** Default parallax travel of the covered screen as a fraction of width (`0.30f`). */
        public const val DEFAULT_PARALLAX: Float = 0.30f

        /**
         * Default alpha reduction on the covered screen when behind (`0.30f`, alpha `1.0` ->
         * `0.70`).
         */
        public const val DEFAULT_COVERED_DIM: Float = 0.30f

        /** Default navigation spring (350 ms). */
        public val DefaultSpring: Spring = Spring(350.milliseconds)
    }
}

/**
 * Scale-and-fade screen transition (RFC §12 & §16): the pushed screen grows from `initialScale`
 * (default `0.92f`) to `1f` while fading in, and the covered screen recedes to `coveredScale`
 * (default `0.96f`) while fading out. Popping reverses both. Predictive back seeks both screens
 * with velocity handoff, and [Modifier.sharedElement] pairs fly across. All motion runs in the
 * layer phase on the UI thread. Throws [IllegalArgumentException] if `initialScale <= 0f` or
 * `coveredScale <= 0f`.
 *
 * @param initialScale Starting scale of an entering screen (and ending scale of an exiting one;
 *   must be `> 0`).
 * @param coveredScale Resting scale of a covered screen behind (must be `> 0`).
 * @param spring Spring physics driving each screen change (default: [Spring.Default]).
 */
public class ScaleTransition(
    public val initialScale: Float = DEFAULT_INITIAL_SCALE,
    public val coveredScale: Float = DEFAULT_COVERED_SCALE,
    spring: Spring = Spring.Default,
) : NavTransition {
    init {
        require(initialScale > 0f) { "initialScale must be > 0, was $initialScale" }
        require(coveredScale > 0f) { "coveredScale must be > 0, was $coveredScale" }
    }

    private val engine =
        LayerTransitionEngine(spring) { _, p, _, nodes ->
            val alpha = (1f - abs(p)).coerceIn(0f, 1f)
            val scale =
                (if (p >= 0f) {
                        1f - (1f - initialScale) * p
                    } else {
                        1f + (1f - coveredScale) * p
                    })
                    .coerceAtLeast(MIN_SCALE)
            for (node in nodes) node.setLayerProperties(
                alpha = alpha,
                scaleX = scale,
                scaleY = scale,
            )
        }

    override fun animate(
        region: UiRegion,
        change: ScreenChange,
        modal: Boolean,
        done: () -> Unit,
    ): Unit = engine.animate(region, change, modal, done)

    override fun seek(
        region: UiRegion,
        change: ScreenChange,
        modal: Boolean,
        event: BackEvent,
    ): Unit = engine.seek(region, change, modal, event)

    override fun reset(region: UiRegion): Unit = engine.reset(region)

    /** Defaults for [ScaleTransition]. */
    public companion object {
        /** Default starting scale of an entering screen (`0.92f`). */
        public const val DEFAULT_INITIAL_SCALE: Float = 0.92f

        /** Default resting scale of a covered screen behind (`0.96f`). */
        public const val DEFAULT_COVERED_SCALE: Float = 0.96f
    }
}

// --- Shared layer-transition engine for motion patterns ------------------------------------------

/** Material's `FadeThroughProvider.FADE_THROUGH_THRESHOLD` (35% exit, 65% enter). */
private const val FADE_THROUGH_THRESHOLD = 0.35f

/** Floor on animated scale so a bouncy overshoot never inverts a layer. */
private const val MIN_SCALE = 0.01f

/**
 * Material's `FadeThroughProvider` alpha curve: outgoing fades 1 -> 0 over the first 35% of travel
 * (`|p| in 0..0.35`); incoming stays at 0 for the first 35% and fades 0 -> 1 over the remaining 65%
 * (`1 - |p| in 0.35..1`).
 */
private fun fadeThroughAlpha(p: Float, appearing: Boolean): Float {
    val absP = abs(p).coerceIn(0f, 1f)
    return if (appearing) {
        val progress = 1f - absP
        ((progress - FADE_THROUGH_THRESHOLD) / (1f - FADE_THROUGH_THRESHOLD)).coerceIn(0f, 1f)
    } else {
        (1f - absP / FADE_THROUGH_THRESHOLD).coerceIn(0f, 1f)
    }
}

/**
 * Allows replacing an in-flight motion from another transition instance without leaking its root.
 */
internal interface CancellableMotion {
    fun cancel()
}

/**
 * Cancels any running motion on [region] and resets all of its nodes' layer properties to identity.
 */
internal fun resetRegionLayers(region: NodeRegion) {
    (region.motion as? CancellableMotion)?.cancel()
    region.motion = null
    region.depthSink?.invoke(0f)
    val nodes = ArrayList<LNode>(4)
    region.collectNodes(nodes)
    for (i in nodes.indices) {
        nodes[i].setLayerProperties()
    }
}

/**
 * Shared spring-driven layer transition mechanics used by [SharedAxisTransition],
 * [FadeThroughTransition], [FadeTransition], [SlideOverTransition], and [ScaleTransition]:
 * - Tracks normalized position `p` per region (`0` at rest, `+1` pushed/popped off, `-1` covered).
 * - Preserves `appearing` for the lifetime of a `RegionMotion` so cancelling a predictive back
 *   gesture or reversing mid-flight never jumps across asymmetric fade thresholds.
 * - Samples gesture velocity during [seek] and hands it to [Animatable.animateTo] on commit/cancel.
 * - Pairs and flies `Modifier.sharedElement` nodes across every transition.
 */
private class LayerTransitionEngine(
    private val spring: Spring,
    private val applyPose:
        (region: NodeRegion, p: Float, appearing: Boolean, nodes: ArrayList<LNode>) -> Unit,
) {
    private inner class RegionMotion(
        val region: NodeRegion,
        val modal: Boolean,
        val appearing: Boolean,
    ) : CancellableMotion {
        val position = Animatable(0f, threshold = 0.0005f)
        var done: (() -> Unit)? = null
        val prime = MountPrimeSlot()
        var pendingLaunch: (() -> Unit)? = null
        var pendingStartPos: Float = 0f
        var pendingStartVel: Float = 0f

        var seekPos = Float.NaN
        var seekNanos = 0L
        var seekVelocity = 0f
        private val nodes = ArrayList<LNode>()
        val stopApplying: () -> Unit = detachedRoot { dispose ->
            renderEffect({ position.value }) { p, _ -> apply(region, p) }
            dispose
        }

        fun applyNow(p: Float) = apply(region, p)

        override fun cancel() {
            prime.cancel()
            pendingLaunch = null
            val end = done
            done = null
            position.snapTo(position.peek())
            stopApplying()
            if (region.motion === this) region.motion = null
            end?.invoke()
        }

        private fun apply(region: NodeRegion, p: Float) {
            nodes.clear()
            region.collectNodes(nodes)
            if (modal) {
                val alpha = (1f - p).coerceIn(0f, 1f)
                val scale = (1f - MODAL_SHRINK * p).coerceAtLeast(MIN_SCALE)
                for (node in nodes) node.setLayerProperties(
                    alpha = alpha,
                    scaleX = scale,
                    scaleY = scale,
                )
            } else {
                applyPose(region, p, appearing, nodes)
            }
        }
    }

    private var departing: NodeRegion? = null
    private var departingMotion: RegionMotion? = null
    private val flights = HashMap<Any, Flight>()

    fun animate(region: UiRegion, change: ScreenChange, modal: Boolean, done: () -> Unit) {
        val r = region as NodeRegion
        var pairedFrom: NodeRegion? = null
        var pairedDeparting: RegionMotion? = null
        when (change) {
            ScreenChange.Cover,
            ScreenChange.Exit -> {
                departing = r
                departingMotion = null
            }
            ScreenChange.Enter,
            ScreenChange.Reveal -> {
                pairedFrom = departing
                pairedDeparting = departingMotion
                departing = null
                departingMotion = null
                pairedFrom?.let { from -> flyShared(from, r) }
            }
        }
        if (modal && (change == ScreenChange.Cover || change == ScreenChange.Reveal)) {
            done() // the screen under a modal never moves
            return
        }
        val existing = r.motion as? RegionMotion
        if (existing == null && r.motion is CancellableMotion) {
            (r.motion as CancellableMotion).cancel()
        }
        val appearing = change == ScreenChange.Enter || change == ScreenChange.Reveal
        val motion = existing ?: RegionMotion(r, modal, appearing).also { r.motion = it }
        motion.prime.cancel()
        motion.pendingLaunch = null
        motion.done?.let {
            motion.done = null
            it()
        }
        if (existing == null) {
            val start =
                when (change) {
                    ScreenChange.Enter -> 1f
                    ScreenChange.Reveal -> -1f
                    ScreenChange.Cover,
                    ScreenChange.Exit -> 0f
                }
            motion.position.snapTo(start)
            motion.applyNow(start)
        }
        val target =
            when (change) {
                ScreenChange.Enter,
                ScreenChange.Reveal -> 0f
                ScreenChange.Cover -> if (modal) 0f else -1f
                ScreenChange.Exit -> 1f
            }
        motion.done = done
        motion.seekPos = Float.NaN
        val startPos = motion.position.peek()
        val startVel = motion.position.velocity
        val launch: () -> Unit = {
            motion.pendingLaunch = null
            motion.position.animateTo(target, spring) { finished ->
                if (!finished) return@animateTo
                val end = motion.done
                motion.done = null
                motion.applyNow(target)
                motion.stopApplying()
                if (r.motion === motion) r.motion = null
                end?.invoke()
            }
        }
        val primeHost =
            if (
                existing == null && (change == ScreenChange.Enter || change == ScreenChange.Reveal)
            ) {
                mountPrimeHost(r)
            } else {
                null
            }
        if (primeHost != null) {
            if (
                pairedDeparting != null &&
                    pairedDeparting.region === pairedFrom &&
                    pairedDeparting.done != null
            ) {
                val depLaunch = pairedDeparting.pendingLaunch
                if (depLaunch != null) {
                    pairedDeparting.pendingLaunch = null
                    pairedDeparting.position.snapTo(
                        pairedDeparting.pendingStartPos,
                        pairedDeparting.pendingStartVel,
                    )
                    pairedDeparting.applyNow(pairedDeparting.pendingStartPos)
                    pairedDeparting.prime.schedule(primeHost, depLaunch)
                }
            }
            motion.prime.schedule(primeHost, launch)
        } else {
            launch()
            if (
                (change == ScreenChange.Cover || change == ScreenChange.Exit) && motion.done != null
            ) {
                motion.pendingStartPos = startPos
                motion.pendingStartVel = startVel
                motion.pendingLaunch = launch
                departingMotion = motion
            }
        }
    }

    fun seek(region: UiRegion, change: ScreenChange, modal: Boolean, event: BackEvent) {
        if (modal && (change == ScreenChange.Cover || change == ScreenChange.Reveal)) return
        val r = region as NodeRegion
        val clamped = event.progress.coerceIn(0f, 1f)
        val existing = r.motion as? RegionMotion
        if (existing == null && r.motion is CancellableMotion) {
            (r.motion as CancellableMotion).cancel()
        }
        val appearing = change == ScreenChange.Enter || change == ScreenChange.Reveal
        val motion =
            existing
                ?: RegionMotion(r, modal, appearing).also {
                    r.motion = it
                    it.position.snapTo(if (change == ScreenChange.Reveal) -1f else 0f)
                }
        motion.prime.cancel()
        motion.pendingLaunch = null
        motion.done?.let {
            motion.done = null
            it()
        }
        val next =
            when (change) {
                ScreenChange.Exit -> if (modal) clamped * MODAL_PEEK else clamped
                ScreenChange.Reveal -> -1f + clamped
                ScreenChange.Enter,
                ScreenChange.Cover -> motion.position.peek()
            }
        val now = UiClock.uptimeNanos()
        if (!motion.seekPos.isNaN() && now > motion.seekNanos) {
            val v = (next - motion.seekPos) / ((now - motion.seekNanos) / 1e9f)
            motion.seekVelocity = 0.6f * v + 0.4f * motion.seekVelocity
        } else {
            motion.seekVelocity = 0f
        }
        motion.seekPos = next
        motion.seekNanos = now
        motion.position.snapTo(next, motion.seekVelocity)
        motion.applyNow(next)
    }

    fun reset(region: UiRegion) {
        resetRegionLayers(region as NodeRegion)
    }

    // --- Shared elements -------------------------------------------------------------------------

    private fun flyShared(from: NodeRegion, to: NodeRegion) {
        val shared = from.env.sharedElements
        if (shared.isEmpty()) return
        val fromNodes =
            HashSet<LNode>().also {
                val l = ArrayList<LNode>()
                from.collectNodes(l)
                it.addAll(l)
            }
        val toNodes =
            HashSet<LNode>().also {
                val l = ArrayList<LNode>()
                to.collectNodes(l)
                it.addAll(l)
            }
        val posScratch = IntArray(2)
        val startRect = FloatArray(4)
        val startInsets = FloatArray(2)
        val startRadii = FloatArray(CORNERS)
        for ((key, nodes) in shared) {
            val source =
                SharedTransitionDraw.pickNode(nodes, from.env) { it.isWithin(fromNodes) }
                    ?: continue
            val target =
                SharedTransitionDraw.pickNode(nodes, from.env) { it.isWithin(toNodes) } ?: continue
            val running = flights.remove(key)
            val rect: FloatArray
            val insets: FloatArray
            val radii: FloatArray
            if (running != null) {
                running.land()
                rect = running.currentRect.copyOf()
                insets = FloatArray(2)
                radii = running.currentRadii.copyOf()
            } else {
                SharedTransitionDraw.captureNodeGeometry(
                    source,
                    from.env,
                    posScratch,
                    startRect,
                    startInsets,
                    startRadii,
                )
                rect = startRect.copyOf()
                insets = startInsets.copyOf()
                radii = startRadii.copyOf()
            }
            if (rect[2] <= 0f || rect[3] <= 0f) continue
            Flight(key, from.env, source, target, rect, insets, radii)
                .also { flights[key] = it }
                .launch()
        }
    }

    private fun LNode.isWithin(regionNodes: Set<LNode>): Boolean {
        var node: LNode? = this
        while (node != null) {
            if (node in regionNodes) return true
            node = node.parent
        }
        return false
    }

    private inner class Flight(
        private val key: Any,
        env: UiEnv,
        private val source: LNode,
        private val target: LNode,
        start: FloatArray,
        startInsets: FloatArray,
        startRadii: FloatArray,
    ) {
        private val progress = Animatable(0f, threshold = 0.0005f)
        private val host = target.hostOf(target)
        private val drawer = SharedFlightDrawer(env, source, target, start, startInsets, startRadii)
        val currentRect: FloatArray
            get() = drawer.currentRect

        val currentRadii: FloatArray
            get() = drawer.currentRadii

        private val draw: (PlatformCanvas) -> Unit = { canvas ->
            drawer.draw(canvas, progress.peek())
        }
        private var stopFollowing: (() -> Unit)? = null
        private var landed = false

        fun launch() {
            source.setLayerProperties(alpha = 0f)
            target.setLayerProperties(alpha = 0f)
            host?.hostOverlays?.add(draw)
            stopFollowing = detachedRoot { dispose ->
                renderEffect({ progress.value }) { _, _ -> host?.hostInvalidateLayers() }
                dispose
            }
            progress.animateTo(1f, spring) { finished -> if (finished) land() }
        }

        /** Ends the flight once (see the other engine's `land`). */
        fun land() {
            if (landed) return
            landed = true
            if (flights[key] === this) flights.remove(key)
            stopFollowing?.invoke()
            stopFollowing = null
            host?.hostOverlays?.remove(draw)
            source.setLayerProperties(alpha = 1f)
            target.setLayerProperties(alpha = 1f)
            host?.hostInvalidateLayers()
        }
    }

    private companion object {
        const val MODAL_SHRINK = 0.06f
        const val MODAL_PEEK = 0.5f
    }
}

/**
 * Returns the host when a newly mounted arriving [region] should be primed for one frame (measured,
 * laid out, and recorded at its off-screen/start pose) before starting the transition spring, so
 * the first animated frame only moves layers.
 */
internal fun mountPrimeHost(region: NodeRegion): PlatformHost? {
    if (Motion.clock == null || Motion.timeScale <= 0f) return null
    val host = region.parentNode.hostOf(region.parentNode) ?: return null
    if (!host.hostHasDrawnOnce) return null
    val nodes = ArrayList<LNode>(2)
    region.collectNodes(nodes)
    if (nodes.isEmpty()) return null
    for (i in nodes.indices) {
        if (!nodes[i].hasDrawn) return host
    }
    return null
}

/**
 * Holds a pending one-shot `afterDraw` callback that launches a transition spring after the
 * entering screen's mount frame has drawn. Cancelled automatically if superseded, seeked, or
 * cancelled before the draw completes.
 */
internal class MountPrimeSlot {
    private var host: PlatformHost? = null
    private var callback: (() -> Unit)? = null

    fun schedule(targetHost: PlatformHost, launch: () -> Unit) {
        cancel()
        val cb =
            object : () -> Unit {
                override fun invoke() {
                    if (callback !== this) return
                    callback = null
                    host = null
                    launch()
                }
            }
        host = targetHost
        callback = cb
        targetHost.hostAfterDraw += cb
    }

    fun cancel(): PlatformHost? {
        val cb = callback ?: return null
        val prevHost = host
        callback = null
        prevHost?.hostAfterDraw?.remove(cb)
        host = null
        return prevHost
    }
}
