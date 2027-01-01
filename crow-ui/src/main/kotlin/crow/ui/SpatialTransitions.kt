package crow.ui

import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.BackDispatcher
import crow.runtime.BackEdge
import crow.runtime.BackEvent
import crow.runtime.DisplayCorners
import crow.runtime.LocalBack
import crow.runtime.NavTransition
import crow.runtime.ScreenChange
import crow.runtime.UiRegion
import crow.signals.detachedRoot
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.untrack
import crow.ui.node.CORNERS
import crow.ui.node.LNode
import crow.ui.node.NodeAnimations
import crow.ui.node.NodeMotion
import crow.ui.node.PlatformCanvas
import crow.ui.node.PlatformHost
import crow.ui.node.addNestedScrollConnection
import crow.ui.node.hostInvalidateLayers
import crow.ui.node.hostOverlays
import crow.ui.node.setDragHandler
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

// --- Settle physics & interactive navigation gestures (NAVIGATION-MOTION.md §4.2–§4.3) ----------

/**
 * Velocity-projected settle policy governing whether an interactive navigation or card gesture
 * commits or cancels on finger release, and which analytic springs finish the motion
 * (NAVIGATION-MOTION.md §4.3).
 *
 * Unlike threshold-only settle rules that discard release velocity, [shouldCommit] projects the
 * gesture forward by [projectionSeconds] and commits brisk flicks even at low travel distance,
 * while handing exact release velocity into [commitSpring] or [cancelSpring].
 *
 * @param distanceThreshold Fraction of travel (`0f..1f`) required to commit at zero velocity.
 * @param velocityThresholdDpPerSec Release speed (dp/s) in the commit/revert direction that commits
 *   or cancels immediately regardless of distance.
 * @param projectionSeconds Forward projection horizon in seconds (`progress + vNorm * t`).
 * @param commitSpring Analytic spring finishing a committed gesture (inherits release velocity).
 * @param cancelSpring Analytic spring returning a cancelled gesture (inherits release velocity).
 */
public data class SettlePolicy(
    public val distanceThreshold: Float = 0.38f,
    public val velocityThresholdDpPerSec: Float = 450f,
    public val projectionSeconds: Float = 0.12f,
    public val commitSpring: Spring = Spring(340.milliseconds, bounce = 0f),
    public val cancelSpring: Spring = Spring(300.milliseconds, bounce = 0f),
) {
    init {
        require(distanceThreshold in 0f..1f) {
            "distanceThreshold must be in 0..1, was $distanceThreshold"
        }
        require(velocityThresholdDpPerSec >= 0f) {
            "velocityThresholdDpPerSec must be >= 0, was $velocityThresholdDpPerSec"
        }
        require(projectionSeconds >= 0f) {
            "projectionSeconds must be >= 0, was $projectionSeconds"
        }
    }

    /**
     * Returns `true` if a gesture released at normalized [progress] (`0f..1f`) with directional
     * [velocityPxPerSec] (positive toward commit, negative toward cancel) over [spanPx] pixels at
     * [density] should commit rather than cancel.
     */
    public fun shouldCommit(
        progress: Float,
        velocityPxPerSec: Float,
        spanPx: Float,
        density: Float,
    ): Boolean {
        val safeDensity = if (density > 0f) density else 1f
        val velocityDpPerSec = velocityPxPerSec / safeDensity
        if (velocityDpPerSec >= velocityThresholdDpPerSec) return true
        if (velocityDpPerSec <= -velocityThresholdDpPerSec) return false
        val safeSpan = if (spanPx > 1f) spanPx else 1f
        val projected = progress + (velocityPxPerSec / safeSpan) * projectionSeconds
        return projected >= distanceThreshold
    }
}

/**
 * Spatial region of a container where an interactive [NavGesture] is eligible to begin
 * (NAVIGATION-MOTION.md §4.2).
 */
public sealed interface GestureZone {
    /** Accepts gestures starting within [width] of the leading edge (left in LTR, right in RTL). */
    public data class Edge(public val width: Dp = 28.dp) : GestureZone

    /** Accepts gestures starting anywhere in the container (cooperating with inner scrollers). */
    public data object FullScreen : GestureZone

    /** Custom allocation-free hit predicate in container-local pixels. */
    public fun interface Custom : GestureZone {
        /**
         * Returns `true` if a gesture starting at `([x], [y])` inside `([width] × [height])` is
         * valid.
         */
        public fun accepts(x: Float, y: Float, width: Float, height: Float): Boolean
    }
}

/**
 * Interactive pointer gesture configuration attached to a [SpatialNavTransition]
 * (NAVIGATION-MOTION.md §4.2).
 */
public sealed interface NavGesture {
    /** No in-app pointer drag gesture (system back / programmatic navigation only). */
    public data object None : NavGesture

    /**
     * Single-axis interactive drag gesture driving [BackDispatcher] preview/commit/cancel.
     *
     * @param orientation Axis of the drag gesture (`Horizontal` for slide-over, `Vertical` for
     *   stacked cards).
     * @param reverseDirection When `true`, dragging toward negative coordinates commits the pop.
     * @param zone Where pointer-down must land to initiate the gesture.
     * @param cooperateWithScroll When `true`, nested scrollable descendants consume scroll first
     *   and hand off unconsumed boundary overscroll directly into the navigation gesture.
     */
    public data class Drag(
        public val orientation: Orientation = Orientation.Horizontal,
        public val reverseDirection: Boolean = false,
        public val zone: GestureZone = GestureZone.Edge(28.dp),
        public val cooperateWithScroll: Boolean = true,
    ) : NavGesture
}

// --- Declarative SpatialTransition DSL (NAVIGATION-MOTION.md §4.4) ------------------------------

/**
 * Reusable per-frame pose context passed into [spatialTransition]'s layer lambda (zero heap
 * allocation per frame; NAVIGATION-MOTION.md §4.4).
 *
 * All properties are overwritten before each invocation.
 */
public class TransitionPose internal constructor() {
    /**
     * Continuous stack depth of this screen: `0f` = active top at rest, `1f, 2f...` = covered
     * behind, `-1f..0f` = entering onto the top or exiting/dragged off the top.
     */
    public var depth: Float = 0f
        internal set

    /**
     * `true` when this screen is arriving (`Enter`/`Reveal`), `false` when departing
     * (`Cover`/`Exit`).
     */
    public var appearing: Boolean = false
        internal set

    /** `true` when this entry implements `ModalRoute`. */
    public var isModal: Boolean = false
        internal set

    /** `true` when the enclosing `NavHost` lays out right-to-left. */
    public var isRtl: Boolean = false
        internal set

    /** Host viewport width in pixels. */
    public var widthPx: Float = 0f
        internal set

    /** Host viewport height in pixels. */
    public var heightPx: Float = 0f
        internal set

    /** Logical screen density (px per dp). */
    public var density: Float = 1f
        internal set

    /** Physical hardware display corners in logical Start/End pixel order. */
    public var displayCorners: DisplayCorners = DisplayCorners.Zero
        internal set

    /** Live [BackEvent] while seeking interactively, or `null` during programmatic springs. */
    public var gestureEvent: BackEvent? = null
        internal set

    /** Converts [dp] to pixels using [density]. */
    public fun dp(dp: Float): Float = dp * density
}

