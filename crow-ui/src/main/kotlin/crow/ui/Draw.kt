package crow.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.onCleanup
import crow.signals.reaction
import crow.ui.node.DrawReach
import crow.ui.node.GlassSurface
import crow.ui.node.LNode
import crow.ui.node.PlatformCanvas
import crow.ui.node.addContinuousRect
import crow.ui.node.anchorSurface
import crow.ui.node.platformDrawContentAndChildren
import crow.ui.node.setDraw
import kotlin.math.min

/**
 * Where a draw block draws: a [width] × [height] px area whose top-left is (0, 0), the node's box
 * at the modifier's place in the chain (so `drawBehind { }` before `padding` covers the padding, as
 * in Compose). Colors are ARGB `Int`s, like everywhere in Crow.
 *
 * The block is *tracked*: a signal or animation it reads re-records this node's drawing when it
 * changes, and nothing else (no re-measure, no remount); reads inside `untrack { }` don't count.
 * Nothing here allocates per call, so a block may run every frame of an animation (keep a [Stroke]
 * across frames). [canvas] is the platform canvas for anything this scope doesn't cover.
 */
public open class DrawScope internal constructor() {
    internal var canvasOrNull: PlatformCanvas? = null

    /** The node currently being drawn, for per-node shader caching and `uTime` ticking. */
    internal var node: LNode? = null

    /** Where this area's (0, 0) is in the node's drawing (set for each block). */
    internal var originX: Float = 0f
    internal var originY: Float = 0f

    /**
     * The platform canvas, already translated so (0, 0) is this area's top-left. Only inside a draw
     * block.
     *
     * What is drawn on it directly can reach anywhere, so Crow repaints the whole window when this
     * node moves or changes. This scope's own functions say how far they draw: with those, only the
     * part of the screen they touch is repainted.
     */
    public val canvas: PlatformCanvas
        get() {
            DrawReach.current?.unknown()
            return recorder
        }

    /** [canvas] for this scope's own functions, which report what they draw (see [DrawReach]). */
    @PublishedApi
    internal val recorder: PlatformCanvas
        get() =
            canvasOrNull ?: error("DrawScope.canvas is only available while the draw block runs")

    /** The area's width in px. */
    public var width: Float = 0f
        internal set

    /** The area's height in px. */
    public var height: Float = 0f
        internal set

    /** Pixels per dp. */
    public var density: Float = 1f
        internal set

    /** Whether the drawing node's effective layout direction is right-to-left. */
    public var isRtl: Boolean = false
        internal set

    /** Horizontal midpoint of the drawing area (`width * 0.5f`). */
    public val centerX: Float
        get() = width * 0.5f

    /** Vertical midpoint of the drawing area (`height * 0.5f`). */
    public val centerY: Float
        get() = height * 0.5f

    /** Converts this [Dp] value to pixels using [density]. */
    public fun Dp.toPx(): Float = value * density

    /** Draws a rectangle filled or stroked with ARGB [color]. */
    public fun drawRect(
        color: Int,
        left: Float = 0f,
        top: Float = 0f,
        right: Float = width,
        bottom: Float = height,
        style: DrawStyle = Fill,
    ) {
        platformDrawRect(color, left, top, right, bottom, style)
    }

    /** Draws a rectangle filled or stroked with [brush] (cached per node). */
    public fun drawRect(
        brush: Brush,
        left: Float = 0f,
        top: Float = 0f,
        right: Float = width,
        bottom: Float = height,
        style: DrawStyle = Fill,
    ) {
        platformDrawRect(brush, left, top, right, bottom, style)
    }

    /** The outline of a rectangle, [strokeWidth] px wide (no [Stroke] needed). */
    public fun strokeRect(
        color: Int,
        strokeWidth: Float,
        left: Float = 0f,
        top: Float = 0f,
        right: Float = width,
        bottom: Float = height,
    ) {
        platformStrokeRect(color, strokeWidth, left, top, right, bottom)
    }

    /** The outline of a rectangle painted with [brush], [strokeWidth] px wide. */
    public fun strokeRect(
        brush: Brush,
        strokeWidth: Float,
        left: Float = 0f,
        top: Float = 0f,
        right: Float = width,
        bottom: Float = height,
    ) {
        platformStrokeRect(brush, strokeWidth, left, top, right, bottom)
    }

