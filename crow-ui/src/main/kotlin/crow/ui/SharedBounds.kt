package crow.ui

import android.graphics.Paint
import android.graphics.Path
import crow.motion.Motion
import crow.motion.Spring
import crow.motion.SpringMotion
import crow.signals.onCleanup
import crow.ui.node.CORNERS
import crow.ui.node.LNode
import crow.ui.node.NodeAnimations
import crow.ui.node.NodeMotion
import crow.ui.node.Oklab
import crow.ui.node.PlatformCanvas
import crow.ui.node.PlatformHost
import crow.ui.node.TextNode
import crow.ui.node.groundless
import crow.ui.node.hostInvalidateLayers
import crow.ui.node.hostOverlays
import crow.ui.node.isConcealed
import crow.ui.node.squared
import kotlin.time.Duration.Companion.milliseconds

/** The default motion of [Modifier.sharedBounds]: settles softly, a hair past its place. */
public val SharedBoundsSpring: Spring = Spring(420.milliseconds, bounce = 0.14f)

/**
 * Marks this node as the same thing as any other node with the same [key] on this screen, of which
 * one shows at a time: when one gives way to another, the element moves from the old one's place,
 * size and corners to the new one's instead of being cut.
 *
 * ```kotlin
 * if (expanded) Player(Modifier.sharedBounds("player").fillMaxWidth().height(320.dp))
 * else MiniPlayer(Modifier.sharedBounds("player").size(56.dp))
 * ```
 *
 * It works wherever one piece of UI replaces another: an `if`, a `when`, an [AnimatedContent] (the
 * element then travels on its own, above the transition of the rest). Content is scaled evenly and
 * cropped by one shape whose corners go from one radius to the other, so text and images never
 * stretch and the corners never double up: a picture stays centred, and what is in a container
 * keeps its place from the top as the container opens over it. Parts can be shared too, with keys
 * of their own (a player's artwork), and then travel separately above it. Turning back halfway
 * carries on from where the element is, at the speed it has, and if the new place moves meanwhile
 * (a list being scrolled), the element lands where that place is by then.
 *
 * While it moves it is drawn above the rest of the screen; touch and screen readers see the new
 * element in its place from the start. With animations turned off the change is immediate.
 *
 * Between two screens of a router use [sharedElement], which goes with the screen transition.
 *
 * @param key what identifies the element on this screen.
 * @param spring how the element travels to this node.
 */
public fun Modifier.sharedBounds(key: Any, spring: Spring = SharedBoundsSpring): Modifier =
    SharedBoundsModifier(this, key, spring)

private class SharedBoundsModifier(
    outer: Modifier,
    private val key: Any,
    private val spring: Spring,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val match = env.sharedBounds.getOrPut(key) { SharedBoundsMatch(key, env) }
        match.arrive(node, spring)
        onCleanup { match.leave(node) }
    }
}

/** The nodes that share one key on this screen, and the element's motion between them. */
internal class SharedBoundsMatch(private val key: Any, private val env: UiEnv) : NodeMotion {
    private class Place(val node: LNode, val spring: Spring)

    /** Mounted nodes, oldest first; one on its way out (an exit ghost) is inert. */
    private val places = ArrayList<Place>(2)

    /** The node that is the element now, or null while there is none. */
    private var current: Place? = null

    /** Where the element was last seen, for the node that takes over. */
    private val from = Geometry()
    private var fromNode: LNode? = null

    /** Frames left in which another node can still take over from one that left. */
    private var grace = 0

    // The flight: how far the drawn rect is from the current node's, going to zero. Springs on the
    // difference, not on the rect, keep up with a target that moves.
    private var flying = false
    private var source: LNode? = null
    private var host: PlatformHost? = null
    private var placed = false
    private val dx = SpringMotion()
    private val dy = SpringMotion()
    private val dw = SpringMotion()
    private val dh = SpringMotion()

    /** 0 showing the old node with its corners, 1 the new one. */
    private val turn = SpringMotion()
    private val drawn = Geometry()
    private val to = Geometry()
    private val old = Geometry()
    private val clip = Path()
    private val overlay: (PlatformCanvas) -> Unit = ::draw

    private class Geometry {
        val rect = FloatArray(4)
        val insets = FloatArray(2)
        val radii = FloatArray(CORNERS)
        private val at = IntArray(2)

        val tallness: Float
            get() = if (rect[2] > 0f) rect[3] / rect[2] else 0f

        val isEmpty: Boolean
            get() = rect[2] <= 0f || rect[3] <= 0f

        fun read(node: LNode, env: UiEnv) =
            SharedTransitionDraw.captureNodeGeometry(node, env, at, rect, insets, radii)

