package crow.ui

import android.graphics.Paint
import android.graphics.Path
import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.BackEvent
import crow.runtime.DisplayCorners
import crow.runtime.NavTransition
import crow.runtime.ScreenChange
import crow.runtime.UiRegion
import crow.signals.detachedRoot
import crow.signals.renderEffect
import crow.ui.node.CORNERS
import crow.ui.node.LNode
import crow.ui.node.PlatformCanvas
import crow.ui.node.hostInvalidateLayers
import crow.ui.node.hostOverlays
import crow.ui.node.setSmoothness
import crow.ui.node.smoothness
import crow.ui.node.squared
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.time.Duration.Companion.milliseconds

/**
 * Computed per-frame geometry, corner radii, uniform scale factors, and alpha values for one frame
 * of [ContainerTransformNavTransition]. Reused across frames to guarantee zero heap allocation.
 */
internal class ContainerFrameState {
    /** Morphing container bounds `[x, y, w, h]` in root pixels. */
    val containerRect: FloatArray = FloatArray(4)

    /** Morphing container corner radii `[tlX, tlY, trX, trY, brX, brY, blX, blY]` in pixels. */
    val containerRadii: FloatArray = FloatArray(CORNERS)

    /** Scrim alpha in `0..255` (`p * baseScrimAlpha`). */
    var scrimAlpha: Int = 0

    /** Uniform scale factor (`scaleX == scaleY`) applied to the source container content. */
    var sourceScale: Float = 1f

    /** Uniform scale factor (`scaleX == scaleY`) applied to the arriving screen content. */
    var arrivingScale: Float = 1f

    /** Opacity (`0f..1f`) of the arriving screen (`FADE_MODE_IN` over `[0, fadeEnd]`). */
    var arrivingAlpha: Float = 0f

    /**
     * Opacity (`0f..1f`) of the container surface fill (`1f` with source; fades in on fallback).
     */
    var containerFillAlpha: Float = 1f

    /** Whether source container content should be drawn on this frame. */
    var drawSource: Boolean = false

    /** Whether arriving screen content should be drawn on this frame. */
    var drawArriving: Boolean = false

    /**
     * Where the source is drawn. The container itself, unless the arriving screen shows the same
     * element: then the place that one has on the page, so the two are one picture all the way.
     */
    val sourcePlace: FloatArray = FloatArray(4)

    /** Where the whole arriving page is drawn `[x, y, w, h]`; the container shows a part of it. */
    val page: FloatArray = FloatArray(4)
}

/**
 * How far a page held by a finger is from where its transition has it: moved by [x], [y] and scaled
 * by 1 + [scale] around its top left corner.
 */
internal class HeldOffset {
    var x: Float = 0f
    var y: Float = 0f
    var scale: Float = 0f
}

/**
 * Lines the page up by the element it shares with the screen it came from ([hero], in the page's
 * own pixels; null when it shows none), and moves everything by [held]. Call after
 * [computeContainerFrame].
 */
internal fun alignContainerPage(
    rawP: Float,
    sourceRect: FloatArray,
    targetRect: FloatArray,
    hero: FloatArray?,
    held: HeldOffset,
    out: ContainerFrameState,
) {
    val p = rawP.coerceIn(0f, 1f)
    val container = out.containerRect
    val place = out.sourcePlace
    val page = out.page
    if (hero != null && out.drawSource) {
        val scale = lerp(sourceRect[2] / hero[2], 1f, p)
        place[0] = lerp(sourceRect[0], targetRect[0] + hero[0], p)
        place[1] = lerp(sourceRect[1], targetRect[1] + hero[1], p)
        place[2] = hero[2] * scale
        place[3] = lerp(sourceRect[3], hero[3], p)
        page[0] = place[0] - hero[0] * scale
        page[1] = place[1] - hero[1] * scale
        page[2] = targetRect[2] * scale
        page[3] = targetRect[3] * scale
    } else {
        container.copyInto(place)
        container.copyInto(page)
    }
    val grow = held.scale
    if (grow == 0f && held.x == 0f && held.y == 0f) return
    container[0] += held.x
    container[1] += held.y
    container[2] += targetRect[2] * grow
    container[3] += targetRect[3] * grow
    page[0] += held.x
    page[1] += held.y
    page[2] += targetRect[2] * grow
    page[3] += targetRect[3] * grow
    if (hero != null && out.drawSource) {
        place[0] += held.x + hero[0] * grow
        place[1] += held.y + hero[1] * grow
        place[2] += hero[2] * grow
        place[3] += hero[3] * grow
    } else {
        container.copyInto(place)
    }
}

private fun LNode.isWithin(roots: ArrayList<LNode>): Boolean {
    var cur: LNode? = this
    while (cur != null) {
        for (i in 0 until roots.size) if (roots[i] === cur) return true
        cur = cur.parent
    }
    return false
}

private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

/** What [ZoomTransition] adds to a container transform. */
internal class ZoomMotion(
    /** Size of the covered screen while the page is over it. */
    val coveredScale: Float,
    val gesture: NavGesture,
    val settle: SettlePolicy,
)

/** A transition that [interactiveNavGesture] can drive. */
internal interface GestureNavTransition {
    val drivenBy: NavGesture
    val settlesBy: SettlePolicy
}