/**
 * A [NavTransition] powered by a pure layer-phase pose function, optional multi-depth stack
 * visibility ([visibleDepth]), interactive [gesture] metadata, velocity-projected [settle] physics,
 * live `navDepth()` updates, and seekable `Modifier.sharedElement` flights (NAVIGATION-MOTION.md
 * §4.4–§4.6).
 */
public class SpatialNavTransition
internal constructor(
    public override val visibleDepth: Int,
    public val spring: Spring,
    public val gesture: NavGesture,
    public val settle: SettlePolicy,
    private val displayCornersProvider: (() -> DisplayCorners)?,
    private val pose: LayerScope.(TransitionPose) -> Unit,
    private val sharedFollowsDrag: Boolean = false,
) : NavTransition, GestureNavTransition {

    override val drivenBy: NavGesture
        get() = gesture

    override val settlesBy: SettlePolicy
        get() = settle

    init {
        require(visibleDepth >= 1) { "visibleDepth must be >= 1, was $visibleDepth" }
    }

    private inner class RegionMotion(
        val region: NodeRegion,
        val modal: Boolean,
        var appearing: Boolean,
    ) : CancellableMotion {
        val depth = Animatable(0f, threshold = 0.0005f)
        var done: (() -> Unit)? = null
        var lastEvent: BackEvent? = null
        val prime = MountPrimeSlot()
        var pendingLaunch: (() -> Unit)? = null
        var pendingStartDepth: Float = 0f
        var pendingStartVel: Float = 0f

        var seekDepthPos = Float.NaN
        var seekNanos = 0L
        var seekVelocity = 0f

        private val nodes = ArrayList<LNode>(4)
        private val layerScope = LayerScope()
        private val poseContext = TransitionPose()

        // Seeks apply synchronously, including changes to touch geometry at identical depth.
        // The reactive flush only needs to deliver spring steps we have not already painted.
        private var appliedDepth = 0f
        val stopApplying: () -> Unit = detachedRoot { dispose ->
            renderEffect({ depth.value }) { d, _ ->
                if (d != appliedDepth) applyNow(d)
            }
            dispose
        }

        override fun cancel() {
            val cancelledHost = prime.cancel()
            if (cancelledHost != null && activePrimeHost === cancelledHost) {
                activePrimeHost = null
            }
            if (departingMotion === this) departingMotion = null
            pendingLaunch = null
            val end = done
            done = null
            depth.snapTo(depth.peek())
            stopApplying()
            if (region.motion === this) region.motion = null
            end?.invoke()
        }

        fun applyNow(d: Float) {
            appliedDepth = d
            region.depthSink?.invoke(d)
            nodes.clear()
            region.collectNodes(nodes)
            if (nodes.isEmpty()) return

            if (modal) {
                // Modals fade + subtly grow/shrink on depth in [-1f, 0f].
                val t = (-d).coerceIn(0f, 1f)
                val alpha = (1f - t).coerceIn(0f, 1f)
                val scale = (1f - MODAL_SHRINK * t).coerceAtLeast(SPATIAL_MIN_SCALE)
                for (i in nodes.indices) {
                    nodes[i].setLayerProperties(alpha = alpha, scaleX = scale, scaleY = scale)
                }
                return
            }

            val ls = layerScope
            ls.alpha = 1f
            ls.scaleX = 1f
            ls.scaleY = 1f
            ls.translationX = 0f
            ls.translationY = 0f
            ls.rotation = 0f
            ls.rotationX = 0f
            ls.rotationY = 0f
            ls.cameraDistance = LayerScope.DEFAULT_CAMERA_DISTANCE
            ls.transformOriginX = 0.5f
            ls.transformOriginY = 0.5f
            ls.cornerTopStart = 0f
            ls.cornerTopEnd = 0f
            ls.cornerBottomEnd = 0f
            ls.cornerBottomStart = 0f
            ls.scrimAlpha = 0f
            ls.scrimColor = LayerScope.DEFAULT_SCRIM_COLOR
            ls.shadowElevation = 0f
            ls.edgeShadowAlpha = 0f
            ls.zIndex = 0f
            ls.compositingStrategy = CompositingStrategy.Auto

            val pc = poseContext
            pc.depth = d
            pc.appearing = appearing
            pc.isModal = modal
            pc.isRtl = region.parentNode.effectiveRtl()
            pc.widthPx =
                (region.parentNode.measuredWidth.takeIf { it > 0 } ?: region.env.widthPx)
                    .toFloat()
                    .coerceAtLeast(1f)
            pc.heightPx =
                (region.parentNode.measuredHeight.takeIf { it > 0 } ?: region.env.heightPx)
                    .toFloat()
                    .coerceAtLeast(1f)
            pc.density = region.env.density
            // Poses run while animating, outside any owner, where `LocalAppHost` has no value: the
            // window's own host is the one to ask.
            pc.displayCorners =
                if (displayCornersProvider != null) untrack { displayCornersProvider.invoke() }
                else region.env.appHost?.config?.displayCorners?.peek() ?: DisplayCorners.Zero
            pc.gestureEvent = lastEvent

            ls.pose(pc)

            for (i in nodes.indices) {
                nodes[i].setLayerProperties(
                    alpha = ls.alpha,
                    translationX = ls.translationX,
                    translationY = ls.translationY,
                    scaleX = ls.scaleX,
                    scaleY = ls.scaleY,
                    rotation = ls.rotation,
                    transformOriginX = ls.transformOriginX,
                    transformOriginY = ls.transformOriginY,
                    rotationX = ls.rotationX,
                    rotationY = ls.rotationY,
                    cameraDistance = ls.cameraDistance,
                    cornerTopStart = ls.cornerTopStart,
                    cornerTopEnd = ls.cornerTopEnd,
                    cornerBottomEnd = ls.cornerBottomEnd,
                    cornerBottomStart = ls.cornerBottomStart,
                    scrimAlpha = ls.scrimAlpha,
                    scrimColor = ls.scrimColor,
                    shadowElevation = ls.shadowElevation,
                    edgeShadowAlpha = ls.edgeShadowAlpha,
                    zIndex = ls.zIndex,
                    compositingStrategy = ls.compositingStrategy,
                )
            }
        }
    }

    private var departing: NodeRegion? = null
    private var departingMotion: RegionMotion? = null
    private var activePrimeHost: PlatformHost? = null
    private var seekDeparting: NodeRegion? = null
    private val flights = HashMap<Any, SeekableFlight>()

    /**
     * Whether [flights] belong to an interactive seek (a drag or predictive back). Flights still in
     * the air from a push or pop are not seek flights: a seek turns them around, and a new push
     * flies its own beside them.
     */
    private var seeking = false

    override fun bindDepth(region: UiRegion, onDepth: (Float) -> Unit) {
        (region as? NodeRegion)?.depthSink = onDepth
    }

    override fun reset(region: UiRegion) {
        resetRegionLayers(region as NodeRegion)
    }

    override fun animate(region: UiRegion, change: ScreenChange, modal: Boolean, done: () -> Unit) {
        val r = region as NodeRegion
        var pairedFrom: NodeRegion? = null
        var pairedDeparting: RegionMotion? = null
        when (change) {
            ScreenChange.Cover,
            ScreenChange.Exit -> {
                departing = r
                departingMotion = null
                activePrimeHost = null
            }
            ScreenChange.Enter,
            ScreenChange.Reveal -> {
                val from = departing
                pairedFrom = from
                pairedDeparting = departingMotion
                departing = null
                departingMotion = null
                activePrimeHost = null
                if (from != null) {
                    launchOrContinueFlights(from, r, reverse = false)
                } else if (seeking) {
                    // Cancel after interactive seek: return flights back to start.
                    finishSeekFlights(commit = change == ScreenChange.Reveal)
                }
            }
        }
        if (modal && (change == ScreenChange.Cover || change == ScreenChange.Reveal)) {
            done()
            return
        }
        val initialDepth =
            when (change) {
                ScreenChange.Enter -> -1f
                ScreenChange.Reveal -> 1f
                ScreenChange.Cover,
                ScreenChange.Exit -> 0f
            }
        val targetDepth =
            when (change) {
                ScreenChange.Enter,
                ScreenChange.Reveal -> 0f
                ScreenChange.Cover -> if (modal) 0f else 1f
                ScreenChange.Exit -> -1f
            }
        val appearing = change == ScreenChange.Enter || change == ScreenChange.Reveal
        val animSpring =
            when {
                r.motion != null && change == ScreenChange.Exit -> settle.commitSpring
                r.motion != null && change == ScreenChange.Enter -> settle.cancelSpring
                else -> spring
            }
        runDepthAnimation(
            r,
            targetDepth,
            initialDepth,
            modal,
            appearing,
            animSpring,
            isDeparting = change == ScreenChange.Cover || change == ScreenChange.Exit,
            allowPrime = change == ScreenChange.Enter || change == ScreenChange.Reveal,
            pairedFrom = pairedFrom,
            pairedDeparting = pairedDeparting,
            done = done,
        )
    }

    override fun animateDepth(
        region: UiRegion,
        targetDepth: Float,
        initialDepth: Float,
        modal: Boolean,
        done: () -> Unit,
    ) {
        val r = region as NodeRegion
        var pairedFrom: NodeRegion? = null
        var pairedDeparting: RegionMotion? = null
        val isDeparting = targetDepth < 0f || (initialDepth == 0f && targetDepth > 0f)
        // A screen leaves the top when it's popped (below 0) or covered by a push (0 to above 0);
        // either way its shared elements fly to the screen arriving at 0.
        if (isDeparting) {
            departing = r
            departingMotion = null
            activePrimeHost = null
        } else if (targetDepth == 0f) {
            val from = departing
            pairedFrom = from
            pairedDeparting = departingMotion
            if (from != null && from !== r) {
                departing = null
                departingMotion = null
                launchOrContinueFlights(from, r, reverse = false)
            } else if (seeking) {
                finishSeekFlights(commit = initialDepth > 0f)
            }
        }
        val appearing = targetDepth == 0f || (targetDepth > 0f && targetDepth < initialDepth)
        val animSpring =
            when {
                r.motion != null && targetDepth < 0f -> settle.commitSpring
                r.motion != null && targetDepth == 0f && initialDepth == 0f -> settle.cancelSpring
                else -> spring
            }
        runDepthAnimation(
            r,
            targetDepth,
            initialDepth,
            modal,
            appearing,
            animSpring,
            isDeparting = isDeparting,
            allowPrime = targetDepth == 0f && initialDepth != 0f,
            pairedFrom = pairedFrom,
            pairedDeparting = pairedDeparting,
            done = done,
        )
    }

    private fun runDepthAnimation(
        r: NodeRegion,
        targetDepth: Float,
        initialDepth: Float,
        modal: Boolean,
        appearing: Boolean,
        animSpring: Spring,
        isDeparting: Boolean,
        allowPrime: Boolean,
        pairedFrom: NodeRegion?,
        pairedDeparting: RegionMotion?,
        done: () -> Unit,
    ) {
        val existing = r.motion as? RegionMotion
        if (existing == null && r.motion is CancellableMotion) {
            (r.motion as CancellableMotion).cancel()
        }
        val motion = existing ?: RegionMotion(r, modal, appearing).also { r.motion = it }
        val cancelledHost = motion.prime.cancel()
        if (cancelledHost != null && activePrimeHost === cancelledHost) {
            activePrimeHost = null
        }
        motion.pendingLaunch = null
        motion.done?.let {
            motion.done = null
            it()
        }
        // Retained screens reverse direction without losing velocity or the gesture geometry.
        motion.appearing = appearing
        if (existing == null) motion.depth.snapTo(initialDepth)
        motion.done = done
        motion.seekDepthPos = Float.NaN

        val hadVelocity = abs(motion.seekVelocity) >= 0.005f
        motion.seekVelocity = 0f

        if (abs(motion.depth.peek() - targetDepth) < 0.0005f && !hadVelocity) {
            val end = motion.done
            motion.done = null
            motion.lastEvent = null
            motion.depth.snapTo(targetDepth)
            motion.applyNow(targetDepth)
            if (visibleDepth <= 1 || targetDepth < 0f) {
                motion.stopApplying()
                if (r.motion === motion) r.motion = null
            }
            end?.invoke()
            return
        }

        if (existing == null) motion.applyNow(initialDepth)
        val startDepth = motion.depth.peek()
        val startVel = motion.depth.velocity
        val launch: () -> Unit = {
            motion.pendingLaunch = null
            motion.depth.animateTo(targetDepth, animSpring) { finished ->
                if (!finished) return@animateTo
                val end = motion.done
                motion.done = null
                motion.lastEvent = null
                motion.seekVelocity = 0f
                motion.applyNow(targetDepth)
                if (visibleDepth <= 1 || targetDepth < 0f) {
                    motion.stopApplying()
                    if (r.motion === motion) r.motion = null
                }
                end?.invoke()
            }
        }
        val primeHost =
            if (existing == null && allowPrime) {
                mountPrimeHost(r)
            } else {
                null
            }
        if (primeHost != null) {
            activePrimeHost = primeHost
            if (
                pairedDeparting != null &&
                    pairedDeparting.region === pairedFrom &&
                    pairedDeparting.done != null
            ) {
                val depLaunch = pairedDeparting.pendingLaunch
                if (depLaunch != null) {
                    pairedDeparting.pendingLaunch = null
                    pairedDeparting.depth.snapTo(
                        pairedDeparting.pendingStartDepth,
                        pairedDeparting.pendingStartVel,
                    )
                    pairedDeparting.applyNow(pairedDeparting.pendingStartDepth)
                    pairedDeparting.prime.schedule(primeHost, depLaunch)
                }
            }
            motion.prime.schedule(primeHost) {
                if (activePrimeHost === primeHost) activePrimeHost = null
                launch()
            }
        } else {
            val pendingHost = activePrimeHost
            if (!isDeparting && !allowPrime && pendingHost != null) {
                // Covered sibling pushed further back in the same multi-depth push: start together
                // on the post-mount frame.
                motion.prime.schedule(pendingHost, launch)
            } else {
                launch()
                if (isDeparting && motion.done != null) {
                    motion.pendingStartDepth = startDepth
                    motion.pendingStartVel = startVel
                    motion.pendingLaunch = launch
                    departingMotion = motion
                }
            }
        }
    }

    override fun seek(region: UiRegion, change: ScreenChange, modal: Boolean, event: BackEvent) {
        if (modal && (change == ScreenChange.Cover || change == ScreenChange.Reveal)) return
        val baseDepth =
            when (change) {
                ScreenChange.Exit -> 0f
                ScreenChange.Reveal -> 1f
                ScreenChange.Enter,
                ScreenChange.Cover -> return
            }
        seekDepthInternal(region as NodeRegion, baseDepth, modal, event, isModalPeek = modal)
    }

    override fun seekDepth(region: UiRegion, baseDepth: Float, modal: Boolean, event: BackEvent) {
        seekDepthInternal(region as NodeRegion, baseDepth, modal, event, isModalPeek = modal)
    }

    private fun seekDepthInternal(
        r: NodeRegion,
        baseDepth: Float,
        modal: Boolean,
        event: BackEvent,
        isModalPeek: Boolean,
    ) {
        val clamped = event.progress.coerceIn(0f, 1f)
        if (baseDepth <= 0f) {
            seekDeparting = r
        } else if (baseDepth <= 1f) {
            seekDeparting?.let { from ->
                if (from !== r) seekSharedFlights(from, r, clamped, event)
            }
        }

        val existing = r.motion as? RegionMotion
        if (existing == null && r.motion is CancellableMotion) {
            (r.motion as CancellableMotion).cancel()
        }
        val appearing = baseDepth > 0f
        val motion = existing ?: RegionMotion(r, modal, appearing).also { r.motion = it }
        activePrimeHost = null
        motion.prime.cancel()
        motion.pendingLaunch = null
        motion.done?.let {
            motion.done = null
            it()
        }
        motion.appearing = appearing
        motion.lastEvent = event
        val shift = if (isModalPeek) clamped * MODAL_PEEK else clamped
        val next = baseDepth - shift

        val now = UiClock.uptimeNanos()
        val velocity = computeSeekVelocity(motion, next, now, event, r)
        motion.seekVelocity = velocity
        motion.seekDepthPos = next
        motion.seekNanos = now
        motion.depth.snapTo(next, velocity)
        motion.applyNow(next)
    }

    private fun computeSeekVelocity(
        motion: RegionMotion,
        nextDepth: Float,
        nowNanos: Long,
        event: BackEvent,
        region: NodeRegion,
    ): Float {
        // Prefer host-supplied velocity when available; otherwise compute EMA derivative over
        // samples.
        val span =
            when (gesture) {
                is NavGesture.Drag ->
                    if (gesture.orientation == Orientation.Vertical) region.env.heightPx.toFloat()
                    else region.env.widthPx.toFloat()
                NavGesture.None -> region.env.widthPx.toFloat()
            }.coerceAtLeast(1f)
        val rawVel =
            when (gesture) {
                is NavGesture.Drag ->
                    if (gesture.orientation == Orientation.Vertical) event.velocityY
                    else event.velocityX
                NavGesture.None -> event.velocityX
            }
        if (rawVel != 0f) {
            val signed =
                when (gesture) {
                    is NavGesture.Drag -> {
                        val dir = if (gesture.reverseDirection) -1f else 1f
                        val rtlFlip =
                            if (
                                gesture.orientation == Orientation.Horizontal &&
                                    region.parentNode.effectiveRtl()
                            )
                                -1f
                            else 1f
                        rawVel * dir * rtlFlip
                    }
                    NavGesture.None -> {
                        if (event.edge == BackEdge.End) -rawVel else rawVel
                    }
                }
            return -(signed / span)
        }
        if (!motion.seekDepthPos.isNaN() && nowNanos > motion.seekNanos) {
            val v = (nextDepth - motion.seekDepthPos) / ((nowNanos - motion.seekNanos) / 1e9f)
            return 0.6f * v + 0.4f * motion.seekVelocity
        }
        return 0f
    }

    // --- Seekable Shared Elements (NAVIGATION-MOTION.md §4.6) -----------------------------------

    private fun seekSharedFlights(
        from: NodeRegion,
        to: NodeRegion,
        progress: Float,
        event: BackEvent,
    ) {
        val shared = from.env.sharedElements
        if (shared.isEmpty()) return
        if (!seeking) {
            seeking = true
            // A flight still in the air (an open that hasn't landed) turns around where it is.
            val inFlight = HashMap<Any, Pair<FloatArray, FloatArray>>()
            for (running in flights.values.toList()) {
                inFlight[running.key] =
                    running.currentRect.copyOf() to running.currentRadii.copyOf()
                running.land()
            }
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
                    SharedTransitionDraw.pickNode(nodes, from.env) { it.isWithinRegion(fromNodes) }
                        ?: continue
                val target =
                    SharedTransitionDraw.pickNode(nodes, from.env) { it.isWithinRegion(toNodes) }
                        ?: continue
                val turning = inFlight[key]
                if (turning != null) {
                    turning.first.copyInto(startRect)
                    startInsets.fill(0f)
                    turning.second.copyInto(startRadii)
                } else {
                    SharedTransitionDraw.captureNodeGeometry(
                        source,
                        from.env,
                        posScratch,
                        startRect,
                        startInsets,
                        startRadii,
                    )
                }
                if (startRect[2] <= 0f || startRect[3] <= 0f) continue
                val flight =
                    SeekableFlight(
                        key,
                        from.env,
                        source,
                        target,
                        startRect.copyOf(),
                        startInsets.copyOf(),
                        startRadii.copyOf(),
                    )
                flights[key] = flight
                flight.attach()
            }
        }
        for (flight in flights.values) {
            if (sharedFollowsDrag) {
                flight.follow(event.touchX - event.startX, event.touchY - event.startY, progress)
            } else {
                flight.seekTo(progress)
            }
        }
    }

    private fun finishSeekFlights(commit: Boolean) {
        seekDeparting = null
        seeking = false
        val target = if (commit) 1f else 0f
        val sp = if (commit) settle.commitSpring else settle.cancelSpring
        for (flight in flights.values.toList()) {
            when {
                !flight.following -> flight.animateTo(target, sp)
                commit -> flight.flyHome(sp)
                else -> flight.returnToStart(sp)
            }
        }
    }

    private fun launchOrContinueFlights(from: NodeRegion, to: NodeRegion, reverse: Boolean) {
        seekDeparting = null
        if (seeking) {
            finishSeekFlights(commit = !reverse)
            return
        }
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
                SharedTransitionDraw.pickNode(nodes, from.env) { it.isWithinRegion(fromNodes) }
                    ?: continue
            val target =
                SharedTransitionDraw.pickNode(nodes, from.env) { it.isWithinRegion(toNodes) }
                    ?: continue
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
            val flight = SeekableFlight(key, from.env, source, target, rect, insets, radii)
            flights[key] = flight
            flight.attach()
            flight.animateTo(1f, spring)
        }
    }

    private inner class SeekableFlight(
        val key: Any,
        private val flightEnv: UiEnv,
        private val source: LNode,
        private val target: LNode,
        start: FloatArray,
        startInsets: FloatArray,
        startRadii: FloatArray,
    ) {
        private val progress = Animatable(0f, threshold = 0.0005f)
        private val host = target.hostOf(target)
        private val drawer =
            SharedFlightDrawer(flightEnv, source, target, start, startInsets, startRadii)
        val currentRect: FloatArray
            get() = drawer.currentRect

        val currentRadii: FloatArray
            get() = drawer.currentRadii

        /** Following a drag: where the finger has taken the element, and how far it shrank. */
        var following = false
            private set

        private var followDx = 0f
        private var followDy = 0f
        private var followScale = 1f

        /** `1f` while following; springs to `0f` when a cancelled drag puts the element back. */
        private val followAmount = Animatable(1f, threshold = 0.0005f)

        private val draw: (PlatformCanvas) -> Unit = { canvas ->
            if (following) {
                val a = followAmount.peek()
                drawer.drawFollowing(
                    canvas,
                    followDx * a,
                    followDy * a,
                    1f - (1f - followScale) * a,
                )
            } else {
                drawer.draw(canvas, progress.peek())
            }
        }
        private var stopFollowing: (() -> Unit)? = null
        private var attached = false

        fun attach() {
            if (attached) return
            attached = true
            source.setLayerProperties(alpha = 0f)
            target.setLayerProperties(alpha = 0f)
            host?.hostOverlays?.add(draw)
            stopFollowing = detachedRoot { dispose ->
                renderEffect({ progress.value }) { _, _ -> host?.hostInvalidateLayers() }
                renderEffect({ followAmount.value }) { _, _ -> host?.hostInvalidateLayers() }
                dispose
            }
        }

        /**
         * Puts the element where a drag has taken it ([dx], [dy] px from where it started), shrunk
         * by [progress] of the dismiss (down to [FOLLOW_MIN_SCALE]): the photo-viewer swipe.
         */
        fun follow(dx: Float, dy: Float, progress: Float) {
            following = true
            followDx = dx
            followDy = dy
            followScale = 1f - (1f - FOLLOW_MIN_SCALE) * progress.coerceIn(0f, 1f)
            followAmount.snapTo(1f)
            host?.hostInvalidateLayers()
        }

        /**
         * A released drag that dismisses: fly from where the finger left the element to its place.
         */
        fun flyHome(animSpring: Spring) {
            val rect = drawer.currentRect.copyOf()
            val radii = drawer.currentRadii.copyOf()
            land() // the next flight takes over in the same frame, so nothing flashes
            if (rect[2] <= 0f || rect[3] <= 0f) return
            val flight = SeekableFlight(key, flightEnv, source, target, rect, FloatArray(2), radii)
            flights[key] = flight
            flight.attach()
            flight.animateTo(1f, animSpring)
        }

        /** A released drag that doesn't dismiss: spring the element back to where it started. */
        fun returnToStart(animSpring: Spring) {
            followAmount.animateTo(0f, animSpring) { finished -> if (finished) land() }
        }

        fun seekTo(t: Float) {
            progress.snapTo(t.coerceIn(0f, 1f))
            host?.hostInvalidateLayers()
        }

        fun animateTo(targetVal: Float, animSpring: Spring) {
            progress.animateTo(targetVal, animSpring) { finished -> if (finished) land() }
        }

        /**
         * Ends the flight once: a turned-around flight's spring finishing later must not undo the
         * next one.
         */
        fun land() {
            if (!attached) return
            if (flights[key] === this) flights.remove(key)
            stopFollowing?.invoke()
            stopFollowing = null
            host?.hostOverlays?.remove(draw)
            source.setLayerProperties(alpha = 1f)
            target.setLayerProperties(alpha = 1f)
            host?.hostInvalidateLayers()
            attached = false
        }
    }

    private companion object {
        const val MODAL_SHRINK = 0.06f
        const val MODAL_PEEK = 0.5f

        /** How small a followed element gets at the end of a full-length drag. */
        const val FOLLOW_MIN_SCALE = 0.5f
    }
}