    /**
     * Draws a rounded rectangle with uniform [cornerRadius] (px), filled or stroked with [color];
     * [continuous] gives it the corners of a [ContinuousCornerShape].
     */
    public fun drawRoundRect(
        color: Int,
        cornerRadius: Float,
        left: Float = 0f,
        top: Float = 0f,
        right: Float = width,
        bottom: Float = height,
        style: DrawStyle = Fill,
        continuous: Boolean = false,
    ) {
        if (continuous) {
            val path = scratchPath()
            path.addContinuousRect(left, top, right, bottom, cornerRadius)
            platformDrawPlatformPath(path, color, style)
        } else platformDrawRoundRect(color, cornerRadius, left, top, right, bottom, style)
    }

    /** Draws a rounded rectangle filled or stroked with [brush] (cached per node). */
    public fun drawRoundRect(
        brush: Brush,
        cornerRadius: Float,
        left: Float = 0f,
        top: Float = 0f,
        right: Float = width,
        bottom: Float = height,
        style: DrawStyle = Fill,
        continuous: Boolean = false,
    ) {
        if (continuous) {
            val path = scratchPath()
            path.addContinuousRect(left, top, right, bottom, cornerRadius)
            platformDrawPlatformPath(path, brush, style)
        } else platformDrawRoundRect(brush, cornerRadius, left, top, right, bottom, style)
    }

    /** A circle; by default the largest one centered in the area. */
    public fun drawCircle(
        color: Int,
        radius: Float = min(width, height) * 0.5f,
        centerX: Float = this.centerX,
        centerY: Float = this.centerY,
        style: DrawStyle = Fill,
    ) {
        platformDrawCircle(color, radius, centerX, centerY, style)
    }

    /** A circle painted with [brush]; by default the largest one centered in the area. */
    public fun drawCircle(
        brush: Brush,
        radius: Float = min(width, height) * 0.5f,
        centerX: Float = this.centerX,
        centerY: Float = this.centerY,
        style: DrawStyle = Fill,
    ) {
        platformDrawCircle(brush, radius, centerX, centerY, style)
    }

    /** Draws an oval inscribed in `(left, top, right, bottom)`, filled or stroked with [color]. */
    public fun drawOval(
        color: Int,
        left: Float = 0f,
        top: Float = 0f,
        right: Float = width,
        bottom: Float = height,
        style: DrawStyle = Fill,
    ) {
        platformDrawOval(color, left, top, right, bottom, style)
    }

    /** Draws an oval filled or stroked with [brush] (cached per node). */
    public fun drawOval(
        brush: Brush,
        left: Float = 0f,
        top: Float = 0f,
        right: Float = width,
        bottom: Float = height,
        style: DrawStyle = Fill,
    ) {
        platformDrawOval(brush, left, top, right, bottom, style)
    }

    /**
     * Draws a line segment from `([startX], [startY])` to `([endX], [endY])` in [color],
     * [strokeWidth] px wide.
     */
    public fun drawLine(
        color: Int,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        strokeWidth: Float,
        cap: StrokeCap = StrokeCap.Butt,
    ) {
        platformDrawLine(color, startX, startY, endX, endY, strokeWidth, cap)
    }

    /** Draws a line segment painted with [brush], [strokeWidth] px wide. */
    public fun drawLine(
        brush: Brush,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        strokeWidth: Float,
        cap: StrokeCap = StrokeCap.Butt,
    ) {
        platformDrawLine(brush, startX, startY, endX, endY, strokeWidth, cap)
    }

    /**
     * An arc of the oval in (left, top, right, bottom), from [startAngle] degrees (0 is 3 o'clock,
     * clockwise) through [sweepAngle]; [useCenter] closes it through the center (a pie slice).
     */
    public fun drawArc(
        color: Int,
        startAngle: Float,
        sweepAngle: Float,
        useCenter: Boolean,
        left: Float = 0f,
        top: Float = 0f,
        right: Float = width,
        bottom: Float = height,
        style: DrawStyle = Fill,
    ) {
        platformDrawArc(color, startAngle, sweepAngle, useCenter, left, top, right, bottom, style)
    }

    /** An arc of the oval in (left, top, right, bottom) painted with [brush]. */
    public fun drawArc(
        brush: Brush,
        startAngle: Float,
        sweepAngle: Float,
        useCenter: Boolean,
        left: Float = 0f,
        top: Float = 0f,
        right: Float = width,
        bottom: Float = height,
        style: DrawStyle = Fill,
    ) {
        platformDrawArc(brush, startAngle, sweepAngle, useCenter, left, top, right, bottom, style)
    }