        fun set(other: Geometry) {
            other.rect.copyInto(rect)
            other.insets.copyInto(insets)
            other.radii.copyInto(radii)
        }
    }

    fun arrive(node: LNode, spring: Spring) {
        // A node that is still here gives way: see where it is before layout moves anything.
        current?.let { giveWay(it.node) }
        places += Place(node, spring)
        takeOver()
    }

    fun leave(node: LNode) {
        if (current?.node === node) giveWay(node)
        places.removeAll { it.node === node }
        if (source === node) source = null
        if (fromNode === node) fromNode = null
        node.isConcealed = false
        if (current == null) takeOver()
        if (places.isEmpty() && grace == 0) forget()
    }

    /** Something became inert or live again: an exit ghost is no longer the element. */
    fun refresh() {
        val now = current
        if (now != null && !now.node.isLeaving()) return
        if (now != null) giveWay(now.node)
        takeOver()
    }

    private fun giveWay(node: LNode) {
        if (flying && placed) from.set(drawn) else if (!flying) from.read(node, env)
        fromNode = node
        current = null
        // Nothing may take its place; it then leaves as if it weren't shared.
        grace = GRACE_FRAMES
        NodeAnimations.add(this)
    }

    private fun takeOver() {
        val next = places.lastOrNull { !it.node.isLeaving() } ?: return
        current = next
        if (grace == 0 || next.node === fromNode) {
            grace = 0
            if (!flying) next.node.isConcealed = false
            return
        }
        grace = 0
        if (from.isEmpty || Motion.clock == null || Motion.timeScale <= 0f) {
            land()
            return
        }
        begin(next)
    }

    private fun begin(next: Place) {
        source?.let(::reveal)
        source = fromNode?.takeIf { left -> places.any { it.node === left } }
        fromNode = null
        source?.isConcealed = true
        next.node.isConcealed = true
        placed = false
        flying = true
        // What shows now is the old look again, whatever part of the last turn was done.
        turn.snap(0f)
        if (host == null) {
            host = env.host
            host?.hostOverlays?.add(overlay)
        }
        NodeAnimations.add(this)
    }

    /**
     * The new node has been laid out: set off from where the element was. Called from the first
     * draw after it, so no frame shows the element in neither place.
     */
    private fun setOff(place: Place) {
        placed = true
        dx.setOff(from.rect[0] - to.rect[0], place.spring)
        dy.setOff(from.rect[1] - to.rect[1], place.spring)
        dw.setOff(from.rect[2] - to.rect[2], place.spring)
        dh.setOff(from.rect[3] - to.rect[3], place.spring)
        turn.start(1f, Spring(place.spring.duration), threshold = 0.002f)
    }

    /** Shows [node] again, unless it is on its way out: the element has just left it. */
    private fun reveal(node: LNode) {
        node.isConcealed = node.isLeaving()
    }

    /** Whether the node is part of something on its way out: an exit ghost takes no input. */
    private fun LNode.isLeaving(): Boolean {
        var n: LNode? = this
        while (n != null) {
            if (n.isInert) return true
            n = n.parent
        }
        return false
    }

    /** From [difference] to nothing, at the speed the element has. */
    private fun SpringMotion.setOff(difference: Float, spring: Spring) {
        val speed = velocity
        snap(difference)
        start(0f, spring, threshold = 0.25f, velocity = speed)
    }

    override fun tick(frameNanos: Long, timeScale: Float): Boolean {
        if (grace > 0 && --grace == 0) {
            // Nobody came. A flight to a node that left ends with it.
            fromNode = null
            land()
            if (places.isEmpty()) forget()
        }
        if (!flying) return grace > 0
        val place = current ?: return true
        val node = place.node
        if (timeScale <= 0f) {
            land()
            return false
        }
        if (!placed) {
            if (host != null && node.neverMeasured) return true
            to.read(node, env)
            if (host != null && !to.isEmpty) return true // the coming draw sets off
            land() // nowhere to draw, or nothing to go to
            return false
        }
        var running = dx.sample(frameNanos, timeScale)
        running = dy.sample(frameNanos, timeScale) or running
        running = dw.sample(frameNanos, timeScale) or running
        running = dh.sample(frameNanos, timeScale) or running
        running = turn.sample(frameNanos, timeScale) or running
        host?.hostInvalidateLayers()
        if (!running) land()
        return running
    }

    override fun finish() {
        grace = 0
        land()
        if (places.isEmpty()) forget()
    }

    private fun land() {
        source?.let(::reveal)
        source = null
        current?.node?.isConcealed = false
        flying = false
        placed = false
        for (m in arrayOf(dx, dy, dw, dh)) m.snap(0f)
        host?.hostOverlays?.remove(overlay)
        host?.hostInvalidateLayers()
        host = null
    }