private const val SPATIAL_MIN_SCALE = 0.01f

private fun LNode.isWithinRegion(regionNodes: Set<LNode>): Boolean {
    var node: LNode? = this
    while (node != null) {
        if (node in regionNodes) return true
        node = node.parent
    }
    return false
}

private fun lerpFloat(a: Float, b: Float, t: Float): Float = a + (b - a) * t

private fun LayerScope.interpolateCorners(from: DisplayCorners, radius: Float, t: Float) {
    cornerTopStart = lerpFloat(from.topStart, radius, t)
    cornerTopEnd = lerpFloat(from.topEnd, radius, t)
    cornerBottomEnd = lerpFloat(from.bottomEnd, radius, t)
    cornerBottomStart = lerpFloat(from.bottomStart, radius, t)
}

/**
 * Declares a zero-recomposition, hardware-layer spatial navigation transition in one pure pose
 * lambda (NAVIGATION-MOTION.md §4.4).
 *
 * The [pose] block runs purely in the layer phase (zero layout, zero re-recording, zero heap
 * allocation per frame) with [TransitionPose.depth] continuously moving across pushes, pops,
 * multi-depth stacks, and interactive drag / predictive-back gestures.
 *
 * @param visibleDepth Number of simultaneously visible stack layers (`1` for opaque slides; `3` for
 *   stacked card decks).
 * @param spring Default analytic spring for programmatic pushes and pops.
 * @param gesture Interactive pointer drag configuration (paired with
 *   [Modifier.interactiveNavGesture]).
 * @param settle Velocity-projected commit/cancel thresholds and settle springs.
 * @param displayCorners Optional provider for physical display corner radii (defaults to what the
 *   window reports, `AppHost.config.displayCorners`).
 * @param sharedFollowsDrag When `true`, a drag moves the leaving screen's shared elements with the
 *   finger, shrinking them as the drag goes on, instead of flying them toward their place on the
 *   screen below; on release they fly there from wherever the finger left them, or spring back when
 *   the drag is cancelled. This is the photo viewer's swipe to dismiss.
 * @param pose Pure layer-property computation for a given [TransitionPose].
 */