/**
 * Opens a screen out of the card, picture or button it belongs to, and lets it be pulled back into
 * it with a finger.
 *
 * Mark the card with [sharedElement] or [sharedContainer] on the first screen, and, if the second
 * one shows the same thing (an album's cover, large), mark it there with the same key. The page
 * then grows around that element, which stays one picture from the grid to its place on the page,
 * and lands exactly on the card on the way back, wherever the grid has been scrolled to meanwhile.
 * A page without it grows out of the card as a whole.
 *
 * ```kotlin
 * val zoom = ZoomTransition(containerColor = theme.background)
 * Box(Modifier.interactiveNavGesture(zoom)) {
 *     NavHost(stack, transition = zoom) { route -> … }
 * }
 * ```
 *
 * Pulling the page down (from the top of its content) or swiping back lifts it off the screen: it
 * follows the finger in every direction, a little smaller the further it goes, and on release flies
 * into the card at the finger's speed, or back to full size. The screen underneath stands back
 * while the page covers it.
 *
 * @param sharedKey the key to zoom from; by default the one both screens have.
 * @param spring the motion of opening, closing and letting go.
 * @param containerColor what the page is drawn on. Use the screen's background color; `0` for pages
 *   that paint their own.
 * @param scrimColor drawn over the covered screen.
 * @param coveredScale the size of the covered screen, as a part of its own.
 * @param gesture the drag that pulls the page off, for [interactiveNavGesture]; [NavGesture.None]
 *   to leave only system back.
 * @param settle when letting go closes the page.
 */
public fun ZoomTransition(
    sharedKey: Any? = null,
    spring: Spring = Spring(440.milliseconds, bounce = 0f),
    containerColor: Int = 0xFFFFFFFF.toInt(),
    scrimColor: Int = 0x29000000,
    coveredScale: Float = 0.93f,
    gesture: NavGesture = NavGesture.Drag(Orientation.Vertical, zone = GestureZone.FullScreen),
    settle: SettlePolicy = SettlePolicy(distanceThreshold = 0.14f),
): NavTransition {
    require(coveredScale > 0f && coveredScale <= 1f) {
        "coveredScale must be in (0, 1], was $coveredScale"
    }
    return ContainerTransformNavTransition(
        spring = spring,
        sharedKey = sharedKey,
        scrimColor = scrimColor,
        containerColor = containerColor,
        fadeEnd = ContainerTransformNavTransition.DEFAULT_FADE_END,
        fallbackScale = ContainerTransformNavTransition.DEFAULT_FALLBACK_SCALE,
        zoom = ZoomMotion(coveredScale, gesture, settle),
    )
}

/**
 * Pure, allocation-free frame evaluation for [ContainerTransformNavTransition]
 * (docs/proposal/CONTAINER-TRANSFORM.md §3).
 *
 * Content is only ever scaled uniformly (`scaleX == scaleY`); shape differences are expressed
 * through the morphed rounded-rectangle clip (`containerRect` + `containerRadii`).
 */
internal fun computeContainerFrame(
    rawP: Float,
    hasSource: Boolean,
    sourceRect: FloatArray,
    sourceRadii: FloatArray,
    targetRect: FloatArray,
    targetRadii: FloatArray,
    scrimColor: Int,
    fadeEnd: Float,
    fallbackScale: Float,
    out: ContainerFrameState,
) {
    val p = rawP.coerceIn(0f, 1f)
    val baseScrimAlpha = (scrimColor ushr 24) and 0xFF
    out.scrimAlpha = (baseScrimAlpha * p + 0.5f).toInt().coerceIn(0, 255)

    val tw = targetRect[2]
    val th = targetRect[3]
    if (tw <= 0f || th <= 0f) {
        out.drawSource = false
        out.drawArriving = false
        out.containerRect[0] = 0f
        out.containerRect[1] = 0f
        out.containerRect[2] = 0f
        out.containerRect[3] = 0f
        for (i in 0 until 8) out.containerRadii[i] = 0f
        return
    }

    val arrivingAlpha =
        if (fadeEnd <= 0f) {
            if (p > 0f) 1f else 0f
        } else {
            (p / fadeEnd).coerceIn(0f, 1f)
        }
    out.arrivingAlpha = arrivingAlpha

    if (hasSource && sourceRect[2] > 1f && sourceRect[3] > 1f) {
        SharedTransitionDraw.lerpRect(sourceRect, targetRect, p, out.containerRect)
        SharedTransitionDraw.lerpRadii8(sourceRadii, targetRadii, p, out.containerRadii)
        out.sourceScale = out.containerRect[2] / sourceRect[2]
        out.arrivingScale = out.containerRect[2] / tw
        out.containerFillAlpha = 1f
        out.drawSource = true
        out.drawArriving = arrivingAlpha > 0f
    } else {
        val fw = tw * fallbackScale
        val fh = th * fallbackScale
        val fx = targetRect[0] + (tw - fw) * 0.5f
        val fy = targetRect[1] + (th - fh) * 0.5f
        out.containerRect[0] = fx + (targetRect[0] - fx) * p
        out.containerRect[1] = fy + (targetRect[1] - fy) * p
        out.containerRect[2] = fw + (tw - fw) * p
        out.containerRect[3] = fh + (th - fh) * p
        for (i in 0 until 8) out.containerRadii[i] = targetRadii[i].coerceAtLeast(0f)
        out.containerRadii.setSmoothness(targetRadii.smoothness)
        out.sourceScale = 1f
        out.arrivingScale = out.containerRect[2] / tw
        out.containerFillAlpha = arrivingAlpha
        out.drawSource = false
        out.drawArriving = arrivingAlpha > 0f
    }
}