    private fun forget() {
        land()
        NodeAnimations.remove(this)
        if (env.sharedBounds[key] === this) env.sharedBounds.remove(key)
    }

    /** Where the element is drawn now, `[x, y, w, h]`, or null at rest (for tests). */
    internal fun drawnRect(): FloatArray? = if (flying && placed) drawn.rect.copyOf() else null

    private fun draw(canvas: PlatformCanvas) {
        val place = current ?: return
        val node = place.node
        if (node.neverMeasured) return
        to.read(node, env)
        if (to.isEmpty) return
        if (!placed) setOff(place)
        drawn.rect[0] = to.rect[0] + dx.value
        drawn.rect[1] = to.rect[1] + dy.value
        drawn.rect[2] = (to.rect[2] + dw.value).coerceAtLeast(1f)
        drawn.rect[3] = (to.rect[3] + dh.value).coerceAtLeast(1f)
        val t = turn.value.coerceIn(0f, 1f)
        SharedTransitionDraw.lerpRadii8(from.radii, to.radii, t, drawn.radii)

        val left = source
        if (left != null) old.read(left, env)
        val saved = canvas.save()
        SharedTransitionDraw.clipRoundedRect(canvas, clip, drawn.rect, drawn.radii)
        if (isPicture(node) && (left == null || isPicture(left))) {
            // The new one comes in over the old, which stays solid until covered, so the
            // background never shows through. An `if` has already removed the old one: then it is
            // the new one all the way.
            val fade = if (left == null) 1f else (t * 1.6f - 0.1f).coerceIn(0f, 1f)
            if (left != null && fade < 1f) drawCropped(canvas, left, old, 1f)
            if (fade > 0f) drawCropped(canvas, node, to, fade)
        } else {
            drawContainer(canvas, node, left, t)
        }
        canvas.restoreToCount(saved)
    }

    /** Something without parts, like an image or a shape: cropped around its middle. */
    private fun isPicture(node: LNode): Boolean = node.childCount == 0 && node !is TextNode

    /**
     * Something with parts: they keep their place from the top, as if the container opened or
     * closed over them. A background color belongs to the moving shape and fills all of it, and
     * what was inside makes room for what is now. With any other background the taller of the two
     * looks is the ground, solid throughout, and the other fades on top of it, so there is a
     * surface under every part of the shape.
     */
    private fun drawContainer(canvas: PlatformCanvas, node: LNode, left: LNode?, t: Float) {
        val color = Oklab.mix(left?.background ?: node.background, node.background, t)
        if (color ushr 24 != 0) {
            fill.color = color
            val r = drawn.rect
            canvas.drawRect(r[0], r[1], r[0] + r[2], r[1] + r[3], fill)
            if (left != null) drawFromTop(canvas, left, old, 1f - t * 2.2f)
            drawFromTop(canvas, node, to, if (left == null) 1f else t * 2f - 0.9f)
            return
        }
        val fade = (t * 1.8f).coerceIn(0f, 1f)
        if (left == null) {
            drawFromTop(canvas, node, to, 1f)
        } else if (old.tallness >= to.tallness) {
            if (fade < 1f) drawFromTop(canvas, left, old, 1f)
            drawFromTop(canvas, node, to, fade)
        } else {
            drawFromTop(canvas, node, to, 1f)
            drawFromTop(canvas, left, old, 1f - fade)
        }
    }

    private val fill = Paint()

    private fun drawFromTop(canvas: PlatformCanvas, node: LNode, size: Geometry, alpha: Float) {
        groundless = node
        try {
            SharedTransitionDraw.drawNodeUniformFitWidth(
                canvas = canvas,
                node = node,
                containerRect = drawn.rect,
                surfaceW = size.rect[2],
                surfaceH = size.rect[3],
                insetX = size.insets[0],
                insetY = size.insets[1],
                alpha = alpha,
            )
        } finally {
            groundless = null
        }
    }

    private fun drawCropped(canvas: PlatformCanvas, node: LNode, size: Geometry, alpha: Float) {
        squared = node
        try {
            SharedTransitionDraw.drawNodeUniformCrop(
                canvas = canvas,
                node = node,
                containerRect = drawn.rect,
                surfaceW = size.rect[2],
                surfaceH = size.rect[3],
                insetX = size.insets[0],
                insetY = size.insets[1],
                alpha = alpha,
            )
        } finally {
            squared = null
        }
    }

    private companion object {
        /** An `if` swaps within one update; two signals set one after another may take two. */
        const val GRACE_FRAMES = 2
    }
}