public fun spatialTransition(
    visibleDepth: Int = 1,
    spring: Spring = Spring.Calm,
    gesture: NavGesture = NavGesture.None,
    settle: SettlePolicy = SettlePolicy(),
    displayCorners: (() -> DisplayCorners)? = null,
    sharedFollowsDrag: Boolean = false,
    pose: LayerScope.(TransitionPose) -> Unit,
): SpatialNavTransition {
    return SpatialNavTransition(
        visibleDepth = visibleDepth,
        spring = spring,
        gesture = gesture,
        settle = settle,
        displayCornersProvider = displayCorners,
        pose = pose,
        sharedFollowsDrag = sharedFollowsDrag,
    )
}

// --- Signature Built-In Spatial Presets (NAVIGATION-MOTION.md §5) --------------------------------

/**
 * iOS `UINavigationController` / Appyx `BackStackParallax`-inspired slide transition:
 * - The active/entering screen slides full width (`0..width`), casting a soft 24 dp leading-edge
 *   shadow (`edgeShadowAlpha`) that tapers cleanly as it exits. While it moves it has the display's
 *   own rounded corners ([displayCorners]), so it leaves as a whole page.
 * - The covered screen drifts back by [parallax] (default 30%, RTL-mirrored) behind an
 *   opaque-preserving black [coveredScrim] (default 18%) — never washing out content via alpha.
 * - Supports start-edge interactive swipe-back with velocity-projected commit/cancel.
 */
