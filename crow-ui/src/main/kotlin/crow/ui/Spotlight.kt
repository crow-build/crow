package crow.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.signals.effect
import crow.signals.onCleanup
import crow.signals.signal
import crow.ui.node.hostBeforeDraw
import crow.ui.node.hostInvalidate
import crow.ui.node.hostPostInvalidateOnAnimation
import crow.ui.node.setClickHandler
import crow.ui.node.setHitFilter
import crow.ui.node.visibleBoundsInRoot
import kotlin.math.max
import kotlin.math.min

/**
 * Cutout geometry for [SpotlightScrim], chosen from shapes that morph smoothly on springs between
 * tour steps.
 */
public enum class SpotlightShape {
    /** A circle centered on the target, sized to enclose its corners. */
    Circle,

    /** The target's bounds with pill-rounded ends. */
    Capsule,

    /** The target's bounds with [SpotlightTarget.cornerRadius]. */
    RoundedRect,
}

/**
 * Target specification for [SpotlightScrim]: the anchored node to highlight, its cutout shape, and
 * surrounding padding.
 *
 * @param anchor Anchor attached to the target node via [Modifier.anchor].
 * @param shape Cutout geometry around the target's visible bounds.
 * @param padding Extra space in dp added around all four sides of the target bounds.
 * @param cornerRadius Corner radius in dp used when `shape` is [SpotlightShape.RoundedRect].
 */
public class SpotlightTarget(
    public val anchor: AnchorRef,
    public val shape: SpotlightShape = SpotlightShape.RoundedRect,
    public val padding: Dp = 8.dp,
    public val cornerRadius: Dp = 14.dp,
)

/**
 * Full-window dimmed scrim with a spring-morphed cutout around [target] (for coach marks and guided
 * tours; RFC §8.4 & §12).
 *
 * The cutout tracks [target] through scrolls and layout moves, clips to the target's visible root
 * bounds, and morphs smoothly on springs (bounds and corner radius) whenever [target] switches to
 * another step. When [target] is `null` or currently clipped out of view, the entire window is
 * dimmed.
 *
 * Draws in the host window's coordinate space in the draw phase and fades with [LocalOverlay]'s
 * progress in the layer phase, so place it inside a window overlay (for example, as an overlay
 * scrim). [target] is live; [color] is `@Once`. Registers a pre-draw callback on the overlay host
 * that is automatically removed on owner cleanup. Must be called on the UI thread inside a `@Ui`
 * scope.
 */