/**
 * Seekable Material / hero **container-transform** [NavTransition] for `NavHost`, rendered in one
 * zero-allocation host overlay pass (docs/proposal/CONTAINER-TRANSFORM.md).
 *
 * Content is only ever scaled **uniformly** (`scaleX == scaleY`); the card-to-screen shape change
 * is a morphing rounded-rectangle clip interpolating from the source container's corner radii
 * (`Modifier.sharedContainer(key, cornerRadius)` or its own clip/background radii) to the device's
 * physical [DisplayCorners]. The arriving screen fades in over `p ∈ [0, fadeEnd]` (Material's
 * default `FADE_MODE_IN`) while a scrim dims the stationary underlying screen.
 *
 * On pop and predictive back (`seek`), the source container is re-resolved live by key from the
 * revealed screen so list scrolls, relayouts, and rotations always land back on the card's current
 * bounds. When no matching source container exists, falls back to a centered container morphing
 * from [fallbackScale] with the display's corner radii.
 *
 * @param spring Spring physics driving forward expansion, pop collapse, and gesture release.
 * @param sharedKey Optional explicit `Modifier.sharedContainer(key)` /
 *   `Modifier.sharedElement(key)` to anchor the container morph; when `null`, uses the first shared
 *   key present on both screens.
 * @param scrimColor ARGB scrim color drawn over the underlying screen at full expansion (`0`
 *   disables).
 * @param containerColor Opaque surface fill drawn inside the morphing rounded container (`0`
 *   disables).
 * @param fadeEnd Progress fraction (`0f..1f`, default `0.3f`) by which the arriving screen reaches
 *   full opacity (`FADE_MODE_IN`).
 * @param fallbackScale Starting uniform scale (`(0f, 1f]`) when no matching source container
 *   exists.
 */