public fun CupertinoSlideTransition(
    parallax: Float = 0.30f,
    coveredScrim: Float = 0.18f,
    edgeShadow: Float = 0.18f,
    spring: Spring = Spring(360.milliseconds),
    settle: SettlePolicy = SettlePolicy(),
    gesture: NavGesture = NavGesture.Drag(Orientation.Horizontal, zone = GestureZone.Edge(28.dp)),
    displayCorners: (() -> DisplayCorners)? = null,
): SpatialNavTransition {
    require(parallax in 0f..1f) { "parallax must be in 0..1, was $parallax" }
    require(coveredScrim in 0f..1f) { "coveredScrim must be in 0..1, was $coveredScrim" }
    require(edgeShadow in 0f..1f) { "edgeShadow must be in 0..1, was $edgeShadow" }
    return spatialTransition(
        visibleDepth = 1,
        spring = spring,
        gesture = gesture,
        settle = settle,
        displayCorners = displayCorners,
    ) { p ->
        val dir = if (p.isRtl) -1f else 1f
        if (p.depth <= 0f) {
            val t = (-p.depth).coerceIn(0f, 1.5f)
            translationX = t * p.widthPx * dir
            // Taper the leading-edge shadow down smoothly as the top screen nears full exit,
            // and turn it off completely at rest (depth == 0) to keep retained GPU layers active.
            edgeShadowAlpha = if (t > 0.001f) edgeShadow * (1f - t * t).coerceIn(0f, 1f) else 0f
            zIndex = if (t > 0.001f) 2f else 0f
            if (t > 0.001f) interpolateCorners(p.displayCorners, 0f, 0f)
        } else {
            val d = p.depth.coerceIn(0f, 1f)
            translationX = -d * p.widthPx * parallax * dir
            scrimAlpha = d * coveredScrim
            zIndex = 0f
        }
    }
}