@Ui
public fun SpotlightScrim(
    target: SpotlightTarget?,
    @Once color: Int = 0xB3000000.toInt(),
    passThroughCutout: Boolean = false,
    @Once onTargetTap: (() -> Unit)? = null,
    @Once onOutsideTap: (() -> Unit)? = null,
) {
    val scope = currentUiScope() as UiNodeScope
    val density = scope.env.density
    val host = scope.env.overlays?.view
    val overlay = LocalOverlay.current
    // The cutout as drawn (l, t, r, b, radius), stepped on springs before each frame.
    val springs = Array(5) { crow.ui.node.GlassSpring(0f) }
    val drawn = signal(FloatArray(5), equality = crow.signals.Equality.Referential)
    var placed = false
    var visible = false
    var lastNanos = 0L
    val bounds = IntArray(4)
    val current = signal<SpotlightTarget?>(null, equality = crow.signals.Equality.Referential)
    val passThroughState = signal(false)
    // A new target (the next step) morphs the cutout from where it is.
    effect({ target }) { t, _ ->
        current.value = t
        host?.hostInvalidate()
    }
    effect({ passThroughCutout }) { pass, _ ->
        passThroughState.value = pass
    }
    val frame: () -> Unit = frame@{
        val t = current.peek()
        val node = t?.anchor?.node
        val wasVisible = visible
        visible = node != null && node.visibleBoundsInRoot(bounds)
        if (!visible || t == null) {
            placed = false
            if (wasVisible) drawn.value = FloatArray(5) // redraw without the cutout
            return@frame
        }
        val pad = t.padding.value * density
        var l = bounds[0] - pad
        var tp = bounds[1] - pad
        var r = bounds[2] + pad
        var b = bounds[3] + pad
        val radius =
            when (t.shape) {
                SpotlightShape.Circle -> {
                    val cx = (l + r) / 2f
                    val cy = (tp + b) / 2f
                    val half = kotlin.math.hypot(r - l, b - tp) / 2f
                    l = cx - half
                    r = cx + half
                    tp = cy - half
                    b = cy + half
                    half
                }
                SpotlightShape.Capsule -> min(r - l, b - tp) / 2f
                SpotlightShape.RoundedRect -> t.cornerRadius.value * density
            }
        val targets = floatArrayOf(l, tp, r, b, radius)
        val now = UiClock.uptimeNanos()
        val dt = if (lastNanos == 0L) 1f / 60f else ((now - lastNanos) / 1e9f).coerceIn(0f, 0.05f)
        lastNanos = now
        var moving = false
        for (i in 0 until 5) {
            if (!placed) springs[i].snap(targets[i]) else springs[i].target = targets[i]
            if (springs[i].step(dt, stiffness = 260f, damping = 0.82f)) moving = true
        }
        placed = true
        // Written only when it changed: every write redraws, and this runs before every draw.
        val last = drawn.peek()
        if ((0 until 5).any { last[it] != springs[it].value })
            drawn.value = FloatArray(5) { springs[it].value }
        if (moving) host?.hostPostInvalidateOnAnimation() else lastNanos = 0L
    }
    if (host != null) {
        host.hostBeforeDraw += frame
        onCleanup { host.hostBeforeDraw -= frame }
    }
    val hitBounds = IntArray(4)
    fun isInsideCutout(px: Int, py: Int): Boolean {
        val t = current.peek() ?: return false
        val node = t.anchor.node ?: return false
        if (!node.visibleBoundsInRoot(hitBounds)) return false
        val pad = t.padding.value * density
        return px >= hitBounds[0] - pad &&
            px <= hitBounds[2] + pad &&
            py >= hitBounds[1] - pad &&
            py <= hitBounds[3] + pad
    }
    var lastTapInCutout = false
    val path = DrawPath().apply { setEvenOddFill(true) }
    val scrimModifier =
        Modifier.fillMaxSize()
            .then(
                SpotlightInteractionModifier(
                    onHitCheck = { px, py ->
                        val inside = isInsideCutout(px, py)
                        lastTapInCutout = inside
                        // In pass-through mode, let hits inside the cutout fall straight to the
                        // live target below.
                        !(passThroughState.peek() && inside)
                    },
                    onTap =
                        if (onTargetTap != null || onOutsideTap != null) {
                            {
                                if (lastTapInCutout) onTargetTap?.invoke()
                                else onOutsideTap?.invoke()
                            }
                        } else {
                            null
                        },
                )
            )
            .drawBehind {
                val c = drawn.value
                path.reset()
                path.addRect(0f, 0f, width, height)
                if (visible && placed) {
                    val r = min(c[4], min(c[2] - c[0], c[3] - c[1]) / 2f).coerceAtLeast(0f)
                    path.addRoundRect(c[0], c[1], max(c[0], c[2]), max(c[1], c[3]), r)
                }
                drawPath(path, color)
            }
            .graphicsLayer { alpha = overlay?.progress?.value?.coerceIn(0f, 1f) ?: 1f }
    Box(scrimModifier)
}

private class SpotlightInteractionModifier(
    private val onHitCheck: (Int, Int) -> Boolean,
    private val onTap: (() -> Unit)?,
) : Modifier(null) {
    override fun applySelf(node: crow.ui.node.LNode, env: UiEnv) {
        node.blocksHits = true
        node.setHitFilter(onHitCheck)
        if (onTap != null) node.setClickHandler(onTap)
    }
}
