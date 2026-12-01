package crow.ui

import crow.signals.onCleanup
import crow.ui.node.LNode

/**
 * Public, binary-stable lifecycle and rendering hook surface exposed to [CustomModifierNode]
 * implementations and [Modifier.custom] blocks.
 *
 * Allows apps and optional design systems to author stateful custom modifiers (layout hooks, custom
 * drawing, layer effects, gestures, and TalkBack semantics) using strictly public Crow APIs without
 * touching internal `LNode` fields or violating `checkDesignSystemHygiene`.
 */
public class ModifierScope
internal constructor(
    private val node: LNode,
    private val env: UiEnv,
) {
    /** Display density in pixels per dp (`1f` at mdpi). */
    public val density: Float
        get() = env.density

    /** Last measured width of the attached node in pixels (`0` before first measure). */
    public val widthPx: Int
        get() = node.measuredWidth

    /** Last measured height of the attached node in pixels (`0` before first measure). */
    public val heightPx: Int
        get() = node.measuredHeight

    /** Effective layout direction of the attached node at this moment (`true` when RTL). */
    public val isRtl: Boolean
        get() = node.effectiveRtl()

    /** Converts [Dp] to rounded pixels using [density]. */
    public fun Dp.toPx(): Float = value * env.density

    /** Applies padding at the current position in the modifier chain. */
    public fun padding(start: Dp = 0.dp, top: Dp = 0.dp, end: Dp = 0.dp, bottom: Dp = 0.dp) {
        applyPadding(node, env, start.value, top.value, end.value, bottom.value)
    }

    /** Applies any existing [Modifier] chain onto the attached node at this point. */
    public fun apply(modifier: Modifier) {
        modifier.applyTo(node, env)
    }

    /**
     * Registers a placement listener receiving `(x, y, width, height)` in parent pixel coordinates.
     */
    public fun onPlaced(block: (x: Int, y: Int, width: Int, height: Int) -> Unit) {
        node.onPlaced(block)
    }

    /**
     * Registers a size-change listener receiving `(width, height)` in pixels whenever size changes.
     */
    public fun onSizeChanged(block: (width: Int, height: Int) -> Unit) {
        node.onSizeChanged(block)
    }

    /** Registers a tracked draw-phase block executed behind the node's content. */
    public fun drawBehind(block: DrawScope.() -> Unit) {
        Modifier.drawBehind(block).applyTo(node, env)
    }

    /** Registers a tracked draw-phase block wrapping the node's content via `drawContent()`. */
    public fun drawWithContent(block: ContentDrawScope.() -> Unit) {
        Modifier.drawWithContent(block).applyTo(node, env)
    }

    /**
     * Registers a tracked hardware layer-phase transform block (`alpha`, `scale`, `rotation`,
     * etc.).
     */
    public fun graphicsLayer(block: LayerScope.() -> Unit) {
        Modifier.graphicsLayer(block).applyTo(node, env)
    }

    /** Attaches TalkBack / accessibility semantics to this node. */
    public fun semantics(mergeDescendants: Boolean = false, block: SemanticsScope.() -> Unit) {
        Modifier.semantics(mergeDescendants, block).applyTo(node, env)
    }

    /** Registers a cleanup callback executed automatically when the owning `@Ui` scope disposes. */
    public fun onDetach(cleanup: () -> Unit) {
        onCleanup(cleanup)
    }

    /** Schedules a draw-phase re-record of the attached node without relayout. */
    public fun invalidateDraw() {
        node.invalidateDraw()
    }

    /** Schedules a layout re-measure of the attached node. */
    public fun invalidateLayout() {
        node.invalidateLayout()
    }
}

/**
 * Reusable custom modifier implementation attached via [Modifier.custom].
 *
 * Implement [attach] to bind reactive effects, draw/layer callbacks, placement listeners, or
 * semantics to the host node via [ModifierScope]. Any effects or [ModifierScope.onDetach] hooks
 * registered inside [attach] are automatically owned by the enclosing `@Ui` component and disposed
 * cleanly on unmount.
 */
public interface CustomModifierNode {
    /** Called once at mount when this modifier attaches to a node. */
    public fun ModifierScope.attach()
}

internal class CustomModifier(
    outer: Modifier,
    private val attachBlock: ModifierScope.() -> Unit,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val scope = ModifierScope(node, env)
        scope.attachBlock()
    }
}

/**
 * Attaches a reusable [CustomModifierNode] to this modifier chain.
 *
 * Runs once at mount inside the owning `@Ui` scope; reactive effects and [ModifierScope.onDetach]
 * callbacks registered during attachment clean up automatically when the node unmounts.
 */
public fun Modifier.custom(node: CustomModifierNode): Modifier =
    CustomModifier(this) { with(node) { attach() } }

/**
 * Attaches an inline custom modifier block to this modifier chain using [ModifierScope].
 *
 * Ideal for composing reusable stateful visual/layout/a11y modifiers in apps and design-system
 * design systems without ever touching internal `LNode` APIs.
 */
public fun Modifier.custom(attach: ModifierScope.() -> Unit): Modifier =
    CustomModifier(this, attach)