/**
 * Multi-depth stacked card transition inspired by Appyx's `BackStack3D` and iOS stacked modal
 * sheets (NAVIGATION-MOTION.md §4.4 & §5):
 * - Renders [visibleDepth] (default `3`) screens simultaneously.
 * - The top card enters from the bottom and dismisses downward; underlying cards peek
 *   [stepOffsetDp] higher per depth, scale down by [stepScale] around the top-center pivot, morph
 *   smoothly from hardware display corners to [cardCornerDp], and dim via [depthScrim].
 * - Dragging down interactively pulls the top card off while every underlying card rises,
 *   un-scales, and un-dims in 1:1 lockstep with release velocity handoff.
 */
public fun StackedCardsTransition(
    visibleDepth: Int = 3,
    cardCornerDp: Float = 16f,
    stepOffsetDp: Float = 16f,
    stepScale: Float = 0.055f,
    depthScrim: Float = 0.12f,
    spring: Spring = Spring(380.milliseconds),
    settle: SettlePolicy = SettlePolicy(),
    gesture: NavGesture =
        NavGesture.Drag(
            Orientation.Vertical,
            zone = GestureZone.FullScreen,
            cooperateWithScroll = true,
        ),
    displayCorners: (() -> DisplayCorners)? = null,
): SpatialNavTransition {
    require(visibleDepth >= 2) {
        "visibleDepth must be >= 2 for StackedCardsTransition, was $visibleDepth"
    }
    require(cardCornerDp >= 0f) { "cardCornerDp must be >= 0, was $cardCornerDp" }
    require(stepOffsetDp >= 0f) { "stepOffsetDp must be >= 0, was $stepOffsetDp" }
    require(stepScale in 0f..0.3f) { "stepScale must be in 0..0.3, was $stepScale" }
    require(depthScrim in 0f..1f) { "depthScrim must be in 0..1, was $depthScrim" }
    return spatialTransition(
        visibleDepth = visibleDepth,
        spring = spring,
        gesture = gesture,
        settle = settle,
        displayCorners = displayCorners,
    ) { p ->
        val cardRadius = p.dp(cardCornerDp)
        // Rounded cards already clip to their bounds. Cache their contents while the stack is
        // between slots, then release the GPU buffers as each card settles.
        if (cardRadius > 0f && p.depth % 1f != 0f && p.depth < visibleDepth) {
            compositingStrategy = CompositingStrategy.Offscreen
        }
        val topOffset = (visibleDepth - 1) * p.dp(stepOffsetDp)
        if (p.depth < 0f) {
            val t = -p.depth
            translationY = topOffset + t * p.heightPx
            cornerRadius = cardRadius
            shadowElevation = p.dp(24f)
            zIndex = visibleDepth + 2f
        } else {
            val d = p.depth
            val clampedScale = (1f - d * stepScale).coerceAtLeast(0.75f)
            scaleX = clampedScale
            scaleY = clampedScale
            transformOriginX = 0.5f
            transformOriginY = 0f
            translationY = topOffset - d * p.dp(stepOffsetDp)
            if (p.displayCorners.isZero) cornerRadius = cardRadius
            else interpolateCorners(p.displayCorners, cardRadius, d.coerceIn(0f, 1f))
            scrimAlpha = (d * depthScrim).coerceIn(0f, 0.45f)
            shadowElevation = if (d < 0.5f) p.dp(16f) * (1f - d * 2f) else 0f
            // Fade cards cleanly once they move behind the last visible slot.
            val fadeStart = (visibleDepth - 1).toFloat()
            alpha = if (d > fadeStart) (1f - (d - fadeStart)).coerceIn(0f, 1f) else 1f
            zIndex = visibleDepth - d
        }
    }
}

/**
 * Material 3 predictive-back transition using full [BackEvent] geometry (`edge`, `touchY`,
 * `startY`) and physical [DisplayCorners] (NAVIGATION-MOTION.md §5):
 * - During a predictive-back swipe, the exiting screen shrinks smoothly to [minScale] (`0.90×`),
 *   shifts horizontally away from the swiped edge with an 8 dp margin, tracks finger vertical
 *   movement (`touchY - startY`), and morphs corners from the physical bezel radius to
 *   [cornerRadiusDp] (`28 dp`).
 * - The revealed screen underneath dims under [coveredScrim] (`25%`) that lifts as the pop commits.
 * - Programmatic pushes/pops without a gesture use a crisp shared-axis horizontal glide.
 */