    /**
     * A platform path, in this area's coordinates. Build paths once (outside the block) and reuse
     * them.
     */
    public fun drawPath(path: PlatformPath, color: Int, style: DrawStyle = Fill) {
        platformDrawPlatformPath(path, color, style)
    }

    /** A platform path painted with [brush], in this area's coordinates. */
    public fun drawPath(path: PlatformPath, brush: Brush, style: DrawStyle = Fill) {
        platformDrawPlatformPath(path, brush, style)
    }

    /** A [DrawPath], in this area's coordinates. Reuse a single instance across frames. */
    public fun drawPath(path: DrawPath, color: Int, style: DrawStyle = Fill) {
        platformDrawPortablePath(path, color, style)
    }

    /** A [DrawPath] painted with [brush], in this area's coordinates. */
    public fun drawPath(path: DrawPath, brush: Brush, style: DrawStyle = Fill) {
        platformDrawPortablePath(path, brush, style)
    }

    /** Draws [block] moved by ([dx], [dy]). */
    public inline fun translate(dx: Float, dy: Float, block: DrawScope.() -> Unit) {
        val count = recorder.save()
        recorder.translate(dx, dy)
        try {
            block()
        } finally {
            recorder.restoreToCount(count)
        }
    }

    /**
     * Draws [block] rotated by [degrees] (clockwise) around ([pivotX], [pivotY]), the center by
     * default.
     */
    public inline fun rotate(
        degrees: Float,
        pivotX: Float = centerX,
        pivotY: Float = centerY,
        block: DrawScope.() -> Unit,
    ) {
        val count = recorder.save()
        recorder.rotate(degrees, pivotX, pivotY)
        try {
            block()
        } finally {
            recorder.restoreToCount(count)
        }
    }

    /** Draws [block] scaled around ([pivotX], [pivotY]), the center by default. */
    public inline fun scale(
        scaleX: Float,
        scaleY: Float = scaleX,
        pivotX: Float = centerX,
        pivotY: Float = centerY,
        block: DrawScope.() -> Unit,
    ) {
        val count = recorder.save()
        recorder.scale(scaleX, scaleY, pivotX, pivotY)
        try {
            block()
        } finally {
            recorder.restoreToCount(count)
        }
    }

    /**
     * Draws [block] clipped to a rounded rectangle, or with [outside] to everything but it: two
     * looks of the same content, one inside a moving shape and one around it, meet at its edge.
     */
    public inline fun clipRoundRect(
        cornerRadius: Float,
        left: Float = 0f,
        top: Float = 0f,
        right: Float = width,
        bottom: Float = height,
        outside: Boolean = false,
        block: DrawScope.() -> Unit,
    ) {
        val count = recorder.save()
        clipToRoundRect(cornerRadius, left, top, right, bottom, outside)
        try {
            block()
        } finally {
            recorder.restoreToCount(count)
        }
    }

    private var scratch: PlatformPath? = null

    private fun scratchPath(): PlatformPath =
        scratch?.also { it.rewind() } ?: PlatformPath().also { scratch = it }

    @PublishedApi
    internal fun clipToRoundRect(
        radius: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        outside: Boolean,
    ) {
        platformClipToRoundRect(scratchPath(), radius, left, top, right, bottom, outside)
    }

    /** Draws [block] clipped to (left, top, right, bottom). */
    public inline fun clipRect(
        left: Float = 0f,
        top: Float = 0f,
        right: Float = width,
        bottom: Float = height,
        block: DrawScope.() -> Unit,
    ) {
        val count = recorder.save()
        recorder.clipRect(left, top, right, bottom)
        try {
            block()
        } finally {
            recorder.restoreToCount(count)
        }
    }
}

/**
 * A [DrawScope] that also decides when the node's own content and children draw: `drawWithContent {
 * drawContent(); drawRect(scrim) }` draws over them, and leaving [drawContent] out hides them.
 */
public class ContentDrawScope internal constructor() : DrawScope() {
    internal var drawer: LNode? = null

    /** Where the node itself is drawn (its content and children are placed from there). */
    internal var contentX: Float = 0f
    internal var contentY: Float = 0f

    /**
     * Draws the node's content and children here, under any transform the block set around it,
     * untracked (their own drawing tracks itself).
     */
    public fun drawContent() {
        val node = drawer ?: return
        val c = recorder
        val count = c.save()
        c.translate(-originX, -originY) // undo the area's offset (the node's place plus its stage)
        val reach = DrawReach.current
        val wasTransformed = reach?.isTransformed ?: false
        if (reach != null && !wasTransformed) reach.isTransformed = !reach.isPlain(c)
        try {
            crow.signals.untrack { node.platformDrawContentAndChildren(c, contentX, contentY) }
        } finally {
            reach?.isTransformed = wasTransformed
            c.restoreToCount(count)
        }
    }