public class ContainerTransformNavTransition
internal constructor(
    private val spring: Spring,
    private val sharedKey: Any?,
    private val scrimColor: Int,
    private val containerColor: Int,
    private val fadeEnd: Float,
    private val fallbackScale: Float,
    private val zoom: ZoomMotion?,
) : NavTransition, GestureNavTransition {

    public constructor(
        spring: Spring = Spring.Calm,
        sharedKey: Any? = null,
        scrimColor: Int = DEFAULT_SCRIM_COLOR,
        containerColor: Int = DEFAULT_CONTAINER_COLOR,
        fadeEnd: Float = DEFAULT_FADE_END,
        fallbackScale: Float = DEFAULT_FALLBACK_SCALE,
    ) : this(spring, sharedKey, scrimColor, containerColor, fadeEnd, fallbackScale, null)

    override val drivenBy: NavGesture
        get() = zoom?.gesture ?: NavGesture.None

    override val settlesBy: SettlePolicy
        get() = zoom?.settle ?: SettlePolicy()

    init {
        require(fadeEnd in 0f..1f) { "fadeEnd must be in 0..1, was $fadeEnd" }
        require(fallbackScale > 0f && fallbackScale <= 1f) {
            "fallbackScale must be in (0, 1], was $fallbackScale"
        }
    }

    /**
     * One active container-transform overlay driving both the underlying (`below`) and arriving or
     * exiting (`above`) regions from a single progress [Animatable] (`0f` = card, `1f` = full
     * screen).
     */
    private inner class ContainerSession(
        val above: NodeRegion,
        var below: NodeRegion?,
        var key: Any?,
        initialProgress: Float,
    ) : CancellableMotion {
        val progress: Animatable = Animatable(initialProgress, threshold = 0.0005f)
        var aboveDone: (() -> Unit)? = null
        var belowDone: (() -> Unit)? = null
        var seekPos: Float = Float.NaN
        var seekNanos: Long = 0L
        var seekVelocity: Float = 0f

        private val host = above.env.host ?: above.parentNode.hostOf(above.parentNode)
        private val aboveNodes = ArrayList<LNode>(4)
        private val belowNodes = ArrayList<LNode>(4)
        private var sourceNode: LNode? = null
        private var sourceHidden = false
        private var aboveHidden = false
        private var overlayRegistered = false
        private var finished = false
        private var publishedProgress = Float.NaN

        // Reused per-frame scratch buffers (zero heap allocation in drawAt).
        private val posScratch = IntArray(2)
        private val sourceRect = FloatArray(4)
        private val sourceInsets = FloatArray(2)
        private val sourceRadii = FloatArray(CORNERS)
        private val targetRect = FloatArray(4)
        private val targetRadii = FloatArray(CORNERS)
        private val clipPath = Path()
        private val frameState = ContainerFrameState()
        private val scrimPaint = Paint().apply { style = Paint.Style.FILL }
        private val containerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        // A page in a finger: where the finger has it, on top of where [progress] has it.
        private var held = false
        private val heldX = Animatable(0f, threshold = 0.25f)
        private val heldY = Animatable(0f, threshold = 0.25f)
        private val heldScale = Animatable(0f, threshold = 0.0005f)
        private var heldNanos = 0L
        private var heldSpeedX = 0f
        private var heldSpeedY = 0f
        // Where the page was when it was caught in the air.
        private var caughtX = 0f
        private var caughtY = 0f
        private var caughtScale = 0f
        private val heldOffset = HeldOffset()
        private var moving = 0
        private var heroNode: LNode? = null
        private val heroRect = FloatArray(4)
        private val heroInsets = FloatArray(2)
        private val heroRadii = FloatArray(CORNERS)
        private val belowRoots = ArrayList<LNode>(4)
        private var coveredBy = Float.NaN

        private val overlay: (PlatformCanvas) -> Unit = { canvas -> drawAt(canvas) }
        private val stopFollowing: () -> Unit = detachedRoot { dispose ->
            renderEffect({ progress.value }) { p, _ -> onProgress(p) }
            if (zoom != null)
                renderEffect({ heldX.value + heldY.value + heldScale.value }) { _, _ ->
                    host?.hostInvalidateLayers()
                }
            dispose
        }

        fun attach() {
            hideAboveNodes()
            resolveAndHideSource()
            if (!overlayRegistered && host != null) {
                overlayRegistered = true
                host.hostOverlays.add(overlay)
                host.hostInvalidateLayers()
            }
        }

        fun attachBelow(region: NodeRegion) {
            // drawAt resolves late or detached sources. A repeated seek on the same region
            // already received its depth from onProgress.
            if (below === region) return
            if (below?.motion === this) {
                below?.motion = null
            }
            below = region
            region.motion = this
            region.depthSink?.invoke(progress.peek().coerceIn(0f, 1f))
            resolveAndHideSource()
            coveredBy = Float.NaN
            standBack(progress.peek().coerceIn(0f, 1f))
            host?.hostInvalidateLayers()
        }

        fun animateTo(target: Float, onSettled: (finished: Boolean) -> Unit) {
            seekPos = Float.NaN
            held = false
            val settled = settled@{ ok: Boolean ->
                // Caught again meanwhile, or another part is still moving.
                if (!ok || --moving > 0 || held) return@settled
                val aDone = aboveDone
                val bDone = belowDone
                aboveDone = null
                belowDone = null
                onProgress(target)
                teardown()
                onSettled(true)
                aDone?.invoke()
                bDone?.invoke()
            }
            if (zoom == null) {
                moving = 1
                progress.animateTo(target, spring, settled)
                return
            }
            moving = 4
            // A finger that rested before letting go throws nothing.
            val thrown = UiClock.uptimeNanos() - heldNanos < REST_NANOS
            heldX.snapTo(heldX.peek(), if (thrown) heldSpeedX else 0f)
            heldY.snapTo(heldY.peek(), if (thrown) heldSpeedY else 0f)
            heldNanos = 0L
            heldX.animateTo(0f, spring, settled)
            heldY.animateTo(0f, spring, settled)
            heldScale.animateTo(0f, spring, settled)
            progress.animateTo(target, spring, settled)
        }

        /** The finger that [event] tells of has the page. */
        fun hold(event: BackEvent) {
            val now = UiClock.uptimeNanos()
            if (!held) {
                held = true
                caughtX = heldX.peek()
                caughtY = heldY.peek()
                caughtScale = heldScale.peek()
                heldSpeedX = 0f
                heldSpeedY = 0f
                heldNanos = 0L
            }
            val w = above.parentNode.measuredWidth.toFloat().coerceAtLeast(1f)
            val h = above.parentNode.measuredHeight.toFloat().coerceAtLeast(1f)
            val dx = event.touchX - event.startX
            val dy = event.touchY - event.startY
            // Back from a key or a test has a progress, but no finger.
            val finger = dx != 0f || dy != 0f || event.startX != 0f || event.startY != 0f
            val far = if (finger) hypot(dx, dy) / h else event.progress * 0.5f
            val shrink = HELD_SHRINK * (1f - exp(-1.9f * far))
            val scale = 1f - shrink
            // The spot that was touched stays under the finger.
            val x = if (finger) event.touchX - event.startX * scale else w * shrink * 0.5f
            val y = if (finger) event.touchY - event.startY * scale else h * shrink * 0.5f
            // One caught in the air goes into the finger over the first stretch.
            val rest = (1f - far / CATCH_STRETCH).coerceIn(0f, 1f)
            val nextX = x + caughtX * rest
            val nextY = y + caughtY * rest
            val nextScale = (-shrink + caughtScale * rest).coerceAtLeast(-HELD_SHRINK)
            val sameSpot = nextX == heldX.peek() && nextY == heldY.peek()
            if (heldNanos != 0L && now > heldNanos && !(sameSpot && now - heldNanos < REST_NANOS)) {
                val dt = (now - heldNanos) / 1e9f
                heldSpeedX = 0.6f * (nextX - heldX.peek()) / dt + 0.4f * heldSpeedX
                heldSpeedY = 0.6f * (nextY - heldY.peek()) / dt + 0.4f * heldSpeedY
            }
            if (heldNanos == 0L || !sameSpot || now - heldNanos >= REST_NANOS) heldNanos = now
            heldX.snapTo(nextX)
            heldY.snapTo(nextY)
            heldScale.snapTo(nextScale)
            host?.hostInvalidateLayers()
        }

        fun seekTo(next: Float) {
            val now = UiClock.uptimeNanos()
            if (!seekPos.isNaN() && now > seekNanos) {
                val v = (next - seekPos) / ((now - seekNanos) / 1e9f)
                seekVelocity = 0.6f * v + 0.4f * seekVelocity
            } else {
                seekVelocity = 0f
            }
            seekPos = next
            seekNanos = now
            progress.snapTo(next, seekVelocity)
            onProgress(next)
        }

        override fun cancel() {
            val aDone = aboveDone
            val bDone = belowDone
            aboveDone = null
            belowDone = null
            progress.snapTo(progress.peek())
            heldX.snapTo(0f)
            heldY.snapTo(0f)
            heldScale.snapTo(0f)
            teardown()
            aDone?.invoke()
            bDone?.invoke()
        }

        private fun onProgress(rawP: Float) {
            val p = rawP.coerceIn(0f, 1f)
            // Synchronous seeks and the following render flush refer to the same frame.
            if (p == publishedProgress) return
            publishedProgress = p
            above.depthSink?.invoke(-(1f - p))
            below?.depthSink?.invoke(p)
            standBack(p)
            host?.hostInvalidateLayers()
        }

        /** How large the covered screen is now. */
        private fun coveredScale(): Float =
            if (zoom == null) 1f
            else 1f - (1f - zoom.coveredScale) * progress.peek().coerceIn(0f, 1f)

        /** Scales the covered screen around the middle of the window. */
        private fun standBack(p: Float) {
            if (zoom == null || below == null || coveredBy == p) return
            coveredBy = p
            val scale = coveredScale()
            val w = above.parentNode.measuredWidth
            val h = above.parentNode.measuredHeight
            belowRoots.clear()
            below?.collectNodes(belowRoots)
            for (i in 0 until belowRoots.size) {
                val n = belowRoots[i]
                if (n.isAnchor) continue
                // A screen that was put away has no size until the coming layout; it fills the
                // window, so its middle will do.
                val known = n.measuredWidth > 0 && n.measuredHeight > 0
                n.setLayerProperties(
                    scaleX = scale,
                    scaleY = scale,
                    transformOriginX = if (known) (w * 0.5f - n.x) / n.measuredWidth else 0.5f,
                    transformOriginY = if (known) (h * 0.5f - n.y) / n.measuredHeight else 0.5f,
                )
            }
        }

        private fun restoreBelow() {
            if (zoom == null || coveredBy.isNaN()) return
            coveredBy = Float.NaN
            belowRoots.clear()
            below?.collectNodes(belowRoots)
            for (i in 0 until belowRoots.size) {
                if (!belowRoots[i].isAnchor) belowRoots[i].setLayerProperties()
            }
        }

        /** The element both screens show, where the page has it, or null if it isn't in sight. */
        private fun heroOnPage(): FloatArray? {
            val k = key ?: return null
            if (zoom == null) return null
            var node = heroNode
            if (node == null || !isNodeAttached(node)) {
                val nodes = above.env.sharedElements[k] ?: return null
                aboveNodes.clear()
                above.collectNodes(aboveNodes)
                node =
                    SharedTransitionDraw.pickNode(nodes, above.env) { it.isWithin(aboveNodes) }
                        ?: return null
                heroNode = node
            }
            SharedTransitionDraw.captureNodeGeometry(
                node = node,
                env = above.env,
                posScratch = posScratch,
                outRect = heroRect,
                outInsets = heroInsets,
                outRadii = heroRadii,
            )
            heroRect[0] -= targetRect[0]
            heroRect[1] -= targetRect[1]
            val inSight =
                heroRect[2] > 1f &&
                    heroRect[3] > 1f &&
                    heroRect[1] > -heroRect[3] * 0.5f &&
                    heroRect[1] < targetRect[3] - heroRect[3] * 0.25f
            return if (inSight) heroRect else null
        }

        private fun hideAboveNodes() {
            aboveNodes.clear()
            above.collectNodes(aboveNodes)
            for (i in 0 until aboveNodes.size) {
                val n = aboveNodes[i]
                if (!n.isAnchor) n.setLayerProperties(alpha = 0f)
            }
            aboveHidden = aboveNodes.isNotEmpty()
        }

        private fun restoreAboveNodes() {
            if (!aboveHidden) return
            aboveHidden = false
            aboveNodes.clear()
            above.collectNodes(aboveNodes)
            for (i in 0 until aboveNodes.size) {
                val n = aboveNodes[i]
                if (!n.isAnchor) n.setLayerProperties(alpha = 1f)
            }
        }

        private fun hideSource(node: LNode?) {
            if (sourceNode === node && sourceHidden) return
            restoreSource()
            sourceNode = node
            if (node != null) {
                node.setLayerProperties(alpha = 0f)
                sourceHidden = true
            }
        }

        private fun restoreSource() {
            val prev = sourceNode
            if (prev != null && sourceHidden) {
                prev.setLayerProperties(alpha = 1f)
            }
            sourceHidden = false
            sourceNode = null
        }

        private fun isNodeAttached(node: LNode?): Boolean =
            node != null && node.hostOf(node) != null

        private fun resolveAndHideSource() {
            val belowRegion = below ?: return
            val resolved = findSourceNode(belowRegion, above, key, belowNodes, aboveNodes)
            if (resolved != null) {
                if (key == null) {
                    key = resolved.first
                    keyByRegion[above] = resolved.first
                }
                hideSource(resolved.second)
            } else {
                restoreSource()
            }
        }

        private fun teardown() {
            if (finished) return
            finished = true
            if (pendingExitSession === this) pendingExitSession = null
            if (activeSeekSession === this) activeSeekSession = null
            stopFollowing()
            restoreBelow()
            if (overlayRegistered) {
                overlayRegistered = false
                host?.hostOverlays?.remove(overlay)
            }
            restoreSource()
            restoreAboveNodes()
            if (above.motion === this) above.motion = null
            if (below?.motion === this) below?.motion = null
            host?.hostInvalidateLayers()
        }

        private fun drawAt(canvas: PlatformCanvas) {
            if (finished) return
            val parentNode = above.parentNode
            val pw = parentNode.measuredWidth
            val ph = parentNode.measuredHeight
            if (pw > 0 && ph > 0) {
                parentNode.positionInRoot(posScratch)
                targetRect[0] = posScratch[0].toFloat()
                targetRect[1] = posScratch[1].toFloat()
                targetRect[2] = pw.toFloat()
                targetRect[3] = ph.toFloat()
            } else {
                targetRect[0] = 0f
                targetRect[1] = 0f
                targetRect[2] = above.env.widthPx.toFloat()
                targetRect[3] = above.env.heightPx.toFloat()
            }
            if (targetRect[2] <= 0f || targetRect[3] <= 0f) return

            // Re-resolve the source container if it was lazily materialized (e.g. LazyColumn) or
            // detached on relayout/rotation; when attached, read its live bounds directly.
            val belowRegion = below
            if (belowRegion != null && (sourceNode == null || !isNodeAttached(sourceNode))) {
                resolveAndHideSource()
            }
            val src = sourceNode
            var hasSource = false
            if (src != null) {
                SharedTransitionDraw.captureNodeGeometry(
                    node = src,
                    env = above.env,
                    posScratch = posScratch,
                    outRect = sourceRect,
                    outInsets = sourceInsets,
                    outRadii = sourceRadii,
                )
                hasSource = sourceRect[2] > 1f && sourceRect[3] > 1f
                val covered = coveredScale()
                if (covered != 1f) {
                    val midX = targetRect[0] + targetRect[2] * 0.5f
                    val midY = targetRect[1] + targetRect[3] * 0.5f
                    sourceRect[0] = midX + (sourceRect[0] - midX) * covered
                    sourceRect[1] = midY + (sourceRect[1] - midY) * covered
                    sourceRect[2] *= covered
                    sourceRect[3] *= covered
                    for (i in 0 until 8) sourceRadii[i] *= covered
                }
            }

            val corners = above.env.appHost?.config?.displayCorners?.peek() ?: DisplayCorners.Zero
            SharedTransitionDraw.fillDisplayCornerRadiiPx(
                corners,
                parentNode.effectiveRtl(),
                targetRadii,
            )

            computeContainerFrame(
                rawP = progress.peek(),
                hasSource = hasSource,
                sourceRect = sourceRect,
                sourceRadii = sourceRadii,
                targetRect = targetRect,
                targetRadii = targetRadii,
                scrimColor = scrimColor,
                fadeEnd = fadeEnd,
                fallbackScale = fallbackScale,
                out = frameState,
            )
            heldOffset.x = heldX.peek()
            heldOffset.y = heldY.peek()
            heldOffset.scale = heldScale.peek()
            val hero = if (hasSource) heroOnPage() else null
            alignContainerPage(
                rawP = progress.peek(),
                sourceRect = sourceRect,
                targetRect = targetRect,
                hero = hero,
                held = heldOffset,
                out = frameState,
            )
            if (heldOffset.scale < 0f) {
                // Off the edges of the screen a page has corners even where the display has none.
                val corner =
                    HELD_CORNER_DP * above.env.density * (-heldOffset.scale * 10f).coerceAtMost(1f)
                val full = progress.peek().coerceIn(0f, 1f)
                for (i in 0 until 8) {
                    val radius = frameState.containerRadii[i]
                    frameState.containerRadii[i] = maxOf(radius, lerp(radius, corner, full))
                }
            }

            // 1. Scrim over the underlying screen.
            if (frameState.scrimAlpha > 0) {
                scrimPaint.color = (frameState.scrimAlpha shl 24) or (scrimColor and 0x00FFFFFF)
                canvas.drawRect(
                    targetRect[0],
                    targetRect[1],
                    targetRect[0] + targetRect[2],
                    targetRect[1] + targetRect[3],
                    scrimPaint,
                )
            }

            // 2. Morphing rounded container clip + surface fill.
            val cRect = frameState.containerRect
            if (cRect[2] <= 0f || cRect[3] <= 0f) return
            val containerSaved = canvas.save()
            SharedTransitionDraw.clipRoundedRect(canvas, clipPath, cRect, frameState.containerRadii)

            val baseContainerA = (containerColor ushr 24) and 0xFF
            if (baseContainerA > 0) {
                val fillA =
                    (baseContainerA * frameState.containerFillAlpha + 0.5f).toInt().coerceIn(0, 255)
                if (fillA > 0) {
                    containerPaint.color = (fillA shl 24) or (containerColor and 0x00FFFFFF)
                    canvas.drawRect(
                        cRect[0],
                        cRect[1],
                        cRect[0] + cRect[2],
                        cRect[1] + cRect[3],
                        containerPaint,
                    )
                }
            }

            // 3. Source container content, uniformly scaled to container width, top-aligned,
            // opaque.
            if (hero != null && frameState.drawSource && src != null) {
                // The container has the corners. Under a page that hides it there is nothing to
                // draw.
                if (frameState.arrivingAlpha < 1f) {
                    val place = frameState.sourcePlace
                    val placeSaved = canvas.save()
                    canvas.clipRect(
                        place[0],
                        place[1],
                        place[0] + place[2],
                        place[1] + place[3],
                    )
                    squared = src
                    try {
                        SharedTransitionDraw.drawNodeUniformCrop(
                            canvas = canvas,
                            node = src,
                            containerRect = place,
                            surfaceW = sourceRect[2] / coveredScale(),
                            surfaceH = sourceRect[3] / coveredScale(),
                            insetX = sourceInsets[0],
                            insetY = sourceInsets[1],
                            alpha = 1f,
                        )
                    } finally {
                        squared = null
                        canvas.restoreToCount(placeSaved)
                    }
                }
            } else if (frameState.drawSource && src != null) {
                SharedTransitionDraw.drawNodeUniformFitWidth(
                    canvas = canvas,
                    node = src,
                    containerRect = cRect,
                    surfaceW = sourceRect[2] / coveredScale(),
                    surfaceH = sourceRect[3] / coveredScale(),
                    insetX = sourceInsets[0],
                    insetY = sourceInsets[1],
                    alpha = 1f,
                )
            }

            // 4. Arriving screen root nodes, uniformly scaled to container width, top-aligned,
            // fading in.
            if (frameState.drawArriving) {
                aboveNodes.clear()
                above.collectNodes(aboveNodes)
                SharedTransitionDraw.drawNodesUniformFitWidth(
                    canvas = canvas,
                    nodes = aboveNodes,
                    containerRect = frameState.page,
                    targetW = targetRect[2],
                    targetH = targetRect[3],
                    alpha = frameState.arrivingAlpha,
                )
            }

            canvas.restoreToCount(containerSaved)
        }
    }

    /** Covered region announced by `Cover` just before `Enter` on a forward push. */
    private var pendingBelow: NodeRegion? = null
    private var pendingBelowDone: (() -> Unit)? = null

    /** Exit session created by `Exit` just before `Reveal` on a pop. */
    private var pendingExitSession: ContainerSession? = null

    /** Active seek session created by `seek(Exit)` just before `seek(Reveal)`. */
    private var activeSeekSession: ContainerSession? = null

    /** Resolved shared key remembered per pushed foreground region for pop / predictive back. */
    private val keyByRegion: HashMap<UiRegion, Any> = HashMap()

    override fun bindDepth(region: UiRegion, onDepth: (Float) -> Unit) {
        (region as? NodeRegion)?.depthSink = onDepth
    }

    override fun animate(region: UiRegion, change: ScreenChange, modal: Boolean, done: () -> Unit) {
        val r = region as NodeRegion
        when (change) {
            ScreenChange.Cover -> handleCover(r, done)
            ScreenChange.Enter -> handleEnter(r, done)
            ScreenChange.Exit -> handleExit(r, done)
            ScreenChange.Reveal -> handleReveal(r, done)
        }
    }

    private fun handleCover(r: NodeRegion, done: () -> Unit) {
        // Predictive-back cancel calls Enter(above) first, then Cover(below) second: attach to
        // the already-running session instead of starting a new push.
        val existing = r.motion as? ContainerSession
        if (existing != null && existing.below === r) {
            existing.belowDone?.let { prev ->
                existing.belowDone = null
                prev()
            }
            existing.belowDone = done
            return
        }
        cancelOtherMotion(r)
        // Flush any stale unconsumed pendingBelow before recording the new covered screen.
        pendingBelowDone?.let { stale ->
            pendingBelow = null
            pendingBelowDone = null
            stale()
        }
        pendingBelow = r
        pendingBelowDone = done
    }

    private fun handleEnter(r: NodeRegion, done: () -> Unit) {
        val existing = r.motion as? ContainerSession
        if (existing != null && existing.above === r) {
            // Predictive-back cancel (or mid-flight reversal back to Enter).
            if (activeSeekSession === existing) activeSeekSession = null
            if (pendingExitSession === existing) pendingExitSession = null
            existing.aboveDone?.let { prev ->
                existing.aboveDone = null
                prev()
            }
            existing.aboveDone = done
            existing.animateTo(1f) {}
            return
        }

        cancelOtherMotion(r)
        val below = pendingBelow
        val belowDone = pendingBelowDone
        pendingBelow = null
        pendingBelowDone = null

        val key = sharedKey ?: keyByRegion[r]
        val session =
            ContainerSession(
                above = r,
                below = below,
                key = key,
                initialProgress = 0f,
            )
        r.motion = session
        below?.motion = session
        session.aboveDone = done
        session.belowDone = belowDone
        session.attach()
        session.animateTo(1f) {}
    }

    private fun handleExit(r: NodeRegion, done: () -> Unit) {
        val existing = r.motion as? ContainerSession
        if (existing != null && existing.above === r) {
            // Commit after predictive-back seek, or pop interrupting a push mid-flight.
            if (activeSeekSession === existing) activeSeekSession = null
            existing.aboveDone?.let { prev ->
                existing.aboveDone = null
                prev()
            }
            existing.aboveDone = done
            pendingExitSession = existing
            existing.animateTo(0f) {
                keyByRegion.remove(r)
            }
            return
        }

        cancelOtherMotion(r)
        val key = sharedKey ?: keyByRegion[r]
        val session =
            ContainerSession(
                above = r,
                below = null,
                key = key,
                initialProgress = 1f,
            )
        r.motion = session
        session.aboveDone = done
        pendingExitSession = session
        session.attach()
        session.animateTo(0f) {
            keyByRegion.remove(r)
        }
    }

    private fun handleReveal(r: NodeRegion, done: () -> Unit) {
        val existing = r.motion as? ContainerSession
        if (existing != null && existing.below === r) {
            if (pendingExitSession === existing) pendingExitSession = null
            existing.belowDone?.let { prev ->
                existing.belowDone = null
                prev()
            }
            existing.belowDone = done
            return
        }
        val exitSession = pendingExitSession
        if (exitSession != null) {
            pendingExitSession = null
            cancelOtherMotion(r)
            exitSession.belowDone = done
            exitSession.attachBelow(r)
            return
        }
        // Exit already settled synchronously (e.g. Motion.timeScale == 0f): finish Reveal cleanly.
        cancelOtherMotion(r)
        r.depthSink?.invoke(0f)
        done()
    }

    override fun seek(region: UiRegion, change: ScreenChange, modal: Boolean, event: BackEvent) {
        val r = region as NodeRegion
        val next = (1f - event.progress.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        when (change) {
            ScreenChange.Exit -> {
                val existing = r.motion as? ContainerSession
                val session =
                    if (existing != null && existing.above === r) {
                        existing
                    } else {
                        cancelOtherMotion(r)
                        val key = sharedKey ?: keyByRegion[r]
                        ContainerSession(
                                above = r,
                                below = null,
                                key = key,
                                initialProgress = if (zoom != null) 1f else next,
                            )
                            .also {
                                r.motion = it
                                it.attach()
                            }
                    }
                session.aboveDone?.let { prev ->
                    session.aboveDone = null
                    prev()
                }
                activeSeekSession = session
                if (zoom != null) session.hold(event) else session.seekTo(next)
            }
            ScreenChange.Reveal -> {
                val session =
                    (r.motion as? ContainerSession)?.takeIf { it.below === r } ?: activeSeekSession
                if (session != null) {
                    session.belowDone?.let { prev ->
                        session.belowDone = null
                        prev()
                    }
                    session.attachBelow(r)
                }
            }
            ScreenChange.Enter,
            ScreenChange.Cover -> Unit
        }
    }

    override fun reset(region: UiRegion) {
        val r = region as NodeRegion
        if (pendingBelow === r) {
            val done = pendingBelowDone
            pendingBelow = null
            pendingBelowDone = null
            done?.invoke()
        }
        keyByRegion.remove(r)
        resetRegionLayers(r)
    }

    private fun cancelOtherMotion(r: NodeRegion) {
        val m = r.motion
        if (m is CancellableMotion) m.cancel()
    }

    private fun findSourceNode(
        from: NodeRegion,
        to: NodeRegion,
        explicitKey: Any?,
        fromScratch: ArrayList<LNode>,
        toScratch: ArrayList<LNode>,
    ): Pair<Any, LNode>? {
        val shared = from.env.sharedElements
        if (shared.isEmpty()) return null
        fromScratch.clear()
        from.collectNodes(fromScratch)
        toScratch.clear()
        to.collectNodes(toScratch)

        val keyToMatch = explicitKey ?: sharedKey
        if (keyToMatch != null) {
            val nodes = shared[keyToMatch] ?: return null
            val src =
                SharedTransitionDraw.pickNode(nodes, from.env) { it.isWithin(fromScratch) }
                    ?: return null
            return keyToMatch to src
        }

        for ((k, nodes) in shared) {
            if (nodes.none { it.isWithin(toScratch) }) continue
            val src =
                SharedTransitionDraw.pickNode(nodes, from.env) { it.isWithin(fromScratch) }
                    ?: continue
            return k to src
        }
        return null
    }

    internal companion object {
        /** A page held by a finger never gets smaller than 1 minus this. */
        private const val HELD_SHRINK = 0.42f
        /** Corners of a held page on a display that has none. */
        private const val HELD_CORNER_DP = 32f
        /** A finger still for this long has stopped. */
        private const val REST_NANOS = 60_000_000L
        /** How far (of the height) a page caught in the air is dragged until it is in hand. */
        private const val CATCH_STRETCH = 0.06f

        const val DEFAULT_SCRIM_COLOR: Int = 0x52000000
        const val DEFAULT_CONTAINER_COLOR: Int = 0xFFFFFFFF.toInt()
        const val DEFAULT_FADE_END: Float = 0.3f
        const val DEFAULT_FALLBACK_SCALE: Float = 0.88f
    }
}