public fun MaterialPredictiveTransition(
    minScale: Float = 0.90f,
    cornerRadiusDp: Float = 28f,
    coveredScrim: Float = 0.25f,
    spring: Spring = Spring(350.milliseconds),
    settle: SettlePolicy = SettlePolicy(),
    gesture: NavGesture = NavGesture.Drag(Orientation.Horizontal, zone = GestureZone.Edge(28.dp)),
    displayCorners: (() -> DisplayCorners)? = null,
): SpatialNavTransition {
    require(minScale in 0.5f..1f) { "minScale must be in 0.5..1, was $minScale" }
    require(cornerRadiusDp >= 0f) { "cornerRadiusDp must be >= 0, was $cornerRadiusDp" }
    require(coveredScrim in 0f..1f) { "coveredScrim must be in 0..1, was $coveredScrim" }
    return spatialTransition(
        visibleDepth = 1,
        spring = spring,
        gesture = gesture,
        settle = settle,
        displayCorners = displayCorners,
    ) { p ->
        val ev = p.gestureEvent
        val marginPx = p.dp(8f)
        if (ev != null) {
            if (p.depth <= 0f) {
                val progress = (-p.depth).coerceIn(0f, 1f)
                val s = lerpFloat(1f, minScale, progress)
                scaleX = s
                scaleY = s
                val shiftMax = (p.widthPx - p.widthPx * s) * 0.5f - marginPx * progress
                val dir =
                    when (ev.edge) {
                        BackEdge.Start -> if (p.isRtl) -1f else 1f
                        BackEdge.End -> if (p.isRtl) 1f else -1f
                        else -> 0f
                    }
                translationX = shiftMax.coerceAtLeast(0f) * dir
                val maxY = (p.heightPx / 20f - marginPx).coerceAtLeast(0f)
                val yFactor =
                    ((ev.touchY - ev.startY) / p.heightPx) * (progress * 3f).coerceAtMost(1f)
                translationY = maxY * yFactor
                interpolateCorners(p.displayCorners, p.dp(cornerRadiusDp), progress)
                shadowElevation = p.dp(12f) * progress
                alpha =
                    if (progress > 0.75f) (1f - (progress - 0.75f) / 0.25f).coerceIn(0f, 1f) else 1f
                zIndex = 2f
            } else {
                val d = p.depth.coerceIn(0f, 1f)
                scrimAlpha = d * coveredScrim
                zIndex = 0f
            }
        } else {
            val dir = if (p.isRtl) -1f else 1f
            val slidePx = p.dp(36f)
            if (p.depth <= 0f) {
                val t = (-p.depth).coerceIn(0f, 1f)
                translationX = t * slidePx * dir
                alpha = (1f - t).coerceIn(0f, 1f)
                zIndex = if (t > 0.001f) 2f else 0f
            } else {
                val d = p.depth.coerceIn(0f, 1f)
                translationX = -d * slidePx * dir
                scrimAlpha = d * (coveredScrim * 0.6f)
                alpha = (1f - d).coerceIn(0f, 1f)
                zIndex = 0f
            }
        }
    }
}

/**
 * 3D perspective cube rotation transition hinged at the meeting edge (Appyx
 * `SpotlightSliderRotation`-inspired; NAVIGATION-MOTION.md §5).
 */
public fun Cube3DTransition(
    cameraDistance: Float = 12f,
    faceScrim: Float = 0.35f,
    spring: Spring = Spring(420.milliseconds),
    settle: SettlePolicy = SettlePolicy(),
    gesture: NavGesture = NavGesture.Drag(Orientation.Horizontal, zone = GestureZone.Edge(32.dp)),
): SpatialNavTransition {
    require(cameraDistance > 0f) { "cameraDistance must be > 0, was $cameraDistance" }
    require(faceScrim in 0f..1f) { "faceScrim must be in 0..1, was $faceScrim" }
    return spatialTransition(
        visibleDepth = 1,
        spring = spring,
        gesture = gesture,
        settle = settle,
    ) { p ->
        val dir = if (p.isRtl) -1f else 1f
        this.cameraDistance = cameraDistance
        if (p.depth <= 0f) {
            val t = (-p.depth).coerceIn(0f, 1f)
            transformOriginX = if (p.isRtl) 1f else 0f
            translationX = t * p.widthPx * dir
            rotationY = t * 90f * dir
            scrimAlpha = t * faceScrim
            zIndex = if (t > 0.001f) 2f else 0f
        } else {
            val d = p.depth.coerceIn(0f, 1f)
            transformOriginX = if (p.isRtl) 0f else 1f
            translationX = -d * p.widthPx * dir
            rotationY = -d * 90f * dir
            scrimAlpha = d * faceScrim
            zIndex = 1f
        }
    }
}

/**
 * Z-axis depth zoom transition (Appyx `SpotlightStack3D` / visionOS-inspired; NAVIGATION-MOTION.md
 * §5) showing [visibleDepth] planes zooming along Z with scrim shading.
 */
public fun DepthZoomTransition(
    visibleDepth: Int = 2,
    enterScale: Float = 0.86f,
    coveredScale: Float = 1.08f,
    coveredScrim: Float = 0.22f,
    spring: Spring = Spring(380.milliseconds),
    settle: SettlePolicy = SettlePolicy(),
): SpatialNavTransition {
    require(visibleDepth >= 1) { "visibleDepth must be >= 1, was $visibleDepth" }
    require(enterScale > 0f && coveredScale > 0f) { "scales must be > 0" }
    return spatialTransition(
        visibleDepth = visibleDepth,
        spring = spring,
        gesture =
            NavGesture.Drag(
                Orientation.Vertical,
                zone = GestureZone.FullScreen,
                cooperateWithScroll = true,
            ),
        settle = settle,
    ) { p ->
        if (p.depth <= 0f) {
            val t = (-p.depth).coerceIn(0f, 1f)
            scale = lerpFloat(1f, enterScale, t).coerceAtLeast(SPATIAL_MIN_SCALE)
            alpha = (1f - t).coerceIn(0f, 1f)
            zIndex = visibleDepth + 1f
        } else {
            val d = p.depth
            scale =
                lerpFloat(1f, coveredScale, d.coerceAtMost(1.5f)).coerceAtLeast(SPATIAL_MIN_SCALE)
            scrimAlpha = (d * coveredScrim).coerceIn(0f, 0.55f)
            alpha = (1f - (d - (visibleDepth - 1)).coerceAtLeast(0f)).coerceIn(0f, 1f)
            zIndex = visibleDepth - d
        }
    }
}

// --- Interactive Navigation Gesture Modifier (NAVIGATION-MOTION.md §4.2) -------------------------

/**
 * Attaches interactive drag-to-pop gestures for [transition] onto this container, bridging pointer
 * drags and unconsumed nested-scroll boundary overscroll directly into [backDispatcher] with
 * [SettlePolicy] velocity projection (NAVIGATION-MOTION.md §4.2–§4.3).
 *
 * Apply this to the container wrapping a `NavHost` or `RouterHost` when using gesture-driven
 * transitions such as [CupertinoSlideTransition], [StackedCardsTransition], or [Cube3DTransition].
 */
public fun Modifier.interactiveNavGesture(
    transition: NavTransition?,
    backDispatcher: BackDispatcher? = untrack { LocalBack.current },
): Modifier {
    val driven = transition as? GestureNavTransition ?: return this
    val drag = driven.drivenBy as? NavGesture.Drag ?: return this
    if (backDispatcher == null) return this
    return InteractiveNavGestureModifier(this, drag, driven.settlesBy, backDispatcher)
}