    /**
     * Draws the node's content as light rather than paint: added to what's beneath, of which
     * [backdrop] (0..1) still shows through it. Symbols seen through clear glass brighten with what
     * they lie on this way. Costs two offscreen layers; before Android 10 it draws plainly.
     */
    public fun drawContentAsLight(backdrop: Float = 0.5f) {
        platformDrawAsLight(backdrop) { drawContent() }
    }
}

internal class DrawModifier(
    outer: Modifier,
    private val behind: (DrawScope.() -> Unit)?,
    private val withContent: (ContentDrawScope.() -> Unit)?,
    private val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        // A drawing is a surface at its place in the chain, like a background.
        val stage = node.anchorSurface()
        node.setDraw(
            behind,
            withContent,
            stage,
            env.density,
            owner ?: crow.signals.currentOwner(),
        ) {
            reaction { node.invalidateDraw() }
        }
    }
}

/**
 * Draws behind the node's content (its text, image or children) with [onDraw], in the node's box at
 * this point of the modifier chain. As in Compose, order matters: before a `background` in the
 * chain, the background covers the drawing; after it, the drawing is over the background. Several
 * draw in chain order. Compose's `drawBehind`:
 * ```
 * val sweep by animateFloat { if (done) 360f else 0f }
 * Box(Modifier.size(48.dp).drawBehind {
 *     drawArc(trackColor, 0f, 360f, useCenter = false, style = Stroke(4.dp.toPx()))
 *     drawArc(primary, -90f, sweep, useCenter = false, style = Stroke(4.dp.toPx(), StrokeCap.Round))
 * })
 * ```
 *
 * [onDraw] is tracked (see [DrawScope]): the animation above re-records only this node per frame.
 */
public fun Modifier.drawBehind(onDraw: DrawScope.() -> Unit): Modifier =
    DrawModifier(this, onDraw, null)

/**
 * Draws the node with [onDraw], which calls [ContentDrawScope.drawContent] where the node's content
 * and children should appear (RFC §8.4). Tracked in the draw phase like [Modifier.drawBehind]. At
 * most one `drawWithContent` is active per node; its content is the node's text, image, and
 * children (excluding background and border, which Crow UI draws as node properties).
 */
public fun Modifier.drawWithContent(onDraw: ContentDrawScope.() -> Unit): Modifier =
    DrawModifier(this, null, onDraw)

/**
 * Like [Modifier.drawWithContent], for content that looks different through clear glass than around
 * it: `throughGlass` is true while the node is drawn for a glass surface with no blur above it, and
 * false on screen. A tab bar's icons turn the accent color only inside the lens gliding over them,
 * and bend with it, because the lens sees an accent-colored row the screen never shows:
 * ```
 * Row(Modifier.drawThroughGlass { through -> if (!through) drawContent() }) { … }  // plain icons
 * Row(Modifier.drawThroughGlass { through -> if (through) drawContent() }) { … }   // accent icons
 * ```
 *
 * Below Android 12 nothing is seen through glass, so the block only runs with false.
 */
public fun Modifier.drawThroughGlass(
    onDraw: ContentDrawScope.(throughGlass: Boolean) -> Unit
): Modifier =
    ThroughGlassModifier(
        DrawModifier(this, null, withContent = { onDraw(GlassSurface.replayingLive) })
    )

private class ThroughGlassModifier(outer: Modifier) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        // Counted like glass: a backdrop then draws this node itself, never its on-screen layer.
        node.addGlassBelow(1)
        node.ext().throughGlassReaction = reaction { node.invalidateDraw() }
        onCleanup { node.addGlassBelow(-1) }
    }
}

/**
 * Leaf drawing box whose [onDraw] paints directly into [modifier]'s sized area in the draw phase
 * (RFC §8.4). Always give [modifier] an explicit size or fill constraint.
 *
 * Both [modifier] and [onDraw] are `@Once`; signals read inside [onDraw] are tracked and re-record
 * only this node. Must be called on the UI thread inside a `@Ui` scope.
 */
@Ui
public fun Canvas(@Once modifier: Modifier, @Once onDraw: DrawScope.() -> Unit) {
    Box(modifier.drawBehind(onDraw))
}