internal class InteractiveNavGestureModifier(
    outer: Modifier,
    private val gesture: NavGesture.Drag,
    private val settle: SettlePolicy,
    private val backDispatcher: BackDispatcher,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val horizontal = gesture.orientation == Orientation.Horizontal
        var active = false
        var accepted = false
        var startX = 0f
        var startY = 0f
        var dragPx = 0f
        var lastVelPx = 0f
        // Across the drag's axis the finger is only watched: a page can follow it both ways.
        var crossStart = 0f
        var crossNow = 0f
        fun crossTouch(): Float {
            val host = env.host ?: return Float.NaN
            return if (horizontal) host.lastTouchY else host.lastTouchX
        }

        fun directionSign(): Float {
            val rev = if (gesture.reverseDirection) -1f else 1f
            val rtl = if (horizontal && node.effectiveRtl()) -1f else 1f
            return rev * rtl
        }

        fun spanPx(): Float =
            (if (horizontal) node.measuredWidth else node.measuredHeight)
                .toFloat()
                .coerceAtLeast(1f)

        fun resolvedEdge(): BackEdge =
            when {
                horizontal -> if (gesture.reverseDirection) BackEdge.End else BackEdge.Start
                else -> if (gesture.reverseDirection) BackEdge.Bottom else BackEdge.Top
            }

        fun zoneAccepts(posX: Float, posY: Float): Boolean {
            val w = node.measuredWidth.toFloat().coerceAtLeast(1f)
            val h = node.measuredHeight.toFloat().coerceAtLeast(1f)
            return when (val z = gesture.zone) {
                GestureZone.FullScreen -> true
                is GestureZone.Edge -> {
                    val edgePx = z.width.value * env.density
                    if (horizontal) {
                        val fromRight = node.effectiveRtl() != gesture.reverseDirection
                        if (fromRight) posX >= w - edgePx else posX <= edgePx
                    } else {
                        if (gesture.reverseDirection) posY >= h - edgePx else posY <= edgePx
                    }
                }
                is GestureZone.Custom -> z.accepts(posX, posY, w, h)
            }
        }

        fun emitProgress() {
            val span = spanPx()
            val p = (dragPx / span).coerceIn(0f, 1f)
            val sign = directionSign()
            val touch = crossTouch()
            if (!touch.isNaN()) crossNow = touch
            val cross = crossNow - crossStart
            val curX = startX + if (horizontal) dragPx * sign else cross
            val curY = startY + if (horizontal) cross else dragPx * sign
            backDispatcher.gestureProgress(
                BackEvent(
                    progress = p,
                    systemProgress = p,
                    edge = resolvedEdge(),
                    touchX = curX,
                    touchY = curY,
                    startX = startX,
                    startY = startY,
                    velocityX = if (horizontal) lastVelPx * sign else 0f,
                    velocityY = if (horizontal) 0f else lastVelPx * sign,
                )
            )
        }

        // A finger that only moves across the axis makes no drag deltas.
        val watchCross =
            object : NodeMotion {
                override fun tick(frameNanos: Long, timeScale: Float): Boolean {
                    if (!active) return false
                    val touch = crossTouch()
                    if (!touch.isNaN() && touch != crossNow) emitProgress()
                    return true
                }

                override fun finish() = Unit
            }

        fun begin() {
            active = true
            val touch = crossTouch()
            crossStart = if (touch.isNaN()) 0f else touch
            crossNow = crossStart
            NodeAnimations.add(watchCross)
        }

        fun finishGesture(releaseVelocityPx: Float) {
            if (!active) return
            active = false
            accepted = false
            val span = spanPx()
            val progress = (dragPx / span).coerceIn(0f, 1f)
            val signedVel = releaseVelocityPx * directionSign()
            val commit = settle.shouldCommit(progress, signedVel, span, env.density)
            dragPx = 0f
            lastVelPx = 0f
            if (commit) backDispatcher.commitGesture() else backDispatcher.cancelGesture()
        }

        // Direct drag handler for non-scrollable areas or edge bezel touches.
        node.setDragHandler(
            horizontal = horizontal,
            handler =
                crow.ui.node.DragHandler(
                    onDragStarted = { start ->
                        startX = start.x
                        startY = start.y
                        dragPx = 0f
                        lastVelPx = 0f
                        accepted = zoneAccepts(start.x, start.y)
                        active = false
                    },
                    onDelta = { rawDelta ->
                        if (!accepted) {
                            0f
                        } else {
                            val signed = rawDelta * directionSign()
                            if (!active) {
                                if (signed <= 0f) {
                                    0f
                                } else if (backDispatcher.startGesture()) {
                                    begin()
                                    dragPx = signed.coerceAtLeast(0f)
                                    emitProgress()
                                    rawDelta
                                } else {
                                    accepted = false
                                    0f
                                }
                            } else {
                                dragPx = (dragPx + signed).coerceAtLeast(0f)
                                emitProgress()
                                rawDelta
                            }
                        }
                    },
                    onDragStopped = { velocity ->
                        if (active) {
                            lastVelPx = velocity * directionSign()
                            emitProgress()
                            finishGesture(velocity)
                        } else {
                            accepted = false
                        }
                    },
                    enabled = true,
                    reverseDirection = false,
                    interaction = null,
                    startImmediately = false,
                ),
        )

        // Nested scroll cooperation: scrollable children scroll first; unconsumed boundary
        // overscroll
        // seamlessly starts and drives the interactive navigation gesture without lifting a finger.
        if (gesture.cooperateWithScroll) {
            node.addNestedScrollConnection(
                object : NestedScrollConnection {
                    override fun onPreScroll(
                        available: Offset,
                        source: NestedScrollSource,
                    ): Offset {
                        if (!active || source != NestedScrollSource.Drag) return Offset.Zero
                        val raw = if (horizontal) available.x else available.y
                        val signed = raw * directionSign()
                        if (signed >= 0f) return Offset.Zero
                        // Dragging back toward 0 while gesture is open shrinks the preview before
                        // scrolling content.
                        val consume = (-signed).coerceAtMost(dragPx)
                        if (consume <= 0f) return Offset.Zero
                        dragPx -= consume
                        emitProgress()
                        val consumedRaw = -consume * directionSign()
                        return if (horizontal) Offset(consumedRaw, 0f) else Offset(0f, consumedRaw)
                    }

                    override fun onPostScroll(
                        consumed: Offset,
                        available: Offset,
                        source: NestedScrollSource,
                    ): Offset {
                        if (source != NestedScrollSource.Drag) return Offset.Zero
                        if (gesture.zone !is GestureZone.FullScreen) return Offset.Zero
                        val raw = if (horizontal) available.x else available.y
                        val signed = raw * directionSign()
                        if (!active) {
                            if (signed <= 0f) return Offset.Zero
                            if (!backDispatcher.startGesture()) return Offset.Zero
                            begin()
                            val touchX = env.host?.lastTouchX ?: Float.NaN
                            val touchY = env.host?.lastTouchY ?: Float.NaN
                            startX = if (touchX.isNaN()) node.measuredWidth * 0.5f else touchX
                            startY = if (touchY.isNaN()) node.measuredHeight * 0.5f else touchY
                            dragPx = 0f
                        }
                        dragPx = (dragPx + signed).coerceAtLeast(0f)
                        emitProgress()
                        return if (horizontal) Offset(raw, 0f) else Offset(0f, raw)
                    }

                    override fun onPreFling(available: Velocity): Velocity {
                        if (!active) return Velocity.Zero
                        val rawVel = if (horizontal) available.x else available.y
                        lastVelPx = rawVel * directionSign()
                        emitProgress()
                        finishGesture(rawVel)
                        return if (horizontal) Velocity(rawVel, 0f) else Velocity(0f, rawVel)
                    }

                    override fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                        if (!active) return Velocity.Zero
                        val rawVel = if (horizontal) available.x else available.y
                        lastVelPx = rawVel * directionSign()
                        emitProgress()
                        finishGesture(rawVel)
                        return if (horizontal) Velocity(rawVel, 0f) else Velocity(0f, rawVel)
                    }
                }
            )
        }

        onCleanup {
            if (active) {
                active = false
                accepted = false
                backDispatcher.cancelGesture()
            }
        }
    }
}
